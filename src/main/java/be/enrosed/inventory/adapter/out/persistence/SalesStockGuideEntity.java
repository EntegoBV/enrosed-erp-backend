package be.enrosed.inventory.adapter.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One consistent snapshot for the internal sales screens, independent of all stock ledgers. */
@Entity
@Table(name = "sales_stock_guide")
public class SalesStockGuideEntity {
    @Id
    public Long id = 1L;

    @Column(nullable = false)
    public long revision;

    @Column(nullable = false)
    public boolean enabled;

    @Column(columnDefinition = "text", nullable = false)
    public String quantities;
}
