package be.enrosed.inbox;

import java.util.List;

/**
 * UX round 3 (2026-12-11, be-contract.md 14, capability "bulk"): chats selected in the list, moved to Gmail's Trash or
 * Spam, and "Ongedaan maken". ChatBulk does the work.
 */
public final class ChatBulkDtos {
    private ChatBulkDtos() {}

    /**
     * POST /chats/bulk. chatKeys: 1..200 keys as the lists hand them out; action TRASH or SPAM; dryRun true only counts
     * (it changes nothing and gives no undoToken).
     */
    public record BulkInput(List<String> chatKeys, String action, Boolean dryRun) {}

    /** POST /chats/bulk/undo. */
    public record BulkUndoInput(String undoToken) {}

    /**
     * A chat that was not (or not wholly) moved, or not brought back. reason: OUTBOX (a mail of it waits in the outbox,
     * HELD or SENDING), GONE (no conversation of it the caller sees), RECONNECT (its mailbox needs a new connection),
     * GMAIL (Gmail refused or could not be reached now; try again).
     */
    public record BulkFailure(String chatKey, String reason) {}

    /**
     * The answer of both calls. chats, mails, threads: what goes (dry run) or went (the conversations, which are Gmail
     * conversations, and their mails); done: the chats wholly moved, or wholly brought back (0 on a dry run); failed:
     * see BulkFailure; undoToken: for POST /chats/bulk/undo, at least 60 s (10 minutes), only when something moved.
     */
    public record BulkResult(int chats, int mails, int threads, int done, List<BulkFailure> failed, String undoToken) {}
}
