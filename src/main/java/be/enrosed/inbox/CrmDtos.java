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

    /** One text per template, written in Dutch. language is always null since round 7 (kept for older screens). */
    public record Template(long id, String title, String language, String topic, String body, int position) {}

    /** language is accepted and ignored: a template has one text, put in the other side's language when it is used. */
    public record TemplateInput(String title, String language, String topic, String body) {}

    public record TemplateRenderInput(String language) {}

    /**
     * A template's text in a language, its blanks still in place. translated: false when the text is the template
     * as written (Dutch was asked, or the server has no key for Claude); language then says nl.
     */
    public record RenderedTemplate(String text, String language, boolean translated) {}

    /* ---- proposals ---- */

    /**
     * Something worth following up that nobody wrote down: kind QUOTE_QUIET (a quote sent days ago, no reaction),
     * QUOTE_SEEN (looked at, no answer), REQUEST_OPEN (a website request without a quote), REORDER_DUE (a customer
     * who usually orders more often than now; no document) or MAIL_WAITING (a conversation that waits on us for days;
     * no document, threadId set). days: how long ago. amount: the document's total excl. VAT, as the Pijplijn shows it.
     */
    public record FollowUp(String key, String kind, InboxDtos.Party party, Long documentId, String documentNumber, int days,
                           BigDecimal amount, Long threadId, String language, Instant since, String email,
                           /* REORDER_DUE: the usual number of days between two invoices. */
                           Integer everyDays,
                           /* Who it is about in words (the party, or the sender nobody linked yet), and for MAIL_WAITING the subject. */
                           String name, String subject) {}

    public record DismissInput(String key) {}

    /* ---- relations ---- */

    /** One customer, supplier or prospect in the list; status: the customer's CRM status or the prospect's. */
    public record Relation(String type, long id, String name, String meta, String email, String phone, String status,
                           Instant lastContactAt, int openThreads, int threads, int openTasks, LocalDate nextTaskOn,
                           int documents, int openQuotes) {}

    public record RelationPage(List<Relation> items, String nextCursor, int total, Map<String, Integer> counts) {}

    /** Someone who wrote to us in a relation's conversations: collected from the mail itself, nobody types them in. */
    public record Person(String name, String email, Instant lastAt, int mails) {}

    /** The customer's login on the website: status as the ERP keeps it, and when they last came in. */
    public record WebLogin(String status, Instant lastLoginAt, String email) {}

    /** One product a customer bought, with the pieces over the last twelve months. */
    public record Bought(String name, int quantity) {}

    /**
     * How a customer buys: how many invoices so far, the newest, the usual number of days between two (from three
     * invoices on), how long ago the newest was, whether that is clearly longer than usual ("due"), and what they
     * bought most in the last twelve months.
     */
    public record Buying(int orders, LocalDate lastOrderOn, Integer everyDays, Integer daysSince, boolean due, List<Bought> top) {}

    /** A file that came or went with a relation's mail; download through /attachments/{id}. */
    public record RelationFile(long id, String fileName, String mimeType, long sizeBytes, Instant at, String direction,
                               long threadId, String subject) {}

    public record TagsInput(List<String> tags) {}

    /** A label in use, with how many relations carry it. */
    public record TagCount(String tag, int count) {}

    public record ConvertInput(Long customerId) {}

    /* ---- pipeline ---- */

    /** One quote on its way: where it stands since when, for whom, and what it is worth excl. VAT. */
    public record Deal(long documentId, String number, InboxDtos.Party party, BigDecimal amount, Instant since, int days,
                       LocalDate validUntil, Long threadId) {}

    /** stage: REQUEST, DRAFT, SENT, VIEWED, CHANGE or WON. */
    public record Stage(String stage, int count, BigDecimal total, List<Deal> deals) {}

    /**
     * The quotes on their way, by stage, with what is open in all (sent, viewed, change asked), what was won and lost
     * in the last thirty days, and the share won of what was decided in ninety days (null without decisions).
     */
    public record Pipeline(List<Stage> stages, BigDecimal openTotal, int openCount, BigDecimal wonTotal, int wonCount,
                           int lostCount, Integer wonPercent) {}

    /* ---- AI ---- */

    /**
     * The input of POST /threads/{id}/ai/draft. hint alone is the draft of before the UX round, word for word. UX round
     * (2026-12-10, be-contract.md 13.2), every field optional: task REPLY|IMPROVE|SHORTER|FORMAL|FRIENDLY|TRANSLATE
     * (REPLY; an unknown word is REPLY); language MAIL|CUSTOMER|OTHER|TEXT (MAIL; TEXT, capability "ai-own-language":
     * the language of the text itself, on IMPROVE, SHORTER, FORMAL and FRIENDLY only, else MAIL); languageCode two letters from
     * AiOptions.languages, required with OTHER; formal (true): u / vous / Sie, false the informal form; useHistory,
     * useErp, useNotes (true): the conversation, the ERP facts, the internal notes in the question; text (at most 20,000
     * characters): the writer's own text, required for every task except REPLY.
     */
    public record AiDraftInput(String hint, String task, String language, String languageCode, Boolean formal,
                               Boolean useHistory, Boolean useErp, Boolean useNotes, String text) {}

    /** UX round (be-contract.md 13.1): a language the writer can choose, its name in Dutch. */
    public record AiLanguage(String code, String name) {}

    /**
     * UX round (be-contract.md 13.1), GET /threads/{id}/ai/options: what the Claude sheet offers for this conversation.
     * mailLanguage: the language of the newest mail from the other side (null without one, or unknown);
     * customerLanguage: the language on file for the relation (null when none or no relation); languages: the list for
     * "Andere…"; hasErpFacts / hasNotes: whether the question would hold ERP facts / internal notes; erpShared (UX round 2,
     * additive): what the switch "ERP-gegevens" (useErp) shares, in a few Dutch words ("Klantgegevens · Actieve klant",
     * "2 open offertes", "1 onbetaalde factuur", "Stappen rond dit gesprek"; empty when nothing).
     */
    public record AiOptions(String mailLanguage, String customerLanguage, List<AiLanguage> languages,
                            boolean hasErpFacts, boolean hasNotes, List<String> erpShared) {}

    /** UX round (be-contract.md 13.5): POST /ai/search, a question in plain words (at most 300 characters). */
    public record AiSearchInput(String question) {}

    /**
     * UX round (be-contract.md 13.5): the search filters Claude read in a question, each checked by the server; every
     * field may be null. words: for /chats?q= and /files?q=; files: the question is about files; kind PDF|IMAGE|DOC|
     * SHEET|OTHER; person: a name; chat: a chat key, only when exactly one chat the caller sees fits person; direction
     * IN|OUT; after / before: yyyy-mm-dd, after never later than before; note: one Dutch line of at most 80 characters.
     */
    public record AiSearch(String words, Boolean files, String kind, String person, String chat, String direction,
                           String after, String before, String note) {}

    /** dutch: the same reply in Dutch, null when the reply is Dutch. truncated: older mails were left out of the question. */
    public record AiDraft(String text, String dutch, String language, boolean truncated) {}

    /**
     * A translation (AiTranslated in the frontend). language: two lower-case letters, the language a mail was written
     * in (null when not known) or the language the writer's own text is in now. truncated: a mail too long to send
     * whole was translated up to the cut.
     */
    public record AiTranslation(String text, String language, boolean truncated) {}

    /**
     * The writer's own text and the language (two letters) to put it in. key: the chat it is written in; not used,
     * the screen names the language and nothing about the correspondent is needed to translate.
     */
    public record AiTranslateTextInput(String text, String to, String key) {}

    /**
     * For standalone drafts. No mailbox, recipients, thread or ERP data. wish (B1, optional, at most 300 characters):
     * "Zelf zeggen", what the colleague wants changed, in their own words.
     */
    public record AiRewriteTextInput(String text, String to, String style, String wish) {}

    public record AiText(String text, boolean truncated) {}

    /** A reviewable draft or a reading of one day. No planner or mailbox IDs are accepted here. */
    public record AgendaInput(String mode, String text, LocalDate day) {}
    public record AgendaPreview(String kind, String title, LocalDate onDate, String atTime,
                                String note, String review) {}

    /**
     * available: the server has a key for Claude. auto: new incoming mail is read by itself (the team's switch, and
     * the server allows it). autoToday / autoDailyMax: mails read today and the most that are read in a day.
     */
    public record AiSettings(boolean available, boolean auto, int autoToday, int autoDailyMax) {}

    public record AiSettingsInput(Boolean auto) {}

    /**
     * A customer's money in a row: quotes waiting on the customer (count and total excl. VAT), what was invoiced in
     * the last twelve months (excl. VAT, credit notes taken off), invoices not fully paid (count and what is still
     * open incl. VAT), and the newest document.
     */
    /**
     * Apps round (2026-12-18): overdueCount and overdueTotal are the unpaid invoices whose due date lies before today,
     * a part of unpaidCount and unpaidTotal (open amount incl. VAT).
     */
    public record Figures(int openQuotes, BigDecimal openQuotesTotal, BigDecimal invoicedYear, int unpaidCount,
                          BigDecimal unpaidTotal, int documents, LocalDate lastDocumentOn, String lastDocumentNumber,
                          Long lastDocumentId, int overdueCount, BigDecimal overdueTotal) {}

    /** A supplier's open purchase order on its card: no amounts. name: its nickname, else its number. */
    public record OpenPurchase(long id, String number, String name, String status, LocalDate arrivesOn) {}

    /** A contact moment ticked on the customer in the ERP (Gemaild, Gebeld ...). */
    public record Touch(String kind, String label, Instant at, String by) {}

    public record RelationCard(String type, long id, String name, String meta, String status, LocalDate since,
                               String language, String contact, List<String> emails, String phone, String website,
                               String vatNumber, String address, String countryCode, String remarks, Figures figures,
                               int threads, int openThreads, Instant lastInAt, Instant lastOutAt, List<Touch> touches,
                               List<Task> tasks, List<Person> people, WebLogin webLogin, Buying insight, List<String> tags,
                               List<OpenPurchase> openPurchases) {}

    /** One thing that happened with a party; kind names which field is filled: THREAD, MOMENT, NOTE, TASK or TOUCH. */
    public record TimelineItem(String key, String kind, Instant at, InboxDtos.ThreadRow thread, InboxDtos.Moment moment,
                               Note note, Task task, Touch touch) {}

    public record Timeline(List<TimelineItem> items, String nextCursor) {}

    /* ---- notifications ---- */

    public record PushTestInput(String endpoint) {}
}
