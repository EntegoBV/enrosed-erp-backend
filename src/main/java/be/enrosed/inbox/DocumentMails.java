package be.enrosed.inbox;

import be.enrosed.shared.NotFoundException;
import be.enrosed.sourcing.tracking.ContainerTracking;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Apps round (2026-12-18): the mails of one ERP document, for the "Mail" row on a sales, purchase or cost dossier.
 * Exact matches only, never a guess: the mail the ERP itself sent of that sales document, and the mails in which one
 * of the document's own numbers (order, invoice, quote it came from, purchase order, container, B/L, supplier invoice,
 * cost reference) stands on its own, as a whole word, in the subject, the text or a file name. A number too short or
 * too plain to be told apart from other text (under five letters and digits, or digits only under six) is not looked
 * for. Only mailboxes the caller may see, no conversation in Trash or Spam, nothing of a sender the caller hid. Newest
 * first, at most 20; reads only.
 */
@ApplicationScoped
public class DocumentMails {
    static final int MAX = 20;
    /** Mail before the document is looked at this far back: a request or an offer comes before its quote or order. */
    private static final int DAYS_BEFORE = 60;
    /** Candidates read per number before the whole-word check (the database finds them by substring). */
    private static final int CANDIDATES = 400;
    private static final int MAX_FILES = 5;
    private static final Pattern ALNUM = Pattern.compile("[^\\p{L}\\p{N}]");
    private static final Pattern DIGIT = Pattern.compile("\\p{N}");
    private static final Pattern LETTER = Pattern.compile("\\p{L}");

    @Inject InboxService inbox;
    @Inject SalesMailRecovery recovery;
    @Inject EntityManager em;
    @Inject com.fasterxml.jackson.databind.ObjectMapper json;

    public record File(long id, String fileName) {}

    /** who: the other side's name (else address); why: what matched, in Dutch ("offertenummer", "verstuurd uit het ERP"). */
    public record Item(long id, long threadId, String direction, Instant sentAt, String who, String subject, List<File> files,
                       String why, boolean internal, Long erpDocumentId) {}

    public record Page(List<Item> items, boolean more, Long recoverableId) {}

    /** One number of the document and the Dutch word for it. */
    record Number(String text, String why) {}

    /** What is looked for: the numbers, the sales document whose own sent mail counts (else null), and from when. */
    record Wanted(List<Number> numbers, Long salesDocument, LocalDate since) {}

    @Transactional
    public Page of(String typeText, long id) {
        String type = typeText == null ? "" : typeText.strip().toUpperCase(Locale.ROOT);
        Wanted wanted = switch (type) {
            case "SALES" -> sales(id);
            case "PURCHASE" -> purchase(id);
            case "COST" -> cost(id);
            default -> throw new BadRequestException("Onbekend soort document.");
        };
        String me = inbox.me();
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        if (boxes.isEmpty()) return new Page(List.of(), false, null);
        Instant since = wanted.since() == null ? Instant.EPOCH : wanted.since().minusDays(DAYS_BEFORE).atStartOfDay().toInstant(ZoneOffset.UTC);
        Set<String> hidden = HiddenSendersResource.of(em, me);

        /* Mail id -> why, the first reason found wins (own sent mail first, then the numbers in the order given). */
        Map<Long, String> why = new LinkedHashMap<>();
        if (wanted.salesDocument() != null) {
            for (Long mail : em.createQuery("select m.id from InboxMessageEntity m, InboxThreadEntity t where t.id = m.threadId"
                            + " and m.erpDocumentId = :document and m.mailboxId in :boxes and " + InboxThreadEntity.SHOWN, Long.class)
                    .setParameter("document", wanted.salesDocument()).setParameter("boxes", boxes).getResultList()) {
                why.putIfAbsent(mail, "verstuurd uit het ERP");
            }
        }
        for (Number number : wanted.numbers()) {
            for (Long mail : matches(number.text(), boxes, since)) why.putIfAbsent(mail, number.why());
        }
        if (why.isEmpty()) return new Page(List.of(), false, null);

        List<Object[]> rows = em.createQuery("select m.id, m.threadId, m.direction, m.sentAt, m.fromName, m.fromEmail, m.toJson,"
                        + " m.subject, t.counterpartEmail, t.kind, m.erpDocumentId from InboxMessageEntity m, InboxThreadEntity t where t.id = m.threadId"
                        + " and m.id in :ids order by m.sentAt desc, m.id desc", Object[].class)
                .setParameter("ids", List.copyOf(why.keySet())).getResultList();
        List<Object[]> kept = new ArrayList<>();
        for (Object[] row : rows) {
            String from = lower((String) row[5]);
            String counterpart = lower((String) row[8]);
            if (hidden.contains(from) || hidden.contains(counterpart)) continue;
            kept.add(row);
        }
        boolean more = kept.size() > MAX;
        List<Object[]> shown = kept.subList(0, Math.min(MAX, kept.size()));
        Map<Long, List<File>> files = files(shown.stream().map(row -> (Long) row[0]).toList());
        List<Item> items = new ArrayList<>(shown.size());
        for (Object[] row : shown) {
            long mail = (Long) row[0];
            String direction = (String) row[2];
            String who = InboxMessageEntity.OUT.equals(direction) ? firstName((String) row[6], (String) row[8])
                    : nameOr((String) row[4], (String) row[5]);
            items.add(new Item(mail, (Long) row[1], direction, (Instant) row[3], who, (String) row[7],
                    files.getOrDefault(mail, List.of()), why.get(mail), InboxThreadEntity.INTERNAL.equals(row[9]), (Long) row[10]));
        }
        Long recoverable = wanted.salesDocument() == null ? null : recovery.offer(id, items);
        return new Page(List.copyOf(items), more, recoverable);
    }

