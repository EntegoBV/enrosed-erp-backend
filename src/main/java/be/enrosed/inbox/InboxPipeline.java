package be.enrosed.inbox;

import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.domain.PricedOrder;
import be.enrosed.sales.domain.SalesOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static be.enrosed.inbox.CrmDtos.Deal;
import static be.enrosed.inbox.CrmDtos.Pipeline;
import static be.enrosed.inbox.CrmDtos.Stage;

/**
 * The pipeline ("Pijplijn"): every quote on its way, by where it stands. Read every time from the ERP's quotes,
 * nothing is kept here and nothing is moved by hand: a quote changes stage when the ERP sends it, the customer looks
 * at it, asks a change or accepts it.
 *
 * Stages: REQUEST (a website request without a quote yet), DRAFT (a quote being made, of the last 45 days), SENT,
 * VIEWED, CHANGE (the customer asked a change), WON (accepted in the last 30 days). Rejected and expired quotes of
 * the last 30 days are only counted. Amounts are the documents' totals excl. VAT, priced as the ERP prices them.
 */
@ApplicationScoped
public class InboxPipeline {
    private static final Logger LOG = Logger.getLogger(InboxPipeline.class);
    private static final List<String> STAGES = List.of("REQUEST", "DRAFT", "SENT", "VIEWED", "CHANGE", "WON");
    private static final int DRAFT_DAYS = 45;
    private static final int RECENT_DAYS = 30;
    private static final int RATE_DAYS = 90;
    private static final int MAX_DEALS = 120;

    private static final String QUOTES = """
            select o.id, o.number, o.customerid, o.status, o.sentat, o.viewedat, o.decidedat, o.orderdate, o.validuntil,
                   case when coalesce(o.internalnotes, '') like '[WEBSITE_AANVRAAG]%' then 1 else 0 end,
                   (select min(e.at) from quote_event e where e.salesorderid = o.id and e.type = 'OPGEMAAKT'),
                   (select max(e.at) from quote_event e where e.salesorderid = o.id and e.type = 'VOORSTEL')
            from sales_order o
            where o.deleted_at is null and o.archived_at is null and coalesce(o.doctype, 'OFFERTE') = 'OFFERTE' and o.customerid is not null
            """;

    @Inject InboxService inbox;
    @Inject InboxDirectory directory;
    @Inject EntityManager em;
    @Inject Instance<SalesOrderService> sales;

    private record Row(long id, String number, long customerId, String stage, Instant since, LocalDate validUntil) {}

