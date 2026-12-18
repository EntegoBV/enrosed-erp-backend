package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 2026-12-15, categories: one predicate for a chat's tags, its badge, the category lists and their figures
 * (mail-categorieen.md 6, BESLUITEN-MAIL). The chats of a scope are read once with what the sorted mail says of them,
 * the tags are decided here in Java, then filtered or counted: a figure can never differ from its list.
 */
@ApplicationScoped
public class MailBoard {
    static final List<String> CATEGORIES = List.of("payments", "sales", "tica", "esta", "containers", "important", "other");
    /** tica and esta: who they are, over a year; containers: over 90 days, else nearly every supplier keeps the badge. */
    private static final Duration WHO_FOR = Duration.ofDays(365);

    private final EntityManager em;
    private final MailBills bills;
    private final CategoriesCapability capability;

    public MailBoard(EntityManager em, MailBills bills, CategoriesCapability capability) {
        this.em = em;
        this.bills = bills;
        this.capability = capability;
    }

    boolean on() {
        return capability.on();
    }

    /** What the board knows of one chat. */
    record Facts(String key, Instant lastAt, Instant inAt, Instant outAt, Instant askAt, boolean tica, boolean esta,
                 boolean containers, boolean starred, boolean urgent, boolean lastIn, String partyType,
                 String counterpartEmail, Instant archivedAt) {
        boolean archived() {
            return archivedAt != null && (inAt == null || !inAt.isAfter(archivedAt));
        }
    }

    /** What a caller's view needs besides the chats: their choices, hidden senders and the chats with an open bill. */
    record Caller(Map<String, String> manual, Set<String> hidden, Set<String> billChats, long openBills, List<Long> openIds) {}

    Caller caller(String me, List<Long> boxes) {
        return callerOf(me, bills.all(me, boxes));
    }

    private Caller callerOf(String me, List<MailBills.Bill> all) {
        Set<String> billChats = new HashSet<>();
        for (MailBills.Bill bill : all) if (bill.open()) billChats.add(bill.row().chatKey());
        List<Long> openIds = MailBills.openIds(all);
        return new Caller(ChatCategoryResource.of(em, me), HiddenSendersResource.of(em, me), billChats, openIds.size(), openIds);
    }

    /** Chats with an outside correspondent only, as in MailBills. No INTERNAL text, even in a mixed chat, may
     * supply a sales question, an answer or a category. Keys: only these (null: all). */
    @SuppressWarnings("unchecked")
    List<Facts> facts(List<Long> boxes, List<String> kinds, Collection<String> keys) {
        if (boxes.isEmpty() || (keys != null && keys.isEmpty())) return List.of();
        Instant now = Instant.now();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("boxes", boxes);
        params.put("kinds", kinds);
        params.put("year", now.minus(WHO_FOR));
        params.put("since", now.minus(MailBills.WINDOW));
        String sql = "select g.chat_k, g.last_at, g.in_at, g.out_at, g.ask_at, g.tica_n, g.esta_n, g.cont_n, g.star_n,"
                + " n.urgent, n.last_direction, n.party_type, n.counterpart_email, c.archived_at from ("
                + "select x.chat_k as chat_k, max(x.last_message_at) as last_at, max(x.last_inbound_at) as in_at,"
                + " max(x.last_outbound_at) as out_at, max(x.ask_at) as ask_at,"
                + " max(case when x.topics like '% tica %' and x.last_message_at >= :year then 1 else 0 end) as tica_n,"
                + " max(case when x.topics like '% esta %' and x.last_message_at >= :year then 1 else 0 end) as esta_n,"
                + " max(case when x.topics like '% containers %' and x.last_message_at >= :since then 1 else 0 end) as cont_n,"
                + " max(case when x.starred = true then 1 else 0 end) as star_n,"
                + " max(case when x.rank_n = 1 then x.id end) as newest_id"
                + " from (select t.id as id, t.last_message_at as last_message_at, t.last_inbound_at as last_inbound_at,"
                + " t.last_outbound_at as last_outbound_at, t.ask_at as ask_at, t.topics as topics, t.starred as starred, "
                + InboxChats.KEY_SQL + " as chat_k, row_number() over (partition by " + InboxChats.KEY_SQL
                + " order by t.last_message_at desc, t.id desc) as rank_n from inbox_thread t"
                + " where t.mailbox_id in (:boxes) and t.kind in (:kinds) and t.kind <> 'INTERNAL' and " + InboxThreadEntity.SHOWN_SQL + ") x"
                + " group by x.chat_k) g join inbox_thread n on n.id = g.newest_id"
                + " left join inbox_chat c on c.chat_key = g.chat_k"
                + (keys == null ? "" : " where g.chat_k in (:keys)");
        if (keys != null) params.put("keys", List.copyOf(new HashSet<>(keys)));
        Query query = em.createNativeQuery(sql);
        params.forEach(query::setParameter);
        List<Facts> found = new ArrayList<>();
        for (Object[] row : (List<Object[]>) query.getResultList()) {
            found.add(new Facts((String) row[0], MailBills.instant(row[1]), MailBills.instant(row[2]), MailBills.instant(row[3]),
                    MailBills.instant(row[4]), one(row[5]), one(row[6]), one(row[7]), one(row[8]), Boolean.TRUE.equals(row[9]),
                    InboxMessageEntity.IN.equals(row[10]), (String) row[11], (String) row[12], MailBills.instant(row[13])));
        }
        return found;
    }

