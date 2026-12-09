package be.enrosed.inbox;

/**
 * Round 9, capability "fast" (package be-fast fills these; be-contract.md sections 5, 6 and 8). The three parts
 * (MessageFast, RowFast, SummaryFast) are wired into ChatMessage, ChatRow and Summary with @JsonUnwrapped, so their
 * components stand flat in the JSON. be-base made every record empty and passes null parts (which write nothing);
 * be-fast owns the methods that build those shapes and answers a part for each once it is in.
 */
public final class ChatFastDtos {
    private ChatFastDtos() {}

    /** ChatMessage: what the flags of GET /chat add to a mail. */
    public record MessageFast() {}

    /** ChatRow: changedAt, pinned, scopeRule (be-contract.md 5.5, 8.2, 8.5). */
    public record RowFast() {}

    /** Summary: counts (be-contract.md 5.4). */
    public record SummaryFast() {}

    /** One file of a chat (GET /chat/files, be-contract.md 6.4). */
    public record ChatFile() {}

    /** The answer of GET /chat/search (be-contract.md 8.3). */
    public record ChatSearchResult() {}
}
