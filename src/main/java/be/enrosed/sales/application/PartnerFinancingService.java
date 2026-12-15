package be.enrosed.sales.application;

import be.enrosed.sales.domain.*;
import be.enrosed.shared.Money;
import be.enrosed.sourcing.application.PurchaseOrderService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

@ApplicationScoped
public class PartnerFinancingService {
    @Inject PurchaseOrderService purchases;
    @Inject SalesOrderService sales;
    @Inject CustomerService customers;
    @Inject IncomingPaymentService incoming;
    @Inject PartnerSettlements settlements;
    @Inject PartnerAdvanceScheduleService schedules;
    @Inject PartnerAdvanceSchedules advanceRows;
    @Inject jakarta.enterprise.inject.Instance<SalesEnrosedCost> enrosedCost;
    @Inject jakarta.enterprise.inject.Instance<SalesListPreloads> preloads;
    private static final BigDecimal ZERO = new BigDecimal("0.00");

    public record Document(Long id, String number, SalesPurpose purpose, DocumentType docType, QuoteStatus status,
                           BigDecimal invoiceTotalEur, BigDecimal receivedEur, BigDecimal remainingEur, BigDecimal creditEur,
                           /** Credit notes only: the invoice they correct. */
                           Long creditedInvoiceId) {}
    public record Summary(long purchaseOrderId, Long partnerCustomerId, String partnerName,
                          BigDecimal costPct, BigDecimal profitSharePct, SalesPaymentPlan paymentPlan,
                          BigDecimal plannedExternalEur, BigDecimal forecastExternalEur, boolean costFinalized,
                          BigDecimal committedAdvanceEur, BigDecimal invoicedAdvanceEur, BigDecimal receivedAdvanceEur,
                          BigDecimal openAdvanceEur, Long settlementInvoiceId, String settlementInvoiceNumber,
                          BigDecimal settlementEur, BigDecimal receivedSettlementEur, BigDecimal openSettlementEur,
                          BigDecimal creditEur, BigDecimal totalReceivedEur, BigDecimal totalOpenEur,
                          BigDecimal ownExposureEur, BigDecimal recognizedRevenueEur, BigDecimal recognizedCostEur,
                          BigDecimal recognizedProfitEur, List<Document> documents,
                          List<IncomingPaymentService.IncomingPayment> payments,
                          boolean settlementComplete, int settledQuantity, int remainingQuantity,
                          BigDecimal unbilledAdvanceEur, int unbilledAdvanceCount,
                          BigDecimal overdueUnbilledAdvanceEur, LocalDate nextAdvanceDueDate,
                          BigDecimal financingBasisEur, PartnerAdvanceBasis.Kind financingBasis,
                          /** Issued live credit notes on this container's documents, incl. VAT, as a positive figure. */
                          BigDecimal creditNotesEur,
                          /** Of remainingQuantity, what open partner meldingen (Veilingverkopen) still claim. */
                          int openReportedQuantity) {}