    private static boolean one(Object value) {
        return value != null && ((Number) value).intValue() == 1;
    }

    /** Asked to buy in the last 90 days and nobody answered since. */
    static boolean waits(Facts chat, Instant since) {
        Instant ask = ask(chat);
        return ask != null && !ask.isBefore(since) && (chat.outAt() == null || chat.outAt().isBefore(ask));
    }

    /** Asked in the last 90 days and answered since (Verkoopkansen, state done). */
    static boolean answered(Facts chat, Instant since) {
        Instant ask = ask(chat);
        return ask != null && !ask.isBefore(since) && chat.outAt() != null && !chat.outAt().isBefore(ask);
    }

    private static Instant ask(Facts chat) {
        if (chat.askAt() != null) return chat.askAt();
        return InboxDirectory.PROSPECT.equals(chat.partyType()) ? chat.inAt() : null;
    }

    /** A chat's tags, the badge's first (mail-categorieen.md 6, with BESLUITEN-MAIL). */
    static List<String> tags(Facts chat, String manual, boolean openBill, Instant since) {
        List<String> tags = new ArrayList<>();
        if (!"other".equals(manual)) {
            if (chat.tica()) tags.add("tica");
            if (chat.esta()) tags.add("esta");
            if (waits(chat, since) && !openBill && !chat.tica() && !chat.esta()
                    && !InboxDirectory.SUPPLIER.equals(chat.partyType())) tags.add("sales");
            if (chat.containers()) tags.add("containers");
            if (openBill) tags.add("payments");
            if (manual != null) {
                tags.remove(manual);
                tags.add(0, manual);
            }
        }
        if (tags.isEmpty()) tags.add("other");
        if (chat.urgent() || chat.starred() || (chat.lastIn() && !"other".equals(tags.get(0)))) tags.add("important");
        return tags;
    }

    static boolean hidden(Facts chat, Caller caller) {
        return chat.counterpartEmail() != null && caller.hidden().contains(chat.counterpartEmail().toLowerCase(Locale.ROOT));
    }

    /** The tags of these chats (rows of any list), null when the capability is off; with hits for a sales list. */
    Map<String, ChatSortDtos.RowSort> sorts(String me, List<Long> boxes, List<String> kinds, Collection<String> keys,
                                            boolean withHits, View view) {
        if (!on() || keys.isEmpty()) return Map.of();
        Caller caller = view != null ? view.caller() : caller(me, boxes);
        Instant since = Instant.now().minus(MailBills.WINDOW);
        Map<String, ChatSortDtos.SortHit> hits = withHits ? hits(boxes, kinds, keys) : Map.of();
        Map<String, ChatSortDtos.RowSort> sorts = new HashMap<>();
        List<Facts> chats = view == null ? facts(boxes, kinds, keys)
                : keys.stream().map(view.facts()::get).filter(java.util.Objects::nonNull).toList();
        for (Facts chat : chats) {
            List<String> tags = tags(chat, caller.manual().get(chat.key()), caller.billChats().contains(chat.key()), since);
            sorts.put(chat.key(), new ChatSortDtos.RowSort(tags, tags.contains("sales") ? hits.get(chat.key()) : null));
        }
        return sorts;
    }

