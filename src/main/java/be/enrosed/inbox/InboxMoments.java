package be.enrosed.inbox;

import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.domain.PricedOrder;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.enrosed.inbox.InboxDtos.Moment;
import static be.enrosed.inbox.InboxDtos.MomentPage;

/**
 * What the ERP did with a party, for the mail app. Emre, 2026-12-07: "Als wij factuur opsturen vanuit erp, of een
 * aanvraag komt, offerte enzo, ook gekoppeld worden hier in de CRM."
 *
 * Nothing is copied: a moment is read, every time, from what the ERP already keeps. Every sales document has its
 * history (quote_event: made, sent, issued, viewed, signed, paid, ordered on the website ...), of which the steps that
 * tell the story with the customer become moments; the steps that are our own work (freight filled in, reopened,
 * credited) stay out. A website request is a quote the website made ([WEBSITE_AANVRAAG] in its notes); when the
 * customer ordered it, the order stands for it. The contact form has no customer of its own and is matched by its
 * address, as a mail would be.
 *
 * A conversation shows the moments of the documents it names (a reply to "Factuur VF-2026-0012 van Enrosed") and its
 * party's moments from a week before its first mail (the quote it answers) up to its last mail; the newest
 * conversation of a party carries them up to now, an older one three days past its last mail.
 */
@ApplicationScoped
public class InboxMoments {
    private static final Logger LOG = Logger.getLogger(InboxMoments.class);
    static final Duration LEAD = Duration.ofDays(7);
    static final Duration TRAIL = Duration.ofDays(3);
    static final int THREAD_LIMIT = 40;
    static final int PAGE_LIMIT = 30;
    private static final int MAX_PAGE = 100;
    private static final int DETAIL_LENGTH = 300;
    private static final int EXCERPT_LENGTH = 240;
    /** How many recent contact forms are matched against the address book per question. */
    private static final int INQUIRY_SCAN = 500;
    /** ENR-2026-0001 (quote), VF-2026-0001 (invoice), CN-2026-0001 (credit note) and any series to come. */
    static final Pattern NUMBER = Pattern.compile("\\b[A-Z]{1,5}-20\\d{2}-\\d{3,6}\\b");

    private static final Map<String, String> KINDS = Map.ofEntries(
            Map.entry("OPGEMAAKT", "REQUEST"), Map.entry("KLANT_BESTELD", "ORDERED"),
            Map.entry("KLANT_GEWIJZIGD", "ORDER_CHANGED"), Map.entry("IN_VERWERKING", "IN_PROCESS"),
            Map.entry("VERSTUURD", "SENT"), Map.entry("UITGEREIKT", "ISSUED"), Map.entry("BEKEKEN", "VIEWED"),
            Map.entry("VOORSTEL", "CHANGE_ASKED"), Map.entry("GETEKEND", "SIGNED"), Map.entry("AFGEWEZEN", "REJECTED"),
            Map.entry("GEANNULEERD", "CANCELLED"), Map.entry("BETAALD", "PAID"),
            Map.entry("BESTELLING_VERZONDEN", "SHIPPED"));
    /** The moments that carry the document's total. */
    private static final Set<String> PRICED = Set.of("REQUEST", "ORDERED", "SENT", "ISSUED", "SIGNED", "PAID");
    /**
     * The moments whose history detail is written for people: who a document went to, what we told the customer,
     * what the customer changed or asked. Elsewhere the detail is bookkeeping (a payment's record before and after).
     */
    private static final Set<String> READABLE_DETAIL = Set.of("SENT", "CANCELLED", "CHANGE_ASKED", "ORDER_CHANGED", "REJECTED");

