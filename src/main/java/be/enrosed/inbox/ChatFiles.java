package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Round 9 (be-fast; be-contract.md 6.4, be-build.md 8.2 F7): the files of one chat, for the picture gallery and "Media,
 * links en documenten". Every real file (not an inline picture) of the chat's mails whose body is stored, within the
 * mailboxes the caller sees, newest first; the cursor is the last file's "sentAt|attachment id" (base64url, as the
 * other cursors of the chats).
 */
@ApplicationScoped
public class ChatFiles {
    private static final int DEFAULT_LIMIT = 40;
    private static final int MAX_LIMIT = 100;

    @Inject InboxService inbox;
    @Inject EntityManager em;

    @Transactional
    public ChatFastDtos.ChatFilePage files(String keyText, String before, Integer limit) {
        String me = inbox.me();
        InboxChats.Key key = InboxChats.Key.parse(keyText);
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) throw new BadRequestException("Het aantal per pagina moet tussen 1 en 100 liggen.");
        Cursor cursor = before == null || before.isBlank() ? null : Cursor.decode(before);
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        if (boxes.isEmpty()) return new ChatFastDtos.ChatFilePage(List.of(), null);
        var query = ChatSearch.bindChat(em.createQuery("select a.id, a.fileName, a.mimeType, a.sizeBytes, a.width, a.height,"
                + " a.thumbState, m.id, m.threadId, m.sentAt, m.direction from InboxAttachmentEntity a, InboxMessageEntity m"
                + " where a.messageId = m.id and a.inlinePart = false and m.bodyFetchedAt is not null"
                + " and m.threadId in (select t.id from InboxThreadEntity t where " + ChatSearch.chatHql(key) + ")"
                + (cursor == null ? "" : " and (m.sentAt < :at or (m.sentAt = :at and a.id < :file))")
                + " order by m.sentAt desc, a.id desc", Object[].class), key, boxes);
        if (cursor != null) {
            query.setParameter("at", cursor.at());
            query.setParameter("file", cursor.file());
        }
        List<Object[]> rows = query.setMaxResults(size + 1).getResultList();
        List<ChatFastDtos.ChatFile> items = new ArrayList<>(Math.min(size, rows.size()));
        for (Object[] row : rows.subList(0, Math.min(size, rows.size()))) {
            String mimeType = (String) row[2];
            long sizeBytes = ((Number) row[3]).longValue();
            items.add(new ChatFastDtos.ChatFile((Long) row[0], (String) row[1], mimeType, sizeBytes, (Integer) row[4],
                    (Integer) row[5], MailThumbs.offered(mimeType, sizeBytes, (String) row[6]), (Long) row[7], (Long) row[8],
                    (Instant) row[9], (String) row[10]));
        }
        String next = null;
        if (rows.size() > size) {
            ChatFastDtos.ChatFile last = items.get(items.size() - 1);
            next = new Cursor(last.at(), last.id()).encode();
        }
        return new ChatFastDtos.ChatFilePage(items, next);
    }

    /** Where a page of files ended: the mail's moment and the file's id. */
    record Cursor(Instant at, long file) {
        String encode() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString((at + "|" + file).getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String value) {
            try {
                String text = new String(Base64.getUrlDecoder().decode(value.strip()), StandardCharsets.UTF_8);
                int bar = text.indexOf('|');
                return new Cursor(Instant.parse(text.substring(0, bar)), Long.parseLong(text.substring(bar + 1)));
            } catch (RuntimeException invalid) {
                throw new BadRequestException("Ongeldige cursor.");
            }
        }
    }
}
