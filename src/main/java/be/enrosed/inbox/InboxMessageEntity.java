package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.*;
import java.time.Instant;

/** One mail of a thread. Bodies arrive later than the headers for mail read in during the backfill. */
/* Only changed columns are written: a sync round that changes a mail's labels cannot write its older copy of the kept
   translation or of the automatic reading's columns (written by name, by InboxAi and InboxAnalysis) back over them. */
@org.hibernate.annotations.DynamicUpdate
@Entity
@Table(name = "inbox_message", indexes = @Index(name = "idx_inbox_message_thread_sent", columnList = "thread_id,sent_at"),
        uniqueConstraints = @UniqueConstraint(name = "uk_inbox_message_remote", columnNames = {"mailbox_id", "remote_id"}))
public class InboxMessageEntity extends PanacheEntityBase {
    public static final String IN = "IN";
    public static final String OUT = "OUT";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "thread_id", nullable = false) public Long threadId;
    @Column(name = "mailbox_id", nullable = false) public Long mailboxId;
    @Column(name = "remote_id", nullable = false, length = 64) public String remoteId;
    @Column(name = "rfc_message_id", length = 998) public String rfcMessageId;
    @Column(name = "references_header", columnDefinition = "text") public String referencesHeader;
    @Column(name = "from_name", length = 200) public String fromName;
    @Column(name = "from_email", nullable = false, length = 254) public String fromEmail;
    /** JSON arrays of {name, email}. */
    @Column(name = "to_json", nullable = false, columnDefinition = "text") public String toJson;
    @Column(name = "cc_json", nullable = false, columnDefinition = "text") public String ccJson;
    @Column(name = "reply_to_json", columnDefinition = "text") public String replyToJson;
    @Column(name = "subject", length = 500) public String subject;
    @Column(name = "sent_at", nullable = false) public Instant sentAt;
    @Column(name = "direction", nullable = false, length = 4) public String direction;
    @Column(name = "snippet", nullable = false, length = 400) public String snippet;
    /** The provider's labels, comma separated (UNREAD, STARRED, INBOX, SENT, CATEGORY_...). */
    @Column(name = "labels", nullable = false, length = 1000) public String labels;
    @Column(name = "unread", nullable = false) public boolean unread;
    @Column(name = "automated", nullable = false) public boolean automated;
    @Column(name = "has_attachments", nullable = false) public boolean hasAttachments;
    @Column(name = "body_text", columnDefinition = "text") public String bodyText;
    @Column(name = "quoted_text", columnDefinition = "text") public String quotedText;
    /** Sanitised before it is stored; never the raw mail HTML. */
    @Column(name = "body_html", columnDefinition = "text") public String bodyHtml;
    @Column(name = "has_quote", nullable = false) public boolean hasQuote;
    @Column(name = "body_fetched_at") public Instant bodyFetchedAt;
    @Column(name = "sent_by", length = 100) public String sentBy;
    /** The sales document this mail carried when the ERP sent it through the chosen mailbox (MailboxRoute). */
    @Column(name = "erp_document_id") public Long erpDocumentId;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
    /** The mail in Dutch, kept once it was made (on a click, or by the automatic reading of a short foreign mail). */
    @Column(name = "translation_nl", columnDefinition = "text") public String translationNl;
    @Column(name = "translation_at") public Instant translationAt;
    /** One Dutch line about what this mail says (the automatic reading); aiAt is set even when it found nothing. */
    @Column(name = "ai_summary", length = 300) public String aiSummary;
    @Column(name = "ai_at") public Instant aiAt;
}
