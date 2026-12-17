package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Factuur zoeken in je mail (2026-12-17, docs/migrations/2026-12-17/inbox-invoice-facts-postgresql.sql): what a mailed
 * PDF holds, read once on this server without AI (MailInvoiceFacts). Never the text or the file. status READ (facts
 * below), EMPTY (no text layer: a scan), FAILED (unreadable, too large) or GONE (no longer in the mailbox): every
 * status but READ means it is not tried again. Columns hold "|value|value|".
 */
@Entity
@Table(name = "inbox_invoice_fact")
public class InboxInvoiceFactEntity extends PanacheEntityBase {
    public static final String READ = "READ";
    public static final String EMPTY = "EMPTY";
    public static final String FAILED = "FAILED";
    public static final String GONE = "GONE";

    @Id @Column(name = "attachment_id") public Long attachmentId;
    @Column(name = "status", nullable = false, length = 12) public String status;
    @Column(name = "amounts", length = 4000) public String amounts;
    @Column(name = "numbers", length = 4000) public String numbers;
    @Column(name = "ibans", length = 600) public String ibans;
    @Column(name = "vat_numbers", length = 300) public String vatNumbers;
    @Column(name = "total_amount", precision = 19, scale = 2) public BigDecimal totalAmount;
    @Column(name = "read_at", nullable = false) public Instant readAt;
}