    @Transactional
    @SuppressWarnings("unchecked")
    public Pipeline pipeline() {
        String me = inbox.me();
        Instant now = Instant.now();
        Instant recent = now.minus(Duration.ofDays(RECENT_DAYS));
        Instant rateFrom = now.minus(Duration.ofDays(RATE_DAYS));
        LocalDate draftFrom = LocalDate.now(InboxService.ZONE).minusDays(DRAFT_DAYS);
        List<Row> rows = new ArrayList<>();
        int lost = 0;
        int wonInRate = 0;
        int lostInRate = 0;
        for (Object[] row : (List<Object[]>) em.createNativeQuery(QUOTES).getResultList()) {
            long id = ((Number) row[0]).longValue();
            String status = (String) row[3];
            Instant sent = InboxRelations.instant(row[4]);
            Instant viewed = InboxRelations.instant(row[5]);
            Instant decided = InboxRelations.instant(row[6]);
            LocalDate day = row[7] instanceof java.sql.Date date ? date.toLocalDate() : (LocalDate) row[7];
            LocalDate valid = row[8] instanceof java.sql.Date date ? date.toLocalDate() : (LocalDate) row[8];
            boolean request = ((Number) row[9]).intValue() == 1;
            Instant made = InboxRelations.instant(row[10]);
            Instant asked = InboxRelations.instant(row[11]);
            Instant start = made != null ? made : day == null ? now : day.atStartOfDay(InboxService.ZONE).toInstant();
            String stage;
            Instant since;
            switch (status == null ? "" : status) {
                case "CONCEPT" -> {
                    if (day != null && day.isBefore(draftFrom)) continue;
                    stage = request ? "REQUEST" : "DRAFT";
                    since = start;
                }
                case "VERZONDEN" -> { stage = "SENT"; since = sent != null ? sent : start; }
                case "BEKEKEN" -> { stage = "VIEWED"; since = viewed != null ? viewed : sent != null ? sent : start; }
                case "WIJZIGING_GEVRAAGD" -> { stage = "CHANGE"; since = asked != null ? asked : viewed != null ? viewed : start; }
                case "GEACCEPTEERD" -> {
                    Instant at = decided != null ? decided : start;
                    if (at.isAfter(rateFrom)) wonInRate++;
                    if (at.isBefore(recent)) continue;
                    stage = "WON";
                    since = at;
                }
                case "AFGEWEZEN", "VERLOPEN" -> {
                    Instant at = decided != null ? decided : sent != null ? sent : start;
                    if (at.isAfter(rateFrom)) lostInRate++;
                    if (at.isAfter(recent)) lost++;
                    continue;
                }
                default -> { continue; }
            }
            rows.add(new Row(id, (String) row[1], ((Number) row[2]).longValue(), stage, since, valid));
        }
        rows.sort(Comparator.comparing(Row::since).reversed());
        if (rows.size() > MAX_DEALS) rows = new ArrayList<>(rows.subList(0, MAX_DEALS));
        Map<Long, BigDecimal> totals = totals(rows);
        Map<Long, Long> threads = threadsOf(rows, me);

        Map<String, List<Deal>> byStage = new LinkedHashMap<>();
        for (String stage : STAGES) byStage.put(stage, new ArrayList<>());
        for (Row row : rows) {
            InboxDirectory.Party party = directory.party(InboxDirectory.CUSTOMER, row.customerId());
            if (party == null) continue;
            byStage.get(row.stage()).add(new Deal(row.id(), row.number(), new InboxDtos.Party(party.type(), party.id(), party.name()),
                    totals.get(row.id()), row.since(), (int) Math.max(0, Duration.between(row.since(), now).toDays()), row.validUntil(), threads.get(row.id())));
        }
        List<Stage> stages = new ArrayList<>();
        BigDecimal openTotal = BigDecimal.ZERO;
        int openCount = 0;
        BigDecimal wonTotal = BigDecimal.ZERO;
        int wonCount = 0;
        for (Map.Entry<String, List<Deal>> entry : byStage.entrySet()) {
            BigDecimal total = entry.getValue().stream().map(Deal::amount).filter(java.util.Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
            stages.add(new Stage(entry.getKey(), entry.getValue().size(), money(total), List.copyOf(entry.getValue())));
            if (List.of("SENT", "VIEWED", "CHANGE").contains(entry.getKey())) {
                openTotal = openTotal.add(total);
                openCount += entry.getValue().size();
            } else if ("WON".equals(entry.getKey())) {
                wonTotal = total;
                wonCount = entry.getValue().size();
            }
        }
        Integer wonPercent = wonInRate + lostInRate == 0 ? null : Math.round(100f * wonInRate / (wonInRate + lostInRate));
        return new Pipeline(stages, money(openTotal), openCount, money(wonTotal), wonCount, lost, wonPercent);
    }

    private Map<Long, BigDecimal> totals(List<Row> rows) {
        Map<Long, BigDecimal> totals = new HashMap<>();
        if (rows.isEmpty() || !sales.isResolvable()) return totals;
        SalesOrderService service = sales.get();
        /* One read of the catalogue for the whole page (2026-12-15); a document apart only when the page cannot be priced. */
        List<SalesOrder> documents = new ArrayList<>(rows.size());
        for (Row row : rows) {
            try {
                documents.add(service.get(row.id()));
            } catch (RuntimeException gone) {
                LOG.debugf("Inbox: offerte %d in de pijplijn niet gelezen", row.id());
            }
        }
        List<PricedOrder> priced = null;
        try {
            priced = service.priceAll(documents);
        } catch (RuntimeException unpriced) {
            LOG.debugf("Inbox: de pijplijn wordt per offerte geprijsd (%s)", unpriced.getClass().getSimpleName());
        }
        for (int index = 0; index < documents.size(); index++) {
            SalesOrder document = documents.get(index);
            try {
                PricedOrder one = priced != null ? priced.get(index) : service.priceAll(List.of(document)).get(0);
                BigDecimal total = one.totals().total();
                if (total != null) totals.put(document.id(), money(total));
            } catch (RuntimeException unpriced) {
                LOG.debugf("Inbox: offerte %d in de pijplijn zonder bedrag", document.id());
            }
        }
        return totals;
    }

    /** The conversation each quote was mailed in, where the ERP sent it through a mailbox the caller may see. */
    @SuppressWarnings("unchecked")
    private Map<Long, Long> threadsOf(List<Row> rows, String me) {
        Map<Long, Long> threads = new HashMap<>();
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        if (rows.isEmpty() || boxes.isEmpty()) return threads;
        for (Object[] row : (List<Object[]>) em.createQuery("select m.erpDocumentId, max(m.threadId) from InboxMessageEntity m "
                        + "where m.erpDocumentId in :documents and m.mailboxId in :boxes group by m.erpDocumentId")
                .setParameter("documents", rows.stream().map(Row::id).toList()).setParameter("boxes", boxes).getResultList()) {
            threads.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
        }
        return threads;
    }

    private static BigDecimal money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }
}
