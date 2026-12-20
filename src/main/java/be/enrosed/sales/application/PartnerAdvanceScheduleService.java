package be.enrosed.sales.application;

import be.enrosed.sales.application.port.out.SalesRepositories;
import be.enrosed.sales.domain.*;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.Money;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.audit.ActivityLogService;
import be.enrosed.sourcing.application.PurchaseOrderService;
import be.enrosed.sourcing.domain.PurchaseOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** A financing agreement and its invoices are separate from bank receipts and profit sharing. */
@ApplicationScoped
public class PartnerAdvanceScheduleService {
    @Inject PartnerAdvanceSchedules schedules;
    @Inject PurchaseOrderService purchases;
    @Inject SalesOrderService sales;
    @Inject SalesRepositories.Orders orders;
    @Inject IncomingPaymentService incoming;
    @Inject PartnerAdvanceQuotes advanceQuotes;
    @Inject Instance<ActivityLogService> activity;
    @Inject SalesRepositories.Events events;
    private static final BigDecimal ZERO = new BigDecimal("0.00");

    public record RowRequest(Long id, String label, BigDecimal percentage, BigDecimal amountEur, LocalDate dueDate) {}
    public record Request(List<RowRequest> rows, boolean recalculateAgreement) {}
    /**
     * {@code invoiceFixed}: the term's invoice is no longer a concept, has payment history or a live credit
     * note, and stays exactly as it is; a term whose invoice is a concept follows a new split instead, also
     * when that concept was issued and reopened. {@code invoiceReopened}: the concept was issued or sent
     * before (it keeps its number and cannot be deleted).
     */
    public record Row(Long id, String label, BigDecimal percentage, BigDecimal amountEur, LocalDate dueDate,
                      Long invoiceId, String invoiceNumber, QuoteStatus invoiceStatus, BigDecimal receivedEur,
                      BigDecimal remainingEur, boolean invoiceFixed, boolean invoiceReopened) {
        public Row(Long id, String label, BigDecimal percentage, BigDecimal amountEur, LocalDate dueDate,
                   Long invoiceId, String invoiceNumber, QuoteStatus invoiceStatus, BigDecimal receivedEur,
                   BigDecimal remainingEur) {
            this(id, label, percentage, amountEur, dueDate, invoiceId, invoiceNumber, invoiceStatus, receivedEur,
                    remainingEur, invoiceId != null, false);
        }
    }
    public record Schedule(long purchaseOrderId, long partnerCustomerId, BigDecimal agreedAmountEur,
                           BigDecimal financingPct, BigDecimal externalCostEur, BigDecimal allocatedEur,
                           BigDecimal unallocatedEur, BigDecimal reservedOutsideScheduleEur, List<Row> rows,
                           boolean invoicingBlocked, String invoicingBlockedReason, PartnerAdvanceBasis.Kind financingBasis,
                           BigDecimal financingBasisEur, CostChange costChange) {}

    /** Each option moves the entire difference to just that term. The browser never supplies a price to store. */
    public record CostTarget(Long rowId, Long invoiceId, String invoiceNumber, String label,
                             BigDecimal previousAmountEur, BigDecimal amountEur) {}
    public record CostChange(BigDecimal basisEur, BigDecimal agreedAmountEur, BigDecimal differenceEur,
                             List<CostTarget> targets, String blockedReason) {}
    public record CostConfirmation(Long partnerCustomerId, BigDecimal previousBasisEur, BigDecimal basisEur,
                                   BigDecimal previousAgreedAmountEur, BigDecimal agreedAmountEur, CostTarget target) {}

    public Schedule get(long purchaseId) {
        return read(purchases.get(purchaseId), false);
    }

    /** Only the staff editor needs a fresh costing. Portfolio and settlement reads use the stored agreement. */
    public Schedule forEditor(long purchaseId) {
        return read(purchases.get(purchaseId), true);
    }

    private Schedule read(PurchaseOrder purchase, boolean preview) {
        long purchaseId = purchase.id();
        var agreement = schedules.find(purchaseId);
        if (agreement == null) agreement = calculatedAgreement(purchase);
        var rows = schedules.rows(purchaseId);
        BigDecimal outside = outsideReservations(purchaseId, rows, null);
        BigDecimal allocated = sumRows(rows).add(outside);
        boolean settled = hasSettlement(purchaseId);
        List<Row> terms = rows.stream().map(row -> {
            SalesOrder invoice = row.invoiceId() == null ? null : sales.get(row.invoiceId());
            SalesPaymentSummary paid = invoice == null ? null : incoming.summary(invoice, sales.price(invoice));
            return new Row(row.id(), row.label(), row.percentage(), row.amountEur(), row.dueDate(), row.invoiceId(),
                    invoice == null ? null : invoice.number(), invoice == null ? null : invoice.status(),
                    paid == null ? ZERO : paid.receivedEur(), paid == null ? ZERO : paid.remainingEur(),
                    invoice != null && invoiceFixed(invoice), invoice != null && reopenedConcept(invoice));
        }).toList();
        return new Schedule(purchaseId, agreement.partnerCustomerId(), agreement.agreedAmountEur(), agreement.financingPct(),
                agreement.externalCostEur(), allocated, agreement.agreedAmountEur().subtract(allocated).max(ZERO), outside,
                terms, settled, settled ? "Er bestaat al een afrekening; nieuwe voorschotfacturen zijn niet meer mogelijk." : null,
                agreement.financingBasis(), agreement.financingBasisEur(),
                preview && !settled ? costChange(purchase, agreement, terms, allocated) : null);
    }

