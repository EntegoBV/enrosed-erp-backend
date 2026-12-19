package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static be.enrosed.inbox.InboxOutboxEntity.*;

/**
 * Round 9 (package be-send): how an outbox row reads for a client, and where it stands now. Shared by InboxOutbox (the
 * calls of /outbox) and ChatSend (what a chat, a row and the summary show of the outbox). Reads only, inside the
 * caller's transaction, by id or by a short list of ids: open items are a handful at most.
 */
@ApplicationScoped
public class OutboxView {
    /** The states in which an item is open: it waits, it is on its way, or its sender still has to act on it. */
    static final List<String> OPEN = List.of(HELD, SENDING, FAILED, MAYBE_SENT);

    @Inject ObjectMapper json;
    @Inject AdminIdentityProvider names;
    @Inject EntityManager em;
    @Inject InboxDirectory directory;

    /** A file as an item lists it; the bytes are never read for that. */
    record FileRow(long id, long outboxId, String fileName, String mimeType, long sizeBytes) {}

    /**
     * The open items of these mailboxes (GET /outbox, a chat's outbox, the rows' pending): HELD, SENDING, FAILED,
     * MAYBE_SENT, and SENT while its mail is not stored yet (for as long as a closed item keeps its words, 30 days:
     * after that it is only a tombstone of its client id); oldest first.
     */
    List<InboxOutboxEntity> open(Collection<Long> boxes) {
        if (boxes == null || boxes.isEmpty()) return List.of();
        return em.createQuery("select o from InboxOutboxEntity o where o.mailboxId in :boxes and (o.state in :open"
                        + " or (o.state = :sent and o.sentMessageId is null and o.updatedAt > :since)) order by o.createdAt, o.id",
                        InboxOutboxEntity.class)
                .setParameter("boxes", List.copyOf(boxes)).setParameter("open", OPEN).setParameter("sent", SENT)
                .setParameter("since", Instant.now().minus(InboxOutbox.KEEP_CLOSED))
                .getResultList();
    }

    /**
     * The open items one person sent, whatever their mailbox (as open()): his own items stay his to see and to act on,
     * also when their mailbox is no longer visible to him (a team mailbox made private by its owner).
     */
    List<InboxOutboxEntity> openOf(String username) {
        if (username == null) return List.of();
        return em.createQuery("select o from InboxOutboxEntity o where o.username = :me and (o.state in :open"
                        + " or (o.state = :sent and o.sentMessageId is null and o.updatedAt > :since)) order by o.createdAt, o.id",
                        InboxOutboxEntity.class)
                .setParameter("me", username).setParameter("open", OPEN).setParameter("sent", SENT)
                .setParameter("since", Instant.now().minus(InboxOutbox.KEEP_CLOSED))
                .getResultList();
    }

    /** The files of these items by item, in their order (no bytes). */
    Map<Long, List<FileRow>> files(Collection<Long> itemIds) {
        Map<Long, List<FileRow>> found = new HashMap<>();
        if (itemIds == null || itemIds.isEmpty()) return found;
        for (Object[] row : em.createQuery("select f.id, f.outboxId, f.fileName, f.mimeType, f.sizeBytes from"
                        + " InboxOutboxFileEntity f where f.outboxId in :ids order by f.outboxId, f.position, f.id", Object[].class)
                .setParameter("ids", List.copyOf(itemIds)).getResultList()) {
            FileRow file = new FileRow((Long) row[0], (Long) row[1], (String) row[2], (String) row[3], ((Number) row[4]).longValue());
            found.computeIfAbsent(file.outboxId(), ignored -> new ArrayList<>()).add(file);
        }
        return found;
    }

    /**
     * Where an item stands now: the conversation it answers in (its sent mail's once that is stored, else the one the
     * mail it answers stands in now, else the one fixed at acceptance; null for a new conversation that has not left)
     * and the chat of that conversation (a link made meanwhile moves it), else the chat it was written in, where that
     * chat stands now (newChat).
     */
    record Place(Long threadId, String chatKey) {}

    Place place(InboxOutboxEntity item) {
        Long threadId = item.sentThreadId;
        if (threadId == null && item.sentMessageId != null) threadId = threadOf(item.sentMessageId);
        if (threadId == null && item.replyToMessageId != null) threadId = threadOf(item.replyToMessageId);
        if (threadId == null) threadId = item.threadId;
        if (threadId == null) return new Place(null, newChat(item.chatKey));
        List<Object[]> thread = em.createQuery("select t.partyType, t.partyId, t.counterpartEmail from InboxThreadEntity t"
                + " where t.id = :id", Object[].class).setParameter("id", threadId).getResultList();
        if (thread.isEmpty()) return new Place(item.threadId, newChat(item.chatKey));
        Object[] row = thread.get(0);
        return new Place(threadId, InboxChats.Key.of((String) row[0], (Long) row[1], (String) row[2]).text());
    }

