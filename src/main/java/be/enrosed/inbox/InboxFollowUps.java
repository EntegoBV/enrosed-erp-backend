package be.enrosed.inbox;

import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.shared.BusinessRuleException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static be.enrosed.inbox.CrmDtos.FollowUp;

/**
 * What is worth following up although nobody wrote it down ("Voorstellen" on Opvolgen). Read every time from the
 * ERP's documents, nothing is stored but what someone waves away:
 * - QUOTE_QUIET: a quote sent four days ago or longer, not looked at, no answer;
 * - QUOTE_SEEN: a quote the customer looked at three days ago or longer, without answering;
 * - REQUEST_OPEN: a website request that has waited a day or longer for its quote;
 * - MAIL_WAITING: a conversation that has waited two days or longer for our answer;
 * - REORDER_DUE: a customer who usually orders every so many days and is clearly past that (InboxRelations.cadence),
 *   without an open quote and without mail in the last two weeks; never a sales partner.
 * A proposal goes away by itself when the customer answers by mail, when the document moves on, when a task hangs
 * on the document or the conversation, or after sixty days; "niet nodig" removes it for everyone.
 */
@ApplicationScoped
public class InboxFollowUps {
    private static final Logger LOG = Logger.getLogger(InboxFollowUps.class);
    private static final int QUIET_DAYS = 4;
    private static final int SEEN_DAYS = 3;
    private static final int REQUEST_DAYS = 1;
    private static final int WAITING_DAYS = 2;
    private static final int MAX_DAYS = 60;
    private static final int LIMIT = 30;

    private static final String CANDIDATES = """
            select o.id, o.number, o.customerid, o.status, o.sentat, o.viewedat,
                   (select min(e.at) from quote_event e where e.salesorderid = o.id and e.type = 'OPGEMAAKT'),
                   case when coalesce(o.internalnotes, '') like '[WEBSITE_AANVRAAG]%' then 1 else 0 end
            from sales_order o
            where o.deleted_at is null and o.archived_at is null and coalesce(o.doctype, 'OFFERTE') = 'OFFERTE'
              and o.customerid is not null and o.status in ('VERZONDEN', 'BEKEKEN', 'CONCEPT')
              and not exists (select 1 from quote_event k where k.salesorderid = o.id and k.type = 'KLANT_BESTELD')
            """;

    @Inject InboxService inbox;
    @Inject InboxDirectory directory;
    @Inject EntityManager em;
    @Inject Instance<SalesOrderService> sales;

    private record Candidate(long documentId, String number, long customerId, String kind, Instant since) {}

