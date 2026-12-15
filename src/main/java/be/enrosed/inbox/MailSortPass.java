package be.enrosed.inbox;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.hibernate.Session;
import org.jboss.logging.Logger;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 2026-12-15, categories: sorts the stored incoming mail that MailSortListener never saw (mail of before the release,
 * what an old instance stored during a deploy, a new MailSort.VERSION), newest first, batch after batch in one tick
 * until nothing waits; each batch its own transaction. Reads a projection (never body_html), writes by JDBC, then the
 * conversations touched in id order. updated_at is not moved: open apps would read their lists again at each batch
 * (the capability word, in the change token, tells them once). A row that throws is marked sorted with nothing found.
 * INBOX_SORT_ENABLED (true) and INBOX_SORT_BATCH (500).
 */
@ApplicationScoped
public class MailSortPass {
    private static final Logger LOG = Logger.getLogger(MailSortPass.class);
    /** Rows of an older version or sorted on headers only are looked for at start and after this long (a scan). */
    private static final Duration SLOW_LOOK = Duration.ofMinutes(30);
    /** The capability word comes on once at most this many incoming mails still wait. */
    static final long READY_AT = 200;
    private static final String NEW_WAITING = " from inbox_message where sort_v is null and direction = 'IN'";
    private static final String SLOW_WAITING = " from inbox_message where direction = 'IN' and sort_v is not null"
            + " and (sort_v < " + MailSort.VERSION + " or (sort_body = false and body_fetched_at is not null))";

    private final EntityManager em;
    private final MailSortListener sorter;
    private final CategoriesCapability capability;

    @ConfigProperty(name = "enrosed.inbox.sort.enabled", defaultValue = "true") boolean enabled;
    @ConfigProperty(name = "enrosed.inbox.sort.batch", defaultValue = "500") int batch;

    private volatile boolean stopping;
    private volatile Instant slowLookAt;
    private volatile boolean announced;

    public MailSortPass(EntityManager em, MailSortListener sorter, CategoriesCapability capability) {
        this.em = em;
        this.sorter = sorter;
        this.capability = capability;
    }

    void onStop(@Observes ShutdownEvent event) {
        stopping = true;
    }

    @Scheduled(identity = "inbox-mail-sort", every = "60s", delayed = "5s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (stopping || !enabled) return;
        try {
            run();
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox sort pass stopped for now (%s)", failure.getClass().getSimpleName());
        }
    }

    /** What a run did: mails sorted, mails still waiting, milliseconds. */
    public record Done(int sorted, long left, long millis) {}

    /** Sorts until nothing waits (also by hand: POST /api/inbox/maintenance/sort). */
    public Done run() {
        long start = System.nanoTime();
        int size = Math.max(1, Math.min(batch, 2_000));
        boolean slow = slowLookAt == null || Instant.now().isAfter(slowLookAt.plus(SLOW_LOOK));
        if (slow) slowLookAt = Instant.now();
        int sorted = 0;
        long waiting = QuarkusTransaction.requiringNew().call(this::left);
        if (!announced) {
            announced = true;
            LOG.infof("Inbox sort pass on (INBOX_SORT_ENABLED): %d incoming mails wait for version %d", waiting, MailSort.VERSION);
        }
        if (waiting <= READY_AT) capability.ready();
        while (!stopping) {
            boolean withSlow = slow;
            List<Long> ids = QuarkusTransaction.requiringNew().call(() -> waiting(size, withSlow));
            if (ids.isEmpty()) break;
            int done = QuarkusTransaction.requiringNew().call(() -> sortBatch(ids));
            sorted += done;
            if (!capability.on() && QuarkusTransaction.requiringNew().call(this::left) <= READY_AT) capability.ready();
            if (done == 0) break;
        }
        long left = QuarkusTransaction.requiringNew().call(this::left);
        if (left <= READY_AT) capability.ready();
        long millis = (System.nanoTime() - start) / 1_000_000;
        if (sorted > 0) LOG.infof("Inbox sort pass: %d mails sorted in %d ms, %d wait", sorted, millis, left);
        return new Done(sorted, left, millis);
    }

    /** Incoming mails never sorted (the capability waits on these). */
    long left() {
        return ((Number) em.createNativeQuery("select count(*)" + NEW_WAITING).getSingleResult()).longValue();
    }

    @SuppressWarnings("unchecked")
    private List<Long> waiting(int max, boolean slow) {
        List<Long> ids = new ArrayList<>();
        for (Object id : em.createNativeQuery("select id" + NEW_WAITING + " order by sent_at desc").setMaxResults(max).getResultList()) {
            ids.add(((Number) id).longValue());
        }
        if (slow && ids.size() < max) {
            for (Object id : em.createNativeQuery("select id" + SLOW_WAITING + " order by sent_at desc")
                    .setMaxResults(max - ids.size()).getResultList()) ids.add(((Number) id).longValue());
        }
        return ids;
    }