    /**
     * What a partner is owed back when the container arrived short of what the advance financed.
     * {@code overFinancingEur} reads issued documents only (the partner-payments card relies on it);
     * the suggestion subtracts concept credit notes too, so the same shortfall is never proposed twice.
     */
    public record PartnerCreditProposal(long purchaseOrderId, boolean received, boolean settlementExists,
                                        int missingPieces, int damagedPieces, BigDecimal issuedAdvanceEur,
                                        BigDecimal creditedAdvanceEur, BigDecimal actualBasisEur,
                                        BigDecimal forecastExternalEur, BigDecimal financingPct,
                                        BigDecimal agreedShareEur, BigDecimal overFinancingEur,
                                        BigDecimal overFinancingInclVatEur,
                                        /** The advance the credit should go on: the latest unpaid one that can absorb it. */
                                        Long suggestedAdvanceInvoiceId,
                                        List<AdvanceOption> advances,
                                        /** The container as sales names it ({@link be.enrosed.sourcing.domain.PurchaseOrder#displayName()}). */
                                        String containerName,
                                        /** Live concept PARTNER_ADVANCE credit notes of this container, excl. VAT, and their numbers. */
                                        BigDecimal pendingCreditEur, List<String> pendingCreditNumbers,
                                        /** The credit to prefill on the suggested advance, excl. and incl. its VAT. */
                                        BigDecimal suggestedCreditEur, BigDecimal suggestedCreditInclVatEur,
                                        /** The part of the wanted credit that does not fit on the suggested advance. */
                                        BigDecimal remainingCreditEur,
                                        /** Informative: the value of the missing pieces, ordered basis minus received basis. */
                                        BigDecimal shortValueEur) {
        /**
         * One issued advance and its room: {@code maxCreditEur} is the room excl. VAT (rounded down to
         * cents), {@code openEur} what is still to be paid on it, {@code suggestedCreditEur} the part of
         * the wanted credit it could take.
         */
        public record AdvanceOption(long invoiceId, String number, BigDecimal totalInclVatEur,
                                    BigDecimal alreadyCreditedInclVatEur, BigDecimal maxCreditInclVatEur,
                                    BigDecimal vatRatePct, BigDecimal maxCreditEur, BigDecimal openEur,
                                    BigDecimal suggestedCreditEur) {
            public AdvanceOption(long invoiceId, String number, BigDecimal totalInclVatEur,
                                 BigDecimal alreadyCreditedInclVatEur, BigDecimal maxCreditInclVatEur) {
                this(invoiceId, number, totalInclVatEur, alreadyCreditedInclVatEur, maxCreditInclVatEur, null, null, null, null);
            }
        }
    }

    public PartnerSettlements.Snapshot settlement(SalesOrder order) {
        return order.id() != null && order.purpose() == SalesPurpose.PARTNER_SETTLEMENT ? settlements.find(order.id()) : null;
    }

    public SalesAccounting accounting(SalesOrder order, PricedOrder priced) {
        if (!issued(order) || order.isPartnerAdvance()) return new SalesAccounting(ZERO, ZERO, ZERO, 0, ZERO);
        if (order.isCreditNote()) {
            /* A credit note reverses what its invoice recognised: a standard one revenue, cost and
               pieces; one on a settlement only the money, the auctioned pieces stay settled. */
            BigDecimal reversedRevenue = DocumentSign.signedTotal(order, priced);
            if (order.purpose() == SalesPurpose.PARTNER_SETTLEMENT) return new SalesAccounting(reversedRevenue, ZERO, reversedRevenue, 0, ZERO);
            BigDecimal reversedCost = DocumentSign.signedCost(order, priced);
            return new SalesAccounting(reversedRevenue, reversedCost, Money.money(reversedRevenue.subtract(reversedCost)),
                    DocumentSign.signedPieces(order, priced), enrosed(order, priced).negate());
        }
        BigDecimal revenue = Money.money(priced.totals().total());
        BigDecimal cost = Money.money(priced.totals().costTotal());
        if (order.purpose() == SalesPurpose.PARTNER_SETTLEMENT) {
            var snapshot = order.id() == null ? null : settlements.find(order.id());
            if (snapshot != null) { revenue = snapshot.revenueEur(); cost = snapshot.costEur(); }
            else {
                // Legacy final invoices credited the advance on a named extra line.
                BigDecimal credited = order.extraLines().stream().filter(line -> line.description() != null
                                && line.description().startsWith("Voorschot verrekend"))
                        .map(SalesExtraLine::total).reduce(ZERO, BigDecimal::add).negate().max(ZERO);
                revenue = revenue.add(credited);
                cost = cost.add(credited);
            }
        }
        return new SalesAccounting(revenue, cost, Money.money(revenue.subtract(cost)), priced.totals().pieces(),
                order.purpose() == SalesPurpose.PARTNER_SETTLEMENT ? ZERO : enrosed(order, priced));
    }

