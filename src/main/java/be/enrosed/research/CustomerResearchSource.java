package be.enrosed.research;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "customer_research_source", indexes = {
        @Index(name = "idx_customer_research_source", columnList = "customer_id, identity_key")
})
public class CustomerResearchSource extends PanacheEntityBase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;
    @Column(name = "customer_id", nullable = false)
    public Long customerId;
    @Column(name = "identity_key", length = 64, nullable = false)
    public String identityKey;
    @Column(name = "checked_at", nullable = false)
    public Instant checkedAt;
    @Column(name = "source_data", columnDefinition = "text", nullable = false)
    public String sourceData;
}