    private CostChange costChange(PurchaseOrder purchase, PartnerAdvanceSchedules.Agreement saved,
                                  List<Row> rows, BigDecimal allocated) {
        if (rows.isEmpty() || purchase.isArchived()
                || saved.financingBasis() != PartnerAdvanceBasis.Kind.PURCHASE_TOTAL_WITH_SEPARATE_COSTS
                || !Objects.equals(purchase.partnerCustomerId(), saved.partnerCustomerId())
                || !same(purchase.partnerCostPctOrDefault(), saved.financingPct())) return null;
        var current = calculatedAgreement(purchase);
        BigDecimal difference = current.agreedAmountEur().subtract(saved.agreedAmountEur());
        if (difference.signum() == 0) return null;
        var open = rows.stream().filter(row -> !row.invoiceFixed()).toList();
        var targets = open.stream().filter(row -> row.amountEur().add(difference).signum() > 0)
                .map(row -> new CostTarget(row.id(), row.invoiceId(), row.invoiceNumber(), adjustedLabel(row),
                        row.amountEur(), row.amountEur().add(difference))).toList();
        String blocked = null;
        if (allocated.compareTo(saved.agreedAmountEur()) > 0)
            blocked = "De voorschotten overschrijden de opgeslagen afspraak. Controleer eerst de termijnen.";
        else if (open.isEmpty())
            blocked = "Alle termijnen staan vast. Alleen een concept zonder betaalhistoriek of creditnota kan het verschil overnemen.";
        else if (targets.isEmpty())
            blocked = "De daling past niet in één open termijn. Elke termijn moet minstens € 0,01 blijven.";
        return new CostChange(current.financingBasisEur(), current.agreedAmountEur(), difference,
                blocked == null ? targets : List.of(), blocked);
    }

    /** A preset fraction no longer describes the adjusted balance. Keep custom descriptions intact. */
    private static String adjustedLabel(Row row) {
        return switch (row.label()) {
            case "2/3 na productie", "1/3 na productie", "70% na productie" -> "Na productie";
            case "1/3 bij start productie", "30% bij start productie" -> "Bij start productie";
            case "1/3 bij aankomst" -> "Bij aankomst";
            default -> row.label();
        };
    }

    /** Explicit cost adoption is separate from changing the split or recreating a plan. The purchase
     * lock serialises the costing, reservations and partner documents. A stale confirmation never
     * gets a different invoice or a different amount, including on a double submit. */
    @Transactional
    public Schedule applyCurrentCosts(long purchaseId, CostConfirmation confirmation) {
        var purchase = purchases.lockForPartnerSettlement(purchaseId);
        var plan = read(purchase, true);
        var change = plan.costChange();
        if (change == null || confirmation == null || confirmation.target() == null
                || !Objects.equals(confirmation.partnerCustomerId(), plan.partnerCustomerId())
                || !same(confirmation.previousBasisEur(), plan.financingBasisEur())
                || !same(confirmation.previousAgreedAmountEur(), plan.agreedAmountEur())
                || !same(confirmation.basisEur(), change.basisEur())
                || !same(confirmation.agreedAmountEur(), change.agreedAmountEur())) throw staleCosts();
        if (change.blockedReason() != null) throw new BusinessRuleException(change.blockedReason());
        var expected = confirmation.target();
        var target = change.targets().stream().filter(option -> option.rowId().equals(expected.rowId())
                && Objects.equals(option.invoiceId(), expected.invoiceId())
                && Objects.equals(option.invoiceNumber(), expected.invoiceNumber())
                && option.label().equals(expected.label())
                && same(option.previousAmountEur(), expected.previousAmountEur())
                && same(option.amountEur(), expected.amountEur())).findFirst().orElseThrow(this::staleCosts);
        var row = schedules.rows(purchaseId).stream().filter(value -> value.id().equals(target.rowId()))
                .findFirst().orElseThrow(this::staleCosts);
        if (row.invoiceId() != null) {
            sales.lockDocumentForMutation(row.invoiceId());
            var invoice = sales.get(row.invoiceId());
            if (invoiceFixed(invoice) || invoice.isArchived() || !Objects.equals(invoice.customerId(), purchase.partnerCustomerId())
                    || !invoice.lines().isEmpty() || invoice.extraLines().size() != 1
                    || !same(sales.price(invoice).totals().total(), row.amountEur()))
                throw new BusinessRuleException("Controleer de factuur. Ze komt niet meer overeen met deze voorschottermijn.");
        }
        // All other reservations, including amounts outside the plan and an unallocated balance, stay as they were.
        requireWithin(change.agreedAmountEur(), plan.allocatedEur().subtract(row.amountEur()).add(target.amountEur()));
        schedules.save(new PartnerAdvanceSchedules.Agreement(purchaseId, plan.partnerCustomerId(), change.basisEur(),
                plan.financingPct(), change.agreedAmountEur(), plan.financingBasis()));
        schedules.save(new PartnerAdvanceSchedules.Row(row.id(), purchaseId, row.position(), target.label(), null,
                target.amountEur(), row.dueDate(), row.invoiceId()));
        // Revise in place under the invoice lock, preserving the actual invoice due date even when overridden.
        if (row.invoiceId() != null)
            sales.reviseScheduledPartnerAdvance(purchase, row.invoiceId(), target.label(), target.amountEur(), null);
        audit(purchase, "Inkoopbasis € " + euro(plan.financingBasisEur()) + " → € " + euro(change.basisEur())
                + ", partnerbijdrage € " + euro(plan.agreedAmountEur()) + " → € " + euro(change.agreedAmountEur())
                + ", " + (target.invoiceNumber() == null ? "termijn " + (row.position() + 1) : target.invoiceNumber())
                + " € " + euro(row.amountEur()) + " → € " + euro(target.amountEur()));
        return get(purchaseId);
    }