    /**
     * The Enrosed kost inside the document's goods cost, positive ({@link SalesEnrosedCost}); zero when it cannot be
     * read, so an analysis figure never takes the sales list down.
     */
    private BigDecimal enrosed(SalesOrder order, PricedOrder priced) {
        try {
            return enrosedCost != null && enrosedCost.isResolvable() ? enrosedCost.get().of(order, priced) : ZERO;
        } catch (RuntimeException unreadable) {
            org.jboss.logging.Logger.getLogger(PartnerFinancingService.class)
                    .warnf(unreadable, "Enrosed kost van %s niet gelezen", order.number());
            return ZERO;
        }
    }

    /**
     * Every partner container (erp-traag.md F1-F3, 2026-12-15): the containers by id only, the sales documents read
     * once and every document priced once for all of them; each summary is the same pure function of the same reads.
     */
    public List<Summary> list() {
        List<Long> ids = purchases.partnerContainerIds();
        if (ids.isEmpty()) return List.of();
        if (preloads != null && preloads.isResolvable()) preloads.get().fill();
        if (enrosedCost != null && enrosedCost.isResolvable()) enrosedCost.get().preloadForRequest();
        List<SalesOrder> all = sales.list();
        Set<Long> containers = Set.copyOf(ids);
        List<SalesOrder> linked = all.stream().filter(order -> order.id() != null && order.linkedPurchaseOrderId() != null
                && containers.contains(order.linkedPurchaseOrderId())).toList();
        Reads reads = new Reads(all);
        List<PricedOrder> priced = sales.priceAll(linked);
        for (int i = 0; i < linked.size(); i++) reads.priced.put(linked.get(i).id(), priced.get(i));
        return ids.stream().map(id -> get(id, reads)).toList();
    }

    public Summary get(long id) {
        return get(id, new Reads(sales.list()));
    }

    /** What one request reads once: every sales document, each document's pricing and payment summary. */
    private final class Reads {
        final List<SalesOrder> all;
        final Map<Long, PricedOrder> priced = new HashMap<>();
        final Map<Long, SalesPaymentSummary> summaries = new HashMap<>();
        Reads(List<SalesOrder> all) { this.all = all; }
        PricedOrder price(SalesOrder order) {
            return order.id() == null ? sales.price(order) : priced.computeIfAbsent(order.id(), key -> sales.price(order));
        }
        SalesPaymentSummary summary(SalesOrder order) {
            return order.id() == null ? incoming.summary(order, price(order))
                    : summaries.computeIfAbsent(order.id(), key -> incoming.summary(order, price(order)));
        }
    }

