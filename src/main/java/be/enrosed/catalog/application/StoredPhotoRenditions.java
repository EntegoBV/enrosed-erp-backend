package be.enrosed.catalog.application;

import be.enrosed.catalog.adapter.out.storage.PhotoRenditionEntity;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;

import java.time.Instant;
import java.util.List;

/**
 * The stored small copies of photo_rendition (PhotoRenditionEntity). Each call is its own short transaction, so a
 * photo request never holds a database connection while it decodes.
 */
@ApplicationScoped
public class StoredPhotoRenditions {

    /** Bump when the small copy is made differently; older rows are then simply not found and made again. */
    static final String SMALL_POLICY = "small-480-q85-u1";

    /** A stored copy; bytes is null when the copy is the original itself (sameAsSource). */
    public record Stored(String filename, String contentType, String sha256, int width, int height, boolean resized,
                         String reuseReason, boolean sameAsSource, byte[] bytes) {}

    /** One photo the background pass may fill. */
    public record Missing(String storageKey, String filename, String contentType, long sizeBytes) {}

    private final EntityManager entityManager;

    public StoredPhotoRenditions(EntityManager entityManager) { this.entityManager = entityManager; }

    static String key(String sourceKey) { return SMALL_POLICY + ':' + sourceKey; }

    /** The stored small copy of this exact source, or null. */
    public Stored small(String sourceKey, long sourceSize) {
        if (sourceKey == null || sourceKey.isBlank()) return null;
        return QuarkusTransaction.joiningExisting().call(() -> {
            PhotoRenditionEntity row = entityManager.find(PhotoRenditionEntity.class, key(sourceKey));
            if (row == null || row.sourceSize != sourceSize) return null;
            return new Stored(row.filename, row.contentType, row.sha256, row.widthPx, row.heightPx, row.resized,
                    row.reuseReason, row.sameAsSource, row.sameAsSource ? null : row.bytes);
        });
    }

    /** Keeps a freshly made small copy; another instance having stored it first is fine. */
    public void keepSmall(String sourceKey, long sourceSize, PhotoRenditionService.Rendition rendition) {
        if (sourceKey == null || sourceKey.isBlank() || rendition == null) return;
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                if (entityManager.find(PhotoRenditionEntity.class, key(sourceKey)) != null) return;
                PhotoRenditionEntity row = new PhotoRenditionEntity();
                row.renditionKey = key(sourceKey);
                row.sourceKey = sourceKey;
                row.sourceSize = sourceSize;
                row.filename = rendition.filename();
                row.contentType = rendition.contentType();
                row.sha256 = rendition.sha256();
                row.widthPx = rendition.width();
                row.heightPx = rendition.height();
                row.sizeBytes = rendition.bytes().length;
                row.resized = rendition.resized();
                row.reuseReason = rendition.reuseReason() == null ? null : rendition.reuseReason().name();
                row.sameAsSource = !rendition.resized();
                row.bytes = rendition.resized() ? rendition.bytes() : null;
                row.createdAt = Instant.now();
                entityManager.persist(row);
            });
        } catch (RuntimeException raceOrOutage) {
            /* The copy is a speed-up only: the answer was already made and is served anyway. */
        }
    }

    /** Product photos whose small copy is not stored yet, oldest first. */
    @SuppressWarnings("unchecked")
    public List<Missing> missing(int limit) {
        return QuarkusTransaction.requiringNew().call(() -> {
            List<Object[]> rows = entityManager.createNativeQuery("""
                    select p.storagekey, min(p.originalfilename), min(p.contenttype), min(p.sizebytes)
                    from product_photo p
                    where p.storagekey is not null
                      and not exists (select 1 from photo_rendition r where r.rendition_key = :policy || p.storagekey)
                    group by p.storagekey
                    order by min(p.id)""")
                    .setParameter("policy", SMALL_POLICY + ':')
                    .setMaxResults(limit).getResultList();
            return rows.stream().map(row -> new Missing((String) row[0], (String) row[1], (String) row[2],
                    ((Number) row[3]).longValue())).toList();
        });
    }
}
