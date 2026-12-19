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
    /** The sales document this mail carried, sent through the connected mailbox or archived from Brevo/SMTP. */
    @Column(name = "erp_document_id") public Long erpDocumentId;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
    /** The mail in Dutch, kept once it was made (on a click, or by the automatic reading of a short foreign mail). */
    @Column(name = "translation_nl", columnDefinition = "text") public String translationNl;
    @Column(name = "translation_at") public Instant translationAt;
    /** One Dutch line about what this mail says (the automatic reading); aiAt is set even when it found nothing. */
    @Column(name = "ai_summary", length = 300) public String aiSummary;
    @Column(name = "ai_at") public Instant aiAt;

    /* Round 9, clean (docs/migrations/2026-12-10/inbox-round9-clean-postgresql.sql): what the cleaner made of the body.
       Null until the cleaner ran over the row; body_text, quoted_text and has_quote keep their meaning beside them. */
    /** The In-Reply-To header as received, on one line. */
    @Column(name = "in_reply_to", length = 998) public String inReplyTo;
    /** The writer's own words: no earlier mail, no signature block, no legal footer. */
    @Column(name = "own_text", columnDefinition = "text") public String ownText;
    @Column(name = "signature_text", columnDefinition = "text") public String signatureText;
    @Column(name = "footer_text", columnDefinition = "text") public String footerText;
    /** The earlier mails this mail carries, with what each was matched to (JSON). */
    @Column(name = "chain_json", columnDefinition = "text") public String chainJson;
    /** NONE, SPLIT, INTERLEAVED or WHOLE. */
    @Column(name = "chain_state", length = 16) public String chainState;
    /** The cleaner's version that wrote these columns: a later one can redo the row from what is stored. */
    @Column(name = "chain_v") public Integer chainV;
    @Column(name = "chain_at") public Instant chainAt;
    /** An earlier mail inside this one is in no mailbox here. */
    @Column(name = "chain_loose") public Boolean chainLoose;
    /** The own part does not survive as text (a table, pictures, buttons). */
    @Column(name = "own_rich") public Boolean ownRich;
    /* Round 9, send (inbox-round9-send-postgresql.sql). */
    /** The blind copies of a mail sent through the outbox: a JSON array of {name, email}; null for all other mail. */
    @Column(name = "bcc_json", columnDefinition = "text") public String bccJson;
    /* Round 9, legs (inbox-round9-legs-postgresql.sql). */
    /**
     * Who this mail is with, lower case: its writer (incoming), else the person it answers or was written to (outgoing);
     * "" when there is nobody outside. Null: not filed per correspondent yet (the refile pass looks for those).
     */
    @Column(name = "peer_email", length = 254) public String peerEmail;
    /** Explicit HTTPS link from the incoming message's List-Unsubscribe header, when unambiguous. */
    @Column(name = "unsubscribe_url", columnDefinition = "text") public String unsubscribeUrl;
    /* 2026-12-15, categories (inbox-mail-sort-postgresql.sql; MailSort, MailSortListener, MailSortPass). Derived:
       written again by a later MailSort.VERSION. The partial indexes of that file are not named here (H2 does without). */
    /** MailSort.VERSION that sorted this mail; null: not sorted yet. */
    @Column(name = "sort_v") public Integer sortV;
    /** Sorted with the body (file names and own words), not only the headers. */
    @Column(name = "sort_body") public Boolean sortBody;
    /** " esta containers ", "" for none. */
    @Column(name = "topics", length = 60) public String topics;
    /** 0 none, 1 words of a buyer, 2 asks to buy. */
    @Column(name = "ask") public Integer ask;
    /** 0 none, 1 asks for money in words, 2 carries the invoice. */
    @Column(name = "bill") public Integer bill;
    /** What makes mails one bill (MailBills.key); null: no bill. */
    @Column(name = "bill_key", length = 160) public String billKey;
    @Column(name = "bill_ref", length = 40) public String billRef;
    @Column(name = "bill_amount", length = 32) public String billAmount;
    @Column(name = "bill_reminder") public Boolean billReminder;
}
