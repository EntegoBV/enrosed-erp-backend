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

import static be.enrosed.inbox.CrmDtos.Bought;
import static be.enrosed.inbox.CrmDtos.Buying;
import static be.enrosed.inbox.CrmDtos.Figures;
import static be.enrosed.inbox.CrmDtos.Person;
import static be.enrosed.inbox.CrmDtos.RelationFile;
import static be.enrosed.inbox.CrmDtos.TagCount;
import static be.enrosed.inbox.CrmDtos.WebLogin;
import static be.enrosed.inbox.CrmDtos.Relation;
import static be.enrosed.inbox.CrmDtos.RelationCard;
import static be.enrosed.inbox.CrmDtos.RelationPage;
import static be.enrosed.inbox.CrmDtos.Timeline;
import static be.enrosed.inbox.CrmDtos.TimelineItem;
import static be.enrosed.inbox.CrmDtos.Touch;

/**
 * The relations of the CRM: every customer, supplier, prospect and contact the ERP knows, with what the mail app
 * knows about them (conversations, notes, tasks) and what the ERP did with them (documents). Emre, 2026-12-07: "het
 * moet echt een CRM systeem worden".
 *
 * Nothing about a party is copied or changed here: names, status and addresses are read from the ERP's own tables
 * (InboxDirectory), a customer's money is priced by the sales service as its documents are, and the status is
 * changed where it always was (the customer's sheet). The CRM's own data are the notes and the tasks.
 *
 * A contact (the accountant, a carrier: be.enrosed.contact) is a relation like the others, with less to tell: its
 * role stands where the others have their place, and it has no status, no documents and no money.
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
    /** The export reads the whole selection in one go. */
    private static final int MAX_EXPORT = 5_000;
    private static final int MAX_TAGS = 12;
    private static final Set<QuoteStatus> WAITING_ON_CUSTOMER = Set.of(QuoteStatus.VERZONDEN, QuoteStatus.BEKEKEN,
            QuoteStatus.WIJZIGING_GEVRAAGD);
    private static final List<String> TYPES = List.of(InboxDirectory.CUSTOMER, InboxDirectory.PROSPECT, InboxDirectory.SUPPLIER,
            InboxDirectory.CONTACT);

    @Inject InboxService inbox;
    @Inject InboxDirectory directory;
    @Inject InboxMoments moments;
    @Inject InboxTasks tasks;
    @Inject InboxNotes notes;
    @Inject AdminIdentityProvider names;
    @Inject EntityManager em;
    /* Round 9 (be-legs): the conversion files the customer's conversations that were filed per correspondent again. */
    @Inject ThreadStore store;
    @Inject Instance<SalesOrderService> sales;

    private record Mail(int threads, int open, Instant last) {}

    private record Work(int open, LocalDate next) {}

    private record Documents(int count, int openQuotes, Instant lastSent) {}

    /* ---------------------------------------------------------------- list */

    /**
     * type: CUSTOMER, PROSPECT, SUPPLIER, CONTACT or ALL. segment: ALL, ACTIVE (anything happened), OPEN (a
     * conversation waits on us), FOLLOWUP (an open task), QUIET (gone quiet) or NEW. sort: RECENT (last contact
     * first) or NAME. The counts are per type for the shown search and selection, whatever the type asked.
     */
    @Transactional
    public RelationPage list(String type, String segment, String q, String sort, Integer limit, String cursor) {
        return list(type, segment, q, sort, limit, cursor, null);
    }

    /** tag: only the relations that carry this label (any case). */
    @Transactional
    public RelationPage list(String type, String segment, String q, String sort, Integer limit, String cursor, String tag) {
        int size = limit == null ? PAGE : limit;
        if (size < 1 || size > MAX_PAGE) throw new BadRequestException("Het aantal per pagina moet tussen 1 en 100 liggen.");
        return select(type, segment, q, sort, size, cursor, tag);
    }

    private RelationPage select(String type, String segment, String q, String sort, int size, String cursor, String tag) {
        String me = inbox.me();
        Set<InboxDirectory.PartyKey> tagged = tag == null || tag.isBlank() ? null : taggedWith(tag);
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
            /* A prospect that became a customer is that customer now (the ERP's own status, also set by "Klant maken"):
               listing it again as a prospect would show one company twice. */
            if (InboxDirectory.PROSPECT.equals(party.type()) && extra != null && "CUSTOMER".equals(extra.status())) continue;
            if (tagged != null && !tagged.contains(party.key())) continue;
            /* The name, the person, the place (a contact's role), the telephone, or any address the party is known by. */
            if (!needle.isEmpty() && !contains(party.name(), needle) && !contains(party.contact(), needle)
                    && !contains(party.meta(), needle) && !contains(extra == null ? null : extra.phone(), needle)
                    && directory.addressesOf(party.key()).stream().noneMatch(address -> address.contains(needle))) continue;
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
                        + "and t.kind = 'CONVERSATION' and " + InboxThreadEntity.SHOWN + " group by t.partyType, t.partyId")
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
        String status = extra == null ? null : extra.status();
        String vat = null;
        String address = null;
        String remarks = null;
        if (InboxDirectory.CUSTOMER.equals(type)) {
            /* Read from the customer itself, not from the address book's minute-old copy: a status changed on this
               card shows at once. */
            for (Object[] row : (List<Object[]>) em.createNativeQuery(
                    "select email, vatnumber, address, postalcode, city, notes, crm_status, phone, contact from customer where id = :id")
                    .setParameter("id", id).getResultList()) {
                emails.addAll(InboxDirectory.addresses((String) row[0]));
                vat = blankToNull((String) row[1]);
                address = address((String) row[2], (String) row[3], (String) row[4]);
                remarks = blankToNull((String) row[5]);
                status = blankToNull((String) row[6]);
                phone = blankToNull((String) row[7]);
                contact = (String) row[8];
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
        } else if (InboxDirectory.CONTACT.equals(type)) {
            /* A contact has no status, no documents and no money: who it is, how to reach it and the note kept on it. */
            for (Object[] row : (List<Object[]>) em.createNativeQuery(
                    "select email, phone, person, notes from business_contact where id = :id").setParameter("id", id).getResultList()) {
                emails.addAll(InboxDirectory.addresses((String) row[0]));
                phone = blankToNull((String) row[1]);
                contact = (String) row[2];
                remarks = blankToNull(text(row[3]));
            }
        } else {
            for (Object[] row : (List<Object[]>) em.createNativeQuery(
                    "select email, notes from prospect where id = :id").setParameter("id", id).getResultList()) {
                emails.addAll(InboxDirectory.addresses((String) row[0]));
                remarks = blankToNull(text(row[1]));
            }
        }
        for (InboxContactEntity remembered : InboxContactEntity.<InboxContactEntity>list("partyType = ?1 and partyId = ?2", type, id)) {
            if (remembered.email != null && !remembered.email.startsWith("@")) emails.add(remembered.email);
        }

        int threads = 0;
        int open = 0;
        Instant lastIn = null;
        Instant lastOut = null;
        List<Person> people = new ArrayList<>();
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        if (!boxes.isEmpty()) {
            /* Who wrote to us in this relation's conversations: the contact persons, collected from the mail itself. */
            for (Object[] row : (List<Object[]>) em.createQuery("select m.fromEmail, max(m.fromName), max(m.sentAt), count(m) "
                            + "from InboxMessageEntity m where m.direction = 'IN' and m.automated = false and m.threadId in "
                            + "(select t.id from InboxThreadEntity t where t.mailboxId in :ids and t.partyType = :type and t.partyId = :id"
                            + " and " + InboxThreadEntity.SHOWN + ") "
                            + "group by m.fromEmail order by max(m.sentAt) desc")
                    .setParameter("ids", boxes).setParameter("type", type).setParameter("id", id).setMaxResults(8).getResultList()) {
                String sender = (String) row[0];
                String name = row[1] == null || ((String) row[1]).isBlank() ? null : ((String) row[1]).strip();
                people.add(new Person(name, sender, (Instant) row[2], ((Number) row[3]).intValue()));
                if (sender != null && !sender.isBlank()) emails.add(sender.toLowerCase(Locale.ROOT));
            }
            LocalDate today = LocalDate.now(InboxService.ZONE);
            Object[] row = (Object[]) em.createQuery("select count(t), "
                            + "sum(case when t.state = 'OPEN' or (t.state = 'WAITING' and t.followUpOn <= :today) then 1 else 0 end), "
                            + "max(t.lastInboundAt), max(t.lastOutboundAt) from InboxThreadEntity t where t.mailboxId in :ids "
                            + "and t.partyType = :type and t.partyId = :id and t.kind = 'CONVERSATION' and " + InboxThreadEntity.SHOWN)
                    .setParameter("ids", boxes).setParameter("today", today).setParameter("type", type).setParameter("id", id)
                    .getSingleResult();
            threads = ((Number) row[0]).intValue();
            open = row[1] == null ? 0 : ((Number) row[1]).intValue();
            lastIn = (Instant) row[2];
            lastOut = (Instant) row[3];
        }
        Money money = null;
        WebLogin webLogin = null;
        if (InboxDirectory.CUSTOMER.equals(type)) {
            try {
                money = money(id);
            } catch (RuntimeException failure) {
                /* The card is worth showing without its money; the log says why it is missing. */
                LOG.warnf("Inbox: de cijfers van klant %d konden niet berekend worden (%s)", id, failure.getClass().getSimpleName());
            }
            for (Object[] row : (List<Object[]>) em.createNativeQuery("select status, last_login_at, email from customer_account "
                    + "where customer_id = :id order by case when last_login_at is null then 1 else 0 end, last_login_at desc")
                    .setParameter("id", id).setMaxResults(1).getResultList()) {
                webLogin = new WebLogin((String) row[0], instant(row[1]), (String) row[2]);
            }
        }
        return new RelationCard(type, id, party.name(), party.meta(), status,
                extra == null ? null : extra.since(), extra == null ? null : extra.language(), blankToNull(contact),
                List.copyOf(emails), phone, website, vat, address, extra == null ? null : extra.countryCode(), remarks,
                money == null ? null : money.figures(), threads, open, lastIn, lastOut, touches(type, id, Instant.MAX),
                tasks.openOfParty(type, id, me), List.copyOf(people), webLogin, money == null ? null : money.buying(), tagsOf(type, id),
                InboxDirectory.SUPPLIER.equals(type) ? openPurchases(id) : List.of());
    }

    /**
     * Apps round (2026-12-18): a supplier's open purchase orders (ordered or on the way), the next arrival first, at most
     * five; no amounts. The nickname is shown on his own card (it is never sent to Claude, see InboxErpBrief).
     */
    @SuppressWarnings("unchecked")
    private List<CrmDtos.OpenPurchase> openPurchases(long supplierId) {
        List<CrmDtos.OpenPurchase> found = new ArrayList<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select id, number, alias, status, expectedarrival from purchase_order"
                        + " where supplierid = :id and deleted_at is null and archived_at is null and status in ('BESTELD', 'ONDERWEG')"
                        + " order by expectedarrival asc nulls last, id desc")
                .setParameter("id", supplierId).setMaxResults(5).getResultList()) {
            String number = (String) row[1];
            String alias = blankToNull((String) row[2]);
            found.add(new CrmDtos.OpenPurchase(((Number) row[0]).longValue(), number, alias != null ? alias : number,
                    (String) row[3], MailBills.date(row[4])));
        }
        return List.copyOf(found);
    }

    /* ---------------------------------------------------------------- files */

    /** The files that came or went with a relation's mail, newest first; pictures drawn inside a text are left out. */
    @Transactional
    @SuppressWarnings("unchecked")
    public List<RelationFile> files(String typeText, long id) {
        String me = inbox.me();
        String type = InboxService.partyType(typeText);
        if (directory.party(type, id) == null) throw new NotFoundException("Relatie", id);
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        List<RelationFile> files = new ArrayList<>();
        if (boxes.isEmpty()) return files;
        for (Object[] row : (List<Object[]>) em.createQuery("select a.id, a.fileName, a.mimeType, a.sizeBytes, m.sentAt, m.direction, t.id, t.subject "
                        + "from InboxAttachmentEntity a, InboxMessageEntity m, InboxThreadEntity t where a.messageId = m.id and m.threadId = t.id "
                        + "and a.inlinePart = false and t.mailboxId in :ids and t.partyType = :type and t.partyId = :id and "
                        + InboxThreadEntity.SHOWN + " order by m.sentAt desc, a.id desc")
                .setParameter("ids", boxes).setParameter("type", type).setParameter("id", id).setMaxResults(80).getResultList()) {
            files.add(new RelationFile(((Number) row[0]).longValue(), (String) row[1], (String) row[2], ((Number) row[3]).longValue(),
                    (Instant) row[4], (String) row[5], ((Number) row[6]).longValue(), (String) row[7]));
        }
        return files;
    }

    /* ----------------------------------------------------------------- tags */

    private List<String> tagsOf(String type, long id) {
        return InboxTagEntity.<InboxTagEntity>list("partyType = ?1 and partyId = ?2 order by tag", type, id).stream().map(row -> row.tag).toList();
    }

    private Set<InboxDirectory.PartyKey> taggedWith(String tag) {
        Set<InboxDirectory.PartyKey> keys = new java.util.HashSet<>();
        for (InboxTagEntity row : InboxTagEntity.<InboxTagEntity>list("lower(tag) = ?1", tag.strip().toLowerCase(Locale.ROOT))) {
            keys.add(new InboxDirectory.PartyKey(row.partyType, row.partyId));
        }
        return keys;
    }

    /** Every label in use with how many relations carry it, the most used first. */
    @Transactional
    @SuppressWarnings("unchecked")
    public List<TagCount> tags() {
        List<TagCount> found = new ArrayList<>();
        for (Object[] row : (List<Object[]>) em.createQuery("select t.tag, count(t) from InboxTagEntity t group by t.tag order by count(t) desc, t.tag").getResultList()) {
            found.add(new TagCount((String) row[0], ((Number) row[1]).intValue()));
        }
        return found;
    }

    /** Replaces a relation's labels by the given ones (trimmed, at most forty characters, twelve in all, no doubles in any case). */
    @Transactional
    public List<String> setTags(String typeText, long id, List<String> wanted) {
        String me = inbox.me();
        String type = InboxService.partyType(typeText);
        if (directory.party(type, id) == null) throw new NotFoundException("Relatie", id);
        Map<String, String> clean = new LinkedHashMap<>();
        for (String raw : wanted == null ? List.<String>of() : wanted) {
            String tag = raw == null ? "" : ThreadStore.oneLine(ThreadStore.safe(raw));
            if (tag.isEmpty()) continue;
            if (tag.length() > 40) throw new be.enrosed.shared.BusinessRuleException("Een label mag hoogstens 40 tekens lang zijn.");
            clean.putIfAbsent(tag.toLowerCase(Locale.ROOT), tag);
        }
        if (clean.size() > MAX_TAGS) throw new be.enrosed.shared.BusinessRuleException("Een relatie kan hoogstens 12 labels dragen.");
        /* A label that exists elsewhere keeps the spelling it has there: "vip" joins "VIP". */
        Map<String, String> spelling = new HashMap<>();
        for (TagCount known : tags()) spelling.putIfAbsent(known.tag().toLowerCase(Locale.ROOT), known.tag());
        Map<String, InboxTagEntity> existing = new HashMap<>();
        for (InboxTagEntity row : InboxTagEntity.<InboxTagEntity>list("partyType = ?1 and partyId = ?2", type, id)) existing.put(row.tag.toLowerCase(Locale.ROOT), row);
        for (Map.Entry<String, InboxTagEntity> entry : existing.entrySet()) if (!clean.containsKey(entry.getKey())) entry.getValue().delete();
        for (Map.Entry<String, String> entry : clean.entrySet()) {
            if (existing.containsKey(entry.getKey())) continue;
            InboxTagEntity row = new InboxTagEntity();
            row.partyType = type;
            row.partyId = id;
            row.tag = spelling.getOrDefault(entry.getKey(), entry.getValue());
            row.createdBy = me;
            row.createdAt = Instant.now();
            row.persist();
        }
        InboxTagEntity.flush();
        return tagsOf(type, id);
    }

    /* --------------------------------------------------------------- export */

    /**
     * The shown selection as a file for a spreadsheet: semicolons and a byte order mark, as Excel in Belgium reads it.
     * A cell that starts like a formula gets an apostrophe in front, so opening the file runs nothing. A contact's
     * role has the last column to itself: it is no place.
     */
    @Transactional
    public String csv(String type, String segment, String q, String tag) {
        RelationPage page = select(type, segment, q, "NAME", MAX_EXPORT, null, tag);
        StringBuilder out = new StringBuilder("\uFEFF");
        out.append("Soort;Naam;E-mail;Telefoon;Plaats;Status;Laatste contact;Open gesprekken;Open taken;Documenten;Open offertes;Rol\r\n");
        for (Relation row : page.items()) {
            boolean contact = InboxDirectory.CONTACT.equals(row.type());
            out.append(cell(kindWord(row.type()))).append(';').append(cell(row.name())).append(';').append(cell(row.email())).append(';').append(cell(row.phone())).append(';')
                    .append(cell(contact ? null : row.meta())).append(';').append(cell(row.status())).append(';')
                    .append(row.lastContactAt() == null ? "" : row.lastContactAt().atZone(InboxService.ZONE).toLocalDate().toString()).append(';')
                    .append(row.openThreads()).append(';').append(row.openTasks()).append(';').append(row.documents()).append(';').append(row.openQuotes()).append(';')
                    .append(cell(contact ? row.meta() : null)).append("\r\n");
        }
        return out.toString();
    }

    /** A relation's kind in a word, as the screens say it. */
    private static String kindWord(String type) {
        return switch (type) {
            case InboxDirectory.CUSTOMER -> "Klant";
            case InboxDirectory.SUPPLIER -> "Leverancier";
            case InboxDirectory.CONTACT -> "Contact";
            default -> "Prospect";
        };
    }

    private static String cell(String value) {
        if (value == null || value.isBlank()) return "";
        String text = value.strip().replace("\r", " ").replace("\n", " ");
        if ("=+-@".indexOf(text.charAt(0)) >= 0) text = "'" + text;
        return text.contains(";") || text.contains("\"") ? "\"" + text.replace("\"", "\"\"") + "\"" : text;
    }

    /* ----------------------------------------------- a prospect becomes a customer */

    /**
     * The prospect was made a customer in the ERP: what the CRM kept on the prospect (conversations, notes, tasks,
     * remembered addresses, labels) moves to that customer, and the prospect is marked as a customer.
     */
    @Transactional
    public RelationCard convert(long prospectId, Long customerId) {
        inbox.me();
        if (customerId == null || directory.party(InboxDirectory.CUSTOMER, customerId) == null) {
            directory.invalidate();
            if (customerId == null || directory.party(InboxDirectory.CUSTOMER, customerId) == null) {
                throw new be.enrosed.shared.BusinessRuleException("Deze klant bestaat niet.");
            }
        }
        if (directory.party(InboxDirectory.PROSPECT, prospectId) == null) throw new NotFoundException("Prospect", prospectId);
        Instant now = Instant.now();
        em.createQuery("update InboxThreadEntity t set t.partyType = 'CUSTOMER', t.partyId = :customer, t.linkSource = 'MANUAL', t.updatedAt = :now "
                + "where t.partyType = 'PROSPECT' and t.partyId = :prospect").setParameter("customer", customerId).setParameter("now", now)
                .setParameter("prospect", prospectId).executeUpdate();
        em.createQuery("update InboxNoteEntity n set n.partyType = 'CUSTOMER', n.partyId = :customer where n.partyType = 'PROSPECT' and n.partyId = :prospect")
                .setParameter("customer", customerId).setParameter("prospect", prospectId).executeUpdate();
        em.createQuery("update InboxTaskEntity t set t.partyType = 'CUSTOMER', t.partyId = :customer, t.updatedAt = :now "
                + "where t.partyType = 'PROSPECT' and t.partyId = :prospect").setParameter("customer", customerId).setParameter("now", now)
                .setParameter("prospect", prospectId).executeUpdate();
        em.createQuery("update InboxContactEntity c set c.partyType = 'CUSTOMER', c.partyId = :customer where c.partyType = 'PROSPECT' and c.partyId = :prospect")
                .setParameter("customer", customerId).setParameter("prospect", prospectId).executeUpdate();
        List<String> labels = new ArrayList<>(tagsOf(InboxDirectory.CUSTOMER, customerId));
        labels.addAll(tagsOf(InboxDirectory.PROSPECT, prospectId));
        InboxTagEntity.delete("partyType = ?1 and partyId = ?2", InboxDirectory.PROSPECT, prospectId);
        em.clear();
        setTags(InboxDirectory.CUSTOMER, customerId, labels);
        em.createNativeQuery("update prospect set status = 'CUSTOMER', updated_at = :now where id = :id").setParameter("now", now)
                .setParameter("id", prospectId).executeUpdate();
        directory.invalidate();
        /* Round 9 (be-legs, 9.1 L3): with filing per correspondent on, a Gmail conversation filed so whose prospect
           part is the customer's now is filed again (its parts that now stand in the customer's chat become one). */
        if (store.legsOn()) {
            for (Object[] conversation : em.createQuery("select distinct t.mailboxId, t.remoteId from InboxThreadEntity t"
                    + " where t.partyType = 'CUSTOMER' and t.partyId = :customer and t.leg is not null", Object[].class)
                    .setParameter("customer", customerId).getResultList()) {
                store.refile((Long) conversation[0], (String) conversation[1]);
            }
        }
        return card(InboxDirectory.CUSTOMER, customerId);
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

    private record Money(Figures figures, Buying buying) {}

    /**
     * The usual number of days between two invoices (the middle one of the gaps, from three invoice days on), how long
     * ago the newest was, and whether that is clearly longer than usual without being so long that the customer simply
     * stopped: a signal to call, not a verdict.
     */
    record Cadence(Integer everyDays, Integer daysSince, boolean due) {}

    static Cadence cadence(List<LocalDate> invoiceDays, LocalDate today) {
        List<LocalDate> days = invoiceDays.stream().filter(java.util.Objects::nonNull).distinct().sorted().toList();
        if (days.isEmpty()) return new Cadence(null, null, false);
        int since = (int) java.time.temporal.ChronoUnit.DAYS.between(days.get(days.size() - 1), today);
        if (days.size() < 3) return new Cadence(null, since, false);
        List<Integer> gaps = new ArrayList<>();
        for (int index = 1; index < days.size(); index++) gaps.add((int) java.time.temporal.ChronoUnit.DAYS.between(days.get(index - 1), days.get(index)));
        gaps.sort(Integer::compareTo);
        int every = gaps.get(gaps.size() / 2);
        boolean due = every >= 7 && since > Math.max(every * 3 / 2, every + 14) && since <= every * 6;
        return new Cadence(every, since, due);
    }

    /** A customer's money and buying, priced as its documents are. */
    @SuppressWarnings("unchecked")
    Money money(long customerId) {
        if (!sales.isResolvable()) return null;
        SalesOrderService service = sales.get();
        List<Long> ids = ((List<Object>) em.createNativeQuery(
                "select id from sales_order where customerid = :id and deleted_at is null order by id desc")
                .setParameter("id", customerId).setMaxResults(MAX_DOCUMENTS).getResultList()).stream()
                .map(value -> ((Number) value).longValue()).toList();
        /* In one read (2026-12-18); one removed between the two reads is left out. */
        List<SalesOrder> documents = new ArrayList<>(service.getAll(ids));
        if (documents.isEmpty()) {
            return new Money(new Figures(0, money(BigDecimal.ZERO), money(BigDecimal.ZERO), 0, money(BigDecimal.ZERO), 0, null, null, null,
                    0, money(BigDecimal.ZERO)),
                    new Buying(0, null, null, null, false, List.of()));
        }
        Map<Long, PricedOrder> pricedById = new HashMap<>();
        try {
            List<PricedOrder> priced = service.priceAll(documents);
            for (int index = 0; index < documents.size(); index++) pricedById.put(documents.get(index).id(), priced.get(index));
        } catch (RuntimeException together) {
            /* One document that cannot be priced should not take the others with it. */
            for (SalesOrder document : documents) {
                try {
                    pricedById.put(document.id(), service.priceAll(List.of(document)).get(0));
                } catch (RuntimeException alone) {
                    LOG.debugf("Inbox: document %d kon niet geprijsd worden", document.id());
                }
            }
        }
        List<LocalDate> invoiceDays = new ArrayList<>();
        Map<String, Integer> bought = new HashMap<>();
        Map<Long, BigDecimal> paid = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select sales_order_id, sum(amount_eur) from sales_payment "
                + "where voided_at is null and sales_order_id in (:ids) group by sales_order_id").setParameter("ids", ids).getResultList()) {
            paid.put(((Number) row[0]).longValue(), row[1] == null ? BigDecimal.ZERO : new BigDecimal(row[1].toString()));
        }
        /* What each issued credit note still holds against its invoice: it takes the invoice back also before it is set off
           (a part set off or paid back is already in the payments). The customer's own credit notes are among the documents. */
        Map<Long, BigDecimal> credit = new HashMap<>();
        for (SalesOrder note : documents) {
            if (!note.isCreditNote() || note.creditedInvoiceId() == null || !PartnerFinancingService.issued(note)) continue;
            PricedOrder pricedNote = pricedById.get(note.id());
            if (pricedNote == null || pricedNote.totals() == null || pricedNote.totals().totalInclVat() == null) continue;
            BigDecimal held = pricedNote.totals().totalInclVat().abs().add(paid.getOrDefault(note.id(), BigDecimal.ZERO));
            if (held.signum() > 0) credit.merge(note.creditedInvoiceId(), held, BigDecimal::add);
        }
        LocalDate yearAgo = LocalDate.now(InboxService.ZONE).minusYears(1);
        int openQuotes = 0;
        BigDecimal openQuotesTotal = BigDecimal.ZERO;
        BigDecimal invoiced = BigDecimal.ZERO;
        int unpaid = 0;
        BigDecimal unpaidTotal = BigDecimal.ZERO;
        int overdue = 0;
        BigDecimal overdueTotal = BigDecimal.ZERO;
        LocalDate today = LocalDate.now(InboxService.ZONE);
        SalesOrder newest = null;
        for (SalesOrder document : documents) {
            PricedOrder priced = pricedById.get(document.id());
            PricedOrder.Totals sum = priced == null ? null : priced.totals();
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
            invoiceDays.add(document.orderDate());
            if (thisYear && priced.lines() != null) {
                for (PricedOrder.Line line : priced.lines()) {
                    if (line.quantity() > 0 && line.description() != null && !line.description().isBlank()) bought.merge(line.description().strip(), line.quantity(), Integer::sum);
                }
            }
            if (document.status() != QuoteStatus.BETAALD && sum.totalInclVat() != null) {
                BigDecimal open = sum.totalInclVat().subtract(paid.getOrDefault(document.id(), BigDecimal.ZERO))
                        .subtract(credit.getOrDefault(document.id(), BigDecimal.ZERO));
                if (open.compareTo(new BigDecimal("0.005")) > 0) {
                    unpaid++;
                    unpaidTotal = unpaidTotal.add(open);
                    if (document.invoiceDueDate() != null && document.invoiceDueDate().isBefore(today)) {
                        overdue++;
                        overdueTotal = overdueTotal.add(open);
                    }
                }
            }
        }
        Cadence cadence = cadence(invoiceDays, today);
        /* A sales partner settles, it does not order: no "time to call" on its card (the rule of InboxFollowUps.reorders). */
        boolean partner = !em.createNativeQuery("select 1 from customer where id = :id and partner is true").setParameter("id", customerId).getResultList().isEmpty();
        List<Bought> top = bought.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(3).map(entry -> new Bought(entry.getKey(), entry.getValue())).toList();
        LocalDate lastInvoice = invoiceDays.stream().filter(java.util.Objects::nonNull).max(LocalDate::compareTo).orElse(null);
        return new Money(new Figures(openQuotes, money(openQuotesTotal), money(invoiced), unpaid, money(unpaidTotal), documents.size(),
                newest == null ? null : newest.orderDate(), newest == null ? null : newest.number(), newest == null ? null : newest.id(),
                overdue, money(overdueTotal)),
                new Buying((int) invoiceDays.stream().filter(java.util.Objects::nonNull).count(), lastInvoice, cadence.everyDays(), cadence.daysSince(), cadence.due() && !partner, top));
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
                    /* UX round 3: a conversation moved to Trash or Spam from the chats is left out (its notes stay). */
                    "mailboxId in ?1 and partyType = ?2 and partyId = ?3 and lastMessageAt < ?4 and removedAs is null"
                            + " order by lastMessageAt desc, id desc",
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

    /** A column of type text as either database hands it over: PostgreSQL gives the words, H2 a Clob around them. */
    private static String text(Object value) {
        if (value == null || value instanceof String) return (String) value;
        if (value instanceof java.sql.Clob clob) {
            try {
                return clob.getSubString(1, (int) Math.min(Integer.MAX_VALUE, clob.length()));
            } catch (java.sql.SQLException unreadable) {
                return null;
            }
        }
        return String.valueOf(value);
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
