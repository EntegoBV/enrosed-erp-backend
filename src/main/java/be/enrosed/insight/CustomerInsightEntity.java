package be.enrosed.insight;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "customer_insight")
public class CustomerInsightEntity extends PanacheEntityBase {
    @Id @Column(name = "customer_id")
    public Long customerId;
    @Column(name = "checked_at", nullable = false)
    public Instant checkedAt;
    @Column(name = "activity_id", nullable = false)
    public long activityId;
    @Column(name = "figures_json", nullable = false, columnDefinition = "text")
    public String figuresJson;
    @Column(name = "advice_token", length = 36)
    public String adviceToken;
    @Column(name = "requested_at")
    public Instant requestedAt;
    @Column(length = 40)
    public String failure;
}