    private BusinessRuleException staleCosts() {
        return new BusinessRuleException("De kosten, afspraak of factuur zijn intussen gewijzigd. Vernieuw het overzicht en controleer de bedragen opnieuw.");
    }

    public boolean hasRows(long purchaseId) { return !schedules.rows(purchaseId).isEmpty(); }

    /** The saved financing plan creates only its own draft invoices, never a second full claim. */
    @Transactional
    public List<SalesOrder> createInvoices(long purchaseId, Request request) {
        PurchaseOrder purchase = purchases.lockForPartnerSettlement(purchaseId);
        Schedule plan;
        if (canRecreateLegacyAgreement(purchaseId)) {
            var chosen = request == null || sameSavedPlan(purchase, new Request(request.rows(), false))
                    ? regeneratedLegacyPlan(purchase) : request;
            plan = save(purchaseId, new Request(chosen.rows(), true));
        } else {
            plan = request == null || sameSavedPlan(purchase, request) ? get(purchaseId) : save(purchaseId, request);
        }
        if (plan.agreedAmountEur().signum() <= 0 || plan.rows().isEmpty())
            throw new BusinessRuleException("Bij deze partnerafspraak is geen voorschotfactuur nodig; leg de afspraak vast op de inkooporder");
        BigDecimal planned = plan.rows().stream().map(Row::amountEur).reduce(ZERO, BigDecimal::add);
        if (planned.compareTo(plan.agreedAmountEur()) != 0)
            throw new BusinessRuleException("De voorschottermijnen moeten samen het afgesproken voorschot van € " + plan.agreedAmountEur() + " dekken");
        List<SalesOrder> invoices = new ArrayList<>();
        for (Row row : plan.rows()) invoices.add(createInvoice(purchaseId, row.id()));
        return List.copyOf(invoices);
    }

    /** A new user action may replace an unused legacy agreement; reads and existing documents never do. */
    private boolean canRecreateLegacyAgreement(long purchaseId) {
        var agreement = schedules.find(purchaseId);
        return agreement != null && agreement.financingBasis() == PartnerAdvanceBasis.Kind.EXTERNAL_FORECAST
                && !hasAnyPartnerInvoice(purchaseId) && advanceQuotes.quoteIds(purchaseId).isEmpty();
    }

    private boolean hasAnyPartnerInvoice(long purchaseId) {
        return orders.findAll().stream().anyMatch(order -> order.isInvoice() && order.isPartnerDeal()
                && Objects.equals(order.linkedPurchaseOrderId(), purchaseId));
    }

    private Request regeneratedLegacyPlan(PurchaseOrder purchase) {
        var old = schedules.find(purchase.id());
        var rows = schedules.rows(purchase.id());
        if (!rows.isEmpty() && rows.stream().allMatch(row -> row.percentage() != null))
            return new Request(rows.stream().map(row -> new RowRequest(row.id(), row.label(), row.percentage(), null, row.dueDate())).toList(), true);
        BigDecimal third = old.agreedAmountEur().divide(BigDecimal.valueOf(3), 2, RoundingMode.HALF_UP);
        if (rows.size() == 2 && rows.stream().allMatch(row -> row.percentage() == null)
                && "1/3 bij start productie".equalsIgnoreCase(rows.getFirst().label().strip())
                && "2/3 na productie".equalsIgnoreCase(rows.getLast().label().strip())
                && same(rows.getFirst().amountEur(), third)
                && same(rows.getLast().amountEur(), old.agreedAmountEur().subtract(third))) {
            BigDecimal amount = calculatedAgreement(purchase).agreedAmountEur();
            BigDecimal first = amount.divide(BigDecimal.valueOf(3), 2, RoundingMode.HALF_UP);
            return new Request(List.of(
                    new RowRequest(rows.getFirst().id(), rows.getFirst().label(), null, first, rows.getFirst().dueDate()),
                    new RowRequest(rows.getLast().id(), rows.getLast().label(), null, amount.subtract(first), rows.getLast().dueDate())), true);
        }
        throw new BusinessRuleException("De oude voorschotbasis is vervallen. Bewaar eerst een nieuw volledig betalingsplan; vaste bedragen worden niet automatisch verhoogd");
    }

