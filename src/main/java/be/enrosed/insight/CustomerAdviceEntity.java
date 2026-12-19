package be.enrosed.insight;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "customer_insight_advice", indexes = @Index(name = "idx_customer_advice_latest", columnList = "customer_id,id"))
public class CustomerAdviceEntity extends PanacheEntityBase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;
    @Column(name = "customer_id", nullable = false)
    public Long customerId;
    @Column(name = "created_at", nullable = false)
    public Instant createdAt;
    @Column(name = "basis_json", nullable = false, columnDefinition = "text")
    public String basisJson;
    @Column(name = "answer_json", nullable = false, columnDefinition = "text")
    public String answerJson;
}
