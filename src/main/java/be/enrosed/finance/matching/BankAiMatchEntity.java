package be.enrosed.finance.matching;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * What Claude answered for one open bank line: the candidate keys it was offered and the one it picked, never the bank
 * text. One row per line, replaced when the line is asked again. Created by
 * {@code docs/migrations/2026-12-08/bank-ai-match-postgresql.sql}; the NOT NULL and check constraints live in the
 * migration only (dev H2 adds the table through schema update). No foreign key, no money, no link.
 */
@Entity
@Table(name = "bank_ai_match")
public class BankAiMatchEntity {
    @Id @Column(name = "bank_statement_line_id") public Long lineId;
    /** sha-256 of amount|booked_at|account|reference|counterparty: a line that reads differently is asked again. */
    @Column(name = "line_fingerprint", length = 64) public String lineFingerprint;
    /** The keys offered, comma-separated, in the order sent. */
    @Column(name = "candidate_keys", length = 2000) public String candidateKeys;
    /** Set only when the outcome is PICKED; always one of candidateKeys. */
    @Column(name = "pick_key", length = 80) public String pickKey;
    /** HIGH or MEDIUM, only with a pick (null for NONE and REFUSED); plain text, no enum annotation. */
    @Column(name = "confidence", length = 8) public String confidence;
    /** NAME, NUMBER, TEXT or HISTORY, only with a pick (null there too when the model named none of them). */
    @Column(name = "pick_signal", length = 12) public String pickSignal;
    /** PICKED, NONE or REFUSED. */
    @Column(name = "outcome", length = 12) public String outcome;
    @Column(name = "model", length = 60) public String model;
    @Column(name = "input_tokens") public Integer inputTokens;
    @Column(name = "output_tokens") public Integer outputTokens;
    @Column(name = "asked_at") public Instant askedAt;
    @Column(name = "asked_by", length = 100) public String askedBy;
    /** "Niet juist": the pick stays hidden for this content of the line. */
    @Column(name = "dismissed_at") public Instant dismissedAt;
    @Column(name = "dismissed_by", length = 100) public String dismissedBy;
}
