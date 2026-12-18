package be.enrosed.media.share;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * One call to Claude for Gedeeld (review 2026-12-18): written just before the call, also when it then fails, so the
 * caps (40 an hour, 200 a day) count real calls, a split of ten pictures as ten, and a restart keeps the count. Rows
 * older than two days are removed by the sweep. Written and counted with plain SQL (SharedReading, SharedReader).
 */
@Entity
@Table(name = "shared_ai_call", indexes = @Index(name = "idx_shared_ai_call_at", columnList = "called_at"))
public class SharedAiCallEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;
    @Column(name = "drop_id", nullable = false) public Long dropId;
    @Column(name = "called_at", nullable = false) public Instant calledAt;
}