    /** A user recreating a full advance without terms must also leave the old reservation cap behind. */
    @Transactional
    public void prepareUnscheduledCreation(long purchaseId) {
        PurchaseOrder purchase = purchases.lockForPartnerSettlement(purchaseId);
        if (canRecreateLegacyAgreement(purchaseId) && schedules.rows(purchaseId).isEmpty())
            schedules.save(calculatedAgreement(purchase));
    }

    /** Browser retries can still contain null row ids from before the first save. */
    private boolean sameSavedPlan(PurchaseOrder purchase, Request request) {
        var agreement = schedules.find(purchase.id());
        var rows = schedules.rows(purchase.id());
        if (agreement == null || request.rows() == null || request.rows().size() != rows.size()) return false;
        if (request.recalculateAgreement()) {
            var current = calculatedAgreement(purchase);
            if (!same(agreement.agreedAmountEur(), current.agreedAmountEur())
                    || !same(agreement.externalCostEur(), current.externalCostEur())
                    || agreement.financingBasis() != current.financingBasis()
                    || !same(agreement.financingPct(), current.financingPct())) return false;
        }
        for (int index = 0; index < rows.size(); index++) {
            var requested = request.rows().get(index); var saved = rows.get(index);
            if (requested == null || requested.id() != null && !requested.id().equals(saved.id())
                    || !Objects.equals(requested.label() == null ? null : requested.label().strip(), saved.label())
                    || !same(requested.percentage(), saved.percentage())
                    || requested.percentage() == null && !same(requested.amountEur(), saved.amountEur())
                    || requested.percentage() != null && requested.amountEur() != null
                    || !Objects.equals(requested.dueDate(), saved.dueDate())) return false;
        }
        return true;
    }

    /** Saving the plan and freezing the customer quotation share the caller's transaction. */
    @Transactional
    public PartnerAdvanceQuotes.Snapshot quoteArrangements(long purchaseId, Request request, BigDecimal sharePct) {
        Schedule schedule = request == null ? get(purchaseId) : save(purchaseId, request);
        if (schedule.rows().isEmpty() && schedule.agreedAmountEur().signum() != 0)
            throw new BusinessRuleException("Voeg minstens één voorschottermijn toe aan de offerte");
        BigDecimal quoted = schedule.rows().stream().map(Row::amountEur).reduce(ZERO, BigDecimal::add);
        if (quoted.compareTo(schedule.agreedAmountEur()) != 0)
            throw new BusinessRuleException("De offertetermijnen moeten samen het afgesproken voorschot van € " + schedule.agreedAmountEur() + " dekken");
        if (schedule.invoicingBlocked())
            throw new BusinessRuleException("Er bestaat al een afrekening; maak geen nieuwe voorschotofferte voor deze inkooporder");
        return new PartnerAdvanceQuotes.Snapshot(purchaseId, schedule.financingPct(), schedule.agreedAmountEur(), sharePct,
                schedule.rows().stream().map(row -> new PartnerAdvanceQuotes.Row(row.id(), row.label(), row.percentage(),
                        row.amountEur(), row.dueDate())).toList());
    }

