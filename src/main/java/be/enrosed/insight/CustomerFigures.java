package be.enrosed.insight;

import be.enrosed.sales.adapter.out.persistence.SalesEntities;
import be.enrosed.sales.application.IncomingPaymentService;
import be.enrosed.sales.application.PartnerFinancingService;
import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.application.port.out.SalesRepositories;
import be.enrosed.sales.domain.DocumentSign;
import be.enrosed.sales.domain.DocumentType;
import be.enrosed.sales.domain.PricedOrder;
import be.enrosed.sales.domain.QuoteStatus;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.sales.domain.SalesPurpose;
import be.enrosed.shared.Money;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.math.BigDecimal;
import java.math.MathContext;
import java.text.Collator;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static java.math.BigDecimal.ZERO;

/** The staff customer's figures, using the document and date rules of Analyses. No amounts come from an AI. */
@ApplicationScoped
public class CustomerFigures {
    @Inject EntityManager em;
    @Inject SalesRepositories.Orders orders;
    @Inject SalesOrderService pricing;
    @Inject PartnerFinancingService accounting;
    @Inject IncomingPaymentService incoming;

    public record Snapshot(Figures figures, List<Recent> recent, List<Reminder> reminders) {}
    public record Reminder(long id, String number, BigDecimal open, int daysLate) {}
    public record Glance(long customerId, BigDecimal open, boolean overdue, LocalDate lastOrder) {}
    public record Figures(LocalDate today, LocalDate yearAgo, int year, int documents, LocalDate lastOrder,
                          Integer daysSinceLastOrder, int ordersLast12Months, Integer rhythmDays,
                          BigDecimal invoicedThisYear, BigDecimal invoicedSamePeriodLastYear,
                          BigDecimal openInclVat, BigDecimal overdueInclVat, Integer avgDaysToPay,
                          List<Top> top, int openQuotes, BigDecimal openQuotesExclVat) {}
    public record Top(String name, String sku, BigDecimal revenueExclVat) {}
    public record Recent(long id, String number, String docType, String status, LocalDate orderDate,
                         BigDecimal totalInclVat, BigDecimal openInclVat, boolean overdue) {}

    /** A quote that is already an invoice must not count as another order. The invoice may have changed buyer. */
    private Set<Long> invoiced(List<SalesOrder> documents) {
        List<Long> accepted = documents.stream().filter(order -> !order.isClaimDocument()
                        && order.status() == QuoteStatus.GEACCEPTEERD && order.purpose() == SalesPurpose.STANDARD)
                .map(SalesOrder::id).toList();
        if (accepted.isEmpty()) return Set.of();
        String type = em.getMetamodel().entity(SalesEntities.SalesOrderEntity.class).getName();
        return new HashSet<>(em.createQuery("select distinct s.sourceQuoteId from " + type
                        + " s where s.sourceQuoteId in :ids and s.docType = :type and s.status <> :cancelled", Long.class)
                .setParameter("ids", accepted).setParameter("type", DocumentType.FACTUUR)
                .setParameter("cancelled", QuoteStatus.GEANNULEERD).getResultList());
    }

    private Set<Long> advances(List<Long> ids) {
        if (ids.isEmpty()) return Set.of();
        return new HashSet<>(em.createQuery("select a.salesOrderId from SalesAdvanceBillingEntity a"
                        + " where a.stage = 'ADVANCE' and a.salesOrderId in :ids", Long.class)
                .setParameter("ids", ids).getResultList());
    }

