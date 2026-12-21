package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.audit.ActivityLogService;
import be.enrosed.shared.security.ActorRef;
import be.enrosed.shared.security.AdminIdentityProvider;
import be.enrosed.shared.security.CurrentActor;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static be.enrosed.inbox.InboxDtos.*;

/**
 * The Inbox for staff: lists, one conversation, its work state and party, replies and new mail. Every read and every
 * change first checks that the caller may see the mailbox (TEAM, or the mailbox they connected themselves). Provider
 * calls never run inside a transaction.
 *
 * Round 7 put chats on top (InboxChats: every conversation with one correspondent as one chat). The chats call into
 * this class for what a conversation can do (read, star, state, assignee, party, sending); what they need of it is
 * package-visible here rather than written a second time there.
 */
@ApplicationScoped
public class InboxService {
    private static final Logger LOG = Logger.getLogger(InboxService.class);
    public static final ZoneId ZONE = ZoneId.of("Europe/Brussels");
    private static final int DEFAULT_LIMIT = 40;
    private static final int MAX_LIMIT = 100;
    private static final long MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024;
    private static final int MAX_RECIPIENTS = 50;
    private static final int MAX_BODY_CHARS = 100_000;
    private static final int MAX_SUBJECT_CHARS = 400;
    private static final String ENTITY = "INBOX_THREAD";
    private static final Locale DUTCH = Locale.forLanguageTag("nl-BE");
    /** How many ids go into one "in (...)" of a change that can touch hundreds of rows. */
    private static final int CHUNK = 500;