    /** One batch: sorts, writes the mails, then their conversations. */
    @SuppressWarnings("unchecked")
    private int sortBatch(List<Long> ids) {
        List<Object[]> rows = em.createNativeQuery("select m.id, m.thread_id, m.mailbox_id, m.remote_id, m.rfc_message_id,"
                        + " m.from_name, m.from_email, m.subject, m.own_text, m.chain_state, m.chain_json, m.body_text, m.snippet,"
                        + " m.has_attachments, m.automated, m.body_fetched_at, t.kind from inbox_message m"
                        + " join inbox_thread t on t.id = m.thread_id where m.id in (:ids)")
                .setParameter("ids", ids).getResultList();
        Map<Long, List<String>> files = new HashMap<>();
        for (Object[] file : (List<Object[]>) em.createNativeQuery("select message_id, file_name from inbox_attachment"
                + " where message_id in (:ids) and inline_part = false order by id").setParameter("ids", ids).getResultList()) {
            files.computeIfAbsent(((Number) file[0]).longValue(), id -> new ArrayList<>()).add((String) file[1]);
        }
        Map<Long, MailSortListener.Columns> sorted = new HashMap<>();
        Set<Long> threads = new TreeSet<>();
        for (Object[] row : rows) {
            long id = ((Number) row[0]).longValue();
            threads.add(((Number) row[1]).longValue());
            boolean body = row[15] != null;
            try {
                InboxMessageEntity mail = new InboxMessageEntity();
                mail.ownText = (String) row[8];
                mail.chainState = (String) row[9];
                mail.chainJson = (String) row[10];
                mail.bodyText = (String) row[11];
                mail.snippet = (String) row[12];
                sorted.put(id, sorter.columns(((Number) row[2]).longValue(), (String) row[3], (String) row[4], (String) row[5],
                        (String) row[6], (String) row[7], ChatClean.readable(mail), files.getOrDefault(id, List.of()),
                        Boolean.TRUE.equals(row[13]), Boolean.TRUE.equals(row[14]) || !InboxThreadEntity.CONVERSATION.equals(row[16]),
                        body));
            } catch (RuntimeException | StackOverflowError failure) {
                LOG.warnf("Inbox sort pass: mail %d sorted as nothing (%s)", id, failure.getClass().getSimpleName());
                sorted.put(id, MailSortListener.Columns.nothing(body));
            }
        }
        em.unwrap(Session.class).doWork(connection -> {
            try (PreparedStatement update = connection.prepareStatement("update inbox_message set sort_v = ?, sort_body = ?,"
                    + " topics = ?, ask = ?, bill = ?, bill_key = ?, bill_ref = ?, bill_amount = ?, bill_reminder = ? where id = ?")) {
                for (Map.Entry<Long, MailSortListener.Columns> entry : sorted.entrySet()) {
                    MailSortListener.Columns c = entry.getValue();
                    update.setInt(1, c.sortV());
                    update.setBoolean(2, c.sortBody());
                    update.setString(3, c.topics());
                    update.setInt(4, c.ask());
                    update.setInt(5, c.bill());
                    update.setString(6, c.billKey());
                    update.setString(7, c.billRef());
                    update.setString(8, c.billAmount());
                    update.setBoolean(9, c.reminder());
                    update.setLong(10, entry.getKey());
                    update.addBatch();
                }
                update.executeBatch();
            }
        });
        threads(new ArrayList<>(threads));
        return sorted.size();
    }

    /** The conversations' topics and newest ask from their sorted incoming mails; updated_at stays. */
    @SuppressWarnings("unchecked")
    void threads(List<Long> threadIds) {
        if (threadIds.isEmpty()) return;
        Map<Long, Set<String>> topics = new HashMap<>();
        Map<Long, Object[]> asks = new HashMap<>();
        for (Long id : threadIds) topics.put(id, new LinkedHashSet<>());
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select thread_id, id, sent_at, topics, ask from inbox_message"
                + " where thread_id in (:ids) and direction = 'IN' and sort_v is not null").setParameter("ids", threadIds).getResultList()) {
            long thread = ((Number) row[0]).longValue();
            String words = (String) row[3];
            if (words != null) for (String word : words.strip().split(" ")) if (!word.isEmpty()) topics.get(thread).add(word);
            Instant sent = instant(row[2]);
            if (row[4] != null && ((Number) row[4]).intValue() > 0 && sent != null) {
                Object[] kept = asks.get(thread);
                if (kept == null || sent.isAfter((Instant) kept[0])) asks.put(thread, new Object[] {sent, ((Number) row[1]).longValue()});
            }
        }
        em.unwrap(Session.class).doWork(connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "update inbox_thread set topics = ?, ask_at = ?, ask_message_id = ? where id = ?")) {
                for (Long id : threadIds) {
                    Set<String> words = topics.get(id);
                    Object[] ask = asks.get(id);
                    update.setString(1, words.isEmpty() ? "" : " " + String.join(" ", words) + " ");
                    if (ask == null) {
                        update.setNull(2, Types.TIMESTAMP_WITH_TIMEZONE);
                        update.setNull(3, Types.BIGINT);
                    } else {
                        update.setTimestamp(2, Timestamp.from((Instant) ask[0]));
                        update.setLong(3, (Long) ask[1]);
                    }
                    update.setLong(4, id);
                    update.addBatch();
                }
                update.executeBatch();
            }
        });
    }

    private static Instant instant(Object value) {
        if (value == null) return null;
        if (value instanceof Instant at) return at;
        if (value instanceof Timestamp at) return at.toInstant();
        if (value instanceof java.time.OffsetDateTime at) return at.toInstant();
        return null;
    }
}