    /** The phone's directory uses three values, not every invoice, quote, line and attachment. */
    List<Glance> glances(LocalDate today) {
        String entity = em.getMetamodel().entity(SalesEntities.SalesOrderEntity.class).getName();
        var headers = em.createQuery("select o.id, o.customerId, o.orderDate, o.decidedAt, o.docType, o.purpose,"
                        + " o.partnerPurchaseOrderId, o.sourceQuoteId, o.status from " + entity + " o"
                        + " where o.customerId is not null and (o.docType = :invoice or o.status = :accepted)", Object[].class)
                .setParameter("invoice", DocumentType.FACTUUR).setParameter("accepted", QuoteStatus.GEACCEPTEERD)
                .getResultList();
        List<Long> invoiceIds = new ArrayList<>();
        Set<Long> billed = new HashSet<>();
        for (Object[] h : headers) {
            if (h[4] != DocumentType.FACTUUR) continue;
            var state = (QuoteStatus) h[8];
            if (state != QuoteStatus.GEANNULEERD && h[7] != null) billed.add((Long) h[7]);
            if (state != QuoteStatus.CONCEPT && state != QuoteStatus.AFGEWEZEN
                    && state != QuoteStatus.GEANNULEERD && state != QuoteStatus.VERLOPEN) invoiceIds.add((Long) h[0]);
        }
        Set<Long> advanceIds = advances(invoiceIds);
        Set<Long> issued = Set.copyOf(invoiceIds);
        Map<Long, LocalDate> dates = new HashMap<>();
        for (Object[] h : headers) {
            if (h[5] == null ? h[6] != null : h[5] != SalesPurpose.STANDARD) continue;
            LocalDate day = (LocalDate) h[2];
            if (h[4] == DocumentType.FACTUUR) {
                if (!issued.contains(h[0]) || advanceIds.contains(h[0])) continue;
            } else {
                if (billed.contains(h[0]) || h[4] == DocumentType.CREDITNOTA) continue;
                if (h[3] instanceof java.time.Instant decision) day = decision.atOffset(ZoneOffset.UTC).toLocalDate();
            }
            if (day != null && !day.isAfter(today)) dates.merge((Long) h[1], day, (a, b) -> a.isAfter(b) ? a : b);
        }
        Map<Long, BigDecimal> totals = new HashMap<>();
        Set<Long> overdue = new HashSet<>();
        if (!invoiceIds.isEmpty()) {
            var rows = orders.findAllById(invoiceIds);
            var priced = pricing.priceForInsight(rows);
            var receipts = incoming.receiptsOf(invoiceIds);
            for (int i = 0; i < rows.size(); i++) {
                SalesOrder row = rows.get(i);
                if (row.customerId() == null || !PartnerFinancingService.issued(row)) continue;
                var remaining = incoming.summary(row, priced.get(i), receipts.getOrDefault(row.id(), List.of())).remainingEur();
                if (remaining.signum() <= 0) continue;
                totals.merge(row.customerId(), remaining, BigDecimal::add);
                if (row.invoiceDueDate() != null && row.invoiceDueDate().isBefore(today)) overdue.add(row.customerId());
            }
        }
        var keys = new TreeSet<>(dates.keySet());
        keys.addAll(totals.keySet());
        return keys.stream().map(id -> new Glance(id, Money.money(totals.get(id)), overdue.contains(id), dates.get(id))).toList();
    }

    Snapshot calculate(long customerId, LocalDate today) {
        List<SalesOrder> docs = orders.forCustomer(customerId);
        List<Long> invoices = docs.stream().filter(SalesOrder::isInvoice).map(SalesOrder::id).toList();
        var receipts = invoices.isEmpty() ? Map.<Long, List<be.enrosed.sales.domain.SalesPayment>>of()
                : incoming.receiptsOf(invoices);
        Set<Long> advances = advances(invoices);
        Set<Long> invoiced = invoiced(docs);
        List<PricedOrder> prices = pricing.priceForInsight(docs);
        LocalDate yearAgo = today.minusYears(1);
        int year = today.getYear();
        BigDecimal thisYear = ZERO, previous = ZERO, open = ZERO, late = ZERO, quotes = ZERO;
        int orderCount = 0, quoteCount = 0, paidCount = 0;
        long waited = 0;
        TreeSet<LocalDate> orderDays = new TreeSet<>();
        LocalDate last = null;
        Map<Long, ProductTotal> totals = new HashMap<>();
        List<Recent> recent = new ArrayList<>();
        List<Reminder> reminders = new ArrayList<>();
        Map<Long, BigDecimal> credits = new HashMap<>();
        for (int i = 0; i < docs.size(); i++) {
            var note = docs.get(i);
            if (note.isCreditNote() && note.creditedInvoiceId() != null && PartnerFinancingService.issued(note)) {
                credits.merge(note.creditedInvoiceId(), Money.money(prices.get(i).totals().totalInclVat()), BigDecimal::add);
            }
        }
        for (int i = 0; i < docs.size(); i++) {
            SalesOrder doc = docs.get(i);
            PricedOrder priced = prices.get(i);
            LocalDate day = doc.orderDate();
            boolean issued = PartnerFinancingService.issued(doc);
            boolean direct = doc.purpose() == SalesPurpose.STANDARD;
            LocalDate ordered = null;
            if (direct && doc.isInvoice() && issued && !advances.contains(doc.id())) ordered = day;
            if (direct && !doc.isClaimDocument()) {
                if (doc.status() == QuoteStatus.GEACCEPTEERD && !invoiced.contains(doc.id())) {
                    ordered = doc.decidedAt() == null ? day : doc.decidedAt().atOffset(ZoneOffset.UTC).toLocalDate();
                }
                if (day != null && (doc.status() == QuoteStatus.CONCEPT || doc.status().isOpenForCustomer())) {
                    quoteCount++;
                    quotes = quotes.add(priced.totals().total().max(ZERO));
                }
            }
            if (ordered != null && !ordered.isAfter(today)) {
                if (last == null || ordered.isAfter(last)) last = ordered;
                if (!ordered.isBefore(yearAgo)) {
                    orderCount++;
                    orderDays.add(ordered);
                }
            }

            BigDecimal remaining = ZERO;
            boolean overdue = false;
            if (issued && doc.isInvoice()) {
                var paid = incoming.summary(doc, priced, receipts.getOrDefault(doc.id(), List.of()));
                remaining = paid.remainingEur().max(ZERO);
                overdue = remaining.signum() > 0 && doc.invoiceDueDate() != null && doc.invoiceDueDate().isBefore(today);
                // Reminder eligibility is narrower than the accounting definition of an overdue claim.
                BigDecimal credited = credits.getOrDefault(doc.id(), ZERO);
                if (overdue && doc.archivedAt() == null && doc.status() != QuoteStatus.BETAALD && doc.paidAt() == null
                        && (credited.signum() <= 0 || credited.compareTo(paid.invoiceTotalEur().abs()) < 0)) {
                    reminders.add(new Reminder(doc.id(), doc.number(), Money.money(remaining),
                            (int) ChronoUnit.DAYS.between(doc.invoiceDueDate(), today)));
                }
                if (day != null) {
                    open = open.add(remaining);
                    if (overdue) late = late.add(remaining);
                    if (remaining.signum() == 0 && paid.invoiceTotalEur().signum() != 0 && doc.paidAt() != null) {
                        paidCount++;
                        waited += Math.max(0, ChronoUnit.DAYS.between(day, doc.paidAt().atOffset(ZoneOffset.UTC).toLocalDate()));
                    }
                }
            }
            if (doc.status() != QuoteStatus.CONCEPT) {
                recent.add(new Recent(doc.id(), doc.number(), doc.docType().name(), doc.status().name(), day,
                        DocumentSign.claim(doc, priced), Money.money(remaining), overdue));
            }
            if (!issued || day == null || day.isAfter(today) || day.getYear() < year - 1
                    || doc.purpose() == SalesPurpose.PARTNER_ADVANCE) continue;
            // Settlement snapshots have their own recognition. For ordinary claims we need no cost or stock history.
            BigDecimal recognised = doc.purpose() == SalesPurpose.PARTNER_SETTLEMENT
                    ? accounting.accounting(doc, priced).recognizedRevenueEur() : DocumentSign.signedTotal(doc, priced);
            if (day.getYear() == year) thisYear = thisYear.add(recognised);
            if (day.getYear() == year - 1 && !day.isAfter(yearAgo)) previous = previous.add(recognised);
            if (!day.isBefore(yearAgo)) products(totals, doc, priced);
        }

        Integer rhythm = orderDays.size() < 2 ? null
                : (int) Math.round((double) ChronoUnit.DAYS.between(orderDays.first(), orderDays.last()) / (orderDays.size() - 1));
        var figures = new Figures(today, yearAgo, year, docs.size(), last,
                last == null ? null : (int) ChronoUnit.DAYS.between(last, today), orderCount, rhythm,
                Money.money(thisYear), Money.money(previous), Money.money(open), Money.money(late),
                paidCount == 0 ? null : (int) Math.round((double) waited / paidCount),
                top(totals), quoteCount, Money.money(quotes));
        recent.sort(Comparator.comparing(Recent::orderDate, Comparator.nullsLast(Comparator.reverseOrder())));
        reminders.sort(Comparator.comparingInt(Reminder::daysLate).reversed());
        return new Snapshot(figures, recent.stream().limit(3).toList(), reminders.stream().limit(3).toList());
    }

