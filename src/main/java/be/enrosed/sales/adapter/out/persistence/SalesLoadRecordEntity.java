package be.enrosed.sales.adapter.out.persistence;

import jakarta.persistence.*;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import java.time.Instant;

/**
 * The laadindeling of one sales document (2026-12-10, SalesLoadRecords): what was really loaded on
 * which pallet or kar, as JSON. A side table on purpose: saving it never changes the order, its
 * version, price, freight or pallet count. Every column is named here (Hibernate would map
 * camelCase otherwise). docs/migrations/2026-12-10/sales-load-record-postgresql.sql
 */
@Entity
@Table(name = "sales_load_record")
public class SalesLoadRecordEntity {
    @Id @Column(name = "order_id") public Long orderId;
    @MapsId @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "order_id", foreignKey = @ForeignKey(name = "fk_sales_load_record_order"))
    @OnDelete(action = OnDeleteAction.CASCADE)
    public SalesEntities.SalesOrderEntity order;
    @Column(name = "payload", nullable = false, columnDefinition = "text") public String payload;
    @Column(name = "saved_at", nullable = false) public Instant savedAt;
    @Column(name = "saved_by", length = 200) public String savedBy;
}
