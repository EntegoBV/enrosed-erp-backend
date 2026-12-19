package be.enrosed.inbox;

import java.time.Instant;
import java.util.List;

/**
 * Round 9, capability "outbox" (package be-send; be-contract.md section 4): sending with a hold. The three parts
 * (MessageSend, RowSend, SummarySend) are wired into ChatMessage, ChatRow and Summary with @JsonUnwrapped, so their
 * components stand flat in the JSON. ChatSend answers a part for every mail, row and summary it is asked about, so
 * each of these fields is present (null where the contract says so).
 */
public final class OutboxDtos {
    private OutboxDtos() {}

    /** ChatMessage: clientId (the outbox item this mail came from, else null) and bcc ([] for all other mail). */
    public record MessageSend(String clientId, List<InboxDtos.Address> bcc) {}

    /** ChatRow: pending, the newest open item of the chat (null: nothing waits). */
    public record RowSend(Pending pending) {}

    /** What a row shows instead of its preview while a mail of the chat waits, leaves or failed. */
    public record Pending(long id, String clientId, String state, String preview, Instant at, boolean mine) {}

    /** Summary: outbox, the caller's own open items. Never null once be-send is in. */
    public record SummarySend(OutboxCounts outbox) {}

    /** The caller's own open items by state; failed + maybeSent > 0: a mail did not leave (or may have). */
    public record OutboxCounts(long held, long sending, long failed, long maybeSent) {}

    /**
     * One outbox item (be-contract.md 4.2). to, cc, bcc: exactly who gets it, fixed at acceptance. now: the server's
     * clock when the answer was made (count down with sendAt - now); null inside ChatDetail.outbox.
     * mailLanguage: the optional language kept with a full signature. The signature mode stays a separate field.
     */
    public record OutboxItem(long id, String clientId, String chatKey, Long threadId, Long replyToMessageId,
                             Long forwardOfMessageId, String state, Instant createdAt, Instant sendAt, Instant now,
                             long mailboxId, InboxDtos.Address from, List<InboxDtos.Address> to,
                             List<InboxDtos.Address> cc, List<InboxDtos.Address> bcc, String subject, String body,
                             boolean quote, String signature, List<OutboxFile> files, String sentBy, boolean mine,
                             Long messageId, Instant sentAt, OutboxError error, String mailLanguage) {}

    /** A file of an outbox item: id, fileName, mimeType, sizeBytes. */
    public record OutboxFile(long id, String fileName, String mimeType, long sizeBytes) {}

    /** Why an item did not leave, or may have: code, message, retryable (be-contract.md 4.9). */
    public record OutboxError(String code, String message, boolean retryable) {}

    /**
     * The JSON "payload" part of POST /outbox (be-contract.md 4.2). Boxed values are optional; the defaults are the
     * contract's (holdSeconds 10, quote true, signature FULL, forwardFiles true, allowDuplicate false).
     * mailLanguage: optional two-letter language of the outgoing body, independent of the Dutch reading.
     */
    public record OutboxInput(String clientId, String key, String body, Long threadId, Long replyToMessageId,
                              String subject, List<String> to, List<String> cc, List<String> bcc, String from,
                              Long mailboxId, Integer holdSeconds, Boolean quote, String signature, String dutch,
                              Long forwardOfMessageId, Boolean forwardFiles, Boolean allowDuplicate, String mailLanguage) {}

    /** The answer of POST /outbox: the item, its chat's row (null when the chat has no row), repeated. */
    public record OutboxAnswer(OutboxItem item, ChatDtos.ChatRow chat, boolean repeated) {}

    /** The answer of GET /outbox/{id}: the item, the stored mail once it is SENT and stored, the chat's row. */
    public record OutboxStatus(OutboxItem item, ChatDtos.ChatMessage message, ChatDtos.ChatRow chat) {}

    /** The answer of GET /outbox: the open items (or the one of a clientId) and the server's clock. */
    public record OutboxList(List<OutboxItem> items, Instant now) {}

    /** GET /mails/{id}/reply-defaults (be-contract.md 4.8). from: our address that mail was written to, or null. */
    public record ReplyDefaults(long messageId, long threadId, long mailboxId, String subject,
                                List<InboxDtos.Address> to, List<InboxDtos.Address> cc, String from, ReplyQuote quote) {}

    /** What an answer to that mail quotes: its writer, when, and its first words. */
    public record ReplyQuote(InboxDtos.Address from, Instant sentAt, String excerpt) {}
}
