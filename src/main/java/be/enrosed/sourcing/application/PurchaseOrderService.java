package be.enrosed.sourcing.application;

import be.enrosed.catalog.application.ProductService;
import be.enrosed.catalog.domain.Product;
import be.enrosed.catalog.domain.ProductCostBreakdown;
import be.enrosed.catalog.domain.ProductSupplier;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.audit.ActivityChangeDto;
import be.enrosed.shared.audit.ActivityChangeSet;
import be.enrosed.shared.audit.ActivityLogService;
import be.enrosed.shared.security.ActorRef;
import be.enrosed.shared.security.CurrentActor;
import be.enrosed.sourcing.application.port.out.SourcingRepositories;
import be.enrosed.sourcing.domain.*;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.application.StockBatchService;
import be.enrosed.catalog.domain.BatchCost;
import be.enrosed.catalog.domain.BatchSource;
import be.enrosed.catalog.domain.StockBatch;
import be.enrosed.catalog.domain.StockBatchContext;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import be.enrosed.sourcing.domain.PurchasePayment;
import be.enrosed.sourcing.domain.PurchaseDocument;
import be.enrosed.shared.Currency;
import be.enrosed.shared.DocumentFormat;
import be.enrosed.shared.Money;
import be.enrosed.media.MediaLegacySourceType;
import be.enrosed.media.MediaService;
import be.enrosed.media.MediaTargetType;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Managing and pricing purchase orders.
 *
 * The outcome is not written onto the products automatically: that only
 * happens when someone applies the calculation deliberately. That way the
 * sales price never shifts just because a draft is computing somewhere.
 */
@ApplicationScoped
public class PurchaseOrderService {

    private static final Logger LOG = Logger.getLogger(PurchaseOrderService.class);

    private final SourcingRepositories.PurchaseOrders orders;
    private final SourcingRepositories.Suppliers suppliers;
    private final ProductService products;
    /* Payments and who records them; pure unit tests run without. */
    @Inject
    Instance<be.enrosed.sourcing.application.port.out.SourcingRepositories.Payments> payments;
    /* Credits the supplier owes ("Tegoed leverancier"); pure unit tests run without. */
    @Inject
    Instance<SourcingRepositories.SupplierCredits> supplierCredits;
    /* The container's invoices; pure unit tests run without, which reads as none. */
    @Inject
    Instance<SourcingRepositories.Invoices> invoices;
    /* What payments were before they followed the bank; pure unit tests run without, which reads as none. */
    @Inject
    Instance<SourcingRepositories.PaymentBankAdjustments> bankAdjustments;
    @Inject
    Instance<CurrentActor> actor;
    @Inject
    Instance<ActivityLogService> activity;
    @Inject
    Event<PurchasePushNotifier.Ready> purchasePush;
    /* The ship linked for track & trace follows a rewritten reference; pure unit tests run without. */
    @Inject
    Instance<be.enrosed.sourcing.tracking.VesselLinkStore> vesselLinks;
    @Inject
    Instance<be.enrosed.catalog.application.StockService> locationNames;
    @Inject
    Instance<be.enrosed.sourcing.application.port.out.SourcingRepositories.Documents> documents;
    @Inject
    Instance<be.enrosed.catalog.application.port.out.PhotoStorage> photoStorage;
    @Inject
    Event<PurchaseDocumentStorageCleanup.DeleteReady> documentDeleteCleanup;
    @Inject
    Event<PurchaseDocumentStorageCleanup.UploadReady> documentUploadCleanup;
    @Inject
    Instance<MediaService> mediaRegistry;
    @Inject
    Instance<be.enrosed.sales.application.port.out.SalesRepositories.Orders> salesDocuments;
    @Inject
    Instance<be.enrosed.sales.application.CustomerService> partnerCustomers;
    @Inject
    Instance<be.enrosed.sales.application.PartnerAdvanceSchedules> partnerAdvanceSchedules;
    /* Open partner meldingen (Veilingverkopen) on a container; absent without the portal. */
    @Inject
    Instance<be.enrosed.sales.application.PartnerReportBacking> partnerReports;
    @Inject
    be.enrosed.shared.trash.DeletedItemsService deletedItems;
    @Inject
    Instance<be.enrosed.catalog.application.CatalogMutationLock> catalogMutationLock;
    /* What the order's supplier asks per product (its row); pure unit tests run without, which prices as before. */
    @Inject
    Instance<PurchasePriceResolver> prices;
    /* Which container's pieces are left and at what cost; pure unit tests run without, which books as before. */
    @Inject
    Instance<StockBatchService> batches;
    private final LandedCostCalculator calculator;

    public PurchaseOrderService(SourcingRepositories.PurchaseOrders orders,
                                SourcingRepositories.Suppliers suppliers,
                                ProductService products,
                                LandedCostCalculator calculator) {
        this.orders = orders;
        this.suppliers = suppliers;
        this.products = products;
        this.calculator = calculator;
    }

    public List<PurchaseOrder> list() {
        return orders.findAll();
    }

    /** The partner containers' ids, newest first (as list()), read without the orders themselves. */
    public List<Long> partnerContainerIds() {
        return orders.partnerContainerIds();
    }

    public PurchaseOrder lockForPartnerSettlement(long id) { return getForUpdate(id); }

    public PurchaseOrder get(long id) {
        return orders.findById(id).orElseThrow(() -> new NotFoundException("Inkooporder", id));
    }

    /** Number and "Herkenbare naam" of many containers in one read; unknown ids are absent. */
    public Map<Long, be.enrosed.sourcing.domain.PurchaseOrderName> names(java.util.Collection<Long> ids) {
        return orders.names(ids);
    }

    /** Serialises lifecycle changes so receipt can book stock only once. */
    PurchaseOrder getForUpdate(long id) {
        return orders.findByIdForUpdate(id)
                .orElseThrow(() -> new NotFoundException("Inkooporder", id));
    }

    public LandedCost calculate(PurchaseOrder order) {
        return calculator.calculate(order, productsById());
    }

    /** The same calculation with every product loaded once by the caller, e.g. for a whole list. */
    public LandedCost calculate(PurchaseOrder order, Map<Long, Product> productsById) {
        return calculator.calculate(order, productsById);
    }

    /** Every product by id, in one read. */
    public Map<Long, Product> productsById() {
        return products.list().stream().collect(Collectors.toMap(Product::id, Function.identity()));
    }

    /** The list and the ordered-quantity budget use the same product IDs, including damaged
     * and unavailable items. Fetch the complete product records for those IDs in one batch. */
    public Map<Long, Product> productsForOrders(List<PurchaseOrder> rows) {
        var ids = rows.stream().flatMap(order -> order.lines().stream())
                .map(PurchaseOrderLine::productId).filter(Objects::nonNull).collect(Collectors.toSet());
        return products.forPricing(ids).stream().collect(Collectors.toMap(Product::id, Function.identity()));
    }

    /**
     * The products as this order's supplier sells them: the purchase price fields of each product replaced by
     * that supplier's row (one query). Products the supplier has no row for stay as they are.
     */
    public Map<Long, Product> pricedProducts(PurchaseOrder order, Map<Long, Product> byId) {
        return resolver().forOrder(order, byId);
    }

    private PurchasePriceResolver resolver() {
        return prices != null && prices.isResolvable() ? prices.get() : PurchasePriceResolver.legacy();
    }

    /** The same calculation on the quantities agreed with the supplier, whatever arrived. */
    public LandedCost calculateForOrderedQuantities(PurchaseOrder order) {
        Map<Long, Product> byId = products.list().stream()
                .collect(Collectors.toMap(Product::id, Function.identity()));
        return calculator.calculateForOrderedQuantities(order, byId);
    }

    /** A receipt shortage changes usable unit cost, never the agreed quantity budget. */
    public PurchaseReconciliation reconciliation(PurchaseOrder order, LandedCost currentCosting) {
        List<PurchasePayment> recorded = payments == null || !payments.isResolvable()
                ? List.of() : payments.get().forOrder(order.id());
        return reconciliation(order, currentCosting, recorded);
    }

    /** Accept one ledger snapshot so a PDF cannot mix a corrected register with older totals. */
    public PurchaseReconciliation reconciliation(PurchaseOrder order, LandedCost currentCosting,
                                                List<PurchasePayment> recorded) {
        return reconciliation(order, currentCosting, recorded, productsById());
    }

    /**
     * With every product loaded once by the caller (a list, a closing run):
     * the products also say which lines are sets, for the per set and per
     * stuk figures.
     */
    public PurchaseReconciliation reconciliation(PurchaseOrder order, LandedCost currentCosting,
                                                List<PurchasePayment> recorded, Map<Long, Product> productsById) {
        Map<Long, Product> byId = productsById == null ? Map.of() : productsById;
        List<PurchaseOrderLine> budgetLines = order.lines().stream().map(line -> new PurchaseOrderLine(
                line.id(), line.productId(), line.ordered(), line.exwPrice(), line.exwCurrency(),
                line.extraUnitCost(), line.orderedQuantity(), line.priceBasis(), line.damagedQuantity(),
                line.receiptUnitValueEur(), line.issueNote(), line.extraShareEur(),
                line.productSupplierId(), line.supplierVersionLabel(), line.supplierReference())).toList();
        boolean sameQuantities = order.lines().stream().allMatch(line -> line.quantity() == line.ordered());
        PurchaseOrder budgetOrder = sameQuantities ? order : order.withReceipt(order.status(), order.receivedOn(),
                order.paidTotalEur(), order.stockBooked(), order.notes(), budgetLines);
        LandedCost budget = sameQuantities ? currentCosting : calculator.calculate(budgetOrder, byId);
        return ReconciliationUnits.apply(new PurchaseReconciliationCalculator().calculate(order, budget,
                payable(budgetOrder, budget, null), recorded, supplierCredits(order.id())), byId);
    }

    /** The credits noted on this order; none for a draft that was never saved. */
    public List<PurchaseSupplierCredit> supplierCredits(Long orderId) {
        return orderId == null || supplierCredits == null || !supplierCredits.isResolvable()
                ? List.of() : supplierCredits.get().forOrder(orderId);
    }

    /** The credit an offset payment settles, when the payment is one. */
    private java.util.Optional<PurchaseSupplierCredit> offsetCreditFor(long paymentId) {
        return supplierCredits == null || !supplierCredits.isResolvable()
                ? java.util.Optional.empty() : supplierCredits.get().forOffsetPayment(paymentId);
    }

    public PurchaseReconciliation reconciliation(long orderId) {
        PurchaseOrder order = get(orderId);
        return reconciliation(order, calculate(order));
    }

    @Transactional
    public PurchaseOrder create(long supplierId, BigDecimal cnyToUsd, BigDecimal usdToEur,
                                BigDecimal defaultDutyRatePct) {
        return create(supplierId, cnyToUsd, usdToEur, defaultDutyRatePct, ContainerType.FORTY_HQ);
    }

    /**
     * Creates a calculation for one full container. The nullable fallback is
     * deliberate: older app versions did not send a container type and must
     * keep their historical 40 ft HQ default during a rolling deployment.
     */
    @Transactional
    public PurchaseOrder create(long supplierId, BigDecimal cnyToUsd, BigDecimal usdToEur,
                                BigDecimal defaultDutyRatePct, ContainerType containerType) {
        return create(supplierId, cnyToUsd, usdToEur, defaultDutyRatePct, containerType, null);
    }

    /**
     * As above, CIF or not as the client says; without a choice a supplier
     * that quotes CIF (or CFR) starts the container as CIF, once. The
     * container keeps its own choice from then on.
     */
    @Transactional
    public PurchaseOrder create(long supplierId, BigDecimal cnyToUsd, BigDecimal usdToEur,
                                BigDecimal defaultDutyRatePct, ContainerType containerType,
                                Boolean freightViaSupplier) {
        requireSupplier(supplierId);
        requirePositive(cnyToUsd, "CNY/USD-koers");
        requirePositive(usdToEur, "USD/EUR-koers");
        requirePercentage(defaultDutyRatePct, "Standaard invoerrecht");
        ContainerType selectedContainer = containerType == null ? ContainerType.FORTY_HQ : containerType;
        if (!selectedContainer.hasCapacity()) {
            throw new BusinessRuleException("Kies 20 ft, 40 ft of 40 ft HQ voor een nieuwe inkooporder");
        }

        ActorRef creator = currentActor();
        PurchaseOrder draft = new PurchaseOrder(
                null, nextNumber(), null, supplierId, LocalDate.now(),
                PurchaseOrderStatus.CONCEPT, selectedContainer,
                cnyToUsd, usdToEur, usdToEur,
                BigDecimal.ZERO, BigDecimal.ZERO, be.enrosed.shared.Currency.USD, BigDecimal.ZERO,
                defaultDutyRatePct, new BigDecimal("2000"),
                Allocation.CBM, Allocation.CBM, Allocation.CBM, Allocation.PIECES,
                "Ningbo", "Rotterdam", "", List.of())
                .withCreationMetadata(creator, Instant.now())
                .withFreightViaSupplier(freightViaSupplier != null ? freightViaSupplier
                        : supplierQuotesCif(supplierId) ? Boolean.TRUE : null);
        PurchaseOrder created = orders.save(draft);
        recordActivity(ActivityLogService.ACTION_CREATED, created, "Inkooporder aangemaakt");
        firePush(new PurchasePushNotifier.Ready(PurchasePushNotifier.Kind.CREATED,
                created.id(), created.number(), created.destinationPort(), false, creator));
        return created;
    }

    /**
     * Makes a copy of a purchase calculation.
     *
     * Meant to price a variant quickly: another container size, another
     * exchange rate, a supplier adjusting their price. Everything comes along
     * except the status and the number - a copy is a new draft, not a second
     * instance of an order already placed.
     */
    /**
     * Puts an order away: it leaves the working list for the archive tab and
     * stays exactly as it was, stock, payments and dossier included.
     */
    @Transactional
    public PurchaseOrder archive(long id) {
        PurchaseOrder order = getForUpdate(id);
        if (order.isArchived()) return order;
        orders.setArchivedAt(id, Instant.now());
        PurchaseOrder archived = get(id);
        recordActivity(ActivityLogService.ACTION_UPDATED, archived, "Inkooporder gearchiveerd");
        return archived;
    }

    /** Back on the working list, where it left off. */
    @Transactional
    public PurchaseOrder unarchive(long id) {
        PurchaseOrder order = getForUpdate(id);
        if (!order.isArchived()) return order;
        orders.setArchivedAt(id, null);
        PurchaseOrder restored = get(id);
        recordActivity(ActivityLogService.ACTION_UPDATED, restored, "Inkooporder uit het archief gehaald");
        return restored;
    }

    @Transactional
    public PurchaseOrder duplicate(long id) {
        PurchaseOrder source = getForUpdate(id);
        String alias = source.alias() == null || source.alias().isBlank()
                ? null : source.alias() + " (kopie)";
        ActorRef creator = currentActor();
        PurchaseOrder copy = orders.save(new PurchaseOrder(
                null, nextNumber(), alias, source.supplierId(), LocalDate.now(),
                /* Always a draft: otherwise a copy of a received order would
                   book the stock a second time. */
                PurchaseOrderStatus.CONCEPT, source.containerType(),
                source.cnyToUsd(), unifiedUsdToEur(source), unifiedUsdToEur(source),
                source.freightUsd(), source.originCosts(), source.originCurrency(),
                source.destinationCostsEur(), source.defaultDutyRatePct(), source.extraRevenueEur(),
                source.allocFreight(), source.allocOrigin(), source.allocDestination(),
                source.allocExtra(), source.departurePort(), source.destinationPort(),
                source.receivingLocationId(), source.groupVariants(), null, null, null, null,
                source.paymentTerms(), null, null, creator, Instant.now(),
                /* From the order on, the notes tell what happened to that one container. */
                source.status() == PurchaseOrderStatus.CONCEPT ? source.notes() : null,
                source.lines().stream()
                        /* What was ordered, not what arrived. The copy keeps each line's supplier row; its first save
                           refreshes label and reference. */
                        .map(line -> new PurchaseOrderLine(null, line.productId(),
                                source.status() == PurchaseOrderStatus.ONTVANGEN ? line.ordered() : line.quantity(),
                                line.exwPrice(), line.exwCurrency(), line.extraUnitCost(), null,
                                line.priceBasis()).withExtraShare(line.extraShareEur())
                                .withSupplierLink(line.productSupplierId(), null, null))
                        .toList()).withInspectionCost(source.inspectionCostEur()).withSeparateAllocation(source.allocSeparate())
                .withOtherCosts(source.otherCosts())
                .withPaymentSplit(source.payPctOrdered(), source.payPctShipped(), source.payPctArrived())
                .withFreightViaSupplier(source.freightViaSupplier())
                .withClearance(source.clearance()));
        recordActivity(ActivityLogService.ACTION_DUPLICATED, copy,
                "Inkooporder gedupliceerd vanuit " + source.number());
        return copy;
    }

    /**
     * A quantity that is not a whole number of cartons.
     *
     * Reported, never corrected: a supplier can perfectly well ship a
     * three-piece sample, and silently inflating an order to a supplier costs
     * real money. {@code adjusted} carries the nearest full carton as a
     * suggestion for the screen.
     */
    public record CartonAdjustment(long productId, String productName, int requested,
                                   int adjusted, int piecesPerCarton) {}

    public record UpdateResult(PurchaseOrder order, List<CartonAdjustment> adjustments) {}

    /**
     * Updates the purchase order.
     *
     * Quantities are entered in pieces, because that is how you talk to a
     * supplier. Quantities that do not fill whole cartons are flagged in the
     * response but saved exactly as entered — unlike sales, purchasing never
     * rounds. Only the user knows whether "3 pieces" is a typo or a sample.
     *
     * A form save only moves the status forward. Every save carries the whole
     * order, including the status the screen loaded, so an earlier status
     * there is far more likely an outdated tab than a wish; see
     * {@link #update(long, PurchaseOrder, boolean)} for the explicit step back.
     */
    @Transactional
    public UpdateResult update(long id, PurchaseOrder changes) {
        return update(id, changes, false);
    }

    /**
     * Updates the purchase order; with {@code stepBackRequested} the status
     * may also go back to correct a mistake. The flag and the move must agree:
     * an earlier status without it, or a later one with it, means the screen
     * no longer shows what is stored, and the save is refused untouched.
     */
    @Transactional
    public UpdateResult update(long id, PurchaseOrder changes, boolean stepBackRequested) {
        PurchaseOrder current = getForUpdate(id);
        if (changes == null) {
            throw new BusinessRuleException("Geen inkoopordergegevens meegestuurd");
        }
        validateHeader(changes);
        requireAllowedTransition(current.status(), changes.status());
        boolean stepBack = isStepBack(current.status(), changes.status());
        if (current.status() != changes.status() && stepBack != stepBackRequested) {
            throw new BusinessRuleException("Deze container staat intussen op " + statusName(current.status())
                    + "; laad hem opnieuw voor je opslaat.");
        }
        if (stepBack && changes.status() == PurchaseOrderStatus.CONCEPT) {
            requireConceptStepBackAllowed(current);
        }
        List<String> lateDamage = new ArrayList<>();
        if (current.status() == PurchaseOrderStatus.ONTVANGEN) {
            requireReceivedLinesUnchanged(current, changes);
            lateDamage.addAll(bookLateDamage(current, changes));
        }

        Map<Long, Product> byId = products.list().stream()
                .collect(Collectors.toMap(Product::id, Function.identity()));

        List<CartonAdjustment> warnings = new ArrayList<>();
        List<PurchaseOrderLine> lines = new ArrayList<>();
        Set<Long> seenProducts = new HashSet<>();
        boolean placingNow = current.status() == PurchaseOrderStatus.CONCEPT
                && changes.status() != PurchaseOrderStatus.CONCEPT;
        /* Who makes what: the order supplier's rows (one query), else the product's own supplier. */
        Map<Long, ProductSupplier> offers = resolver().offersFor(changes.supplierId(), byId);
        String supplierName = supplierName(changes.supplierId());

        for (PurchaseOrderLine line : changes.lines()) {
            if (line == null || line.productId() == null) {
                throw new BusinessRuleException("Elke inkoopregel moet bij een product horen");
            }
            if (!seenProducts.add(line.productId())) {
                throw new BusinessRuleException(
                        "Product " + line.productId() + " staat dubbel op de inkooporder");
            }
            Product product = byId.get(line.productId());
            if (product == null) {
                throw new BusinessRuleException("Product " + line.productId() + " bestaat niet meer");
            }
            PurchaseOrderLine storedLine = storedLine(current, line);
            ProductSupplier offer = offers.get(product.id());
            boolean historical = keepsHistoricalSupplierLine(current, changes, line, placingNow);
            if (offer == null && !historical) {
                throw new BusinessRuleException("Product " + product.sku() + " wordt niet gemaakt door "
                        + supplierName + ". Voeg die leverancier eerst toe aan het product.");
            }
            if (offer != null && !offer.active() && !historical && (storedLine == null || placingNow)) {
                throw new BusinessRuleException("Product " + product.sku() + ": " + supplierName
                        + " staat op inactief. Zet die leverancier weer actief of haal de regel weg.");
            }
            if (line.quantity() < 0) {
                throw new BusinessRuleException("Een besteld of ontvangen aantal kan niet negatief zijn");
            }
            requireNonNegative(line.exwPrice(), "EXW-prijs");
            requireNonNegative(line.extraUnitCost(), "Extra kost per stuk");
            /* Placing, or a line added to an order that is already placed: what the supplier asks now is frozen. */
            boolean snapshot = placingNow || (changes.status() != PurchaseOrderStatus.CONCEPT
                    && current.status() != PurchaseOrderStatus.CONCEPT && storedLine == null);
            /* Already placed and stored: an older client may omit what was frozen; storage wins. */
            boolean keepStored = !snapshot && current.status() != PurchaseOrderStatus.CONCEPT && storedLine != null;
            LinePurchasePrice purchasePrice = purchasePriceForSave(
                    current, line, product, offer, snapshot);
            BigDecimal extraUnitCost = extraUnitCostForSave(line, product, offer, storedLine, snapshot, keepStored);
            SupplierLink link = supplierLinkForSave(offer, storedLine, snapshot, keepStored);

            Carton carton = product.carton() == null ? Carton.empty() : product.carton();
            int perCarton = Math.max(1, carton.piecesPerCarton());
            int requested = line.quantity();
            int fullCartons = carton.cartonsFor(requested) * perCarton;

            /* Only a freshly typed count earns the warning: editing a rate or
               a note must not repeat it for numbers that stood for weeks. */
            boolean quantityTouched = current.lines().stream()
                    .noneMatch(stored -> java.util.Objects.equals(stored.productId(), line.productId())
                            && stored.quantity() == requested);
            if (fullCartons != requested && quantityTouched) {
                warnings.add(new CartonAdjustment(
                        product.id(), product.describe(), requested, fullCartons, perCarton));
            }
            /* Saved as entered; the warning is the whole intervention. */
            lines.add(new PurchaseOrderLine(line.id(), line.productId(), requested,
                    purchasePrice.amount(), purchasePrice.currency(), extraUnitCost,
                    orderedQuantityFor(current, changes, line, requested), line.priceBasis(),
                    /* No damage sent means unchanged, as bookLateDamage reads it. */
                    line.damagedQuantity() == null && storedLine != null ? storedLine.damagedQuantity() : line.damagedQuantity(),
                    storedReceiptUnitValue(current, line), cleanIssueNote(line.issueNote()),
                    line.extraShareEur() == null ? null : line.extraShareEur().setScale(2, RoundingMode.HALF_UP),
                    link.productSupplierId(), link.versionLabel(), link.reference()));
        }

        /* One product may carry less than nothing when another carries more; the container as a whole may not. */
        if (changes.allocExtra() == Allocation.MANUAL && lines.stream()
                .map(line -> line.extraShareEur() == null ? BigDecimal.ZERO : line.extraShareEur())
                .reduce(BigDecimal.ZERO, BigDecimal::add).signum() < 0) {
            throw new BusinessRuleException("De Enrosed kost van de container kan in totaal niet onder nul liggen");
        }
        if (changes.status() != PurchaseOrderStatus.CONCEPT
                && lines.stream().noneMatch(line -> line.quantity() > 0)) {
            throw new BusinessRuleException("Een geplaatste inkooporder moet minstens één product bevatten");
        }

        if (changes.allocExtra() == Allocation.SEPARATE) {
            throw new BusinessRuleException("De Enrosed kost zit altijd in de stukprijs: kies volume, waarde, stuks of zelf per product");
        }
        requireValidPaymentSplit(changes);
        requirePreservedPaidInstalments(current, changes);
        requireCifChangeAllowed(current, changes);
        if (changes.allocSeparate() == Allocation.MANUAL) {
            throw new BusinessRuleException("Inspectie en andere kosten: kies achteraf, volume, waarde of stuks");
        }
        BigDecimal usdToEur = unifiedUsdToEur(changes);
        PurchaseOrder saved = orders.save(new PurchaseOrder(
                current.id(), numberFor(current, changes), changes.alias(),
                changes.supplierId(), changes.orderDate(),
                changes.status(), changes.containerType(),
                changes.cnyToUsd(), usdToEur, usdToEur,
                changes.freightUsd(), changes.originCosts(), changes.originCurrency(),
                changes.destinationCostsEur(), changes.defaultDutyRatePct(), changes.extraRevenueEur(),
                changes.allocFreight(), changes.allocOrigin(), changes.allocDestination(),
                changes.allocExtra(), changes.departurePort(), changes.destinationPort(),
                changes.receivingLocationId(), changes.groupVariants(),
                changes.expectedArrival(), receivedOnAfter(current, changes), current.paidTotalEur(), current.stockBooked(),
                changes.paymentTerms(),
                shippedOnAfter(current, changes, stepBack),
                changes.trackingReference(),
                current.createdBy(), current.createdAt(),
                withLateDamageNotes(changes.notes(), lateDamage), lines)
                .withInspectionCost(changes.inspectionCostEur())
                .withOtherCosts(keptOtherCosts(changes.otherCosts()))
                /* Who co-orders the container is decided in the partner flow, not by a form save. */
                .withPartner(current.partnerCustomerId(), current.partnerCostPct(), current.partnerSharePct())
                .withSeparateAllocation(changes.allocSeparate())
                .withPaymentSplit(changes.payPctOrdered(), changes.payPctShipped(), changes.payPctArrived())
                .withFreightViaSupplier(changes.freightViaSupplier())
                /* Form-owned like the tracking reference: where the container is cleared, for the VAT return. */
                .withClearance(changes.clearance())
                /* Server-owned: set by its own endpoint or by a payment that says so, never by a form save. */
                .withInspectionViaSupplier(current.inspectionViaSupplier()));

        saved = rebindAndRecord(current, saved, byId, stepBack);
        /* A step back corrects a mistake; it is not news for anyone's phone. */
        if (current.status() != saved.status() && !stepBack) {
            switch (saved.status()) {
                case BESTELD -> firePush(new PurchasePushNotifier.Ready(PurchasePushNotifier.Kind.ORDERED,
                        saved.id(), saved.number(), saved.destinationPort(), false, currentActor()));
                case ONDERWEG -> firePush(new PurchasePushNotifier.Ready(PurchasePushNotifier.Kind.DEPARTED,
                        saved.id(), saved.number(), saved.destinationPort(), false, currentActor()));
                default -> { }
            }
        }
        return new UpdateResult(saved, warnings);
    }

