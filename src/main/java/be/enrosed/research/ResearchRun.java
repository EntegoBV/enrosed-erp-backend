package be.enrosed.research;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/** One row per attempt, including failures, so that a restart never resets the cost limits. */
@Entity
@Table(name = "company_research_run", indexes = {
        @Index(name = "idx_research_identity", columnList = "fingerprint,started_at"),
        @Index(name = "idx_research_confirmed", columnList = "confirmed_key,started_at"),
        @Index(name = "idx_research_started", columnList = "started_at")
})
public class ResearchRun extends PanacheEntityBase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;
    @Column(nullable = false, length = 64)
    public String fingerprint;
    /** A fully confirmed legal name and VAT number can reconnect the report after staff accept a correction. */
    @Column(name = "confirmed_key", length = 64)
    public String confirmedKey;
    /** Released on completion or after an expired lease. Prevents two workers researching the same company. */
    @Column(name = "active_key", unique = true, length = 64)
    public String activeKey;
    @Column(name = "started_at", nullable = false)
    public Instant startedAt;
    @Column(nullable = false, length = 16)
    public String state;
    @Column(name = "report_json", columnDefinition = "text")
    public String reportJson;
}
