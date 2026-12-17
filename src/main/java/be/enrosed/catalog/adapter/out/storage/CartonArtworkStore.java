package be.enrosed.catalog.adapter.out.storage;

import be.enrosed.catalog.adapter.out.persistence.ProductEntity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;

import java.time.Instant;

/** Keep the database connection only for the read or write, never while rendering. */
@ApplicationScoped
public class CartonArtworkStore {
    private final EntityManager entities;

    public CartonArtworkStore(EntityManager entities) {
        this.entities = entities;
    }

    public record Assets(byte[] boxPng, byte[] photoJpeg, byte[] sketchPng) {}

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public Assets find(long productId, String fingerprint) {
        CartonArtworkEntity row = entities.createQuery("""
                select a from CartonArtworkEntity a
                where a.productId = :id and a.fingerprint = :fingerprint
                """, CartonArtworkEntity.class)
                .setParameter("id", productId)
                .setParameter("fingerprint", fingerprint)
                .getSingleResultOrNull();
        return row == null ? null : new Assets(row.boxPng, row.photoJpeg, row.sketchPng);
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public void save(long productId, String fingerprint, Assets assets) {
        // The product row serializes even two first saves, when no artwork row exists to lock.
        // If the product disappeared while rendering, there is nothing to keep.
        if (entities.createNativeQuery("select id from product where id = :id for update")
                .setParameter("id", productId).getResultList().isEmpty()) return;

        CartonArtworkEntity row = entities.find(CartonArtworkEntity.class, productId);
        boolean fresh = row == null;
        if (fresh) {
            row = new CartonArtworkEntity();
            row.productId = productId;
            row.product = entities.getReference(ProductEntity.class, productId);
        }
        row.fingerprint = fingerprint;
        row.boxPng = assets.boxPng();
        row.photoJpeg = assets.photoJpeg();
        row.sketchPng = assets.sketchPng();
        row.updatedAt = Instant.now();
        if (fresh) entities.persist(row);
    }
}
