package be.enrosed.inbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;

import java.text.Normalizer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** A composer needs every matching address, including different departments of one relation.
 * Only visible mail headers are consulted. A blind copy is never a contact source. */
@ApplicationScoped
public class InboxAddressSuggestions {
    public record Suggestion(String key, String name, String email, InboxDtos.Party party, String meta,
                             Instant lastMessageAt, String source) {}

    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern WORDS = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern MACHINE = Pattern.compile("^(?:no[._-]?reply|do[._-]?not[._-]?reply|mailer[._-]daemon|postmaster|bounce)(?:[+@._-]).*");
    private static final Pattern ADDRESS = Pattern.compile("^[^\\s@<>(),;:\"]+@[^\\s@<>(),;:\"]+\\.[^\\s@<>(),;:\".]{2,}$");
    private static final int LIMIT = 30;
    private static final String HEADERS = """
            select m.threadId, m.fromName, m.fromEmail, m.toJson, m.ccJson, m.sentAt, m.direction
              from InboxMessageEntity m join InboxThreadEntity t on t.id = m.threadId and t.mailboxId = m.mailboxId
             where t.mailboxId in :boxes and t.removedAs is null and t.kind = 'CONVERSATION'
            """;

    @Inject InboxService inbox;
    @Inject InboxDirectory directory;
    @Inject EntityManager em;
    @Inject ObjectMapper json;

