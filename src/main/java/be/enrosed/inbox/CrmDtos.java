package be.enrosed.inbox;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** The shapes of the CRM side of /api/inbox (relations, notes, tasks, templates, proposals); names bind the frontend. */
public final class CrmDtos {
    private CrmDtos() {}

    /* ---- notes ---- */

    /** kind: NOTE, CALL or MEETING. mine: the caller wrote it (and may change or remove it). */
    public record Note(long id, InboxDtos.Party party, Long threadId, String kind, String body, String by, Instant at,
                       Instant editedAt, boolean mine) {}

    public record NoteInput(String partyType, Long partyId, Long threadId, String kind, String body) {}

    /* ---- tasks ---- */

    /** due: OVERDUE, TODAY, SOON (within a week), LATER, NONE (no day) or DONE. */
    public record Task(long id, String title, String detail, LocalDate dueOn, String dueTime, String assignee,
                       String assigneeName, InboxDtos.Party party, Long threadId, String threadSubject, Long documentId,
                       String documentNumber, String source, String createdBy, Instant createdAt, Instant doneAt,
                       String doneBy, String due) {}

    public record TaskInput(String title, String detail, LocalDate dueOn, String dueTime, String assignee,
                            String partyType, Long partyId, Long threadId, Long documentId, String source) {}

    public record TaskPage(List<Task> items, long overdue, long today) {}

    /* ---- templates ---- */

    public record Template(long id, String title, String language, String topic, String body, int position) {}

    public record TemplateInput(String title, String language, String topic, String body) {}

    /* ---- proposals ---- */

    /**
     * Something worth following up that nobody wrote down: kind QUOTE_QUIET (a quote sent days ago, no reaction),
     * QUOTE_SEEN (looked at, no answer) or REQUEST_OPEN (a website request without a quote). days: how long ago.
     */
    public record FollowUp(String key, String kind, InboxDtos.Party party, Long documentId, String documentNumber, int days,
                           BigDecimal amount, Long threadId, String language, Instant since, String email) {}

    public record DismissInput(String key) {}

    /* ---- relations ---- */

    /** One customer, supplier or prospect in the list; status: the customer's CRM status or the prospect's. */
    public record Relation(String type, long id, String name, String meta, String email, String phone, String status,
                           Instant lastContactAt, int openThreads, int threads, int openTasks, LocalDate nextTaskOn,
                           int documents, int openQuotes) {}

    public record RelationPage(List<Relation> items, String nextCursor, int total, Map<String, Integer> counts) {}

    /**
     * A customer's money in a row: quotes waiting on the customer (count and total excl. VAT), what was invoiced in
     * the last twelve months (excl. VAT, credit notes taken off), invoices not fully paid (count and what is still
     * open incl. VAT), and the newest document.
     */
    public record Figures(int openQuotes, BigDecimal openQuotesTotal, BigDecimal invoicedYear, int unpaidCount,
                          BigDecimal unpaidTotal, int documents, LocalDate lastDocumentOn, String lastDocumentNumber,
                          Long lastDocumentId) {}

    /** A contact moment ticked on the customer in the ERP (Gemaild, Gebeld ...). */
    public record Touch(String kind, String label, Instant at, String by) {}

    public record RelationCard(String type, long id, String name, String meta, String status, LocalDate since,
                               String language, String contact, List<String> emails, String phone, String website,
                               String vatNumber, String address, String countryCode, String remarks, Figures figures,
                               int threads, int openThreads, Instant lastInAt, Instant lastOutAt, List<Touch> touches,
                               List<Task> tasks) {}

    /** One thing that happened with a party; kind names which field is filled: THREAD, MOMENT, NOTE, TASK or TOUCH. */
    public record TimelineItem(String key, String kind, Instant at, InboxDtos.ThreadRow thread, InboxDtos.Moment moment,
                               Note note, Task task, Touch touch) {}

    public record Timeline(List<TimelineItem> items, String nextCursor) {}

    /* ---- notifications ---- */

    public record PushTestInput(String endpoint) {}
}
