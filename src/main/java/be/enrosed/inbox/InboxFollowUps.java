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
 * - REQUEST_OPEN: a website request that has waited a day or longer for its quote.
 * A proposal goes away by itself when the customer answers by mail, when the document moves on, when a task hangs
 * on the document, or after sixty days; "niet nodig" removes it for everyone.
 */
@ApplicationScoped
public class InboxFollowUps {
    private static final Logger LOG = Logger.getLogger(InboxFollowUps.class);
    private static final int QUIET_DAYS = 4;
    private static final int SEEN_DAYS = 3;
    private static final int REQUEST_DAYS = 1;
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
        if (candidates.isEmpty()) return List.of();

        Set<String> dismissed = new HashSet<>();
        for (InboxDismissalEntity row : InboxDismissalEntity.<InboxDismissalEntity>listAll()) dismissed.add(row.dismissalKey);
        Set<Long> withTask = new HashSet<>(em.createQuery(
                "select t.documentId from InboxTaskEntity t where t.doneAt is null and t.documentId is not null", Long.class).getResultList());
        /* The customer's newest mail to us, in any mailbox: an answer by mail is an answer. */
        Map<Long, Instant> lastMail = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createQuery("select t.partyId, max(t.lastInboundAt) from InboxThreadEntity t "
                + "where t.partyType = 'CUSTOMER' and t.lastInboundAt is not null group by t.partyId").getResultList()) {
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
        List<FollowUp> found = new ArrayList<>();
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
                    party.email()));
        }
        return found;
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
        for (Candidate candidate : candidates) {
            try {
                SalesOrder document = service.get(candidate.documentId());
                totals.put(candidate.documentId(), service.priceAll(List.of(document)).get(0).totals().totalInclVat());
            } catch (RuntimeException unpriced) {
                LOG.debugf("Inbox: voorstel bij document %d zonder bedrag", candidate.documentId());
            }
        }
        return totals;
    }
}
