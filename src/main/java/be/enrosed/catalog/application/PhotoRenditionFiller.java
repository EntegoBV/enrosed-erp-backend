package be.enrosed.catalog.application;

import be.enrosed.catalog.application.port.out.PhotoStorage;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The calm background pass of the stored small copies (2026-12-15): a while after start, one photo at a time on a
 * low-priority thread, and only while no photo request decodes (PhotoDeliveryService.fillSmall). It stops as soon
 * as nothing is missing; the hourly check starts it again when photos were added. Logs counts only.
 */
@ApplicationScoped
public class PhotoRenditionFiller {
    private static final Logger LOG = Logger.getLogger(PhotoRenditionFiller.class);
    private static final int BATCH = 20;

    private final PhotoDeliveryService delivery;
    private final StoredPhotoRenditions stored;
    private final PhotoStorage storage;
    private final boolean enabled;
    private final Duration startDelay;
    private final AtomicBoolean running = new AtomicBoolean();
    /** Photos that could not be made in this process (an unreadable file): never tried again until a restart. */
    private final Set<String> failed = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public PhotoRenditionFiller(PhotoDeliveryService delivery, StoredPhotoRenditions stored, PhotoStorage storage,
                                @ConfigProperty(name = "enrosed.photos.small-copies.fill.enabled", defaultValue = "true") boolean enabled,
                                @ConfigProperty(name = "enrosed.photos.small-copies.fill.start-delay", defaultValue = "PT45S") Duration startDelay) {
        this.delivery = delivery;
        this.stored = stored;
        this.storage = storage;
        this.enabled = enabled;
        this.startDelay = startDelay;
    }

    void onStart(@Observes StartupEvent start) {
        if (enabled) kick(startDelay);
    }

    @Scheduled(identity = "photo-small-copies-fill", every = "1h", delayed = "15m",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void hourly() {
        if (enabled) kick(Duration.ZERO);
    }

    /** Starts the pass unless it runs already. */
    void kick(Duration delay) {
        if (!running.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> {
            try {
                if (!delay.isZero()) Thread.sleep(delay.toMillis());
                fill();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException failure) {
                LOG.warnf("Kleine fotokopieën: pass gestopt (%s)", failure.getClass().getSimpleName());
            } finally {
                running.set(false);
            }
        }, "photo-small-copies");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    private void fill() throws InterruptedException {
        int made = 0;
        while (true) {
            List<StoredPhotoRenditions.Missing> batch = stored.missing(BATCH + failed.size()).stream()
                    .filter(row -> !failed.contains(row.storageKey())).limit(BATCH).toList();
            if (batch.isEmpty()) break;
            for (StoredPhotoRenditions.Missing row : batch) {
                var source = new PhotoDeliveryService.Source(row.storageKey(), row.filename(), row.contentType(),
                        row.sizeBytes(), null, null, () -> storage.read(row.storageKey()));
                while (true) {
                    try {
                        if (delivery.fillSmall(source)) {
                            /* Not kept after all (the store refused it): never loop on the same photo. */
                            if (stored.small(row.storageKey(), row.sizeBytes()) == null) failed.add(row.storageKey());
                            else made++;
                            break;
                        }
                    } catch (RuntimeException unreadable) {
                        failed.add(row.storageKey());
                        break;
                    }
                    Thread.sleep(500);  // a photo request is decoding: step aside
                }
                Thread.sleep(100);
            }
        }
        if (made > 0 || !failed.isEmpty()) LOG.infof("Kleine fotokopieën: %d gemaakt, %d niet te lezen", made, failed.size());
    }
}