    /*
     * A website request only as long as the customer did not order it (then the order stands for it), and a document
     * that was viewed ten times only once: its first look.
     */
    private static final String EVENTS = """
            select e.id, e.type, e.at, e.actor, e.bycustomer, e.summary, e.detail, o.id, o.number,
                   coalesce(o.doctype, 'OFFERTE'), o.status
            from quote_event e join sales_order o on o.id = e.salesorderid
            where o.deleted_at is null and e.at is not null and e.type in (:types)
              and (e.type <> 'OPGEMAAKT' or (coalesce(o.internalnotes, '') like '[WEBSITE_AANVRAAG]%'
                   and not exists (select 1 from quote_event k where k.salesorderid = o.id and k.type = 'KLANT_BESTELD')))
              and (e.type <> 'BEKEKEN'
                   or e.id = (select min(v.id) from quote_event v where v.salesorderid = o.id and v.type = 'BEKEKEN'))
            """;

    @Inject EntityManager em;
    @Inject InboxDirectory directory;
    @Inject AdminIdentityProvider names;
    @Inject Instance<SalesOrderService> sales;

    /* ------------------------------------------------------------ a conversation */

    /** The moments drawn among the mails of one conversation, oldest first; never fails the conversation itself. */
    List<Moment> forThread(InboxThreadEntity thread, List<InboxMessageEntity> mails) {
        if (mails.isEmpty()) return List.of();
        try {
            Instant first = mails.get(0).sentAt;
            Instant last = mails.get(mails.size() - 1).sentAt;
            Map<String, Moment> found = new LinkedHashMap<>();
            Set<String> numbers = numbersIn(thread, mails);
            if (!numbers.isEmpty()) {
                for (Moment moment : events("and o.number in (:numbers)", Map.of("numbers", numbers), THREAD_LIMIT)) {
                    found.putIfAbsent(moment.key(), moment);
                }
            }
            /* A contact (the accountant, a carrier) has no documents and no place in the website's forms: only the
               documents the conversation names stand among its mails. */
            if (thread.partyType != null && thread.partyId != null && !InboxDirectory.CONTACT.equals(thread.partyType)) {
                Instant from = first.minus(LEAD);
                Instant to = newest(thread) ? Instant.now().plusSeconds(60) : last.plus(TRAIL);
                if (InboxDirectory.CUSTOMER.equals(thread.partyType)) {
                    for (Moment moment : events("and o.customerid = :customer and e.at >= :from and e.at < :to",
                            Map.of("customer", thread.partyId, "from", from, "to", to), THREAD_LIMIT)) {
                        found.putIfAbsent(moment.key(), moment);
                    }
                }
                for (Moment moment : inquiries(thread.partyType, thread.partyId, from, to, THREAD_LIMIT)) {
                    found.putIfAbsent(moment.key(), moment);
                }
            }
            List<Moment> ordered = new ArrayList<>(found.values());
            /* A document the ERP sent through this mailbox stands here as the mail itself: no card beside it. */
            for (InboxMessageEntity mail : mails) {
                if (mail.erpDocumentId != null) omitMatchingSend(ordered, mail.erpDocumentId, mail.sentAt);
            }
            ordered.sort(Comparator.comparing(Moment::at).thenComparing(Moment::key));
            if (ordered.size() > THREAD_LIMIT) ordered = new ArrayList<>(ordered.subList(ordered.size() - THREAD_LIMIT, ordered.size()));
            return priced(ordered);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: ERP-momenten van gesprek %d niet gelezen (%s)", thread.id, failure.getClass().getSimpleName());
            return List.of();
        }
    }

    /** One accepted mail can account for one history entry, including the time taken by the separate team copy. */
    static void omitMatchingSend(List<Moment> moments, Long document, Instant sentAt) {
        moments.stream().filter(m -> "SENT".equals(m.kind()) && document.equals(m.documentId()))
                .min(Comparator.comparing(m -> Duration.between(m.at(), sentAt).abs()))
                .filter(m -> Duration.between(m.at(), sentAt).abs().compareTo(Duration.ofMinutes(2)) <= 0)
                .ifPresent(moments::remove);
    }

    /** Document numbers the conversation names in its subject or in the start of a mail. */
    static Set<String> numbersIn(InboxThreadEntity thread, List<InboxMessageEntity> mails) {
        Set<String> numbers = new LinkedHashSet<>();
        collect(thread.subject, numbers);
        for (InboxMessageEntity mail : mails) {
            collect(mail.subject, numbers);
            collect(mail.snippet, numbers);
        }
        return numbers;
    }

