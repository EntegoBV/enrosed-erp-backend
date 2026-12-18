package be.enrosed.media.share;

import be.enrosed.assistant.ErpAiClient;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * When Gedeeld reads (2026-12-18): after the commit of a share, on two threads of its own, never on a request thread
 * and never inside a transaction while Claude is asked (SharedReading does the work). The eager invoice reading runs
 * on one more thread of its own, so a slow invoice (up to 170 s) never holds up the next sort. A sweep once a minute
 * takes up shares whose reading never started or whose claim is older than 5 minutes (at most 2 attempts), writes
 * LINKED for items whose file got a link elsewhere, and keeps the retention.
 *
 * Caps, counted from shared_ai_call (one row per call to Claude, also a failed one) so a restart keeps them:
 * `enrosed.share.ai.per-hour` calls an hour (above it a share waits for the sweep) and `per-day` a day (above it the
 * share is not read by AI: "Vandaag al 200 gelezen."). A split of ten pictures counts ten. A reading that is running
 * when he splits or reads again reads the new parts itself after its answer is kept (SharedReading.read).
 * `enrosed.share.read-invoices-per-day` eager readings a day; 0 stops only those.
 */
@ApplicationScoped
public class SharedReader {
    private static final Logger LOG = Logger.getLogger(SharedReader.class);

    /** Fired in the transaction that made or re-armed a share; read after its commit. */
    public record Read(long dropId) {}

    @Inject SharedReading work;
    @Inject ErpAiClient ai;
    @Inject EntityManager em;

    @ConfigProperty(name = "enrosed.share.enabled", defaultValue = "true") boolean enabled;
    @ConfigProperty(name = "enrosed.share.ai.per-hour", defaultValue = "40") int perHour;
    @ConfigProperty(name = "enrosed.share.ai.per-day", defaultValue = "200") int perDay;
    @ConfigProperty(name = "enrosed.share.read-invoices-per-day", defaultValue = "60") int invoicesPerDay;

    private ThreadPoolExecutor sorts;
    private ThreadPoolExecutor eager;
    private final Set<Long> queued = ConcurrentHashMap.newKeySet();

    @PostConstruct
    void start() {
        sorts = pool("shared-reading", 2);
        eager = pool("shared-invoice-reading", 1);
    }

    @PreDestroy
    void stop() {
        if (sorts != null) sorts.shutdownNow();
        if (eager != null) eager.shutdownNow();
    }

    private static ThreadPoolExecutor pool(String name, int threads) {
        int[] number = {0};
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(500), task -> {
            Thread thread = new Thread(task, name + "-" + (++number[0]));
            thread.setDaemon(true);
            return thread;
        });
    }

    void afterCommit(@Observes(during = TransactionPhase.AFTER_SUCCESS) Read read) {
        submit(read.dropId());
    }

    /** At most once in the queue per share; a full queue leaves it to the sweep. */
    void submit(long dropId) {
        if (!enabled || !queued.add(dropId)) return;
        try {
            sorts.execute(() -> {
                try {
                    work.read(dropId);
                } catch (RuntimeException failed) {
                    LOG.warnf("Gedeeld: share %d not read (%s)", dropId, failed.getClass().getSimpleName());
                } finally {
                    queued.remove(dropId);
                }
            });
        } catch (RejectedExecutionException full) {
            queued.remove(dropId);
        }
    }

    void eager(long itemId) {
        try {
            eager.execute(() -> {
                try {
                    work.eager(itemId);
                } catch (RuntimeException failed) {
                    LOG.warnf("Gedeeld: item %d invoice reading failed (%s)", itemId, failed.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException full) {
            work.eagerNone(itemId);
        }
    }

    @Scheduled(every = "60s", delayed = "30s", identity = "shared-reading", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void sweep() {
        if (!enabled) return;
        for (Long dropId : work.sweep()) submit(dropId);
    }

    /* ------------------------------------------------------------------ caps; inside a transaction of the caller */

    boolean enabled() {
        return enabled;
    }

    /** Whether a new share is read by AI now: the AI is on, and today's cap is not reached. */
    boolean available() {
        return enabled && ai.available() && aiSince(startOfToday()) < perDay;
    }

    /** Why read-again is refused now, or null. */
    String refusedNow() {
        if (!enabled || !ai.available()) return "De AI staat uit.";
        if (aiSince(startOfToday()) >= perDay) return dayFull();
        if (aiSince(Instant.now().minus(Duration.ofHours(1))) >= perHour) return "Even te veel gelezen. Probeer het straks opnieuw.";
        return null;
    }

    String dayFull() {
        return "Vandaag al " + perDay + " gelezen.";
    }

    boolean hourFull() {
        return aiSince(Instant.now().minus(Duration.ofHours(1))) >= perHour;
    }

    boolean dayReached() {
        return aiSince(startOfToday()) >= perDay;
    }

    boolean eagerAllowed() {
        if (invoicesPerDay <= 0) return false;
        long today = ((Number) em.createNativeQuery("select count(*) from shared_item where reading_state in ('BUSY', 'READY')"
                + " and created_at >= :since").setParameter("since", startOfToday()).getSingleResult()).longValue();
        return today < invoicesPerDay;
    }

    private long aiSince(Instant since) {
        return ((Number) em.createNativeQuery("select count(*) from shared_ai_call where called_at >= :since")
                .setParameter("since", since).getSingleResult()).longValue();
    }

    static Instant startOfToday() {
        return LocalDate.now(SharedWorlds.BRUSSELS).atStartOfDay(SharedWorlds.BRUSSELS).toInstant();
    }

    static List<String> invoiceKinds() {
        return List.copyOf(SharedFileService.INVOICE_KINDS);
    }
}