    @Transactional
    public Schedule save(long purchaseId, Request request) {
        PurchaseOrder purchase = purchases.lockForPartnerSettlement(purchaseId);
        if (request == null || request.rows() == null || request.rows().size() > 50)
            throw new BusinessRuleException("Geef maximaal 50 voorschottermijnen op");
        var current = schedules.rows(purchaseId);
        var existing = current.stream().collect(Collectors.toMap(PartnerAdvanceSchedules.Row::id, Function.identity()));
        var agreement = schedules.find(purchaseId);
        if (request.recalculateAgreement() && (hasSettlement(purchaseId) || hasAnyPartnerInvoice(purchaseId)
                || current.stream().anyMatch(row -> row.invoiceId() != null)))
            throw new BusinessRuleException("De financieringsbasis kan niet worden herberekend zolang facturen bestaan");
        if (agreement == null || request.recalculateAgreement()) agreement = calculatedAgreement(purchase);
        if (!Objects.equals(purchase.partnerCustomerId(), agreement.partnerCustomerId()))
            throw new BusinessRuleException("De partner verschilt van de vastgelegde financieringsafspraak");
        Set<Long> seen = new HashSet<>();
        List<PartnerAdvanceSchedules.Row> replacement = new ArrayList<>();
        int position = 0;
        for (var input : request.rows()) {
            if (input == null) throw new BusinessRuleException("Een voorschottermijn mag niet leeg zijn");
            var previous = input.id() == null ? null : existing.get(input.id());
            if (input.id() != null && (previous == null || !seen.add(input.id())))
                throw new BusinessRuleException("De voorschottermijn hoort niet bij deze inkooporder of staat dubbel");
            String label = input.label() == null ? "" : input.label().strip();
            if (label.isEmpty() || label.length() > 160) throw new BusinessRuleException("Geef elke termijn een naam van maximaal 160 tekens");
            if ((input.percentage() == null) == (input.amountEur() == null))
                throw new BusinessRuleException("Geef per termijn een percentage of een bedrag op");
            BigDecimal pct = input.percentage();
            if (pct != null && (pct.signum() <= 0 || pct.compareTo(BigDecimal.valueOf(100)) > 0 || pct.scale() > 4))
                throw new BusinessRuleException("Het termijnpercentage ligt boven 0 en maximaal op 100, met maximaal 4 decimalen");
            BigDecimal amount = pct == null ? Money.money(input.amountEur())
                    : agreement.agreedAmountEur().multiply(pct).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
            if (amount.signum() <= 0) throw new BusinessRuleException("Elke voorschottermijn is minstens € 0,01");
            if (previous != null && pct != null && same(previous.percentage(), pct)
                    && (previous.invoiceId() != null || !request.recalculateAgreement()))
                // A cost change can have put the entire difference on a different term. Preserve this
                // term's original amount (including residual cents) when saving an unchanged percentage.
                amount = previous.amountEur();
            replacement.add(new PartnerAdvanceSchedules.Row(input.id(), purchaseId, position++, label, pct, amount,
                    input.dueDate(), previous == null ? null : previous.invoiceId()));
        }
        /* Only an invoice that is no longer a concept, has payment history or a live credit note freezes its
           term; a concept follows the split, also one that was issued and reopened. */
        Set<Long> fixedRows = current.stream().filter(row -> row.invoiceId() != null && invoiceFixed(row.invoiceId()))
                .map(PartnerAdvanceSchedules.Row::id).collect(Collectors.toSet());
        for (var row : current) if (row.invoiceId() != null && !seen.contains(row.id())) {
            if (fixedRows.contains(row.id()))
                throw new BusinessRuleException("Een termijn met een factuur moet in het betalingsplan behouden blijven");
            throw new BusinessRuleException("Termijn met conceptfactuur" + invoiceNumber(row.invoiceId())
                    + " kan niet weg; verdeel het bedrag over de bestaande termijnen of verwijder eerst het concept.");
        }
        if (!replacement.isEmpty() && replacement.stream().allMatch(row -> row.percentage() != null)
                && replacement.stream().map(PartnerAdvanceSchedules.Row::percentage).reduce(BigDecimal.ZERO, BigDecimal::add)
                .compareTo(BigDecimal.valueOf(100)) == 0) {
            BigDecimal residual = agreement.agreedAmountEur().subtract(sumRows(replacement));
            if (residual.signum() != 0) {
                int lastEditable = -1;
                for (int i = 0; i < replacement.size(); i++) if (replacement.get(i).invoiceId() == null) lastEditable = i;
                /* Without an open term the residual cent goes to the last term whose invoice is still a concept. */
                if (lastEditable < 0) for (int i = 0; i < replacement.size(); i++)
                    if (replacement.get(i).id() == null || !fixedRows.contains(replacement.get(i).id())) lastEditable = i;
                if (lastEditable < 0) throw new BusinessRuleException("De gefactureerde termijnen sluiten niet aan op de afgesproken partnerbijdrage");
                var row = replacement.get(lastEditable);
                BigDecimal adjusted = row.amountEur().add(residual);
                if (adjusted.signum() <= 0) throw new BusinessRuleException("De laatste termijn moet minstens € 0,01 blijven na afronding");
                replacement.set(lastEditable, new PartnerAdvanceSchedules.Row(row.id(), row.purchaseOrderId(), row.position(),
                        row.label(), row.percentage(), adjusted, row.dueDate(), row.invoiceId()));
            }
        }
        List<PartnerAdvanceSchedules.Row> revisedConcepts = new ArrayList<>();
        boolean resplit = false;
        for (var row : replacement) {
            var previous = row.id() == null ? null : existing.get(row.id());
            boolean changed = previous == null || !previous.label().equals(row.label())
                    || !same(previous.percentage(), row.percentage()) || previous.amountEur().compareTo(row.amountEur()) != 0
                    || !Objects.equals(previous.dueDate(), row.dueDate());
            if (changed) resplit = true;
            if (previous != null && previous.invoiceId() != null && changed) {
                if (fixedRows.contains(previous.id()))
                    throw new BusinessRuleException("Een termijn met een factuur staat vast; verwijder eerst de ongebruikte conceptfactuur om de termijn te wijzigen");
                revisedConcepts.add(row);
            }
        }
        if (hasSettlement(purchaseId)) {
            if (!revisedConcepts.isEmpty())
                throw new BusinessRuleException("Na de eerste afrekening kunnen geen nieuwe voorschottermijnen meer worden toegevoegd of gewijzigd; ongebruikte termijnen kunnen wel worden verwijderd");
            for (var row : replacement) if (row.invoiceId() == null) {
                var previous = row.id() == null ? null : existing.get(row.id());
                if (previous == null || !previous.label().equals(row.label()) || !same(previous.percentage(), row.percentage())
                        || previous.amountEur().compareTo(row.amountEur()) != 0 || !Objects.equals(previous.dueDate(), row.dueDate()))
                    throw new BusinessRuleException("Na de eerste afrekening kunnen geen nieuwe voorschottermijnen meer worden toegevoegd of gewijzigd; ongebruikte termijnen kunnen wel worden verwijderd");
            }
        }
        BigDecimal outside = outsideReservations(purchaseId, replacement, null);
        requireWithin(agreement.agreedAmountEur(), sumRows(replacement).add(outside));
        /* Once a term is fixed, a new split of the rest covers the whole agreed advance; only dropping
           unused open terms (before a settlement) may leave part of it unplanned. */
        BigDecimal unplanned = agreement.agreedAmountEur().subtract(sumRows(replacement).add(outside));
        if (!fixedRows.isEmpty() && resplit && unplanned.signum() > 0)
            throw new BusinessRuleException("Verdeel het resterende voorschot volledig: nog € " + euro(unplanned) + " te verdelen.");
        schedules.save(agreement);
        for (var row : current) if (!seen.contains(row.id())) schedules.delete(row.id());
        for (var row : replacement) schedules.save(row);
        /* The concept of a changed term follows it in place: same number, new amount, label and due date. */
        for (var row : revisedConcepts) {
            var previous = existing.get(row.id());
            SalesOrder revised = sales.reviseScheduledPartnerAdvance(purchase, previous.invoiceId(), row.label(), row.amountEur(), row.dueDate());
            audit(purchase, "Conceptfactuur" + (revised.number() == null ? "" : " " + revised.number()) + " aangepast: € " + euro(previous.amountEur())
                    + " → € " + euro(row.amountEur()) + " (" + row.label() + ")");
        }
        audit(purchase, "Voorschotplan vastgelegd: € " + sumRows(replacement) + " van partnerbijdrage € " + agreement.agreedAmountEur());
        return get(purchaseId);
    }

