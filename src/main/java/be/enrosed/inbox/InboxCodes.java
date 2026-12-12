package be.enrosed.inbox;

import java.util.List;

/**
 * Round 9 (be-build.md 4.1 B5): the machine codes of the mail app's refusals and outcomes, as be-contract.md section 9
 * lists them. A client decides on the code and shows the message. Codes are never renamed or removed (contract C1).
 */
public final class InboxCodes {
    private InboxCodes() {}

    /* Refusals at POST /outbox and the old POST /chat/messages (be-contract.md 4.9). */
    public static final String EMPTY = "EMPTY";
    public static final String BODY_TOO_LONG = "BODY_TOO_LONG";
    public static final String SUBJECT_TOO_LONG = "SUBJECT_TOO_LONG";
    public static final String FILES_TOO_LARGE = "FILES_TOO_LARGE";
    public static final String ADDRESS_INVALID = "ADDRESS_INVALID";
    public static final String NO_RECIPIENT = "NO_RECIPIENT";
    public static final String TOO_MANY_RECIPIENTS = "TOO_MANY_RECIPIENTS";
    public static final String SENDER_NOT_ALLOWED = "SENDER_NOT_ALLOWED";
    public static final String NO_MAILBOX = "NO_MAILBOX";
    public static final String RECONNECT = "RECONNECT";
    public static final String MAILBOX_GONE = "MAILBOX_GONE";
    public static final String THREAD_GONE = "THREAD_GONE";
    public static final String REPLY_TARGET_GONE = "REPLY_TARGET_GONE";
    public static final String CHAT_GONE = "CHAT_GONE";
    public static final String INVALID = "INVALID";
    public static final String DUPLICATE = "DUPLICATE";
    public static final String TOO_MANY_PENDING = "TOO_MANY_PENDING";
    public static final String OUTBOX_OFF = "OUTBOX_OFF";
    public static final String NOT_SUPPORTED = "NOT_SUPPORTED";
    public static final String FORWARD_FILE = "FORWARD_FILE";

    /* Refusals of the other outbox calls. */
    public static final String TOO_LATE = "TOO_LATE";
    public static final String NOT_RETRYABLE = "NOT_RETRYABLE";
    public static final String ACTIVE = "ACTIVE";
    public static final String NOT_YOURS = "NOT_YOURS";
    public static final String OUTBOX_GONE = "OUTBOX_GONE";

    /* Outcomes of a send (an outbox item's error, or the old synchronous send's 409). */
    public static final String NOT_SENT = "NOT_SENT";
    public static final String RATE_LIMITED = "RATE_LIMITED";
    public static final String EXPIRED = "EXPIRED";
    public static final String MAYBE_SENT = "MAYBE_SENT";
    public static final String SENT_NOT_STORED = "SENT_NOT_STORED";

    /* Attachments and thumbnails (be-contract.md 6.2, 6.3). */
    public static final String BUSY = "BUSY";
    public static final String NO_THUMB = "NO_THUMB";
    public static final String THUMBS_OFF = "THUMBS_OFF";

    /* Small things (be-contract.md 8). */
    public static final String PIN_LIMIT = "PIN_LIMIT";
    public static final String LINKED = "LINKED";

    /* Selected chats to Trash or Spam (UX round 3, be-contract.md 14): an undo whose time is over (410). */
    public static final String UNDO_EXPIRED = "UNDO_EXPIRED";

    /** Every code, in the order of be-contract.md section 9 (and 14). */
    public static final List<String> ALL = List.of(EMPTY, BODY_TOO_LONG, SUBJECT_TOO_LONG, FILES_TOO_LARGE,
            ADDRESS_INVALID, NO_RECIPIENT, TOO_MANY_RECIPIENTS, SENDER_NOT_ALLOWED, NO_MAILBOX, RECONNECT, MAILBOX_GONE,
            THREAD_GONE, REPLY_TARGET_GONE, CHAT_GONE, INVALID, DUPLICATE, TOO_MANY_PENDING, OUTBOX_OFF, NOT_SUPPORTED,
            FORWARD_FILE, TOO_LATE, NOT_RETRYABLE, ACTIVE, NOT_YOURS, OUTBOX_GONE, NOT_SENT, RATE_LIMITED, EXPIRED,
            MAYBE_SENT, SENT_NOT_STORED, BUSY, NO_THUMB, THUMBS_OFF, PIN_LIMIT, LINKED, UNDO_EXPIRED);
}
