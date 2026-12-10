package be.enrosed.inbox;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** The shapes of /api/inbox; field names follow the frontend contract (core/api/inbox-api.ts) exactly. */
public final class InboxDtos {
    private InboxDtos() {}

    public record Party(String type, long id, String name) {}

    public record Address(String name, String email) {}

    public record ThreadRow(long id, long mailboxId, String mailbox, String subject, String snippet, Instant lastMessageAt,
                            String lastDirection, int messageCount, boolean unread, boolean starred, boolean hasAttachments,
                            String state, LocalDate followUpOn, String assignee, String assigneeName, String kind,
                            Party party, String counterpartName, String counterpartEmail,
                            /* What InboxInsights read in the newest mail: a topic code, haste, a language code. */
                            String topic, boolean urgent, String language) {}

    public record ThreadPage(List<ThreadRow> items, String nextCursor) {}

    /**
     * Round 9 (be-fast, be-contract.md 6.1): width and height of a picture in pixels (as it stands upright; a PDF: its
     * first page at 72 dpi), known once its first thumbnail was made, else null; thumb: a thumbnail can be asked
     * (GET /attachments/{id}/thumb): png, jpeg, gif, webp up to 14 MB or pdf up to 10 MB, and no earlier try failed.
     */
    public record Attachment(long id, String fileName, String mimeType, long sizeBytes, boolean inline, Integer width,
                             Integer height, boolean thumb) {
        /** An attachment row as the shapes show it. */
        static Attachment of(InboxAttachmentEntity row) {
            return new Attachment(row.id, row.fileName, row.mimeType, row.sizeBytes, row.inlinePart, row.width, row.height,
                    MailThumbs.offered(row.mimeType, row.sizeBytes, row.thumbState));
        }
    }

    /** erpDocumentId/erpDocumentNumber: the sales document the ERP sent with this mail (MailboxRoute), else null. */
    public record Message(long id, String direction, Address from, List<Address> to, List<Address> cc, Instant sentAt,
                          String snippet, boolean unread, String bodyHtml, String bodyText, String quotedText,
                          boolean hasQuote, boolean bodyReady, List<Attachment> attachments, String sentBy,
                          Long erpDocumentId, String erpDocumentNumber) {}

    /** ThreadRow's fields plus the conversation itself (a record cannot extend another). */
    public record ThreadDetail(long id, long mailboxId, String mailbox, String subject, String snippet,
                               Instant lastMessageAt, String lastDirection, int messageCount, boolean unread,
                               boolean starred, boolean hasAttachments, String state, LocalDate followUpOn,
                               String assignee, String assigneeName, String kind, Party party, String counterpartName,
                               String counterpartEmail, List<Message> messages, List<Address> participants,
                               List<Address> replyTo, List<Address> replyCc, boolean canSend, String linkSource,
                               List<Moment> moments, String topic, boolean urgent, String language, Insight insight,
                               List<CrmDtos.Note> notes, List<CrmDtos.Task> tasks,
                               /* The linked party's contact person as the ERP has it: whom an answer greets. */
                               String partyContact) {
        static ThreadDetail of(ThreadRow row, List<Message> messages, List<Address> participants, List<Address> replyTo,
                               List<Address> replyCc, boolean canSend, String linkSource, List<Moment> moments,
                               Insight insight, List<CrmDtos.Note> notes, List<CrmDtos.Task> tasks, String partyContact) {
            return new ThreadDetail(row.id(), row.mailboxId(), row.mailbox(), row.subject(), row.snippet(),
                    row.lastMessageAt(), row.lastDirection(), row.messageCount(), row.unread(), row.starred(),
                    row.hasAttachments(), row.state(), row.followUpOn(), row.assignee(), row.assigneeName(), row.kind(),
                    row.party(), row.counterpartName(), row.counterpartEmail(), messages, participants, replyTo, replyCc,
                    canSend, linkSource, moments, row.topic(), row.urgent(), row.language(), insight, notes, tasks, partyContact);
        }
    }

    /** What the sender's signature gives away (InboxInsights.Found), for calling back or a new customer's form. */
    public record Found(List<String> phones, List<String> websites, String vatNumber, String person, String company) {}