    /** The newest mail that asked, per chat. */
    @SuppressWarnings("unchecked")
    private Map<String, ChatSortDtos.SortHit> hits(List<Long> boxes, List<String> kinds, Collection<String> keys) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("boxes", boxes);
        params.put("kinds", kinds);
        params.put("keys", List.copyOf(new HashSet<>(keys)));
        String sql = "select x.chat_k, m.id, m.subject, m.from_name, m.from_email, m.sent_at from (select " + InboxChats.KEY_SQL
                + " as chat_k, t.ask_message_id as ask_id, t.ask_at as ask_at from inbox_thread t where t.mailbox_id in (:boxes)"
                + " and t.kind in (:kinds) and t.kind <> 'INTERNAL' and " + InboxThreadEntity.SHOWN_SQL + " and t.ask_message_id is not null) x"
                + " join inbox_message m on m.id = x.ask_id where x.chat_k in (:keys) order by m.sent_at asc";
        Query query = em.createNativeQuery(sql);
        params.forEach(query::setParameter);
        Map<String, ChatSortDtos.SortHit> hits = new HashMap<>();
        for (Object[] row : (List<Object[]>) query.getResultList()) {
            String from = row[3] == null || ((String) row[3]).isBlank() ? (String) row[4] : ((String) row[3]).strip();
            hits.put((String) row[0], new ChatSortDtos.SortHit(MailBills.number(row[1]), (String) row[2], from,
                    MailBills.instant(row[5])));
        }
        return hits;
    }

    /**
     * The chats of a category list (GET /chats?category=), in no order (the list orders and pages): every chat of the
     * scope with that tag, without the caller's hidden senders. done: for sales the answered ones, else all (the list's
     * filter takes the Afgehandeld ones out or in).
     */
    /** One read of the board for a list: the caller's part and every chat of the scope. */
    record View(Caller caller, Map<String, Facts> facts) {}

    View view(String me, List<Long> boxes, List<String> kinds) {
        Map<String, Facts> facts = new HashMap<>();
        for (Facts chat : facts(boxes, kinds, null)) facts.put(chat.key(), chat);
        return new View(caller(me, boxes), facts);
    }

    Set<String> keys(View view, String category, boolean done) {
        Caller caller = view.caller();
        Instant since = Instant.now().minus(MailBills.WINDOW);
        Set<String> keys = new HashSet<>();
        for (Facts chat : view.facts().values()) {
            if (hidden(chat, caller)) continue;
            if ("sales".equals(category) && done) {
                if (answered(chat, since) && !"other".equals(caller.manual().get(chat.key()))) keys.add(chat.key());
                continue;
            }
            if (tags(chat, caller.manual().get(chat.key()), caller.billChats().contains(chat.key()), since).contains(category)) {
                keys.add(chat.key());
            }
        }
        return keys;
    }

    /** The figures of the category buttons (people, not Afgehandeld; payments: open bills); null while off. */
    ChatSortDtos.CategoryCounts counts(String me, List<Long> boxes, List<String> kinds, Mark mark) {
        if (!on()) return null;
        Caller caller = callerOf(me, mark != null ? mark.bills() : bills.all(me, boxes));
        Instant since = Instant.now().minus(MailBills.WINDOW);
        Map<String, Long> counts = new HashMap<>();
        for (Facts chat : facts(boxes, kinds, null)) {
            if (chat.archived() || hidden(chat, caller)) continue;
            for (String tag : tags(chat, caller.manual().get(chat.key()), caller.billChats().contains(chat.key()), since)) {
                counts.merge(tag, 1L, Long::sum);
            }
        }
        return new ChatSortDtos.CategoryCounts(caller.openBills(), counts.getOrDefault("sales", 0L), counts.getOrDefault("tica", 0L),
                counts.getOrDefault("esta", 0L), counts.getOrDefault("containers", 0L), counts.getOrDefault("important", 0L),
                counts.getOrDefault("other", 0L));
    }

    /**
     * B5 (CONTRACT-MAIL "Claude" C2): bill and asksPrice of these mails, read as Betalingen and Verkoopkansen read them, so
     * a mail's step and its category never disagree. Empty while the capability is off (the mails then carry NONE).
     */
    @SuppressWarnings("unchecked")
    Map<Long, ChatSortDtos.MessageSort> messages(String me, List<Long> boxes, Collection<Long> ids) {
        if (!on() || ids.isEmpty() || boxes.isEmpty()) return Map.of();
        Instant since = Instant.now().minus(MailBills.WINDOW);
        List<Object[]> rows = em.createNativeQuery("select m.id, m.direction, m.ask, m.bill_key, m.sent_at, m.from_email,"
                        + " t.party_type, t.party_id, t.counterpart_email, t.kind from inbox_message m join inbox_thread t on t.id = m.thread_id"
                        + " where m.id in (:ids)").setParameter("ids", List.copyOf(new HashSet<>(ids))).getResultList();
        List<Object[]> recent = rows.stream().filter(row -> InboxMessageEntity.IN.equals(row[1]) && !InboxThreadEntity.INTERNAL.equals(row[9])
                && !MailBills.instant(row[4]).isBefore(since)).toList();
        Map<Long, ChatSortDtos.MessageSort> sorts = new HashMap<>();
        for (Object[] row : rows) sorts.put(MailBills.number(row[0]), ChatSortDtos.MessageSort.NOTHING);
        if (recent.isEmpty()) return sorts;
        /* The bills: the very list /bills pages through (a chat put in "Betaling" gives its newest mail a bill too). */
        Map<Long, MailBills.Bill> billOf = new HashMap<>();
        for (MailBills.Bill bill : bills.all(me, boxes)) for (MailBills.Mail mail : bill.mails()) billOf.put(mail.id(), bill);
        /* The price questions: the column Verkoopkansen reads, in a chat Verkoopkansen may list. */
        List<Object[]> asks = recent.stream().filter(row -> row[2] != null && ((Number) row[2]).intValue() > 0 && row[3] == null
                && !billOf.containsKey(MailBills.number(row[0]))).toList();
        Set<Long> asking = new HashSet<>();
        if (!asks.isEmpty()) {
            Map<String, String> manual = ChatCategoryResource.of(em, me);
            Set<String> hidden = HiddenSendersResource.of(em, me);
            Set<String> keys = new HashSet<>();
            for (Object[] row : asks) keys.add(chatKey(row));
            Map<String, Facts> chats = new HashMap<>();
            for (Facts chat : facts(boxes, InboxChats.PEOPLE, keys)) chats.put(chat.key(), chat);
            Set<String> rest = new HashSet<>(keys);
            rest.removeAll(chats.keySet());
            for (Facts chat : facts(boxes, InboxChats.NOTIFICATIONS, rest)) chats.put(chat.key(), chat);
            for (Object[] row : asks) {
                Facts chat = chats.get(chatKey(row));
                String from = row[5] == null ? null : ((String) row[5]).toLowerCase(Locale.ROOT);
                if (chat == null || chat.tica() || chat.esta() || InboxDirectory.SUPPLIER.equals(chat.partyType())
                        || "other".equals(manual.get(chat.key())) || (from != null && hidden.contains(from))
                        || (chat.counterpartEmail() != null && hidden.contains(chat.counterpartEmail().toLowerCase(Locale.ROOT)))) {
                    continue;
                }
                asking.add(MailBills.number(row[0]));
            }
        }
        for (Object[] row : recent) {
            long id = MailBills.number(row[0]);
            MailBills.Bill bill = billOf.get(id);
            sorts.put(id, new ChatSortDtos.MessageSort(bill == null ? null : bills.ofMail(bill), asking.contains(id)));
        }
        return sorts;
    }

    private static String chatKey(Object[] row) {
        return InboxChats.Key.of((String) row[6], row[7] == null ? null : MailBills.number(row[7]), (String) row[8]).text();
    }

    /**
     * The change token's part: the open bills' rows and the caller's two settings, as a digest. A bill paid in the ERP,
     * ticked by a colleague or sorted again moves it. "" while off.
     */
    /** The token's part, with the bills it was made from (the summary counts from the same read). */
    record Mark(String digest, List<MailBills.Bill> bills) {}

    Mark mark(String me, List<Long> boxes) {
        if (!on()) return new Mark("", List.of());
        List<MailBills.Bill> all = bills.all(me, boxes);
        StringBuilder input = new StringBuilder();
        for (String open : MailBills.openMarks(all)) input.append(open).append(',');
        input.append('|').append(ChatCategoryResource.mark(em, me)).append('|')
                .append(String.join("\n", HiddenSendersResource.of(em, me)));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.toString().getBytes(StandardCharsets.UTF_8));
            return new Mark(HexFormat.of().formatHex(digest, 0, 8), all);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
