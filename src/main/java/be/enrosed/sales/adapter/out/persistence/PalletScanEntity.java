package be.enrosed.sales.adapter.out.persistence;

import jakarta.persistence.*;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import java.time.Instant;

@Entity
@Table(name = "sales_pallet_scan",
        uniqueConstraints = @UniqueConstraint(name = "uq_pallet_scan_request", columnNames = {"order_id", "request_id"}),
        indexes = {@Index(name = "idx_pallet_scan_latest", columnList = "order_id,id"),
                @Index(name = "idx_pallet_scan_round", columnList = "order_id,scan_round,unit_no,product_id")})
public class PalletScanEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "order_id", nullable = false, foreignKey = @ForeignKey(name = "fk_pallet_scan_order"))
    @OnDelete(action = OnDeleteAction.CASCADE)
    public SalesEntities.SalesOrderEntity order;
    @Column(name = "request_id", length = 36, nullable = false) public String requestId;
    @Column(name = "plan_key", length = 64, nullable = false) public String plan;
    @Column(name = "scan_round", nullable = false) public long round;
    @Column(name = "scan_action", length = 12, nullable = false) public String action;
    @Column(name = "unit_no", nullable = false) public int position;
    @Column(name = "product_id", nullable = false) public long productId;
    @Column(name = "pieces", nullable = false) public int pieces;
    @Column(name = "delta", nullable = false) public int delta;
    @Column(name = "username", length = 100, nullable = false) public String username;
    @Column(name = "display_name", length = 200, nullable = false) public String displayName;
    @Column(name = "scanned_at", nullable = false) public Instant at;
}