    /** A party an unknown sender resembles; reason: ADDRESS, COMPANY, CONTACT, NAME, DOMAIN or SIGNATURE. */
    public record Suggestion(String type, long id, String name, String meta, String reason) {}

    /** The smart reading of a conversation: what was found in the newest mail, and who the sender may be. */
    public record Insight(Found found, List<Suggestion> suggestions) {}

    /**
     * Something the ERP did with a party, drawn among the mails (InboxMoments). kind: REQUEST (a website request),
     * ORDERED, ORDER_CHANGED and IN_PROCESS (a website order), SENT and ISSUED (a quote, invoice or credit note),
     * VIEWED, CHANGE_ASKED, SIGNED and REJECTED (the customer on the quote link), CANCELLED, PAID, SHIPPED, CONTACT
     * (the website's contact form). documentType: OFFERTE, FACTUUR or CREDITNOTA; amount: the total incl. VAT in euro,
     * null when it could not be priced.
     */
    public record Moment(String key, String kind, Instant at, String actor, boolean byCustomer, String summary,
                         String detail, Long documentId, String documentNumber, String documentType,
                         String documentStatus, java.math.BigDecimal amount, Long inquiryId, String inquiryReference,
                         String excerpt) {}

    /** partyName: the party as the address book knows it, for a contact with moments but no mail yet. */
    public record MomentPage(List<Moment> items, String nextCursor, String partyName) {}

    public record Staff(String username, String displayName) {}

    /**
     * tasksDue: my follow-up tasks of today and earlier that are not done. unreadChats, toAnswer: the chats with people
     * (round 7, ChatDtos) that hold unread mail from the other side, and the ones that wait on us; unreadChats is the
     * one mail number every screen shows. unreadNotices (round 8): the Meldingen chats (automatic and internal mail)
     * that hold unread mail, counted the same way, for the Meldingen row.
     */
    public record Summary(long open, long waiting, long openMine, long waitingMine, long mailboxes, long needsReconnect,
                          boolean demoOnly, Instant lastSyncAt, String changeToken, List<Staff> staff, long tasksDue,
                          long unreadChats, long toAnswer, long unreadNotices,
                          /* The server has a key for Claude: concept answers, translations and summaries are offered. */
                          boolean aiAvailable,
                          /* Round 9 (be-contract.md 2): the sorted words of the Capability beans that are on; the
                             outbox part (be-send) and the counts part (be-fast) stand flat beside them. */
                          List<String> capabilities,
                          @com.fasterxml.jackson.annotation.JsonUnwrapped OutboxDtos.SummarySend send,
                          @com.fasterxml.jackson.annotation.JsonUnwrapped ChatFastDtos.SummaryFast fast) {}

    /**
     * erpSender: the ERP's customer mail (quotes, invoices, ...) leaves through this mailbox (MailboxRoute).
     * sendAs: the addresses it can send from, its own first (InboxSenders; each {email, name, primary, isDefault}).
     * syncProblem: one Dutch sentence once reading new mail failed three times in a row; null while it works.
     */
    public record Mailbox(long id, String email, String displayName, String provider, String status, String statusDetail,
                          String owner, String ownerName, String visibility, boolean mine, Instant lastSyncAt,
                          boolean backfillDone, long threadCount, String signature, boolean erpSender,
                          List<InboxSenders.Sender> sendAs, String syncProblem) {}

    public record Mailboxes(boolean googleConfigured, String redirectUri, boolean demoAvailable, List<Mailbox> items) {}

    public record PartyMatch(String type, long id, String name, String email, String meta) {}

    public record StartAnswer(String url) {}

    /* ---- inputs ---- */

    public record ReadInput(Boolean read) {}

    public record StarInput(Boolean starred) {}

    public record StateInput(String state, LocalDate followUpOn) {}

    public record AssigneeInput(String username) {}

    public record PartyInput(String type, Long id, String remember) {}

    public record PartyRef(String type, Long id) {}

    public record ReplyInput(List<String> to, List<String> cc, String body, String state, LocalDate followUpOn) {}

    public record ComposeInput(Long mailboxId, List<String> to, List<String> cc, String subject, String body,
                               PartyRef party) {}

    /** One uploaded file of a reply or a new mail. */
    public record Upload(String fileName, String mimeType, byte[] bytes) {}
}