    /** Distribute the order discount proportionally across goods. Freight is never a product. */
    private static void products(Map<Long, ProductTotal> values, SalesOrder document, PricedOrder priced) {
        BigDecimal raw = priced.lines().stream().map(line -> line.net().max(ZERO)).reduce(ZERO, BigDecimal::add);
        BigDecimal factor = raw.signum() == 0 ? ZERO : priced.totals().goodsTotal().max(ZERO).divide(raw, MathContext.DECIMAL128);
        int sign = document.isCreditNote() ? -1 : 1;
        for (var line : priced.lines()) {
            ProductTotal sum = values.computeIfAbsent(line.productId(), key -> new ProductTotal(line));
            sum.pieces += sign * (long) Math.max(0, line.quantity());
            sum.value = sum.value.add(line.net().max(ZERO).multiply(factor).multiply(BigDecimal.valueOf(sign)));
        }
    }

    private static final class ProductTotal {
        final String name, sku;
        BigDecimal value = ZERO;
        long pieces;
        ProductTotal(PricedOrder.Line line) {
            sku = line.sku();
            name = line.description() != null && !line.description().isBlank() ? line.description()
                    : sku != null && !sku.isBlank() ? sku : "Product " + line.productId();
        }
    }

    private static List<Top> top(Map<Long, ProductTotal> totals) {
        var dutch = Collator.getInstance(Locale.forLanguageTag("nl-BE"));
        dutch.setStrength(Collator.PRIMARY);
        return totals.values().stream().filter(row -> row.value.compareTo(new BigDecimal("0.005")) > 0)
                .sorted(Comparator.comparing((ProductTotal row) -> row.value, Comparator.reverseOrder())
                        .thenComparing(row -> row.pieces, Comparator.reverseOrder())
                        .thenComparing(row -> row.name, dutch))
                .limit(3).map(row -> new Top(row.name, row.sku, Money.money(row.value))).toList();
    }
}
