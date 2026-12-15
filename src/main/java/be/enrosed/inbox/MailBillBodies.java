package be.enrosed.inbox;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 2026-12-15, categories (BESLUITEN-MAIL 8): the open bills that were stored as headers only (mail of the backfill)
 * get their conversation read, at most 10 a minute, through the same path as opening it (InboxChats.readConversation);
 * MailSortListener then sorts them again with their names, number and amount. Reads what a person would open anyway;
 * marks nothing read; skips a mailbox that waits out a failed sync (SyncBackoff). The log holds counts only.
 */
@ApplicationScoped
public class MailBillBodies {
    private static final Logger LOG = Logger.getLogger(MailBillBodies.class);
    private static final int PER_MINUTE = 10;

    private final EntityManager em;
    private final InboxChats chats;
    private final CategoriesCapability capability;

    @ConfigProperty(name = "enrosed.inbox.sort.enabled", defaultValue = "true") boolean enabled;

    public MailBillBodies(EntityManager em, InboxChats chats, CategoriesCapability capability) {
        this.em = em;
        this.chats = chats;
        this.capability = capability;
    }

    private record Need(long mailboxId, long threadId, String remoteId) {}

    @Scheduled(identity = "inbox-bill-bodies", every = "60s", delayed = "90s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (!enabled || !capability.on()) return;
        try {
            List<Need> needs = QuarkusTransaction.requiringNew().call(this::needs);
            int read = 0;
            int failed = 0;
            for (Need need : needs) {
                InboxMailboxEntity mailbox = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.<InboxMailboxEntity>findById(need.mailboxId()));
                if (mailbox == null || !InboxMailboxEntity.CONNECTED.equals(mailbox.status)
                        || SyncBackoff.waiting(mailbox.syncRetryAt, Instant.now())) continue;
                if (chats.readConversation(mailbox, need.threadId(), need.remoteId())) read++;
                else failed++;
            }
            if (read + failed > 0) LOG.infof("Inbox: %d conversations of open bills read, %d failed", read, failed);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: open bills not read for now (%s)", failure.getClass().getSimpleName());
        }
    }

    /** Up to 10 conversations of open bills with files whose body was never read, newest first, of mailboxes that can be read now. */
    @SuppressWarnings("unchecked")
    private List<Need> needs() {
        List<Object[]> rows = em.createNativeQuery("select t.mailbox_id, t.id, t.remote_id from inbox_message m"
                        + " join inbox_thread t on t.id = m.thread_id join inbox_mailbox x on x.id = t.mailbox_id"
                        + " left join inbox_bill b on b.bill_key = m.bill_key"
                        + " where m.bill_key is not null and m.body_fetched_at is null and m.has_attachments = true"
                        + " and m.sent_at >= :since and t.removed_as is null and (b.done_at is null or b.done_at < m.sent_at)"
                        + " and x.status = 'CONNECTED' and (x.sync_retry_at is null or x.sync_retry_at <= :now)"
                        + " order by m.sent_at desc")
                .setParameter("since", Instant.now().minus(MailBills.WINDOW)).setParameter("now", Instant.now()).setMaxResults(PER_MINUTE * 3).getResultList();
        Map<Long, Need> needs = new LinkedHashMap<>();
        for (Object[] row : rows) {
            long thread = MailBills.number(row[1]);
            if (needs.size() >= PER_MINUTE) break;
            needs.putIfAbsent(thread, new Need(MailBills.number(row[0]), thread, (String) row[2]));
        }
        return new ArrayList<>(needs.values());
    }
}
