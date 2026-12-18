package be.enrosed.inbox;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 2026-12-15, capability "categories" (work/mail-snel/notes/CONTRACT-MAIL.md). RowSort stands flat in every ChatRow
 * (@JsonUnwrapped), CategoryCounts in the summary's counts; the bills are GET /api/inbox/bills.
 */
public final class ChatSortDtos {
    private ChatSortDtos() {}

    /**
     * ChatRow. tags: as the category lists count this chat, the badge's first; null while the capability is off.
     * INTERNAL rows always have []: there is no outside customer or supplier to classify.
     * hit: in a sales list, the mail that asked; else null.
     */
    public record RowSort(List<String> tags, SortHit hit) {
        static final RowSort NONE = new RowSort(null, null);
        static final RowSort INTERNAL = new RowSort(List.of(), null);
    }

    public record SortHit(long messageId, String subject, String from, Instant sentAt) {}

    /** Summary counts.categories; null while the capability is off. payments: open bills; the others: chats. */
    public record CategoryCounts(long payments, long sales, long tica, long esta, long containers, long important, long other) {}

    /**
     * B5 (CONTRACT-MAIL "Claude" C2), flat in every ChatMessage: the bill this mail belongs to in the caller's Betalingen
     * (null when none) and whether it asks for a price as Verkoopkansen reads it. Both null while the capability is off.
     */
    public record MessageSort(MessageBill bill, Boolean asksPrice) {
        static final MessageSort NONE = new MessageSort(null, null);
        static final MessageSort NOTHING = new MessageSort(null, false);
    }

    /** The bill of a mail, as its row in /bills says it; messageId: that row's mail. */
    public record MessageBill(long messageId, String reference, String amount, boolean reminder, int mails, boolean open,
                              String closedBy, Instant doneAt, String doneByName, BillErp erp) {}

    public record BillFile(long id, String fileName, String mimeType, long sizeBytes) {}

    /** state PAID, BOOKED or BANK; label "Kost", "PO-2026-021", ...; key as the invoice finder spells it ("cost:12", "pi:4"), "line:90" for BANK. */
    public record BillErp(String state, String key, String label, LocalDate on) {}

    /** One bill: its row is the newest mail that carries the document, else its newest mail. closedBy null, DONE or ERP. */
    public record Bill(long messageId, long threadId, String chatKey, String name, InboxDtos.Party party, String initials, int hue,
                       InboxDtos.Address from, String subject, String excerpt, Instant sentAt, boolean unread,
                       List<BillFile> files, boolean hasFiles, String reference, String amount, boolean reminder, int mails,
                       boolean notice, boolean open, String closedBy, Instant doneAt, String doneByName, BillErp erp) {}

    /** olderThan30 (EIGEN-BLIK 6): open bills whose newest mail is older than 30 days, as olderThanDays 30 would tick. */
    public record BillPage(List<Bill> items, String nextCursor, long open, long olderThan30, String stamp) {}

    /** POST /bills/done: messageIds (at most 1000) or olderThanDays (with done true). */
    public record BillsDoneInput(List<Long> messageIds, Integer olderThanDays, Boolean done) {}

    /** open: open bills after the change; olderThan30 as on BillPage; messageIds: the rows that changed, for undo. */
    public record BillsDone(long open, long olderThan30, List<Long> messageIds) {}
}
