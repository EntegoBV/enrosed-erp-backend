package be.enrosed.inbox;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Round 9 (be-build.md 12.2): the refile pass. Makes stored Gmail conversations agree with INBOX_LEGS_ENABLED, from the
 * stored mails only (no Gmail call, no parse): with the switch on, the conversations that can be mixed (a row with two
 * or more outside addresses) and were not filed per correspondent yet (a mail without peer_email); with it off, the
 * conversations that have legs (they merge back into their oldest row). Behind INBOX_LEGS_REFILE (off by default: mail
 * changes chat once, which Emre hears of first, from the dry run), at most INBOX_LEGS_REFILE_BATCH conversations a
 * minute, each batch its own transaction (a batch that fails is done conversation by conversation; one that still
 * fails is logged by id and left as it is). Mails are only ever moved between rows of their own Gmail conversation.
 */
@ApplicationScoped
public class InboxLegsRefile {
    private static final Logger LOG = Logger.getLogger(InboxLegsRefile.class);
    private static final int DRY_MAX = 200;
    private static final int START_SAMPLE = 50;
    /** A row that holds two or more outside addresses (participants is " a b ... ", each wrapped in spaces). */
    private static final String MIXED = "t.participants like '% % % %'";
    private static final String UNFILED = "exists (select 1 from inbox_thread u join inbox_message m on m.thread_id = u.id"
            + " where u.mailbox_id = t.mailbox_id and u.remote_id = t.remote_id and m.peer_email is null)";

    private final InboxConfig config;
    private final EntityManager em;
    private final ThreadStore store;

    public InboxLegsRefile(InboxConfig config, EntityManager em, ThreadStore store) {
        this.config = config;
        this.em = em;
        this.store = store;
    }

    /** What a pass did: conversations filed again, of which changed, and how many still wait. */
    public record Done(int done, int changed, long left) {}

    /** One conversation of a dry run: its oldest row, its mails, rows now and after, mails that would change row. */
    public record DryRow(long id, int mails, int legsNow, int legsAfter, int mailsThatMove) {}

    /** A dry run: the newest waiting conversations as the pass would file them (numbers only), and the totals. */
    public record DryRun(boolean legsEnabled, int conversations, long waiting, int changing, int legsNow, int legsAfter,
                         int mailsThatMove, List<DryRow> items) {}

    private record Conversation(long mailboxId, String remoteId) {
        String key() {
            return mailboxId + "\n" + remoteId;
        }
    }

    /* ================================================================== the pass */

    @Scheduled(identity = "inbox-legs-refile", every = "60s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (!config.legsRefile()) return;
        try {
            Done done = run(config.legsRefileBatch());
            if (done.done() > 0) {
                LOG.infof("Inbox refile pass: %d conversations filed again (%d changed), %d waiting", done.done(),
                        done.changed(), done.left());
            }
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox refile pass stopped for now (%s)", failure.getClass().getSimpleName());
        }
    }

    /** Files up to limit waiting conversations again, newest first, a batch per transaction. By hand: InboxMaintenanceResource. */
    public Done run(int limit) {
        int done = 0;
        int changed = 0;
        int batch = config.legsRefileBatch();
        Set<String> tried = new HashSet<>();
        while (done < limit) {
            int size = Math.min(batch, limit - done);
            List<Conversation> next = QuarkusTransaction.requiringNew().call(() -> waiting(size + tried.size())).stream()
                    .filter(conversation -> !tried.contains(conversation.key())).limit(size).toList();
            if (next.isEmpty()) break;
            next.forEach(conversation -> tried.add(conversation.key()));
            int batchChanged;
            try {
                batchChanged = QuarkusTransaction.requiringNew().call(() -> refile(next));
            } catch (RuntimeException failure) {
                /* One conversation that cannot be filed never holds the pass up: the batch again, one by one. */
                LOG.warnf("Inbox refile pass: a batch failed (%s); one by one", failure.getClass().getSimpleName());
                batchChanged = 0;
                for (Conversation conversation : next) {
                    try {
                        batchChanged += QuarkusTransaction.requiringNew().call(() -> refile(List.of(conversation)));
                    } catch (RuntimeException one) {
                        LOG.warnf("Inbox refile pass: conversation %s of mailbox %d left as it is (%s)", conversation.remoteId(),
                                conversation.mailboxId(), one.getClass().getSimpleName());
                        /* It stays as it is; with the switch on it is marked, so the next minutes do not try it again. */
                        if (config.legsEnabled()) store.markUnfiled(conversation.mailboxId(), conversation.remoteId());
                    }
                }
            }
            done += next.size();
            changed += batchChanged;
        }
        long left = QuarkusTransaction.requiringNew().call(this::left);
        return new Done(done, changed, left);
    }

