package be.enrosed.catalog.application;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.BadRequestException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

/**
 * Bounded, read-only delivery cache. Original objects and catalogue sources never change.
 *
 * 2026-12-15 (erp-traag.md P1-P3): a hit never waits on a decode. The memory cache is bounded by bytes only (a
 * count cap of 96 made every grid of 120 photos miss every photo). A small copy is also stored in PostgreSQL
 * (StoredPhotoRenditions), so after a restart it costs one read. Only a real decode goes through a gate of two,
 * which keeps at most two full-resolution rasters in memory at once.
 */
@ApplicationScoped
public class PhotoDeliveryService {
    private static final long CACHE_BYTES = 32L * 1024 * 1024;
    /** Decodes at once; the gate is fair, so a grid's photos come in the order they were asked. */
    static final int DECODES = 2;
    private final PhotoRenditionService renditions;
    private final StoredPhotoRenditions stored;
    private final Map<String, PhotoRenditionService.Rendition> cache = new LinkedHashMap<>(32, .75f, true);
    private final Semaphore decodes = new Semaphore(DECODES, true);
    private long cachedBytes;

    public PhotoDeliveryService(PhotoRenditionService renditions, StoredPhotoRenditions stored) {
        this.renditions = renditions;
        this.stored = stored;
    }

    public record Source(String key, String filename, String contentType, long sizeBytes,
                         Integer widthPx, Integer heightPx, Supplier<InputStream> open) {}
    public record Image(String url, Integer widthPx, Integer heightPx, long sizeBytes, String contentType) {}
    public record Images(Image original, Image small, Image medium, Image custom) {}

    public Images metadata(Source source, String profileBase, String originalUrl,
                           Integer width, Integer quality) {
        return metadata(source, profileBase, originalUrl, width, quality, null);
    }

    public Images metadata(Source source, String profileBase, String originalUrl,
                           Integer width, Integer quality, Image storedSmall) {
        if (width != null || quality != null) { width(width); quality(quality); }
        Image original = new Image(originalUrl, source.widthPx(), source.heightPx(),
                source.sizeBytes(), source.contentType());
        Image small = storedSmall != null ? storedSmall
                : image(profileBase + "/small", render(source, "small", null, null));
        Image medium = image(profileBase + "/medium", render(source, "medium", null, null));
        Image custom = width == null && quality == null ? null
                : image(profileBase + "/custom?width=" + width(width) + "&quality=" + quality(quality),
                        render(source, "custom", width, quality));
        return new Images(original, small, medium, custom);
    }

    private static Image image(String url, PhotoRenditionService.Rendition rendition) {
        return new Image(url, rendition.width(), rendition.height(), rendition.bytes().length,
                rendition.contentType());
    }

    /** Small cells only. Prefer the already oriented 480px copy over decoding the upload again.
     * Acquire the decode permit only after render returns, so this never waits on its own permit. */
    public PhotoRenditionService.Rendition thumbnail(Source source) {
        String key = source.key() + ':' + source.sizeBytes() + ":thumb:224:85";
        var existing = cached(key);
        if (existing != null) return existing;
        var small = render(source, "small", null, null);
        if (small.width() <= 224 || small.reuseReason() == PhotoRenditionService.ReuseReason.ANIMATED
                || small.reuseReason() == PhotoRenditionService.ReuseReason.FRAME_COUNT_UNKNOWN) return small;
        try {
            decodes.acquire();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Fotoversie kon niet worden gemaakt", interrupted);
        }
        try {
            existing = cached(key);
            if (existing != null) return existing;
            var input = new PhotoUploadPolicy.ValidatedPhoto(small.filename(), small.contentType(), small.bytes());
            return remember(key, renditions.upright(input, 224));
        } catch (PhotoUploadPolicy.InvalidPhotoException unusable) {
            return small;
        } finally {
            decodes.release();
        }
    }

