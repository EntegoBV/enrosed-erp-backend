package be.enrosed.inbox;

import be.enrosed.inbox.ChatDtos.CcActivity;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.time.Instant;

/**
 * Cc is recent activity for the recipient, not a second message, conversation or delivery.
 * Resolve only confirmed sends still visible to this viewer. No body, Bcc, pending or failed item
 * participates in the projection. Keep the same answer for all reads in one request.
 */
@RequestScoped
public class InboxCcActivity {
    private static final int RECENT_SENDS = 150;
    private static final int MAX_CHATS = 250;
    @Inject EntityManager em;
    @Inject ObjectMapper json;
    @Inject InboxDirectory directory;
    @Inject InboxService inbox;
    @Inject ThreadStore store;

    private final Map<List<Long>, Map<String, CcActivity>> cache = new HashMap<>();

    Map<String, CcActivity> latest(List<Long> boxes) {
        return boxes.isEmpty() ? Map.of() : cache.computeIfAbsent(List.copyOf(boxes), this::read);
    }

    private Map<String, CcActivity> read(List<Long> boxes) {
        var sent = em.createQuery("""
                select m.id, m.threadId, m.sentAt, m.subject, m.ccJson, t.partyType, t.partyId, t.counterpartEmail,
                       m.fromEmail, m.toJson, o.ccJson
                  from InboxOutboxEntity o join InboxMessageEntity m on m.id = o.sentMessageId and m.mailboxId = o.mailboxId
                  join InboxThreadEntity t on t.id = m.threadId and t.mailboxId = m.mailboxId
                 where o.state = 'SENT' and o.mailboxId in :boxes and t.kind = 'CONVERSATION' and t.removedAs is null
                   and m.direction = 'OUT' and (m.ccJson <> '[]' or o.ccJson <> '[]')
                 order by m.sentAt desc, m.id desc
                """, Object[].class).setParameter("boxes", boxes).setMaxResults(RECENT_SENDS).getResultList();
        if (sent.isEmpty()) return Map.of();
        var own = store.own();
        Set<String> hidden = HiddenSendersResource.of(em, inbox.me());
        List<CcActivity> copies = new ArrayList<>();
        Set<String> emails = new HashSet<>();
        for (var row : sent) {
            String source = InboxChats.Key.of((String) row[5], (Long) row[6], (String) row[7]).text();
            String subject = ThreadStore.oneLine((String) row[3]);
            if (subject == null || subject.isBlank()) subject = "(zonder onderwerp)";
            var direct = new HashSet<String>();
            direct.add(normalize((String) row[8]));
            for (var to : MailAddresses.fromJson(json, (String) row[9])) direct.add(normalize(to.email()));
            var cc = MailAddresses.fromJson(json, (String) row[4]);
            if (cc.isEmpty()) cc = MailAddresses.fromJson(json, (String) row[10]);
            for (var address : cc) {
                String email = normalize(address.email());
                if (email.isBlank() || direct.contains(email) || own.contains(email) || hidden.contains(email)
                        || MailAddresses.validRecipient(email) == null) continue;
                copies.add(new CcActivity(source, (Long) row[0], (Long) row[1], (Instant) row[2], email, subject));
                emails.add(email);
            }
        }
        if (emails.isEmpty()) return Map.of();
        // An explicitly linked, visible conversation wins. Never infer a party from a shared domain.
        Map<String, String> known = new HashMap<>();
        var matches = em.createQuery("""
                select t.counterpartEmail, t.partyType, t.partyId from InboxThreadEntity t
                 where t.mailboxId in :boxes and t.kind = 'CONVERSATION' and t.removedAs is null
                   and lower(t.counterpartEmail) in :emails order by t.lastMessageAt desc, t.id desc
                """, Object[].class).setParameter("boxes", boxes).setParameter("emails", emails).getResultList();
        for (var row : matches) {
            String email = normalize((String) row[0]);
            known.putIfAbsent(email, InboxChats.Key.of((String) row[1], (Long) row[2], email).text());
        }
        Map<String, CcActivity> result = new LinkedHashMap<>();
        for (var copy : copies) {
            String key = known.computeIfAbsent(copy.email(), address -> {
                var party = directory.uniqueRecipient(address);
                return party == null ? "e-" + address : InboxChats.Key.of(party).text();
            });
            if (!key.equals(copy.sourceKey())) result.putIfAbsent(key, copy);
            if (result.size() == MAX_CHATS) break;
        }
        if (result.isEmpty()) return Map.of();
        // Like InboxChats.mine: do not turn an inaccessible, trashed or notice-only chat into an empty people chat.
        String sql = "select " + InboxChats.KEY_SQL + " as chat_k from inbox_thread t where " + InboxChats.KEY_SQL
                + " in (:keys) group by " + InboxChats.KEY_SQL
                + " having max(case when t.mailbox_id in (:boxes) and t.kind = 'CONVERSATION' and "
                + InboxThreadEntity.SHOWN_SQL + " then 1 else 0 end) = 0";
        for (var blocked : em.createNativeQuery(sql).setParameter("keys", result.keySet())
                .setParameter("boxes", boxes).getResultList()) result.remove(blocked);
        return result;
    }

    private static String normalize(String email) {
        return email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
    }

    /** Add one date per recipient before grouping and applying the cursor. A null id contributes no
     * thread, unread mail, reply target, reminder or star. Every value is a bound parameter. */
    static String union(Map<String, Object> params, Map<String, CcActivity> copies, String partyKind) {
        if (copies.isEmpty()) return "";
        StringJoiner tuples = new StringJoiner(",");
        int index = 0;
        for (var entry : copies.entrySet()) {
            String key = entry.getKey();
            if (partyKind != null && !key.startsWith("UNLINKED".equals(partyKind)
                    ? "e-" : partyKind.toLowerCase(Locale.ROOT) + "-")) continue;
            params.put("ccKey" + index, key);
            params.put("ccAt" + index, entry.getValue().orderAt());
            tuples.add("(cast(:ccKey" + index + " as varchar(300)), cast(:ccAt" + index + " as timestamp with time zone))");
            index++;
        }
        if (index == 0) return "";
        return " union all select null, cc.moment, null, false, null, null, cc.moment, cc.chat_k, 0, 0, 0, 0"
                + " from (values " + tuples + ") cc(chat_k, moment)";
    }
}
