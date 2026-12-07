package be.enrosed.inbox;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads new mail in. Gmail mailboxes every minute (one tick each, see GmailProvider); the example mailbox every ten
 * seconds, only where it may exist, so its correspondents answer about half a minute after a reply. One mailbox never
 * syncs twice at the same time: a manual "Nu synchroniseren" during a scheduled tick simply waits for nothing.
 */
@ApplicationScoped
public class InboxSyncJob {
    private static final Logger LOG = Logger.getLogger(InboxSyncJob.class);
    private final Set<Long> running = ConcurrentHashMap.newKeySet();
    private final InboxConfig config;
    private final InboxProviders providers;
    private final InboxRematcher rematcher;

    public InboxSyncJob(InboxConfig config, InboxProviders providers, InboxRematcher rematcher) {
        this.config = config;
        this.providers = providers;
        this.rematcher = rematcher;
    }

    @Scheduled(identity = "inbox-sync", every = "${enrosed.inbox.sync.every:60s}",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void syncGmail() {
        if (!config.syncEnabled()) return;
        rematcher.rematchIfChanged();
        rematcher.readInsights();
        if (!config.googleConfigured()) return;
        List<Long> ids = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.<InboxMailboxEntity>list(
                        "provider = ?1 and status = ?2 order by id", InboxMailboxEntity.GMAIL, InboxMailboxEntity.CONNECTED)
                .stream().map(mailbox -> mailbox.id).toList());
        for (Long id : ids) runOnce(id, InboxMailboxEntity.GMAIL);
    }

    @Scheduled(identity = "inbox-demo", every = "10s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void syncDemo() {
        if (!config.syncEnabled() || !config.demoAvailable()) return;
        rematcher.rematchIfChanged();
        rematcher.readInsights();
        List<Long> ids = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.<InboxMailboxEntity>list(
                "provider", InboxMailboxEntity.DEMO).stream().map(mailbox -> mailbox.id).toList());
        for (Long id : ids) runOnce(id, InboxMailboxEntity.DEMO);
    }

    /** One tick for one mailbox, unless one is already running; never throws. */
    public void runOnce(long mailboxId, String provider) {
        if (!running.add(mailboxId)) return;
        try {
            MailProvider implementation = providers.of(provider);
            if (implementation != null) implementation.syncTick(mailboxId);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: synchroniseren van mailbox %d mislukt (%s)", mailboxId, failure.getClass().getSimpleName());
            try {
                QuarkusTransaction.requiringNew().run(() -> {
                    InboxMailboxEntity row = InboxMailboxEntity.findById(mailboxId);
                    if (row == null) return;
                    row.lastSyncError = "Synchroniseren is mislukt; de volgende poging volgt vanzelf.";
                    row.updatedAt = java.time.Instant.now();
                });
            } catch (RuntimeException ignored) {
                /* The database itself is the problem; the log line above is all there is. */
            }
        } finally {
            running.remove(mailboxId);
        }
    }
}
