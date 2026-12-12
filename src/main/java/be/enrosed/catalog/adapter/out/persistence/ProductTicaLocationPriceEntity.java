package be.enrosed.catalog.adapter.out.persistence;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;

/** Append-only location price history. The latest entry either sets a price or restores inheritance. */
@Entity
@Table(name = "product_tica_location_price", indexes =
        {@Index(name = "idx_tica_location_price_latest", columnList = "product_id,location_key,id"),
         @Index(name = "idx_tica_location_price_point", columnList = "product_id,stock_location_id,id")})
public class ProductTicaLocationPriceEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "product_id", nullable = false) public Long productId;
    @Column(name = "stock_location_id") public Long stockLocationId;
    @Column(name = "location_key", nullable = false, length = 512) public String locationKey;
    @Column(name = "location_name", nullable = false, length = 255) public String locationName;
    @Column(nullable = false) public boolean inherited;
    /** On reset, these retain the effective general price and unit at the time of the change. */
    @Column(name = "price_excl_vat", precision = 19, scale = 4) public BigDecimal priceExclVat;
    @Column(length = 30) public String unit;
    @Column(name = "changed_at", nullable = false) public Instant changedAt;
    @Column(name = "changed_by", nullable = false, length = 80) public String changedBy;
}