    /**
     * Round 9 fix (be-contract.md 4.2: chatKey "follows a link made meanwhile"): the chat an item without a
     * conversation stands in now, a first mail to an address that is held, failed or may have left. Written in an
     * address chat, it moves with that address: to the relation the address (else its company's domain) belongs to
     * now, by the rule the store links the new conversation with when the mail leaves (ThreadStore.applyParty); back to
     * the address chat when that link is undone. A relation's chat keeps its key: the item's relation was fixed when it
     * was accepted.
     */
    String newChat(String chatKey) {
        if (chatKey == null || !chatKey.startsWith("e-")) return chatKey;
        try {
            InboxChats.Key key = InboxChats.Key.parse(chatKey);
            if (key.party() || key.email().isEmpty()) return chatKey;
            InboxDirectory.Match match = directory.lookup(key.email());
            if (match == null) match = directory.lookupDomain(key.email());
            if (match == null) return chatKey;
            return InboxChats.Key.of(match.party().type(), match.party().id(), null).text();
        } catch (RuntimeException unreadable) {
            return chatKey;
        }
    }

    private Long threadOf(long messageId) {
        List<Long> found = em.createQuery("select m.threadId from InboxMessageEntity m where m.id = :id", Long.class)
                .setParameter("id", messageId).getResultList();
        return found.isEmpty() ? null : found.get(0);
    }

    /** An item as the contract shapes it (be-contract.md 4.2). now: the server's clock, null inside ChatDetail.outbox. */
    OutboxDtos.OutboxItem item(InboxOutboxEntity item, List<FileRow> files, String me, Instant now) {
        Place place = place(item);
        List<OutboxDtos.OutboxFile> listed = new ArrayList<>();
        for (FileRow file : files == null ? List.<FileRow>of() : files) {
            listed.add(new OutboxDtos.OutboxFile(file.id(), file.fileName(), file.mimeType(), file.sizeBytes()));
        }
        OutboxDtos.OutboxError error = item.errorCode == null || !(FAILED.equals(item.state) || MAYBE_SENT.equals(item.state))
                ? null : new OutboxDtos.OutboxError(item.errorCode, item.errorMessage, Boolean.TRUE.equals(item.retryable));
        var signature = SendPlan.readSignature(item.signature);
        return new OutboxDtos.OutboxItem(item.id, item.clientId, place.chatKey(), place.threadId(), item.replyToMessageId,
                item.forwardOfMessageId, item.state, item.createdAt, item.sendAt, now, item.mailboxId,
                new InboxDtos.Address(item.fromName, item.fromEmail), addresses(item.toJson), addresses(item.ccJson),
                addresses(item.bccJson), item.subject == null ? "" : item.subject, item.body, item.quote, signature.mode(),
                listed, sentBy(item), item.username.equals(me), item.sentMessageId, item.sentAt, error, signature.mailLanguage());
    }

    /** The row's mark of an item: its words (the text on one line, else its first file, else its subject). */
    OutboxDtos.Pending pending(InboxOutboxEntity item, List<FileRow> files, String me) {
        return new OutboxDtos.Pending(item.id, item.clientId, item.state, preview(item, files), item.createdAt,
                item.username.equals(me));
    }

    static String preview(InboxOutboxEntity item, List<FileRow> files) {
        String line = ThreadStore.oneLine(item.body);
        if (!line.isEmpty()) return clip(line, 200);
        if (files != null && !files.isEmpty()) {
            String more = files.size() > 1 ? " +" + (files.size() - 1) : "";
            return clip(ThreadStore.oneLine(files.get(0).fileName()), 200 - more.length()) + more;
        }
        return clip(ThreadStore.oneLine(item.subject), 200);
    }

    /**
     * At most max characters, ending in "…" when cut, never between the two halves of one character (an emoji): a
     * lone half is written as a bare escape that a strict JSON decoder (Swift's JSONDecoder) refuses, and with it the
     * whole answer. The same rule as InboxChats.clip for ChatRow.preview.
     */
    static String clip(String text, int max) {
        if (text == null) return "";
        if (text.length() <= max) return text;
        int end = max - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end).stripTrailing() + "…";
    }

    /**
     * A value for a column of at most max characters: ThreadStore.safe (no NUL, no lone surrogate half), then cut
     * without an ellipsis, never between the two halves of one character.
     */
    static String fit(String value, int max) {
        if (value == null) return null;
        String safe = ThreadStore.safe(value);
        if (safe.length() <= max) return safe;
        int end = max;
        if (Character.isHighSurrogate(safe.charAt(end - 1))) end--;
        return safe.substring(0, end);
    }

    String sentBy(InboxOutboxEntity item) {
        return item.displayName != null && !item.displayName.isBlank() ? item.displayName : names.displayNameFor(item.username);
    }

    List<InboxDtos.Address> addresses(String stored) {
        return InboxService.addresses(MailAddresses.fromJson(json, stored));
    }

    /** The plan an item keeps (be-build.md 7.2 S2): what it was accepted as, ready to compose. */
    SendPlan plan(InboxOutboxEntity item) {
        var signature = SendPlan.readSignature(item.signature);
        return new SendPlan(item.mailboxId, item.fromEmail, item.fromName, MailAddresses.fromJson(json, item.toJson),
                MailAddresses.fromJson(json, item.ccJson), MailAddresses.fromJson(json, item.bccJson), item.subject,
                item.threadId, item.replyToMessageId, item.quote, signature.mode(), item.body, item.partyType, item.partyId,
                item.forwardOfMessageId, signature.mailLanguage());
    }
}