    @Transactional
    public SalesOrder createInvoice(long purchaseId, long rowId) {
        return createInvoice(purchaseId, rowId, null);
    }

    /** An explicit legacy source keeps historical links deterministic during migration. */
    @Transactional
    SalesOrder createInvoice(long purchaseId, long rowId, Long requestedSourceQuoteId) {
        PurchaseOrder purchase = purchases.lockForPartnerSettlement(purchaseId);
        var agreement = schedules.find(purchaseId);
        var row = schedules.rows(purchaseId).stream().filter(value -> value.id() == rowId).findFirst()
                .orElseThrow(() -> new NotFoundException("Voorschottermijn", rowId));
        if (row.invoiceId() != null && PartnerFinancingService.live(sales.get(row.invoiceId()))) {
            SalesOrder existing = sales.get(row.invoiceId());
            if (requestedSourceQuoteId != null && !requestedSourceQuoteId.equals(existing.sourceQuoteId()))
                throw new BusinessRuleException("Deze voorschottermijn hoort al bij een andere historische offerte");
            return existing;
        }
        var quotationIds = advanceQuotes.quoteIds(purchaseId);
        if (requestedSourceQuoteId == null && quotationIds.isEmpty() && agreement != null
                && agreement.financingBasis() == PartnerAdvanceBasis.Kind.EXTERNAL_FORECAST) {
            if (!canRecreateLegacyAgreement(purchaseId))
                throw new BusinessRuleException("Deze oude financieringsbasis bevat nog facturen of een offerteafspraak. Verwijder eerst alle ongebruikte conceptfacturen en maak het volledige voorschotplan opnieuw");
            save(purchaseId, regeneratedLegacyPlan(purchase));
            agreement = schedules.find(purchaseId);
            row = schedules.rows(purchaseId).stream().filter(value -> value.id() == rowId).findFirst().orElseThrow();
        }
        if (agreement == null) throw new BusinessRuleException("Bewaar eerst het voorschotplan");
        if (!Objects.equals(purchase.partnerCustomerId(), agreement.partnerCustomerId()))
            throw new BusinessRuleException("De partner verschilt van de financieringsafspraak");
        var planRows = schedules.rows(purchaseId);
        var quotedAgreement = agreement;
        Long sourceQuoteId = (requestedSourceQuoteId == null ? quotationIds : List.of(requestedSourceQuoteId)).stream().filter(id -> {
            SalesOrder quote = sales.get(id);
            if (quote.isInvoice() || !quote.isPartnerAdvance() || !Objects.equals(quote.linkedPurchaseOrderId(), purchaseId)
                    || !PartnerFinancingService.live(quote) || !Objects.equals(quote.customerId(), purchase.partnerCustomerId())) return false;
            var snapshot = advanceQuotes.find(id);
            return snapshot != null && same(snapshot.sharePct(), purchase.partnerSharePctOrDefault())
                    && same(snapshot.financingPct(), quotedAgreement.financingPct())
                    && same(snapshot.agreedAmountEur(), quotedAgreement.agreedAmountEur())
                    && snapshot.rows().size() == planRows.size()
                    && planRows.stream().allMatch(planned -> snapshot.rows().stream().anyMatch(quoted ->
                        Objects.equals(quoted.scheduleRowId(), planned.id()) && quoted.label().equals(planned.label())
                        && same(quoted.percentage(), planned.percentage()) && same(quoted.amountEur(), planned.amountEur())
                        && Objects.equals(quoted.dueDate(), planned.dueDate())));
        }).findFirst().orElse(null);
        if (requestedSourceQuoteId != null && sourceQuoteId == null)
            throw new BusinessRuleException("De historische offerte stemt niet overeen met het actuele voorschotplan");
        if (agreement.financingBasis() == PartnerAdvanceBasis.Kind.EXTERNAL_FORECAST && sourceQuoteId == null)
            throw new BusinessRuleException("Maak eerst een nieuw voorschotplan op basis van het inkooptotaal inclusief aparte kosten");
        String notes = sourceQuoteId == null ? null : sales.get(sourceQuoteId).notes();
        SalesOrder invoice = sales.createScheduledPartnerAdvance(purchase, row.id(), row.label(), row.amountEur(), row.dueDate(), notes, sourceQuoteId);
        schedules.save(new PartnerAdvanceSchedules.Row(row.id(), purchaseId, row.position(), row.label(), row.percentage(),
                row.amountEur(), row.dueDate(), invoice.id()));
        audit(purchase, "Voorschotfactuur " + invoice.numberOrConcept() + " aangemaakt voor " + row.label() + ": € " + row.amountEur());
        return invoice;
    }

