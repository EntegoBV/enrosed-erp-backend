package be.enrosed.inbox;

import java.time.Instant;
import java.util.List;

/**
 * Round 9, capability "fast" (package be-fast; be-contract.md sections 5, 6 and 8). The three parts (MessageFast,
 * RowFast, SummaryFast) are wired into ChatMessage, ChatRow and Summary with @JsonUnwrapped, so their components stand
 * flat in the JSON. Every mail, row and summary the chats answer carries its part, so each field is always present.
 */
public final class ChatFastDtos {
    private ChatFastDtos() {}

    /**
     * ChatMessage: hasHtml, whether the mail has an HTML version on the server, also when the answer left it out
     * (html=0, be-contract.md 5.1). Only meaningful when bodyLoaded; false for a shell.
     */
    public record MessageFast(boolean hasHtml) {}

    /**
     * ChatRow (be-contract.md 5.5, 8.2, 8.5). changedAt: the newest change to the chat's mails or marks (the newest
     * updated_at of its conversations and of its own row in inbox_chat); pinned: Vastmaken, for the whole team;
     * scopeRule: what someone chose for the sender of an address chat ("people" or "notifications"), else null.
     * lastInboundAt (2026-12-18): the newest mail from the other side among the conversations of the list the row stands
     * in; the start of time (1970-01-01T00:00:00Z) when they never wrote there, so it is never missing on a row with
     * mail (missing or null: an older server, or a chat without mail). What an app sends back as seenAt with
     * Afgehandeld (ChatDtos.ChatArchiveInput).
     */
    public record RowFast(Instant changedAt, boolean pinned, String scopeRule, Instant lastInboundAt) {}

    /** Summary: the figures of the chips and the Meldingen row (be-contract.md 5.4). */
    public record SummaryFast(ChatCounts counts) {}

    /**
     * How many rows GET /chats answers in all for each scope and filter, over every mailbox the caller sees: all is
     * filter ALL (not Afgehandeld); unread and starred count Afgehandeld chats too, as their filters do.
     */
    public record ChatCounts(PeopleCounts people, NoticeCounts notifications,
                             /* 2026-12-15, capability "categories": null while it is off. */
                             ChatSortDtos.CategoryCounts categories) {}

    public record PeopleCounts(long all, long unread, long toAnswer, long starred, long archived) {}

    public record NoticeCounts(long all, long unread) {}

    /** One real file of a chat (GET /chat/files, be-contract.md 6.4); width, height and thumb as on Attachment. */
    public record ChatFile(long id, String fileName, String mimeType, long sizeBytes, Integer width, Integer height,
                           boolean thumb, long messageId, long threadId, Instant at, String direction) {}

    /** A page of a chat's files, newest first; nextCursor null on the last page. */
    public record ChatFilePage(List<ChatFile> items, String nextCursor) {}

    /** The answer of GET /chat/search (be-contract.md 8.3): total counts up to 500. */
    public record ChatSearchResult(long total, List<ChatSearchHit> hits) {}

    /** A mail of the chat that holds every word; open it with GET /chat?key=…&through=<messageId>. */
    public record ChatSearchHit(long messageId, long threadId, Instant sentAt, String direction, String excerpt) {}

    /* ---- inputs ---- */

    /** POST /chat/pin. */
    public record ChatPinInput(String key, Boolean pinned) {}

    /** POST /chat/scope: scope "notifications", "people" or null (the server judges by itself again). */
    public record ChatScopeInput(String key, String scope) {}
}
