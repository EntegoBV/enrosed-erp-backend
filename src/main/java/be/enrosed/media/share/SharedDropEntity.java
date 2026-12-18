package be.enrosed.media.share;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/**
 * One share request (Gedeeld, 2026-12-18): one document, or up to ten pictures, with the request id the phone or the
 * web sends again on every retry. States are plain text (READING, READ), never an enum column: Hibernate would write a
 * CHECK with today's values (the trap of SalesEntities). The reading claims the row, asks Claude outside any
 * transaction and writes its answer here and into shared_item.
 */
@Entity
@Table(name = "shared_drop",
        uniqueConstraints = @UniqueConstraint(name = "uk_shared_drop_request", columnNames = "request_id"),
        indexes = {
                @Index(name = "idx_shared_drop_claim", columnList = "state,claimed_at"),
                @Index(name = "idx_shared_drop_owner", columnList = "created_by,created_at")
        })
public class SharedDropEntity {
    public static final String READING = "READING";
    public static final String READ = "READ";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;
    @Column(name = "request_id", nullable = false, length = 36) public String requestId;
    @Column(name = "created_by", nullable = false, length = 64) public String createdBy;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
    @Column(name = "shared_at", nullable = false) public Instant sharedAt;
    @Column(name = "source", nullable = false, length = 12) public String source;
    @Column(name = "note", length = 300) public String note;
    @Column(name = "file_count", nullable = false) public short fileCount;
    @Column(name = "read_wanted", nullable = false) public boolean readWanted;
    @Column(name = "state", nullable = false, length = 12) public String state;
    @Column(name = "claimed_at") public Instant claimedAt;
    @Column(name = "attempts", nullable = false) public short attempts;
    @Column(name = "read_at") public Instant readAt;
    @Column(name = "model", length = 60) public String model;
    @Column(name = "input_tokens") public Integer inputTokens;
    @Column(name = "output_tokens") public Integer outputTokens;
    @Column(name = "error", length = 200) public String error;
}