    /* ---------------------------------------------------------------- the documents */

    @SuppressWarnings("unchecked")
    private Wanted sales(long id) {
        List<Object[]> rows = em.createNativeQuery("select o.number, o.doctype, o.orderdate, o.status, q.number, o.structured_reference from sales_order o"
                + " left join sales_order q on q.id = o.sourcequoteid and q.deleted_at is null"
                + " where o.id = :id and o.deleted_at is null").setParameter("id", id).getResultList();
        if (rows.isEmpty()) throw new NotFoundException("Document", id);
        Object[] row = rows.get(0);
        String kind = (String) row[1];
        List<Number> numbers = new ArrayList<>();
        /* A concept invoice has no number of its own yet (concept-invoice-no-number): only a number that left counts. */
        boolean concept = "CONCEPT".equals(row[3]) && ("FACTUUR".equals(kind) || "CREDITNOTA".equals(kind));
        if (!concept) add(numbers, (String) row[0], "FACTUUR".equals(kind) ? "factuurnummer"
                : "CREDITNOTA".equals(kind) ? "creditnotanummer" : "offertenummer");
        if (!concept && "FACTUUR".equals(kind) && row[5] instanceof String reference) {
            // Match both +++NNN/NNNN/NNNNN+++ and the twelve digits a bank may print instead.
            String grouped = reference.replace("+", "");
            add(numbers, grouped, "gestructureerde mededeling");
            add(numbers, grouped.replace("/", ""), "gestructureerde mededeling");
        }
        add(numbers, (String) row[4], "offertenummer");
        return new Wanted(numbers, id, MailBills.date(row[2]));
    }

    @SuppressWarnings("unchecked")
    private Wanted purchase(long id) {
        List<Object[]> rows = em.createNativeQuery("select number, trackingreference, orderdate from purchase_order"
                + " where id = :id and deleted_at is null").setParameter("id", id).getResultList();
        if (rows.isEmpty()) throw new NotFoundException("Inkooporder", id);
        Object[] row = rows.get(0);
        List<Number> numbers = new ArrayList<>();
        add(numbers, (String) row[0], "inkoopnummer");
        ContainerTracking.Reference reference = ContainerTracking.reference((String) row[1]);
        if (reference != null) add(numbers, reference.number(), reference.container() ? "containernummer" : "B/L-nummer");
        for (Object number : em.createNativeQuery("select number from purchase_invoice where order_id = :id and number is not null"
                + " order by id").setParameter("id", id).getResultList()) {
            add(numbers, (String) number, "leveranciersfactuur");
        }
        return new Wanted(numbers, null, MailBills.date(row[2]));
    }

