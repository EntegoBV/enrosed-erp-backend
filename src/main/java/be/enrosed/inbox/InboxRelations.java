package be.enrosed.inbox;

import be.enrosed.sales.application.PartnerFinancingService;
import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.domain.CustomerTouchpoint;
import be.enrosed.sales.domain.PricedOrder;
import be.enrosed.sales.domain.QuoteStatus;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static be.enrosed.inbox.CrmDtos.Figures;
import static be.enrosed.inbox.CrmDtos.Relation;
import static be.enrosed.inbox.CrmDtos.RelationCard;
import static be.enrosed.inbox.CrmDtos.RelationPage;
import static be.enrosed.inbox.CrmDtos.Timeline;
import static be.enrosed.inbox.CrmDtos.TimelineItem;
import static be.enrosed.inbox.CrmDtos.Touch;

/**
 * The relations of the CRM: every customer, supplier and prospect the ERP knows, with what the mail app knows about
 * them (conversations, notes, tasks) and what the ERP did with them (documents). Emre, 2026-12-07: "het moet echt
 * een CRM systeem worden".
 *
 * Nothing about a party is copied or changed here: names, status and addresses are read from the ERP's own tables
 * (InboxDirectory), a customer's money is priced by the sales service as its documents are, and the status is
 * changed where it always was (the customer's sheet). The CRM's own data are the notes and the tasks.
 */
@ApplicationScoped
public class InboxRelations {
    private static final Logger LOG = Logger.getLogger(InboxRelations.class);
    private static final int PAGE = 50;
    private static final int MAX_PAGE = 100;
    private static final int TIMELINE_PAGE = 30;
    private static final int TIMELINE_MAX = 60;
    /** A customer we did business with or are talking to, and heard nothing from for this long, has gone quiet. */
    private static final int QUIET_DAYS = 60;
    private static final int NEW_DAYS = 30;
    private static final int MAX_DOCUMENTS = 400;
    private static final Set<QuoteStatus> WAITING_ON_CUSTOMER = Set.of(QuoteStatus.VERZONDEN, QuoteStatus.BEKEKEN,
            QuoteStatus.WIJZIGING_GEVRAAGD);
    private static final List<String> TYPES = List.of(InboxDirectory.CUSTOMER, InboxDirectory.PROSPECT, InboxDirectory.SUPPLIER);

    @Inject InboxService inbox;
    @Inject InboxDirectory directory;
    @Inject InboxMoments moments;
    @Inject InboxTasks tasks;
    @Inject InboxNotes notes;
    @Inject AdminIdentityProvider names;
    @Inject EntityManager em;
    @Inject Instance<SalesOrderService> sales;

    private record Mail(int threads, int open, Instant last) {}

    private record Work(int open, LocalDate next) {}

    private record Documents(int count, int openQuotes, Instant lastSent) {}

    /* ---------------------------------------------------------------- list */

    /**
     * type: CUSTOMER, PROSPECT, SUPPLIER or ALL. segment: ALL, ACTIVE (anything happened), OPEN (a conversation waits
     * on us), FOLLOWUP (an open task), QUIET (gone quiet) or NEW. sort: RECENT (last contact first) or NAME. The
     * counts are per type for the typed search, whatever the segment.
     */
    @Transactional
    public RelationPage list(String type, String segment, String q, String sort, Integer limit, String cursor) {
        String me = inbox.me();
        int size = limit == null ? PAGE : limit;
        if (size < 1 || size > MAX_PAGE) throw new BadRequestException("Het aantal per pagina moet tussen 1 en 100 liggen.");
        int offset = 0;
        if (cursor != null && !cursor.isBlank()) {
            try {
                offset = Math.max(0, Integer.parseInt(cursor.strip()));
            } catch (NumberFormatException invalid) {
                throw new BadRequestException("Ongeldige cursor.");
            }
        }
        String only = code(type, "ALL");
        if (!"ALL".equals(only) && !TYPES.contains(only)) throw new BadRequestException("Onbekend soort relatie.");
        String part = code(segment, "ALL");
        if (!Set.of("ALL", "ACTIVE", "OPEN", "FOLLOWUP", "QUIET", "NEW").contains(part)) throw new BadRequestException("Onbekende selectie.");
        String needle = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);