    @Transactional
    public List<Suggestion> find(String query, Long threadId, String primary) {
        String me = inbox.me();
        var visible = inbox.visibleMailboxes(me);
        List<Long> boxes = visible.stream().map(box -> box.id).toList();
        if (boxes.isEmpty()) return List.of();
        String needle = fold(query == null ? "" : query.strip());
        if (needle.length() > 254) return List.of();
        String loose = words(needle);
        if (!needle.isEmpty() && loose.isBlank()) return List.of();
        Set<String> hidden = HiddenSendersResource.of(em, me);
        Set<String> own = new java.util.HashSet<>();
        for (var box : visible) {
            own.add(box.email.toLowerCase(Locale.ROOT));
            for (String alias : MailAddresses.stringList(json, box.aliases)) own.add(alias.toLowerCase(Locale.ROOT));
        }
        var found = new LinkedHashMap<String, Candidate>();
        var recipient = primary == null || primary.length() > 254 ? null : directory.uniqueRecipient(primary);
        var context = threadId == null ? null : inbox.visibleThread(threadId, me);
        if (context != null && context.removedAs == null) {
            var rows = em.createQuery(HEADERS + " and m.threadId = :thread order by m.sentAt desc, m.id desc", Object[].class)
                    .setParameter("boxes", boxes).setParameter("thread", threadId).setMaxResults(18).getResultList();
            headers(rows, true, found, own, hidden);
        }
        String order = " order by m.id desc";
        List<Object[]> rows;
        if (needle.length() < 2) {
            rows = em.createQuery(HEADERS + order, Object[].class).setParameter("boxes", boxes)
                    .setMaxResults(75).getResultList();
        } else {
            // Search only headers, including addresses that were Cc but never the main correspondent.
            // Match on the first word in SQL, then check the full query on the individual address in Java.
            String term = loose.split(" ", 2)[0];
            if (term.length() < 2) term = needle;
            String match = "%" + InboxService.likeEscape(term) + "%";
            rows = em.createQuery(HEADERS + """
                     and (lower(m.fromEmail) like :q escape '!' or lower(m.fromName) like :q escape '!'
                          or lower(m.toJson) like :q escape '!' or lower(m.ccJson) like :q escape '!')
                    """ + order, Object[].class)
                    .setParameter("boxes", boxes).setParameter("q", match).setMaxResults(160).getResultList();
        }
        headers(rows, false, found, own, hidden);

        for (var party : directory.all()) {
            boolean same = recipient != null ? recipient.key().equals(party.key())
                    : context != null && context.removedAs == null && context.partyId != null
                    && context.partyId == party.id() && party.type().equals(context.partyType);
            if (InboxDirectory.PROSPECT.equals(party.type())) {
                var extra = directory.extra(party.key());
                if (extra != null && InboxDirectory.CUSTOMER.equals(extra.status())) continue;
            }
            List<String> known = directory.addressesOf(party.key());
            boolean byName = !needle.isEmpty() && (fit(party.name(), needle, loose) < 9 || fit(party.contact(), needle, loose) < 9);
            for (String address : known) {
                if (hidden.contains(address) || own.contains(address) || !valid(address)) continue;
                Candidate existing = found.get(address);
                if (existing == null && !same && !byName && (needle.isEmpty() || fit(address, needle, loose) == 9)) continue;
                var match = directory.uniqueRecipient(address);
                if (match == null || !match.key().equals(party.key())) continue;
                var candidate = found.computeIfAbsent(address, Candidate::new);
                candidate.party = party;
                candidate.related = same;
            }
        }

        var ranked = new ArrayList<Candidate>();
        for (var item : found.values()) {
            item.score = Math.min(fit(item.email, needle, loose), fit(item.name, needle, loose));
            if (item.party != null) {
                item.score = Math.min(item.score, Math.min(fit(item.party.name(), needle, loose), fit(item.party.contact(), needle, loose)));
            }
            if (item.score < 9) ranked.add(item);
        }
        ranked.sort(Comparator.comparingInt((Candidate item) -> item.score)
                .thenComparingInt(item -> item.thread ? 0 : item.related ? 1 : 2)
                .thenComparingInt(item -> item.party != null ? 0 : item.sent ? 1 : 2)
                .thenComparing(item -> item.at, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(item -> item.email));
        return ranked.stream().limit(needle.isEmpty() ? 15 : LIMIT).map(Candidate::suggestion).toList();
    }

    private void headers(List<Object[]> rows, boolean here, Map<String, Candidate> found,
                         Set<String> own, Set<String> hidden) {
        for (var row : rows) {
            boolean sent = "OUT".equals(row[6]);
            Instant at = (Instant) row[5];
            if (!sent) add(found, (String) row[1], (String) row[2], at, here, false, own, hidden);
            for (var value : MailAddresses.fromJson(json, (String) row[3])) {
                add(found, value.name(), value.email(), at, here, sent, own, hidden);
            }
            for (var value : MailAddresses.fromJson(json, (String) row[4])) {
                add(found, value.name(), value.email(), at, here, sent, own, hidden);
            }
        }
    }

    private static void add(Map<String, Candidate> found, String name, String raw, Instant at, boolean here,
                            boolean sent, Set<String> own, Set<String> hidden) {
        if (raw == null) return;
        String email = raw.strip().toLowerCase(Locale.ROOT);
        if (own.contains(email) || hidden.contains(email) || !valid(email)) return;
        Candidate item = found.computeIfAbsent(email, Candidate::new);
        item.thread |= here;
        item.sent |= sent;
        if (item.at == null || at.isAfter(item.at)) item.at = at;
        if (item.name == null && name != null && !name.isBlank() && !name.contains("@")) {
            item.name = ThreadStore.cut(ThreadStore.oneLine(name), 120);
        }
    }

    private static final class Candidate {
        final String email;
        String name;
        Instant at;
        InboxDirectory.Party party;
        boolean thread;
        boolean sent;
        boolean related;
        int score;
        Candidate(String email) { this.email = email; }

        Suggestion suggestion() {
            String source = thread ? "THREAD" : related ? "RELATED" : party != null ? "ERP" : sent ? "SENT" : "RECENT";
            String display = party == null ? name : party.name();
            if (display == null || display.isBlank()) display = email;
            return new Suggestion(party == null ? "e-" + email : InboxChats.Key.of(party).text(), display, email,
                    party == null ? null : new InboxDtos.Party(party.type(), party.id(), party.name()),
                    party == null ? null : party.meta(), at, source);
        }
    }

    static boolean valid(String email) {
        return email != null && email.length() <= 254 && ADDRESS.matcher(email).matches() && !MACHINE.matcher(email).matches();
    }

    private static String fold(String value) {
        return MARKS.matcher(Normalizer.normalize(value.toLowerCase(Locale.ROOT), Normalizer.Form.NFD)).replaceAll("");
    }

    private static String words(String folded) { return WORDS.matcher(folded).replaceAll(" ").strip(); }

    static int fit(String value, String needle, String loose) {
        if (needle.isEmpty()) return 0;
        if (value == null || value.isBlank()) return 9;
        String text = fold(value);
        if (text.equals(needle)) return 0;
        if (text.startsWith(needle)) return 1;
        if (text.contains("@" + needle) || text.contains(" " + needle)) return 2;
        if (text.contains(needle)) return 3;
        // A trailing dot in "tica." still finds the company TICA and all its departments.
        if (loose.isBlank()) return 9;
        String simple = words(text);
        if (simple.equals(loose)) return 4;
        if (simple.startsWith(loose + " ") || simple.contains(" " + loose)) return 5;
        return simple.contains(loose) ? 6 : 9;
    }
}