    private Summary get(long id, Reads reads) {
        var purchase = purchases.get(id);
        var reconciliation = purchases.reconciliation(id);
        var docs = reads.all.stream().filter(order -> order.isPartnerDeal()
                && Long.valueOf(id).equals(order.linkedPurchaseOrderId())).toList();
        List<Document> documents = docs.stream().map(order -> {
            var summary = reads.summary(order);
            return new Document(order.id(), order.number(), order.purpose(), order.docType(), order.status(),
                    summary.invoiceTotalEur(), summary.receivedEur(), summary.remainingEur(), summary.creditEur(),
                    order.creditedInvoiceId());
        }).toList();
        var advances = docs.stream().filter(order -> order.isInvoice() && order.isPartnerAdvance() && issued(order)).toList();
        var finals = docs.stream().filter(order -> order.purpose() == SalesPurpose.PARTNER_SETTLEMENT && order.isInvoice() && live(order)).toList();
        /* Issued credit notes net the financed and settled amounts; their cash shows in the signed receipts. */
        var advanceCredits = docs.stream().filter(order -> order.isCreditNote() && order.purpose() == SalesPurpose.PARTNER_ADVANCE && issued(order)).toList();
        var settlementCredits = docs.stream().filter(order -> order.isCreditNote() && order.purpose() == SalesPurpose.PARTNER_SETTLEMENT && issued(order)).toList();
        var creditNotes = docs.stream().filter(order -> order.isCreditNote() && issued(order)).toList();
        var finalInvoice = finals.stream().filter(order -> {
            var snapshot = settlements.find(order.id());
            return snapshot == null || snapshot.finalSettlement();
        }).findFirst().orElse(null);
        BigDecimal invoiced = sum(advances, order -> reads.price(order).totals().total())
                .subtract(sum(advanceCredits, order -> reads.price(order).totals().total()));
        BigDecimal receivedAdvance = sum(docs.stream().filter(SalesOrder::isPartnerAdvance).toList(), order -> reads.summary(order).receivedEur());
        BigDecimal openAdvance = sum(advances, order -> reads.summary(order).remainingEur());
        BigDecimal finalAmount = sum(finals, order -> reads.price(order).totals().total())
                .subtract(sum(settlementCredits, order -> reads.price(order).totals().total()));
        BigDecimal creditNotesEur = sum(creditNotes, order -> reads.price(order).totals().totalInclVat());
        BigDecimal receivedFinal = sum(docs.stream().filter(order -> order.purpose() == SalesPurpose.PARTNER_SETTLEMENT).toList(), order -> reads.summary(order).receivedEur());
        BigDecimal openFinal = sum(finals.stream().filter(PartnerFinancingService::issued).toList(),
                order -> reads.summary(order).remainingEur());
        BigDecimal credit = sum(docs.stream().filter(PartnerFinancingService::issued).toList(),
                order -> reads.summary(order).refundableEur());
        BigDecimal totalReceived = receivedAdvance.add(receivedFinal);
        List<IncomingPaymentService.IncomingPayment> payments = docs.stream().flatMap(order -> incoming.forOrder(order.id()).stream()
                .map(payment -> incoming.enrich(payment, order))).toList();
        BigDecimal revenue = sum(docs, order -> accounting(order, reads.price(order)).recognizedRevenueEur());
        BigDecimal cost = sum(docs, order -> accounting(order, reads.price(order)).recognizedCostEur());
        String name = purchase.partnerCustomerId() == null ? null : customers.get(purchase.partnerCustomerId()).company();
        var availability = sales.partnerSettlementAvailability(purchase, reads.all, reconciliation, reads::price);
        int remainingQuantity = availability.lines().stream().mapToInt(PartnerSettlementLedger.Line::remainingQuantity).sum();
        int settledQuantity = availability.lines().stream().mapToInt(PartnerSettlementLedger.Line::settledQuantity).sum();
        boolean settlementComplete = !availability.settlements().isEmpty() && remainingQuantity == 0
                && availability.settlements().stream().noneMatch(document -> document.status() == QuoteStatus.CONCEPT);
        List<PartnerAdvanceSchedules.Row> pending = finals.isEmpty()
                ? advanceRows.rows(id).stream().filter(row -> row.invoiceId() == null).toList() : List.of();
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Brussels"));
        BigDecimal unbilled = Money.money(pending.stream().map(PartnerAdvanceSchedules.Row::amountEur).reduce(ZERO, BigDecimal::add));
        BigDecimal overdue = Money.money(pending.stream().filter(row -> row.dueDate() != null && !row.dueDate().isAfter(today))
                .map(PartnerAdvanceSchedules.Row::amountEur).reduce(ZERO, BigDecimal::add));
        LocalDate nextDue = pending.stream().map(PartnerAdvanceSchedules.Row::dueDate).filter(java.util.Objects::nonNull)
                .min(LocalDate::compareTo).orElse(null);
        var agreement = purchase.partnerCustomerId() == null ? null : schedules.get(id);
        return new Summary(id, purchase.partnerCustomerId(), name, purchase.partnerCostPctOrDefault(),
                purchase.partnerSharePctOrDefault(), docs.stream().filter(order -> order.isInvoice() && order.isPartnerAdvance()).findFirst()
                .map(SalesOrder::paymentPlan).orElse(SalesPaymentPlan.THIRD_TWO_THIRDS_PRODUCTION),
                reconciliation.totals().plannedExternalEur(), reconciliation.totals().forecastExternalEur(), reconciliation.totals().finalized(),
                purchase.partnerCustomerId() == null ? ZERO : schedules.agreedAmount(id),
                invoiced, receivedAdvance, openAdvance, finalInvoice == null ? null : finalInvoice.id(),
                finalInvoice == null ? null : finalInvoice.number(), finalAmount, receivedFinal, openFinal,
                credit, totalReceived, openAdvance.add(openFinal), reconciliation.totals().paidEur().subtract(totalReceived).max(ZERO),
                revenue, cost, revenue.subtract(cost), documents, payments, settlementComplete, settledQuantity, remainingQuantity,
                unbilled, pending.size(), overdue, nextDue,
                agreement == null ? PartnerAdvanceBasis.total(purchases.calculate(purchase)) : agreement.financingBasisEur(),
                agreement == null ? PartnerAdvanceBasis.Kind.PURCHASE_TOTAL_WITH_SEPARATE_COSTS : agreement.financingBasis(),
                creditNotesEur, sales.openReported(id).values().stream().mapToInt(open -> Math.max(0, open.quantity())).sum());
    }