        Map<InboxDirectory.PartyKey, Mail> mail = mailByParty(me);
        Map<InboxDirectory.PartyKey, Work> work = workByParty();
        Map<InboxDirectory.PartyKey, Instant> lastNote = lastNoteByParty();
        Map<Long, Documents> documents = documentsByCustomer();
        Instant quietBefore = Instant.now().minus(java.time.Duration.ofDays(QUIET_DAYS));
        LocalDate newSince = LocalDate.now(InboxService.ZONE).minusDays(NEW_DAYS);

        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String known : TYPES) counts.put(known, 0);
        List<Relation> found = new ArrayList<>();
        for (InboxDirectory.Party party : directory.all()) {
            InboxDirectory.Extra extra = directory.extra(party.key());
            if (!needle.isEmpty() && !contains(party.name(), needle) && !contains(party.contact(), needle)
                    && !contains(party.email(), needle) && !contains(party.meta(), needle)
                    && !contains(extra == null ? null : extra.phone(), needle)) continue;
            Mail post = mail.get(party.key());
            Work todo = work.get(party.key());
            Documents papers = InboxDirectory.CUSTOMER.equals(party.type()) ? documents.get(party.id()) : null;
            Instant last = latest(post == null ? null : post.last(), lastNote.get(party.key()), papers == null ? null : papers.lastSent());
            String status = extra == null ? null : extra.status();
            boolean active = post != null || todo != null || lastNote.containsKey(party.key()) || papers != null;
            boolean keep = switch (part) {
                case "ACTIVE" -> active;
                case "OPEN" -> post != null && post.open() > 0;
                case "FOLLOWUP" -> todo != null && todo.open() > 0;
                case "QUIET" -> InboxDirectory.CUSTOMER.equals(party.type())
                        && (papers != null || "ACTIEF".equals(status) || "IN_GESPREK".equals(status))
                        && (last == null || last.isBefore(quietBefore));
                case "NEW" -> (InboxDirectory.CUSTOMER.equals(party.type()) && "NIEUW".equals(status))
                        || (extra != null && extra.since() != null && !extra.since().isBefore(newSince));
                default -> true;
            };
            if (!keep) continue;
            counts.merge(party.type(), 1, Integer::sum);
            if (!"ALL".equals(only) && !only.equals(party.type())) continue;
            found.add(new Relation(party.type(), party.id(), party.name(), party.meta(), party.email(),
                    extra == null ? null : extra.phone(), status, last, post == null ? 0 : post.open(),
                    post == null ? 0 : post.threads(), todo == null ? 0 : todo.open(), todo == null ? null : todo.next(),
                    papers == null ? 0 : papers.count(), papers == null ? 0 : papers.openQuotes()));
        }
        Comparator<Relation> byName = Comparator.comparing(Relation::name, String.CASE_INSENSITIVE_ORDER).thenComparingLong(Relation::id);
        if ("NAME".equals(code(sort, "RECENT"))) {
            found.sort(byName);
        } else {
            found.sort(Comparator.comparing(Relation::lastContactAt, Comparator.nullsLast(Comparator.reverseOrder())).thenComparing(byName));
        }
        int total = found.size();
        int to = Math.min(total, offset + size);
        List<Relation> page = offset >= total ? List.of() : List.copyOf(found.subList(offset, to));
        return new RelationPage(page, to < total ? String.valueOf(to) : null, total, counts);
    }

    @SuppressWarnings("unchecked")
    private Map<InboxDirectory.PartyKey, Mail> mailByParty(String me) {
        Map<InboxDirectory.PartyKey, Mail> found = new HashMap<>();
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        if (boxes.isEmpty()) return found;
        LocalDate today = LocalDate.now(InboxService.ZONE);
        for (Object[] row : (List<Object[]>) em.createQuery("select t.partyType, t.partyId, count(t), "
                        + "sum(case when t.state = 'OPEN' or (t.state = 'WAITING' and t.followUpOn <= :today) then 1 else 0 end), "
                        + "max(t.lastMessageAt) from InboxThreadEntity t where t.mailboxId in :ids and t.partyId is not null "
                        + "and t.kind = 'CONVERSATION' group by t.partyType, t.partyId")
                .setParameter("ids", boxes).setParameter("today", today).getResultList()) {
            found.put(new InboxDirectory.PartyKey((String) row[0], ((Number) row[1]).longValue()),
                    new Mail(((Number) row[2]).intValue(), row[3] == null ? 0 : ((Number) row[3]).intValue(), (Instant) row[4]));
        }
        return found;
    }

    @SuppressWarnings("unchecked")
    private Map<InboxDirectory.PartyKey, Work> workByParty() {
        Map<InboxDirectory.PartyKey, Work> found = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createQuery("select t.partyType, t.partyId, count(t), min(t.dueOn) "
                + "from InboxTaskEntity t where t.doneAt is null and t.partyId is not null group by t.partyType, t.partyId").getResultList()) {
            found.put(new InboxDirectory.PartyKey((String) row[0], ((Number) row[1]).longValue()),
                    new Work(((Number) row[2]).intValue(), (LocalDate) row[3]));
        }
        return found;
    }

    @SuppressWarnings("unchecked")
    private Map<InboxDirectory.PartyKey, Instant> lastNoteByParty() {
        Map<InboxDirectory.PartyKey, Instant> found = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createQuery("select n.partyType, n.partyId, max(n.createdAt) "
                + "from InboxNoteEntity n where n.partyId is not null group by n.partyType, n.partyId").getResultList()) {
            found.put(new InboxDirectory.PartyKey((String) row[0], ((Number) row[1]).longValue()), (Instant) row[2]);
        }
        return found;
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Documents> documentsByCustomer() {
        Map<Long, Documents> found = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select customerid, count(*), "
                + "sum(case when coalesce(doctype, 'OFFERTE') = 'OFFERTE' and status in ('VERZONDEN', 'BEKEKEN', 'WIJZIGING_GEVRAAGD') then 1 else 0 end), "
                + "max(sentat) from sales_order where deleted_at is null and customerid is not null group by customerid").getResultList()) {
            found.put(((Number) row[0]).longValue(), new Documents(((Number) row[1]).intValue(),
                    row[2] == null ? 0 : ((Number) row[2]).intValue(), instant(row[3])));
        }
        return found;
    }

    /* ---------------------------------------------------------------- card */

    @Transactional
    @SuppressWarnings("unchecked")
    public RelationCard card(String typeText, long id) {
        String me = inbox.me();
        String type = InboxService.partyType(typeText);
        InboxDirectory.Party party = directory.party(type, id);
        if (party == null) throw new NotFoundException("Relatie", id);
        InboxDirectory.Extra extra = directory.extra(party.key());
        Set<String> emails = new LinkedHashSet<>();
        String contact = party.contact();
        String phone = extra == null ? null : extra.phone();
        String website = extra == null ? null : extra.website();
        String vat = null;
        String address = null;
        String remarks = null;
        if (InboxDirectory.CUSTOMER.equals(type)) {
            for (Object[] row : (List<Object[]>) em.createNativeQuery(
                    "select email, vatnumber, address, postalcode, city, notes from customer where id = :id").setParameter("id", id).getResultList()) {
                emails.addAll(InboxDirectory.addresses((String) row[0]));
                vat = blankToNull((String) row[1]);
                address = address((String) row[2], (String) row[3], (String) row[4]);
                remarks = blankToNull((String) row[5]);
            }
            for (Object value : em.createNativeQuery("select email from customer_account where customer_id = :id").setParameter("id", id).getResultList()) {
                emails.addAll(InboxDirectory.addresses((String) value));
            }
        } else if (InboxDirectory.SUPPLIER.equals(type)) {
            for (Object[] row : (List<Object[]>) em.createNativeQuery(
                    "select email, address_line_1, postal_code, city, notes from supplier where id = :id").setParameter("id", id).getResultList()) {
                emails.addAll(InboxDirectory.addresses((String) row[0]));
                address = address((String) row[1], (String) row[2], (String) row[3]);
                remarks = blankToNull((String) row[4]);
            }
        } else {
            for (Object[] row : (List<Object[]>) em.createNativeQuery(
                    "select email, notes from prospect where id = :id").setParameter("id", id).getResultList()) {
                emails.addAll(InboxDirectory.addresses((String) row[0]));
                remarks = blankToNull((String) row[1]);
            }
        }
        for (InboxContactEntity remembered : InboxContactEntity.<InboxContactEntity>list("partyType = ?1 and partyId = ?2", type, id)) {
            if (remembered.email != null && !remembered.email.startsWith("@")) emails.add(remembered.email);
        }

        int threads = 0;
        int open = 0;
        Instant lastIn = null;
        Instant lastOut = null;
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        if (!boxes.isEmpty()) {
            LocalDate today = LocalDate.now(InboxService.ZONE);
            Object[] row = (Object[]) em.createQuery("select count(t), "
                            + "sum(case when t.state = 'OPEN' or (t.state = 'WAITING' and t.followUpOn <= :today) then 1 else 0 end), "
                            + "max(t.lastInboundAt), max(t.lastOutboundAt) from InboxThreadEntity t where t.mailboxId in :ids "
                            + "and t.partyType = :type and t.partyId = :id and t.kind = 'CONVERSATION'")
                    .setParameter("ids", boxes).setParameter("today", today).setParameter("type", type).setParameter("id", id)
                    .getSingleResult();
            threads = ((Number) row[0]).intValue();
            open = row[1] == null ? 0 : ((Number) row[1]).intValue();
            lastIn = (Instant) row[2];
            lastOut = (Instant) row[3];
        }
        Figures figures = null;
        if (InboxDirectory.CUSTOMER.equals(type)) {
            try {
                figures = figures(id);
            } catch (RuntimeException failure) {
                /* The card is worth showing without its money; the log says why it is missing. */
                LOG.warnf("Inbox: de cijfers van klant %d konden niet berekend worden (%s)", id, failure.getClass().getSimpleName());
            }
        }
        return new RelationCard(type, id, party.name(), party.meta(), extra == null ? null : extra.status(),
                extra == null ? null : extra.since(), extra == null ? null : extra.language(), blankToNull(contact),
                List.copyOf(emails), phone, website, vat, address, extra == null ? null : extra.countryCode(), remarks, figures,
                threads, open, lastIn, lastOut, touches(type, id, Instant.MAX), tasks.openOfParty(type, id, me));
    }

    @SuppressWarnings("unchecked")
    private List<Touch> touches(String type, long id, Instant before) {
        List<Touch> found = new ArrayList<>();
        if (!InboxDirectory.CUSTOMER.equals(type)) return found;
        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select kind, done_at, done_by from customer_touchpoint where customer_id = :id order by done_at desc")
                .setParameter("id", id).getResultList()) {
            Instant at = instant(row[1]);
            if (at == null || !at.isBefore(before)) continue;
            String kind = (String) row[0];
            found.add(new Touch(kind, CustomerTouchpoint.label(kind), at, names.displayNameFor((String) row[2])));
        }
        return found;
    }

    /** A customer's money, priced as its documents are. */
    @SuppressWarnings("unchecked")
    Figures figures(long customerId) {
        if (!sales.isResolvable()) return null;
        SalesOrderService service = sales.get();
        List<Long> ids = ((List<Object>) em.createNativeQuery(
                "select id from sales_order where customerid = :id and deleted_at is null order by id desc")
                .setParameter("id", customerId).setMaxResults(MAX_DOCUMENTS).getResultList()).stream()
                .map(value -> ((Number) value).longValue()).toList();
        List<SalesOrder> documents = new ArrayList<>();
        for (Long id : ids) {
            try {
                documents.add(service.get(id));
            } catch (RuntimeException gone) {
                /* Removed between the two reads. */
            }
        }
        if (documents.isEmpty()) return new Figures(0, money(BigDecimal.ZERO), money(BigDecimal.ZERO), 0, money(BigDecimal.ZERO), 0, null, null, null);
        Map<Long, PricedOrder.Totals> totals = new HashMap<>();
        try {
            List<PricedOrder> priced = service.priceAll(documents);
            for (int index = 0; index < documents.size(); index++) totals.put(documents.get(index).id(), priced.get(index).totals());
        } catch (RuntimeException together) {
            /* One document that cannot be priced should not take the others with it. */
            for (SalesOrder document : documents) {
                try {
                    totals.put(document.id(), service.priceAll(List.of(document)).get(0).totals());
                } catch (RuntimeException alone) {
                    LOG.debugf("Inbox: document %d kon niet geprijsd worden", document.id());
                }
            }
        }
        Map<Long, BigDecimal> paid = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select sales_order_id, sum(amount_eur) from sales_payment "
                + "where voided_at is null and sales_order_id in (:ids) group by sales_order_id").setParameter("ids", ids).getResultList()) {
            paid.put(((Number) row[0]).longValue(), row[1] == null ? BigDecimal.ZERO : new BigDecimal(row[1].toString()));
        }
        LocalDate yearAgo = LocalDate.now(InboxService.ZONE).minusYears(1);
        int openQuotes = 0;
        BigDecimal openQuotesTotal = BigDecimal.ZERO;
        BigDecimal invoiced = BigDecimal.ZERO;
        int unpaid = 0;
        BigDecimal unpaidTotal = BigDecimal.ZERO;
        SalesOrder newest = null;
        for (SalesOrder document : documents) {
            PricedOrder.Totals sum = totals.get(document.id());
            if (newest == null || (document.orderDate() != null && (newest.orderDate() == null || document.orderDate().isAfter(newest.orderDate())))) {
                newest = document;
            }
            if (!document.isClaimDocument()) {
                if (WAITING_ON_CUSTOMER.contains(document.status())) {
                    openQuotes++;
                    if (sum != null && sum.total() != null) openQuotesTotal = openQuotesTotal.add(sum.total());
                }
                continue;
            }
            if (!PartnerFinancingService.issued(document) || sum == null) continue;
            boolean thisYear = document.orderDate() != null && !document.orderDate().isBefore(yearAgo);
            if (document.isCreditNote()) {
                if (thisYear && sum.total() != null) invoiced = invoiced.subtract(sum.total().abs());
                continue;
            }
            if (thisYear && sum.total() != null) invoiced = invoiced.add(sum.total());
            if (document.status() != QuoteStatus.BETAALD && sum.totalInclVat() != null) {
                BigDecimal open = sum.totalInclVat().subtract(paid.getOrDefault(document.id(), BigDecimal.ZERO));
                if (open.compareTo(new BigDecimal("0.005")) > 0) {
                    unpaid++;
                    unpaidTotal = unpaidTotal.add(open);
                }
            }
        }
        return new Figures(openQuotes, money(openQuotesTotal), money(invoiced), unpaid, money(unpaidTotal), documents.size(),
                newest == null ? null : newest.orderDate(), newest == null ? null : newest.number(), newest == null ? null : newest.id());
    }

    /* ------------------------------------------------------------ timeline */

    /**
     * Everything that happened with one party, newest first: its conversations (each once, at its newest mail), what
     * the ERP did (InboxMoments), the notes, the finished tasks and the contact moments ticked in the ERP.
     */
    @Transactional
    public Timeline timeline(String typeText, long id, String before, Integer limit) {
        String me = inbox.me();
        String type = InboxService.partyType(typeText);
        if (directory.party(type, id) == null) throw new NotFoundException("Relatie", id);
        int size = limit == null ? TIMELINE_PAGE : limit;
        if (size < 1 || size > TIMELINE_MAX) throw new BadRequestException("Het aantal per pagina moet tussen 1 en 60 liggen.");
        Instant cursor;
        try {
            cursor = before == null || before.isBlank() ? Instant.now().plus(java.time.Duration.ofDays(1)) : Instant.parse(before.strip());
        } catch (java.time.format.DateTimeParseException invalid) {
            throw new BadRequestException("Ongeldige cursor.");
        }
        List<TimelineItem> items = new ArrayList<>();
        List<Long> threadIds = new ArrayList<>();
        Map<Long, String> boxes = new HashMap<>();
        for (InboxMailboxEntity box : inbox.visibleMailboxes(me)) boxes.put(box.id, box.email);
        if (!boxes.isEmpty()) {
            List<Long> ids = List.copyOf(boxes.keySet());
            threadIds.addAll(em.createQuery("select t.id from InboxThreadEntity t where t.mailboxId in :ids and t.partyType = :type "
                    + "and t.partyId = :id", Long.class).setParameter("ids", ids).setParameter("type", type).setParameter("id", id).getResultList());
            for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>find(
                    "mailboxId in ?1 and partyType = ?2 and partyId = ?3 and lastMessageAt < ?4 order by lastMessageAt desc, id desc",
                    ids, type, id, cursor).page(0, size + 1).list()) {
                items.add(new TimelineItem("t" + thread.id, "THREAD", thread.lastMessageAt, inbox.row(thread, boxes.get(thread.mailboxId)),
                        null, null, null, null));
            }
        }
        for (InboxDtos.Moment moment : moments.forParty(type, id, before == null || before.isBlank() ? null : cursor.toString(),
                Math.min(size + 1, 100)).items()) {
            items.add(new TimelineItem("m" + moment.key(), "MOMENT", moment.at(), null, moment, null, null, null));
        }
        for (InboxNoteEntity note : notes.ofParty(type, id, threadIds, cursor, size + 1)) {
            items.add(new TimelineItem("n" + note.id, "NOTE", note.createdAt, null, null, notes.dto(note, me), null, null));
        }
        for (CrmDtos.Task task : tasks.doneOfParty(type, id, cursor, size + 1, me)) {
            items.add(new TimelineItem("k" + task.id(), "TASK", task.doneAt(), null, null, null, task, null));
        }
        for (Touch touch : touches(type, id, cursor)) {
            items.add(new TimelineItem("c" + touch.kind(), "TOUCH", touch.at(), null, null, null, null, touch));
        }
        items.sort(Comparator.comparing(TimelineItem::at).reversed());
        boolean more = items.size() > size;
        List<TimelineItem> page = more ? List.copyOf(items.subList(0, size)) : List.copyOf(items);
        return new Timeline(page, more ? page.get(page.size() - 1).at().toString() : null);
    }

    /* -------------------------------------------------------------- helpers */

    private static BigDecimal money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private static Instant latest(Instant... values) {
        Instant best = null;
        for (Instant value : values) if (value != null && (best == null || value.isAfter(best))) best = value;
        return best;
    }

    static Instant instant(Object value) {
        if (value == null) return null;
        if (value instanceof Instant instant) return instant;
        if (value instanceof OffsetDateTime offset) return offset.toInstant();
        if (value instanceof ZonedDateTime zoned) return zoned.toInstant();
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof java.util.Date date) return date.toInstant();
        return null;
    }

    private static boolean contains(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static String code(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip().toUpperCase(Locale.ROOT);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String address(String street, String postalCode, String city) {
        String line = String.join(" ", blank(postalCode), blank(city)).strip();
        String first = blank(street);
        if (first.isEmpty()) return line.isEmpty() ? null : line;
        return line.isEmpty() ? first : first + ", " + line;
    }

    private static String blank(String value) {
        return value == null ? "" : value.strip();
    }
}
