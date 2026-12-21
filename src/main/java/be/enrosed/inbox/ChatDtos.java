package be.enrosed.inbox;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * The shapes of the chats (/api/inbox/chats, /api/inbox/chat...): field for field what the frontend contract reads
 * (core/api/chat-api.ts). Lists are never null; what the contract marks "| null" may be null.
 *
 * Round 9 (work/mail-r9/design/be-contract.md; additive): each package that adds fields to a shape does so through a
 * part record of its own (ChatCleanDtos, OutboxDtos, ChatFastDtos, ChatLegsDtos), wired in with @JsonUnwrapped so its
 * fields stand flat in the JSON beside the shape's own. A null part writes nothing; a package that is in answers a part
 * for every shape, so each of its fields is present. Quarkus REST writes these shapes with serializers it generates at
 * build time ($quarkusjacksonserializer): fields in alphabetical order, an unwrapped part through
 * JacksonMapperUtil.serializeUnwrapped (nothing for null, the part's own fields for a part).
 */
public final class ChatDtos {
    private ChatDtos() {}

    /** A pointer to a confirmed mail in another chat. Its text, files and blind copies stay there. */
    public record CcActivity(String sourceKey, long messageId, long threadId, Instant sentAt, String email, String subject) {
        // Keep the original immediately above its copies, including across page boundaries.
        Instant orderAt() { return sentAt.minusMillis(1); }
    }

    /**
     * One chat in a list. The newest conversation of the chat gives the person, kind, subject, snippet, direction,
     * language, topic, haste and assignee; unread, threads, starred and reminderOn are over all its conversations.
     * Round 8 (additive, for the native Mail list): scope is "people" or "notifications" (the list the row stands in;
     * one chat on its own: people when it has a conversation with people); preview is the row's second line as the web
     * draws it; initials and hue are the web's avatar mark (inbox-model.ts initials() and identityStyle()).
     * Round 9: preview and previewKind come from ChatClean.preview (be-contract.md 3.7; previewKind null until
     * be-clean is in); send carries pending (be-send), fast changedAt, pinned and scopeRule (be-fast).
     */
    public record ChatRow(String key, String name, InboxDtos.Party party, String counterpartName, String counterpartEmail,
                          String kind, Instant lastMessageAt, String lastDirection, String subject, String snippet,
                          String summary, long unread, int threads, boolean toAnswer, boolean archived, boolean starred,
                          boolean hasAttachments, LocalDate reminderOn, String assignee, String assigneeName,
                          String language, boolean urgent, String topic, String scope, String preview, String initials,
                          int hue, String previewKind, @JsonUnwrapped OutboxDtos.RowSend send,
                          @JsonUnwrapped ChatFastDtos.RowFast fast,
                          /* 2026-12-15, capability "categories": tags and hit (ChatSortDtos.RowSort). */
                          @JsonUnwrapped ChatSortDtos.RowSort sort, CcActivity ccActivity) {
        ChatRow withCc(CcActivity copy) {
            if (copy == null || (threads > 0 && !copy.orderAt().isAfter(lastMessageAt))) return this;
            Instant changed = fast.changedAt();
            if (changed == null || threads == 0 || changed.isBefore(copy.sentAt())) changed = copy.sentAt();
            return new ChatRow(key, name, party, counterpartName, threads == 0 ? copy.email() : counterpartEmail,
                    kind, copy.orderAt(), lastDirection, subject, snippet, summary, unread, threads, toAnswer, archived,
                    starred, hasAttachments, reminderOn, assignee, assigneeName, language, urgent, topic, scope,
                    "Cc · " + copy.subject(), initials, hue, "CC", send,
                    new ChatFastDtos.RowFast(changed, fast.pinned(), fast.scopeRule(), fast.lastInboundAt()), sort, copy);
        }
    }

    /** A mail found by its text. scope: "people" when its conversation is with people, else "notifications". */
    public record ChatHit(long messageId, String chatKey, String chatName, String subject, String excerpt,
                          Instant sentAt, String direction, String scope) {}

    /**
     * A page of a list. notices (never null): with withNotices=true, a people search's first page also names up to
     * ten Meldingen chats that hold the words; its hits then come from both scopes. Empty in every other case.
     * Round 9: pinned (never null; be-fast fills it with withPinned=true, be-contract.md 8.2) and stamp (16 hex
     * characters when the call carries the stamp flag, else null; be-contract.md 5.2).
     */
    public record ChatPage(List<ChatRow> items, String nextCursor, List<ChatHit> hits, List<ChatRow> notices,
                           List<ChatRow> pinned, String stamp) {}

    /**
     * One mail in a chat. A shell (bodyLoaded false) carries no body and no attachments; bodyReady false says the
     * mailbox could not give the body, so the snippet is all there is.
     * Round 9: four parts, one per package (be-contract.md 3.1): clean (own text, chain, ...), send (clientId, bcc),
     * fast, legs (spansChats). 2026-12-15: sort (bill, asksPrice; ChatSortDtos.MessageSort).
     */
    public record ChatMessage(long id, long threadId, String subject, long mailboxId, String mailbox, String direction,
                              InboxDtos.Address from, List<InboxDtos.Address> to, List<InboxDtos.Address> cc,
                              Instant sentAt, String snippet, boolean unread, boolean bodyLoaded, boolean bodyReady,
                              String bodyHtml, String bodyText, String quotedText, boolean hasQuote,
                              boolean hasAttachments, List<InboxDtos.Attachment> attachments, String sentBy,
                              Long erpDocumentId, String erpDocumentNumber, String translation, String summary, String unsubscribeUrl,
                              @JsonUnwrapped ChatCleanDtos.MessageClean clean, @JsonUnwrapped OutboxDtos.MessageSend send,
                              @JsonUnwrapped ChatFastDtos.MessageFast fast, @JsonUnwrapped ChatLegsDtos.MessageLegs legs,
                              /* 2026-12-15, B5 (CONTRACT-MAIL "Claude" C2): bill and asksPrice. */
                              @JsonUnwrapped ChatSortDtos.MessageSort sort) {}

    /** An address the caller may send from, with the mailbox it belongs to. */
    public record ChatSender(long mailboxId, String email, String name) {}

    /** A conversation of the chat an answer can go into, with who it goes to and our address they wrote to. */
    public record ChatSubject(long threadId, String subject, Instant lastMessageAt, long mailboxId,
                              List<InboxDtos.Address> to, List<InboxDtos.Address> cc, String from) {}

    /**
     * Round 9: outbox (never null) holds the chat's open outbox items on the first page only, oldest first, each with
     * "now" null (be-contract.md 4.6); stamp as ChatPage.stamp.
     */
    public record ChatDetail(ChatRow chat, List<ChatMessage> messages, String olderCursor, List<InboxDtos.Moment> moments,
                             List<CrmDtos.Note> notes, List<CrmDtos.Task> tasks, List<InboxDtos.Address> emails,
                             InboxDtos.Insight insight, String linkSource, String partyContact, boolean canSend,
                             List<ChatSender> senders, String defaultFrom, List<ChatSubject> subjects,
                             boolean autoTranslate, List<OutboxDtos.OutboxItem> outbox, String stamp) {}

    public record ChatSendResult(ChatRow chat, long threadId, List<ChatMessage> messages) {}

    /** The first item carries the token too: earlier clients echo the undo array verbatim. */
    public record ChatUndo(long threadId, String state, LocalDate followUpOn, String undoToken) {}

    /** A mark can change without a conversation changing state. The token exists even for undo: []. */
    public record ChatArchived(ChatRow chat, List<ChatUndo> undo, String undoToken) {}

    /** Someone a new chat can start with. */
    public record ChatRecipient(String key, String name, String email, InboxDtos.Party party, String meta,
                                Instant lastMessageAt) {}

    public record ChatBodies(List<ChatMessage> items) {}

    public record ChatKeyAnswer(String key) {}

    /** The chat a conversation belongs to, with that conversation's newest mail (null for one without mail). */
    public record ChatOfThread(String key, Long messageId) {}

    /** Apps round (2026-12-18): the chat a mail stands in, the mail itself and its conversation. */
    public record ChatOfMail(String key, long messageId, long threadId) {}

    public record ChatAutoTranslate(boolean autoTranslate) {}

    /* ---- inputs ---- */

    /**
     * handled (optional): the read that goes with Afgehandeld. It covers only what was handled: nothing when the chat
     * is no longer Afgehandeld, and no conversation in which the other side wrote after the mark (that mail came in
     * after the click and nobody has seen it yet).
     */
    public record ChatReadInput(String key, Boolean read, Boolean handled, String undoToken) {}

    /**
     * seenAt (optional, with archived true): the newest mail FROM THE OTHER SIDE the app showed of this chat when he
     * chose Afgehandeld (the row's lastInboundAt as it came, or in an open chat the newest of that and its incoming mails
     * on screen); the start of time (1970-01-01T00:00:00Z) when the screen showed none. Our own mails are never part of
     * it. The mark is then never later than that: a mail from the other side that is newer (synced a moment before the
     * click, not on his screen yet) brings the chat back at once, its conversation is not set done and the read of
     * Afgehandeld never reads it. A mark that already stands is never moved back by it. Without it the mark is what the
     * server holds, as before. On undo, echo undoToken from the answer, even for an empty restore list. Leave
     * it off for an explicit Terugzetten, which clears the whole mark.
     */
    public record ChatArchiveInput(String key, Boolean archived, List<ChatUndo> restore, Instant seenAt, String undoToken) {}

    public record ChatStarInput(String key, Boolean starred) {}

    /**
     * on: the day the chat comes back; null takes the reminder away. reopen (round 9, be-fast; be-contract.md 8.1):
     * only with on null; true makes every conversation that waited for a day open again ("Te beantwoorden").
     */
    public record ChatReminderInput(String key, LocalDate on, Boolean reopen) {}

    public record ChatAssigneeInput(String key, String username) {}

    public record ChatPartyInput(String key, String type, Long id, String remember) {}

    /** onlyAi: "Klopt niet" under "Automatisch gekoppeld": only what the automatic reading linked loses the relation. */
    public record ChatUnlinkInput(String key, Boolean onlyAi) {}

    public record ChatTranslateInput(String key, Boolean on) {}

    public record ChatBodiesInput(List<Long> ids) {}

    /** threadId: answer in that conversation; without it a new one. What is absent falls back as chat-api.ts says. */
    public record ChatSendInput(String key, String body, Long threadId, String subject, List<String> to, List<String> cc,
                                String from, Long mailboxId, String mailLanguage) {
        public ChatSendInput(String key, String body, Long threadId, String subject, List<String> to, List<String> cc,
                             String from, Long mailboxId) {
            this(key, body, threadId, subject, to, cc, from, mailboxId, null);
        }
    }
}