    /**
     * The track &amp; trace reference and the departure day, and nothing else of the order: what a bill of lading
     * is taken over with ({@code BillOfLadingService.apply}, which decides whether the order may still change).
     * A null argument leaves that value as it is stored.
     *
     * <p>Deliberately not a call of {@link #update(long, PurchaseOrder, boolean)}: a form save never takes a
     * departure day from outside ({@code shippedOnAfter} keeps the stored one), and it runs the header and line
     * rules against today's suppliers and products, so a rule that has nothing to do with tracking could refuse
     * the bill. The status is left alone, also for an order that is still Besteld: tracking writes the departure
     * day the same way, and the step to Vertrokken keeps a day that is stored. What follows the save is the form
     * save's own: the linked ship follows the new reference and the history gets its line.</p>
     */
    @Transactional
    public PurchaseOrder changeTracking(long id, String reference, LocalDate shippedOn) {
        PurchaseOrder current = getForUpdate(id);
        String text = reference == null || reference.isBlank() ? current.trackingReference() : reference.strip();
        LocalDate day = shippedOn == null ? current.shippedOn() : shippedOn;
        if (Objects.equals(text, current.trackingReference()) && Objects.equals(day, current.shippedOn())) return current;
        PurchaseOrder saved = orders.save(current.withTracking(text, day));
        /* No line changed, so the history needs no product names. */
        return rebindAndRecord(current, saved, Map.of(), false);
    }

    /**
     * What follows a save of the order's header, shared by the form save and {@link #changeTracking}: the ship
     * linked for track &amp; trace follows a rewritten reference, and the order's history gets one line. Returns the
     * order as it stands after that, which is what the caller answers with.
     */
    private PurchaseOrder rebindAndRecord(PurchaseOrder current, PurchaseOrder saved, Map<Long, Product> byId,
                                          boolean stepBack) {
        if (!java.util.Objects.equals(current.trackingReference(), saved.trackingReference())
                && vesselLinks != null && vesselLinks.isResolvable()) {
            vesselLinks.get().rebind(saved.id(), current.trackingReference(), saved.trackingReference());
            /* A reference emptied or rewritten to another shipment ends the linked ship's arrival, and the expected
               arrival can go back to the planning with it: the answer and the history take the order as it stands. */
            saved = orders.findById(saved.id()).orElse(saved);
        }
        if (!saved.equals(current)) {
            List<ActivityChangeDto> auditChanges = purchaseChanges(current, saved, byId);
            if (stepBack) {
                recordActivity(ActivityLogService.ACTION_STATUS_CHANGED, saved,
                        "Status teruggezet van " + statusName(current.status()) + " naar " + statusName(saved.status()),
                        auditChanges);
            } else if (current.status() != saved.status()) {
                recordActivity(ActivityLogService.ACTION_STATUS_CHANGED, saved,
                        "Status gewijzigd van " + statusLabel(current.status()) + " naar " + statusLabel(saved.status()),
                        auditChanges);
            } else {
                recordActivity(ActivityLogService.ACTION_UPDATED, saved, "Inkooporder bijgewerkt", auditChanges);
            }
        }
        return saved;
    }

    private record LinePurchasePrice(BigDecimal amount, Currency currency) {}

    /**
     * A product can be reassigned after an order was placed. That must not
     * make an unrelated tracking/header correction impossible, but it also
     * must not authorize a new product line or a supplier switch.
     */
    private static boolean keepsHistoricalSupplierLine(
            PurchaseOrder current, PurchaseOrder changes,
            PurchaseOrderLine incoming, boolean placingNow) {
        if (placingNow || current.status() == PurchaseOrderStatus.CONCEPT
                || !Objects.equals(current.supplierId(), changes.supplierId())
                || incoming.id() == null) {
            return false;
        }
        return current.lines().stream().anyMatch(stored ->
                Objects.equals(stored.id(), incoming.id())
                        && Objects.equals(stored.productId(), incoming.productId()));
    }

    /**
     * Price and currency are one agreement: never combine a line currency with
     * a product amount (or vice versa). When a draft is placed, or a line is
     * added to an order already placed, a line without an override snapshots
     * the pair the order's supplier asks then (its row; else the product's).
     */
    private LinePurchasePrice purchasePriceForSave(PurchaseOrder current,
                                                   PurchaseOrderLine incoming,
                                                   Product product,
                                                   ProductSupplier offer,
                                                   boolean snapshot) {
        boolean hasAmount = incoming.exwPrice() != null;
        boolean hasCurrency = incoming.exwCurrency() != null;
        if (hasAmount != hasCurrency) {
            throw new BusinessRuleException("Vul voor product " + product.sku()
                    + " zowel de inkoopprijs als de valuta in, of laat beide leeg");
        }
        if (hasAmount) {
            return new LinePurchasePrice(incoming.exwPrice(), incoming.exwCurrency());
        }

        if (snapshot) {
            return offer != null
                    ? completePrice(offer.exwPrice(), offer.exwCurrency())
                    : completePrice(product.exwPrice(), product.exwCurrency());
        }

        /* Once placed, a full PUT from an older client may omit the snapshot.
           Preserve storage instead of silently returning to a live master price. */
        if (current.status() != PurchaseOrderStatus.CONCEPT && incoming.id() != null) {
            PurchaseOrderLine stored = current.lines().stream()
                    .filter(line -> incoming.id().equals(line.id()))
                    .findFirst()
                    .orElse(null);
            if (stored != null) {
                return completePrice(stored.exwPrice(), stored.exwCurrency());
            }
        }
        return new LinePurchasePrice(null, null);
    }

    private static LinePurchasePrice completePrice(BigDecimal amount, Currency currency) {
        return amount == null || currency == null
                ? new LinePurchasePrice(null, null)
                : new LinePurchasePrice(amount, currency);
    }

    /**
     * The extra cost per piece, the same shape as the price: what the client sends wins; placing (or a line added
     * to a placed order) freezes what the supplier's row asks, 0 when nothing, so a later product or row edit never
     * moves a placed container; a stored placed line keeps its value; a concept follows live (null).
     */
    private static BigDecimal extraUnitCostForSave(PurchaseOrderLine incoming, Product product, ProductSupplier offer,
                                                   PurchaseOrderLine stored, boolean snapshot, boolean keepStored) {
        if (incoming.extraUnitCost() != null) return incoming.extraUnitCost();
        if (snapshot) return Money.nz(offer != null ? offer.extraUnitCost() : product.extraUnitCost());
        if (keepStored) return stored.extraUnitCost();
        return null;
    }

    /** The row a line is bought on and what it says, as the line keeps it. */
    private record SupplierLink(Long productSupplierId, String versionLabel, String reference) {}

    /**
     * Server-owned, never from the client: the row is the order supplier's (else the one the line already named);
     * label and reference follow the row live on a concept, are frozen when placed, and stay once stored.
     */
    private static SupplierLink supplierLinkForSave(ProductSupplier offer, PurchaseOrderLine stored,
                                                    boolean snapshot, boolean keepStored) {
        Long rowId = offer != null && offer.id() != null ? offer.id()
                : stored == null ? null : stored.productSupplierId();
        if (keepStored) return new SupplierLink(rowId, stored.supplierVersionLabel(), stored.supplierReference());
        return new SupplierLink(rowId, offer == null ? null : offer.versionLabel(),
                offer == null ? null : offer.supplierReference());
    }

    /** The stored line with the same id and product, or null for a new line. */
    private static PurchaseOrderLine storedLine(PurchaseOrder current, PurchaseOrderLine incoming) {
        if (incoming.id() == null) return null;
        return current.lines().stream()
                .filter(line -> incoming.id().equals(line.id())
                        && Objects.equals(line.productId(), incoming.productId()))
                .findFirst()
                .orElse(null);
    }

    /** The supplier's name for a message; its number when it is gone. */
    private String supplierName(Long supplierId) {
        if (supplierId == null) return "deze leverancier";
        return suppliers.findById(supplierId).map(Supplier::name).orElse("leverancier " + supplierId);
    }

    /**
     * A draft on screen (the preview) shows the supplier link the next save would store: what the client sent is
     * replaced by the same rules as a save, without refusing anything.
     */
    public PurchaseOrder withServerSupplierLinks(PurchaseOrder draft, PurchaseOrder stored) {
        if (draft == null || draft.lines() == null) return draft;
        PurchaseOrder current = stored == null ? draft : stored;
        Map<Long, Product> byId = new HashMap<>();
        for (PurchaseOrderLine line : draft.lines()) {
            if (line == null || line.productId() == null || byId.containsKey(line.productId())) continue;
            try {
                byId.put(line.productId(), products.get(line.productId()));
            } catch (NotFoundException missing) {
                /* A gone product keeps no link on screen. */
            }
        }
        Map<Long, ProductSupplier> offers = resolver().offersFor(draft.supplierId(), byId);
        boolean placingNow = current.status() == PurchaseOrderStatus.CONCEPT
                && draft.status() != PurchaseOrderStatus.CONCEPT;
        List<PurchaseOrderLine> lines = new ArrayList<>();
        for (PurchaseOrderLine line : draft.lines()) {
            if (line == null) { lines.add(null); continue; }
            PurchaseOrderLine storedLine = storedLine(current, line);
            boolean snapshot = placingNow || (draft.status() != PurchaseOrderStatus.CONCEPT
                    && current.status() != PurchaseOrderStatus.CONCEPT && storedLine == null);
            boolean keepStored = !snapshot && current.status() != PurchaseOrderStatus.CONCEPT && storedLine != null;
            SupplierLink link = supplierLinkForSave(offers.get(line.productId()), storedLine, snapshot, keepStored);
            lines.add(line.withSupplierLink(link.productSupplierId(), link.versionLabel(), link.reference()));
        }
        return draft.withReceipt(draft.status(), draft.receivedOn(), draft.paidTotalEur(), draft.stockBooked(),
                draft.notes(), lines);
    }

    /**
     * What the line's ordered-quantity snapshot should be after this update.
     *
     * The moment the order leaves concept it has been placed with the
     * supplier, and until the container is received the ordered quantity is
     * whatever the order says now: a count changed while ordered or under
     * way is a new agreement with the supplier, not a short delivery. Only
     * the receipt may make the received count differ from the ordered one
     * ("besteld 96, ontvangen 90"), so from then on the stored snapshot is
     * kept and a recount never moves it. The client's own value is never
     * trusted.
     */
    private Integer orderedQuantityFor(PurchaseOrder current, PurchaseOrder changes,
                                       PurchaseOrderLine line, int requested) {
        if (changes.status() == PurchaseOrderStatus.CONCEPT) {
            /* Not ordered: nothing has been agreed, so nothing to keep. */
            return null;
        }
        if (current.status() != PurchaseOrderStatus.ONTVANGEN && changes.status() != PurchaseOrderStatus.ONTVANGEN) {
            /* Placed but not received: the order is the agreement. */
            return requested;
        }
        /* Received: preserve the value from storage. Lines added after the
           receipt stay without one - nothing was ordered for them. */
        if (line.id() == null) return null;
        return current.lines().stream()
                .filter(stored -> line.id().equals(stored.id()))
                .map(PurchaseOrderLine::orderedQuantity)
                .findFirst()
                .orElse(null);
    }

    /** Receipt valuations are server-owned snapshots, never mutable through the full order payload. */
    private static BigDecimal storedReceiptUnitValue(PurchaseOrder current, PurchaseOrderLine incoming) {
        if (current.status() != PurchaseOrderStatus.ONTVANGEN || incoming.id() == null) return null;
        PurchaseOrderLine stored = current.lines().stream()
                .filter(candidate -> incoming.id().equals(candidate.id()))
                .findFirst()
                .orElse(null);
        return stored == null ? null : stored.receiptUnitValueEur();
    }

    /**
     * The order number as it should be after an update.
     *
     * Setting a number by hand matters when migrating from another system or
     * matching the supplier's numbering. Two orders with the same number are
     * refused: every reference to it would be ambiguous. Empty means: keep
     * what was there.
     */
    private String numberFor(PurchaseOrder current, PurchaseOrder changes) {
        String wanted = changes.number() == null ? null : changes.number().trim();
        if (wanted == null || wanted.isBlank()) {
            return current.number();
        }
        if (wanted.equalsIgnoreCase(current.number())) return wanted;
        boolean taken = orders.numbersIncludingDeleted().stream().anyMatch(wanted::equalsIgnoreCase);
        if (taken) {
            throw new BusinessRuleException("Er bestaat al een inkooporder met nummer " + wanted);
        }
        return wanted;
    }

    static final java.time.format.DateTimeFormatter DAY = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /** The business runs in Belgium; the server clock (UTC on Railway) must not pick yesterday after midnight. */
    static final java.time.ZoneId BRUSSELS = java.time.ZoneId.of("Europe/Brussels");

    /**
     * The receipt day as it should be after a save. Only a received order can
     * have its day corrected, and only by an explicit other day: a null from
     * any client keeps the stored one, so a partial payload never clears it,
     * and before the receipt the day is not the form's to set. The automatic
     * "Ontvangst dd/mm/jjjj" diary line stays as written; the audit log keeps
     * the correction.
     */
    private static LocalDate receivedOnAfter(PurchaseOrder current, PurchaseOrder changes) {
        LocalDate wanted = changes.receivedOn();
        if (current.status() != PurchaseOrderStatus.ONTVANGEN || wanted == null
                || wanted.equals(current.receivedOn())) {
            return current.receivedOn();
        }
        return requireReceiptDay(wanted, changes.orderDate());
    }

    /**
     * The sailing day as it should be after a save. It is set the moment the
     * status says the container left (today in Belgium) and kept from then
     * on; the form's own value is never trusted. A step back means the
     * container did not leave after all, so the day goes with it and a later
     * real departure records its own.
     */
    private static LocalDate shippedOnAfter(PurchaseOrder current, PurchaseOrder changes, boolean stepBack) {
        if (stepBack) return null;
        if (current.shippedOn() != null) return current.shippedOn();
        return changes.status() == PurchaseOrderStatus.ONDERWEG ? LocalDate.now(BRUSSELS) : null;
    }

    /** A receipt day lies between the order date and today (Brussels). */
    static LocalDate requireReceiptDay(LocalDate day, LocalDate orderDate) {
        if (day.isAfter(LocalDate.now(BRUSSELS))) {
            throw new BusinessRuleException("Ontvangen op kan niet in de toekomst liggen");
        }
        if (orderDate != null && day.isBefore(orderDate)) {
            throw new BusinessRuleException("Ontvangen op kan niet vóór de orderdatum liggen");
        }
        return day;
    }

    /* ---- payments ---------------------------------------------------------- */

    public List<PurchasePayment> payments(long orderId) {
        get(orderId);
        return payments == null || !payments.isResolvable() ? List.of() : payments.get().forOrder(orderId);
    }

    /**
     * One payment that left the bank, with the container it went to. A
     * payment paid in parts arrives as its parts, each with the group it
     * belongs to; the invoice is the one it resolves to (named or automatic),
     * never to be written back as an explicit choice.
     */
    public record PaymentRow(Long id, long orderId, String orderNumber, String orderAlias, LocalDate paidOn,
                             BigDecimal amountEur, String label, be.enrosed.sourcing.domain.PurchasePayment.Payee payee,
                             /** The bank line that carried it; null while it is not on the bank yet. */
                             Long bankStatementLineId,
                             BigDecimal amount, Currency currency, PaymentTerms.Moment instalmentDue, boolean settles,
                             /** The root of the transfers this payment was split into; null when never split. */
                             Long groupId,
                             /** The invoice the payment belongs to after the automatic rule; null when none or ambiguous. */
                             Long resolvedInvoiceId,
                             String invoiceNumber,
                             /** A supplier credit offset: never on the bank, never in need of proof. */
                             boolean creditOffset,
                             /** What the payment was before it first followed its bank transaction; null when it never did. */
                             BigDecimal bankAdjustedFromEur,
                             LocalDate bankAdjustedFromOn, PurchasePaymentOrigin origin) {
        /** Compatibility for callers written before payments had groups and invoices. */
        public PaymentRow(Long id, long orderId, String orderNumber, String orderAlias, LocalDate paidOn,
                          BigDecimal amountEur, String label, be.enrosed.sourcing.domain.PurchasePayment.Payee payee,
                          Long bankStatementLineId) {
            this(id, orderId, orderNumber, orderAlias, paidOn, amountEur, label, payee, bankStatementLineId,
                    null, null, null, false, null, null, null, false, null, null, null);
        }
    }

    /**
     * Every payment on every container from a day on, oldest first: the money
     * side of the bank. Groups arrive whole: a payment paid in parts brings
     * every part once one of them falls on or after the day, even older ones.
     */
    public List<PaymentRow> paymentsSince(LocalDate from) {
        if (payments == null || !payments.isResolvable()) return List.of();
        Map<Long, PurchaseOrder> byId = orders.findAll().stream()
                .collect(java.util.stream.Collectors.toMap(PurchaseOrder::id, java.util.function.Function.identity(), (left, right) -> left));
        Map<Long, PurchasePayment> selected = new java.util.LinkedHashMap<>();
        for (PurchasePayment payment : payments.get().since(from)) selected.put(payment.id(), payment);
        if (from != null) {
            for (Long root : selected.values().stream().map(PurchasePayment::groupId).filter(Objects::nonNull)
                    .distinct().toList()) {
                for (PurchasePayment member : payments.get().inGroup(root)) selected.putIfAbsent(member.id(), member);
            }
        }
        List<PurchasePayment> rows = selected.values().stream()
                .sorted(java.util.Comparator.comparing(PurchasePayment::paidOn)
                        .thenComparing(PurchasePayment::id)).toList();
        Map<Long, List<PurchaseInvoice>> invoicesByOrder = invoicesAvailable()
                ? invoices.get().all().stream().collect(Collectors.groupingBy(PurchaseInvoice::orderId))
                : Map.of();
        Set<Long> offsets = supplierCredits == null || !supplierCredits.isResolvable()
                ? Set.of() : supplierCredits.get().offsetPaymentIds();
        /* The automatic rule reads the order's other payments (who else is on the same transfer): once per order. */
        Map<Long, List<PurchasePayment>> paymentsByOrder = new HashMap<>();
        Map<Long, be.enrosed.sourcing.domain.PurchasePaymentBankAdjustment> adjusted = adjustmentsAvailable()
                ? bankAdjustments.get().find(rows.stream().map(PurchasePayment::id).toList()) : Map.of();
        return rows.stream().map(payment -> {
            PurchaseOrder order = byId.get(payment.orderId());
            List<PurchaseInvoice> orderInvoices = invoicesByOrder.getOrDefault(payment.orderId(), List.of());
            Long resolved = orderInvoices.isEmpty() ? null : InvoiceAssignment.resolve(payment, orderInvoices,
                    paymentsByOrder.computeIfAbsent(payment.orderId(), id -> payments.get().forOrder(id)),
                    order != null && order.inspectionPaidViaSupplier());
            String invoiceNumber = resolved == null ? null : orderInvoices.stream()
                    .filter(invoice -> resolved.equals(invoice.id())).map(PurchaseInvoice::number).findFirst().orElse(null);
            var adjustment = adjusted.get(payment.id());
            return new PaymentRow(payment.id(), payment.orderId(), order == null ? null : order.number(),
                    order == null ? null : order.alias(), payment.paidOn(), payment.amountEur(), payment.label(), payment.payee(),
                    payment.bankStatementLineId(), payment.amount(), payment.currency(), payment.instalmentDue(),
                    payment.settles(), payment.groupId(), resolved, invoiceNumber, offsets.contains(payment.id()),
                    adjustment == null ? null : adjustment.fromAmountEur(), adjustment == null ? null : adjustment.fromPaidOn(), payment.origin());
        }).toList();
    }

