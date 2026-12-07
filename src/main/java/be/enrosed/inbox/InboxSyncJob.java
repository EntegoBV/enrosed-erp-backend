package be.enrosed.inbox;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads new mail in. Gmail mailboxes every minute (one tick each, see GmailProvider); the example mailbox every ten
 * seconds, only where it may exist, so its correspondents answer about half a minute after a reply. One mailbox never
 * syncs twice at the same time: a manual "Nu bijwerken" during a scheduled tick simply waits for nothing.
 *
 * A Gmail mailbox whose tick failed sits out its wait (SyncBackoff: 1, 2, 4, 8, then 15 minutes) before the next
 * one; after a tick that worked, its "send mail as" list is read again when it has grown old (InboxSendAs).
 */
@ApplicationScoped
public class InboxSyncJob {
    private static final Logger LOG = Logger.getLogger(InboxSyncJob.class);
    private static final String FAILED = "Synchroniseren is mislukt; de volgende poging volgt vanzelf.";
    private final Set<Long> running = ConcurrentHashMap.newKeySet();
    private final InboxConfig config;
    private final InboxProviders providers;
    private final InboxRematcher rematcher;
    private final InboxSendAs sendAs;

    public InboxSyncJob(InboxConfig config, InboxProviders providers, InboxRematcher rematcher, InboxSendAs sendAs) {
        this.config = config;
        this.providers = providers;
        this.rematcher = rematcher;
        this.sendAs = sendAs;
    }

    /** What a round needs to know of a mailbox before its tick. */
    private record Due(long id, Instant retryAt, Instant sendAsAt) {}

    @Scheduled(identity = "inbox-sync", every = "${enrosed.inbox.sync.every:60s}",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void syncGmail() {
        if (!config.syncEnabled()) return;
        /* One moment for the whole round, taken before any work: a failed tick's wait counts from it, whichever
           mailbox came first and however long the round before it took. */
        Instant round = Instant.now();
        rematcher.rematchIfChanged();
        rematcher.readInsights();
        if (!config.googleConfigured()) return;
        List<Due> boxes = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.<InboxMailboxEntity>list(
                        "provider = ?1 and status = ?2 order by id", InboxMailboxEntity.GMAIL, InboxMailboxEntity.CONNECTED)
                .stream().map(mailbox -> new Due(mailbox.id, mailbox.syncRetryAt, mailbox.sendAsAt)).toList());
        for (Due box : boxes) {
            if (SyncBackoff.waiting(box.retryAt(), round)) continue;
            if (run(box.id(), InboxMailboxEntity.GMAIL, round)) sendAs.refreshIfDue(box.id(), box.sendAsAt());
        }
    }

    @Scheduled(identity = "inbox-demo", every = "10s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void syncDemo() {
        if (!config.syncEnabled() || !config.demoAvailable()) return;
        Instant round = Instant.now();
        rematcher.rematchIfChanged();
        rematcher.readInsights();
        List<Long> ids = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.<InboxMailboxEntity>list(
                "provider", InboxMailboxEntity.DEMO).stream().map(mailbox -> mailbox.id).toList());
        /* The example mailbox calls nobody, so there is no wait to sit out: its tick runs every round. */
        for (Long id : ids) run(id, InboxMailboxEntity.DEMO, round);
    }

    /** One tick for one mailbox at once, whatever wait it is in ("Nu bijwerken"), unless one is already running; never throws. */
    public void runOnce(long mailboxId, String provider) {
        run(mailboxId, provider, Instant.now());
    }

    /** True when the tick ran to its end. */
    private boolean run(long mailboxId, String provider, Instant round) {
        if (!running.add(mailboxId)) return false;
        try {
            MailProvider implementation = providers.of(provider);
            return implementation != null && implementation.syncTick(mailboxId, round);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: synchroniseren van mailbox %d mislukt (%s)", mailboxId, failure.getClass().getSimpleName());
            try {
                QuarkusTransaction.requiringNew().run(() -> {
                    InboxMailboxEntity row = InboxMailboxEntity.findById(mailboxId);
                    if (row != null) SyncBackoff.failed(row, FAILED, null, round, Instant.now());
                });
            } catch (RuntimeException ignored) {
                /* The database itself is the problem; the log line above is all there is. */
            }
            return false;
        } finally {
            running.remove(mailboxId);
        }
    }
}