    private static void collect(String text, Set<String> into) {
        if (text == null || text.isEmpty()) return;
        Matcher matcher = NUMBER.matcher(text.toUpperCase(Locale.ROOT));
        while (matcher.find() && into.size() < 20) into.add(matcher.group());
    }

    /** Whether no other conversation with this party had mail after this one's newest. */
    private boolean newest(InboxThreadEntity thread) {
        Long later = em.createQuery("select count(t) from InboxThreadEntity t where t.partyType = :type and t.partyId = :id"
                        + " and t.kind = 'CONVERSATION' and t.id <> :self and t.lastMessageAt > :at and " + InboxThreadEntity.SHOWN, Long.class)
                .setParameter("type", thread.partyType).setParameter("id", thread.partyId)
                .setParameter("self", thread.id).setParameter("at", thread.lastMessageAt).getSingleResult();
        return later == 0;
    }

    /* ------------------------------------------------------------ a party */

    /**
     * A party's moments, newest first, a page at a time (before: the nextCursor of the page before). A contact has
     * none: the answer is an empty page that still names it.
     */
    @Transactional
    public MomentPage forParty(String partyType, Long partyId, String before, Integer limit) {
        String type = partyType == null ? "" : partyType.strip().toUpperCase(Locale.ROOT);
        if (!Set.of(InboxDirectory.CUSTOMER, InboxDirectory.SUPPLIER, InboxDirectory.PROSPECT, InboxDirectory.CONTACT).contains(type)
                || partyId == null) {
            throw new BadRequestException("Kies een klant, leverancier, prospect of contact.");
        }
        Instant to;
        try {
            to = before == null || before.isBlank() ? Instant.now().plusSeconds(60) : Instant.parse(before.strip());
        } catch (DateTimeParseException unreadable) {
            throw new BadRequestException("Onbekend vertrekpunt.");
        }
        if (InboxDirectory.CONTACT.equals(type)) {
            InboxDirectory.Party contact = directory.party(type, partyId);
            return new MomentPage(List.of(), null, contact == null ? null : contact.name());
        }
        int size = limit == null ? PAGE_LIMIT : Math.max(1, Math.min(MAX_PAGE, limit));
        List<Moment> merged = new ArrayList<>();
        if (InboxDirectory.CUSTOMER.equals(type)) {
            merged.addAll(events("and o.customerid = :customer and e.at < :to", Map.of("customer", partyId, "to", to), size + 1));
        }
        merged.addAll(inquiries(type, partyId, Instant.EPOCH, to, size + 1));
        merged.sort(Comparator.comparing(Moment::at).thenComparing(Moment::key).reversed());
        boolean more = merged.size() > size;
        List<Moment> page = merged.size() > size ? new ArrayList<>(merged.subList(0, size)) : merged;
        InboxDirectory.Party party = directory.party(type, partyId);
        return new MomentPage(priced(page), more ? page.get(page.size() - 1).at().toString() : null,
                party == null ? null : party.name());
    }

    /** Moves when a document gets a step or a contact form comes in: the mail app then reads what it shows again. */
    String changeMark() {
        Object mark = em.createNativeQuery("select (select coalesce(max(id), 0) from quote_event) || ':'"
                + " || (select coalesce(max(id), 0) from contact_inquiry)").getSingleResult();
        return String.valueOf(mark);
    }

    /* ------------------------------------------------------------ reading */