    private boolean adjustmentsAvailable() {
        return bankAdjustments != null && bankAdjustments.isResolvable();
    }

    /**
     * Remembers what a payment was before it followed a bank transaction, when the follow changed its euro amount
     * or its day: {@code before} is the payment as the follow path read it, the stored payment is what it became.
     * Only the first adjustment is kept. Called by the follow path after its own update; a correction through
     * {@code updatePayment} never writes or clears the memory itself.
     */
    @Transactional
    public void recordBankAdjustment(PurchasePayment before, long lineId) {
        if (before == null || before.id() == null || !adjustmentsAvailable()) return;
        PurchasePayment after = storedPayment(before.orderId(), before.id());
        if (after.amountEur().compareTo(before.amountEur()) == 0 && after.paidOn().equals(before.paidOn())) return;
        bankAdjustments.get().insertIfAbsent(new be.enrosed.sourcing.domain.PurchasePaymentBankAdjustment(before.id(),
                before.amountEur(), before.paidOn(), lineId, Instant.now(), currentActor().displayName()));
    }

    /**
     * One bank transaction shared over several containers ("Verdelen over containers"): the container's history
     * says which part was its own and which containers the same transfer paid. The payments' own diary lines and
     * changes come from the follow, split and add paths; this is the one line that ties them together.
     */
    @Transactional
    public void recordBankShare(long orderId, String summary) {
        recordActivity(ActivityLogService.ACTION_UPDATED, get(orderId), summary);
    }

    /**
     * The payment sheet's correction: {@link #updatePayment} with every field, and a changed amount or day
     * forgets what the payment was before it followed the bank (the hand edit is the truth now).
     */
    @Transactional
    public PurchasePayment updatePaymentByHand(long orderId, long paymentId, LocalDate paidOn, BigDecimal amount,
                                               Currency currency, String label, PurchasePayment.Payee payee, boolean settles,
                                               PaymentTerms.Moment instalmentDue, boolean instalmentDueProvided,
                                               BigDecimal amountEur, Long invoiceId, boolean invoiceIdProvided,
                                               boolean applyToGroup) {
        getForUpdate(orderId);
        PurchasePayment before = storedPayment(orderId, paymentId);
        PurchasePayment after = updatePayment(orderId, paymentId, paidOn, amount, currency, label, payee, settles,
                instalmentDue, instalmentDueProvided, amountEur, invoiceId, invoiceIdProvided, applyToGroup);
        boolean moved = after.amount().compareTo(before.amount()) != 0 || after.amountEur().compareTo(before.amountEur()) != 0
                || !after.paidOn().equals(before.paidOn());
        if (moved && adjustmentsAvailable()) bankAdjustments.get().delete(paymentId);
        return after;
    }

    /** The invoices of one order; none for a draft or without the repository (pure unit tests). */
    public List<PurchaseInvoice> invoices(Long orderId) {
        return orderId == null || !invoicesAvailable() ? List.of() : invoices.get().forOrder(orderId);
    }

    private boolean invoicesAvailable() {
        return invoices != null && invoices.isResolvable();
    }

    /**
     * Records money that left for this order, in the currency it left in,
     * with the euro value at the order's rates. Nothing is derived later:
     * what the bank line said is what stays.
     */
    @Transactional
    public PurchasePayment addPayment(long orderId, LocalDate paidOn, BigDecimal amount, Currency currency,
                                      String label) {
        return addPayment(orderId, paidOn, amount, currency, label, PurchasePayment.Payee.SUPPLIER);
    }

    /**
     * Records money that left, and writes a line about it into the order's
     * notes - the notes are the container's diary, and a payment belongs in it.
     */
    public PurchasePayment addPayment(long orderId, LocalDate paidOn, BigDecimal amount, Currency currency,
                                      String label, PurchasePayment.Payee payee) {
        return addPayment(orderId, paidOn, amount, currency, label, payee, false);
    }

    @Transactional
    public PurchasePayment addPayment(long orderId, LocalDate paidOn, BigDecimal amount, Currency currency,
                                      String label, PurchasePayment.Payee payee, boolean settles) {
        return addPayment(orderId, paidOn, amount, currency, label, payee, settles, null);
    }

    @Transactional
    public PurchasePayment addPayment(long orderId, LocalDate paidOn, BigDecimal amount, Currency currency,
                                      String label, PurchasePayment.Payee payee, boolean settles,
                                      PaymentTerms.Moment instalmentDue) {
        return addPayment(orderId, paidOn, amount, currency, label, payee, settles, instalmentDue, null);
    }

    /**
     * Records money that left, optionally with the euro value the bank
     * actually charged for a foreign-currency transfer. Without that bank
     * amount the order's frozen rates convert, as they always did; with it
     * the ledger keeps the bank's figure and the reconciliation reads it.
     */
    @Transactional
    public PurchasePayment addPayment(long orderId, LocalDate paidOn, BigDecimal amount, Currency currency,
                                      String label, PurchasePayment.Payee payee, boolean settles,
                                      PaymentTerms.Moment instalmentDue, BigDecimal amountEur) {
        return addPayment(orderId, paidOn, amount, currency, label, payee, settles, instalmentDue, amountEur, null, false);
    }

    /**
     * As above, naming the invoice the payment belongs to (null: automatic),
     * and for an inspection part saying it is paid through the supplier: that
     * sets the container's flag in the same transaction, before the invoice
     * is checked, so the supplier's invoice may carry it.
     */
    @Transactional
    public PurchasePayment addPayment(long orderId, LocalDate paidOn, BigDecimal amount, Currency currency,
                                      String label, PurchasePayment.Payee payee, boolean settles,
                                      PaymentTerms.Moment instalmentDue, BigDecimal amountEur,
                                      Long invoiceId, boolean inspectionViaSupplier) {
        PurchaseOrder order = getForUpdate(orderId);
        if (inspectionViaSupplier && payee == PurchasePayment.Payee.SEPARATE) {
            order = markInspectionViaSupplier(order);
        }
        requireInstalmentDue(order, payee, instalmentDue);
        PurchaseInvoice invoice = invoiceId == null ? null : requireInvoice(order, payee, invoiceId);
        if (amount == null || amount.signum() <= 0) throw new BusinessRuleException("Geef een bedrag groter dan nul op");
        Currency money = currency == null ? Currency.EUR : currency;
        BigDecimal eur;
        if (amountEur == null) {
            eur = switch (money) {
                case EUR -> amount;
                case USD -> amount.multiply(Money.nz(order.usdToEurGoods()));
                case CNY -> amount.multiply(Money.nz(order.cnyToUsd())).multiply(Money.nz(order.usdToEurGoods()));
            };
        } else {
            eur = requireBankAmount(amountEur, money, amount);
        }
        LocalDate day = paidOn != null ? paidOn : LocalDate.now();
        PurchasePayment.Payee to = payee == null ? PurchasePayment.Payee.SUPPLIER : payee;
        BigDecimal eurRounded = eur.setScale(2, java.math.RoundingMode.HALF_UP);
        PurchasePayment payment = payments.get().save(new PurchasePayment(null, orderId, day,
                amount.setScale(2, java.math.RoundingMode.HALF_UP), money, eurRounded,
                label == null || label.isBlank() ? null : label.strip(),
                currentActor().displayName(), java.time.Instant.now(), to, settles, instalmentDue,
                null, null, invoiceId));

        orders.save(order.withReceipt(order.status(), order.receivedOn(), order.paidTotalEur(), order.stockBooked(),
                appendNote(order.notes(), paymentNoteLine(payment)), order.lines()));
        ActivityChangeSet changes = ActivityChangeSet.create()
                .add("payment.amount", "Bedrag", null, payment.amount())
                .add("payment.currency", "Valuta", null, payment.currency())
                .add("payment.date", "Betaald op", null, payment.paidOn())
                .add("payment.payee", "Begunstigde", null, payment.payee().dutchLabel())
                .add("payment.settles", "Slotbetaling", null, payment.settles() ? "ja" : null)
                .add("payment.instalmentDue", "Betaaltermijn", null, payment.instalmentDue());
        if (amountEur != null) changes.add("payment.amountEur", "In euro", null, eurRounded);
        if (invoice != null) changes.add("payment.invoice", "Factuur", null, invoice.number());
        recordActivity(ActivityLogService.ACTION_PAYMENT_ADDED, order,
                "Betaling aan " + to.dutchLabel().toLowerCase(java.util.Locale.ROOT) + " toegevoegd",
                changes.privateValue("payment.label", "Omschrijving", null, payment.label())
                        .build());
        return payment;
    }

    /** The euro value of an amount at the order's frozen goods rates, unrounded. */
    static BigDecimal euroAtOrderRate(PurchaseOrder order, BigDecimal amount, Currency money) {
        return switch (money) {
            case EUR -> amount;
            case USD -> amount.multiply(Money.nz(order.usdToEurGoods()));
            case CNY -> amount.multiply(Money.nz(order.cnyToUsd())).multiply(Money.nz(order.usdToEurGoods()));
        };
    }

    /** The bank's euro figure must be a real amount, and for a euro transfer it is the amount itself. */
    static BigDecimal requireBankAmount(BigDecimal amountEur, Currency money, BigDecimal amount) {
        if (amountEur.signum() <= 0) throw new BusinessRuleException("Geef een eurobedrag groter dan nul op");
        if (money == Currency.EUR && amountEur.compareTo(amount) != 0) {
            throw new BusinessRuleException("Voor een betaling in euro is het eurobedrag gelijk aan het bedrag");
        }
        return amountEur;
    }

    /**
     * An invoice a payment names must be one of this order, and of the
     * payment's payee; a supplier invoice may also carry an inspection paid
     * through the supplier.
     */
    PurchaseInvoice requireInvoice(PurchaseOrder order, PurchasePayment.Payee payee, long invoiceId) {
        PurchaseInvoice invoice = invoices(order.id()).stream()
                .filter(candidate -> candidate.id() != null && candidate.id() == invoiceId).findFirst()
                .orElseThrow(() -> new BusinessRuleException("Deze factuur hoort niet bij deze inkooporder"));
        PurchasePayment.Payee paymentPayee = payee == null ? PurchasePayment.Payee.SUPPLIER : payee;
        if (!InvoiceAssignment.mayCarry(invoice, paymentPayee, order.inspectionPaidViaSupplier())) {
            throw new BusinessRuleException("Deze factuur hoort bij " + invoice.payee().dutchLabel() + ", niet bij "
                    + paymentPayee.dutchLabel());
        }
        return invoice;
    }

    /**
     * The inspection is paid through the supplier from now on, or no longer.
     * Turning it off is refused while an inspection payment names a supplier
     * invoice: that payment would point at an invoice it may no longer carry.
     */
    @Transactional
    public PurchaseOrder setInspectionViaSupplier(long orderId, boolean value) {
        PurchaseOrder order = getForUpdate(orderId);
        if (order.inspectionPaidViaSupplier() == value) return order;
        if (!value) {
            List<PurchaseInvoice> orderInvoices = invoices(orderId);
            boolean named = payments != null && payments.isResolvable() && payments.get().forOrder(orderId).stream()
                    .anyMatch(payment -> payment.payee() == PurchasePayment.Payee.SEPARATE && payment.invoiceId() != null
                            && orderInvoices.stream().anyMatch(invoice -> payment.invoiceId().equals(invoice.id())
                                    && invoice.payee() == PurchasePayment.Payee.SUPPLIER));
            if (named) {
                throw new BusinessRuleException("Inspectiebetalingen verwijzen naar een factuur van de leverancier; kies bij die betalingen eerst een andere factuur");
            }
        }
        PurchaseOrder saved = orders.save(order.withInspectionViaSupplier(value));
        recordActivity(ActivityLogService.ACTION_UPDATED, saved,
                value ? "Inspectie via leverancier aangezet" : "Inspectie via leverancier uitgezet",
                ActivityChangeSet.create().add("inspectionViaSupplier", "Inspectie via leverancier",
                        value ? "nee" : "ja", value ? "ja" : "nee").build());
        return saved;
    }

    /** Turns the flag on inside a payment write; the caller's activity tells it, plus one line of its own. */
    private PurchaseOrder markInspectionViaSupplier(PurchaseOrder order) {
        if (order.inspectionPaidViaSupplier()) return order;
        PurchaseOrder saved = orders.save(order.withInspectionViaSupplier(true));
        recordActivity(ActivityLogService.ACTION_UPDATED, saved, "Inspectie via leverancier aangezet",
                ActivityChangeSet.create().add("inspectionViaSupplier", "Inspectie via leverancier", "nee", "ja").build());
        return saved;
    }

    /** A plan of one's own adds up to the whole goods value, and every share stays between 0 and 100. */
    private static void requireValidPaymentSplit(PurchaseOrder changes) {
        if (changes.paymentTerms() != PaymentTerms.CUSTOM || !changes.hasPaymentSplit()) return;
        BigDecimal total = BigDecimal.ZERO;
        for (BigDecimal pct : new BigDecimal[] {changes.payPctOrdered(), changes.payPctShipped(), changes.payPctArrived()}) {
            if (pct == null) continue;
            if (pct.signum() < 0 || pct.compareTo(new BigDecimal("100")) > 0) {
                throw new BusinessRuleException("Een deel van de betaalafspraak ligt tussen 0 en 100 %");
            }
            total = total.add(pct);
        }
        if (total.subtract(new BigDecimal("100")).abs().compareTo(new BigDecimal("0.01")) > 0) {
            throw new BusinessRuleException("De betaalafspraak moet samen 100 % zijn, nu " + total.stripTrailingZeros().toPlainString() + " %");
        }
    }

    private void requireInstalmentDue(PurchaseOrder order, PurchasePayment.Payee payee,
                                      PaymentTerms.Moment due) {
        if (due == null) return;
        if (due == PaymentTerms.Moment.FREIGHT) {
            /* The CIF freight is a supplier term only where the container says so. */
            if (payee != null && payee != PurchasePayment.Payee.SUPPLIER || !order.cif()) {
                throw new BusinessRuleException("Zeevracht (CIF) hoort alleen bij een betaling aan de leverancier van een CIF-container");
            }
            if (order.paymentInstalments().isEmpty()
                    || payable(order, calculate(order), null).supplierFreightEur().signum() <= 0) {
                throw new BusinessRuleException("Deze betaaltermijn komt niet voor in de betaalafspraak van de inkooporder");
            }
            return;
        }
        if (payee != null && payee != PurchasePayment.Payee.SUPPLIER) {
            throw new BusinessRuleException("Een betaaltermijn kan alleen aan een leveranciersbetaling worden gekoppeld");
        }
        if (order.paymentInstalments().stream().noneMatch(step -> step.due() == due)) {
            throw new BusinessRuleException("Deze betaaltermijn komt niet voor in de betaalafspraak van de inkooporder");
        }
    }

    private void requirePreservedPaidInstalments(PurchaseOrder current, PurchaseOrder changes) {
        if (payments == null || !payments.isResolvable()) return;
        for (PurchasePayment payment : payments.get().forOrder(current.id())) {
            /* The CIF freight term follows the container's CIF choice, guarded by requireCifChangeAllowed. */
            if (payment.instalmentDue() == null || payment.instalmentDue() == PaymentTerms.Moment.FREIGHT) continue;
            var after = changes.paymentInstalments().stream()
                    .filter(step -> step.due() == payment.instalmentDue()).findFirst().orElse(null);
            // A transfer belongs to a stable milestone, not to the percentage
            // currently budgeted for it. Renegotiating that share never edits
            // the ledger or its historical euro amount. Removing the actual
            // milestone would lose its allocation and needs an explicit choice.
            if (after == null) {
                throw new BusinessRuleException("Er zijn betalingen aan deze termijn gekoppeld. Behoud het betaalmoment of pas eerst de termijnkoppeling van die betalingen aan");
            }
        }
    }

    /**
     * Turning CIF on or off moves the transport between Leverancier and
     * Douane & transport. A settle marker on either would then close a term
     * that did not exist when it was set (a fake saving of the whole freight),
     * and payments tied to the freight term would lose it.
     */
    private void requireCifChangeAllowed(PurchaseOrder current, PurchaseOrder changes) {
        if (current.cif() == changes.cif() || payments == null || !payments.isResolvable()) return;
        List<PurchasePayment> recorded = payments.get().forOrder(current.id());
        if (recorded.stream().anyMatch(payment -> payment.settles()
                && (payment.payee() == PurchasePayment.Payee.SUPPLIER || payment.payee() == PurchasePayment.Payee.LOGISTICS))) {
            throw new BusinessRuleException("Leverancier of Douane & transport is al afgerekend. Maak die afrekening eerst ongedaan voordat je CIF aan- of uitzet.");
        }
        if (!changes.cif() && recorded.stream().anyMatch(payment -> payment.instalmentDue() == PaymentTerms.Moment.FREIGHT)) {
            throw new BusinessRuleException("Er zijn betalingen voor Zeevracht (CIF); zet ze eerst op een andere termijn.");
        }
    }

    /** Exact generated entry; a historical multi-line bank description remains one entry. */
    private static String paymentNoteLine(PurchasePayment payment) {
        return "Betaald " + payment.paidOn().format(DAY) + ": " + describeMoney(payment.amount(), payment.currency())
                + (payment.currency() != Currency.EUR ? " (≈ " + describeMoney(payment.amountEur(), Currency.EUR) + ")" : "")
                + " aan " + switch (payment.payee()) {
                    case SUPPLIER -> "de leverancier";
                    case LOGISTICS -> "douane & transport";
                    case SEPARATE -> "inspectie & andere kosten";
                    case OTHER -> "andere kosten";
                }
                + (payment.label() != null ? " · " + payment.label() : "")
                + (payment.instalmentDue() == null ? "" : " · termijn " + switch (payment.instalmentDue()) {
                    case ORDERED -> "bij bestelling";
                    case SHIPPED -> "bij vertrek";
                    case FREIGHT -> "zeevracht";
                    case ARRIVED -> "bij aankomst";
                })
                + (payment.settles() ? (payment.instalmentDue() == null
                    ? " · slotbetaling, hiermee vereffend" : " · slotbetaling, deze termijn vereffend") : "") + ".";
    }

    static String describeMoney(BigDecimal amount, Currency currency) {
        String symbol = switch (currency) { case EUR -> "€ "; case USD -> "US$ "; case CNY -> "CN¥ "; };
        /* Belgian figures: a point every three digits, a comma before the cents. */
        return symbol + String.format(java.util.Locale.forLanguageTag("nl-BE"), "%,.2f",
                be.enrosed.shared.DocumentFormat.cents(amount));
    }

    /** What purchase_order.notes holds. */
    private static final int NOTES_LENGTH = 2000;

    /**
     * Adds an automatic line to a container's notes. One that no longer fits stays out (2026-12-17): the payments list and
     * the activity log have it, and full notes refused every next payment with a server error.
     */
    static String appendNote(String notes, String line) {
        if (notes == null || notes.isBlank()) return line;
        String joined = notes.stripTrailing() + "\n" + line;
        return joined.length() <= NOTES_LENGTH ? joined : notes;
    }

    /* ---- documents ----------------------------------------------------------- */

    public List<PurchaseDocument> documents(long orderId) {
        get(orderId);
        return documents == null || !documents.isResolvable() ? List.of() : documents.get().forOrder(orderId);
    }

    public PurchaseDocument document(long orderId, long documentId) {
        get(orderId);
        return documents.get().find(orderId, documentId).orElseThrow(() -> new NotFoundException("Document", documentId));
    }

    public java.io.InputStream documentData(PurchaseDocument document) {
        return photoStorage.get().read(document.storageKey());
    }

    /** Keeps a file with the container, in the same store as the photos. */
    @Transactional
    public PurchaseDocument addDocument(long orderId, PurchaseDocument.Kind kind, String label, Long paymentId,
                                        String filename, String contentType, byte[] bytes) {
        PurchaseOrder order = getForUpdate(orderId);
        if (bytes == null || bytes.length == 0) throw new BusinessRuleException("Het bestand is leeg");
        if (bytes.length > 25 * 1024 * 1024) throw new BusinessRuleException("Een bestand mag hoogstens 25 MB zijn");
        if (paymentId != null && payments != null && payments.isResolvable()
                && payments.get().forOrder(orderId).stream().noneMatch(payment -> paymentId.equals(payment.id()))) {
            throw new BusinessRuleException("Deze betaling hoort niet bij deze inkooporder");
        }
        if (paymentId != null) {
            long proofs = documents.get().forOrder(orderId).stream().filter(d -> paymentId.equals(d.paymentId())).count();
            if (proofs >= 5) throw new BusinessRuleException("Bij één betaling horen hoogstens vijf bewijsstukken");
        } else {
            /* Every category keeps room for a handful, not an archive; invoices for ten (corrections, extra invoices). */
            PurchaseDocument.Kind wanted = kind == null ? PurchaseDocument.Kind.OTHER : kind;
            long inKind = documents.get().forOrder(orderId).stream()
                    .filter(d -> d.paymentId() == null && d.kind() == wanted).count();
            boolean invoiceFile = wanted == PurchaseDocument.Kind.COMMERCIAL_INVOICE || wanted == PurchaseDocument.Kind.INVOICE
                    || wanted == PurchaseDocument.Kind.PROFORMA_INVOICE;
            if (invoiceFile && inKind >= 10) {
                throw new BusinessRuleException("Per container horen hoogstens tien factuurbestanden");
            }
            if (!invoiceFile && inKind >= 5) {
                throw new BusinessRuleException("Per categorie horen hoogstens vijf bestanden bij een order");
            }
        }
        String name = filename == null || filename.isBlank() ? "document" : filename.strip();
        String type = contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType;
        var stored = photoStorage.get().store(name, type, bytes);
        fireUploadCleanup(new PurchaseDocumentStorageCleanup.UploadReady(orderId, stored.storageKey()));
        PurchaseDocument saved = documents.get().save(new PurchaseDocument(null, orderId,
                kind == null ? PurchaseDocument.Kind.OTHER : kind,
                label == null || label.isBlank() ? null : label.strip(), name, type, bytes.length, stored.storageKey(),
                paymentId, currentActor().displayName(), java.time.Instant.now()));
        recordActivity(ActivityLogService.ACTION_DOCUMENT_ADDED, order, "Document toegevoegd",
                ActivityChangeSet.create()
                        .privateValue("document.filename", "Bestand", null, saved.originalFilename())
                        .add("document.kind", "Documenttype", null, saved.kind())
                        .privateValue("document.label", "Naam", null, saved.label())
                        .build());
        return saved;
    }

