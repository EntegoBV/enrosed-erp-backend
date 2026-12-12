package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Round 9 (be-fast; be-contract.md 8.3, be-build.md 8.2 F7): search inside one chat. The chat's mails (within the
 * mailboxes the caller sees) that hold every word, by the list's own rule for one mail (InboxChats.mailSql: subject,
 * first words, the stored text for a word of three characters or more, and once be-clean is in the earlier mails the
 * app does not have), newest first; total counts up to 500. Each hit has the words around the first match: from the
 * mail's own text, else from the earlier mails it carries.
 */
@ApplicationScoped
public class ChatSearch {
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final int MAX_TOTAL = 500;

    @Inject InboxService inbox;
    @Inject EntityManager em;

    @Transactional
    public ChatFastDtos.ChatSearchResult search(String keyText, String q, Integer limit) {
        String me = inbox.me();
        InboxChats.Key key = InboxChats.Key.parse(keyText);
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) throw new BadRequestException("Het aantal moet tussen 1 en 200 liggen.");
        InboxChats.Search search = InboxChats.Search.of(q);
        if (search == null) throw new BadRequestException("Zoek op minstens twee tekens.");
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        if (boxes.isEmpty()) return new ChatFastDtos.ChatSearchResult(0, List.of());

        Map<String, Object> params = new LinkedHashMap<>();
        StringBuilder words = new StringBuilder();
        for (int index = 0; index < search.words().size(); index++) {
            words.append(" and (").append(InboxChats.mailSql(search, index, params)).append(')');
        }
        String sql = "select m.id from inbox_message m where m.thread_id in (select t.id from inbox_thread t where "
                + chatSql(key, boxes, params) + ")" + words + " order by m.sent_at desc, m.id desc";
        Query query = em.createNativeQuery(sql);
        params.forEach(query::setParameter);
        List<Long> found = new ArrayList<>();
        for (Object id : query.setMaxResults(MAX_TOTAL).getResultList()) found.add(((Number) id).longValue());
        List<Long> shown = found.subList(0, Math.min(size, found.size()));
        if (shown.isEmpty()) return new ChatFastDtos.ChatSearchResult(found.size(), List.of());

        /* The texts through the entity's own mapping: a text column is not the same thing on both databases. */
        Map<Long, Object[]> mails = new HashMap<>();
        for (Object[] row : em.createQuery("select m.id, m.threadId, m.sentAt, m.direction, m.subject, m.snippet, m.bodyText,"
                + " m.quotedText from InboxMessageEntity m where m.id in :ids", Object[].class)
                .setParameter("ids", List.copyOf(shown)).getResultList()) {
            mails.put((Long) row[0], row);
        }
        List<ChatFastDtos.ChatSearchHit> hits = new ArrayList<>(shown.size());
        for (Long id : shown) {
            Object[] mail = mails.get(id);
            if (mail == null) continue;
            hits.add(new ChatFastDtos.ChatSearchHit(id, (Long) mail[1], (Instant) mail[2], (String) mail[3],
                    excerpt((String) mail[4], (String) mail[5], (String) mail[6], (String) mail[7], search.words())));
        }
        return new ChatFastDtos.ChatSearchResult(found.size(), hits);
    }

    /**
     * The words around the first match: in the mail's own text or first words (InboxChats.excerpt), else in the earlier
     * mails it carries (what a search finds there once be-clean is in), else the start of the text.
     */
    static String excerpt(String subject, String snippet, String text, String quoted, List<String> words) {
        if (holdsAny(text, words) || holdsAny(snippet, words) || quoted == null || !holdsAny(quoted, words)) {
            return InboxChats.excerpt(text, snippet, words);
        }
        return InboxChats.excerpt(quoted, snippet, words);
    }

    private static boolean holdsAny(String value, List<String> words) {
        if (value == null || value.isEmpty()) return false;
        String lower = value.toLowerCase(Locale.ROOT);
        for (String word : words) if (lower.contains(word)) return true;
        return false;
    }

    /* ---------------------------------------------------------------- one chat's conversations (shared with ChatFiles) */

    /**
     * Native SQL (alias t over inbox_thread): the conversations of one chat among these mailboxes; binds its values.
     * The twin of InboxChats.of() (HQL) and KEY_SQL: linked = party type and id both set.
     */
    static String chatSql(InboxChats.Key key, List<Long> boxes, Map<String, Object> params) {
        params.put("cboxes", boxes);
        if (key.party()) {
            params.put("ctype", key.type());
            params.put("cid", key.id());
            return "t.mailbox_id in (:cboxes) and " + InboxThreadEntity.SHOWN_SQL + " and t.party_type = :ctype and t.party_id = :cid";
        }
        params.put("cmail", key.email());
        /* UX round 3: a conversation moved to Trash or Spam from the chats is no longer one of the chat's. */
        return "t.mailbox_id in (:cboxes) and " + InboxThreadEntity.SHOWN_SQL + " and not (t.party_id is not null and t.party_type is not null)"
                + " and lower(t.counterpart_email) = :cmail";
    }

    /** HQL (alias t over InboxThreadEntity): the same condition; bindChat() fills it in. */
    static String chatHql(InboxChats.Key key) {
        return "t.mailboxId in :cboxes and " + InboxThreadEntity.SHOWN + " and " + (key.party() ? "t.partyType = :ctype and t.partyId = :cid"
                : "(t.partyId is null or t.partyType is null) and lower(t.counterpartEmail) = :cmail");
    }

    static <Q extends Query> Q bindChat(Q query, InboxChats.Key key, List<Long> boxes) {
        query.setParameter("cboxes", boxes);
        if (key.party()) {
            query.setParameter("ctype", key.type());
            query.setParameter("cid", key.id());
        } else {
            query.setParameter("cmail", key.email());
        }
        return query;
    }
}
