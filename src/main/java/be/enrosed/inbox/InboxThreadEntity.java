package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.*;
import java.time.Instant;
import java.time.LocalDate;

/**
 * One conversation in one mailbox. The aggregates (subject, snippet, counts, flags, counterpart) are recomputed from
 * the messages on every store; state, follow-up, assignee and party are ours and survive a sync.
 */
@Entity
/* Only changed columns are written: a sync tick that did not touch the state cannot write an old one over a click. */
@org.hibernate.annotations.DynamicUpdate
/* Round 9, legs (docs/migrations/2026-12-10/inbox-round9-legs-postgresql.sql): one Gmail conversation can have one row
   per correspondent, so (mailbox_id, remote_id) is no longer unique. The database keeps it unique per leg with the
   index ux_inbox_thread_remote_leg on (mailbox_id, remote_id, coalesce(leg, '')); the entity names a plain index only,
   so a schema "update" can never put the old unique constraint back. */
@Table(name = "inbox_thread", indexes = {
        @Index(name = "idx_inbox_thread_mailbox_last", columnList = "mailbox_id,last_message_at"),
        @Index(name = "idx_inbox_thread_state_last", columnList = "state,last_message_at"),
        @Index(name = "idx_inbox_thread_party_last", columnList = "party_type,party_id,last_message_at"),
        @Index(name = "idx_inbox_thread_remote", columnList = "mailbox_id,remote_id")
})
public class InboxThreadEntity extends PanacheEntityBase {
    public static final String OPEN = "OPEN";
    public static final String WAITING = "WAITING";
    public static final String DONE = "DONE";
    public static final String CONVERSATION = "CONVERSATION";
    public static final String NOTIFICATION = "NOTIFICATION";
    public static final String INTERNAL = "INTERNAL";
    public static final String LINK_ADDRESS = "ADDRESS";
    public static final String LINK_DOMAIN = "DOMAIN";
    public static final String LINK_MANUAL = "MANUAL";
    /** Linked by the automatic reading (Claude chose among parties the server offered); stays until a person changes it. */
    public static final String LINK_AI = "AI";
    /** Linked through a sales document its subject names (ENR-2026-0002): the document's customer. */
    public static final String LINK_DOCUMENT = "DOCUMENT";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "mailbox_id", nullable = false) public Long mailboxId;
    @Column(name = "remote_id", nullable = false, length = 64) public String remoteId;
    @Column(name = "subject", nullable = false, length = 500) public String subject;
    @Column(name = "snippet", nullable = false, length = 400) public String snippet;
    @Column(name = "last_message_at", nullable = false) public Instant lastMessageAt;
    @Column(name = "last_inbound_at") public Instant lastInboundAt;
    @Column(name = "last_outbound_at") public Instant lastOutboundAt;
    @Column(name = "last_direction", nullable = false, length = 4) public String lastDirection;
    @Column(name = "message_count", nullable = false) public int messageCount;
    @Column(name = "unread", nullable = false) public boolean unread;
    @Column(name = "starred", nullable = false) public boolean starred;
    @Column(name = "has_attachments", nullable = false) public boolean hasAttachments;
    @Column(name = "kind", nullable = false, length = 16) public String kind;
    @Column(name = "state", nullable = false, length = 16) public String state;
    @Column(name = "state_changed_at") public Instant stateChangedAt;
    @Column(name = "state_changed_by", length = 100) public String stateChangedBy;
    @Column(name = "follow_up_on") public LocalDate followUpOn;
    @Column(name = "assignee", length = 100) public String assignee;
    @Column(name = "party_type", length = 16) public String partyType;
    @Column(name = "party_id") public Long partyId;
    @Column(name = "link_source", length = 16) public String linkSource;
    @Column(name = "counterpart_name", nullable = false, length = 200) public String counterpartName;
    @Column(name = "counterpart_email", nullable = false, length = 254) public String counterpartEmail;
    /** Lower-case external addresses, each wrapped in spaces (" a@b.c d@e.f "), so LIKE '% a@b.c %' finds one. */
    @Column(name = "participants", nullable = false, columnDefinition = "text") public String participants;
    /** What InboxInsights read in the newest mail: a language code, a topic code, haste; insightAt = read once. */
    @Column(name = "language", length = 8) public String language;
    @Column(name = "topic", length = 24) public String topic;
    @Column(name = "urgent", nullable = false) public boolean urgent;
    @Column(name = "insight_at") public Instant insightAt;
    /** The automatic reading (Claude) of the newest mail from outside: its own columns, the rules never touch them. */
    @Column(name = "ai_language", length = 8) public String aiLanguage;
    @Column(name = "ai_category", length = 24) public String aiCategory;
    @Column(name = "ai_summary", length = 300) public String aiSummary;
    @Column(name = "ai_needs_reply") public Boolean aiNeedsReply;
    /** The mail that reading was made of; another newest mail asks for a new reading. */
    @Column(name = "ai_message_id") public Long aiMessageId;
    @Column(name = "ai_at") public Instant aiAt;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
    @Column(name = "updated_at", nullable = false) public Instant updatedAt;
    /* Round 9, clean (docs/migrations/2026-12-10/inbox-round9-clean-postgresql.sql): the row's words of the newest
       mail and their kind (TEXT, SUMMARY, FILES, SUBJECT, EMPTY); null until a store or the cleaner's pass wrote them. */
    @Column(name = "preview", length = 240) public String preview;
    @Column(name = "preview_kind", length = 8) public String previewKind;
    /* Round 9, legs (inbox-round9-legs-postgresql.sql): null for a Gmail conversation that is one row (nearly all);
       else the chat key of this row's correspondent, on every row of that Gmail conversation (ThreadStore). */
    @Column(name = "leg", length = 300) public String leg;
    /* UX round 3 (docs/migrations/2026-12-11/inbox-chat-bulk-postgresql.sql, ChatBulk): set when someone moved this
       conversation to Gmail's Trash (TRASH) or Spam (SPAM) from the chats. The row and its mails stay, so "Ongedaan
       maken" brings back exactly what was there; every list, count and search leaves the row out (SHOWN / SHOWN_SQL).
       The mark goes when a mail of the conversation is in Gmail's inbox again (ThreadStore: restored in Gmail, or a new
       mail came in) and on undo. removedBatch: the bulk call that set it (its undo touches only its own rows). */
    @Column(name = "removed_as", length = 8) public String removedAs;
    @Column(name = "removed_at") public Instant removedAt;
    @Column(name = "removed_by", length = 100) public String removedBy;
    @Column(name = "removed_batch", length = 32) public String removedBatch;

    /* 2026-12-15, categories (MailSortListener, MailSortPass): the topics of its incoming mails, and its newest mail
       of a buyer. Derived; written without moving updated_at. */
    @Column(name = "topics", length = 60) public String topics;
    @Column(name = "ask_at") public Instant askAt;
    @Column(name = "ask_message_id") public Long askMessageId;

    /** HQL (alias t): the conversation is shown (not moved to Trash or Spam from the chats). */
    public static final String SHOWN = "t.removedAs is null";
    /** Native SQL (alias t over inbox_thread): the same. */
    public static final String SHOWN_SQL = "t.removed_as is null";
}