    /** The pencil next to an uploaded file: the title stays editable afterwards. */
    @Transactional
    public PurchaseDocument renameDocument(long orderId, long documentId, String label) {
        PurchaseOrder order = getForUpdate(orderId);
        PurchaseDocument current = document(orderId, documentId);
        String cleaned = label == null || label.isBlank() ? null : label.strip();
        PurchaseDocument renamed = documents.get().rename(orderId, documentId, cleaned)
                .orElseThrow(() -> new NotFoundException("Document", documentId));
        recordActivity(ActivityLogService.ACTION_DOCUMENT_RENAMED, order, "Documentnaam gewijzigd",
                ActivityChangeSet.create()
                        .privateValue("document.label", "Documentnaam", current.label(), renamed.label())
                        .build());
        return renamed;
    }

    @Transactional
    public void deleteDocument(long orderId, long documentId) {
        PurchaseOrder order = getForUpdate(orderId);
        PurchaseDocument document = document(orderId, documentId);
        /* An invoice keeps its number, date and amount without the file. */
        if (invoicesAvailable()) invoices.get().clearDocument(orderId, documentId);
        documents.get().delete(orderId, documentId);
        unlinkLegacyMedia(MediaLegacySourceType.PURCHASE_DOCUMENT, documentId);
        recordActivity(ActivityLogService.ACTION_DOCUMENT_DELETED, order, "Document verwijderd",
                ActivityChangeSet.create()
                        .privateValue("document.filename", "Bestand", document.originalFilename(), null)
                        .privateValue("document.label", "Naam", document.label(), null)
                        .build());
        fireDocumentDeleteCleanup(new PurchaseDocumentStorageCleanup.DeleteReady(
                orderId, List.of(document.storageKey())));
    }

