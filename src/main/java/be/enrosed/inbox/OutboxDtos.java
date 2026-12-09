package be.enrosed.inbox;

/**
 * Round 9, capability "outbox" (package be-send fills these; be-contract.md section 4): sending with a hold. The
 * three parts (MessageSend, RowSend, SummarySend) are wired into ChatMessage, ChatRow and Summary with @JsonUnwrapped,
 * so their components stand flat in the JSON. be-base made every record empty; a null part writes nothing, so once
 * be-send is in, ChatSend answers a part for every mail, row and summary it is asked about.
 */
public final class OutboxDtos {
    private OutboxDtos() {}

    /** ChatMessage: clientId, bcc (be-contract.md 3.1, 4.7). */
    public record MessageSend() {}

    /** ChatRow: pending (be-contract.md 4.6). */
    public record RowSend() {}

    /** Summary: outbox, the caller's own open items (be-contract.md 4.6). */
    public record SummarySend() {}

    /** One outbox item (be-contract.md 4.2); inside ChatDetail.outbox its "now" is null. */
    public record OutboxItem() {}

    /** A file of an outbox item: id, fileName, mimeType, sizeBytes. */
    public record OutboxFile() {}

    /** Why an item did not leave, or may have: code, message, retryable (be-contract.md 4.9). */
    public record OutboxError() {}

    /** The JSON "payload" part of POST /outbox (be-contract.md 4.2). */
    public record OutboxInput() {}

    /** The answer of POST /outbox: item, chat, repeated. */
    public record OutboxAnswer() {}

    /** The answer of GET /outbox/{id}: item, message, chat. */
    public record OutboxStatus() {}

    /** GET /mails/{id}/reply-defaults (be-contract.md 4.8). */
    public record ReplyDefaults() {}
}