    /** Every invoice draft reserves financing, including invoices created outside the schedule. */
    public void validateReservation(SalesOrder candidate, Long creatingRowId) {
        if (!candidate.isPartnerAdvance() || !candidate.isInvoice()) return;
        PurchaseOrder purchase = purchases.lockForPartnerSettlement(candidate.linkedPurchaseOrderId());
        if (hasSettlement(purchase.id()))
            throw new BusinessRuleException("Na de eerste afrekening kunnen geen nieuwe voorschotfacturen meer worden gemaakt of gewijzigd");
        var agreement = schedules.find(purchase.id());
        if (agreement == null) agreement = calculatedAgreement(purchase);
        if (!Objects.equals(candidate.customerId(), agreement.partnerCustomerId()))
            throw new BusinessRuleException("Het voorschot hoort bij een andere partner dan de financieringsafspraak");
        var rows = schedules.rows(purchase.id());
        var linkedRow = candidate.id() == null ? null : schedules.forInvoice(candidate.id());
        var reservedRow = creatingRowId == null ? linkedRow : rows.stream().filter(row -> row.id().equals(creatingRowId)).findFirst().orElse(null);
        BigDecimal amount = Money.money(sales.price(candidate).totals().total());
        if (amount.signum() <= 0) throw new BusinessRuleException("Een voorschotfactuur heeft een bedrag groter dan nul");
        if (reservedRow != null && (reservedRow.amountEur().compareTo(amount) != 0 || candidate.paymentPlan() != SalesPaymentPlan.FULL))
            throw new BusinessRuleException("Het bedrag van een termijnfactuur staat vast en wordt niet opnieuw in betaaltermijnen gesplitst");
        if (creatingRowId != null && reservedRow == null) throw new BusinessRuleException("Onbekende voorschottermijn");
        BigDecimal outside = outsideReservations(purchase.id(), rows, candidate.id());
        BigDecimal total = sumRows(rows).add(outside).add(reservedRow == null ? amount : ZERO);
        requireWithin(agreement.agreedAmountEur(), total);
        if (schedules.find(purchase.id()) == null) schedules.save(agreement);
    }

    public void detachInvoice(long invoiceId) { schedules.detachInvoice(invoiceId); }
    public void requireReadyForSettlement(long purchaseId) {
        if (schedules.rows(purchaseId).stream().anyMatch(row -> row.invoiceId() == null))
            throw new BusinessRuleException("Maak en reik eerst de geplande voorschotfacturen uit, of verwijder de ongebruikte termijnen, voordat je een afrekening maakt");
        if (advanceInvoices(purchaseId).stream().anyMatch(order -> order.status() == QuoteStatus.CONCEPT))
            throw new BusinessRuleException("Reik eerst de voorschotconcepten uit, of verwijder ongebruikte conceptfacturen en termijnen, voordat je een afrekening maakt");
        if (orders.findAll().stream().anyMatch(order -> order.isCreditNote() && order.purpose() == SalesPurpose.PARTNER_ADVANCE
                && Objects.equals(order.linkedPurchaseOrderId(), purchaseId) && order.status() == QuoteStatus.CONCEPT
                && PartnerFinancingService.live(order)))
            throw new BusinessRuleException("Reik eerst de conceptcreditnota uit of verwijder ze voordat je een afrekening maakt");
    }
    public BigDecimal agreedAmount(long purchaseId) {
        var saved = schedules.find(purchaseId);
        return saved == null ? calculatedAgreement(purchases.get(purchaseId)).agreedAmountEur() : saved.agreedAmountEur();
    }