    /**
     * Who is owed what, in euro: the supplier gets the goods; the forwarder
     * and customs get the road; the Enrosed kost is ours and nobody's invoice.
     * A CIF container (chosen on the container, never read from the incoterm
     * on paper) owes the supplier the transport before the border too: the
     * local costs in China and the sea freight, as a term of its own. Duty
     * and the local costs at arrival stay with Douane & transport. Only DDP
     * folds everything into the piece price. Customs value, duty and cost
     * prices never move: only who is paid does.
     */
    public Payable payable(PurchaseOrder order, LandedCost costing, String supplierIncoterm) {
        boolean ddp = order.deliveredDutyPaid();
        boolean cif = !ddp && order.cif();
        BigDecimal goods = Money.nz(costing.totals().goodsEur()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal transport = Money.nz(costing.totals().originEur()).add(Money.nz(costing.totals().freightEur()));
        BigDecimal supplierFreight = (cif ? transport : BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        BigDecimal logistics = ddp ? BigDecimal.ZERO
                : Money.nz(costing.totals().dutyEur()).add(Money.nz(costing.totals().destinationEur()))
                        .add(cif ? BigDecimal.ZERO : transport);
        return new Payable(goods.add(supplierFreight),
                logistics.setScale(2, RoundingMode.HALF_UP),
                costing.totals().extraRevenueEur(), ddp || cif, ddp, supplierFreight);
    }

    /**
     * @param supplierFreightEur the part of supplierEur that is the CIF
     *                           transport (local costs China and sea freight),
     *                           owed as the "Zeevracht (CIF)" term; zero otherwise.
     */
    public record Payable(BigDecimal supplierEur, BigDecimal logisticsEur, BigDecimal enrosedEur,
                          boolean freightInSupplierPrice, boolean ddp, BigDecimal supplierFreightEur) {
        /** Compatibility for callers written before CIF containers: no freight owed to the supplier. */
        public Payable(BigDecimal supplierEur, BigDecimal logisticsEur, BigDecimal enrosedEur,
                       boolean freightInSupplierPrice, boolean ddp) {
            this(supplierEur, logisticsEur, enrosedEur, freightInSupplierPrice, ddp, BigDecimal.ZERO.setScale(2));
        }
    }

    /**
     * What the order is waiting on from us: a box on the water without a
     * tracking reference, an instalment whose moment has come and is not
     * noted yet. Once ordered, something must always have been paid -
     * without a plan, the first payment itself is the open point.
     * The terms are the reconciliation's own, so the list asks for exactly
     * what the Betalingen tab shows open: netted per payee and on the
     * ordered quantities.
     */
    public List<String> attention(PurchaseOrder order, PurchaseReconciliation reconciliation) {
        var supplier = reconciliation == null ? null : reconciliation.streams().stream()
                .filter(stream -> stream.payee() == PurchasePayment.Payee.SUPPLIER).findFirst().orElse(null);
        return attention(order, supplier == null ? null : supplier.plannedEur(),
                supplier == null ? BigDecimal.ZERO : supplier.paidEur(),
                supplier != null && supplier.explicitlySettled() && supplier.finalized(),
                reconciliation == null ? List.of() : reconciliation.supplierInstalments());
    }

    /** Compatibility for callers with a payable of their own: the terms are rebuilt, netted, from it. */
    public List<String> attention(PurchaseOrder order, Payable payable) {
        List<PurchasePayment> supplierPayments = order.status() == PurchaseOrderStatus.CONCEPT || payable == null
                || payments == null || !payments.isResolvable() ? List.of()
                : payments.get().forOrder(order.id()).stream()
                        .filter(payment -> payment.payee() == PurchasePayment.Payee.SUPPLIER)
                        .toList();
        BigDecimal owed = payable == null ? null : payable.supplierEur();
        BigDecimal paid = supplierPayments.stream().map(PurchasePayment::amountEur)
                .filter(java.util.Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
        boolean wholeGroupSettled = supplierPayments.stream().anyMatch(PurchasePayment::settlesWholeGroup)
                && supplierPayments.stream().noneMatch(payment -> payment.amountEur() == null);
        BigDecimal freight = payable == null ? BigDecimal.ZERO : Money.nz(payable.supplierFreightEur());
        List<PurchaseReconciliation.SupplierInstalment> instalments = owed == null || owed.signum() <= 0 ? List.of()
                : SupplierPaymentAllocation.calculate(order, owed.subtract(freight), freight, supplierPayments);
        return attention(order, owed, paid, wholeGroupSettled, instalments);
    }

    private List<String> attention(PurchaseOrder order, BigDecimal owed, BigDecimal paid, boolean wholeGroupSettled,
                                   List<PurchaseReconciliation.SupplierInstalment> instalments) {
        List<String> items = new ArrayList<>();
        if (order.status() == PurchaseOrderStatus.ONDERWEG
                && (order.trackingReference() == null || order.trackingReference().isBlank())) {
            items.add("Track & trace ontbreekt");
        }
        if (order.status() == PurchaseOrderStatus.CONCEPT || owed == null || owed.signum() <= 0
                || payments == null || !payments.isResolvable()) {
            return items;
        }
        if (wholeGroupSettled) return items;
        if (instalments.isEmpty()) {
            if (paid.signum() == 0) items.add("Nog geen betaling genoteerd");
            return items;
        }
        for (var step : instalments) {
            if (step.finalized() || step.remainingEur().signum() <= 0) continue;
            boolean due = switch (step.due()) {
                case ORDERED -> true;
                case SHIPPED, FREIGHT -> order.status() == PurchaseOrderStatus.ONDERWEG
                        || order.status() == PurchaseOrderStatus.ONTVANGEN;
                case ARRIVED -> order.status() == PurchaseOrderStatus.ONTVANGEN;
            };
            if (due) items.add("Betaling open: " + step.label() + " ("
                    + describeMoney(step.remainingEur(), Currency.EUR) + ")");
        }
        return items;
    }

    /**
     * Corrects a payment that was noted wrong - the day, the amount, the
     * description or who got it - and rewrites its diary line.
     */
    @Transactional
    public PurchasePayment updatePayment(long orderId, long paymentId, LocalDate paidOn, BigDecimal amount,
                                         Currency currency, String label, PurchasePayment.Payee payee, boolean settles) {
        return updatePayment(orderId, paymentId, paidOn, amount, currency, label, payee, settles, null, false);
    }

    @Transactional
    public PurchasePayment updatePayment(long orderId, long paymentId, LocalDate paidOn, BigDecimal amount,
                                         Currency currency, String label, PurchasePayment.Payee payee, boolean settles,
                                         PaymentTerms.Moment instalmentDue) {
        return updatePayment(orderId, paymentId, paidOn, amount, currency, label, payee, settles, instalmentDue, true);
    }

    @Transactional
    public PurchasePayment updatePayment(long orderId, long paymentId, LocalDate paidOn, BigDecimal amount,
                                         Currency currency, String label, PurchasePayment.Payee payee, boolean settles,
                                         PaymentTerms.Moment instalmentDue, boolean instalmentDueProvided) {
        return updatePayment(orderId, paymentId, paidOn, amount, currency, label, payee, settles, instalmentDue,
                instalmentDueProvided, null);
    }

    /**
     * Corrects a payment; a bank euro amount, when given, replaces the stored
     * euro value even when the foreign amount itself did not change.
     */
    @Transactional
    public PurchasePayment updatePayment(long orderId, long paymentId, LocalDate paidOn, BigDecimal amount,
                                         Currency currency, String label, PurchasePayment.Payee payee, boolean settles,
                                         PaymentTerms.Moment instalmentDue, boolean instalmentDueProvided,
                                         BigDecimal amountEur) {
        return updatePayment(orderId, paymentId, paidOn, amount, currency, label, payee, settles, instalmentDue,
                instalmentDueProvided, amountEur, null, false, false);
    }

    /**
     * Corrects a payment, optionally naming its invoice ({@code invoiceIdProvided};
     * null then means automatic, while an omitted invoice keeps the stored
     * choice). A payment paid in several transfers stays one payment: with
     * {@code applyToGroup} the description, payee, settlement, term and the
     * invoice go to every transfer, each keeping its own day and amount;
     * without it only one transfer's own amount, day and description may
     * change.
     */
    @Transactional
    public PurchasePayment updatePayment(long orderId, long paymentId, LocalDate paidOn, BigDecimal amount,
                                         Currency currency, String label, PurchasePayment.Payee payee, boolean settles,
                                         PaymentTerms.Moment instalmentDue, boolean instalmentDueProvided,
                                         BigDecimal amountEur, Long invoiceId, boolean invoiceIdProvided,
                                         boolean applyToGroup) {
        PurchaseOrder order = getForUpdate(orderId);
        PurchasePayment before = payments.get().forOrder(orderId).stream()
                .filter(candidate -> candidate.id() != null && candidate.id() == paymentId)
                .findFirst().orElseThrow(() -> new NotFoundException("Betaling", paymentId));
        List<PurchasePayment> group = before.groupId() == null ? List.of() : payments.get().inGroup(before.groupId());
        if (!applyToGroup && group.size() >= 2 && (payee != null && payee != before.payee()
                || instalmentDueProvided && instalmentDue != before.instalmentDue()
                || settles != before.settles()
                || invoiceIdProvided && !Objects.equals(invoiceId, before.invoiceId()))) {
            throw new BusinessRuleException("Deze betaling is verdeeld over " + group.size()
                    + " transacties; pas de transacties samen aan");
        }
        PurchasePayment after = correctPayment(order, before, paidOn, amount, currency, label, payee, settles,
                instalmentDue, instalmentDueProvided, amountEur, invoiceId, invoiceIdProvided);
        if (applyToGroup && group.size() >= 2) {
            for (PurchasePayment member : group) {
                if (member.id() == null || member.id() == paymentId) continue;
                /* Each transfer keeps its own day and money, so a linked one passes the bank lock. */
                correctPayment(getForUpdate(orderId), member, member.paidOn(), member.amount(), member.currency(),
                        label, payee, settles, instalmentDue, instalmentDueProvided, null, invoiceId, invoiceIdProvided);
            }
        }
        return after;
    }

    /** One payment corrected in place, with its diary line and its own activity. */
    private PurchasePayment correctPayment(PurchaseOrder order, PurchasePayment before, LocalDate paidOn,
                                           BigDecimal amount, Currency currency, String label,
                                           PurchasePayment.Payee payee, boolean settles,
                                           PaymentTerms.Moment instalmentDue, boolean instalmentDueProvided,
                                           BigDecimal amountEur, Long invoiceId, boolean invoiceIdProvided) {
        long orderId = order.id();
        long paymentId = before.id();
        PaymentTerms.Moment due = instalmentDueProvided ? instalmentDue : before.instalmentDue();
        requireInstalmentDue(order, payee == null ? before.payee() : payee, due);
        if (amount == null || amount.signum() <= 0) throw new BusinessRuleException("Geef een bedrag groter dan nul op");
        BigDecimal recordedAmount = amount.setScale(2, RoundingMode.HALF_UP);
        if (recordedAmount.signum() <= 0) throw new BusinessRuleException("Geef een bedrag groter dan nul op");
        Currency money = currency == null ? before.currency() : currency;
        /* A credit offset onto this order carries the credit's amount; only the other container can undo it. */
        PurchaseSupplierCredit offsetCredit = offsetCreditFor(paymentId).orElse(null);
        if (offsetCredit != null && (recordedAmount.compareTo(before.amount()) != 0 || money != before.currency()
                || payee != null && payee != before.payee())) {
            throw new BusinessRuleException("Deze betaling is een verrekend tegoed van "
                    + orderNumber(offsetCredit.orderId()) + "; maak de verrekening daar ongedaan");
        }
        PurchasePayment.Payee to = payee == null ? before.payee() : payee;
        List<PurchaseInvoice> orderInvoices = invoices(orderId);
        Long chosenInvoice;
        if (invoiceIdProvided) {
            chosenInvoice = invoiceId;
            if (invoiceId != null) requireInvoice(order, to, invoiceId);
        } else {
            Long stored = before.invoiceId();
            /* Moved to another payee: an invoice it may no longer carry goes back to automatic. */
            boolean carried = stored == null || to == before.payee() || orderInvoices.stream().anyMatch(invoice ->
                    stored.equals(invoice.id()) && InvoiceAssignment.mayCarry(invoice, to, order.inspectionPaidViaSupplier()));
            chosenInvoice = carried ? stored : null;
        }
        // Date, label, recipient and settlement corrections never revalue an
        // existing bank movement at an exchange rate edited since registration.
        boolean unchangedMoney = money == before.currency() && before.amount() != null
                && recordedAmount.compareTo(before.amount()) == 0 && before.amountEur() != null;
        BigDecimal eur = amountEur != null ? requireBankAmount(amountEur, money, recordedAmount)
                : unchangedMoney ? before.amountEur() : switch (money) {
            case EUR -> recordedAmount;
            case USD -> recordedAmount.multiply(Money.nz(order.usdToEurGoods()));
            case CNY -> recordedAmount.multiply(Money.nz(order.cnyToUsd())).multiply(Money.nz(order.usdToEurGoods()));
        };
        if (before.bankStatementLineId() != null && (eur.setScale(2, RoundingMode.HALF_UP).compareTo(before.amountEur()) != 0
                || !unchangedMoney || paidOn != null && !paidOn.equals(before.paidOn()))) {
            throw new BusinessRuleException("Deze betaling is aan een banktransactie gekoppeld; maak de koppeling eerst los");
        }
        PurchasePayment after = payments.get().save(new PurchasePayment(before.id(), orderId,
                paidOn != null ? paidOn : before.paidOn(),
                recordedAmount, money, eur.setScale(2, java.math.RoundingMode.HALF_UP),
                label == null || label.isBlank() ? null : label.strip(),
                before.actor(), before.recordedAt(), to, settles, due,
                /* The bank line that carried it is the bank's to set; a correction keeps it, and its group. */
                before.bankStatementLineId(), before.groupId(), chosenInvoice));
        String notes = appendNote(removeNoteLine(order.notes(), paymentNoteLine(before)), paymentNoteLine(after));
        orders.save(order.withReceipt(order.status(), order.receivedOn(), order.paidTotalEur(), order.stockBooked(),
                notes, order.lines()));
        if (offsetCredit != null && !Objects.equals(offsetCredit.settledOn(), after.paidOn())) {
            /* The credit was settled the day its offset payment says. */
            supplierCredits.get().save(offsetCredit.with(offsetCredit.amount(), offsetCredit.currency(),
                    offsetCredit.amountEur(), offsetCredit.reason(), offsetCredit.note(), offsetCredit.status(),
                    after.paidOn(), offsetCredit.offsetOrderId(), offsetCredit.offsetPaymentId()));
        }
        ActivityChangeSet changes = ActivityChangeSet.create()
                .add("payment.amount", "Bedrag", before.amount(), after.amount())
                .add("payment.currency", "Valuta", before.currency(), after.currency())
                .add("payment.date", "Betaald op", before.paidOn(), after.paidOn())
                .add("payment.payee", "Begunstigde", before.payee().dutchLabel(), after.payee().dutchLabel())
                .add("payment.settles", "Slotbetaling", before.settles() ? "ja" : "nee", after.settles() ? "ja" : "nee")
                .add("payment.instalmentDue", "Betaaltermijn", before.instalmentDue(), after.instalmentDue())
                .add("payment.invoice", "Factuur", invoiceNumber(orderInvoices, before.invoiceId()),
                        invoiceNumber(orderInvoices, after.invoiceId()));
        if (amountEur != null) changes.add("payment.amountEur", "In euro", before.amountEur(), after.amountEur());
        recordActivity(ActivityLogService.ACTION_UPDATED, order, "Betaling gewijzigd",
                changes.privateValue("payment.label", "Omschrijving", before.label(), after.label())
                        .build());
        return after;
    }

    /** The number of a named invoice for the activity log; "automatisch" without a choice. */
    private static String invoiceNumber(List<PurchaseInvoice> orderInvoices, Long invoiceId) {
        if (invoiceId == null) return "automatisch";
        return orderInvoices.stream().filter(invoice -> invoiceId.equals(invoice.id()))
                .map(PurchaseInvoice::number).findFirst().orElse("factuur #" + invoiceId);
    }

    @Transactional
    public void deletePayment(long orderId, long paymentId) {
        PurchaseOrder order = getForUpdate(orderId);
        PurchasePayment payment = payments.get().forOrder(orderId).stream()
                .filter(candidate -> candidate.id() != null && candidate.id() == paymentId)
                .findFirst().orElseThrow(() -> new NotFoundException("Betaling", paymentId));
        if (payment.bankStatementLineId() != null) {
            throw new BusinessRuleException("Deze betaling is aan een banktransactie gekoppeld; maak de koppeling eerst los");
        }
        PurchaseSupplierCredit offsetCredit = offsetCreditFor(paymentId).orElse(null);
        if (!payments.get().delete(orderId, paymentId)) throw new NotFoundException("Betaling", paymentId);
        if (adjustmentsAvailable()) bankAdjustments.get().delete(paymentId);
        regroupAfterDelete(orderId, payment);
        /* The diary line the payment wrote goes with it. */
        String cleaned = removeNoteLine(order.notes(), paymentNoteLine(payment));
        if (!java.util.Objects.equals(cleaned, order.notes())) {
            orders.save(order.withReceipt(order.status(), order.receivedOn(), order.paidTotalEur(),
                    order.stockBooked(), cleaned, order.lines()));
        }
        if (offsetCredit != null) reopenOffsetCredit(offsetCredit, order);
        recordActivity(ActivityLogService.ACTION_PAYMENT_DELETED, order, "Betaling verwijderd",
                ActivityChangeSet.create()
                        .add("payment.amount", "Bedrag", payment.amount(), null)
                        .add("payment.currency", "Valuta", payment.currency(), null)
                        .add("payment.date", "Betaald op", payment.paidOn(), null)
                        .add("payment.payee", "Begunstigde", payment.payee().dutchLabel(), null)
                        .build());
    }

    /**
     * A transfer that just came off its bank line goes back into the open
     * transfer of the same payment: one open transfer holding both amounts, on
     * the open one's day (it never followed a bank day). The lower id stays, so
     * the payment's first row keeps its id, its files and its closing
     * references; the other row goes (its files to the lowest remaining
     * transfer). What either row was before it followed the bank is
     * forgotten: neither is on the bank now. Both must be off the bank, in one
     * group and in one currency.
     */
    @Transactional
    public PurchasePayment mergeTransfer(long orderId, long freedId, long openId, String summary) {
        PurchaseOrder order = getForUpdate(orderId);
        PurchasePayment freed = storedPayment(orderId, freedId);
        PurchasePayment open = storedPayment(orderId, openId);
        if (freed.bankStatementLineId() != null || open.bankStatementLineId() != null) {
            throw new BusinessRuleException("Deze betaling staat al op de bank; maak de koppeling eerst los");
        }
        if (freedId == openId || freed.groupId() == null || !freed.groupId().equals(open.groupId())
                || freed.currency() != open.currency()) {
            throw new BusinessRuleException("Alleen transacties van dezelfde betaling kunnen samen");
        }
        PurchasePayment keep = freedId < openId ? freed : open;
        PurchasePayment drop = keep == freed ? open : freed;
        List<PurchasePayment> group = payments.get().inGroup(keep.groupId());
        PurchasePayment merged = payments.get().save(new PurchasePayment(keep.id(), orderId, open.paidOn(),
                money(freed.amount().add(open.amount())), keep.currency(), money(freed.amountEur().add(open.amountEur())),
                keep.label(), keep.actor(), keep.recordedAt(), keep.payee(), keep.settles(), keep.instalmentDue(),
                null, keep.groupId(), keep.invoiceId()));
        if (!payments.get().delete(orderId, drop.id())) throw new NotFoundException("Betaling", drop.id());
        if (adjustmentsAvailable()) {
            bankAdjustments.get().delete(drop.id());
            bankAdjustments.get().delete(keep.id());
        }
        regroupAfterDelete(orderId, drop);
        String notes = removeNoteLine(order.notes(), paymentNoteLine(drop));
        notes = replaceNoteLine(notes, paymentNoteLine(keep), paymentNoteLine(merged));
        orders.save(order.withReceipt(order.status(), order.receivedOn(), order.paidTotalEur(), order.stockBooked(),
                notes, order.lines()));
        recordActivity(ActivityLogService.ACTION_UPDATED, order, summary, ActivityChangeSet.create()
                .add("payment.amount", "Bedrag", keep.amount(), merged.amount())
                .add("payment.date", "Betaald op", keep.paidOn(), merged.paidOn())
                .add("payment.parts", "Transacties", group.size(), group.size() - 1)
                .build());
        return storedPayment(orderId, keep.id());
    }

    /** One transfer of a payment paid in parts: its amount in the payment's currency, its euro value, its day. */
    public record PaymentPart(BigDecimal amount, BigDecimal amountEur, LocalDate paidOn) {}

    /**
     * Splits one payment that is not on the bank yet into transfers, one row
     * each, so every transfer keeps its own bank day (what the year-end
     * closing reads). The first part keeps the payment's id, and with it its
     * proof files, its offset links and its frozen closing references; the
     * others are new rows. Every part keeps the payee, term, settlement,
     * description and invoice, and joins the payment's group. The bank links
     * are the caller's: this only writes the payments and the diary.
     */
    @Transactional
    public List<PurchasePayment> splitPayment(long orderId, long paymentId, List<PaymentPart> parts) {
        return splitPayment(orderId, paymentId, parts,
                "Betaling verdeeld over " + (parts == null ? 0 : parts.size()) + " banktransacties");
    }

    @Transactional
    public List<PurchasePayment> splitPayment(long orderId, long paymentId, List<PaymentPart> parts, String summary) {
        PurchaseOrder order = getForUpdate(orderId);
        PurchasePayment original = storedPayment(orderId, paymentId);
        if (original.bankStatementLineId() != null) {
            throw new BusinessRuleException("Deze betaling staat al op de bank; maak de koppeling eerst los");
        }
        if (offsetCreditFor(paymentId).isPresent()) {
            throw new BusinessRuleException("Een verrekend leverancierstegoed is geen bankbetaling");
        }
        if (parts == null || parts.size() < 2 || parts.size() > 10) {
            throw new BusinessRuleException("Kies één tot tien banktransacties");
        }
        BigDecimal amount = BigDecimal.ZERO;
        BigDecimal amountEur = BigDecimal.ZERO;
        for (PaymentPart part : parts) {
            if (part == null || part.paidOn() == null || part.amount() == null || part.amountEur() == null
                    || part.amount().signum() <= 0 || part.amountEur().signum() <= 0) {
                throw new BusinessRuleException("Elk deel moet groter dan nul zijn");
            }
            amount = amount.add(part.amount());
            amountEur = amountEur.add(part.amountEur());
        }
        /* The stored totals never change by a split, to the cent. */
        if (amount.compareTo(original.amount()) != 0 || amountEur.compareTo(original.amountEur()) != 0) {
            throw new BusinessRuleException("De delen moeten samen de betaling zijn");
        }
        long root = original.groupRoot();
        List<PurchasePayment> saved = new ArrayList<>();
        PaymentPart first = parts.getFirst();
        saved.add(payments.get().save(new PurchasePayment(original.id(), orderId, first.paidOn(),
                money(first.amount()), original.currency(), money(first.amountEur()), original.label(),
                original.actor(), original.recordedAt(), original.payee(), original.settles(), original.instalmentDue(),
                null, root, original.invoiceId())));
        String actorName = currentActor().displayName();
        Instant now = Instant.now();
        for (PaymentPart part : parts.subList(1, parts.size())) {
            saved.add(payments.get().save(new PurchasePayment(null, orderId, part.paidOn(), money(part.amount()),
                    original.currency(), money(part.amountEur()), original.label(), actorName, now, original.payee(),
                    original.settles(), original.instalmentDue(), null, root, original.invoiceId())));
        }
        String notes = removeNoteLine(order.notes(), paymentNoteLine(original));
        for (PurchasePayment part : saved) notes = appendNote(notes, paymentNoteLine(part));
        orders.save(order.withReceipt(order.status(), order.receivedOn(), order.paidTotalEur(), order.stockBooked(),
                notes, order.lines()));
        recordActivity(ActivityLogService.ACTION_UPDATED, order, summary, ActivityChangeSet.create()
                .add("payment.amount", "Bedrag", original.amount(), saved.getFirst().amount())
                .add("payment.date", "Betaald op", original.paidOn(), saved.getFirst().paidOn())
                .add("payment.parts", "Transacties", null, saved.size())
                .build());
        return saved;
    }

    /**
     * A payment whose transfers are all on the bank grows by one more
     * transfer: a new row in its group (one row becomes a group with it), on
     * the new transfer's day, with the payee, term, settlement, description
     * and invoice of the payment. The rows already on the bank keep their
     * money, day and link. The bank link of the new row is the caller's.
     */
    @Transactional
    public PurchasePayment addTransfer(long orderId, long paymentId, PaymentPart part, String summary) {
        PurchaseOrder order = getForUpdate(orderId);
        PurchasePayment original = storedPayment(orderId, paymentId);
        if (offsetCreditFor(paymentId).isPresent()) {
            throw new BusinessRuleException("Een verrekend leverancierstegoed is geen bankbetaling");
        }
        if (part == null || part.paidOn() == null || part.amount() == null || part.amountEur() == null
                || money(part.amount()).signum() <= 0 || money(part.amountEur()).signum() <= 0) {
            throw new BusinessRuleException("Elk deel moet groter dan nul zijn");
        }
        long root = original.groupRoot();
        List<PurchasePayment> group = original.groupId() == null ? List.of(original) : payments.get().inGroup(root);
        if (group.stream().anyMatch(member -> member.bankStatementLineId() == null)) {
            throw new BusinessRuleException("Koppel eerst de open transactie van deze betaling");
        }
        if (group.size() >= 10) throw new BusinessRuleException("Een betaling heeft hoogstens tien transacties");
        if (original.groupId() == null) payments.get().setGroup(List.of(original.id()), root);
        PurchasePayment added = payments.get().save(new PurchasePayment(null, orderId, part.paidOn(),
                money(part.amount()), original.currency(), money(part.amountEur()), original.label(),
                currentActor().displayName(), Instant.now(), original.payee(), original.settles(),
                original.instalmentDue(), null, root, original.invoiceId()));
        orders.save(order.withReceipt(order.status(), order.receivedOn(), order.paidTotalEur(), order.stockBooked(),
                appendNote(order.notes(), paymentNoteLine(added)), order.lines()));
        BigDecimal before = group.stream().map(PurchasePayment::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        ActivityChangeSet changes = ActivityChangeSet.create()
                .add("payment.amount", "Bedrag", before, before.add(added.amount()))
                .add("payment.parts", "Transacties", group.size(), group.size() + 1)
                .add("payment.date", "Betaald op", null, added.paidOn());
        if (added.currency() != Currency.EUR) changes.add("payment.amountEur", "In euro", null, added.amountEur());
        recordActivity(ActivityLogService.ACTION_UPDATED, order, summary, changes.build());
        return added;
    }

    /**
     * A payment that goes onto a bank line takes the line's day: one row is
     * one transfer on the bank's day. Its diary line follows; nothing else
     * changes. Unchanged when the day already agrees.
     */
    @Transactional
    public PurchasePayment redatePayment(long orderId, long paymentId, LocalDate day, String summary) {
        PurchaseOrder order = getForUpdate(orderId);
        PurchasePayment before = storedPayment(orderId, paymentId);
        if (day == null || day.equals(before.paidOn())) return before;
        PurchasePayment after = payments.get().save(new PurchasePayment(before.id(), orderId, day, before.amount(),
                before.currency(), before.amountEur(), before.label(), before.actor(), before.recordedAt(),
                before.payee(), before.settles(), before.instalmentDue(), before.bankStatementLineId(),
                before.groupId(), before.invoiceId()));
        orders.save(order.withReceipt(order.status(), order.receivedOn(), order.paidTotalEur(), order.stockBooked(),
                replaceNoteLine(order.notes(), paymentNoteLine(before), paymentNoteLine(after)), order.lines()));
        recordActivity(ActivityLogService.ACTION_UPDATED, order, summary, ActivityChangeSet.create()
                .add("payment.date", "Betaald op", before.paidOn(), after.paidOn())
                .build());
        return after;
    }

    /**
     * A payment that goes onto a bank line follows it: it takes the line's
     * day and, when {@code amountEur} is given, the line's euro. A euro
     * payment's amount is that euro; a foreign payment keeps its own amount
     * (the bank's euro sets its rate). Its diary line is rewritten in place
     * and the activity keeps what it was. Unchanged when nothing differs.
     * The bank link is the caller's, after this: a payment already on the
     * bank never changes here.
     */
    @Transactional
    public PurchasePayment followBankLine(long orderId, long paymentId, LocalDate day, BigDecimal amountEur,
                                          String summary) {
        PurchaseOrder order = getForUpdate(orderId);
        PurchasePayment before = storedPayment(orderId, paymentId);
        LocalDate paidOn = day == null ? before.paidOn() : day;
        BigDecimal eur = amountEur == null ? before.amountEur() : money(amountEur);
        BigDecimal amount = before.currency() == Currency.EUR ? eur : before.amount();
        if (paidOn.equals(before.paidOn()) && eur.compareTo(before.amountEur()) == 0
                && amount.compareTo(before.amount()) == 0) {
            return before;
        }
        if (before.bankStatementLineId() != null) {
            throw new BusinessRuleException("Deze betaling staat al op de bank; maak de koppeling eerst los");
        }
        if (eur.signum() <= 0 || amount.signum() <= 0) throw new BusinessRuleException("Geef een bedrag groter dan nul op");
        PurchasePayment after = payments.get().save(new PurchasePayment(before.id(), orderId, paidOn, amount,
                before.currency(), eur, before.label(), before.actor(), before.recordedAt(), before.payee(),
                before.settles(), before.instalmentDue(), before.bankStatementLineId(), before.groupId(),
                before.invoiceId()));
        orders.save(order.withReceipt(order.status(), order.receivedOn(), order.paidTotalEur(), order.stockBooked(),
                replaceNoteLine(order.notes(), paymentNoteLine(before), paymentNoteLine(after)), order.lines()));
        ActivityChangeSet changes = ActivityChangeSet.create()
                .add("payment.date", "Betaald op", before.paidOn(), after.paidOn())
                .add("payment.amount", "Bedrag", before.amount(), after.amount());
        if (before.currency() != Currency.EUR) changes.add("payment.amountEur", "In euro", before.amountEur(), after.amountEur());
        recordActivity(ActivityLogService.ACTION_UPDATED, order, summary, changes.build());
        return after;
    }

    /**
     * The bank line carried more than the goods payment and the rest is the
     * inspection paid through the supplier: a new inspection payment
     * (Inspectie &amp; andere kosten) of that rest, on the goods' day, in the
     * goods' currency at the goods' own booked rate. The container's flag
     * goes on. The bank link is the caller's: the line then carries the goods
     * and the inspection, its total unchanged.
     */
    @Transactional
    public PurchasePayment addInspectionRest(long orderId, long goodsPaymentId, BigDecimal restEur) {
        PurchaseOrder order = getForUpdate(orderId);
        PurchasePayment goods = storedPayment(orderId, goodsPaymentId);
        if (goods.payee() != PurchasePayment.Payee.SUPPLIER || goods.instalmentDue() == PaymentTerms.Moment.FREIGHT
                || offsetCreditFor(goodsPaymentId).isPresent()
                || order.inspectionCostEur() == null || order.inspectionCostEur().signum() <= 0) {
            throw new BusinessRuleException(INSPECTION_REST_REFUSED);
        }
        if (restEur == null || restEur.signum() <= 0) throw new BusinessRuleException("Geef een inspectiebedrag groter dan nul op");
        BigDecimal partEur = money(restEur);
        BigDecimal part = goods.currency() == Currency.EUR ? partEur
                : goods.amount().multiply(partEur).divide(goods.amountEur(), 2, RoundingMode.HALF_UP);
        if (part.signum() <= 0) throw new BusinessRuleException("Geef een inspectiebedrag groter dan nul op");
        String name = (goods.label() == null ? "Betaling" : goods.label()) + " · inspectie";
        PurchasePayment inspection = payments.get().save(new PurchasePayment(null, orderId, goods.paidOn(), part,
                goods.currency(), partEur, name.length() > 255 ? name.substring(0, 255) : name,
                currentActor().displayName(), Instant.now(), PurchasePayment.Payee.SEPARATE, false, null,
                null, null, null));
        boolean flagChanged = !order.inspectionPaidViaSupplier();
        PurchaseOrder flagged = order.withInspectionViaSupplier(true);
        orders.save(flagged.withReceipt(flagged.status(), flagged.receivedOn(), flagged.paidTotalEur(),
                flagged.stockBooked(), appendNote(order.notes(), paymentNoteLine(inspection)), flagged.lines()));
        ActivityChangeSet changes = ActivityChangeSet.create()
                .add("payment.inspection", "Inspectie via leverancier", null, inspection.amount());
        if (goods.currency() != Currency.EUR) changes.add("payment.amountEur", "In euro", null, inspection.amountEur());
        if (flagChanged) changes.add("inspectionViaSupplier", "Inspectie via leverancier", "nee", "ja");
        recordActivity(ActivityLogService.ACTION_PAYMENT_ADDED, order,
                "Rest van de banktransactie als inspectie via leverancier geboekt", changes.build());
        return inspection;
    }

    /** Why the rest of a larger bank line cannot be booked as the inspection. */
    public static final String INSPECTION_REST_REFUSED = "Rest als inspectie via leverancier kan alleen bij een "
            + "goederenbetaling aan de leverancier van een container met inspectiekost";

    /**
     * Splits the inspection paid through the supplier off a goods payment: the
     * goods payment keeps its id, bank line, group, term, settlement, invoice
     * and day and is lowered by the part; a new inspection payment (Inspectie
     * & andere kosten) takes the part on the same day and the same bank line,
     * so the transfer's total stays what the bank says. The container's flag
     * goes on. Both rows are written as they are, not through the correction
     * flow: this is the one write that changes a linked payment's money, and
     * only with the line total unchanged. The caller checks the amounts.
     */
    @Transactional
    public List<PurchasePayment> splitInspection(long orderId, long paymentId, BigDecimal part, BigDecimal partEur,
                                                 String label) {
        PurchaseOrder order = getForUpdate(orderId);
        PurchasePayment goods = storedPayment(orderId, paymentId);
        if (goods.origin() != null) {
            throw new BusinessRuleException("Inspectie afsplitsen is niet beschikbaar bij deze betaalbron; wijzig eerst de betaalbron naar Eigen bankrekening");
        }
        if (goods.payee() != PurchasePayment.Payee.SUPPLIER || goods.instalmentDue() == PaymentTerms.Moment.FREIGHT
                || offsetCreditFor(paymentId).isPresent()) {
            throw new BusinessRuleException("Splits de inspectie af van een goederenbetaling aan de leverancier");
        }
        if (part == null || partEur == null || part.signum() <= 0 || partEur.signum() <= 0) {
            throw new BusinessRuleException("Geef een inspectiebedrag groter dan nul op");
        }
        if (part.compareTo(goods.amount()) >= 0 || partEur.compareTo(goods.amountEur()) >= 0) {
            throw new BusinessRuleException("Het inspectiedeel moet kleiner zijn dan de betaling ("
                    + describeMoney(goods.amountEur(), Currency.EUR) + ")");
        }
        PurchasePayment lowered = payments.get().save(new PurchasePayment(goods.id(), orderId, goods.paidOn(),
                money(goods.amount().subtract(part)), goods.currency(), money(goods.amountEur().subtract(partEur)),
                goods.label(), goods.actor(), goods.recordedAt(), goods.payee(), goods.settles(), goods.instalmentDue(),
                goods.bankStatementLineId(), goods.groupId(), goods.invoiceId()));
        String name = label != null && !label.isBlank() ? label.strip()
                : (goods.label() == null ? "Betaling" : goods.label()) + " · inspectie";
        PurchasePayment inspection = payments.get().save(new PurchasePayment(null, orderId, goods.paidOn(),
                money(part), goods.currency(), money(partEur), name.length() > 255 ? name.substring(0, 255) : name,
                currentActor().displayName(), Instant.now(), PurchasePayment.Payee.SEPARATE, false, null,
                goods.bankStatementLineId(), null, null));
        boolean flagChanged = !order.inspectionPaidViaSupplier();
        String notes = appendNote(replaceNoteLine(order.notes(), paymentNoteLine(goods), paymentNoteLine(lowered)),
                paymentNoteLine(inspection));
        PurchaseOrder flagged = order.withInspectionViaSupplier(true);
        orders.save(flagged.withReceipt(flagged.status(), flagged.receivedOn(), flagged.paidTotalEur(),
                flagged.stockBooked(), notes, flagged.lines()));
        ActivityChangeSet changes = ActivityChangeSet.create()
                .add("payment.amount", "Bedrag", goods.amount(), lowered.amount())
                .add("payment.inspection", "Inspectie via leverancier", null, inspection.amount());
        if (flagChanged) changes.add("inspectionViaSupplier", "Inspectie via leverancier", "nee", "ja");
        recordActivity(ActivityLogService.ACTION_PAYMENT_ADDED, order,
                "Inspectie via leverancier afgesplitst van de betaling aan de leverancier", changes.build());
        return List.of(lowered, inspection);
    }

    private PurchasePayment storedPayment(long orderId, long paymentId) {
        return payments.get().forOrder(orderId).stream()
                .filter(candidate -> candidate.id() != null && candidate.id() == paymentId)
                .findFirst().orElseThrow(() -> new NotFoundException("Betaling", paymentId));
    }

    private static BigDecimal money(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * A transfer of a payment paid in parts is gone: its files go to the
     * lowest remaining transfer (or to the container when none is left), a
     * single remaining transfer is a plain payment again, and a group that
     * lost its root is named after its lowest remaining transfer. So a group
     * id always names a member that carries it.
     */
    private void regroupAfterDelete(long orderId, PurchasePayment deleted) {
        List<PurchasePayment> remaining = deleted.groupId() == null ? List.of()
                : payments.get().inGroup(deleted.groupId()).stream()
                        .filter(member -> !Objects.equals(member.id(), deleted.id())).toList();
        Long lowest = remaining.stream().map(PurchasePayment::id).filter(Objects::nonNull)
                .min(Long::compare).orElse(null);
        if (documents != null && documents.isResolvable()) {
            documents.get().reassignPayment(orderId, deleted.id(), lowest);
        }
        if (remaining.size() == 1) {
            payments.get().setGroup(List.of(remaining.getFirst().id()), null);
        } else if (remaining.size() >= 2 && Objects.equals(deleted.id(), deleted.groupId())) {
            payments.get().setGroup(remaining.stream().map(PurchasePayment::id).toList(), lowest);
        }
    }

    /**
     * The payment that took a credit is gone: the credit is to receive again,
     * and the diary of the order it belongs to loses its offset line.
     */
    private void reopenOffsetCredit(PurchaseSupplierCredit credit, PurchaseOrder target) {
        supplierCredits.get().save(credit.reopened());
        PurchaseOrder source = orders.findByIdForUpdate(credit.orderId()).orElse(null);
        if (source == null) return;
        String cleaned = removeNoteLine(source.notes(),
                PurchaseSupplierCreditService.offsetNoteLine(credit, target.number()));
        if (!Objects.equals(cleaned, source.notes())) {
            orders.save(source.withReceipt(source.status(), source.receivedOn(), source.paidTotalEur(),
                    source.stockBooked(), cleaned, source.lines()));
        }
        recordActivity(ActivityLogService.ACTION_UPDATED, source,
                "Verrekening van het tegoed ongedaan gemaakt: de betaling op " + target.number() + " is verwijderd",
                ActivityChangeSet.create()
                        .add("credit.status", "Tegoed leverancier", credit.status().dutchLabel(),
                                PurchaseSupplierCredit.Status.OPEN.dutchLabel())
                        .build());
    }

    /** The number of an order for a message; the id when it is no longer on the list. */
    String orderNumber(long orderId) {
        return orders.findById(orderId).map(PurchaseOrder::number).orElse("inkooporder " + orderId);
    }

    /** Removes one complete exact entry, including a multi-line description; never matches on amount alone. */
    static String removeNoteLine(String notes, String line) {
        if (notes == null || notes.isBlank()) return notes;
        List<String> kept = new ArrayList<>(java.util.Arrays.asList(notes.split("\\R", -1)));
        String[] expected = line.split("\\R", -1);
        int found = indexOfEntry(kept, expected);
        if (found < 0) return notes;
        kept.subList(found, found + expected.length).clear();
        String joined = String.join("\n", kept).replaceAll("\n{3,}", "\n\n").strip();
        return joined.isBlank() ? null : joined;
    }

    /** Rewrites one exact entry where it stands; appends the new one when the old one is no longer there. */
    static String replaceNoteLine(String notes, String before, String after) {
        if (before.equals(after)) return notes;
        if (notes == null || notes.isBlank()) return appendNote(notes, after);
        List<String> kept = new ArrayList<>(java.util.Arrays.asList(notes.split("\\R", -1)));
        String[] expected = before.split("\\R", -1);
        int found = indexOfEntry(kept, expected);
        if (found < 0) return appendNote(notes, after);
        kept.subList(found, found + expected.length).clear();
        kept.addAll(found, java.util.Arrays.asList(after.split("\\R", -1)));
        String joined = String.join("\n", kept);
        /* A longer line that no longer fits: the old one goes, it no longer says what happened. */
        return joined.length() <= NOTES_LENGTH ? joined : removeNoteLine(notes, before);
    }

    private static int indexOfEntry(List<String> lines, String[] expected) {
        for (int start = 0; start <= lines.size() - expected.length; start++) {
            boolean matches = true;
            for (int offset = 0; offset < expected.length; offset++) {
                if (!lines.get(start + offset).strip().equals(expected[offset].strip())) {
                    matches = false;
                    break;
                }
            }
            if (matches) return start;
        }
        return -1;
    }

    /** One line of a receipt: what arrived, what broke, and an optional explicit euro value per piece. */
    public record ReceivedLine(Long productId, Integer received, Integer damaged,
                               BigDecimal unitValueEur, String issueNote) {
        /** Compatibility for clients and tests from before receipt valuation. */
        public ReceivedLine(Long productId, Integer received, Integer damaged) {
            this(productId, received, damaged, null, null);
        }

        public ReceivedLine(Long productId, Integer received, Integer damaged, BigDecimal unitValueEur) {
            this(productId, received, damaged, unitValueEur, null);
        }
    }

    public record Receipt(List<ReceivedLine> lines, boolean bookStock, BigDecimal paidTotalEur,
                          LocalDate receivedOn, String note) {}

    /**
     * The container is in. Counts replace the ordered quantities (the order
     * remembers what was ordered), broken pieces are noted, the receipt is
     * written into the notes with its date, and - when asked - the usable
     * pieces go into stock at the receiving location.
     */
    @Transactional
    public PurchaseOrder receive(long id, Receipt receipt) {
        PurchaseOrder order = getForUpdate(id);
        if (order.status() == PurchaseOrderStatus.ONTVANGEN) {
            throw new BusinessRuleException("Deze container is al ontvangen");
        }
        requireForwardTransition(order.status(), PurchaseOrderStatus.ONTVANGEN);
        if (receipt == null) receipt = new Receipt(List.of(), true, null, null, null);
        /* The day it actually came in when the sheet says so, else today in Belgium. */
        LocalDate day = receipt.receivedOn() != null
                ? requireReceiptDay(receipt.receivedOn(), order.orderDate()) : LocalDate.now(BRUSSELS);

        Map<Long, ReceivedLine> counted = new HashMap<>();
        Set<Long> orderedProducts = order.lines().stream()
                .map(PurchaseOrderLine::productId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        for (ReceivedLine line : receipt.lines() == null ? List.<ReceivedLine>of() : receipt.lines()) {
            if (line == null || line.productId() == null) {
                throw new BusinessRuleException("Elke ontvangstregel moet bij een product horen");
            }
            if (!orderedProducts.contains(line.productId())) {
                throw new BusinessRuleException("Product " + line.productId()
                        + " staat niet op deze inkooporder");
            }
            if (counted.putIfAbsent(line.productId(), line) != null) {
                throw new BusinessRuleException("Product " + line.productId()
                        + " staat dubbel in de ontvangst");
            }
        }
        List<PurchaseOrderLine> lines = new ArrayList<>();
        List<String> remarks = new ArrayList<>();
        Map<Long, Product> byId = productNames(order);
        /* Calculate against the still-ordered quantities. Recalculating after
           replacement by received counts would silently change the historical
           per-piece basis for a short delivery. */
        Map<Long, BigDecimal> automaticUnitValues = receiptUnitValues(order, byId);
        for (PurchaseOrderLine line : order.lines()) {
            ReceivedLine count = counted.get(line.productId());
            int received = count == null || count.received() == null ? line.quantity() : count.received();
            int damaged = count == null || count.damaged() == null ? 0 : count.damaged();
            if (received < 0 || damaged < 0) {
                throw new BusinessRuleException("Ontvangen en beschadigde aantallen kunnen niet negatief zijn");
            }
            if (damaged > received) {
                throw new BusinessRuleException("Meer beschadigd dan ontvangen bij "
                        + describe(byId, line.productId()));
            }
            BigDecimal explicitUnitValue = count == null ? null : count.unitValueEur();
            if (explicitUnitValue != null && explicitUnitValue.signum() < 0) {
                throw new BusinessRuleException("Waarde per stuk kan niet negatief zijn bij "
                        + describe(byId, line.productId()));
            }
            BigDecimal receiptUnitValue = explicitUnitValue == null
                    ? automaticUnitValues.get(line.productId()) : Money.unit(explicitUnitValue);
            /* Until now the order's own count was the agreement; an older order may still carry
               a first snapshot from before counts followed later changes, so that is not trusted. */
            int ordered = line.quantity();
            String issueNote = cleanIssueNote(count == null ? null : count.issueNote());
            if (received != ordered || damaged > 0) {
                StringBuilder remark = new StringBuilder(describe(byId, line.productId()))
                        .append(": besteld ").append(ordered).append(", ontvangen ").append(received);
                if (damaged > 0) remark.append(", ").append(damaged).append(" beschadigd");
                if (issueNote != null) remark.append(" (").append(issueNote).append(')');
                remarks.add(remark.toString());
            }
            lines.add(new PurchaseOrderLine(line.id(), line.productId(), received, line.exwPrice(),
                    line.exwCurrency(), line.extraUnitCost(), ordered, line.priceBasis(), damaged,
                    receiptUnitValue, received != ordered || damaged > 0 ? issueNote : null, line.extraShareEur(),
                    line.productSupplierId(), line.supplierVersionLabel(), line.supplierReference()));
        }

        String notes = appendReceiptNote(order.notes(), day, remarks, receipt.note());
        PurchaseOrder received = orders.save(order.withReceipt(PurchaseOrderStatus.ONTVANGEN, day,
                receipt.paidTotalEur(), false, notes, lines));
        recordActivity(ActivityLogService.ACTION_RECEIVED, received, "Container ontvangen",
                purchaseChanges(order, received, byId));
        firePush(new PurchasePushNotifier.Ready(PurchasePushNotifier.Kind.RECEIVED,
                received.id(), received.number(), received.destinationPort(), receipt.bookStock(), currentActor()));
        return receipt.bookStock() ? bookStock(received.id()) : received;
    }

    /** Puts the usable pieces of a received container into stock - once. */
    @Transactional
    public PurchaseOrder bookStock(long id) {
        PurchaseOrder order = getForUpdate(id);
        if (order.status() != PurchaseOrderStatus.ONTVANGEN) {
            throw new BusinessRuleException("Alleen een ontvangen container kan bijgeboekt worden");
        }
        if (order.isStockBooked()) {
            throw new BusinessRuleException("De voorraad van deze container is al bijgeboekt");
        }
        /* Every booked line becomes a batch with this container's calculation of today (Berekend); before the start
           of batches nothing is calculated here and the hooks write nothing. */
        LandedCost costing = batchesActive() ? calculate(order) : null;
        for (PurchaseOrderLine line : order.lines()) {
            if (line.usable() > 0) {
                products.receiveStock(line.productId(), line.usable(), order.number(), order.receivingLocationId(),
                        StockBatchContext.receipt(batchSource(order, line, costing)));
            }
            if (line.damaged() > 0) {
                products.noteDamagedOnArrival(line.productId(), line.damaged(), order.number(),
                        order.receivingLocationId());
            }
        }
        LOG.infof("Voorraad bijgeboekt uit %s: %d regel(s)", order.number(), order.lines().size());
        String where = locationNames != null && locationNames.isResolvable() && order.receivingLocationId() != null
                ? locationNames.get().location(order.receivingLocationId()).name() : "Magazijn";
        String notes = appendNote(order.notes(), "Voorraad bijgeboekt op " + LocalDate.now().format(DAY) + " (" + where + ").");
        PurchaseOrder booked = orders.save(order.withReceipt(order.status(), order.receivedOn(),
                order.paidTotalEur(), true, notes, order.lines()));
        recordActivity(ActivityLogService.ACTION_STOCK_BOOKED, booked, "Voorraad bijgeboekt");
        return booked;
    }

    /**
     * How long a received container whose stock was never booked still reads as "arrived, still to book" in the
     * expected stock. The gap between a receipt and its booking is days; an order left unbooked for longer had its
     * pieces put into stock some other way, and showing it as arrived on every product and in every quote would be
     * false. The purchase order itself keeps its "nog bij te boeken" for as long as it is not archived.
     */
    static final int ARRIVED_DAYS = 30;

    /**
     * Pieces still on the water: per product the sum over ordered (BESTELD) and departed (ONDERWEG) containers, with
     * every order behind the figure in {@code orders}. The first five fields mean what they always meant.
     *
     * {@code withArrived} also lists received containers whose stock is not booked yet (ONTVANGEN, stockBooked false,
     * not archived, received at most {@link #ARRIVED_DAYS} days ago): their usable pieces go into
     * {@code arrivedQuantity} and an ONTVANGEN row, never into {@code quantity}; a product with nothing else coming
     * then gets an entry with quantity 0. Without it the set of entries is the one every caller always got. A line
     * without a product or with nothing to come is skipped and an order without a number is named like everywhere
     * else, so old data never fails the whole answer.
     */
    public List<ExpectedStock> expectedStock(boolean withArrived) {
        Map<Long, ExpectedStock> byProduct = new java.util.LinkedHashMap<>();
        LocalDate arrivedSince = LocalDate.now(BRUSSELS).minusDays(ARRIVED_DAYS);
        for (PurchaseOrder order : orders.findAll()) {
            if (order == null || order.id() == null) continue;
            boolean open = order.status() == PurchaseOrderStatus.BESTELD || order.status() == PurchaseOrderStatus.ONDERWEG;
            /* An archived received order is put away, and one received long ago is no arrival any more (its pieces
               reached the stock by a count, or it waits on the purchase list, which keeps saying "nog bij te
               boeken"): neither comes back here as "still to book". */
            boolean arrived = withArrived && order.status() == PurchaseOrderStatus.ONTVANGEN
                    && !order.isStockBooked() && !order.isArchived()
                    && order.receivedOn() != null && !order.receivedOn().isBefore(arrivedSince);
            if ((!open && !arrived) || order.lines() == null) continue;
            String number = PurchaseOrderName.display(order.id(), order.number(), null);
            for (PurchaseOrderLine line : order.lines()) {
                if (line == null || line.productId() == null) continue;
                int pieces = open ? line.quantity() : line.usable();
                if (pieces <= 0) continue;
                ExpectedStock current = byProduct.get(line.productId());
                if (current == null) {
                    current = new ExpectedStock(line.productId(), 0, null, List.of(), List.of(), 0, List.of());
                }
                byProduct.put(line.productId(), current.plus(order, number, pieces, open));
            }
        }
        return List.copyOf(byProduct.values());
    }

    /**
     * What is coming for one product. {@code quantity}, {@code expectedArrival}, {@code orderNumbers} and
     * {@code orderIds} count ordered and departed containers only (one number and id per counted line), as always;
     * {@code arrivedQuantity} and the ONTVANGEN rows of {@code orders} are filled on request only.
     */
    public record ExpectedStock(long productId, int quantity, LocalDate expectedArrival, List<String> orderNumbers,
                                List<Long> orderIds, int arrivedQuantity, List<ExpectedOrder> orders) {

        /** The same product with one more line counted: into the old fields when the order is open, else into arrivedQuantity. */
        ExpectedStock plus(PurchaseOrder order, String number, int pieces, boolean open) {
            List<ExpectedOrder> rows = new ArrayList<>(orders);
            int at = -1;
            for (int i = 0; i < rows.size(); i++) if (rows.get(i).orderId() == order.id()) at = i;
            if (at < 0) rows.add(ExpectedOrder.of(order, number, pieces));
            else rows.set(at, rows.get(at).plus(pieces));
            if (!open) {
                return new ExpectedStock(productId, quantity, expectedArrival, orderNumbers, orderIds,
                        arrivedQuantity + pieces, List.copyOf(rows));
            }
            LocalDate arrival = order.expectedArrival();
            LocalDate earliest = expectedArrival == null ? arrival
                    : arrival == null ? expectedArrival : arrival.isBefore(expectedArrival) ? arrival : expectedArrival;
            List<String> numbers = new ArrayList<>(orderNumbers);
            numbers.add(number);
            List<Long> ids = new ArrayList<>(orderIds);
            ids.add(order.id());
            return new ExpectedStock(productId, quantity + pieces, earliest, List.copyOf(numbers), List.copyOf(ids),
                    arrivedQuantity, List.copyOf(rows));
        }
    }

    /**
     * One order behind a product's figure. {@code status} is the order's own (ONTVANGEN = received, stock not booked
     * yet); {@code name} is the container as sales names it (Herkenbare naam, else the number); {@code partner} says
     * the pieces belong to a partner container - they are booked into the same stock all the same.
     */
    public record ExpectedOrder(long orderId, String orderNumber, String name, PurchaseOrderStatus status, int quantity,
                                LocalDate expectedArrival, LocalDate shippedOn, LocalDate receivedOn, boolean partner) {

        static ExpectedOrder of(PurchaseOrder order, String number, int pieces) {
            return new ExpectedOrder(order.id(), number, PurchaseOrderName.display(order.id(), order.number(), order.alias()),
                    order.status(), pieces, order.expectedArrival(), order.shippedOn(), order.receivedOn(),
                    order.isPartnerContainer());
        }

        ExpectedOrder plus(int pieces) {
            return new ExpectedOrder(orderId, orderNumber, name, status, quantity + pieces, expectedArrival, shippedOn,
                    receivedOn, partner);
        }
    }

    /** Aggregate counters for the affected receipt lines in the selected scope. */
    public record ReceiptVarianceTotals(
            long affectedOrders,
            long affectedLines,
            long orderedPieces,
            long receivedPieces,
            long missingPieces,
            long overReceivedPieces,
            long damagedPieces,
            long usablePieces,
            BigDecimal missingValueEur,
            BigDecimal damagedValueEur,
            BigDecimal totalLossValueEur,
            long unvaluedLossPieces,
            boolean valuationComplete
    ) {}

    /** One damaged or short purchase line, enriched for the historical metric screen. */
    public record ReceiptVarianceRow(
            long orderId,
            String orderNumber,
            String orderAlias,
            LocalDate receivedOn,
            LocalDate expectedArrival,
            Long supplierId,
            String supplierName,
            Long lineId,
            Long productId,
            String productSku,
            String productName,
            int orderedPieces,
            int receivedPieces,
            int missingPieces,
            int overReceivedPieces,
            int damagedPieces,
            int usablePieces,
            BigDecimal receiptUnitValueEur,
            BigDecimal missingValueEur,
            BigDecimal damagedValueEur,
            BigDecimal totalLossValueEur,
            boolean valuationComplete
    ) {}

    public record ReceiptVarianceReport(ReceiptVarianceTotals totals,
                                        List<ReceiptVarianceRow> rows) {}

    /** All historical receipt exceptions, optionally narrowed for dashboard metrics. */
    public ReceiptVarianceReport receiptVariances(LocalDate from, LocalDate to, Long supplierId,
                                                  Long productId, Long orderId) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new BusinessRuleException("Begindatum kan niet na einddatum liggen");
        }
        Map<Long, Product> productsById = products.list().stream()
                .filter(product -> product.id() != null)
                .collect(Collectors.toMap(Product::id, Function.identity(), (left, right) -> left));
        Map<Long, Supplier> suppliersById = suppliers.findAll().stream()
                .filter(supplier -> supplier.id() != null)
                .collect(Collectors.toMap(Supplier::id, Function.identity(), (left, right) -> left));

        List<ReceiptVarianceRow> rows = new ArrayList<>();
        for (PurchaseOrder order : orders.findAll()) {
            if (order.status() != PurchaseOrderStatus.ONTVANGEN) continue;
            if (orderId != null && !orderId.equals(order.id())) continue;
            if (supplierId != null && !supplierId.equals(order.supplierId())) continue;
            if (from != null && (order.receivedOn() == null || order.receivedOn().isBefore(from))) continue;
            if (to != null && (order.receivedOn() == null || order.receivedOn().isAfter(to))) continue;

            Supplier supplier = order.supplierId() == null ? null : suppliersById.get(order.supplierId());
            for (PurchaseOrderLine line : order.lines()) {
                if (productId != null && !productId.equals(line.productId())) continue;
                if (line.missing() == 0 && line.damaged() == 0) continue;
                Product product = line.productId() == null ? null : productsById.get(line.productId());
                rows.add(receiptVarianceRow(order, supplier, line, product));
            }
        }
        rows.sort(java.util.Comparator
                .comparing(ReceiptVarianceRow::receivedOn,
                        java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()))
                .thenComparing(ReceiptVarianceRow::orderId, java.util.Comparator.reverseOrder())
                .thenComparing(ReceiptVarianceRow::productSku,
                        java.util.Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
        return new ReceiptVarianceReport(receiptVarianceTotals(rows), List.copyOf(rows));
    }

    /** Compact per-order summary included with the ordinary purchase-order view. */
    public ReceiptVarianceTotals receiptVarianceSummary(PurchaseOrder order) {
        if (order == null || order.status() != PurchaseOrderStatus.ONTVANGEN) {
            return receiptVarianceTotals(List.of());
        }
        List<ReceiptVarianceRow> rows = order.lines().stream()
                .map(line -> receiptVarianceRow(order, null, line, null))
                .toList();
        List<ReceiptVarianceRow> affected = rows.stream()
                .filter(row -> row.missingPieces() > 0 || row.damagedPieces() > 0)
                .toList();
        ReceiptVarianceTotals losses = receiptVarianceTotals(affected);
        return new ReceiptVarianceTotals(
                losses.affectedOrders(), losses.affectedLines(),
                rows.stream().mapToLong(ReceiptVarianceRow::orderedPieces).sum(),
                rows.stream().mapToLong(ReceiptVarianceRow::receivedPieces).sum(),
                losses.missingPieces(),
                rows.stream().mapToLong(ReceiptVarianceRow::overReceivedPieces).sum(),
                losses.damagedPieces(),
                rows.stream().mapToLong(ReceiptVarianceRow::usablePieces).sum(),
                losses.missingValueEur(), losses.damagedValueEur(), losses.totalLossValueEur(),
                losses.unvaluedLossPieces(), losses.valuationComplete());
    }

    private static ReceiptVarianceRow receiptVarianceRow(PurchaseOrder order, Supplier supplier,
                                                         PurchaseOrderLine line, Product product) {
        String productName = product == null
                ? "Product " + line.productId() : product.describe();
        String supplierName = supplier == null || supplier.name() == null || supplier.name().isBlank()
                ? "Onbekende leverancier" : supplier.name();
        return new ReceiptVarianceRow(
                order.id(), order.number(), order.alias(), order.receivedOn(), order.expectedArrival(),
                order.supplierId(), supplierName,
                line.id(), line.productId(),
                product == null ? null : product.sku(), productName,
                line.ordered(), line.received(), line.missing(), line.overReceived(), line.damaged(), line.usable(),
                line.receiptUnitValueEur(), line.missingValueEur(), line.damagedValueEur(),
                line.totalLossValueEur(), line.valuationComplete());
    }

    private static ReceiptVarianceTotals receiptVarianceTotals(List<ReceiptVarianceRow> rows) {
        Set<Long> orders = rows.stream().map(ReceiptVarianceRow::orderId).collect(Collectors.toSet());
        long ordered = 0;
        long received = 0;
        long missing = 0;
        long overReceived = 0;
        long damaged = 0;
        long usable = 0;
        long unvalued = 0;
        BigDecimal missingValue = BigDecimal.ZERO;
        BigDecimal damagedValue = BigDecimal.ZERO;
        for (ReceiptVarianceRow row : rows) {
            ordered += row.orderedPieces();
            received += row.receivedPieces();
            missing += row.missingPieces();
            overReceived += row.overReceivedPieces();
            damaged += row.damagedPieces();
            usable += row.usablePieces();
            if (row.missingValueEur() != null) missingValue = missingValue.add(row.missingValueEur());
            if (row.damagedValueEur() != null) damagedValue = damagedValue.add(row.damagedValueEur());
            if (!row.valuationComplete()) {
                unvalued += (long) row.missingPieces() + row.damagedPieces();
            }
        }
        BigDecimal valuedMissing = Money.money(missingValue);
        BigDecimal valuedDamaged = Money.money(damagedValue);
        return new ReceiptVarianceTotals(orders.size(), rows.size(), ordered, received, missing,
                overReceived, damaged, usable, valuedMissing, valuedDamaged,
                Money.money(valuedMissing.add(valuedDamaged)), unvalued, unvalued == 0);
    }

    /** Changes only the receipt valuation, without touching counts, stock, prices, or rates. */
    @Transactional
    public void setReceiptUnitValue(long orderId, long lineId, BigDecimal unitValueEur) {
        PurchaseOrder order = getForUpdate(orderId);
        if (order.status() != PurchaseOrderStatus.ONTVANGEN) {
            throw new BusinessRuleException("Alleen een ontvangen inkooporder heeft ontvangstwaardes");
        }
        if (unitValueEur != null && unitValueEur.signum() < 0) {
            throw new BusinessRuleException("Waarde per stuk kan niet negatief zijn");
        }
        PurchaseOrderLine selected = order.lines().stream()
                .filter(line -> line.id() != null && line.id() == lineId)
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Inkooporderregel", lineId));
        BigDecimal normalized = unitValueEur == null ? null : Money.unit(unitValueEur);
        if (sameAmount(selected.receiptUnitValueEur(), normalized)) return;

        List<PurchaseOrderLine> lines = order.lines().stream()
                .map(line -> line.id() != null && line.id() == lineId
                        ? new PurchaseOrderLine(line.id(), line.productId(), line.quantity(), line.exwPrice(),
                                line.exwCurrency(), line.extraUnitCost(), line.orderedQuantity(), line.priceBasis(),
                                line.damagedQuantity(), normalized, line.issueNote(), line.extraShareEur(),
                                line.productSupplierId(), line.supplierVersionLabel(), line.supplierReference())
                        : line)
                .toList();
        orders.save(order.withReceipt(order.status(), order.receivedOn(), order.paidTotalEur(),
                order.stockBooked(), order.notes(), lines));
        Map<Long, Product> byId = productNames(order);
        recordActivity(ActivityLogService.ACTION_UPDATED, order, "Ontvangstwaarde bijgewerkt",
                ActivityChangeSet.create()
                        .add("line." + selected.productId() + ".receiptUnitValueEur",
                                "Waarde per stuk · " + describe(byId, selected.productId()),
                                selected.receiptUnitValueEur(), normalized)
                        .build());
    }

    private static boolean sameAmount(BigDecimal left, BigDecimal right) {
        if (left == null || right == null) return left == null && right == null;
        return left.compareTo(right) == 0;
    }

    /**
     * The receipt's report at the end of a container's notes. Its counts and remarks are on the lines as well, so the
     * products that no longer fit are only counted here: a long report must not stop the receipt. The typed remark is
     * nowhere else, so one that does not fit is refused, not dropped.
     */
    static String appendReceiptNote(String notes, LocalDate day, List<String> remarks, String extra) {
        String before = notes == null || notes.isBlank() ? "" : notes.stripTrailing() + "\n\n";
        String head = before + "Ontvangst " + day.format(DAY) + (remarks.isEmpty() ? ": alles volgens bestelling." : ":");
        String after = extra == null || extra.isBlank() ? "" : "\n" + extra.strip();
        for (int shown = remarks.size(); shown >= 0; shown--) {
            StringBuilder text = new StringBuilder(head);
            for (String remark : remarks.subList(0, shown)) text.append("\n- ").append(remark);
            int left = remarks.size() - shown;
            if (left > 0) text.append("\n- ").append(shown > 0 ? "nog " : "").append(left)
                    .append(left == 1 ? " product" : " producten").append(" met een verschil, zie de regels");
            text.append(after);
            if (text.length() <= NOTES_LENGTH) return text.toString();
        }
        if (!after.isEmpty()) {
            throw new BusinessRuleException("De notitie van deze container is vol. Kort de opmerking bij de ontvangst in of laat ze weg.");
        }
        return notes;
    }

    private Map<Long, Product> productNames(PurchaseOrder order) {
        Map<Long, Product> byId = new HashMap<>();
        for (Product product : products.list()) byId.put(product.id(), product);
        return byId;
    }

    /**
     * Stable purchase-value basis for a receipt, calculated before received
     * quantities replace ordered quantities.
     */
    private Map<Long, BigDecimal> receiptUnitValues(PurchaseOrder order, Map<Long, Product> byId) {
        Map<Long, LandedCost.Line> calculated = new HashMap<>();
        if (calculator != null) {
            for (LandedCost.Line line : calculator.calculate(order, byId).lines()) {
                calculated.put(line.productId(), line);
            }
        }

        /* The products as this container's supplier sells them, as the calculation reads them. */
        Map<Long, Product> priced = pricedProducts(order, byId);
        Map<Long, BigDecimal> values = new HashMap<>();
        for (PurchaseOrderLine line : order.lines()) {
            Product product = priced.get(line.productId());
            BigDecimal price = PurchasePriceResolver.price(line, product).exwPrice();
            if (price == null) {
                values.put(line.productId(), null);
                continue;
            }

            BigDecimal direct = directPurchaseUnitEur(order, line, product, price);
            if (direct == null) {
                /* Live costing uses zero for absent rates so previews remain
                   calculable. A historical receipt must instead stay unknown;
                   zero would be a false loss metric. */
                values.put(line.productId(), null);
                continue;
            }

            LandedCost.Line cost = calculated.get(line.productId());
            if (cost != null && line.quantity() > 0) {
                values.put(line.productId(), Money.unit(Money.divide(
                        cost.goodsEur(), BigDecimal.valueOf(line.quantity()))));
                continue;
            }
            values.put(line.productId(), direct);
        }
        return values;
    }

    /** Pure-test and zero-quantity fallback matching the calculator's goods conversion; product already priced. */
    private static BigDecimal directPurchaseUnitEur(PurchaseOrder order, PurchaseOrderLine line,
                                                    Product product, BigDecimal price) {
        PurchasePrice agreed = PurchasePriceResolver.price(line, product);
        Currency currency = agreed.exwCurrency();
        BigDecimal extra = agreed.extraUnitCost();
        BigDecimal amount = price.add(Money.nz(extra));
        BigDecimal eur = switch (currency) {
            case EUR -> amount;
            case USD -> positiveRate(order.usdToEurGoods())
                    ? amount.multiply(order.usdToEurGoods()) : null;
            case CNY -> positiveRate(order.cnyToUsd()) && positiveRate(order.usdToEurGoods())
                    ? amount.multiply(order.cnyToUsd()).multiply(order.usdToEurGoods()) : null;
        };
        return eur == null ? null : Money.unit(eur);
    }

    private static boolean positiveRate(BigDecimal rate) {
        return rate != null && rate.signum() > 0;
    }

    private static String describe(Map<Long, Product> byId, Long productId) {
        Product product = byId.get(productId);
        if (product == null) return "product " + productId;
        String sku = product.sku() == null ? "" : product.sku() + " ";
        return sku + product.name();
    }

    @Transactional
    public void delete(long id) {
        if (catalogMutationLock != null && catalogMutationLock.isResolvable()) catalogMutationLock.get().acquire();
        PurchaseOrder order = getForUpdate(id);
        if (!linkedSalesDocuments(id).isEmpty()) {
            throw new BusinessRuleException("Deze inkooporder heeft gekoppelde offertes of facturen; archiveer de container zodat documenten en ontvangsten gekoppeld blijven");
        }
        requireDeletableHistory(order);
        // Recovery keeps the complete dossier, partner plan and blob references intact.
        deletedItems.trashPurchase(order);
        recordActivity(ActivityLogService.ACTION_DELETED, order, "Inkooporder verwijderd");
    }

    /** Shared stock/payment guard for a preview; linked documents are checked by the deletion workflow. */
    public void requireDeletableHistory(PurchaseOrder order) {
        if (order.status() == PurchaseOrderStatus.ONTVANGEN || order.isStockBooked()) {
            throw new BusinessRuleException(
                    "Een ontvangen inkooporder kan niet verwijderd worden omdat de voorraad al geboekt is");
        }
        if (Money.nz(order.paidTotalEur()).signum() != 0
                || payments != null && payments.isResolvable() && !payments.get().forOrder(order.id()).isEmpty())
            throw new BusinessRuleException("Deze inkooporder heeft geregistreerde betalingen; archiveer de container zodat de betaalhistorie behouden blijft");
        if (!supplierCredits(order.id()).isEmpty())
            throw new BusinessRuleException("Deze inkooporder heeft een tegoed van de leverancier; archiveer de container zodat het tegoed behouden blijft");
        if (!invoices(order.id()).isEmpty())
            throw new BusinessRuleException("Deze inkooporder heeft geregistreerde facturen; archiveer de container zodat de facturen behouden blijven");
    }

    /**
     * The lifecycle a form save may follow: forward as before, plus one or
     * more steps back to correct a status set by mistake. A received
     * container never goes back: its stock is booked.
     */
    static void requireAllowedTransition(PurchaseOrderStatus current,
                                         PurchaseOrderStatus requested) {
        if (current == null || requested == null) {
            throw new BusinessRuleException("Kies een geldige status voor de inkooporder");
        }
        if (current == PurchaseOrderStatus.ONTVANGEN && requested != PurchaseOrderStatus.ONTVANGEN) {
            throw new BusinessRuleException("Een ontvangen container gaat niet terug: de voorraad is geboekt.");
        }
        if (isStepBack(current, requested)) return;
        requireForwardTransition(current, requested);
    }

    /** An earlier status than the current one, for a container that is not received yet. */
    static boolean isStepBack(PurchaseOrderStatus current, PurchaseOrderStatus requested) {
        return current != null && requested != null
                && current != PurchaseOrderStatus.ONTVANGEN
                && requested.ordinal() < current.ordinal();
    }

    /**
     * Back to Concept means "never ordered". Money that already moved for the
     * container - a payment to anyone, an offset, a legacy paid total - or a
     * credit the supplier owes on it says otherwise, so the lowest step back
     * is Besteld then.
     */
    private void requireConceptStepBackAllowed(PurchaseOrder current) {
        if (Money.nz(current.paidTotalEur()).signum() != 0
                || payments != null && payments.isResolvable() && !payments.get().forOrder(current.id()).isEmpty()) {
            throw new BusinessRuleException("Terug naar Concept kan niet: er zijn al betalingen geboekt op deze "
                    + "container. Besteld is de laagste status die nog kan.");
        }
        if (!supplierCredits(current.id()).isEmpty()) {
            throw new BusinessRuleException("Terug naar Concept kan niet: er staat een tegoed van de leverancier "
                    + "op deze container. Besteld is de laagste status die nog kan.");
        }
    }

    /** Forward-only lifecycle; same-state saves remain possible for details. */
    static void requireForwardTransition(PurchaseOrderStatus current,
                                         PurchaseOrderStatus requested) {
        if (current == null || requested == null) {
            throw new BusinessRuleException("Kies een geldige status voor de inkooporder");
        }
        boolean allowed = current == requested
                || current == PurchaseOrderStatus.CONCEPT
                    && (requested == PurchaseOrderStatus.BESTELD
                        || requested == PurchaseOrderStatus.ONDERWEG)
                || current == PurchaseOrderStatus.BESTELD
                    && (requested == PurchaseOrderStatus.ONDERWEG
                        || requested == PurchaseOrderStatus.ONTVANGEN)
                || current == PurchaseOrderStatus.ONDERWEG
                    && requested == PurchaseOrderStatus.ONTVANGEN;
        if (!allowed) {
            throw new BusinessRuleException(
                    "Inkooporder kan niet van " + current.name().toLowerCase()
                            + " naar " + requested.name().toLowerCase() + " gaan");
        }
    }

    private void validateHeader(PurchaseOrder order) {
        if (order.supplierId() == null || order.supplierId() <= 0) {
            throw new BusinessRuleException("Koppel een geldige leverancier aan de inkooporder");
        }
        requireSupplier(order.supplierId());
        if (order.orderDate() == null) {
            throw new BusinessRuleException("Orderdatum is verplicht");
        }
        if (order.containerType() == null) {
            throw new BusinessRuleException("Kies een containertype");
        }
        requirePositive(order.cnyToUsd(), "CNY/USD-koers");
        requirePositive(unifiedUsdToEur(order), "USD/EUR-koers");
        requireNonNegative(order.freightUsd(), "Zeevracht");
        requireNonNegative(order.originCosts(), "Kosten aan de vertrekzijde");
        requireNonNegative(order.destinationCostsEur(), "Kosten aan de aankomstzijde");
        requireNonNegative(order.extraRevenueEur(), "Enrosed kost");
        requireNonNegative(order.inspectionCostEur(), "Inspectiekost");
        /* The row the plus button adds and nobody filled in is dropped on
           save, so it is not a reason to refuse the order either. */
        requireValidOtherCosts(keptOtherCosts(order.otherCosts()));
        requirePercentage(order.defaultDutyRatePct(), "Standaard invoerrecht");
        if (order.originCurrency() == null) {
            throw new BusinessRuleException("Kies de munt van de kosten aan de vertrekzijde");
        }
        if (order.allocFreight() == null || order.allocOrigin() == null
                || order.allocDestination() == null || order.allocExtra() == null) {
            throw new BusinessRuleException("Kies voor elke gedeelde kost een verdeelsleutel");
        }
    }

    private boolean supplierQuotesCif(long supplierId) {
        return suppliers.findById(supplierId).map(Supplier::incoterm)
                .map(incoterm -> incoterm.strip().toUpperCase(java.util.Locale.ROOT))
                .filter(incoterm -> incoterm.equals("CIF") || incoterm.equals("CFR"))
                .isPresent();
    }

    private void requireSupplier(long supplierId) {
        if (supplierId <= 0 || suppliers.findById(supplierId).isEmpty()) {
            throw new BusinessRuleException("De gekozen leverancier bestaat niet meer");
        }
    }

    /**
     * One rate for every new or changed order. Goods is authoritative for the
     * legacy full-order payload; transport is the fallback for older clients
     * that only populated that column. Persistence and the calculator still
     * retain both fields so untouched historical orders keep their old maths.
     */
    static BigDecimal unifiedUsdToEur(PurchaseOrder order) {
        if (order == null) return null;
        return order.usdToEurGoods() != null
                ? order.usdToEurGoods() : order.usdToEurTransport();
    }

    /**
     * A box opened weeks after the container: broken pieces can still be
     * noted on a received order, and a count that turns out short (or long)
     * can be corrected. Damage only grows - pieces do not unbreak - and once
     * the stock is booked, every difference follows onto the shelf: extra
     * broken ones leave as damaged, a corrected count as a receipt
     * correction.
     */
    private List<String> bookLateDamage(PurchaseOrder current, PurchaseOrder changes) {
        List<String> notes = new ArrayList<>();
        Map<Long, Product> byId = productNames(current);
        LandedCost[] costing = new LandedCost[1];
        for (PurchaseOrderLine incoming : changes.lines()) {
            PurchaseOrderLine stored = current.lines().stream()
                    .filter(line -> incoming.id() != null && incoming.id().equals(line.id()))
                    .findFirst().orElse(null);
            if (stored == null) continue;
            int damagedBefore = stored.damaged();
            int damagedAfter = incoming.damagedQuantity() == null ? damagedBefore : incoming.damagedQuantity();
            int countBefore = stored.quantity();
            int countAfter = incoming.quantity();
            if (damagedAfter == damagedBefore && countAfter == countBefore) continue;
            if (damagedAfter < damagedBefore) {
                throw new BusinessRuleException("Beschadigde stuks kunnen niet dalen bij "
                        + describe(byId, stored.productId()) + "; corrigeer dat via de voorraad van het product");
            }
            if (countAfter < 0) {
                throw new BusinessRuleException("Een ontvangen aantal kan niet negatief zijn");
            }
            if (damagedAfter > countAfter) {
                throw new BusinessRuleException("Meer beschadigd dan ontvangen bij "
                        + describe(byId, stored.productId()));
            }
            List<String> parts = new ArrayList<>();
            if (countAfter != countBefore) {
                parts.add("ontvangen " + countBefore + " → " + countAfter);
            }
            if (damagedAfter != damagedBefore) {
                parts.add((damagedAfter - damagedBefore) + " beschadigd bijgemeld");
            }
            if (current.isStockBooked()) {
                /* The count first: pieces that turn up (even broken ones) land on this container's batch before the
                   extra damage leaves it, so a sold-out batch never makes another container pay for its breakage. */
                int countDelta = countAfter - countBefore;
                if (countDelta != 0) {
                    BatchSource source = null;
                    if (batchesActive()) {
                        if (costing[0] == null) costing[0] = calculate(current);
                        source = batchSource(current, stored, costing[0]);
                    }
                    products.receiveStock(stored.productId(), countDelta, current.number() + " correctie",
                            current.receivingLocationId(), StockBatchContext.receipt(source));
                }
                int extraDamaged = damagedAfter - damagedBefore;
                if (extraDamaged > 0) {
                    /* Pinned to this container's batch; the movement itself names no container (the line counts it). */
                    products.takeOutDamaged(stored.productId(), extraDamaged, current.number(),
                            current.receivingLocationId(), current.id());
                }
                int usableDelta = (countAfter - damagedAfter) - (countBefore - damagedBefore);
                parts.add("voorraad " + (usableDelta > 0 ? "+" : "") + usableDelta);
            }
            notes.add(describe(byId, stored.productId()) + ": " + String.join(", ", parts));
        }
        return notes;
    }

    /** Trimmed, bounded, never blank. */
    static String cleanIssueNote(String note) {
        if (note == null) return null;
        String cleaned = note.strip().replaceAll("[\\p{Cntrl}&&[^\\n]]", "");
        if (cleaned.isEmpty()) return null;
        return cleaned.length() > 500 ? cleaned.substring(0, 500) : cleaned;
    }

    /**
     * What went wrong with this product on earlier containers: every received
     * order where it arrived short or damaged, newest first. The product page
     * shows it and the supplier order prints it as a warning.
     */
    public List<ReceiptIssues.ReceiptIssue> receiptIssuesFor(long productId, Long excludeOrderId) {
        return receiptIssuesFor(productId, excludeOrderId, null);
    }

    /** The same, only from containers of this supplier when one is given (its PDF warns about its own). */
    public List<ReceiptIssues.ReceiptIssue> receiptIssuesFor(long productId, Long excludeOrderId, Long supplierId) {
        return ReceiptIssues.forProduct(orders.findAll(), products.stockMovements(productId), productId,
                excludeOrderId, supplierId);
    }

    /** What the warehouse may report against a received container. */
    public record AfterReceiptReport(Long productId, Long locationId, Integer quantity,
                                     be.enrosed.catalog.domain.StockMovement.Kind kind, String note) {}

    /**
     * Damage or a shortage found after the container was received and
     * booked: the pieces leave the stock under the container's name, the
     * diary gets a line, and the next order for this product carries the
     * report as a warning to the supplier.
     */
    @Transactional
    public PurchaseOrder reportAfterReceipt(long orderId, AfterReceiptReport report) {
        PurchaseOrder order = getForUpdate(orderId);
        if (order.status() != PurchaseOrderStatus.ONTVANGEN) {
            throw new BusinessRuleException("Alleen op een ontvangen container kan schade of tekort gemeld worden");
        }
        if (report == null || report.productId() == null || report.quantity() == null || report.kind() == null) {
            throw new BusinessRuleException("Kies het product, wat er mis is en hoeveel stuks");
        }
        if (!report.kind().isReceiptIssue()) {
            throw new BusinessRuleException("Op een container meld je beschadigd of te weinig geleverd");
        }
        if (report.quantity() <= 0) throw new BusinessRuleException("Geef een aantal groter dan nul op");
        boolean onOrder = order.lines().stream().anyMatch(line -> Objects.equals(line.productId(), report.productId()));
        if (!onOrder) throw new BusinessRuleException("Dit product staat niet op " + order.number());
        if (locationNames == null || !locationNames.isResolvable()) {
            throw new BusinessRuleException("Voorraad is hier niet beschikbaar");
        }
        be.enrosed.catalog.application.StockService stock = locationNames.get();
        long locationId = report.locationId() != null ? report.locationId()
                : order.receivingLocationId() != null ? order.receivingLocationId() : stock.mainLocation().id();
        String note = report.note() == null || report.note().isBlank() ? null : report.note().strip();
        String reference = note == null ? order.number() : order.number() + " · " + note;
        stock.takeOut(report.productId(), locationId, report.quantity(), report.kind(), reference, order.id());

        Product reported = productOrNull(report.productId());
        String productName = reported == null ? "product " + report.productId() : reported.name();
        String what = report.kind() == be.enrosed.catalog.domain.StockMovement.Kind.DAMAGED
                ? "beschadigd" : "te weinig geleverd";
        String line = "Nagemeld op " + LocalDate.now().format(DAY) + ": " + report.quantity() + " st "
                + productName + " " + what + (note == null ? "." : " (" + note + ").");
        PurchaseOrder noted = orders.save(order.withReceipt(order.status(), order.receivedOn(),
                order.paidTotalEur(), order.isStockBooked(), appendNote(order.notes(), line), order.lines()));
        recordActivity(ActivityLogService.ACTION_RECEIPT_REPORTED, noted, line);
        return noted;
    }

    /** One line per complaint on this container: at receipt, and reported afterwards. */
    public record ReceiptReport(long productId, String sku, String productName, String source,
                                LocalDate on, int damaged, int missing, String note, String actor) {}

    public List<ReceiptReport> receiptReports(PurchaseOrder order) {
        return receiptReports(order, null);
    }

    /** What the purchase list reads once for every container (erp-traag.md O1); each lookup answers as its own read. */
    public record ListReads(Map<Long, List<PurchasePayment>> payments,
                            Map<Long, List<be.enrosed.catalog.domain.StockMovement>> movements) {}

    public ListReads listReads() {
        Map<Long, List<PurchasePayment>> byOrder = new HashMap<>();
        if (payments != null && payments.isResolvable())
            for (PurchasePayment payment : payments.get().since(null))
                byOrder.computeIfAbsent(payment.orderId(), id -> new ArrayList<>()).add(payment);
        return new ListReads(byOrder, locationNames != null && locationNames.isResolvable()
                ? locationNames.get().movementsByPurchaseOrder() : null);
    }

    /** {@code reads}: the list's one read of the movements; null reads this container's own. */
    public List<ReceiptReport> receiptReports(PurchaseOrder order, ListReads reads) {
        List<ReceiptReport> reports = new ArrayList<>();
        for (PurchaseOrderLine line : order.lines()) {
            if (line.productId() == null || (line.damaged() == 0 && line.missing() == 0)) continue;
            Product product = productOrNull(line.productId());
            reports.add(new ReceiptReport(line.productId(), product == null ? null : product.sku(),
                    product == null ? "Product " + line.productId() : product.name(), "ARRIVAL",
                    order.receivedOn(), line.damaged(), line.missing(), line.issueNote(), null));
        }
        if (order.id() != null && locationNames != null && locationNames.isResolvable()) {
            for (be.enrosed.catalog.domain.StockMovement move : reads != null && reads.movements() != null
                    ? reads.movements().getOrDefault(order.id(), List.of())
                    : locationNames.get().movementsForPurchaseOrder(order.id())) {
                if (!move.kind().isReceiptIssue()) continue;
                Product product = productOrNull(move.productId());
                int pieces = Math.abs(move.delta());
                reports.add(new ReceiptReport(move.productId(), product == null ? null : product.sku(),
                        product == null ? "Product " + move.productId() : product.name(), "LATER",
                        ReceiptIssues.dayOf(move),
                        move.kind() == be.enrosed.catalog.domain.StockMovement.Kind.DAMAGED ? pieces : 0,
                        move.kind() == be.enrosed.catalog.domain.StockMovement.Kind.SHORTAGE ? pieces : 0,
                        stripOrderNumber(move.reference(), order.number()), move.actor()));
            }
        }
        return List.copyOf(reports);
    }

    /** A product that was deleted since still leaves its number on the report. */
    private Product productOrNull(long productId) {
        try {
            return products.get(productId);
        } catch (RuntimeException missing) {
            return null;
        }
    }

    /** The reference on a stock line starts with the container's number; the dossier already says it. */
    private static String stripOrderNumber(String reference, String number) {
        if (reference == null) return null;
        String text = reference.strip();
        if (number != null && text.startsWith(number)) {
            text = text.substring(number.length()).strip();
            if (text.startsWith("·")) text = text.substring(1).strip();
        }
        return text.isEmpty() ? null : text;
    }

    private static String withLateDamageNotes(String notes, List<String> lateDamage) {
        if (lateDamage.isEmpty()) return notes;
        String line = "Ontvangst gecorrigeerd " + LocalDate.now().format(DAY) + ": " + String.join("; ", lateDamage) + ".";
        return appendNote(notes, line);
    }

    private static void requireReceivedLinesUnchanged(PurchaseOrder current,
                                                      PurchaseOrder changes) {
        if (current.lines().size() != changes.lines().size()) {
            throw new BusinessRuleException(
                    "Producten en aantallen van een ontvangen inkooporder kunnen niet meer wijzigen");
        }
        Set<Long> seen = new HashSet<>();
        for (PurchaseOrderLine incoming : changes.lines()) {
            if (incoming == null || incoming.id() == null || !seen.add(incoming.id())) {
                throw new BusinessRuleException(
                        "Producten van een ontvangen inkooporder kunnen niet meer wijzigen");
            }
            PurchaseOrderLine stored = current.lines().stream()
                    .filter(line -> incoming.id().equals(line.id()))
                    .findFirst()
                    .orElse(null);
            /* The received counts themselves may still be corrected (a box
               short, glass broken) - that runs through the reconciliation
               and books the stock difference; the product set is fixed. */
            if (stored == null || !Objects.equals(stored.productId(), incoming.productId())) {
                throw new BusinessRuleException(
                        "Producten van een ontvangen inkooporder kunnen niet meer wijzigen");
            }
        }
    }

    private static void requirePositive(BigDecimal value, String label) {
        if (value == null || value.signum() <= 0) {
            throw new BusinessRuleException(label + " moet groter zijn dan nul");
        }
    }

    private static void requireNonNegative(BigDecimal value, String label) {
        if (value != null && value.signum() < 0) {
            throw new BusinessRuleException(label + " kan niet negatief zijn");
        }
    }

    /** A row the buyer added with the plus and never filled in is dropped, not rejected. */
    static List<OtherCost> keptOtherCosts(List<OtherCost> costs) {
        if (costs == null) return List.of();
        return costs.stream()
                .filter(cost -> cost != null && !cost.blank())
                .map(cost -> new OtherCost(cost.label().strip(), cost.amountEur()))
                .toList();
    }

    /** Every kept other cost needs a name the sheets can print, and no negative amount. */
    private static void requireValidOtherCosts(List<OtherCost> costs) {
        if (costs.size() > 12) {
            throw new BusinessRuleException("Maximaal 12 andere kosten per inkooporder");
        }
        for (OtherCost cost : costs) {
            if (cost.label().isBlank()) {
                throw new BusinessRuleException("Geef elke andere kost een naam");
            }
            if (cost.label().length() > 60) {
                throw new BusinessRuleException("De naam van een andere kost mag hoogstens 60 tekens lang zijn");
            }
            requireNonNegative(cost.amountEur(), "Andere kost " + cost.label());
        }
    }

    /** "Certificaat 120,00 EUR; Labo 80,00 EUR", or null without other costs. */
    private static String otherCostsSummary(List<OtherCost> costs) {
        if (costs == null || costs.isEmpty()) return null;
        return costs.stream()
                .map(cost -> cost.label() + " " + DocumentFormat.money(Money.nz(cost.amountEur())) + " EUR")
                .collect(java.util.stream.Collectors.joining("; "));
    }

    private static void requirePercentage(BigDecimal value, String label) {
        if (value == null || value.signum() < 0 || value.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new BusinessRuleException(label + " moet tussen 0 en 100% liggen");
        }
    }

    /**
     * What "Kostprijzen toepassen" may do beyond its default: the products whose card carries a newer container's cost
     * and still takes this one (the user ticked "Ook op de productkaart").
     */
    public record ApplyRequest(List<Long> overwriteNewerProductIds) {
        public static final ApplyRequest NONE = new ApplyRequest(List.of());

        public ApplyRequest {
            overwriteNewerProductIds = overwriteNewerProductIds == null ? List.of()
                    : overwriteNewerProductIds.stream().filter(Objects::nonNull).toList();
        }
    }

    /** Applies with the card guard on: a card with a newer container's cost is kept. */
    public LandedCost applyToProducts(long id) {
        return applyToProducts(id, ApplyRequest.NONE);
    }

    /**
     * Writes the calculated cost prices onto this container's batches and onto the products. From that moment
     * the sales side computes with them.
     *
     * A line that received nothing is skipped: its piece price is € 0, and
     * writing that would wipe the cost the product carries. Per line the
     * batches of this container always take the cost (Toegepast); the
     * product card only when it does not carry a newer container's cost, or
     * when the request names the product. Each written card cost goes into
     * the product's history with the basis it holds on and what one unit was
     * made of. One transaction: a batch or card error rolls the whole apply back.
     */
    @Transactional
    public LandedCost applyToProducts(long id, ApplyRequest request) {
        PurchaseOrder order = getForUpdate(id);
        Set<Long> overwriteNewer = new HashSet<>((request == null ? ApplyRequest.NONE : request).overwriteNewerProductIds());
        Map<Long, Product> byId = productsById();
        LandedCost result = calculate(order, byId);
        /* The EXW and extra cost the history row records: the line's, else what this container's supplier asks. */
        Map<Long, Product> priced = pricedProducts(order, byId);
        boolean withBatches = batches != null && batches.isResolvable()
                && locationNames != null && locationNames.isResolvable();
        Instant appliedAt = Instant.now();
        String appliedBy = actorName();
        int written = 0;
        int skipped = 0;
        int kept = 0;
        int batchPieces = 0;
        boolean batchWritten = false;
        for (LandedCost.Line line : result.lines()) {
            if (line.quantity() <= 0) {
                skipped++;
                continue;
            }
            PurchaseOrderLine ordered = order.lines().stream()
                    .filter(candidate -> candidate.productId() != null && candidate.productId().equals(line.productId()))
                    .findFirst().orElse(null);
            /* The factory price on the line, or the order supplier's own when the line inherits it. */
            Product product = products.get(line.productId());
            /* The same rule as the calculation, per field; extra in the EXW currency. */
            PurchasePrice agreed = PurchasePriceResolver.price(ordered, priced.getOrDefault(line.productId(), product));
            BigDecimal exwPrice = agreed.exwPrice();
            be.enrosed.shared.Currency exwCurrency = agreed.exwCurrency();
            BigDecimal extraUnitCost = agreed.extraUnitCost();
            /* This container's batches always take its cost; pieces that already left keep theirs. */
            if (withBatches) {
                StockBatchService.AppliedBatchCost applied = batches.get().applyCost(order.id(), line.productId(),
                        BatchCosts.of(line, StockBatch.CostState.APPLIED, appliedAt, appliedBy),
                        locationNames.get().unitPieces(line.productId()));
                if (applied.batches() > 0) {
                    batchWritten = true;
                    batchPieces += applied.piecesLeft();
                }
            }
            /* The guard only decides whether the card is written; when it is, the call is exactly today's. */
            boolean newerOnCard = ContainerNumbers.isNewer(product.landedCostSource(), order.number());
            if (newerOnCard && !overwriteNewer.contains(line.productId())) {
                kept++;
                continue;
            }
            ProductCostBreakdown breakdown = ProductCostBreakdown.perUnit(line.quantity(), line.goodsEur(),
                    line.originEur(), line.freightEur(), line.dutyEur(), line.destinationEur(),
                    line.extraRevenueEur(), line.separateEur());
            products.applyLandedCost(line.productId(), line.landedUnitEur(), order.number(), order.id(),
                    line.quantity(), exwPrice, exwCurrency == null ? null : exwCurrency.name(),
                    extraUnitCost, breakdown);
            written++;
        }
        String keptNote = kept > 0 ? ", " + kept + " productkaart(en) met een nieuwere container behouden" : "";
        String skippedNote = skipped > 0 ? ", " + skipped + " overgeslagen (niets ontvangen)" : "";
        String batchNote = batchWritten ? "; batches: " + batchPieces + " stuks op voorraad" : "";
        LOG.infof("Kostprijzen uit %s toegepast op %d product(en)%s%s%s", order.number(), written, keptNote,
                skippedNote, batchNote);
        /* Into the diary: applying rewrites what the whole catalogue counts with. */
        String line = "Kostprijzen toegepast " + LocalDate.now().format(DAY) + ": "
                + written + " product(en) bijgewerkt in de catalogus" + keptNote + skippedNote + batchNote + ".";
        orders.save(order.withReceipt(order.status(), order.receivedOn(), order.paidTotalEur(),
                order.stockBooked(), appendNote(order.notes(), line), order.lines()));
        recordActivity(ActivityLogService.ACTION_COSTS_APPLIED, order,
                "Kostprijzen op " + written + " product(en) toegepast"
                        + (kept > 0 ? ", " + kept + " productkaart(en) behouden" : "") + skippedNote
                        + (batchWritten ? "; batches " + batchPieces + " st" : ""));
        return result;
    }

    /**
     * Puts today's calculation on the live CALCULATED batches of these products, before a shipment takes them: one
     * calculation per distinct container over all of them. Applied batches never change here. No-op unless batches
     * are active.
     */
    @Transactional
    public void refreshCalculatedBatches(java.util.Collection<Long> productIds) {
        if (productIds == null || productIds.isEmpty() || !batchesActive()) return;
        StockBatchService service = batches.get();
        Map<Long, Set<Long>> productsByContainer = new java.util.LinkedHashMap<>();
        for (Long productId : new java.util.LinkedHashSet<>(productIds)) {
            if (productId == null) continue;
            for (StockBatch batch : service.calculatedLive(productId)) {
                if (batch.purchaseOrderId() == null) continue;
                productsByContainer.computeIfAbsent(batch.purchaseOrderId(), key -> new java.util.LinkedHashSet<>())
                        .add(productId);
            }
        }
        if (productsByContainer.isEmpty()) return;
        Map<Long, Product> byId = productsById();
        be.enrosed.catalog.application.StockService stock = locationNames.get();
        for (Map.Entry<Long, Set<Long>> entry : productsByContainer.entrySet()) {
            PurchaseOrder order = orders.findById(entry.getKey()).orElse(null);
            if (order == null) continue;
            LandedCost costing = calculate(order, byId);
            for (Long productId : entry.getValue()) {
                BatchCost cost = BatchCosts.of(costLine(costing, productId), StockBatch.CostState.CALCULATED,
                        null, null);
                if (cost.unitCostEur() != null) {
                    service.refreshCalculated(order.id(), productId, cost, stock.unitPieces(productId));
                }
            }
        }
    }

    /** Batches are started and not paused, and stock is here: only then is a batch cost worth calculating. */
    private boolean batchesActive() {
        return batches != null && batches.isResolvable() && locationNames != null && locationNames.isResolvable()
                && batches.get().active();
    }

    /** The container line as its batch remembers it, with the line's cost from {@code costing} (Berekend). */
    private static BatchSource batchSource(PurchaseOrder order, PurchaseOrderLine line, LandedCost costing) {
        if (costing == null || order.id() == null || line.id() == null) return null;
        return new BatchSource(order.id(), line.id(), order.number(), order.supplierId(), line.productSupplierId(),
                order.isPartnerContainer(), order.receivedOn(),
                BatchCosts.of(costLine(costing, line.productId()), StockBatch.CostState.CALCULATED, null, null));
    }

    private static LandedCost.Line costLine(LandedCost costing, Long productId) {
        if (costing == null || productId == null) return null;
        return costing.lines().stream().filter(candidate -> productId.equals(candidate.productId()))
                .findFirst().orElse(null);
    }

    private String actorName() {
        return actor != null && actor.isResolvable() ? actor.get().name() : ActorRef.SYSTEM.username();
    }

    private ActorRef currentActor() {
        return actor != null && actor.isResolvable() ? actor.get().current() : ActorRef.SYSTEM;
    }

    /** Audit joins the business transaction: no order change may outlive a failed audit write. */
    /** What the container gets when a partner comes in or leaves: whom, and the two percentages. */
    public record PartnerRequest(Long customerId, BigDecimal costPct, BigDecimal sharePct) {}

    /**
     * Makes the container a partner container, changes the deal, or ends it.
     * Ending it is refused while sales documents still hang on the container:
     * unlink those first, so nothing is left pointing at a deal that is gone.
     * Another partner or none is also refused while open partner meldingen sit on
     * it: Factureren invoices them to the container's partner at its share.
     */
    @Transactional
    public PurchaseOrder setPartner(long id, PartnerRequest request) {
        PurchaseOrder current = getForUpdate(id);
        Long customerId = request == null ? null : request.customerId();
        BigDecimal costPct = null;
        BigDecimal sharePct = null;
        if (customerId != null) {
            if (partnerCustomers != null && partnerCustomers.isResolvable()) partnerCustomers.get().get(customerId);
            costPct = percentage(request.costPct() == null ? current.partnerCostPctOrDefault() : request.costPct(),
                    "Het deel van de kost dat de partner vooraf betaalt");
            sharePct = percentage(request.sharePct() == null ? current.partnerSharePctOrDefault() : request.sharePct(),
                    "Ons deel van de winst");
        }
        var linked = linkedSalesDocuments(id).stream().filter(be.enrosed.sales.domain.SalesOrder::isPartnerDeal).toList();
        boolean partnerChanged = !Objects.equals(current.partnerCustomerId(), customerId);
        if (partnerChanged && partnerAdvanceSchedules != null && partnerAdvanceSchedules.isResolvable()
                && !partnerAdvanceSchedules.get().rows(id).isEmpty()) {
            throw new BusinessRuleException("Er staat een termijnplanning voor deze partner. Verwijder eerst de ongefactureerde termijnen voordat je de partner wijzigt");
        }
        if (partnerChanged && partnerReports != null && partnerReports.isResolvable()
                && !partnerReports.get().openReported(id).isEmpty()) {
            throw new BusinessRuleException("Er staan nog veilingverkopen op deze container; factureer of trek die eerst in");
        }
        if (!Objects.equals(current.partnerCustomerId(), customerId)
                && linked.stream().anyMatch(document -> !Objects.equals(document.customerId(), customerId))) {
            throw new BusinessRuleException("De partner kan niet wijzigen zolang er gekoppelde partnerdocumenten zijn; ontkoppel eerst de conceptdocumenten");
        }
        boolean agreementChanged = customerId != null && current.partnerCustomerId() != null
                && (current.partnerCostPctOrDefault().compareTo(costPct) != 0
                || current.partnerSharePctOrDefault().compareTo(sharePct) != 0);
        if (agreementChanged && linked.stream().anyMatch(be.enrosed.sales.domain.SalesOrder::isInvoice)) {
            throw new BusinessRuleException("De financiering en winstdeling staan vast zodra een partnerfactuur bestaat. Verwijder eerst ongebruikte conceptfacturen om de afspraak te wijzigen");
        }
        if (partnerChanged && partnerAdvanceSchedules != null && partnerAdvanceSchedules.isResolvable())
            partnerAdvanceSchedules.get().deleteForPurchase(id);
        PurchaseOrder saved = orders.save(current.withPartner(customerId, costPct, sharePct));
        if (!saved.equals(current)) {
            recordActivity(ActivityLogService.ACTION_UPDATED, saved, customerId == null
                    ? "Geen partnercontainer meer: we betalen de container volledig zelf"
                    : "Partnercontainer: de partner betaalt " + plain(costPct) + " % van de kost vooraf, "
                            + plain(sharePct) + " % van de winst is voor ons");
        }
        return saved;
    }

    private List<be.enrosed.sales.domain.SalesOrder> linkedSalesDocuments(long purchaseId) {
        if (salesDocuments == null || !salesDocuments.isResolvable()) return List.of();
        return salesDocuments.get().findAll().stream()
                .filter(document -> Long.valueOf(purchaseId).equals(document.linkedPurchaseOrderId())).toList();
    }

    /**
     * A sales document that is linked as the partner's makes the container a
     * partner container when it was none yet; an existing deal is kept.
     */
    @Transactional
    public PurchaseOrder adoptPartner(long id, Long customerId, BigDecimal costPct, BigDecimal sharePct) {
        PurchaseOrder current = getForUpdate(id);
        if (current.isPartnerContainer() || customerId == null) return current;
        return setPartner(id, new PartnerRequest(customerId, costPct, sharePct));
    }

    private static BigDecimal percentage(BigDecimal value, String what) {
        if (value.signum() < 0 || value.compareTo(new BigDecimal("100")) > 0) {
            throw new BusinessRuleException(what + " ligt tussen 0 en 100 procent");
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private static String plain(BigDecimal value) {
        return value == null ? "0" : value.stripTrailingZeros().toPlainString();
    }

    private void recordActivity(String action, PurchaseOrder order, String summary) {
        if (activity == null || !activity.isResolvable()) return;
        activity.get().record(action, ActivityLogService.ENTITY_PURCHASE_ORDER,
                order.id() == null ? null : order.id().toString(), order.number(), summary);
    }

    private void recordActivity(String action, PurchaseOrder order, String summary,
                                List<ActivityChangeDto> changes) {
        if (activity == null || !activity.isResolvable()) return; // pure unit tests instantiate this service directly
        activity.get().record(action, ActivityLogService.ENTITY_PURCHASE_ORDER,
                order.id() == null ? null : order.id().toString(), order.number(), summary, changes);
    }

    private static List<ActivityChangeDto> purchaseChanges(
            PurchaseOrder before, PurchaseOrder after, Map<Long, Product> products) {
        ActivityChangeSet changes = ActivityChangeSet.create()
                .add("alias", "Naam", before.alias(), after.alias())
                .add("supplierId", "Leverancier", before.supplierId(), after.supplierId())
                .add("orderDate", "Orderdatum", before.orderDate(), after.orderDate())
                .add("status", "Status", statusLabel(before.status()), statusLabel(after.status()))
                .add("containerType", "Container", before.containerType(), after.containerType())
                .add("cnyToUsd", "Koers CNY/USD", before.cnyToUsd(), after.cnyToUsd())
                .add("usdToEur", "Koers USD/EUR", before.usdToEurGoods(), after.usdToEurGoods())
                .add("freightUsd", "Zeevracht", before.freightUsd(), after.freightUsd())
                .add("originCosts", "Kosten oorsprong", before.originCosts(), after.originCosts())
                .add("destinationCostsEur", "Kosten bestemming",
                        before.destinationCostsEur(), after.destinationCostsEur())
                .add("defaultDutyRatePct", "Invoerrecht",
                        before.defaultDutyRatePct(), after.defaultDutyRatePct())
                .add("extraRevenueEur", "Extra opbrengst", before.extraRevenueEur(), after.extraRevenueEur())
                .add("allocSeparate", "Inspectie en andere kosten", before.separateAllocation(), after.separateAllocation())
                .add("freightViaSupplier", "Zeevracht via de leverancier (CIF)",
                        Boolean.TRUE.equals(before.freightViaSupplier()), Boolean.TRUE.equals(after.freightViaSupplier()))
                .add("partnerCustomerId", "Partner", before.partnerCustomerId(), after.partnerCustomerId())
                .add("partnerCostPct", "Partner betaalt vooraf (%)", before.partnerCostPct(), after.partnerCostPct())
                .add("partnerSharePct", "Ons deel van de winst (%)", before.partnerSharePct(), after.partnerSharePct())
                .add("inspectionCostEur", "Inspectiekost", before.inspectionCostEur(), after.inspectionCostEur())
                .add("otherCosts", "Andere kosten",
                        otherCostsSummary(before.otherCosts()), otherCostsSummary(after.otherCosts()))
                .add("departurePort", "Vertrekhaven", before.departurePort(), after.departurePort())
                .add("destinationPort", "Bestemmingshaven", before.destinationPort(), after.destinationPort())
                .add("receivingLocationId", "Ontvangstlocatie",
                        before.receivingLocationId(), after.receivingLocationId())
                .add("groupVariants", "Varianten groeperen", before.groupsVariants(), after.groupsVariants())
                .add("expectedArrival", "Verwachte aankomst", before.expectedArrival(), after.expectedArrival())
                .add("shippedOn", "Vertrokken op", day(before.shippedOn()), day(after.shippedOn()))
                .add("receivedOn", "Ontvangen op", before.receivedOn(), after.receivedOn())
                .add("paymentTerms", "Betaalvoorwaarden", before.paymentTerms(), after.paymentTerms())
                .add("trackingReference", "Tracking", before.trackingReference(), after.trackingReference())
                .add("lineCount", "Aantal productregels", before.lines().size(), after.lines().size())
                .add("pieceCount", "Totaal aantal stuks", totalPieces(before), totalPieces(after))
                .privateValue("notes", "Notities", before.notes(), after.notes());

        Map<Long, PurchaseOrderLine> beforeLines = before.lines().stream()
                .filter(line -> line.productId() != null)
                .collect(Collectors.toMap(PurchaseOrderLine::productId, Function.identity(), (left, right) -> right));
        Map<Long, PurchaseOrderLine> afterLines = after.lines().stream()
                .filter(line -> line.productId() != null)
                .collect(Collectors.toMap(PurchaseOrderLine::productId, Function.identity(), (left, right) -> right));
        Set<Long> productIds = new java.util.TreeSet<>();
        productIds.addAll(beforeLines.keySet());
        productIds.addAll(afterLines.keySet());
        for (Long productId : productIds) {
            PurchaseOrderLine oldLine = beforeLines.get(productId);
            PurchaseOrderLine newLine = afterLines.get(productId);
            Product product = products.get(productId);
            String label = product == null ? "Product " + productId : product.describe();
            changes.add("line." + productId + ".quantity", "Aantal · " + label,
                    oldLine == null ? null : oldLine.quantity(), newLine == null ? null : newLine.quantity());
            changes.add("line." + productId + ".damagedQuantity", "Beschadigd · " + label,
                    oldLine == null ? null : oldLine.damaged(), newLine == null ? null : newLine.damaged());
            changes.add("line." + productId + ".receiptUnitValueEur", "Ontvangstwaarde/stuk · " + label,
                    oldLine == null ? null : oldLine.receiptUnitValueEur(),
                    newLine == null ? null : newLine.receiptUnitValueEur());
            changes.add("line." + productId + ".exwPrice", "EXW-prijs · " + label,
                    oldLine == null ? null : oldLine.exwPrice(), newLine == null ? null : newLine.exwPrice());
        }
        return changes.build();
    }

    private static String day(LocalDate value) {
        return value == null ? null : value.format(DAY);
    }

    private static int totalPieces(PurchaseOrder order) {
        return order.lines().stream().mapToInt(PurchaseOrderLine::quantity).sum();
    }

    /** The observer sends only after this transaction commits successfully. */
    private void firePush(PurchasePushNotifier.Ready ready) {
        if (purchasePush != null) purchasePush.fire(ready);
    }

    /** Deletes the bytes only after the document row and audit entry committed. */
    private void fireDocumentDeleteCleanup(PurchaseDocumentStorageCleanup.DeleteReady ready) {
        if (documentDeleteCleanup != null) documentDeleteCleanup.fire(ready);
    }

    /** Compensates an uploaded external blob if the document transaction rolls back. */
    private void fireUploadCleanup(PurchaseDocumentStorageCleanup.UploadReady ready) {
        if (documentUploadCleanup != null) documentUploadCleanup.fire(ready);
    }

    private void unlinkLegacyMedia(MediaLegacySourceType sourceType, long sourceId) {
        if (mediaRegistry != null && mediaRegistry.isResolvable()) {
            mediaRegistry.get().unlinkLegacy(sourceType, sourceId);
        }
    }

    private void unlinkMediaTarget(MediaTargetType targetType, long targetId) {
        if (mediaRegistry != null && mediaRegistry.isResolvable()) {
            mediaRegistry.get().unlinkTarget(targetType, targetId);
        }
    }

    private static String statusLabel(PurchaseOrderStatus status) {
        if (status == null) return "onbekend";
        return switch (status) {
            case CONCEPT -> "concept";
            case BESTELD -> "besteld";
            case ONDERWEG -> "onderweg";
            case ONTVANGEN -> "ontvangen";
        };
    }

    /** The status as the screens name it; ONDERWEG reads "Vertrokken" there. */
    private static String statusName(PurchaseOrderStatus status) {
        if (status == null) return "Onbekend";
        return switch (status) {
            case CONCEPT -> "Concept";
            case BESTELD -> "Besteld";
            case ONDERWEG -> "Vertrokken";
            case ONTVANGEN -> "Ontvangen";
        };
    }

    private String nextNumber() {
        int year = LocalDate.now().getYear();
        String prefix = "PO-" + year + "-";
        int highest = orders.numbersIncludingDeleted().stream()
                .filter(number -> number != null && number.startsWith(prefix))
                .map(number -> number.substring(prefix.length()))
                .filter(suffix -> suffix.matches("\\d+"))
                .mapToInt(Integer::parseInt)
                .max()
                .orElse(0);
        return prefix + String.format("%03d", highest + 1);
    }
}