    @SuppressWarnings("unchecked")
    private Wanted cost(long id) {
        List<Object[]> rows = em.createNativeQuery("select reference, payment_reference, cost_date from company_cost where id = :id")
                .setParameter("id", id).getResultList();
        if (rows.isEmpty()) throw new NotFoundException("Kost", id);
        Object[] row = rows.get(0);
        List<Number> numbers = new ArrayList<>();
        add(numbers, (String) row[0], "factuurnummer");
        add(numbers, (String) row[1], "betaalreferentie");
        return new Wanted(numbers, null, MailBills.date(row[2]));
    }

    /**
     * A number worth looking for, once: at least five letters and digits with a digit among them, six when it is digits
     * only. A number written with a slash is also looked for as the bank writes it (PaymentReference: "F-2026-118").
     */
    static void add(List<Number> numbers, String value, String why) {
        if (value == null) return;
        String text = value.strip();
        if (text.isEmpty() || text.length() > 60) return;
        String bare = ALNUM.matcher(text).replaceAll("");
        if (bare.length() < 5 || !DIGIT.matcher(bare).find()) return;
        if (!LETTER.matcher(bare).find() && bare.length() < 6) return;
        for (Number known : numbers) if (known.text().equalsIgnoreCase(text)) return;
        numbers.add(new Number(text, why));
        if (text.contains("/")) add(numbers, text.replace('/', '-'), why);
    }

    /* ---------------------------------------------------------------- the search */

    /** The mails in which the number stands as a whole word in the subject, the text or a file name. */
    @SuppressWarnings("unchecked")
    private List<Long> matches(String number, List<Long> boxes, Instant since) {
        String like = "%" + number.toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        List<Object[]> rows = em.createNativeQuery("select m.id, m.subject, m.body_text, (select string_agg(a.file_name, ' / ')"
                        + " from inbox_attachment a where a.message_id = m.id) from inbox_message m join inbox_thread t on t.id = m.thread_id"
                        + " where m.mailbox_id in (:boxes) and m.sent_at >= :since and " + InboxThreadEntity.SHOWN_SQL
                        + " and (lower(m.subject) like :like or lower(m.body_text) like :like or exists (select 1 from inbox_attachment a"
                        + " where a.message_id = m.id and lower(a.file_name) like :like)) order by m.sent_at desc")
                .setParameter("boxes", boxes).setParameter("since", since).setParameter("like", like)
                .setMaxResults(CANDIDATES).getResultList();
        Pattern whole = whole(number);
        List<Long> found = new ArrayList<>();
        for (Object[] row : rows) {
            if (whole.matcher(text(row[1])).find() || whole.matcher(text(row[2])).find() || whole.matcher(text(row[3])).find()) {
                found.add(((java.lang.Number) row[0]).longValue());
            }
        }
        return found;
    }

    /** The number with no letter or digit right before or after it: PO-2026-02 is not in PO-2026-021. */
    static Pattern whole(String number) {
        return Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(number) + "(?![\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    /* ---------------------------------------------------------------- small parts */

    private Map<Long, List<File>> files(List<Long> mails) {
        Map<Long, List<File>> found = new HashMap<>();
        if (mails.isEmpty()) return found;
        for (Object[] row : em.createQuery("select a.messageId, a.id, a.fileName from InboxAttachmentEntity a where a.messageId in :ids"
                + " and a.inlinePart = false order by a.id", Object[].class).setParameter("ids", mails).getResultList()) {
            List<File> list = found.computeIfAbsent((Long) row[0], key -> new ArrayList<>());
            if (list.size() < MAX_FILES) list.add(new File((Long) row[1], (String) row[2]));
        }
        return found;
    }

    /** The first addressee's name of our own mail (else its address), else the conversation's counterpart. */
    private String firstName(String toJson, String counterpart) {
        try {
            var list = json.readTree(toJson == null ? "[]" : toJson);
            if (list.isArray() && !list.isEmpty()) {
                return nameOr(list.get(0).path("name").asText(null), list.get(0).path("email").asText(null));
            }
        } catch (Exception unreadable) {
            /* falls through to the counterpart */
        }
        return counterpart == null || counterpart.isBlank() ? null : counterpart;
    }

    private static String nameOr(String name, String email) {
        return name != null && !name.isBlank() ? name.strip() : email == null || email.isBlank() ? null : email.strip();
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString();
    }
}
