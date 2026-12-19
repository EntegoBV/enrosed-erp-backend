package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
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
 * Round 9 (package be-send; docs/migrations/2026-12-10/inbox-round9-send-postgresql.sql): a mail written in the app,
 * kept from "Verstuur" until Gmail took it and it is stored as a mail. One row per (username, clientId): whatever a
 * client repeats, one item, one mail. Recipients, sender, subject and the mail answered are fixed when the item is
 * accepted. state: HELD, SENDING, SENT, FAILED, MAYBE_SENT, CANCELLED, DISMISSED. FAILED and MAYBE_SENT rows are never
 * removed by the server; the others are, 30 days on.
 */
@Entity
/* Only changed columns are written: the worker's claim and the sender's cancel each write their own columns. */
@org.hibernate.annotations.DynamicUpdate
@Table(name = "inbox_outbox", indexes = {
        @Index(name = "idx_inbox_outbox_state", columnList = "state,send_at"),
        @Index(name = "idx_inbox_outbox_rfc", columnList = "rfc_message_id"),
        @Index(name = "idx_inbox_outbox_sent_message", columnList = "sent_message_id")
}, uniqueConstraints = @UniqueConstraint(name = "uk_inbox_outbox_client", columnNames = {"username", "client_id"}))
public class InboxOutboxEntity extends PanacheEntityBase {
    public static final String HELD = "HELD";
    public static final String SENDING = "SENDING";
    public static final String SENT = "SENT";
    public static final String FAILED = "FAILED";
    public static final String MAYBE_SENT = "MAYBE_SENT";
    public static final String CANCELLED = "CANCELLED";
    public static final String DISMISSED = "DISMISSED";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    /** The sender's own id for this send (8 to 64 of A-Z a-z 0-9 . _ : -). */
    @Column(name = "client_id", nullable = false, length = 64) public String clientId;
    @Column(name = "username", nullable = false, length = 100) public String username;
    @Column(name = "display_name", length = 200) public String displayName;
    /** The chat it was written in, as accepted (a link made meanwhile moves where it shows, not this). */
    @Column(name = "chat_key", nullable = false, length = 300) public String chatKey;
    @Column(name = "mailbox_id", nullable = false) public Long mailboxId;
    /** The conversation it answers in; null for a new one. */
    @Column(name = "thread_id") public Long threadId;
    @Column(name = "reply_to_message_id") public Long replyToMessageId;
    @Column(name = "forward_of_message_id") public Long forwardOfMessageId;
    @Column(name = "from_email", nullable = false, length = 254) public String fromEmail;
    @Column(name = "from_name", length = 200) public String fromName;
    /** JSON arrays of {name, email}: exactly who gets it. */
    @Column(name = "to_json", nullable = false, columnDefinition = "text") public String toJson;
    @Column(name = "cc_json", nullable = false, columnDefinition = "text") public String ccJson;
    @Column(name = "bcc_json", nullable = false, columnDefinition = "text") public String bccJson;
    @Column(name = "subject", length = 500) public String subject;
    /** The typed text. */
    @Column(name = "body", nullable = false, columnDefinition = "text") public String body;
    /** The Dutch text written before "Vertaal": the sent mail's translation. */
    @Column(name = "dutch_text", columnDefinition = "text") public String dutchText;
    @Column(name = "quote", nullable = false) public boolean quote;
    /** FULL (optionally FULL:fr etc.), NAME or NONE, as resolved at acceptance. See SendPlan.storedSignature(). */
    @Column(name = "signature", nullable = false, length = 8) public String signature;
    @Column(name = "party_type", length = 16) public String partyType;
    @Column(name = "party_id") public Long partyId;
    @Column(name = "state", nullable = false, length = 16) public String state;
    /** When the hold ends (server clock). */
    @Column(name = "send_at", nullable = false) public Instant sendAt;
    /** When the one Gmail call began. */
    @Column(name = "attempt_at") public Instant attemptAt;
    @Column(name = "attempts", nullable = false) public int attempts;
    @Column(name = "error_code", length = 32) public String errorCode;
    @Column(name = "error_message", length = 500) public String errorMessage;
    @Column(name = "retryable") public Boolean retryable;
    /** The Message-ID the server gave the mail, to find it again in a sync. */
    @Column(name = "rfc_message_id", length = 200) public String rfcMessageId;
    /** Gmail's id of the sent mail. */
    @Column(name = "sent_remote_id", length = 64) public String sentRemoteId;
    @Column(name = "sent_thread_id") public Long sentThreadId;
    /** The stored mail, once it is stored. */
    @Column(name = "sent_message_id") public Long sentMessageId;
    @Column(name = "sent_at") public Instant sentAt;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
    @Column(name = "updated_at", nullable = false) public Instant updatedAt;
}