    private PartnerAdvanceSchedules.Agreement calculatedAgreement(PurchaseOrder purchase) {
        if (purchase.partnerCustomerId() == null) throw new BusinessRuleException("Koppel eerst een partner aan de inkooporder");
        BigDecimal basis = PartnerAdvanceBasis.total(purchases.calculate(purchase));
        BigDecimal pct = purchase.partnerCostPctOrDefault();
        return new PartnerAdvanceSchedules.Agreement(purchase.id(), purchase.partnerCustomerId(), basis, pct,
                PartnerAdvanceBasis.amount(basis, pct), PartnerAdvanceBasis.Kind.PURCHASE_TOTAL_WITH_SEPARATE_COSTS);
    }
    private List<SalesOrder> advanceInvoices(long purchaseId) {
        return orders.findAll().stream().filter(order -> order.isInvoice() && order.isPartnerAdvance()
                && Objects.equals(order.linkedPurchaseOrderId(), purchaseId) && PartnerFinancingService.live(order)).toList();
    }
    private boolean hasSettlement(long purchaseId) {
        return orders.findAll().stream().anyMatch(order -> order.isInvoice() && order.purpose() == SalesPurpose.PARTNER_SETTLEMENT
                && Objects.equals(order.linkedPurchaseOrderId(), purchaseId) && PartnerFinancingService.live(order));
    }
    private BigDecimal outsideReservations(long purchaseId, List<PartnerAdvanceSchedules.Row> rows, Long excludeInvoice) {
        Set<Long> scheduledIds = rows.stream().map(PartnerAdvanceSchedules.Row::invoiceId).filter(Objects::nonNull).collect(Collectors.toSet());
        return Money.money(advanceInvoices(purchaseId).stream().filter(order -> !scheduledIds.contains(order.id())
                && !Objects.equals(excludeInvoice, order.id())).map(order -> sales.price(order).totals().total()).reduce(ZERO, BigDecimal::add));
    }
    private static BigDecimal sumRows(List<PartnerAdvanceSchedules.Row> rows) {
        return Money.money(rows.stream().map(PartnerAdvanceSchedules.Row::amountEur).reduce(ZERO, BigDecimal::add));
    }
    private static void requireWithin(BigDecimal agreement, BigDecimal reserved) {
        if (reserved.compareTo(agreement) > 0)
            throw new BusinessRuleException("Termijnen en bestaande voorschotfacturen reserveren € " + reserved
                    + ", meer dan de afgesproken partnerbijdrage van € " + agreement);
    }
    private static boolean same(BigDecimal a, BigDecimal b) { return a == null ? b == null : b != null && a.compareTo(b) == 0; }

    /**
     * A term's invoice is fixed once it is no longer a concept, has payment history or a live credit note
     * ({@link SalesOrderService#scheduledAdvanceFixed}, also checked again when the concept is revised).
     * A concept is not fixed, also one that was issued and reopened: it keeps its number and follows the split.
     */
    boolean invoiceFixed(long invoiceId) {
        SalesOrder invoice = orders.findById(invoiceId).orElse(null);
        return invoice != null && invoiceFixed(invoice);
    }

    private boolean invoiceFixed(SalesOrder invoice) { return sales.scheduledAdvanceFixed(invoice); }

    /** A concept that was issued or sent before: the plan says 'heropend', and it can no longer be deleted. */
    private boolean reopenedConcept(SalesOrder invoice) {
        if (invoice.status() != QuoteStatus.CONCEPT) return false;
        if (invoice.sentAt() != null) return true;
        return events.findByOrder(invoice.id()).stream().anyMatch(event -> event.type() == QuoteEvent.Type.UITGEREIKT
                || event.type() == QuoteEvent.Type.VERSTUURD);
    }

    /** Whether this invoice is a term of a partner advance plan. */
    public boolean isScheduledTerm(long invoiceId) { return schedules.forInvoice(invoiceId) != null; }

    private String invoiceNumber(long invoiceId) {
        /* A concept made since 2026-12-10 has no number yet: the sentence then simply says "conceptfactuur". */
        return orders.findById(invoiceId).map(order -> order.number() == null ? "" : " " + order.number()).orElse(" #" + invoiceId);
    }

    private static String euro(BigDecimal amount) {
        return String.format(Locale.forLanguageTag("nl-BE"), "%,.2f", be.enrosed.shared.DocumentFormat.cents(amount));
    }
    private static String plain(BigDecimal amount) { return amount.stripTrailingZeros().toPlainString(); }
    private void audit(PurchaseOrder purchase, String message) {
        if (activity != null && activity.isResolvable()) activity.get().record(ActivityLogService.ACTION_UPDATED,
                "PURCHASE_ORDER", purchase.id().toString(), purchase.number(), message);
    }
}