    /**
     * Read-only: how much of the issued advances financed goods that never
     * arrived. The basis is the landed total on the received quantities,
     * the same figure "Afgesproken bedrag opnieuw berekenen" uses, at the
     * saved agreement's financing percentage; a supplier that later settles
     * lower is a separate correction the owner enters. The suggestion is
     * that difference minus concept credit notes already waiting, on the
     * latest unpaid advance that can absorb it, capped by that advance's room.
     */
    public PartnerCreditProposal creditProposal(long purchaseId) {
        var purchase = purchases.get(purchaseId);
        var reconciliation = purchases.reconciliation(purchaseId);
        boolean received = purchase.status() == be.enrosed.sourcing.domain.PurchaseOrderStatus.ONTVANGEN || purchase.receivedOn() != null;
        var docs = sales.list().stream().filter(order -> order.isPartnerDeal()
                && Long.valueOf(purchaseId).equals(order.linkedPurchaseOrderId())).toList();
        boolean settlementExists = docs.stream().anyMatch(order -> order.isInvoice()
                && order.purpose() == SalesPurpose.PARTNER_SETTLEMENT && live(order));
        int missing = purchase.lines().stream().mapToInt(be.enrosed.sourcing.domain.PurchaseOrderLine::missing).sum();
        int damaged = purchase.lines().stream().mapToInt(be.enrosed.sourcing.domain.PurchaseOrderLine::damaged).sum();
        var advances = docs.stream().filter(order -> order.isInvoice() && order.isPartnerAdvance() && issued(order))
                .sorted(java.util.Comparator.comparing(SalesOrder::id)).toList();
        var advanceCredits = docs.stream().filter(order -> order.isCreditNote()
                && order.purpose() == SalesPurpose.PARTNER_ADVANCE && issued(order)).toList();
        var pendingCredits = docs.stream().filter(order -> order.isCreditNote() && order.purpose() == SalesPurpose.PARTNER_ADVANCE
                && order.status() == QuoteStatus.CONCEPT && live(order)).sorted(java.util.Comparator.comparing(SalesOrder::id)).toList();
        BigDecimal issuedAdvance = sum(advances, order -> sales.price(order).totals().total());
        BigDecimal creditedAdvance = sum(advanceCredits, order -> sales.price(order).totals().total());
        BigDecimal pendingCredit = sum(pendingCredits, order -> sales.price(order).totals().total());
        BigDecimal basis;
        try { basis = PartnerAdvanceBasis.total(purchases.calculate(purchase)); }
        catch (be.enrosed.shared.BusinessRuleException incomplete) { basis = null; }
        /* The saved agreement decides the percentage; its basis must be the purchase total to compare at all. */
        var agreement = advanceRows.find(purchaseId);
        BigDecimal pct = agreement != null && agreement.financingPct() != null ? agreement.financingPct() : purchase.partnerCostPctOrDefault();
        boolean comparable = agreement == null || agreement.financingBasis() == PartnerAdvanceBasis.Kind.PURCHASE_TOTAL_WITH_SEPARATE_COSTS;
        BigDecimal agreedShare = basis == null ? null : PartnerAdvanceBasis.amount(basis, pct);
        BigDecimal over = !received || settlementExists || agreedShare == null ? ZERO
                : Money.money(issuedAdvance.subtract(creditedAdvance).subtract(agreedShare).max(ZERO));
        BigDecimal wanted = comparable ? Money.money(over.subtract(pendingCredit).max(ZERO)) : Money.money(ZERO);
        BigDecimal shortValue = ZERO;
        if (received && basis != null) {
            try { shortValue = Money.money(PartnerAdvanceBasis.total(purchases.calculateForOrderedQuantities(purchase)).subtract(basis).max(ZERO)); }
            catch (be.enrosed.shared.BusinessRuleException incomplete) { shortValue = ZERO; }
        }
        List<PartnerCreditProposal.AdvanceOption> options = new java.util.ArrayList<>();
        for (var advance : advances) {
            var priced = sales.price(advance);
            BigDecimal total = Money.money(priced.totals().totalInclVat());
            BigDecimal already = sum(sales.liveCreditNotesOf(advance.id()), note -> sales.price(note).totals().totalInclVat());
            BigDecimal room = total.subtract(already).max(ZERO);
            BigDecimal vatRate = Money.nz(priced.totals().vatRatePct());
            BigDecimal roomExcl = room.multiply(Money.HUNDRED).divide(Money.HUNDRED.add(vatRate), 2, RoundingMode.DOWN);
            BigDecimal open = Money.money(incoming.summary(advance, priced).remainingEur());
            options.add(new PartnerCreditProposal.AdvanceOption(advance.id(), advance.number(), total, already, room,
                    vatRate, roomExcl, open, wanted.min(roomExcl)));
        }
        /* The latest unpaid advance that can absorb the whole credit, so it is offset without a bank refund.
           An advance that is already credited in full has no room left and never takes the suggestion.
           openEur is still to be paid incl. VAT, so it is weighed against the credit incl. that advance's VAT. */
        var target = options.stream().min(java.util.Comparator
                .comparing((PartnerCreditProposal.AdvanceOption option) -> option.maxCreditEur().signum() <= 0)
                .thenComparing(option -> option.openEur().compareTo(Money.money(wanted.add(Money.percentOf(wanted, option.vatRatePct())))) < 0)
                .thenComparing(option -> option.maxCreditEur().compareTo(wanted) < 0)
                .thenComparing(PartnerCreditProposal.AdvanceOption::invoiceId, java.util.Comparator.reverseOrder())).orElse(null);
        BigDecimal vatRate = target == null ? ZERO : target.vatRatePct();
        BigDecimal suggestedCredit = target == null ? Money.money(ZERO) : target.suggestedCreditEur();
        BigDecimal overInclVat = Money.money(over.add(Money.percentOf(over, vatRate)));
        /* Both figures are plain numbers to the client; a container whose costing is not
           complete yet has no basis to over-finance against, which reads as zero. */
        return new PartnerCreditProposal(purchaseId, received, settlementExists, missing, damaged, issuedAdvance,
                creditedAdvance, basis == null ? Money.money(ZERO) : basis, reconciliation.totals().forecastExternalEur(), pct,
                agreedShare == null ? Money.money(ZERO) : agreedShare, over, overInclVat,
                target == null ? null : target.invoiceId(), List.copyOf(options), purchase.displayName(),
                pendingCredit, pendingCredits.stream().map(SalesOrder::numberOrConceptLabel).distinct().toList(),
                suggestedCredit, Money.money(suggestedCredit.add(Money.percentOf(suggestedCredit, vatRate))),
                Money.money(wanted.subtract(suggestedCredit)), shortValue);
    }

    public static boolean issued(SalesOrder order) { return order.isClaimDocument() && order.status() != QuoteStatus.CONCEPT && live(order); }
    public static boolean live(SalesOrder order) {
        return order.status() != QuoteStatus.GEANNULEERD && order.status() != QuoteStatus.AFGEWEZEN && order.status() != QuoteStatus.VERLOPEN;
    }
    private BigDecimal sum(List<SalesOrder> rows, Function<SalesOrder, BigDecimal> amount) {
        return Money.money(rows.stream().map(amount).reduce(ZERO, BigDecimal::add));
    }
}