    @Inject CurrentActor actor;
    @Inject AdminIdentityProvider names;
    @Inject InboxDirectory directory;
    @Inject OutgoingSignature signatures;
    @Inject ThreadStore store;
    @Inject InboxProviders providers;
    @Inject Instance<ActivityLogService> activity;
    @Inject ObjectMapper json;
    @Inject EntityManager em;
    @Inject InboxMoments moments;
    @Inject InboxNotes notes;
    @Inject InboxTasks tasks;
    @Inject InboxChats chats;
    /* 2026-12-15, categories: the figures of the category buttons and the bills' part of the change token. */
    @Inject MailBoard board;
    @Inject jakarta.enterprise.event.Event<InboxPush.ThreadAssigned> assigned;
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "enrosed.inbox.ai.api-key") java.util.Optional<String> aiKey;
    /* Round 9 (be-build.md 4.1 B2, B4): the outbox's seam for the summary, and what this server can do. */
    @Inject ChatSend chatSend;
    @Inject Instance<Capability> capabilityBeans;

    /** One thread that tells the mailboxes what a chat changed here, so a chat of hundreds of conversations answers at once. */
    private java.util.concurrent.ExecutorService echo;

    @jakarta.annotation.PostConstruct
    void startEcho() {
        echo = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "inbox-label-echo");
            thread.setDaemon(true);
            return thread;
        });
    }

    @jakarta.annotation.PreDestroy
    void stopEcho() {
        if (echo != null) echo.shutdownNow();
    }

    /* ------------------------------------------------------------- access */

    String me() {
        ActorRef current = actor.current();
        return current.username();
    }

    static boolean visibleTo(InboxMailboxEntity mailbox, String username) {
        return InboxMailboxEntity.TEAM.equals(mailbox.visibility) || mailbox.ownerUsername.equals(username);
    }

    List<InboxMailboxEntity> visibleMailboxes(String username) {
        return InboxMailboxEntity.list("visibility = ?1 or ownerUsername = ?2 order by id", InboxMailboxEntity.TEAM, username);
    }

    InboxMailboxEntity visibleMailbox(Long id, String username) {
        InboxMailboxEntity mailbox = id == null ? null : InboxMailboxEntity.findById(id);
        if (mailbox == null || !visibleTo(mailbox, username)) throw new NotFoundException("Mailbox", id);
        return mailbox;
    }

    InboxThreadEntity visibleThread(long id, String username) {
        InboxThreadEntity thread = InboxThreadEntity.findById(id);
        if (thread == null) throw new NotFoundException("Gesprek", id);
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(thread.mailboxId);
        if (mailbox == null || !visibleTo(mailbox, username)) throw new NotFoundException("Gesprek", id);
        return thread;
    }

    /* ------------------------------------------------------------ summary */

    @Transactional
    public Summary summary() {
        return summary(null);
    }

    /**
     * Round 9 (be-fast, be-contract.md 5.2): known is the change token the caller holds (GET /summary?token=). The
     * token is computed first, from the cheap reads; when it is still that one the answer is null (the resource answers
     * 204) and the four counts, the due tasks and the chats' figures are never read. What moves the summary without a
     * mail moving (this server's capabilities, whether Claude is there, the staff accounts: all set by its
     * configuration) is in the token since round 9, so a 204 never hides a change; lastSyncAt alone moves without it.
     * The token names the caller: the figures a 204 keeps include their own (due tasks, theirs to answer, their
     * outbox), and two colleagues who see the same mailboxes must not share one. When a part of the answer fell back
     * (the chats' figures read zero, the outbox part left out, the outbox's mark not read), the answer carries a token
     * no later poll can match (the same one while the part keeps failing), so every poll computes again until the
     * part is back: a fallback is never kept by a 204.
     */
    @Transactional
    public Summary summary(String known) {
        String me = me();
        List<InboxMailboxEntity> boxes = visibleMailboxes(me);
        List<Staff> staff = names.staffAccounts().stream().map(account -> new Staff(account.username(), account.displayName()))
                .toList();
        LocalDate today = LocalDate.now(ZONE);
        String crm = tasks.changeMark() + "|" + InboxDismissalEntity.count();
        boolean ai = aiKey.map(String::strip).filter(key -> !key.isEmpty()).isPresent();
        List<String> capabilities = capabilities();
        /* Round 9: what this server offers (configuration), so a client that only asks with its token still learns it. */
        String offer = "|" + String.join(",", capabilities) + "|" + ai + "|" + staff.stream()
                .map(person -> person.username() + "=" + person.displayName()).collect(Collectors.joining(","));
        /* Whether a part of this answer fell back (fell[0]); its token is then one no poll can match (see above). */
        boolean[] fell = {false};
        if (boxes.isEmpty()) {
            String input = me + "|none|" + today + "|" + crm + offer;
            if (token(input).equals(known)) return null;
            OutboxDtos.SummarySend outboxPart = outboxSummary(me, fell);
            return new Summary(0, 0, 0, 0, 0, 0, false, null, fell[0] ? token(input + PARTIAL) : token(input), staff,
                    tasks.dueCount(me), 0, 0, 0, ai, capabilities, outboxPart,
                    new ChatFastDtos.SummaryFast(InboxChats.Counts.NONE.dto()));
        }
        List<Long> ids = boxes.stream().map(box -> box.id).toList();
        Object[] threads = (Object[]) em.createQuery(
                        "select count(t), max(t.updatedAt) from InboxThreadEntity t where t.mailboxId in :ids")
                .setParameter("ids", ids).getSingleResult();
        /* What a chat carries of its own (Afgehandeld, always translate) changes the lists as a conversation does. */
        Object[] chatRows = (Object[]) em.createQuery("select count(c), max(c.updatedAt) from InboxChatEntity c").getSingleResult();
        /* What the screens show of a mailbox, not its updatedAt: every sync round moves that one, and the open mail
           app would read its lists again after each round in which nothing happened. For the same reason a failed
           round is not in here; what the screens show instead is the warning after three failures in a row. */
        String boxesPart = boxes.stream().map(box -> box.id + ":" + box.status + ":" + box.visibility + ":" + box.backfillDone + ":"
                + java.util.Objects.hash(box.email, box.displayName, box.signatureText, SyncBackoff.problem(box), box.sendAs))
                .collect(Collectors.joining(","));
        /* The ERP's moments stand among the mails too: a document sent or a contact form also changes the screens. */
        /* Notes, tasks and waved-away proposals change the CRM screens as mail does. */
        /* Round 9: a mail that waits in the outbox, leaves or fails changes the screens too (only when there is a mark);
           and what the server offers (offer, above). The token's value therefore differs once from round 8's: a client
           that held the old one reads everything once. */
        String outbox = outboxMark(ids, fell);
        MailBoard.Mark sortMark = boardMark(me, ids, fell);
        String sorted = sortMark == null ? "" : sortMark.digest();
        String input = me + "|" + threads[0] + "|" + threads[1] + "|" + chatRows[0] + "|" + chatRows[1] + "|" + boxesPart
                + "|" + today + "|" + moments.changeMark() + "|" + crm + (outbox.isEmpty() ? "" : "|" + outbox)
                + (sorted.isEmpty() ? "" : "|" + sorted) + offer;
        /* Without the outbox's mark the token cannot tell whether the outbox moved: no 204 then. */
        if (!fell[0] && token(input).equals(known)) return null;
        long tasksDue = tasks.dueCount(me);
        List<Long> mine = boxes.stream().filter(box -> box.ownerUsername.equals(me)).map(box -> box.id).toList();
        ThreadTotals totals = threadTotals(ids, me, mine, today);
        long reconnect = boxes.stream().filter(box -> InboxMailboxEntity.NEEDS_RECONNECT.equals(box.status)).count();
        boolean demoOnly = boxes.stream().allMatch(InboxMailboxEntity::isDemo);
        Instant lastSync = boxes.stream().map(box -> box.lastSyncAt).filter(java.util.Objects::nonNull)
                .max(Instant::compareTo).orElse(null);
        InboxChats.Counts figures = chatCounts(ids, today);
        if (figures == null) {
            fell[0] = true;
            figures = InboxChats.Counts.NONE;
        }
        ChatSortDtos.CategoryCounts categories = categoryCounts(me, ids, sortMark, fell);
        OutboxDtos.SummarySend outboxPart = outboxSummary(me, fell);
        String changeToken = fell[0] ? token(input + PARTIAL) : token(input);
        return new Summary(totals.open(), totals.waiting(), totals.openMine(), totals.waitingMine(),
                boxes.size(), reconnect, demoOnly, lastSync, changeToken,
                staff, tasksDue, figures.unread(), figures.toAnswer(), figures.unreadNotices(), ai, capabilities,
                outboxPart, new ChatFastDtos.SummaryFast(figures.dto(categories)));
    }

    /**
     * What a change token's input gets when a part of the summary fell back: a token no poll holds while the answer is
     * whole (so the next poll computes again), and the same one while the part keeps failing (so a client that only
     * compares tokens, a round-7 one, does not reload its lists at every poll meanwhile).
     */
    private static final String PARTIAL = "|partial";

    /** Summary.capabilities: the sorted words of the Capability beans that are on; one that throws counts as off. */
    private List<String> capabilities() {
        java.util.TreeSet<String> words = new java.util.TreeSet<>();
        for (Capability capability : capabilityBeans) {
            try {
                String word = capability.word();
                if (word != null && !word.isBlank() && capability.on()) words.add(word.strip());
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: capability %s failed (%s); left out", capability.getClass().getSimpleName()
                        .replace("_ClientProxy", ""), failure.getClass().getSimpleName());
            }
        }
        return List.copyOf(words);
    }

    /**
     * The caller's own open outbox items (ChatSend.summary); null leaves the part out. A failure also sets fell[0]
     * (round 9, be-fast: the summary's token must then not let a 204 keep the answer without its part).
     */
    private OutboxDtos.SummarySend outboxSummary(String me, boolean[] fell) {
        try {
            return chatSend.summary(me);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the outbox part of the summary failed (%s); left out", failure.getClass().getSimpleName());
            fell[0] = true;
            return null;
        }
    }

    /** The outbox's part of the change token (ChatSend.mark); "" adds nothing. A failure also sets fell[0]. */
    private String outboxMark(List<Long> mailboxIds, boolean[] fell) {
        try {
            String mark = chatSend.mark(mailboxIds);
            return mark == null ? "" : mark;
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the outbox's change mark failed (%s); left out", failure.getClass().getSimpleName());
            fell[0] = true;
            return "";
        }
    }

    /**
     * The figures beside the chats' chips and the Meldingen row. Every open screen asks for the summary a few times a
     * minute and the ERP's home reads it too: should the chats' query ever fail, the figures read zero and the rest
     * stands (its own transaction, so a failure there leaves this one alone). Round 9 (be-fast): null when it failed,
     * so the summary knows its figures fell back (its token then lets no 204 keep them).
     */
    /**
     * 2026-12-15, categories: the open bills and the caller's two settings as a digest (MailBoard.mark), so a bill paid
     * in the ERP or ticked by a colleague moves the token. "" while the capability is off; a failure sets fell[0].
     */
    private MailBoard.Mark boardMark(String me, List<Long> mailboxIds, boolean[] fell) {
        if (!board.on()) return null;
        try {
            return QuarkusTransaction.requiringNew().call(() -> board.mark(me, mailboxIds));
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the bills' change mark failed (%s); left out", failure.getClass().getSimpleName());
            fell[0] = true;
            return null;
        }
    }

    /** The category figures (MailBoard.counts); null while off or when they failed (then fell[0]). */
    private ChatSortDtos.CategoryCounts categoryCounts(String me, List<Long> mailboxIds, MailBoard.Mark mark, boolean[] fell) {
        if (!board.on()) return null;
        try {
            return QuarkusTransaction.requiringNew().call(() -> board.counts(me, mailboxIds, InboxChats.PEOPLE, mark));
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the category figures failed (%s); left out", failure.getClass().getSimpleName());
            fell[0] = true;
            return null;
        }
    }

    private InboxChats.Counts chatCounts(List<Long> mailboxIds, LocalDate today) {
        try {
            return QuarkusTransaction.requiringNew().call(() -> chats.counts(mailboxIds, today));
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: de tellers van de chats niet gelezen (%s)", failure.getClass().getSimpleName());
            return null;
        }
    }

    private record ThreadTotals(long open, long waiting, long openMine, long waitingMine) {}

    /** Count the four views in one snapshot, reusing the list's visibility, due-date and assignment rules. */
    private ThreadTotals threadTotals(List<Long> ids, String me, List<Long> mine, LocalDate today) {
        String own = mineCondition(mine);
        String hql = """
                select count(case when %1$s then 1 end), count(case when %2$s then 1 end),
                       count(case when %1$s and %3$s then 1 end), count(case when %2$s and %3$s then 1 end)
                  from InboxThreadEntity t
                 where t.mailboxId in :ids and t.kind = 'CONVERSATION' and %4$s
                   and t.state in ('OPEN', 'WAITING')
                """.formatted(openCondition(), waitingCondition(), own, InboxThreadEntity.SHOWN);
        var query = em.createQuery(hql, Object[].class).setParameter("ids", ids)
                .setParameter("today", today).setParameter("me", me);
        if (!mine.isEmpty()) query.setParameter("mine", mine);
        Object[] counts = query.getSingleResult();
        return new ThreadTotals((Long) counts[0], (Long) counts[1], (Long) counts[2], (Long) counts[3]);
    }

    private static String openCondition() {
        return "(t.state = 'OPEN' or (t.state = 'WAITING' and t.followUpOn <= :today))";
    }

    private static String waitingCondition() {
        return "(t.state = 'WAITING' and (t.followUpOn is null or t.followUpOn > :today))";
    }

    private static String mineCondition(List<Long> mine) {
        return mine.isEmpty() ? "t.assignee = :me" : "(t.assignee = :me or (t.assignee is null and t.mailboxId in :mine))";
    }

    private static String token(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 12);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            return Integer.toHexString(value.hashCode());
        }
    }

    /* -------------------------------------------------------------- lists */

    @Transactional
    public ThreadPage threads(String state, String owner, String filter, String partyType, Long partyId, Long mailboxId,
                              String q, String cursor, Integer limit, boolean starredOnly) {
        String me = me();
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) throw new BadRequestException("Het aantal per pagina moet tussen 1 en 100 liggen.");
        List<InboxMailboxEntity> boxes = visibleMailboxes(me);
        if (mailboxId != null) boxes = boxes.stream().filter(box -> box.id.equals(mailboxId)).toList();
        if (boxes.isEmpty()) return new ThreadPage(List.of(), null);
        Map<Long, String> addresses = boxes.stream().collect(Collectors.toMap(box -> box.id, box -> box.email));
        List<Long> mine = boxes.stream().filter(box -> box.ownerUsername.equals(me)).map(box -> box.id).toList();

        /* UX round 3: a conversation moved to Trash or Spam from the chats is in no list. */
        StringBuilder hql = new StringBuilder("from InboxThreadEntity t where t.mailboxId in :ids and " + InboxThreadEntity.SHOWN);
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("ids", List.copyOf(addresses.keySet()));
        LocalDate today = LocalDate.now(ZONE);
        switch (code(state, "ALL")) {
            case "OPEN" -> { hql.append(" and ").append(openCondition()); parameters.put("today", today); }
            case "WAITING" -> { hql.append(" and ").append(waitingCondition()); parameters.put("today", today); }
            case "DONE" -> hql.append(" and t.state = 'DONE'");
            case "ALL" -> { }
            default -> throw new BadRequestException("Onbekende status.");
        }
        switch (code(owner, "ALL")) {
            case "ME" -> {
                hql.append(" and ").append(mineCondition(mine));
                parameters.put("me", me);
                if (!mine.isEmpty()) parameters.put("mine", mine);
            }
            case "ALL" -> { }
            default -> throw new BadRequestException("Onbekende eigenaar-filter.");
        }
        switch (code(filter, "ALL")) {
            case "ALL" -> hql.append(" and t.kind = 'CONVERSATION'");
            case "CUSTOMER", "SUPPLIER", "PROSPECT", "CONTACT" -> {
                hql.append(" and t.partyType = :filterType");
                parameters.put("filterType", code(filter, "ALL"));
            }
            case "UNLINKED" -> hql.append(" and t.kind = 'CONVERSATION' and t.partyId is null");
            case "AUTOMATED" -> hql.append(" and t.kind in ('NOTIFICATION', 'INTERNAL')");
            default -> throw new BadRequestException("Onbekende filter.");
        }
        if (starredOnly) hql.append(" and t.starred = true");
        if (partyType != null && !partyType.isBlank()) {
            String type = partyType(partyType);
            if (partyId == null) throw new BadRequestException("Geef ook de relatie op.");
            hql.append(" and t.partyType = :partyType and t.partyId = :partyId");
            parameters.put("partyType", type);
            parameters.put("partyId", partyId);
        }
        if (q != null && !q.isBlank()) {
            String term = q.strip().toLowerCase(Locale.ROOT);
            if (term.length() > 200) term = term.substring(0, 200);
            String like = "%" + likeEscape(term) + "%";
            parameters.put("q", like);
            /* lower() only folds ASCII on a database with the C locale (Greek, É): the text as typed matches too. */
            String typed = q.strip().length() > 200 ? q.strip().substring(0, 200) : q.strip();
            parameters.put("qTyped", "%" + likeEscape(typed) + "%");
            StringBuilder search = new StringBuilder("lower(t.subject) like :q escape '!' or lower(t.snippet) like :q escape '!'"
                    + " or lower(t.counterpartName) like :q escape '!' or t.counterpartEmail like :q escape '!'"
                    + " or t.participants like :q escape '!' or t.subject like :qTyped escape '!'"
                    + " or t.snippet like :qTyped escape '!' or t.counterpartName like :qTyped escape '!'");
            Map<String, List<Long>> partyIds = new LinkedHashMap<>();
            for (InboxDirectory.PartyKey key : directory.namesContaining(term)) {
                partyIds.computeIfAbsent(key.type(), ignored -> new ArrayList<>()).add(key.id());
            }
            int index = 0;
            for (Map.Entry<String, List<Long>> entry : partyIds.entrySet()) {
                search.append(" or (t.partyType = :qt").append(index).append(" and t.partyId in :qi").append(index).append(')');
                parameters.put("qt" + index, entry.getKey());
                parameters.put("qi" + index, entry.getValue());
                index++;
            }
            hql.append(" and (").append(search).append(')');
        }
        if (cursor != null && !cursor.isBlank()) {
            Cursor position = Cursor.decode(cursor);
            hql.append(" and (t.lastMessageAt < :cursorAt or (t.lastMessageAt = :cursorAt and t.id < :cursorId))");
            parameters.put("cursorAt", position.at());
            parameters.put("cursorId", position.id());
        }
        hql.append(" order by t.lastMessageAt desc, t.id desc");
        TypedQuery<InboxThreadEntity> query = em.createQuery(hql.toString(), InboxThreadEntity.class);
        parameters.forEach(query::setParameter);
        List<InboxThreadEntity> rows = query.setMaxResults(size + 1).getResultList();
        boolean more = rows.size() > size;
        if (more) rows = rows.subList(0, size);
        List<ThreadRow> items = rows.stream().map(row -> row(row, addresses.get(row.mailboxId))).toList();
        String next = more ? new Cursor(rows.get(rows.size() - 1).lastMessageAt, rows.get(rows.size() - 1).id).encode() : null;
        return new ThreadPage(items, next);
    }

    private record Cursor(Instant at, long id) {
        String encode() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString((at + "|" + id).getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String value) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\\|");
                return new Cursor(Instant.parse(parts[0]), Long.parseLong(parts[1]));
            } catch (RuntimeException invalid) {
                throw new BadRequestException("Ongeldige cursor.");
            }
        }
    }

    /** A typed text made safe to stand inside a LIKE pattern that names '!' as its escape. */
    static String likeEscape(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    static String code(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip().toUpperCase(Locale.ROOT);
    }

    static String partyType(String value) {
        String type = code(value, "");
        if (!Set.of(InboxDirectory.CUSTOMER, InboxDirectory.SUPPLIER, InboxDirectory.PROSPECT, InboxDirectory.CONTACT).contains(type)) {
            throw new BadRequestException("Onbekend soort relatie.");
        }
        return type;
    }

    ThreadRow row(InboxThreadEntity thread, String mailboxAddress) {
        Party party = null;
        if (thread.partyType != null && thread.partyId != null) {
            InboxDirectory.Party found = directory.party(thread.partyType, thread.partyId);
            if (found != null) party = new Party(found.type(), found.id(), found.name());
        }
        String state = thread.state;
        if (InboxThreadEntity.WAITING.equals(state) && thread.followUpOn != null
                && !thread.followUpOn.isAfter(LocalDate.now(ZONE))) {
            state = InboxThreadEntity.OPEN;
        }
        return new ThreadRow(thread.id, thread.mailboxId, mailboxAddress, thread.subject, thread.snippet,
                thread.lastMessageAt, thread.lastDirection, thread.messageCount, thread.unread, thread.starred,
                thread.hasAttachments, state, thread.followUpOn, thread.assignee,
                thread.assignee == null ? null : names.displayNameFor(thread.assignee), thread.kind, party,
                thread.counterpartName, thread.counterpartEmail, thread.topic, thread.urgent, thread.language);
    }

    private ThreadRow row(InboxThreadEntity thread) {
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(thread.mailboxId);
        return row(thread, mailbox == null ? "" : mailbox.email);
    }

    /* ------------------------------------------------------------- detail */

    /** Bodies not stored yet are read from the mailbox now; when that fails the answer comes anyway, without them. */
    public ThreadDetail detail(long id) {
        String me = me();
        record Need(InboxMailboxEntity mailbox, String remoteId, boolean load) {}
        Need need = QuarkusTransaction.requiringNew().call(() -> {
            InboxThreadEntity thread = visibleThread(id, me);
            InboxMailboxEntity mailbox = InboxMailboxEntity.findById(thread.mailboxId);
            boolean missing = InboxMessageEntity.count("threadId = ?1 and bodyFetchedAt is null", id) > 0;
            return new Need(mailbox, thread.remoteId,
                    missing && InboxMailboxEntity.CONNECTED.equals(mailbox.status));
        });
        if (need.load()) {
            try {
                RemoteMail.Thread remote = providers.of(need.mailbox()).loadThread(need.mailbox(), need.remoteId());
                if (remote != null) {
                    QuarkusTransaction.requiringNew().run(() -> store.store(need.mailbox(), remote, ThreadStore.Origin.OPEN));
                }
            } catch (GmailException failure) {
                if (failure.code() == GmailException.Code.NOT_FOUND) {
                    /* Round 9 (be-legs): gone from Gmail with every row it has (one per correspondent when filed so). */
                    QuarkusTransaction.requiringNew().run(() -> ThreadStore.deleteConversationOf(id));
                    throw new NotFoundException("Gesprek", id);
                }
                providers.failed(need.mailbox().id, failure);
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: berichten van gesprek %d niet geladen (%s)", id, failure.getClass().getSimpleName());
            }
        }
        return QuarkusTransaction.requiringNew().call(() -> buildDetail(id, me));
    }

    ThreadDetail buildDetail(long id, String me) {
        InboxThreadEntity thread = visibleThread(id, me);
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(thread.mailboxId);
        List<InboxMessageEntity> rows = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", id);
        Map<Long, List<Attachment>> files = new HashMap<>();
        if (!rows.isEmpty()) {
            for (InboxAttachmentEntity attachment : InboxAttachmentEntity.<InboxAttachmentEntity>list(
                    "messageId in ?1 order by id", rows.stream().map(row -> row.id).toList())) {
                files.computeIfAbsent(attachment.messageId, ignored -> new ArrayList<>()).add(Attachment.of(attachment));
            }
        }
        Map<Long, String> documentNumbers = documentNumbers(rows.stream().map(row -> row.erpDocumentId).toList());
        List<Message> messages = new ArrayList<>();
        for (InboxMessageEntity row : rows) {
            messages.add(new Message(row.id, row.direction, new Address(row.fromName, row.fromEmail),
                    addresses(MailAddresses.fromJson(json, row.toJson)), addresses(MailAddresses.fromJson(json, row.ccJson)),
                    row.sentAt, row.snippet, row.unread, row.bodyHtml, row.bodyText, row.quotedText, row.hasQuote,
                    row.bodyFetchedAt != null, files.getOrDefault(row.id, List.of()),
                    row.sentBy == null ? null : names.displayNameFor(row.sentBy), row.erpDocumentId,
                    row.erpDocumentId == null ? null : documentNumbers.get(row.erpDocumentId)));
        }
        ThreadStore.Own own = store.own();
        List<Address> participants = addresses(store.participantsOf(rows, own));
        Recipients reply = replyRecipients(thread, rows.isEmpty() ? null : MailHead.of(rows.get(rows.size() - 1)), own);
        boolean canSend = mailbox != null && InboxMailboxEntity.CONNECTED.equals(mailbox.status);
        return ThreadDetail.of(row(thread, mailbox == null ? "" : mailbox.email), messages, participants, reply.to(), reply.cc(),
                canSend, thread.linkSource, moments.forThread(thread, rows), insight(thread, rows, own),
                notes.ofThread(thread.id, me), tasks.ofThread(thread.id, me), partyContact(thread));
    }

    /** The parts of a conversation's newest mail that say who an answer goes to. */
    record MailHead(String direction, String fromName, String fromEmail, String toJson, String ccJson, String replyToJson) {
        static MailHead of(InboxMessageEntity row) {
            return new MailHead(row.direction, row.fromName, row.fromEmail, row.toJson, row.ccJson, row.replyToJson);
        }
    }

    record Recipients(List<Address> to, List<Address> cc) {}

    /**
     * Who an answer in a conversation goes to: the sender of its newest mail (or the Reply-To that mail names) with
     * the others of that mail in copy; after a mail of our own, the same people again. newest: null for a conversation
     * without mail.
     */
    Recipients replyRecipients(InboxThreadEntity thread, MailHead newest, ThreadStore.Own own) {
        List<Address> replyTo = new ArrayList<>();
        List<Address> replyCc = new ArrayList<>();
        if (newest == null) return new Recipients(replyTo, replyCc);
        List<RemoteMail.Address> to = MailAddresses.fromJson(json, newest.toJson());
        List<RemoteMail.Address> cc = MailAddresses.fromJson(json, newest.ccJson());
        List<RemoteMail.Address> primary;
        List<RemoteMail.Address> rest = new ArrayList<>();
        if (InboxMessageEntity.IN.equals(newest.direction())) {
            List<RemoteMail.Address> declared = MailAddresses.fromJson(json, newest.replyToJson());
            primary = declared.isEmpty() ? List.of(new RemoteMail.Address(newest.fromName(), newest.fromEmail())) : declared;
            rest.addAll(to);
            rest.addAll(cc);
        } else {
            primary = to;
            rest.addAll(cc);
        }
        /* Never one of our own addresses, never the same address twice (any case). */
        Set<String> seen = new HashSet<>();
        for (RemoteMail.Address address : primary) {
            String email = address.email() == null ? "" : address.email().toLowerCase(Locale.ROOT);
            if (email.isEmpty() || own.contains(email) || !seen.add(email)) continue;
            replyTo.add(new Address(address.name(), email));
        }
        if (replyTo.isEmpty() && thread.counterpartEmail != null && !thread.counterpartEmail.isBlank()
                && !own.contains(thread.counterpartEmail) && seen.add(thread.counterpartEmail.toLowerCase(Locale.ROOT))) {
            /* An own-address Reply-To or a mail we sent to ourselves: answer the person on the other side. */
            replyTo.add(new Address(thread.counterpartName.equals(thread.counterpartEmail) ? null : thread.counterpartName,
                    thread.counterpartEmail.toLowerCase(Locale.ROOT)));
        }
        for (RemoteMail.Address address : rest) {
            String email = address.email() == null ? "" : address.email().toLowerCase(Locale.ROOT);
            if (email.isEmpty() || own.contains(email) || !seen.add(email)) continue;
            replyCc.add(new Address(address.name(), email));
        }
        return new Recipients(replyTo, replyCc);
    }

    private String partyContact(InboxThreadEntity thread) {
        if (thread.partyType == null || thread.partyId == null) return null;
        InboxDirectory.Party party = directory.party(thread.partyType, thread.partyId);
        return party == null || party.contact() == null || party.contact().isBlank() ? null : party.contact().strip();
    }

    /**
     * The smart reading of a conversation, made when it is opened: what the newest sender's signature gives away
     * (telephone, website, VAT number, a name) and, for a sender nobody linked, the parties it resembles.
     */
    private Insight insight(InboxThreadEntity thread, List<InboxMessageEntity> rows, ThreadStore.Own own) {
        if (!InboxThreadEntity.CONVERSATION.equals(thread.kind)) return null;
        InboxMessageEntity source = null;
        for (InboxMessageEntity row : rows) if (InboxMessageEntity.IN.equals(row.direction) && !row.automated) source = row;
        return source == null ? null : insight(source, thread.partyId == null, own);
    }

    /** The reading of one mail from outside; unlinked: also who the sender resembles. */
    Insight insight(InboxMessageEntity source, boolean unlinked, ThreadStore.Own own) {
        /* Round 9 (be-clean C8): the own words and the signature, never the earlier mail's signature under them. */
        String text = ChatClean.withSignature(source);
        InboxInsights.Found raw = InboxInsights.found(text, source.fromName, source.fromEmail, own.domains());
        Found found = raw.isEmpty() ? null : new Found(raw.phones(), raw.websites(), raw.vatNumber(), raw.person(), raw.company());
        List<Suggestion> suggestions = List.of();
        if (unlinked) {
            suggestions = directory.similar(source.fromName, source.fromEmail, text, 3).stream()
                    .map(hit -> new Suggestion(hit.party().type(), hit.party().id(), hit.party().name(), hit.party().meta(), hit.reason()))
                    .toList();
        }
        return found == null && suggestions.isEmpty() ? null : new Insight(found, suggestions);
    }

    static List<Address> addresses(List<RemoteMail.Address> list) {
        return list.stream().map(address -> new Address(address.name(), address.email())).toList();
    }

    /** The numbers of the sales documents the ERP sent with mails (a deleted document has none). */
    @SuppressWarnings("unchecked")
    Map<Long, String> documentNumbers(List<Long> documentIds) {
        List<Long> ids = documentIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        Map<Long, String> numbers = new HashMap<>();
        if (ids.isEmpty()) return numbers;
        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select id, number from sales_order where id in (:ids) and deleted_at is null")
                .setParameter("ids", ids).getResultList()) {
            numbers.put(((Number) row[0]).longValue(), (String) row[1]);
        }
        return numbers;
    }

    /* ---------------------------------------------------- flags and state */

    public ThreadRow setRead(long id, Boolean read) {
        if (read == null) throw new BadRequestException("Geef aan of het gesprek gelezen is.");
        String me = me();
        /* mails: for a part of a Gmail conversation filed per correspondent, the mails whose mark changed here (Gmail
           hears of those only: marking the whole conversation would mark the other parts too); null: the conversation. */
        record Change(InboxMailboxEntity mailbox, String remoteId, ThreadRow row, List<String> mails) {}
        Change change = QuarkusTransaction.requiringNew().call(() -> {
            InboxThreadEntity thread = visibleThread(id, me);
            List<InboxMessageEntity> rows = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", id);
            List<String> changed = new ArrayList<>();
            if (read) {
                for (InboxMessageEntity row : rows) {
                    row.unread = false;
                    row.labels = ThreadStore.withLabel(row.labels, "UNREAD", false);
                    changed.add(row.remoteId);
                }
            } else if (!rows.isEmpty()) {
                InboxMessageEntity newest = rows.get(rows.size() - 1);
                newest.unread = true;
                newest.labels = ThreadStore.withLabel(newest.labels, "UNREAD", true);
                changed.add(newest.remoteId);
            }
            if (thread.unread == read) {
                thread.unread = !read;
                thread.updatedAt = Instant.now();
            }
            return new Change(InboxMailboxEntity.findById(thread.mailboxId), thread.remoteId, row(thread),
                    thread.leg == null ? null : changed);
        });
        if (change.mails() == null) labelsBestEffort(change.mailbox(), change.remoteId(), "UNREAD", !read);
        else messageLabelsBestEffort(change.mailbox(), change.mails(), "UNREAD", !read);
        return change.row();
    }

    /**
     * "Unread" as a chat means it: the mark lands on the conversation's newest mail from the other side (a chat
     * counts only those; the newest mail of all when nothing came in) and it stays here. The mailbox can only mark a
     * whole conversation unread, which at the next sync would turn the one unread mail into as many as the
     * conversation holds.
     */
    void markUnread(long id) {
        String me = me();
        QuarkusTransaction.requiringNew().run(() -> {
            InboxThreadEntity thread = visibleThread(id, me);
            String newestOf = "select m.id, m.labels from InboxMessageEntity m where m.threadId = :id";
            String newestFirst = " order by m.sentAt desc, m.id desc";
            List<Object[]> newest = em.createQuery(newestOf + " and m.direction = 'IN'" + newestFirst, Object[].class)
                    .setParameter("id", id).setMaxResults(1).getResultList();
            if (newest.isEmpty()) {
                newest = em.createQuery(newestOf + newestFirst, Object[].class).setParameter("id", id).setMaxResults(1).getResultList();
            }
            if (newest.isEmpty()) return;
            InboxMessageEntity.update("unread = true, labels = ?1 where id = ?2",
                    ThreadStore.withLabel((String) newest.get(0)[1], "UNREAD", true), newest.get(0)[0]);
            thread.unread = true;
            thread.updatedAt = Instant.now();
        });
    }

    /**
     * What a mailbox still has to hear after a conversation was read here: the mailbox's names of the conversation
     * (remoteId) and of the mails that were read (messages), and its newest mail from the other side at that moment.
     */
    record Echo(InboxMailboxEntity mailbox, String remoteId, List<String> messages, Instant inboundAt) {}

    /**
     * Every given conversation is read from now on: the rule of setRead for many conversations in one go (a chat of
     * automatic mail can hold hundreds). The rows are not loaded: only the flag and the label change. Runs in the
     * caller's transaction; once that is in, the caller hands the answer to echoRead.
     */
    List<Echo> markRead(List<InboxThreadEntity> threads) {
        List<Echo> echoes = new ArrayList<>();
        if (threads.isEmpty()) return echoes;
        List<Long> ids = threads.stream().map(thread -> thread.id).toList();
        /* Mails that carry the same labels change in one statement; a newsletter's mails all carry the same ones. */
        Map<String, List<Long>> byLabels = new LinkedHashMap<>();
        Map<Long, List<String>> readOf = new HashMap<>();
        for (int start = 0; start < ids.size(); start += CHUNK) {
            for (Object[] row : em.createQuery("select m.id, m.labels, m.threadId, m.remoteId from InboxMessageEntity m"
                            + " where m.threadId in :ids and m.unread = true", Object[].class)
                    .setParameter("ids", ids.subList(start, Math.min(ids.size(), start + CHUNK))).getResultList()) {
                byLabels.computeIfAbsent((String) row[1], ignored -> new ArrayList<>()).add((Long) row[0]);
                readOf.computeIfAbsent((Long) row[2], ignored -> new ArrayList<>()).add((String) row[3]);
            }
        }
        for (Map.Entry<String, List<Long>> entry : byLabels.entrySet()) {
            String labels = ThreadStore.withLabel(entry.getKey(), "UNREAD", false);
            List<Long> mails = entry.getValue();
            for (int start = 0; start < mails.size(); start += CHUNK) {
                InboxMessageEntity.update("unread = false, labels = ?1 where id in ?2", labels,
                        mails.subList(start, Math.min(mails.size(), start + CHUNK)));
            }
        }
        Instant now = Instant.now();
        Map<Long, InboxMailboxEntity> boxes = new HashMap<>();
        for (InboxThreadEntity thread : threads) {
            thread.unread = false;
            thread.updatedAt = now;
            InboxMailboxEntity mailbox = boxes.get(thread.mailboxId);
            if (mailbox == null) {
                mailbox = InboxMailboxEntity.findById(thread.mailboxId);
                if (mailbox != null) boxes.put(mailbox.id, mailbox);
            }
            List<String> read = readOf.get(thread.id);
            if (mailbox != null && read != null) echoes.add(new Echo(mailbox, thread.remoteId, read, thread.lastInboundAt));
        }
        return echoes;
    }

    /**
     * The mailboxes hear that these mails were read, off the request: exactly these mails, never their whole
     * conversations, so a mail that came in after the read keeps its mark however long the echo waited behind
     * others (one call per mailbox and thousand mails, which also keeps that wait short). Should Gmail refuse such a
     * list for a reason of its own (a mail it no longer has, say), each conversation is told as a whole, as before,
     * but only while nothing came in after the read. A mailbox that cannot be reached is left alone; nothing here is
     * undone for it.
     */
    void echoRead(List<Echo> echoes) {
        if (echoes.isEmpty() || echo == null) return;
        Map<Long, List<Echo>> byMailbox = new LinkedHashMap<>();
        for (Echo item : echoes) {
            if (!item.messages().isEmpty()) byMailbox.computeIfAbsent(item.mailbox().id, ignored -> new ArrayList<>()).add(item);
        }
        if (byMailbox.isEmpty()) return;
        try {
            echo.execute(() -> byMailbox.values().forEach(this::echoReadIn));
        } catch (java.util.concurrent.RejectedExecutionException stopping) {
            /* The server is going down; the mailbox keeps its unread marks, as after any failed echo. */
        }
    }

    /** echoRead for the conversations of one mailbox. */
    private void echoReadIn(List<Echo> items) {
        InboxMailboxEntity mailbox = items.get(0).mailbox();
        if (!InboxMailboxEntity.CONNECTED.equals(mailbox.status)) return;
        List<String> messages = items.stream().flatMap(item -> item.messages().stream()).distinct().toList();
        try {
            providers.of(mailbox).modifyMessageLabels(mailbox, messages, List.of(), List.of("UNREAD"));
            return;
        } catch (GmailException failure) {
            if (failure.needsReconnect()) providers.failed(mailbox.id, failure);
            LOG.warnf("Inbox: gelezen mails in mailbox %d niet doorgegeven (%s)", mailbox.id, failure.describe());
            if (failure.stopsTick()) return;
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: gelezen mails in mailbox %d niet doorgegeven (%s)", mailbox.id, failure.getClass().getSimpleName());
        }
        for (Echo item : items) {
            /* Round 9 (be-legs, 9.1 L4): a Gmail conversation filed per correspondent is never told as a whole (that
               would read the other parts in Gmail, and the sync would bring it back here): its own mails, once more. */
            if (filedApart(item)) {
                if (!messageLabelsBestEffort(mailbox, item.messages(), "UNREAD", false)) return;
                continue;
            }
            if (asRead(item) && !labelsBestEffort(mailbox, item.remoteId(), "UNREAD", false)) return;
        }
    }

    /**
     * The conversation is still as it was read here: nothing unread in it, nothing come in from the other side since.
     * Round 9 (be-legs): every row of the Gmail conversation counts (one per correspondent when it was filed so).
     */
    private static boolean asRead(Echo item) {
        try {
            return QuarkusTransaction.requiringNew().call(() -> {
                List<InboxThreadEntity> rows = InboxThreadEntity.list("mailboxId = ?1 and remoteId = ?2",
                        item.mailbox().id, item.remoteId());
                if (rows.isEmpty()) return false;
                Instant inbound = null;
                for (InboxThreadEntity thread : rows) {
                    if (thread.unread) return false;
                    if (thread.lastInboundAt != null && (inbound == null || thread.lastInboundAt.isAfter(inbound))) inbound = thread.lastInboundAt;
                }
                return java.util.Objects.equals(inbound, item.inboundAt());
            });
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /** Round 9 (be-legs): whether the Gmail conversation of an echo has several rows (filed per correspondent). */
    private static boolean filedApart(Echo item) {
        try {
            return QuarkusTransaction.requiringNew().call(() -> InboxThreadEntity.count("mailboxId = ?1 and remoteId = ?2",
                    item.mailbox().id, item.remoteId()) > 1);
        } catch (RuntimeException unreadable) {
            /* Not known: never the whole conversation. */
            return true;
        }
    }

    public ThreadRow setStarred(long id, Boolean starred) {
        if (starred == null) throw new BadRequestException("Geef aan of het gesprek een ster krijgt.");
        String me = me();
        /* mails: as in setRead, for a part of a Gmail conversation filed per correspondent (its star is told per mail). */
        record Change(InboxMailboxEntity mailbox, String remoteId, ThreadRow row, List<String> mails) {}
        Change change = QuarkusTransaction.requiringNew().call(() -> {
            InboxThreadEntity thread = visibleThread(id, me);
            List<InboxMessageEntity> rows = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", id);
            for (InboxMessageEntity row : rows) row.labels = ThreadStore.withLabel(row.labels, "STARRED", false);
            if (starred && !rows.isEmpty()) {
                InboxMessageEntity newest = rows.get(rows.size() - 1);
                newest.labels = ThreadStore.withLabel(newest.labels, "STARRED", true);
            }
            if (thread.starred != starred) {
                thread.starred = starred;
                thread.updatedAt = Instant.now();
            }
            List<String> mails = thread.leg == null ? null : starred
                    ? (rows.isEmpty() ? List.<String>of() : List.of(rows.get(rows.size() - 1).remoteId))
                    : rows.stream().map(row -> row.remoteId).toList();
            return new Change(InboxMailboxEntity.findById(thread.mailboxId), thread.remoteId, row(thread), mails);
        });
        if (change.mails() == null) labelsBestEffort(change.mailbox(), change.remoteId(), "STARRED", starred);
        else messageLabelsBestEffort(change.mailbox(), change.mails(), "STARRED", starred);
        return change.row();
    }

    /**
     * The mailbox follows when it can; a failure there does not undo the change here. False when the mailbox itself
     * is the problem (not connected, the grant gone, the quota, Google down): its next conversation would fail too.
     */
    private boolean labelsBestEffort(InboxMailboxEntity mailbox, String remoteId, String label, boolean on) {
        if (mailbox == null || !InboxMailboxEntity.CONNECTED.equals(mailbox.status)) return false;
        try {
            providers.of(mailbox).modifyLabels(mailbox, remoteId, on ? List.of(label) : List.of(), on ? List.of() : List.of(label));
            return true;
        } catch (GmailException failure) {
            if (failure.needsReconnect()) providers.failed(mailbox.id, failure);
            LOG.warnf("Inbox: label in mailbox %d niet aangepast (%s)", mailbox.id, failure.code());
            return !failure.stopsTick();
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: label in mailbox %d niet aangepast (%s)", mailbox.id, failure.getClass().getSimpleName());
            return true;
        }
    }

    /**
     * Round 9 (be-legs, 9.1 L4): labelsBestEffort for some mails of a conversation (users.messages.batchModify), never
     * the whole Gmail conversation: a part filed per correspondent tells Gmail about its own mails only. Same answer.
     */
    private boolean messageLabelsBestEffort(InboxMailboxEntity mailbox, List<String> messages, String label, boolean on) {
        if (mailbox == null || !InboxMailboxEntity.CONNECTED.equals(mailbox.status)) return false;
        if (messages == null || messages.isEmpty()) return true;
        try {
            providers.of(mailbox).modifyMessageLabels(mailbox, messages, on ? List.of(label) : List.of(), on ? List.of() : List.of(label));
            return true;
        } catch (GmailException failure) {
            if (failure.needsReconnect()) providers.failed(mailbox.id, failure);
            LOG.warnf("Inbox: label in mailbox %d niet aangepast (%s)", mailbox.id, failure.code());
            return !failure.stopsTick();
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: label in mailbox %d niet aangepast (%s)", mailbox.id, failure.getClass().getSimpleName());
            return true;
        }
    }

    @Transactional
    public ThreadRow setState(long id, StateInput input) {
        if (input == null || input.state() == null) throw new BadRequestException("Kies een status.");
        String state = state(input.state());
        String me = me();
        InboxThreadEntity thread = visibleThread(id, me);
        applyState(thread, state, input.followUpOn(), me);
        return row(thread);
    }

    static String state(String value) {
        String state = code(value, "");
        if (!Set.of(InboxThreadEntity.OPEN, InboxThreadEntity.WAITING, InboxThreadEntity.DONE).contains(state)) {
            throw new BadRequestException("Onbekende status.");
        }
        return state;
    }

    /** The one rule for a state set by staff: a follow-up day is kept only while the conversation waits. */
    static void applyState(InboxThreadEntity thread, String state, LocalDate followUpOn, String me) {
        applyState(thread, state, followUpOn, me, Instant.now());
    }

    /** One archive stamps its changes together, so its undo can distinguish a later DONE from its own. */
    static void applyState(InboxThreadEntity thread, String state, LocalDate followUpOn, String me, Instant at) {
        thread.state = state;
        thread.followUpOn = InboxThreadEntity.WAITING.equals(state) ? followUpOn : null;
        thread.stateChangedAt = at;
        thread.stateChangedBy = me;
        thread.updatedAt = at;
    }

    @Transactional
    public ThreadRow assign(long id, AssigneeInput input) {
        String username = staffUsername(input == null ? null : input.username());
        String me = me();
        InboxThreadEntity thread = visibleThread(id, me);
        assign(thread, username, me, true);
        return row(thread);
    }

    /** The staff account a typed name stands for; null for "nobody". An unknown name is refused. */
    String staffUsername(String typed) {
        String username = typed == null || typed.isBlank() ? null : ActorRef.canonicalUsername(typed);
        if (username != null && names.staffAccounts().stream().noneMatch(account -> account.username().equals(username))) {
            throw new BadRequestException("Onbekende medewerker.");
        }
        return username;
    }

    /**
     * Gives a conversation to someone (null: to nobody); true when that changed it. tell: a colleague's phone hears
     * of it once this is stored (a chat that gives several conversations at once tells it once).
     */
    boolean assign(InboxThreadEntity thread, String username, String me, boolean tell) {
        if (java.util.Objects.equals(thread.assignee, username)) return false;
        thread.assignee = username;
        thread.updatedAt = Instant.now();
        if (tell && username != null && !username.equals(me)) assigned.fire(new InboxPush.ThreadAssigned(thread.id, username, me));
        return true;
    }

    /* -------------------------------------------------------------- party */

    @Transactional
    public ThreadDetail link(long id, PartyInput input) {
        if (input == null || input.type() == null || input.id() == null) throw new BadRequestException("Kies een relatie.");
        String type = partyType(input.type());
        String remember = code(input.remember(), "NONE");
        if (!Set.of("ADDRESS", "DOMAIN", "NONE").contains(remember)) throw new BadRequestException("Onbekende keuze om te onthouden.");
        String me = me();
        InboxThreadEntity thread = visibleThread(id, me);
        InboxDirectory.Party party = existingParty(type, input.id());
        /* Round 9 (be-legs, review F6): a mail of this conversation, to find it again when the link joins this part of a
           Gmail conversation with another part (the row goes; its mails go to the older one). */
        List<Long> newest = em.createQuery("select m.id from InboxMessageEntity m where m.threadId = :id order by m.sentAt desc, m.id desc",
                Long.class).setParameter("id", id).setMaxResults(1).getResultList();
        linkByHand(thread, party);
        if (!"NONE".equals(remember)) remember(personOf(thread), "DOMAIN".equals(remember), party, me, thread.mailboxId);
        refileLinked(List.of(thread));
        return buildDetail(stillThere(id, newest.isEmpty() ? null : newest.get(0)), me);
    }

    /**
     * Round 9 (be-legs, review F6): parts of a Gmail conversation filed per correspondent that someone linked by hand
     * file their conversation again (switch on), so two parts that now stand in one chat are one conversation at once,
     * also when nothing is remembered (remember ADDRESS or DOMAIN already refiles through relink).
     */
    void refileLinked(java.util.Collection<InboxThreadEntity> linked) {
        if (!store.legsOn()) return;
        List<InboxThreadEntity> legged = linked.stream().filter(row -> row.leg != null).toList();
        if (legged.isEmpty()) return;
        InboxThreadEntity.flush();
        store.refileAll(legged);
    }

    /** The conversation id, or when filing joined it with another part, the row that now holds its mail. */
    private static long stillThere(long id, Long mailId) {
        /* A query (it flushes first), not the session's memory: a row the filing removed is gone from the table. */
        if (mailId == null || InboxThreadEntity.count("id", id) > 0) return id;
        InboxMessageEntity mail = InboxMessageEntity.findById(mailId);
        return mail == null || mail.threadId == null ? id : mail.threadId;
    }

    /** A conversation gets its party from a person: no rule changes that afterwards. */
    void linkByHand(InboxThreadEntity thread, InboxDirectory.Party party) {
        thread.partyType = party.type();
        thread.partyId = party.id();
        thread.linkSource = InboxThreadEntity.LINK_MANUAL;
        if (InboxThreadEntity.NOTIFICATION.equals(thread.kind)) thread.kind = InboxThreadEntity.CONVERSATION;
        thread.updatedAt = Instant.now();
    }

    /** The address a conversation is with: its counterpart, else the first person outside who takes part; "" for none. */
    static String personOf(InboxThreadEntity thread) {
        String address = thread.counterpartEmail;
        if (address == null || address.isBlank()) {
            String[] participants = thread.participants.strip().split(" ");
            address = participants.length == 0 ? "" : participants[0];
        }
        return address;
    }

    /**
     * Remembers that an address belongs to a party (wholeDomain: its company domain, unless that is a public mail
     * provider) and looks up again every conversation that involves it and was not linked by hand.
     */
    void remember(String address, boolean wholeDomain, InboxDirectory.Party party, String me, Long sourceMailboxId) {
        if (address == null || address.isBlank()) return;
        String domain = InboxDirectory.domainOf(address);
        String key = wholeDomain && domain != null && !InboxDirectory.isPublicDomain(domain) ? "@" + domain : address;
        /* What a broken From stored ("rick @esta.nl") can be linked by hand, but it is no address to remember. */
        if (!key.startsWith("@") && InboxDirectory.address(key) == null) return;
        rememberContact(key, party, me, sourceMailboxId);
        relink(key);
    }

    InboxDirectory.Party existingParty(String type, long partyId) {
        InboxDirectory.Party party = directory.party(type, partyId);
        if (party == null) {
            /* Made a moment ago and not in the cached directory yet. */
            directory.invalidate();
            party = directory.party(type, partyId);
        }
        if (party == null) throw new NotFoundException("Deze relatie bestaat niet (meer).");
        return party;
    }

    private void rememberContact(String key, InboxDirectory.Party party, String me, Long sourceMailboxId) {
        InboxContactEntity contact = InboxContactEntity.find("email", key).firstResult();
        if (contact == null) {
            contact = new InboxContactEntity();
            contact.email = key;
            contact.createdBy = me;
            contact.createdAt = Instant.now();
        }
        contact.partyType = party.type();
        contact.partyId = party.id();
        contact.sourceMailboxId = sourceMailboxId;
        contact.name = ThreadStore.cut(party.name(), 200);
        contact.persist();
        InboxContactEntity.flush();
        directory.invalidate();
    }

    /**
     * Every conversation not linked by hand that involves the remembered address or domain gets looked up again.
     * Round 9 (be-legs, 9.1 L3): a Gmail conversation filed per correspondent is filed again as a whole instead
     * (ThreadStore.refile): the address may move mail between its parts. With the switch on that also holds for the
     * parts someone linked by hand: two of them that now stand in one chat become one.
     */
    private void relink(String key) {
        String escaped = key.startsWith("@") ? "%" + likeEscape(key) + " %" : "% " + likeEscape(key) + " %";
        List<InboxThreadEntity> threads = InboxThreadEntity.list(
                "participants like ?1 escape '!' and (linkSource is null or linkSource not in (?2, ?3))", escaped,
                InboxThreadEntity.LINK_MANUAL, InboxThreadEntity.LINK_AI);
        Instant now = Instant.now();
        List<InboxThreadEntity> refile = new ArrayList<>();
        for (InboxThreadEntity other : threads) {
            if (store.refiles(other)) {
                refile.add(other);
                continue;
            }
            String before = other.partyType + ":" + other.partyId + ":" + other.linkSource;
            store.applyParty(other);
            if (other.partyId != null && InboxThreadEntity.NOTIFICATION.equals(other.kind)) {
                other.kind = InboxThreadEntity.CONVERSATION;
            }
            if (!before.equals(other.partyType + ":" + other.partyId + ":" + other.linkSource)) other.updatedAt = now;
        }
        if (store.legsOn()) {
            refile.addAll(InboxThreadEntity.<InboxThreadEntity>list("participants like ?1 escape '!' and leg is not null"
                    + " and linkSource in (?2, ?3)", escaped, InboxThreadEntity.LINK_MANUAL, InboxThreadEntity.LINK_AI));
        }
        if (!refile.isEmpty()) store.refileAll(refile);
    }

    @Transactional
    public ThreadDetail unlink(long id) {
        String me = me();
        InboxThreadEntity thread = visibleThread(id, me);
        unlinkByHand(thread);
        return buildDetail(id, me);
    }

    /** A person took the party off: the conversation stays without one, whatever the rules would find. */
    void unlinkByHand(InboxThreadEntity thread) {
        thread.partyType = null;
        thread.partyId = null;
        thread.linkSource = InboxThreadEntity.LINK_MANUAL;
        thread.updatedAt = Instant.now();
    }

    /**
     * What was remembered for these addresses (and their domains) as belonging to this party is forgotten, and the
     * conversations that leaned on it are looked up again. An address the ERP itself keeps on the party stays the
     * party's: that is changed in the ERP.
     */
    void forget(java.util.Collection<String> addresses, String partyType, long partyId) {
        Set<String> keys = new java.util.LinkedHashSet<>();
        for (String address : addresses) {
            if (address == null || address.isBlank()) continue;
            String value = address.strip().toLowerCase(Locale.ROOT);
            keys.add(value);
            String domain = InboxDirectory.domainOf(value);
            if (domain != null) keys.add("@" + domain);
        }
        if (keys.isEmpty()) return;
        List<InboxContactEntity> remembered = InboxContactEntity.list("partyType = ?1 and partyId = ?2 and email in ?3",
                partyType, partyId, List.copyOf(keys));
        if (remembered.isEmpty()) return;
        List<String> forgotten = remembered.stream().map(row -> row.email).toList();
        for (InboxContactEntity row : remembered) row.delete();
        InboxContactEntity.flush();
        directory.invalidate();
        for (String key : forgotten) relink(key);
    }

    public List<PartyMatch> parties(String q) {
        if (q == null || q.strip().length() < 2) return List.of();
        return directory.search(q, 12).stream()
                .map(party -> new PartyMatch(party.type(), party.id(), party.name(), party.email(), party.meta())).toList();
    }

    /* ---------------------------------------------------------- sending */

    /** What a mail leaves from: the address and the name that stands beside it. */
    record From(String email, String name) {}

    /** The sender a chat asks for; address null = the conversation's usual one. The old endpoints ask for none. */
    record SenderChoice(String address) {}

    /**
     * What a send left behind: the conversation, the mails it added there (the sent one, and any that came in
     * meanwhile) and, when the answer read mail that was unread, what the mailbox has to hear of that (else null).
     */
    record Outcome(long threadId, List<Long> messageIds, Echo read) {}

    public ThreadDetail reply(long id, ReplyInput input, List<Upload> uploads) {
        if (input == null) throw new BadRequestException("Er ontbreekt een bericht.");
        String me = me();
        Outcome outcome = answer(id, input.to(), input.cc(), input.body(), uploads, input.state(), input.followUpOn(), null, null);
        return QuarkusTransaction.requiringNew().call(() -> buildDetail(outcome.threadId(), me));
    }

    /**
     * An answer in a conversation: its subject, In-Reply-To, References and the mailbox's own thread. Without a choice
     * of sender this is the old endpoint: the recipients as given, the mailbox's own address. A chat (choice set) may
     * leave the recipients out for the conversation's own, and sends as one of the mailbox's identities. Whoever names
     * the To gets exactly the copies named with it: the conversation's own copies only go along when nobody chose.
     * Round 9: planned, composed and delivered in one go (planAnswer, compose, deliver), so this is the mail it always
     * sent: the conversation's newest mail answered and quoted, the full signature for the sender, no blind copy.
     */
    Outcome answer(long id, List<String> toTyped, List<String> ccTyped, String bodyTyped, List<Upload> uploads,
                   String stateTyped, LocalDate followUpOn, SenderChoice choice, String mailLanguage) {
        String me = me();
        ActorRef who = actor.current();
        boolean chat = choice != null;
        boolean usualTo = chat && (toTyped == null || toTyped.isEmpty());
        List<RemoteMail.Address> to = usualTo ? null : recipients(toTyped, true);
        List<RemoteMail.Address> cc = usualTo && (ccTyped == null || ccTyped.isEmpty()) ? null : recipients(ccTyped, false);
        List<RemoteMail.File> files = files(uploads);
        String body = body(bodyTyped, files);
        String requested = stateTyped == null ? InboxThreadEntity.WAITING : state(stateTyped);
        record Prepared(InboxMailboxEntity mailbox, RemoteMail.Outgoing mail, String subject) {}
        Prepared prepared = QuarkusTransaction.requiringNew().call(() -> {
            SendPlan plan = planAnswer(id, null, to, cc, List.of(), choice, who, me, body, true, SendPlan.FULL)
                    .withMailLanguage(mailLanguage);
            InboxMailboxEntity mailbox = InboxMailboxEntity.findById(plan.mailboxId());
            return new Prepared(mailbox, compose(plan, mailbox, files, null), plan.subject());
        });
        RemoteMail.Sent sent = send(prepared.mailbox(), prepared.mail());
        Outcome outcome = afterSendSafely(() -> retryOnUniqueViolation(() ->
                afterSend(prepared.mailbox(), sent, id, requested, followUpOn, null, me, prepared.subject())));
        /* Answering reads the conversation here. From a chat the mailbox hears it too: its next sync would bring the
           unread marks back, and with them the chat's unread count (the old endpoint stays as it was). */
        if (chat && outcome.read() != null) echoRead(List.of(outcome.read()));
        return outcome;
    }

    /**
     * Round 9 (be-build.md 7.2 S2): an answer as it is to leave, in the caller's transaction: every refusal and every
     * choice is made here. replyToMessageId: the mail answered, already checked to stand in this conversation (null:
     * the conversation's newest mail at this moment, as the old endpoints always did); it fixes the quote, the reply
     * headers and the usual recipients (decision 6: its sender, or the Reply-To it names, with everyone else of it in
     * copy; after a mail of ours the same people again). to null: those usual recipients (cc null: its usual copies;
     * else the copies named, without the To). choice null: the old endpoint (the mailbox's own address). The subject
     * is the conversation's with a reply mark, or with replyToMessageId that mail's own. bcc: never filled in here; an
     * address already in To or Cc is not sent a blind copy too. signature: FULL, NAME, NONE, or AUTO (FULL when the
     * conversation holds no mail of ours yet, else NAME).
     */
    SendPlan planAnswer(long threadId, Long replyToMessageId, List<RemoteMail.Address> to, List<RemoteMail.Address> cc,
                        List<RemoteMail.Address> bcc, SenderChoice choice, ActorRef who, String me, String body,
                        boolean quote, String signature) {
        InboxThreadEntity thread;
        try {
            thread = visibleThread(threadId, me);
        } catch (NotFoundException gone) {
            throw new InboxRefusal(404, InboxCodes.THREAD_GONE, gone.getMessage());
        }
        InboxMailboxEntity mailbox = sendableMailbox(thread.mailboxId, me);
        InboxMessageEntity answered = replyToMessageId == null ? newestOf(thread.id) : InboxMessageEntity.findById(replyToMessageId);
        if (replyToMessageId != null && (answered == null || !answered.threadId.equals(thread.id))) {
            throw new InboxRefusal(404, InboxCodes.REPLY_TARGET_GONE, "Het bericht waarop je antwoordt bestaat niet meer.");
        }
        List<RemoteMail.Address> sendTo = to;
        List<RemoteMail.Address> sendCc = cc;
        if (sendTo == null) {
            Recipients usual = replyRecipients(thread, answered == null ? null : MailHead.of(answered), store.own());
            sendTo = sendable(usual.to(), Set.of());
            if (sendTo.isEmpty()) throw refused(InboxCodes.NO_RECIPIENT, "Kies eerst een adres.");
            Set<String> taken = sendTo.stream().map(RemoteMail.Address::email).collect(Collectors.toSet());
            sendCc = sendCc == null ? sendable(usual.cc(), taken)
                    : sendCc.stream().filter(address -> !taken.contains(address.email())).toList();
        }
        From from;
        if (choice == null) {
            from = new From(mailbox.email, fromName(mailbox, who));
        } else {
            String wrote = replyToMessageId != null && InboxMessageEntity.IN.equals(answered.direction)
                    ? wroteTo(mailbox, answered.toJson, answered.ccJson) : null;
            from = chosenSender(mailbox, choice.address() == null || choice.address().isBlank()
                    ? defaultSender(mailbox, wrote != null ? wrote : wroteTo(mailbox, thread.id), me) : choice.address(), who);
        }
        /* Round 9 (be-legs, 9.1 L5): a part of a conversation filed per correspondent answers with the own subject of
           the mail answered, its newest by default (a part can start at "Fwd:"); a whole conversation as always. */
        boolean ownSubject = replyToMessageId != null || thread.leg != null;
        String subject = ThreadStore.replySubject(!ownSubject || answered == null || answered.subject == null
                || answered.subject.isBlank() ? thread.subject : answered.subject.strip());
        String kind = SendPlan.AUTO.equals(signature)
                ? (InboxMessageEntity.count("threadId = ?1 and direction = ?2", thread.id, InboxMessageEntity.OUT) == 0
                        ? SendPlan.FULL : SendPlan.NAME)
                : signature;
        return new SendPlan(mailbox.id, from.email(), from.name(), sendTo, sendCc, blind(bcc, sendTo, sendCc), subject,
                thread.id, answered == null ? null : answered.id, quote, kind, body, null, null, null);
    }

    /** A conversation's newest mail; null for one without mail. */
    static InboxMessageEntity newestOf(long threadId) {
        return InboxMessageEntity.<InboxMessageEntity>find("threadId = ?1 order by sentAt desc, id desc", threadId).firstResult();
    }

    /** The blind copies as typed, without the addresses that get the mail in To or Cc anyway. */
    private static List<RemoteMail.Address> blind(List<RemoteMail.Address> bcc, List<RemoteMail.Address> to,
                                                  List<RemoteMail.Address> cc) {
        if (bcc == null || bcc.isEmpty()) return List.of();
        Set<String> taken = new HashSet<>();
        to.forEach(address -> taken.add(address.email()));
        cc.forEach(address -> taken.add(address.email()));
        return bcc.stream().filter(address -> !taken.contains(address.email())).toList();
    }

    /** The sender asked for when this mailbox can send as it; else the refusal with its code (sender() would refuse it). */
    From chosenSender(InboxMailboxEntity mailbox, String address, ActorRef who) {
        if (InboxSenders.find(mailbox, json, address) == null) {
            throw refused(InboxCodes.SENDER_NOT_ALLOWED, "Vanaf dit adres kan deze mailbox niet versturen.");
        }
        return sender(mailbox, address, who);
    }

    /**
     * Round 9 (be-build.md 7.2 S2): the mail a plan comes to. It reads the mail answered as it is stored now (the
     * quote, In-Reply-To, References) and renders the signature for the selected sender. A plan that answers a mail
     * needs a transaction; a new conversation reads nothing. messageId: the Message-ID it leaves with (the outbox's);
     * null: the mail library makes one up, as for every mail before round 9. The plan's names of the recipients are for
     * the screen only: the addresses leave without them, as they always did.
     */
    RemoteMail.Outgoing compose(SendPlan plan, InboxMailboxEntity mailbox, List<RemoteMail.File> files, String messageId) {
        InboxThreadEntity thread = plan.threadId() == null ? null : InboxThreadEntity.findById(plan.threadId());
        InboxMessageEntity answered = plan.replyToMessageId() == null ? null
                : InboxMessageEntity.findById(plan.replyToMessageId());
        InboxMessageEntity passed = plan.forwardOfMessageId() == null ? null
                : InboxMessageEntity.findById(plan.forwardOfMessageId());
        return composeResolved(plan, mailbox, files, messageId, thread, answered, passed);
    }

    /** Both the outbox and direct sends use the same signed text above the optional quote. */
    RemoteMail.Outgoing composeResolved(SendPlan plan, InboxMailboxEntity mailbox, List<RemoteMail.File> files,
                                        String messageId, InboxThreadEntity thread, InboxMessageEntity answered,
                                        InboxMessageEntity passed) {
        var signature = signatures.forMail(plan, mailbox, thread, answered);
        String text = textBody(plan.body(), signature.text());
        String html = "<div dir=\"ltr\">" + MailHtml.paragraphs(plan.body()) + signature.html() + "</div>";
        if (plan.forwardOfMessageId() != null) {
            if (passed == null || passed.bodyFetchedAt == null) {
                throw refused(InboxCodes.NOT_SENT, "Het bericht dat je doorstuurt bestaat niet meer.");
            }
            String note = text.strip();
            text = (note.isEmpty() ? "" : note + "\n\n") + forwardText(passed);
            html += forwardHtml(passed);
        } else if (plan.quote() && answered != null) {
            text += "\n\n" + quoteText(answered);
            html += quoteHtml(answered);
        }
        String references = answered == null ? null : (nullToEmpty(answered.referencesHeader) + " "
                + nullToEmpty(answered.rfcMessageId)).strip();
        return new RemoteMail.Outgoing(plan.fromName(), plan.fromEmail(), bare(plan.to()), bare(plan.cc()), bare(plan.bcc()),
                plan.subject(), text, html, files, answered == null ? null : answered.rfcMessageId,
                references == null || references.isBlank() ? null : references,
                thread == null || SalesMailArchive.local(thread.remoteId) ? null : thread.remoteId,
                messageId);
    }

    /**
     * What stands under the typed text: the mailbox's signature (FULL, today's), the sender's name on its own line
     * (NAME; left out when the text already ends with it), or nothing (NONE).
     */
    static String signatureText(SendPlan plan, InboxMailboxEntity mailbox) {
        return switch (plan.signature()) {
            case SendPlan.NONE -> null;
            case SendPlan.NAME -> {
                String name = plan.fromName() == null ? "" : plan.fromName().strip();
                yield name.isEmpty() || endsWith(plan.body(), name) ? null : name;
            }
            default -> mailbox.signatureText;
        };
    }

    /** Whether the last line with words of a text ends with this name (any case). */
    private static boolean endsWith(String text, String name) {
        if (text == null) return false;
        String[] lines = text.strip().split("\n");
        String last = lines.length == 0 ? "" : lines[lines.length - 1].strip().toLowerCase(Locale.ROOT);
        return last.endsWith(name.toLowerCase(Locale.ROOT));
    }

    /** A refusal of the mail app with its code (be-contract.md 4.9) and the sentence it always had. */
    static InboxRefusal refused(String code, String message) {
        return new InboxRefusal(code, message);
    }

    /**
     * The addresses of a conversation's usual recipients that a mail can go to, none of those already taken. Each keeps
     * the name its mail gave it (round 9: an outbox item shows exactly who gets it by name, as reply-defaults does);
     * compose leaves names out of what leaves, so the mail itself is the one it always was.
     */
    private static List<RemoteMail.Address> sendable(List<Address> usual, Set<String> taken) {
        List<RemoteMail.Address> result = new ArrayList<>();
        Set<String> seen = new HashSet<>(taken);
        for (Address address : usual) {
            String email = MailAddresses.validRecipient(address.email());
            String name = address.name() == null || address.name().isBlank() ? null : address.name().strip();
            if (email != null && seen.add(email) && result.size() < MAX_RECIPIENTS) result.add(new RemoteMail.Address(name, email));
        }
        return result;
    }

    /** Addresses as they leave: the address alone, as every mail of the mail app before round 9 (no display name). */
    private static List<RemoteMail.Address> bare(List<RemoteMail.Address> addresses) {
        return addresses.stream().map(address -> new RemoteMail.Address(null, address.email())).toList();
    }

    public ThreadDetail compose(ComposeInput input, List<Upload> uploads) {
        if (input == null) throw new BadRequestException("Er ontbreekt een bericht.");
        if (input.mailboxId() == null) throw new BusinessRuleException("Kies de mailbox om uit te versturen.");
        String me = me();
        ActorRef who = actor.current();
        List<RemoteMail.Address> to = recipients(input.to(), true);
        List<RemoteMail.Address> cc = recipients(input.cc(), false);
        List<RemoteMail.File> files = files(uploads);
        String body = body(input.body(), files);
        String subject = subject(input.subject());
        InboxDirectory.Party party = null;
        if (input.party() != null && input.party().type() != null && input.party().id() != null) {
            party = existingParty(partyType(input.party().type()), input.party().id());
        }
        InboxMailboxEntity mailbox = QuarkusTransaction.requiringNew().call(() -> sendableMailbox(input.mailboxId(), me));
        SendPlan plan = new SendPlan(mailbox.id, mailbox.email, fromName(mailbox, who), to, cc, List.of(), subject, null, null,
                false, SendPlan.FULL, body, party == null ? null : party.type(), party == null ? null : party.id(), null);
        Outcome outcome = start(plan, mailbox, files, party, me);
        return QuarkusTransaction.requiringNew().call(() -> buildDetail(outcome.threadId(), me));
    }

    /**
     * A new conversation as a chat asks for it. mailboxId: the mailbox asked for; chatMailboxId: the one the chat's
     * newest conversation sits in; from: the sender asked for; wroteTo: our address the other side last wrote to;
     * to and cc as typed; fallbackTo: who it goes to when nobody typed an address; party: tied to it at once.
     */
    record ChatStart(Long mailboxId, Long chatMailboxId, String from, String wroteTo, List<String> to, String fallbackTo,
                     List<String> cc, String subject, String body, InboxDirectory.Party party) {}

    Outcome startFromChat(ChatStart request, List<Upload> uploads, String mailLanguage) {
        String me = me();
        ActorRef who = actor.current();
        List<RemoteMail.Address> to = startRecipients(request);
        List<RemoteMail.Address> cc = recipients(request.cc(), false);
        List<RemoteMail.File> files = files(uploads);
        String body = body(request.body(), files);
        String subject = subject(request.subject());
        record Chosen(InboxMailboxEntity mailbox, SendPlan plan) {}
        Chosen chosen = QuarkusTransaction.requiringNew().call(() -> {
            SendPlan plan = planStart(request, to, cc, List.of(), subject, body, who, me, SendPlan.FULL)
                    .withMailLanguage(mailLanguage);
            return new Chosen(InboxMailboxEntity.findById(plan.mailboxId()), plan);
        });
        return start(chosen.plan(), chosen.mailbox(), files, request.party(), me);
    }

    /** Who a chat's new conversation goes to: the addresses typed, else the chat's own address (fallbackTo). */
    List<RemoteMail.Address> startRecipients(ChatStart request) {
        if (request.to() == null || request.to().isEmpty()) {
            String usual = MailAddresses.validRecipient(request.fallbackTo());
            if (usual == null) throw refused(InboxCodes.NO_RECIPIENT, "Kies eerst een adres.");
            return List.of(new RemoteMail.Address(null, usual));
        }
        return recipients(request.to(), true);
    }

    /**
     * Round 9 (be-build.md 7.2 S2): a chat's new conversation as it is to leave, in the caller's transaction: the
     * mailbox (the one asked for, else mailboxFor), the sender (the one asked for, else defaultSender), the relation it
     * is linked to at once. to, cc, subject and body already checked; bcc as typed (an address in To or Cc gets no
     * blind copy too). signature: FULL, NAME or NONE (AUTO is FULL here: there is no mail of ours in it yet).
     */
    SendPlan planStart(ChatStart request, List<RemoteMail.Address> to, List<RemoteMail.Address> cc,
                       List<RemoteMail.Address> bcc, String subject, String body, ActorRef who, String me, String signature) {
        boolean asked = request.from() != null && !request.from().isBlank();
        InboxMailboxEntity mailbox = request.mailboxId() != null ? sendableMailbox(request.mailboxId(), me)
                : mailboxFor(request.chatMailboxId(), asked ? request.from() : null, me);
        From from = chosenSender(mailbox, asked ? request.from() : defaultSender(mailbox, request.wroteTo(), me), who);
        InboxDirectory.Party party = request.party();
        return new SendPlan(mailbox.id, from.email(), from.name(), to, cc, blind(bcc, to, cc), subject, null, null, false,
                SendPlan.AUTO.equals(signature) ? SendPlan.FULL : signature, body, party == null ? null : party.type(),
                party == null ? null : party.id(), null);
    }

    /**
     * The mailbox a chat's new conversation leaves from when none was named: the one that can send as the chosen
     * address (the chat's own first), else the chat's own, else the first that can send as the caller's "Mijn
     * afzender" (firstMailbox).
     */
    private InboxMailboxEntity mailboxFor(Long chatMailboxId, String from, String me) {
        List<InboxMailboxEntity> visible = visibleMailboxes(me);
        List<InboxMailboxEntity> connected = visible.stream()
                .filter(box -> InboxMailboxEntity.CONNECTED.equals(box.status)).toList();
        if (connected.isEmpty()) {
            throw visible.isEmpty() ? refused(InboxCodes.NO_MAILBOX, "Er is nog geen mailbox gekoppeld.")
                    : refused(InboxCodes.RECONNECT, "Deze mailbox moet opnieuw gekoppeld worden voor er mail kan vertrekken.");
        }
        InboxMailboxEntity ofChat = connected.stream().filter(box -> box.id.equals(chatMailboxId)).findFirst().orElse(null);
        if (from == null) return ofChat != null ? ofChat : firstMailbox(connected, me);
        if (ofChat != null && InboxSenders.find(ofChat, json, from) != null) return ofChat;
        for (InboxMailboxEntity box : connected) if (InboxSenders.find(box, json, from) != null) return box;
        throw refused(InboxCodes.SENDER_NOT_ALLOWED, "Vanaf dit adres kan deze mailbox niet versturen.");
    }

    /**
     * The mailbox mail leaves from when nothing ties it to one (a chat without mail): the first of these connected
     * mailboxes that can send as the caller's "Mijn afzender", else the first; null when there is none. So the first
     * mail to someone new leaves from the address the staff member chose, whichever of their mailboxes has it.
     */
    InboxMailboxEntity firstMailbox(List<InboxMailboxEntity> connected, String me) {
        if (connected.isEmpty()) return null;
        String preferred = preferredSender(me);
        if (preferred != null) {
            for (InboxMailboxEntity box : connected) if (InboxSenders.find(box, json, preferred) != null) return box;
        }
        return connected.get(0);
    }

    /** The caller's "Mijn afzender" as InboxSendAs keeps it; null when they chose none. */
    private static String preferredSender(String me) {
        InboxSettingEntity mine = InboxSettingEntity.findById(InboxSendAs.preferredKey(me));
        return mine == null || mine.value == null || mine.value.isBlank() ? null : mine.value.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * A new conversation leaves (the old endpoints: composed, sent and stored in one go); party: tied to it at once, as
     * a link made by hand. A new conversation's compose reads nothing, so no transaction is open while Google answers.
     */
    private Outcome start(SendPlan plan, InboxMailboxEntity mailbox, List<RemoteMail.File> files, InboxDirectory.Party party,
                          String me) {
        RemoteMail.Outgoing mail = compose(plan, mailbox, files, null);
        RemoteMail.Sent sent = send(mailbox, mail);
        return afterSendSafely(() -> retryOnUniqueViolation(() ->
                afterSend(mailbox, sent, null, InboxThreadEntity.WAITING, null, party, me, plan.subject())));
    }

    /** A typed subject on one line; a new conversation needs one, and it has its length. */
    static String subject(String typed) {
        String subject = typed == null ? "" : typed.replaceAll("[\\r\\n]+", " ").strip();
        if (subject.isEmpty()) throw new BusinessRuleException("Vul een onderwerp in.");
        if (subject.length() > MAX_SUBJECT_CHARS) throw refused(InboxCodes.SUBJECT_TOO_LONG, "Het onderwerp is te lang.");
        return subject;
    }

    /* ---------------------------------------------------------- senders */

    /**
     * The identity a mail leaves as: one of the mailbox's senders (Gmail puts its primary address in place of any
     * other From), with the name that stands beside it. The mailbox's own address keeps the name set for it in the
     * mail app; another identity brings its own; without one it is today's rule.
     */
    From sender(InboxMailboxEntity mailbox, String address, ActorRef who) {
        InboxSenders.Sender identity = InboxSenders.find(mailbox, json, address);
        if (identity == null) throw new BusinessRuleException("Vanaf dit adres kan deze mailbox niet versturen.");
        boolean named = mailbox.displayName != null && !mailbox.displayName.isBlank();
        if (identity.primary() && named) return new From(identity.email(), mailbox.displayName.strip());
        String own = identity.name() == null ? "" : identity.name().replaceAll("[\\r\\n\"<>]+", " ").strip();
        return new From(identity.email(), own.isEmpty() ? fromName(mailbox, who) : own);
    }

    /**
     * The sender a mail starts with when nobody chose one: the address the other side wrote to, else the staff
     * member's own choice ("Mijn afzender", kept by InboxSendAs), else the identity Gmail itself sends from, else the
     * mailbox's address. The first two only when this mailbox can send as them.
     */
    String defaultSender(InboxMailboxEntity mailbox, String wroteTo, String me) {
        List<InboxSenders.Sender> senders = InboxSenders.of(mailbox, json);
        String usual = identityOf(senders, wroteTo);
        if (usual != null) return usual;
        String chosen = identityOf(senders, preferredSender(me));
        if (chosen != null) return chosen;
        for (InboxSenders.Sender sender : senders) if (sender.isDefault()) return sender.email();
        return senders.isEmpty() ? mailbox.email : senders.get(0).email();
    }

    private static String identityOf(List<InboxSenders.Sender> senders, String address) {
        if (address == null || address.isBlank()) return null;
        String wanted = address.strip().toLowerCase(Locale.ROOT);
        for (InboxSenders.Sender sender : senders) if (sender.email().equals(wanted)) return sender.email();
        return null;
    }

    /** Our address the other side wrote to in a conversation's newest incoming mail, when the mailbox can send as it. */
    String wroteTo(InboxMailboxEntity mailbox, long threadId) {
        List<Object[]> newest = em.createQuery("select m.toJson, m.ccJson from InboxMessageEntity m where m.threadId = :id"
                        + " and m.direction = 'IN' order by m.sentAt desc, m.id desc", Object[].class)
                .setParameter("id", threadId).setMaxResults(1).getResultList();
        return newest.isEmpty() ? null : wroteTo(mailbox, (String) newest.get(0)[0], (String) newest.get(0)[1]);
    }

    /** The first address of a mail's To and Cc that is one of the mailbox's senders; null when none is. */
    String wroteTo(InboxMailboxEntity mailbox, String toJson, String ccJson) {
        List<InboxSenders.Sender> senders = InboxSenders.of(mailbox, json);
        List<RemoteMail.Address> addressed = new ArrayList<>(MailAddresses.fromJson(json, toJson));
        addressed.addAll(MailAddresses.fromJson(json, ccJson));
        for (RemoteMail.Address address : addressed) {
            String identity = identityOf(senders, address.email());
            if (identity != null) return identity;
        }
        return null;
    }

    /* ---------------------------------------------- the ERP's customer mail */

    /**
     * An ERP customer mail (a quote, an invoice, a cancellation, a website order mail; MailboxRoute) sent through the
     * mailbox chosen for it and kept as a conversation with the document's customer, so the customer's answer lands in
     * it. False when no mailbox is chosen, or it cannot take the mail now (not connected; test mode and not the example
     * mailbox): the ERP then sends it the way it always did. A send that was tried and failed throws, in the ERP's
     * words: the document is then not marked as sent, and nothing is sent twice. Once the mail left, keeping it never
     * fails the ERP: the next sync brings it.
     */
    public boolean sendForErp(be.enrosed.shared.mail.MailboxRoute.Outgoing erp, boolean testMode) {
        if (erp == null) return false;
        String subject = erp.subject() == null || erp.subject().isBlank() ? ThreadStore.NO_SUBJECT
                : erp.subject().replaceAll("[\\r\\n]+", " ").strip();
        /* The conversation an earlier mail of the same document started, continued when the subject is the same. */
        record Earlier(long threadId, String threadRemoteId, String inReplyTo, String references) {}
        record Chosen(InboxMailboxEntity mailbox, Long documentId, Long customerId, Earlier earlier) {}
        Chosen chosen = QuarkusTransaction.requiringNew().call(() -> {
            InboxMailboxEntity mailbox = InboxMailboxEntity.find("erpSender = true").firstResult();
            if (mailbox == null) return null;
            Long documentId = erp.documentId();
            Long customerId = erp.customerId();
            if (documentId == null) {
                /* A website order mail knows only its number (and the document is stored by then). */
                Object[] document = documentByNumber(erp.documentNumber());
                if (document != null) {
                    documentId = ((Number) document[0]).longValue();
                    if (document[1] != null) customerId = ((Number) document[1]).longValue();
                }
            }
            Earlier earlier = null;
            if (documentId != null) {
                InboxMessageEntity before = InboxMessageEntity.<InboxMessageEntity>find(
                        "mailboxId = ?1 and erpDocumentId = ?2 order by sentAt desc, id desc", mailbox.id, documentId).firstResult();
                InboxThreadEntity thread = before == null ? null : InboxThreadEntity.findById(before.threadId);
                if (thread != null && !SalesMailArchive.local(thread.remoteId)
                        && ThreadStore.replySubject(thread.subject).equalsIgnoreCase(ThreadStore.replySubject(subject))) {
                    InboxMessageEntity newest = InboxMessageEntity.<InboxMessageEntity>find(
                            "threadId = ?1 order by sentAt desc, id desc", thread.id).firstResult();
                    String references = newest == null ? null
                            : (nullToEmpty(newest.referencesHeader) + " " + nullToEmpty(newest.rfcMessageId)).strip();
                    earlier = new Earlier(thread.id, thread.remoteId, newest == null ? null : newest.rfcMessageId,
                            references == null || references.isBlank() ? null : references);
                }
            }
            return new Chosen(mailbox, documentId, customerId, earlier);
        });
        if (chosen == null) return false;
        InboxMailboxEntity mailbox = chosen.mailbox();
        if (!InboxMailboxEntity.CONNECTED.equals(mailbox.status)) {
            LOG.warnf("Inbox: klantmail voor %s niet via mailbox %d (niet gekoppeld); het ERP verstuurt ze zelf",
                    erp.documentNumber(), mailbox.id);
            return false;
        }
        if (testMode && !mailbox.isDemo()) {
            LOG.warnf("Inbox: testmodus - klantmail voor %s niet via mailbox %d; hier neemt alleen de voorbeeldmailbox ze",
                    erp.documentNumber(), mailbox.id);
            return false;
        }
        List<RemoteMail.Address> to = erpAddresses(erp.to(), Set.of());
        if (to.isEmpty()) return false;
        Set<String> taken = new HashSet<>();
        to.forEach(address -> taken.add(address.email()));
        List<RemoteMail.Address> cc = erpAddresses(erp.cc(), taken);
        cc.forEach(address -> taken.add(address.email()));
        List<RemoteMail.Address> bcc = erpAddresses(erp.bcc(), taken);
        List<RemoteMail.File> files = erp.attachments() == null ? List.of() : erp.attachments().stream()
                .map(file -> new RemoteMail.File(file.fileName(), file.contentType(), file.content())).toList();
        String fromName = mailbox.displayName != null && !mailbox.displayName.isBlank() ? mailbox.displayName.strip() : "Enrosed";
        String html = erp.html() == null ? "" : erp.html();
        Earlier earlier = chosen.earlier();
        RemoteMail.Outgoing mail = new RemoteMail.Outgoing(fromName, mailbox.email, to, cc, bcc, subject,
                MailHtml.plainTextOf(html), html, files, earlier == null ? null : earlier.inReplyTo(),
                earlier == null ? null : earlier.references(), earlier == null ? null : earlier.threadRemoteId());
        RemoteMail.Sent sent;
        try {
            /* No database transaction of the ERP stays open while Google answers. */
            sent = QuarkusTransaction.suspendingExisting().call(() -> providers.of(mailbox).send(mailbox, mail));
        } catch (GmailException failure) {
            providers.failed(mailbox.id, failure);
            if (failure.maybeDelivered()) {
                throw new BusinessRuleException("De mail via " + mailbox.email + " is mogelijk toch vertrokken. Kijk in Mail bij "
                        + "deze klant voor je opnieuw verstuurt; het document is niet als verzonden gemarkeerd.");
            }
            if (failure.needsReconnect()) {
                throw new BusinessRuleException("De koppeling van " + mailbox.email + " met Google is verlopen; de mail is niet "
                        + "vertrokken. Koppel de mailbox opnieuw in Mail › Mailboxen, of zet daar het versturen van offertes en "
                        + "facturen uit.");
            }
            throw new BusinessRuleException("Versturen via " + mailbox.email + " is mislukt; de mail is niet vertrokken. "
                    + "Probeer het zo opnieuw.");
        }
        String me = erpActor();
        try {
            InboxDirectory.Party party = null;
            if (chosen.customerId() != null) {
                party = directory.party(InboxDirectory.CUSTOMER, chosen.customerId());
                if (party == null) {
                    directory.invalidate();
                    party = directory.party(InboxDirectory.CUSTOMER, chosen.customerId());
                }
            }
            InboxDirectory.Party customer = party;
            Long knownThread = earlier == null ? null : earlier.threadId();
            retryOnUniqueViolation(() -> afterSend(mailbox, sent, knownThread,
                    erp.awaitAnswer() ? InboxThreadEntity.WAITING : InboxThreadEntity.DONE, null, customer, me, subject));
            if (chosen.documentId() != null) {
                QuarkusTransaction.requiringNew().run(() -> {
                    int linked = InboxMessageEntity.update("erpDocumentId = ?1 where mailboxId = ?2 and remoteId = ?3",
                            chosen.documentId(), mailbox.id, sent.messageRemoteId());
                    if (linked > 0 && chosen.customerId() != null) {
                        SalesMailArchive.showCustomerChat(chosen.customerId(), Instant.now());
                    }
                });
            }
        } catch (RuntimeException storeFailed) {
            LOG.warnf("Inbox: klantmail voor %s vertrok via mailbox %d maar staat nog niet in de mail-app (%s)",
                    erp.documentNumber(), mailbox.id, storeFailed.getClass().getSimpleName());
        }
        return true;
    }

    /** The document's id and customer by its number, or null. */
    @SuppressWarnings("unchecked")
    Object[] documentByNumber(String number) {
        if (number == null || number.isBlank()) return null;
        List<Object[]> rows = em.createNativeQuery(
                "select id, customerid from sales_order where number = :number and deleted_at is null")
                .setParameter("number", number.strip()).setMaxResults(1).getResultList();
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The addresses in an ERP address field ("a@x.be; b@y.nl"), valid ones only, none of those already taken. */
    private static List<RemoteMail.Address> erpAddresses(String field, Set<String> taken) {
        List<RemoteMail.Address> result = new ArrayList<>();
        if (field == null || field.isBlank()) return result;
        Set<String> seen = new HashSet<>(taken);
        for (String piece : field.split("[;,\\s]+")) {
            String email = MailAddresses.validRecipient(piece);
            if (email != null && seen.add(email)) result.add(new RemoteMail.Address(null, email));
        }
        return result;
    }

    /** Who sent it from the ERP; null for the system (a website order mail sent after the customer ordered). */
    String erpActor() {
        try {
            ActorRef current = actor.current();
            if (current == null || current.username() == null || ActorRef.SYSTEM.username().equals(current.username())) return null;
            return current.username();
        } catch (RuntimeException outsideARequest) {
            return null;
        }
    }

    /** Sending is refused in Dutch (409) when the mailbox is unknown, not visible or not connected. */
    InboxMailboxEntity sendableMailbox(Long mailboxId, String me) {
        InboxMailboxEntity mailbox = mailboxId == null ? null : InboxMailboxEntity.findById(mailboxId);
        if (mailbox == null || !visibleTo(mailbox, me)) {
            throw refused(InboxCodes.MAILBOX_GONE, "Deze mailbox bestaat niet (meer) of je mag er niet uit versturen.");
        }
        if (!InboxMailboxEntity.CONNECTED.equals(mailbox.status)) {
            throw refused(InboxCodes.RECONNECT, "Deze mailbox moet opnieuw gekoppeld worden voor er mail kan vertrekken.");
        }
        return mailbox;
    }

    /** The old endpoints' one Gmail call: a refusal keeps the sentence it always had and gains its code (S1). */
    private RemoteMail.Sent send(InboxMailboxEntity mailbox, RemoteMail.Outgoing mail) {
        try {
            return providers.of(mailbox).send(mailbox, mail);
        } catch (GmailException failure) {
            providers.failed(mailbox.id, failure);
            String code = sendFailure(failure);
            if (InboxCodes.MAYBE_SENT.equals(code)) {
                /* A timeout, a broken connection after the request went out, or a 5xx: Google may have sent it. */
                throw refused(code, "De mail is mogelijk toch vertrokken. Kijk in Verzonden voor je opnieuw verstuurt.");
            }
            if (InboxCodes.RECONNECT.equals(code)) {
                throw refused(code, "De koppeling met Google is verlopen; de mail is niet vertrokken. "
                        + "Koppel de mailbox opnieuw en verstuur dan.");
            }
            throw refused(InboxCodes.RATE_LIMITED.equals(code) ? code : InboxCodes.NOT_SENT,
                    "Versturen is mislukt; de mail is niet vertrokken. Probeer het zo opnieuw.");
        }
    }

    /**
     * Round 9 (be-build.md 7.2 S1): what a GmailException of a send comes to, in one place. Only an answer that says
     * the mail did not leave is a failure; anything that may have reached Google is MAYBE_SENT. NOT_FOUND: Google does
     * not know the conversation (removed from the mailbox): THREAD_GONE (the old endpoint calls it NOT_SENT).
     */
    static String sendFailure(GmailException failure) {
        if (failure.maybeDelivered()) return InboxCodes.MAYBE_SENT;
        if (failure.needsReconnect()) return InboxCodes.RECONNECT;
        if (failure.code() == GmailException.Code.RATE_LIMITED) return InboxCodes.RATE_LIMITED;
        if (failure.code() == GmailException.Code.NOT_FOUND) return InboxCodes.THREAD_GONE;
        return InboxCodes.NOT_SENT;
    }

    /** After a send that worked, storing must not turn the answer into an error: the mail left either way. */
    private Outcome afterSendSafely(java.util.function.Supplier<Outcome> work) {
        try {
            return work.get();
        } catch (BusinessRuleException | NotFoundException expected) {
            throw expected;
        } catch (RuntimeException storeFailed) {
            LOG.warnf("Inbox: verstuurde mail niet meteen opgeslagen (%s)", storeFailed.getClass().getSimpleName());
            throw refused(InboxCodes.SENT_NOT_STORED, "De mail is verstuurd; het gesprek verschijnt bij de volgende synchronisatie.");
        }
    }

    /** The sync may store the same new message in the same moment; a second try in a new transaction reads it. */
    static Outcome retryOnUniqueViolation(java.util.function.Supplier<Outcome> work) {
        try {
            return QuarkusTransaction.requiringNew().call(work::get);
        } catch (RuntimeException first) {
            if (!ThreadStore.uniqueViolation(first)) throw first;
            return QuarkusTransaction.requiringNew().call(work::get);
        }
    }

    Outcome afterSend(InboxMailboxEntity mailbox, RemoteMail.Sent sent, Long knownThreadId, String state,
                      LocalDate followUpOn, InboxDirectory.Party party, String me, String subject) {
        Long threadId = knownThreadId;
        // A reply to a local copy starts a real provider thread. Never apply the reply to the copy on a failed read.
        InboxThreadEntity local = knownThreadId == null ? null : InboxThreadEntity.findById(knownThreadId);
        if (local != null && SalesMailArchive.local(local.remoteId)) {
            threadId = null;
            if (party == null && local.partyId != null) party = directory.party(local.partyType, local.partyId);
        }
        List<Long> added = new ArrayList<>();
        if (sent.thread() != null) {
            ThreadStore.Stored stored = store.store(mailbox, sent.thread(), ThreadStore.Origin.SEND);
            if (!stored.removed() && stored.threadId() != null) {
                threadId = stored.threadId();
                for (InboxMessageEntity row : stored.added()) added.add(row.id);
            }
        }
        InboxMessageEntity message = InboxMessageEntity.find("mailboxId = ?1 and remoteId = ?2", mailbox.id,
                sent.messageRemoteId()).firstResult();
        /* Round 9 (be-legs, 9.1 L3): the conversation is the row the sent mail stands in, which with filing per
           correspondent is the part of the person it went to (one row per Gmail conversation otherwise: the same). */
        if (threadId != null && message != null && message.threadId != null) threadId = message.threadId;
        if (threadId == null) {
            throw refused(InboxCodes.SENT_NOT_STORED, "De mail is verstuurd; het gesprek verschijnt bij de volgende synchronisatie.");
        }
        InboxThreadEntity thread = InboxThreadEntity.findById(threadId);
        if (thread == null) throw new NotFoundException("Gesprek", threadId);
        if (message != null) {
            message.sentBy = me;
            /* The sync may have stored it a moment before this did: it is still the mail this send added. */
            if (!added.contains(message.id)) added.add(message.id);
        }
        applyState(thread, state, followUpOn, me);
        if (thread.assignee == null) thread.assignee = me;
        List<String> read = new ArrayList<>();
        for (InboxMessageEntity row : InboxMessageEntity.<InboxMessageEntity>list("threadId = ?1 and unread = true", threadId)) {
            row.unread = false;
            row.labels = ThreadStore.withLabel(row.labels, "UNREAD", false);
            read.add(row.remoteId);
        }
        thread.unread = false;
        if (party != null) {
            thread.partyType = party.type();
            thread.partyId = party.id();
            thread.linkSource = InboxThreadEntity.LINK_MANUAL;
            thread.kind = InboxThreadEntity.CONVERSATION;
        }
        if (activity != null && activity.isResolvable()) {
            /* A private mailbox shows nothing of its mail in the company-wide Logboek, not even the subject. */
            String label = InboxMailboxEntity.OWNER.equals(mailbox.visibility) ? "Privé-mailbox" : ThreadStore.cut(subject, 255);
            activity.get().record("MAIL_SENT", ENTITY, String.valueOf(threadId), label, "Mail verstuurd");
        }
        return new Outcome(threadId, added, read.isEmpty() ? null : new Echo(mailbox, thread.remoteId, read, thread.lastInboundAt));
    }

    /** Typed addresses, each once (any case), at most 50; required: at least one. Refusals carry their code (S1). */
    static List<RemoteMail.Address> recipients(List<String> typed, boolean required) {
        List<RemoteMail.Address> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (typed != null) {
            for (String value : typed) {
                if (value == null || value.isBlank()) continue;
                String email = MailAddresses.validRecipient(value);
                if (email == null) throw refused(InboxCodes.ADDRESS_INVALID, "Een van de adressen is ongeldig. Kijk de adressen na.");
                if (seen.add(email)) result.add(new RemoteMail.Address(null, email));
            }
        }
        if (required && result.isEmpty()) throw refused(InboxCodes.NO_RECIPIENT, "Vul minstens één geldig adres in bij Aan.");
        if (result.size() > MAX_RECIPIENTS) {
            throw refused(InboxCodes.TOO_MANY_RECIPIENTS, "Te veel adressen voor één mail (hoogstens 50).");
        }
        return result;
    }

    static List<RemoteMail.File> files(List<Upload> uploads) {
        List<RemoteMail.File> files = new ArrayList<>();
        long total = 0;
        if (uploads != null) {
            for (Upload upload : uploads) {
                if (upload == null || upload.bytes() == null) continue;
                total += upload.bytes().length;
                if (total > MAX_ATTACHMENT_BYTES) {
                    throw refused(InboxCodes.FILES_TOO_LARGE, "Bijlagen mogen samen hoogstens 25 MB zijn.");
                }
                files.add(new RemoteMail.File(fileName(upload.fileName()), mimeType(upload.mimeType()), upload.bytes()));
            }
        }
        return files;
    }

    /** The typed text (line ends normalised, trimmed): at most 100,000 characters, not empty without a file. */
    static String body(String body, List<RemoteMail.File> files) {
        String text = body == null ? "" : body.replace("\r\n", "\n").strip();
        if (text.length() > MAX_BODY_CHARS) throw refused(InboxCodes.BODY_TOO_LONG, "Het bericht is te lang.");
        if (text.isEmpty() && files.isEmpty()) {
            throw refused(InboxCodes.EMPTY, "Schrijf een bericht of voeg een bijlage toe.");
        }
        return text;
    }

    static String fileName(String name) {
        String base = name == null ? "" : name.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}\"]", "").strip();
        if (base.isEmpty()) base = "bijlage";
        return base.length() > 200 ? base.substring(base.length() - 200) : base;
    }

    private static final Set<String> SERVED_TYPES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp", "application/pdf");

    /** A mail's own word for its type is only kept for pictures and PDF; svg, html and the rest download as bytes. */
    static String downloadType(String stored) {
        String type = mimeType(stored);
        return SERVED_TYPES.contains(type) ? type : "application/octet-stream";
    }

    static String mimeType(String type) {
        String value = type == null ? "" : type.strip().toLowerCase(Locale.ROOT);
        int semicolon = value.indexOf(';');
        if (semicolon >= 0) value = value.substring(0, semicolon).strip();
        return value.matches("^[a-z0-9.+-]+/[a-z0-9.+-]+$") ? value : "application/octet-stream";
    }

    String fromName(InboxMailboxEntity mailbox, ActorRef who) {
        if (mailbox.displayName != null && !mailbox.displayName.isBlank()) return mailbox.displayName.strip();
        return who.displayName();
    }

    private static String textBody(String body, String signature) {
        StringBuilder text = new StringBuilder(body);
        if (signature != null && !signature.isBlank()) text.append("\n\n").append(signature.strip());
        return text.toString();
    }

    private static String attribution(InboxMessageEntity quoted) {
        String when = DateTimeFormatter.ofPattern("EEE d MMM yyyy 'om' HH:mm", DUTCH)
                .format(quoted.sentAt.atZone(ZONE)).replace(".", "");
        String who = quoted.fromName == null || quoted.fromName.isBlank()
                ? "<" + quoted.fromEmail + ">" : quoted.fromName + " <" + quoted.fromEmail + ">";
        return "Op " + when + " schreef " + who + ":";
    }

    private static String quoteText(InboxMessageEntity quoted) {
        String original = quoted.bodyText == null ? MailHtml.unescape(quoted.snippet) : quoted.bodyText
                + (quoted.quotedText == null ? "" : "\n\n" + quoted.quotedText);
        StringBuilder text = new StringBuilder(attribution(quoted)).append('\n');
        for (String line : (original == null ? "" : original).replace("\r\n", "\n").split("\n", -1)) {
            text.append(line.startsWith(">") ? ">" : "> ").append(line).append('\n');
        }
        return text.toString().stripTrailing();
    }

    private static String quoteHtml(InboxMessageEntity quoted) {
        String inner;
        if (quoted.bodyHtml != null && !quoted.bodyHtml.isBlank()) {
            /* Our own marks and picture references mean nothing outside the ERP. */
            inner = MailHtml.withoutMarks(quoted.bodyHtml);
        } else {
            String text = quoted.bodyText == null ? MailHtml.unescape(quoted.snippet) : quoted.bodyText
                    + (quoted.quotedText == null ? "" : "\n\n" + quoted.quotedText);
            inner = MailHtml.paragraphs(text);
        }
        /* Straight after the signature: no br or empty block in between (it shows as a blank line in every client). */
        return "<div class=\"gmail_quote\"><div dir=\"ltr\" class=\"gmail_attr\">"
                + MailHtml.escape(attribution(quoted)) + "<br></div>"
                + "<blockquote class=\"gmail_quote\" style=\"margin:0 0 0 .8ex;border-left:1px solid #ccc;padding-left:1ex\">"
                + inner + "</blockquote></div>";
    }

    /** Round 9 (S10): the header lines of a mail passed on, as Gmail writes them, in Dutch. */
    private List<String> forwardHead(InboxMessageEntity passed) {
        String when = DateTimeFormatter.ofPattern("EEE d MMM yyyy 'om' HH:mm", DUTCH)
                .format(passed.sentAt.atZone(ZONE)).replace(".", "");
        String who = passed.fromName == null || passed.fromName.isBlank()
                ? "<" + passed.fromEmail + ">" : passed.fromName + " <" + passed.fromEmail + ">";
        List<String> to = new ArrayList<>();
        for (RemoteMail.Address address : MailAddresses.fromJson(json, passed.toJson)) {
            to.add(address.name() == null || address.name().isBlank() ? address.email() : address.name() + " <" + address.email() + ">");
        }
        List<String> lines = new ArrayList<>();
        lines.add("---------- Doorgestuurd bericht ---------");
        lines.add("Van: " + who);
        lines.add("Datum: " + when);
        lines.add("Onderwerp: " + (passed.subject == null ? "" : passed.subject.strip()));
        lines.add("Aan: " + String.join(", ", to));
        return lines;
    }

    /** The plain text of a forward: the header lines, then the mail whole (its own part and what it carried). */
    private String forwardText(InboxMessageEntity passed) {
        String whole = passed.bodyText == null ? MailHtml.unescape(passed.snippet)
                : passed.bodyText + (passed.quotedText == null ? "" : "\n\n" + passed.quotedText);
        return String.join("\n", forwardHead(passed)) + "\n\n" + (whole == null ? "" : whole.strip());
    }

    /** The HTML of a forward: Gmail's own container with the header lines, then the mail whole without any mark of ours. */
    private String forwardHtml(InboxMessageEntity passed) {
        String inner;
        if (passed.bodyHtml != null && !passed.bodyHtml.isBlank()) {
            inner = MailHtml.withoutMarks(passed.bodyHtml);
        } else {
            String whole = passed.bodyText == null ? MailHtml.unescape(passed.snippet)
                    : passed.bodyText + (passed.quotedText == null ? "" : "\n\n" + passed.quotedText);
            inner = MailHtml.paragraphs(whole);
        }
        StringBuilder head = new StringBuilder();
        for (String line : forwardHead(passed)) head.append(MailHtml.escape(line)).append("<br>");
        return "<div class=\"gmail_quote\"><div dir=\"ltr\" class=\"gmail_attr\">" + head + "</div><br><br>" + inner + "</div>";
    }

    /** "Fwd: " in front of a subject, unless it already is a forward's. */
    static String forwardSubject(String subject) {
        String bare = subject == null ? "" : subject.strip();
        if (bare.isEmpty() || ThreadStore.NO_SUBJECT.equals(bare)) return "Fwd:";
        return bare.toLowerCase(Locale.ROOT).matches("^(fwd?|doorst\\.?|tr|wg)\\s*:.*") ? bare : "Fwd: " + bare;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /* ---------------------------------------------------------- attachments */

    public record Download(byte[] bytes, String fileName, String mimeType) {}

    public Download attachment(long id) {
        String me = me();
        record Found(InboxMailboxEntity mailbox, String messageRemoteId, InboxAttachmentEntity attachment) {}
        Found found = QuarkusTransaction.requiringNew().call(() -> {
            InboxAttachmentEntity attachment = InboxAttachmentEntity.findById(id);
            if (attachment == null) throw new NotFoundException("Bijlage", id);
            InboxMessageEntity message = InboxMessageEntity.findById(attachment.messageId);
            InboxMailboxEntity mailbox = message == null ? null : InboxMailboxEntity.findById(message.mailboxId);
            if (mailbox == null || !visibleTo(mailbox, me)) throw new NotFoundException("Bijlage", id);
            return new Found(mailbox, message.remoteId, attachment);
        });
        try {
            byte[] bytes = providers.of(found.mailbox()).attachment(found.mailbox(), found.messageRemoteId(), found.attachment());
            return new Download(bytes, fileName(found.attachment().fileName), downloadType(found.attachment().mimeType));
        } catch (GmailException failure) {
            providers.failed(found.mailbox().id, failure);
            if (failure.code() == GmailException.Code.NOT_FOUND) throw new NotFoundException("Bijlage", id);
            /* Round 9 (be-contract.md 6.2): the same sentence, now with code BUSY. */
            throw new InboxRefusal(InboxCodes.BUSY, "De bijlage kon niet uit de mailbox gelezen worden. Probeer het zo opnieuw.");
        }
    }
}