    @SuppressWarnings("unchecked")
    private List<Moment> events(String where, Map<String, Object> parameters, int limit) {
        Query query = em.createNativeQuery(EVENTS + where + " order by e.at desc, e.id desc")
                .setParameter("types", List.copyOf(KINDS.keySet()));
        parameters.forEach(query::setParameter);
        List<Object[]> rows = query.setMaxResults(limit).getResultList();
        List<Moment> moments = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            String kind = KINDS.get((String) row[1]);
            boolean byCustomer = Boolean.TRUE.equals(row[4]);
            String actor = (String) row[3];
            moments.add(new Moment("e" + number(row[0]), kind, instant(row[2]),
                    byCustomer || actor == null ? actor : names.displayNameFor(actor), byCustomer, (String) row[5],
                    READABLE_DETAIL.contains(kind) ? cut((String) row[6], DETAIL_LENGTH) : null, number(row[7]),
                    (String) row[8], (String) row[9], (String) row[10], null, null, null, null));
        }
        return moments;
    }

    /** Contact forms sent from an address that belongs to this party, newest first. */
    @SuppressWarnings("unchecked")
    private List<Moment> inquiries(String partyType, long partyId, Instant from, Instant to, int limit) {
        List<Object[]> rows = em.createNativeQuery("""
                        select id, reference, topic, contact_name, email, company_name, message, created_at
                        from contact_inquiry where created_at >= :from and created_at < :to
                        order by created_at desc, id desc""")
                .setParameter("from", from).setParameter("to", to).setMaxResults(INQUIRY_SCAN).getResultList();
        List<Moment> moments = new ArrayList<>();
        for (Object[] row : rows) {
            InboxDirectory.Match match = directory.lookup((String) row[4]);
            if (match == null || !match.party().type().equals(partyType) || match.party().id() != partyId) continue;
            String name = (String) row[3];
            moments.add(new Moment("c" + number(row[0]), "CONTACT", instant(row[7]), name, true, (String) row[2],
                    (String) row[4], null, null, null, null, null, number(row[0]), (String) row[1],
                    cut(oneLine((String) row[6]), EXCERPT_LENGTH)));
            if (moments.size() >= limit) break;
        }
        return moments;
    }

    /** The documents' totals incl. VAT on the moments that name one; without them when pricing fails. */
    private List<Moment> priced(List<Moment> moments) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Moment moment : moments) if (moment.documentId() != null && PRICED.contains(moment.kind())) ids.add(moment.documentId());
        if (ids.isEmpty() || !sales.isResolvable()) return moments;
        Map<Long, BigDecimal> totals = new HashMap<>();
        SalesOrderService service = sales.get();
        /* In one read (2026-12-18); one deleted meanwhile has no total. */
        List<SalesOrder> documents = service.getAll(ids);
        try {
            List<PricedOrder> priced = service.priceAll(documents);
            for (int i = 0; i < documents.size(); i++) totals.put(documents.get(i).id(), priced.get(i).totals().totalInclVat());
        } catch (RuntimeException failure) {
            /* One document that cannot be priced should not take the others' totals with it. */
            for (SalesOrder document : documents) {
                try {
                    totals.put(document.id(), service.priceAll(List.of(document)).get(0).totals().totalInclVat());
                } catch (RuntimeException single) {
                    LOG.debugf("Inbox: document %d niet geprijsd (%s)", document.id(), single.getClass().getSimpleName());
                }
            }
        }
        if (totals.isEmpty()) return moments;
        List<Moment> out = new ArrayList<>(moments.size());
        for (Moment m : moments) {
            BigDecimal amount = m.documentId() != null && PRICED.contains(m.kind()) ? totals.get(m.documentId()) : null;
            out.add(amount == null ? m : new Moment(m.key(), m.kind(), m.at(), m.actor(), m.byCustomer(), m.summary(),
                    m.detail(), m.documentId(), m.documentNumber(), m.documentType(), m.documentStatus(), amount,
                    m.inquiryId(), m.inquiryReference(), m.excerpt()));
        }
        return out;
    }

    static Instant instant(Object value) {
        if (value instanceof Instant instant) return instant;
        if (value instanceof OffsetDateTime offset) return offset.toInstant();
        if (value instanceof ZonedDateTime zoned) return zoned.toInstant();
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof java.util.Date date) return date.toInstant();
        throw new IllegalStateException("Onbekend tijdstip: " + (value == null ? "null" : value.getClass().getName()));
    }

    private static Long number(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }

    private static String oneLine(String text) {
        return text == null ? null : text.replaceAll("\\s+", " ").strip();
    }

    private static String cut(String text, int length) {
        if (text == null) return null;
        String plain = text.strip();
        return plain.length() <= length ? plain : plain.substring(0, length - 1).stripTrailing() + "…";
    }
}
