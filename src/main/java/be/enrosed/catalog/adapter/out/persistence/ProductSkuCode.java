package be.enrosed.catalog.adapter.out.persistence;

import be.enrosed.shared.BusinessRuleException;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.util.Objects;

/** Exact source codes remain reserved for one article, including after a rename. */
@Entity
@Table(name = "product_sku_code")
public class ProductSkuCode {
    @Id public String sku;
    @Column(name = "product_id") public Long productId;

    public static Long resolve(EntityManager entities, String sku) {
        if (sku == null || sku.isBlank()) return null;
        var ids = entities.createQuery("""
                select p.id from ProductEntity p where p.sku = :sku or p.id in
                    (select c.productId from ProductSkuCode c where c.sku = :sku)
                """, Long.class).setParameter("sku", sku).setMaxResults(2).getResultList();
        return ids.size() == 1 ? ids.getFirst() : null;
    }

    public static boolean matches(EntityManager entities, ProductEntity product, String sourceSku) {
        if (sourceSku == null || sourceSku.isBlank()) return false;
        if (sourceSku.equals(product.sku)) return true;
        ProductSkuCode code = entities.find(ProductSkuCode.class, sourceSku);
        return code != null && product.id.equals(code.productId);
    }

    static void ensureAvailable(EntityManager entities, String sku, Long productId) {
        if (sku == null || sku.isBlank()) return;
        ProductSkuCode code = entities.find(ProductSkuCode.class, sku);
        if (code != null && (productId == null || !Objects.equals(productId, code.productId))) {
            throw new BusinessRuleException("SKU " + sku + " is al gereserveerd voor een ander artikel.");
        }
    }

    /** PostgreSQL registers external writers with a trigger. The local H2 store uses the same keys. */
    static void reserve(EntityManager entities, String sku, Long productId) {
        if (sku == null || sku.isBlank()) return;
        ProductSkuCode previous = entities.find(ProductSkuCode.class, sku);
        if (previous != null) {
            if (!productId.equals(previous.productId)) {
                throw new BusinessRuleException("SKU " + sku + " is al gereserveerd voor een ander artikel.");
            }
            return;
        }
        ProductSkuCode code = new ProductSkuCode();
        code.sku = sku;
        code.productId = productId;
        entities.persist(code);
    }
}