    @Transactional
    @SuppressWarnings("unchecked")
    public List<FollowUp> list() {
        String me = inbox.me();
        Instant now = Instant.now();
        List<Candidate> candidates = new ArrayList<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery(CANDIDATES).getResultList()) {
            long id = ((Number) row[0]).longValue();
            long customer = ((Number) row[2]).longValue();
            String status = (String) row[3];
            Instant sent = InboxRelations.instant(row[4]);
            Instant viewed = InboxRelations.instant(row[5]);
            Instant made = InboxRelations.instant(row[6]);
            boolean request = ((Number) row[7]).intValue() == 1;
            String kind;
            Instant since;
            int after;
            if ("VERZONDEN".equals(status) && sent != null) {
                kind = "QUOTE_QUIET";
                since = sent;
                after = QUIET_DAYS;
            } else if ("BEKEKEN".equals(status) && (viewed != null || sent != null)) {
                kind = "QUOTE_SEEN";
                since = viewed != null ? viewed : sent;
                after = SEEN_DAYS;
            } else if ("CONCEPT".equals(status) && request && made != null) {
                kind = "REQUEST_OPEN";
                since = made;
                after = REQUEST_DAYS;
            } else {
                continue;
            }
            long days = Duration.between(since, now).toDays();
            if (days < after || days > MAX_DAYS) continue;
            candidates.add(new Candidate(id, (String) row[1], customer, kind, since));
        }
        Set<String> dismissed = new HashSet<>();
        for (InboxDismissalEntity row : InboxDismissalEntity.<InboxDismissalEntity>listAll()) dismissed.add(row.dismissalKey);
        List<FollowUp> waiting = waitingMail(me, now, dismissed);
        List<FollowUp> reorders = reorders(now, dismissed);
        if (candidates.isEmpty()) {
            List<FollowUp> all = new ArrayList<>(waiting);
            all.addAll(reorders);
            return all;
        }
        Set<Long> withTask = new HashSet<>(em.createQuery(
                "select t.documentId from InboxTaskEntity t where t.doneAt is null and t.documentId is not null", Long.class).getResultList());
        /* The customer's newest mail to us, in any mailbox: an answer by mail is an answer. */
        Map<Long, Instant> lastMail = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createQuery("select t.partyId, max(t.lastInboundAt) from InboxThreadEntity t "
                + "where t.partyType = 'CUSTOMER' and t.lastInboundAt is not null and " + InboxThreadEntity.SHOWN + " group by t.partyId")
                .getResultList()) {
            lastMail.put(((Number) row[0]).longValue(), (Instant) row[1]);
        }
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();

        candidates.sort(Comparator.comparing(Candidate::since).reversed());
        List<Candidate> kept = new ArrayList<>();
        for (Candidate candidate : candidates) {
            if (kept.size() >= LIMIT) break;
            if (dismissed.contains(key(candidate)) || withTask.contains(candidate.documentId())) continue;
            Instant answered = lastMail.get(candidate.customerId());
            if (answered != null && answered.isAfter(candidate.since())) continue;
            if (directory.party(InboxDirectory.CUSTOMER, candidate.customerId()) == null) continue;
            kept.add(candidate);
        }
        Map<Long, BigDecimal> totals = totals(kept);
        List<FollowUp> found = new ArrayList<>(waiting);
        for (Candidate candidate : kept) {
            InboxDirectory.Party party = directory.party(InboxDirectory.CUSTOMER, candidate.customerId());
            InboxDirectory.Extra extra = directory.extra(party.key());
            Long threadId = null;
            if (!boxes.isEmpty()) {
                List<Long> threads = em.createQuery("select m.threadId from InboxMessageEntity m where m.erpDocumentId = :document "
                        + "and m.mailboxId in :boxes order by m.sentAt desc", Long.class).setParameter("document", candidate.documentId())
                        .setParameter("boxes", boxes).setMaxResults(1).getResultList();
                if (!threads.isEmpty()) threadId = threads.get(0);
            }
            found.add(new FollowUp(key(candidate), candidate.kind(), new InboxDtos.Party(party.type(), party.id(), party.name()),
                    candidate.documentId(), candidate.number(), (int) Duration.between(candidate.since(), now).toDays(),
                    totals.get(candidate.documentId()), threadId, extra == null ? null : extra.language(), candidate.since(),
                    party.email(), null, party.name(), null));
        }
        found.addAll(reorders);
        return found;
    }

    /** Conversations that wait on us: the newest mail is theirs and two days old or older (thirty at most), the longest wait first. */
    private List<FollowUp> waitingMail(String me, Instant now, Set<String> dismissed) {
        List<FollowUp> found = new ArrayList<>();
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        if (boxes.isEmpty()) return found;
        java.time.LocalDate today = java.time.LocalDate.now(InboxService.ZONE);
        /* A task that hangs on the conversation says someone has it in hand. */
        Set<Long> withTask = new HashSet<>(em.createQuery("select t.threadId from InboxTaskEntity t where t.doneAt is null and t.threadId is not null", Long.class)
                .getResultList());
        /* UX round 3: never a conversation moved to Trash or Spam from the chats (removedAs). */
        for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>find("mailboxId in ?1 and kind = 'CONVERSATION' and lastDirection = 'IN' and removedAs is null "
                        + "and (state = 'OPEN' or (state = 'WAITING' and followUpOn <= ?2)) and lastInboundAt < ?3 and lastInboundAt > ?4 order by lastInboundAt",
                boxes, today, now.minus(Duration.ofDays(WAITING_DAYS)), now.minus(Duration.ofDays(30))).page(0, 40).list()) {
            if (found.size() >= 10) break;
            String key = "MAIL_WAITING:" + thread.id + ":" + thread.lastInboundAt.getEpochSecond();
            if (dismissed.contains(key) || withTask.contains(thread.id)) continue;
            InboxDirectory.Party party = thread.partyId == null ? null : directory.party(thread.partyType, thread.partyId);
            found.add(new FollowUp(key, "MAIL_WAITING", party == null ? null : new InboxDtos.Party(party.type(), party.id(), party.name()), null, null,
                    (int) Duration.between(thread.lastInboundAt, now).toDays(), null, thread.id, thread.language, thread.lastInboundAt,
                    thread.counterpartEmail, null, party == null ? thread.counterpartName : party.name(), thread.subject));
        }
        return found;
    }

    /** Customers past their usual time between two invoices, without an open quote, a task about it or recent mail. */
    @SuppressWarnings("unchecked")
    private List<FollowUp> reorders(Instant now, Set<String> dismissed) {
        Map<Long, List<java.time.LocalDate>> days = new HashMap<>();
        /* A sales partner settles, it does not order: its invoices say nothing about a next order. */
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select o.customerid, o.orderdate from sales_order o join customer c on c.id = o.customerid "
                + "where o.deleted_at is null and o.doctype = 'FACTUUR' and o.status in ('UITGEREIKT', 'BETAALD') and o.orderdate is not null "
                + "and coalesce(o.partner_settlement, false) = false and coalesce(c.partner, false) = false").getResultList()) {
            java.time.LocalDate day = row[1] instanceof java.sql.Date date ? date.toLocalDate() : (java.time.LocalDate) row[1];
            days.computeIfAbsent(((Number) row[0]).longValue(), ignored -> new ArrayList<>()).add(day);
        }
        if (days.isEmpty()) return List.of();
        Set<Long> talking = new HashSet<>();
        for (Object value : em.createNativeQuery("select distinct customerid from sales_order where deleted_at is null and coalesce(doctype, 'OFFERTE') = 'OFFERTE' "
                + "and status in ('VERZONDEN', 'BEKEKEN', 'WIJZIGING_GEVRAAGD') and customerid is not null").getResultList()) {
            talking.add(((Number) value).longValue());
        }
        for (Object[] row : (List<Object[]>) em.createQuery("select t.partyId, max(t.lastMessageAt) from InboxThreadEntity t "
                + "where t.partyType = 'CUSTOMER' and " + InboxThreadEntity.SHOWN + " group by t.partyId").getResultList()) {
            if (((Instant) row[1]).isAfter(now.minus(Duration.ofDays(14)))) talking.add(((Number) row[0]).longValue());
        }
        Set<Long> withTask = new HashSet<>(em.createQuery("select t.partyId from InboxTaskEntity t where t.doneAt is null and t.partyType = 'CUSTOMER' "
                + "and t.source = 'REORDER_DUE'", Long.class).getResultList());
        java.time.LocalDate today = java.time.LocalDate.now(InboxService.ZONE);
        List<FollowUp> found = new ArrayList<>();
        for (Map.Entry<Long, List<java.time.LocalDate>> entry : days.entrySet()) {
            InboxRelations.Cadence cadence = InboxRelations.cadence(entry.getValue(), today);
            if (!cadence.due() || talking.contains(entry.getKey()) || withTask.contains(entry.getKey())) continue;
            java.time.LocalDate last = entry.getValue().stream().max(java.time.LocalDate::compareTo).orElseThrow();
            String key = "REORDER_DUE:" + entry.getKey() + ":" + last;
            InboxDirectory.Party party = directory.party(InboxDirectory.CUSTOMER, entry.getKey());
            if (party == null || dismissed.contains(key)) continue;
            InboxDirectory.Extra extra = directory.extra(party.key());
            found.add(new FollowUp(key, "REORDER_DUE", new InboxDtos.Party(party.type(), party.id(), party.name()), null, null, cadence.daysSince(), null,
                    null, extra == null ? null : extra.language(), last.atStartOfDay(InboxService.ZONE).toInstant(), party.email(), cadence.everyDays(),
                    party.name(), null));
        }
        found.sort(Comparator.comparing(FollowUp::days));
        return found.size() > 10 ? found.subList(0, 10) : found;
    }

    @Transactional
    public void dismiss(String key) {
        if (key == null || key.isBlank() || key.length() > 160) throw new BusinessRuleException("Dit voorstel bestaat niet meer.");
        String value = key.strip();
        if (InboxDismissalEntity.count("dismissalKey", value) > 0) return;
        InboxDismissalEntity row = new InboxDismissalEntity();
        row.dismissalKey = value;
        row.username = inbox.me();
        row.dismissedAt = Instant.now();
        row.persist();
    }

    /** The moment is in the key: a quote that is sent again, or looked at later, may be proposed again. */
    private static String key(Candidate candidate) {
        return candidate.kind() + ":" + candidate.documentId() + ":" + candidate.since().getEpochSecond();
    }

    private Map<Long, BigDecimal> totals(List<Candidate> candidates) {
        Map<Long, BigDecimal> totals = new HashMap<>();
        if (candidates.isEmpty() || !sales.isResolvable()) return totals;
        SalesOrderService service = sales.get();
        /* The documents in one read and priced as one page (2026-12-18), as the Pijplijn does; a document apart only when
           the page cannot be priced. One removed meanwhile has no amount. */
        List<SalesOrder> documents = service.getAll(candidates.stream().map(Candidate::documentId).distinct().toList());
        List<be.enrosed.sales.domain.PricedOrder> priced = null;
        try {
            priced = service.priceAll(documents);
        } catch (RuntimeException together) {
            LOG.debugf("Inbox: de voorstellen worden per document geprijsd (%s)", together.getClass().getSimpleName());
        }
        for (int index = 0; index < documents.size(); index++) {
            SalesOrder document = documents.get(index);
            try {
                /* Excl. VAT, like the Pijplijn and a card's open quotes: one quote reads the same on every CRM screen. */
                totals.put(document.id(), (priced != null ? priced.get(index) : service.priceAll(List.of(document)).get(0)).totals().total());
            } catch (RuntimeException unpriced) {
                LOG.debugf("Inbox: voorstel bij document %d zonder bedrag", document.id());
            }
        }
        return totals;
    }
}