    /** Serves from memory or the stored copy; only a real decode waits for one of the two decode slots. */
    public PhotoRenditionService.Rendition render(
            Source source, String profile, Integer requestedWidth, Integer requestedQuality) {
        int width = switch (profile) {
            case "small" -> 480;
            case "medium" -> 1280;
            case "custom" -> width(requestedWidth);
            default -> throw new BadRequestException("Onbekende fotoversie");
        };
        int quality = "custom".equals(profile) ? quality(requestedQuality) : 85;
        String key = source.key() + ':' + source.sizeBytes() + ':' + profile + ':' + width + ':' + quality;
        var existing = cached(key);
        if (existing != null) return existing;
        boolean storable = "small".equals(profile);
        if (storable) {
            var kept = fromStore(source);
            if (kept != null) return remember(key, kept);
        }
        try {
            decodes.acquire();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Fotoversie kon niet worden gemaakt", interrupted);
        }
        PhotoRenditionService.Rendition rendered;
        try {
            /* Another request may have made it while this one waited. */
            existing = cached(key);
            if (existing != null) return existing;
            if (storable) {
                var kept = fromStore(source);
                if (kept != null) return remember(key, kept);
            }
            rendered = decode(source, profile, width, quality);
        } finally {
            decodes.release();
        }
        if (storable) stored.keepSmall(source.key(), source.sizeBytes(), rendered);
        return remember(key, rendered);
    }

    /**
     * The background pass (PhotoRenditionFiller): makes and stores one small copy, but only while no photo request
     * is decoding or waiting, so it never stands in front of one. False when it stepped aside.
     */
    boolean fillSmall(Source source) {
        if (decodes.hasQueuedThreads() || !decodes.tryAcquire()) return false;
        try {
            if (decodes.availablePermits() < DECODES - 1) return false;
            if (stored.small(source.key(), source.sizeBytes()) != null) return true;
            stored.keepSmall(source.key(), source.sizeBytes(), decode(source, "small", 480, 85));
            return true;
        } finally {
            decodes.release();
        }
    }

    private PhotoRenditionService.Rendition decode(Source source, String profile, int width, int quality) {
        try (InputStream input = source.open().get()) {
            var upload = PhotoUploadPolicy.validate(source.filename(), input);
            return switch (profile) {
                case "small", "medium" -> renditions.upright(upload, width);
                default -> renditions.custom(upload, width, quality);
            };
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Fotoversie kon niet worden gelezen", failure);
        }
    }

    /** The stored small copy as a rendition; a copy that is the original reads the original. */
    private PhotoRenditionService.Rendition fromStore(Source source) {
        StoredPhotoRenditions.Stored kept = stored.small(source.key(), source.sizeBytes());
        if (kept == null) return null;
        byte[] bytes = kept.bytes();
        if (kept.sameAsSource()) {
            try (InputStream input = source.open().get()) {
                bytes = input.readAllBytes();
            } catch (java.io.IOException failure) {
                throw new IllegalStateException("Fotoversie kon niet worden gelezen", failure);
            }
        }
        return new PhotoRenditionService.Rendition(kept.filename(), kept.contentType(), bytes, kept.sha256(),
                kept.width(), kept.height(), kept.resized(),
                kept.reuseReason() == null ? null : PhotoRenditionService.ReuseReason.valueOf(kept.reuseReason()));
    }

    private PhotoRenditionService.Rendition cached(String key) {
        synchronized (cache) {
            return cache.get(key);
        }
    }

    private PhotoRenditionService.Rendition remember(String key, PhotoRenditionService.Rendition rendered) {
        if (rendered.bytes().length > CACHE_BYTES) return rendered;
        synchronized (cache) {
            var before = cache.put(key, rendered);
            if (before != null) cachedBytes -= before.bytes().length;
            cachedBytes += rendered.bytes().length;
            var oldest = cache.entrySet().iterator();
            while (cachedBytes > CACHE_BYTES && oldest.hasNext()) {
                var entry = oldest.next();
                if (entry.getKey().equals(key)) continue;
                cachedBytes -= entry.getValue().bytes().length;
                oldest.remove();
            }
        }
        return rendered;
    }

    private static int width(Integer width) {
        int value = width == null ? 1280 : width;
        if (value < 160 || value > 2400) throw new BadRequestException("Breedte moet 160–2400 pixels zijn");
        return value;
    }

    private static int quality(Integer quality) {
        int value = quality == null ? 80 : quality;
        if (value < 40 || value > 95) throw new BadRequestException("JPEG-kwaliteit moet 40–95 zijn");
        return value;
    }
}