    private int refile(List<Conversation> conversations) {
        int changed = 0;
        for (Conversation conversation : conversations) {
            if (store.refile(conversation.mailboxId(), conversation.remoteId()).changed()) changed++;
        }
        return changed;
    }

    /** The newest waiting conversations, at most max. */
    @SuppressWarnings("unchecked")
    private List<Conversation> waiting(int max) {
        List<Conversation> found = new ArrayList<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select t.mailbox_id, t.remote_id, max(t.last_message_at) as last_at"
                + " from inbox_thread t where " + condition() + " group by t.mailbox_id, t.remote_id order by last_at desc")
                .setMaxResults(max).getResultList()) {
            found.add(new Conversation(((Number) row[0]).longValue(), (String) row[1]));
        }
        return found;
    }

    private long left() {
        Object count = em.createNativeQuery("select count(*) from (select t.mailbox_id, t.remote_id from inbox_thread t where "
                + condition() + " group by t.mailbox_id, t.remote_id) waiting").getSingleResult();
        return ((Number) count).longValue();
    }

    /** With the switch on: mixed and not filed yet; off: has legs. */
    private String condition() {
        return config.legsEnabled() ? MIXED + " and " + UNFILED : "t.leg is not null";
    }

    /* ================================================================== the dry run */

    /** Ends the dry run's transaction with a rollback: nothing of a dry run may stay, whatever happened in it. */
    private static final class RolledBack extends RuntimeException {
        private final transient DryRun run;

        RolledBack(DryRun run) {
            super(null, null, false, false);
            this.run = run;
        }
    }

    /** The newest dry (at most 200) waiting conversations as the pass would file them, written nowhere. */
    public DryRun dry(int dry) {
        int size = Math.max(1, Math.min(dry, DRY_MAX));
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                throw new RolledBack(dryIn(size));
            });
        } catch (RuntimeException ended) {
            for (Throwable cause = ended; cause != null; cause = cause.getCause()) {
                if (cause instanceof RolledBack rolled) return rolled.run;
            }
            throw ended;
        }
        throw new IllegalStateException("dry run without an answer");
    }

    private DryRun dryIn(int size) {
        List<DryRow> items = new ArrayList<>();
        int changing = 0;
        int legsNow = 0;
        int legsAfter = 0;
        int moving = 0;
        for (Conversation conversation : waiting(size)) {
            ThreadStore.RefilePlan plan = store.refilePlan(conversation.mailboxId(), conversation.remoteId());
            if (plan == null) continue;
            items.add(new DryRow(plan.id(), plan.mails(), plan.legsNow(), plan.legsAfter(), plan.mailsThatMove()));
            if (plan.legsNow() != plan.legsAfter() || plan.mailsThatMove() > 0) changing++;
            legsNow += plan.legsNow();
            legsAfter += plan.legsAfter();
            moving += plan.mailsThatMove();
        }
        return new DryRun(config.legsEnabled(), items.size(), left(), changing, legsNow, legsAfter, moving, items);
    }

    /* ================================================================== the first look, in the log */

    /**
     * At every start, with filing per correspondent on and the pass off while conversations wait: the dry run of the
     * newest 50 as one log line of totals (no text, no addresses), so the deploy log says what the pass would move.
     */
    void onStart(@Observes StartupEvent event) {
        if (!config.legsEnabled() || config.legsRefile()) return;
        CompletableFuture.runAsync(() -> {
            try {
                DryRun run = dry(START_SAMPLE);
                if (run.waiting() == 0) return;
                LOG.infof("Inbox refile dry run on the newest %d of %d conversations the pass would file per correspondent:"
                                + " %d would change, rows %d -> %d, %d mails would change chat. Switch INBOX_LEGS_REFILE on after"
                                + " a look at GET /api/inbox/maintenance/refile?dry=20.", run.conversations(), run.waiting(),
                        run.changing(), run.legsNow(), run.legsAfter(), run.mailsThatMove());
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox refile dry run at start failed (%s)", failure.getClass().getSimpleName());
            }
        });
    }
}
