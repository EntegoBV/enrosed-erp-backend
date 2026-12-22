package be.enrosed.sales.application;

import be.enrosed.catalog.application.ProductService;
import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.catalog.domain.OrderSteps;
import be.enrosed.catalog.domain.Product;
import be.enrosed.catalog.domain.StockBatchContext;
import be.enrosed.sales.application.ShipmentCorrectionRequired.Change;
import be.enrosed.sales.application.port.out.SalesRepositories;
import be.enrosed.sales.domain.*;
import be.enrosed.shipping.domain.Carrier;
import be.enrosed.shipping.domain.CarrierMarkup;
import be.enrosed.sourcing.domain.LandedCost;
import be.enrosed.sourcing.domain.OtherCost;
import be.enrosed.sourcing.domain.PurchaseOrder;
import be.enrosed.sourcing.domain.PurchaseOrderLine;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.BusinessDays;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.audit.ActivityChangeDto;
import be.enrosed.shared.audit.ActivityChangeSet;
import be.enrosed.shared.audit.ActivityLogService;
import be.enrosed.shared.security.ActorRef;
import be.enrosed.shared.security.CurrentActor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import be.enrosed.shared.DocumentFormat;
import be.enrosed.shared.Money;

/**
 * Drafting and pricing sales orders.
 *
 * Sending, the customer view and the change proposals live in
 * {@link QuoteService}; only composing the order stays here.
 */
@ApplicationScoped
public class SalesOrderService {
    @Inject be.enrosed.finance.odoo.OdooOutboxStore odooOutbox;
    @Inject Instance<SalesSplits> splitOrders;
    @Inject Instance<SalesCustomerMessages> customerMessages;
    @Inject be.enrosed.shared.trash.DeletedItemsService deletedItems;
    @Inject be.enrosed.catalog.application.CatalogMutationLock trashCatalogLock;
    @Inject Instance<IncomingPaymentService> incomingPayments;
    @Inject Instance<PartnerSettlements> partnerSettlements;
    @Inject Instance<PartnerAdvanceScheduleService> advanceSchedules;
    @Inject Instance<PartnerAdvanceQuotes> advanceQuotes;
    @Inject Instance<PartnerAdvanceContents> advanceContents;
    @Inject Instance<SalesDocumentLocks> documentLocks;
    /** Advance invoices and the slotfactuur of regular quotes; absent in pure unit tests. */
    @Inject Instance<SalesAdvanceBillingService> advanceBilling;
    /** Website orders of logged-in customers: the staff gate and the rule that only what was ordered or approved is invoiced. */
    @Inject Instance<WebOrders> webOrders;
    /** The delivery address a customer typed for one website order; freight is priced on it. */
    @Inject Instance<WebOrderDeliveries> deliveries;
    @Inject Instance<StaffWebOrderRevision> staffRevision;
    /** The customers' agreed prices (klantprijzen); absent in the hand-built tests. */
    @Inject Instance<CustomerPriceService> customerPrices;
    /** Documents made from partner meldingen (Veilingverkopen); absent means none is report-backed. */
    @Inject Instance<PartnerReportBacking> reportBacking;
    /** Whether a document's pallet height was set by hand or is the standard of its day. */
    @Inject Instance<PalletHeightPicks> heightPicks;
    static final String WEBSITE_REQUEST_MARKER = "[WEBSITE_AANVRAAG]";
    static final String WEBSITE_CARTON_UNRESOLVED_MARKER = "[DOOSINHOUD_TE_BEPALEN]";
    static final String SALES_ORDER_ACTIVITY_TYPE = "SALES_ORDER";
    static final String SALES_ACTION_SENT = "SENT";
    static final String SALES_ACTION_SHIPPED = "SHIPPED";
    static final String SALES_ACTION_PAID = "PAID";

    private final SalesRepositories.Orders orders;
    private final ProductService products;
    private final CountryService countries;
    private final DiscountTierService tiers;
    private final SalesPricingCalculator pricing;
    private final PalletCalculator palletCalculator;
    private final SalesSettings settings;
    private final SalesRepositories.Events events;
    private final SalesRepositories.Revisions revisions;
    private final CustomerService customers;
    private final VatCalculator vat;
    private final be.enrosed.shipping.application.CarrierRepository shippingCarriers;
    /* Optional only for pure unit tests which construct the service directly. */
    @Inject
    Instance<CurrentActor> actor;
    @Inject
    Instance<ActivityLogService> activity;
    @Inject
    Instance<PartnerInvoiceDeclarations> invoiceDeclarations;
    /** The document's own VAT route (fiscal representative, Belgian rules, service); absent in a bare unit set-up. */
    @Inject
    Instance<SalesVatChoices> vatChoices;
    @Inject
    Instance<PartnerFinancingService> partnerFinancing;

    /** The container side, for a quote made straight from a purchase order. */
    @Inject
    Instance<be.enrosed.sourcing.application.PurchaseOrderService> purchaseOrders;
    /** Which container's pieces leave at shipment and what they cost; absent in the hand-built tests. */
    @Inject
    Instance<be.enrosed.catalog.application.StockBatchService> stockBatches;
    /** The product's unit in pieces, for the stock cost per sales unit; absent in the hand-built tests. */
    @Inject
    Instance<be.enrosed.catalog.application.StockService> stock;
    /** The letters in front of document numbers live in the company settings. */
    @Inject
    Instance<be.enrosed.shared.company.CompanyProfileService> companyProfile;
    @Inject
    Event<SalesCreationPushNotifier.Ready> salesCreationPush;
    @Inject
    Event<SalesActivityPushNotifier.Ready> salesActivityPush;

    public SalesOrderService(SalesRepositories.Orders orders, ProductService products,
                             CountryService countries, DiscountTierService tiers,
                             SalesPricingCalculator pricing, PalletCalculator palletCalculator,
                             SalesSettings settings,
                             CustomerService customers, VatCalculator vat,
                             SalesRepositories.Events events,
                             SalesRepositories.Revisions revisions,
                             be.enrosed.shipping.application.CarrierRepository shippingCarriers) {
        this.shippingCarriers = shippingCarriers;
        this.orders = orders;
        this.products = products;
        this.countries = countries;
        this.tiers = tiers;
        this.pricing = pricing;
        this.palletCalculator = palletCalculator;
        this.settings = settings;
        this.customers = customers;
        this.events = events;
        this.revisions = revisions;
        this.vat = vat;
    }

    public List<SalesOrder> list() {
        return orders.findAll();
    }

    public SalesOrder get(long id) {
        return orders.findById(id).orElseThrow(() -> new NotFoundException("Verkooporder", id));
    }

    /**
     * The documents with these ids as {@link #get} reads each one, in the order asked (an id asked twice comes twice).
     * One read for a page of them instead of one per id (2026-12-18). For the pages that skip a document get() refuses:
     * an id without a document, or one that cannot be read, is left out, and the others still come.
     */
    public List<SalesOrder> getAll(java.util.Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        Map<Long, SalesOrder> byId = new HashMap<>();
        try {
            for (SalesOrder order : orders.findAllById(ids)) byId.put(order.id(), order);
        } catch (RuntimeException together) {
            /* One document that cannot be read does not take the others with it: each on its own, as get() reads it. */
            byId.clear();
            for (Long id : ids) {
                if (id == null || byId.containsKey(id)) continue;
                try {
                    orders.findById(id).ifPresent(order -> byId.put(id, order));
                } catch (RuntimeException alone) {
                    /* Left out, as the page left it out when get() refused it. */
                }
            }
        }
        List<SalesOrder> found = new java.util.ArrayList<>(ids.size());
        for (Long id : ids) {
            SalesOrder order = id == null ? null : byId.get(id);
            if (order != null) found.add(order);
        }
        return found;
    }

    SalesOrder numberSplitDraft(SalesOrder draft) {
        /* A split invoice is a concept: it gets its number when it leaves. */
        return SalesSplits.copy(draft, null, draft.isInvoice() ? null : nextNumber(), draft.lines(),
                draft.extraLines(), draft.manualFreightEur(), draft.extraDiscountPct(), null);
    }

    @Inject jakarta.enterprise.inject.Instance<SalesLineAvailability> lineAvailability;

    public SalesOrder preview(long id, SalesOrder proposed) {
        SalesOrder stored = get(id);
        /* No height from the client: the document's own, as a save keeps it (on a move between a pallet
           and the Deense kar, the standard of the one it moves to). */
        if (proposed != null && proposed.maxPalletHeightCm() == null)
            proposed = proposed.withMaxPalletHeightCm(unaskedHeight(stored, palletProfileAfter(stored, proposed.palletProfileOrNull())));
        /* No spill from the client: the document's own, as a save keeps it; a number (0 included) is tried as sent. */
        if (proposed != null) proposed = proposed.withPalletSpillCm(spillAfter(stored, proposed.palletSpillCm()));
        SalesOrder normalized = lineAvailability != null && lineAvailability.isResolvable() ? lineAvailability.get().normalize(stored, proposed) : proposed;
        if (normalized == null || normalized.lines() == null) return normalized;
        /* Priced with the step a save would remember: today's for a document that rounds (1 on a line
           staff set to per piece), the stored one otherwise; whatever step the client sent is never
           used. Nothing is saved here. */
        boolean exact = keepsExactQuantities(stored, proposed);
        List<SalesOrderLine> chosen = withPerPieceChoices(normalized.lines(), stored.lines(), !exact);
        List<SalesOrderLine> lines = exact ? withStoredOrderSteps(chosen, stored.lines()) : stepsForEdit(stored, chosen, false);
        /* Under the stored document's id, whatever id the client sent: the draft counts its pallets
           by that document's rule and shows its links. Its lines get the prices a save would pin. */
        return withCarrierMarkup(stored, withPriceSources(stored,
                normalized.withLinesAndPallets(lines, normalized.pallets()).withId(stored.id())));
    }

    /**
     * The server owns the schedule. Keeping a carrier keeps the document's terms, including
     * no markup on legacy orders. Picking a carrier anew takes today's terms. The planner's
     * preview, a normal save and the two freight-only saves all make the same choice.
     */
    private SalesOrder withCarrierMarkup(SalesOrder stored, SalesOrder proposed) {
        Long id = proposed.freightCarrierId();
        if (proposed.freightPricingStrategy() != FreightPricingStrategy.CARRIER || id == null)
            return proposed.withFreightMarkup(CarrierMarkup.NONE);
        if (keepsCarrier(stored, id)) return proposed.withFreightMarkup(stored.freightMarkup());
        return proposed.withFreightMarkup(shippingCarriers.findById(id)
                .map(Carrier::markup).orElse(CarrierMarkup.NONE));
    }

    static boolean keepsCarrier(SalesOrder stored, Long id) {
        return stored != null && stored.freightPricingStrategy() == FreightPricingStrategy.CARRIER
                && Objects.equals(stored.freightCarrierId(), id);
    }

    public void captureCustomerRequest(long id) {
        captureCustomerRequest(id, null);
    }

    /** The website intake: the customer's message, and whether the website showed them prices (null: not known). */
    public void captureCustomerRequest(long id, Boolean pricesShown) {
        if (customerMessages != null && customerMessages.isResolvable()) customerMessages.get().capture(get(id), pricesShown);
    }

    void copyCustomerRequest(SalesOrder source, SalesOrder target) {
        if (customerMessages != null && customerMessages.isResolvable()) customerMessages.get().copy(source, target);
        /* The invoice and the later split part ship to the address the customer ordered for. */
        if (deliveries() != null && source.id() != null && target.id() != null) deliveries().copy(source.id(), target.id());
    }
    /** The website orders, or null where they cannot be resolved (pure unit tests). */
    private WebOrders webOrders() {
        return webOrders != null && webOrders.isResolvable() ? webOrders.get() : null;
    }
    private WebOrderDeliveries deliveries() {
        return deliveries != null && deliveries.isResolvable() ? deliveries.get() : null;
    }
    /** The advance billing of regular quotes, or null where it cannot be resolved (pure unit tests). */
    private SalesAdvanceBillingService advanceBilling() {
        return advanceBilling != null && advanceBilling.isResolvable() ? advanceBilling.get() : null;
    }

    static final String REPORT_BACKED_FROZEN = "Deze factuur komt uit Veilingverkopen: producten, bedragen en klant liggen vast. "
            + "Verwijder het concept en factureer opnieuw via Veilingverkopen";

    private PartnerReportBacking reportBacking() {
        return reportBacking != null && reportBacking.isResolvable() ? reportBacking.get() : null;
    }

    /** Made from partner meldingen (Veilingverkopen): its pieces left stock through the meldingen. */
    public boolean isReportBacked(SalesOrder order) {
        PartnerReportBacking backing = reportBacking();
        return order != null && order.id() != null && backing != null
                && backing.reportBacked(List.of(order.id())).contains(order.id());
    }

    /**
     * Per product on this document's lines, what its meldingen already booked out of stock; null
     * when the document is not report-backed.
     */
    public Map<Long, Integer> reportBookedQuantities(SalesOrder order) {
        PartnerReportBacking backing = reportBacking();
        if (order == null || order.id() == null || backing == null) return null;
        return backing.bookedQuantities(List.of(order)).get(order.id());
    }

    /** The ids among these documents that were made from partner meldingen, in one read. */
    public Set<Long> reportBackedIds(java.util.Collection<SalesOrder> documents) {
        PartnerReportBacking backing = reportBacking();
        if (backing == null || documents == null || documents.isEmpty()) return Set.of();
        return backing.bookedQuantities(documents).keySet();
    }

    /** The same for a whole page of documents, in one read. */
    public Map<Long, Map<Long, Integer>> reportBookedQuantities(List<SalesOrder> page) {
        PartnerReportBacking backing = reportBacking();
        return backing == null || page == null || page.isEmpty() ? Map.of() : backing.bookedQuantities(page);
    }

    /** Every product line is covered by what the meldingen booked: nothing is left for a shipment to book. */
    private static boolean fullyBooked(SalesOrder order, Map<Long, Integer> booked) {
        if (booked == null) return false;
        Map<Long, Integer> onLines = order.lines().stream().filter(line -> !line.isUnavailable() && line.quantity() > 0
                        && line.productId() != null)
                .collect(Collectors.toMap(SalesOrderLine::productId, SalesOrderLine::quantity, Integer::sum));
        return onLines.entrySet().stream().allMatch(entry -> booked.getOrDefault(entry.getKey(), 0) >= entry.getValue());
    }

    /**
     * Issuing or sending a document made from meldingen whose pieces all left through them stamps the
     * shipment at once (time = the newest stock line of its parts): no stock is booked, no stock cost
     * stamped, and nothing nags "nog te verzenden".
     */
    private SalesOrder shipFromReports(SalesOrder saved) {
        if (saved.goodsShippedAt() != null || saved.isCreditNote()) return saved;
        Map<Long, Integer> booked = reportBookedQuantities(saved);
        if (!fullyBooked(saved, booked)) return saved;
        Instant at = reportBacking().lastMovementAt(saved.id());
        SalesOrder shipped = orders.save(withGoodsShipped(saved, at == null ? Instant.now() : at));
        String summary = "Voorraad al afgeboekt via veilingverkopen";
        events.add(new QuoteEvent(null, saved.id(), QuoteEvent.Type.BESTELLING_VERZONDEN, Instant.now(),
                currentActor().displayName(), false, summary, null));
        recordActivity(SALES_ACTION_SHIPPED, shipped, summary);
        return shipped;
    }

    /** A part of a delivery split. */
    boolean isSplitPart(SalesOrder order) {
        return splitOrders != null && splitOrders.isResolvable() && splitOrders.get().fulfillment(order) != null;
    }

    /** The customer typed it on the website: a request, also after the quote went out. */
    public static boolean isWebsiteRequest(SalesOrder order) {
        return order.internalNotes() != null && order.internalNotes().stripLeading().startsWith(WEBSITE_REQUEST_MARKER);
    }

    /** The document keeps the pallets it has: updateShipping would refuse another layout. */
    boolean layoutFixed(SalesOrder order) {
        if (order.status() != QuoteStatus.CONCEPT || isSplitPart(order)) return true;
        try {
            requireFreightEditable(order);
            return false;
        } catch (BusinessRuleException refused) {
            return true;
        }
    }

    /** Cancelling a quote waits for its advance invoices, as deleting and reopening do. */
    void requireNoAdvanceInvoices(SalesOrder quote) {
        if (advanceBilling() != null) advanceBilling().requireQuoteWithoutAdvances(quote);
    }

    public boolean hasSplitOrder(SalesOrder order) {
        return splitOrders != null && splitOrders.isResolvable() && splitOrders.get().pricing(order) != null;
    }

    /** Prices an order with the current prices, tiers and rates. */
    public PricedOrder price(SalesOrder order) {
        return priceSplit(order, splitOrders != null && splitOrders.isResolvable() ? splitOrders.get().pricing(order) : null);
    }

    /** A scanner already loaded the order's articles in one read. Keep the same calculator without loading
     * the entire catalogue again for every carton. Only the resulting layout leaves the service. */
    List<PricedOrder.AutoPallet> scanPallets(SalesOrder order, Map<Long, Product> articles) {
        var terms = splitOrders != null && splitOrders.isResolvable() ? splitOrders.get().pricing(order) : null;
        return priceSplit(order, terms, null, false, null, articles).totals().autoPallets();
    }

    /**
     * The rule this document counts its automatic pallets by. A stored document has the one it was
     * made with, and only the id says which: a draft of it, or any copy of the record rebuilt in
     * memory, counts exactly as the stored document does. A document not made yet counts as it will
     * be made: a credit note like its invoice, an invoice like the quote it comes from, any other
     * new document by the rule for new documents (PalletCountRule.forNew).
     */
    PalletCountRule palletRule(SalesOrder order) {
        if (order.id() != null) return orders.palletCountRule(order.id());
        if (order.creditedInvoiceId() != null) return orders.palletCountRule(order.creditedInvoiceId());
        if (order.sourceQuoteId() != null) return orders.palletCountRule(order.sourceQuoteId());
        return PalletCountRule.forNew();
    }

    /**
     * Prices a page of documents with one read of the catalogue, of the two
     * tier tables, of the pallet count rules and of the delivery rows, and one
     * read per customer and country, in the order they were given.
     */
    public List<PricedOrder> priceAll(List<SalesOrder> orders) {
        return pricePage(orders, false);
    }

    /** Standalone lists only need the products on the lines. Other callers of priceAll can reuse
     * the full catalogue they already loaded in their request. Both paths use the same pricing. */
    public List<PricedOrder> priceForList(List<SalesOrder> orders) {
        return pricePage(orders, true);
    }

    public List<PricedOrder> priceForInsight(List<SalesOrder> orders) {
        return priceForList(orders);
    }

    private List<PricedOrder> pricePage(List<SalesOrder> orders, boolean focused) {
        if (orders == null || orders.isEmpty()) return List.of();
        List<Product> catalogue = focused ? products.forPricing(orders.stream().flatMap(order -> order.lines().stream())
                .map(SalesOrderLine::productId).filter(Objects::nonNull).collect(Collectors.toSet())) : products.list();
        Map<Long, Product> byId = catalogue.stream().collect(Collectors.toMap(Product::id, Function.identity()));
        /* When each document left concept, one read for the page and only for the documents with a line
           that follows the catalogue's cost + markup: concepts and own prices need none. */
        Set<Long> needLeft = orders.stream().filter(order -> order.id() != null && needsLeftConcept(order, byId))
                .map(SalesOrder::id).collect(Collectors.toSet());
        PageLookups page = new PageLookups(byId,
                tiers.list(TierScope.LINE), tiers.list(TierScope.ORDER), new HashMap<>(), new HashMap<>(),
                this.orders.palletCountRules(), new HashMap<>(),
                needLeft.isEmpty() ? Map.of() : events.findByOrders(needLeft, LeftConcept.TYPES));
        /* A page of several customers reads them in one go, not two reads per customer (2026-12-18); each is the
           customer get() gives, and one that cannot be found is still asked (and refused) by get() below. */
        Set<Long> customerIds = orders.stream().map(SalesOrder::customerId).filter(Objects::nonNull)
                .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
        if (customerIds.size() > 1) page.customers().putAll(customers.getAll(customerIds));
        /* The same for the countries of a page (one read), each as find() reads it; an unknown code finds none. */
        Set<String> countryCodes = orders.stream().map(SalesOrder::countryCode).filter(Objects::nonNull)
                .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
        if (countryCodes.size() > 1) {
            Map<String, Country> known = countries.findAll(countryCodes);
            for (String code : countryCodes) page.countries().put(code, Optional.ofNullable(known.get(code)));
        }
        if (deliveries() != null) deliveries().preloadForRequest();
        /* The split terms of the page in one read, not one per document (2026-12-15). */
        Map<Long, SalesSplitPricing> splitTerms = splitOrders != null && splitOrders.isResolvable()
                ? splitOrders.get().pricingFor(orders) : Map.of();
        List<PricedOrder> priced = new java.util.ArrayList<>(orders.size());
        for (SalesOrder order : orders)
            priced.add(priceSplit(order, order.id() == null ? null : splitTerms.get(order.id()), page));
        return priced;
    }

    /** What every document of one page is priced with; customers, countries and carriers are read once each. */
    private record PageLookups(Map<Long, Product> products, List<DiscountTier> lineTiers, List<DiscountTier> orderTiers,
                               Map<Long, Customer> customers, Map<String, Optional<Country>> countries,
                               Map<Long, PalletCountRule> palletRules,
                               Map<Long, Optional<be.enrosed.shipping.domain.Carrier>> carriers,
                               /* The leaving and reopening steps of the page's documents that need them, by id. */
                               Map<Long, List<QuoteEvent>> leftEvents) {}

    /**
     * Whether pricing this document needs the moment it left concept: it is no concept and a line
     * follows the catalogue's cost + markup (SalesPricingCalculator.followsCostPlusMarkup).
     */
    private static boolean needsLeftConcept(SalesOrder order, Map<Long, Product> byId) {
        if (order.status() == null || order.status() == QuoteStatus.CONCEPT) return false;
        return order.lines().stream().anyMatch(line ->
                SalesPricingCalculator.followsCostPlusMarkup(line, order, byId.get(line.productId())));
    }

    /**
     * When this document left concept (LeftConcept.moment), from its history: the first sending or
     * issuing since it was last a concept. Null for a concept. One read of the history.
     */
    public java.time.Instant leftConcept(SalesOrder order) {
        if (order == null || order.status() == null || order.status() == QuoteStatus.CONCEPT) return null;
        return LeftConcept.moment(order, order.id() == null ? List.of() : events.findByOrder(order.id()));
    }

    /** {@link #leftConcept(SalesOrder)}, read only where a line needs it; a page's history comes preloaded. */
    private java.time.Instant leftConceptFor(SalesOrder order, Map<Long, Product> byId, PageLookups page) {
        if (!needsLeftConcept(order, byId)) return null;
        if (page != null && order.id() != null)
            return LeftConcept.moment(order, page.leftEvents().getOrDefault(order.id(), List.of()));
        return leftConcept(order);
    }

    PricedOrder priceSplit(SalesOrder order, SalesSplitPricing splitPricing) {
        return priceSplit(order, splitPricing, (PageLookups) null);
    }

    /**
     * A split part not stored yet, priced by the rule it will be stored with (its source's): without an
     * id or a source it would otherwise count as a new document (forNew).
     */
    PricedOrder priceSplit(SalesOrder order, SalesSplitPricing splitPricing, PalletCountRule palletRule) {
        return priceSplit(order, splitPricing, null, false, palletRule);
    }

    /**
     * The pricing of one document for its own staff view: every priced line says where its price
     * comes from and, where that is worth a look, carries the catalogue price and this customer's
     * active agreed price of today. Never on the list, a PDF, the portal or the website.
     */
    public PricedOrder priceForStaff(SalesOrder order) {
        return priceSplit(order, splitOrders != null && splitOrders.isResolvable() ? splitOrders.get().pricing(order) : null,
                null, true);
    }

    private PricedOrder priceSplit(SalesOrder order, SalesSplitPricing splitPricing, PageLookups page) {
        return priceSplit(order, splitPricing, page, false);
    }

    private PricedOrder priceSplit(SalesOrder order, SalesSplitPricing splitPricing, PageLookups page, boolean staffHints) {
        return priceSplit(order, splitPricing, page, staffHints, null);
    }

    private PricedOrder priceSplit(SalesOrder order, SalesSplitPricing splitPricing, PageLookups page, boolean staffHints,
                                   PalletCountRule givenRule) {
        Map<Long, Product> byId = page != null ? page.products()
                : products.list().stream().collect(Collectors.toMap(Product::id, Function.identity()));
        return priceSplit(order, splitPricing, page, staffHints, givenRule, byId);
    }

    private PricedOrder priceSplit(SalesOrder order, SalesSplitPricing splitPricing, PageLookups page, boolean staffHints,
                                   PalletCountRule givenRule, Map<Long, Product> byId) {
        splitPricing = SalesSplits.activePricing(order, splitPricing);
        Country country = page == null ? countries.find(order.countryCode())
                : page.countries().computeIfAbsent(String.valueOf(order.countryCode()),
                        code -> Optional.ofNullable(countries.find(order.countryCode()))).orElse(null);
        Customer customer = order.customerId() == null ? null
                : page == null ? customers.get(order.customerId())
                : page.customers().computeIfAbsent(order.customerId(), customers::get);

        /* A carrier with its lanes, zones and tiers is several reads: a page reads each one once (2026-12-15). */
        be.enrosed.shipping.domain.Carrier carrier = order.freightCarrierId() == null ? null
                : page == null ? shippingCarriers.findById(order.freightCarrierId()).orElse(null)
                : page.carriers().computeIfAbsent(order.freightCarrierId(), shippingCarriers::findById).orElse(null);
        PalletCountRule palletRule = givenRule != null ? givenRule
                : page != null && order.id() != null && page.palletRules().containsKey(order.id())
                ? page.palletRules().get(order.id()) : palletRule(order);

        return pricing.price(order, byId, new SalesPricingCalculator.Context(
                country,
                /* A website order is delivered where the customer ordered it; VAT stays the record's. */
                deliveries() == null ? customer : deliveries().pricingCustomer(order, customer),
                palletSpec(order),
                page == null ? tiers.list(TierScope.LINE) : page.lineTiers(),
                page == null ? tiers.list(TierScope.ORDER) : page.orderTiers(),
                vatOf(order, country, customer, splitPricing),
                carrier, splitPricing, palletRule, staffHints ? priceHints(order, byId) : null, minimumExempt(order),
                leftConceptFor(order, byId, page)), staffHints);
    }

    /**
     * The VAT regime of this document: its own route where staff chose one (SalesVatChoices), else its
     * customer's standard. A service taxed in Belgium for a customer elsewhere needs the Belgian rate.
     */
    private VatCalculator.Result vatOf(SalesOrder order, Country country, Customer customer, SalesSplitPricing split) {
        if (vatChoices == null || !vatChoices.isResolvable()) return vat.determine(country, customer);
        /* An issued invoice or credit note holds the regime it left concept with: the customer's tick,
           VAT number or the country's rate may change afterwards without moving it. */
        SalesVatChoices.Pin pin = vatChoices.get().pinned(order);
        if (pin != null) return new VatCalculator.Result(pin.treatment(), pin.ratePct(), "Vastgelegd bij uitgifte van het document");
        /* A split delivery was divided in one regime and keeps it: before 2026-11-26 a change of the
           customer's VAT facts made every pricing of it fail (SalesPricingCalculator's split check),
           and with it the whole sales list. */
        if (split != null && split.vatTreatment() != null && split.vatRatePct() != null)
            return new VatCalculator.Result(split.vatTreatment(), split.vatRatePct(), "Vastgelegd bij de splitsing van de levering");
        SalesVatChoice route = vatChoices.get().effective(order, customer, country);
        return vat.determine(country, customer, route, route == SalesVatChoice.SERVICE ? vatChoices.get().homeRate() : null);
    }

    /**
     * An invoice or credit note left concept: it holds its VAT regime from here (SalesVatChoices.pin).
     * {@code leftWith} is the pricing of the CONCEPT, taken before the status change: what the screen,
     * the send checks and the mailed PDF showed. Pricing the issued document instead would read back
     * the regime of an earlier issue (a reopened invoice) or price a credit note live instead of in
     * its invoice's regime.
     */
    private void pinVat(SalesOrder issued, PricedOrder leftWith) {
        if (vatChoices != null && vatChoices.isResolvable()) vatChoices.get().pin(issued, leftWith);
    }

    /** A service by choice (SalesVatChoices): no product lines, nothing shipped. */
    boolean isServiceDocument(SalesOrder order) {
        return vatChoices != null && vatChoices.isResolvable() && vatChoices.get().isService(order);
    }

    /** A derived document (invoice, split part, copy, credit note) takes its source's VAT route at creation. */
    void copyVatChoice(Long sourceId, Long targetId) {
        if (vatChoices != null && vatChoices.isResolvable()) vatChoices.get().copy(sourceId, targetId);
    }

    /**
     * The pallet or kar a document counts on: its own profile, height and STORED spill (SalesSettings.pallet).
     * The one place a document's spec is asked, so pricing, the freight checks and sending agree; a
     * document without a stored spill counts without one. Pricing may still count such a document
     * without its spill, where the spill would cost a pallet (SalesPricingCalculator.floorFor); it
     * does so only when every product that fits with the spill also fits without it, so the freight
     * checks and sending, which ask here whether a product fits at all, get the same answer on both floors.
     */
    private PalletSpec palletSpec(SalesOrder order) {
        return settings.pallet(order.palletProfile(), order.maxPalletHeightCm(), order.palletSpillCm());
    }

    /**
     * A document made from partner meldingen bills what the partner sold: no country minimum. Only
     * an own-stock Veilingverkopen invoice can be one (settlements are partner deals, exempt anyway),
     * so only such a document costs a lookup.
     */
    private boolean minimumExempt(SalesOrder order) {
        return order.id() != null && order.isInvoice() && order.markupMode() == MarkupMode.CONTAINER_COST
                && "PARTNER".equals(order.rawSalesChannel()) && !order.isPartnerDeal() && isReportBacked(order);
    }

    /**
     * What the staff view shows beside each price: lines with a source always get the catalogue and
     * customer price of today; on a live concept that pins customer prices (not archived, as a quote
     * is once invoiced), so does a line without a source whose product has an agreed price (so
     * "Klantprijs gebruiken" can be offered). Null on documents where neither applies, which keeps
     * their answer exactly as before.
     */
    private SalesPricingCalculator.PriceHints priceHints(SalesOrder order, Map<Long, Product> byId) {
        if (order.customerId() == null || customerPrices() == null || order.lines() == null) return null;
        boolean pins = pinsCustomerPrices(order);
        boolean sourced = order.lines().stream().anyMatch(line -> line != null && line.priceSource() != null);
        if (!pins && !sourced) return null;
        List<Product> onLines = order.lines().stream().filter(Objects::nonNull).map(SalesOrderLine::productId)
                .filter(Objects::nonNull).distinct().map(byId::get).filter(Objects::nonNull).toList();
        return new SalesPricingCalculator.PriceHints(customerPrices().activeFor(order.customerId(), onLines),
                pins && order.status() == QuoteStatus.CONCEPT && !order.isArchived());
    }

    private CustomerPriceService customerPrices() {
        return customerPrices != null && customerPrices.isResolvable() ? customerPrices.get() : null;
    }

    /**
     * Whether a staff save gives a new line this customer's agreed price by default (Emre,
     * 2026-11-06): a regular quote or invoice of a customer, priced per product or order markup, a
     * website request or order included once staff work on it. Never a credit note, a partner deal, a
     * container-cost document, a split part or an advance invoice. The website's own intake of a
     * request ({@link #updateWebsiteRequest}) pins nothing: its lines carry the prices it showed.
     */
    public boolean pinsCustomerPrices(SalesOrder order) {
        return order != null && pinsCustomerPrices(order, order.markupMode());
    }

    private boolean pinsCustomerPrices(SalesOrder order, MarkupMode markup) {
        return order.customerId() != null && customerPrices() != null
                && !order.isCreditNote() && !order.isPartnerDeal() && order.purpose() == SalesPurpose.STANDARD
                && markup != MarkupMode.CONTAINER_COST
                && (order.id() == null || advanceBilling() == null || !advanceBilling().isAdvance(order))
                && !isSplitPart(order);
    }

    /**
     * A new copy's lines on an agreed price take the customer's price of today, or the catalogue once
     * that price no longer applies (ended, or its unit changed); on a copy that pins, a line that
     * follows the catalogue by default takes the agreed price too, as a new line would.
     */
    private SalesOrder withTodaysCustomerPrices(SalesOrder copy) {
        if (copy.lines() == null || copy.lines().isEmpty() || copy.customerId() == null || customerPrices() == null) return copy;
        boolean pins = pinsCustomerPrices(copy);
        boolean any = copy.lines().stream().anyMatch(line -> line != null && (SalesOrderLine.PRICE_CUSTOMER.equals(line.priceSource())
                || (pins && line.priceSource() == null && !line.hasUnitPrice())));
        if (!any) return copy;
        Map<Long, BigDecimal> today = activePrices(copy.customerId(), copy.lines());
        List<SalesOrderLine> lines = copy.lines().stream().map(line -> {
            if (line == null) return null;
            boolean agreedLine = SalesOrderLine.PRICE_CUSTOMER.equals(line.priceSource());
            if (!agreedLine && !(pins && line.priceSource() == null && !line.hasUnitPrice())) return line;
            BigDecimal agreed = today.get(line.productId());
            if (agreed != null) return line.withPrice(agreed, SalesOrderLine.PRICE_CUSTOMER);
            return agreedLine ? line.withPrice(null, null) : line;
        }).toList();
        return copy.withLinesAndPallets(lines, copy.pallets());
    }

    /**
     * {@code updated} with every line's price source settled for a staff save or preview
     * ({@link SalesLinePrices}): new lines without a price take the customer's agreed price on a
     * document that pins them, a concept that changes customer is pinned again, the rest keeps its
     * prices. {@code stored} is the document as saved, null for one being made.
     */
    SalesOrder withPriceSources(SalesOrder stored, SalesOrder updated) {
        if (updated == null || updated.lines() == null || updated.lines().isEmpty()) return updated;
        /* A client may leave the markup out; the stored document's then stands, as a save keeps it. */
        MarkupMode markup = updated.markupMode() == null && stored != null ? stored.markupMode() : updated.markupMode();
        boolean pins = pinsCustomerPrices(updated, markup);
        boolean customerChanged = stored != null && stored.status() == QuoteStatus.CONCEPT
                && !Objects.equals(stored.customerId(), updated.customerId());
        List<SalesOrderLine> lines = SalesLinePrices.settle(updated.lines(), stored == null ? List.of() : stored.lines(),
                pins, customerChanged, updated.isCreditNote(),
                () -> activePrices(updated.customerId(), updated.lines()));
        return lines == updated.lines() ? updated : updated.withLinesAndPallets(lines, updated.pallets());
    }

    /** The customer's active agreed prices of today for the products on these lines. */
    private Map<Long, BigDecimal> activePrices(Long customerId, List<SalesOrderLine> lines) {
        if (customerId == null || customerPrices() == null) return Map.of();
        Set<Long> ids = lines.stream().filter(Objects::nonNull).map(SalesOrderLine::productId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        if (ids.isEmpty()) return Map.of();
        List<Product> onLines = products.list().stream().filter(product -> ids.contains(product.id())).toList();
        return customerPrices().activeFor(customerId, onLines);
    }

    /**
     * The customer's active agreed prices of these products where this document takes them (the quote
     * link's product list offers them, as a staff line would get them); empty everywhere else.
     */
    public Map<Long, BigDecimal> customerPricesFor(SalesOrder order, java.util.Collection<Product> forProducts) {
        if (!pinsCustomerPrices(order)) return Map.of();
        return customerPrices().activeFor(order.customerId(), forProducts);
    }

    /**
     * Price this order uses for this product; the portal uses it too. {@code leftConcept}: when the
     * order left concept ({@link #leftConcept(SalesOrder)}, read once for many products).
     */
    public BigDecimal unitPriceFor(be.enrosed.catalog.domain.Product product, SalesOrder order, java.time.Instant leftConcept) {
        return pricing.unitPriceFor(product, order, null, leftConcept);
    }

    @Transactional
    public SalesOrder create(long customerId, String countryCode, String incoterm) {
        return create(customerId, countryCode, incoterm, DocumentType.OFFERTE);
    }

    @Transactional
    public SalesOrder create(long customerId, String countryCode, String incoterm,
                             DocumentType docType) {
        return create(customerId, countryCode, incoterm, docType, true);
    }

    /** Public website intake: same ERP draft; its push is sent after the final draft commits. */
    @Transactional
    public SalesOrder createWebsiteRequest(long customerId, String countryCode, String incoterm) {
        return create(customerId, countryCode, incoterm, DocumentType.OFFERTE, false);
    }

    private SalesOrder create(long customerId, String countryCode, String incoterm,
                              DocumentType docType, boolean staffAction) {
        boolean invoice = docType == DocumentType.FACTUUR;
        ActorRef creator = staffAction ? currentActor() : null;
        LocalDate today = LocalDate.now();
        /* The staffel of the shipping organisation is the house standard;
           without one configured, the country tariff steps in. */
        Carrier defaultCarrier = shippingCarriers.findAll().stream().filter(Carrier::active).findFirst().orElse(null);
        Long defaultCarrierId = defaultCarrier == null ? null : defaultCarrier.id();
        SalesOrder draft = new SalesOrder(
                /* A concept invoice has no number yet: it gets one when it leaves (numberOnLeave). */
                null, invoice ? null : nextNumber(),
                customerId, countryCode, today, BusinessDays.add(today, 30),
                QuoteStatus.CONCEPT, incoterm == null ? "DAP" : incoterm, null, "",
                MarkupMode.PRODUCT, settings.defaultMarkupPct(),
                null, null,
                null, null, null, 0, null, null, null, null,
                DeliveryTermsState.VOLLEDIG, FreightState.BEREKEND, null,
                /* A new document keeps the height it is made with: a later standard never re-prices it. */
                LoadMode.PALLETS, PalletProfile.EURO_120X80, settings.standardMaxHeightCm(),
                defaultCarrierId == null
                        ? FreightPricingStrategy.COUNTRY_PALLET : FreightPricingStrategy.CARRIER,
                null, defaultCarrierId, null,
                docType, invoice ? BusinessDays.add(today, 30) : null, null, null, null,
                List.of(), List.of())
                .withSalesChannel(staffAction ? null : "WEBSITE")
                .withFreightMarkup(defaultCarrier == null ? CarrierMarkup.NONE : defaultCarrier.markup())
                /* And the spill it is made with (2 cm since 2026-11-26), the website's request and order included. */
                .withPalletSpillCm(settings.standardSpillCm());
        validateForSave(draft);
        /* A new quote, invoice, website request or website order counts by the rule for new documents. */
        SalesOrder created = orders.create(draft, PalletCountRule.forNew());

        events.add(new QuoteEvent(null, created.id(), QuoteEvent.Type.OPGEMAAKT,
                java.time.Instant.now(), creator == null ? null : creator.displayName(), false,
                invoice ? "Factuur opgemaakt" : "Offerte opgemaakt", null));
        if (staffAction) {
            recordActivity(created, invoice ? "Factuur aangemaakt" : "Offerte aangemaakt");
            fireCreationPush(invoice
                    ? SalesCreationPushNotifier.Ready.invoiceCreated(created.id(), created.number(), creator)
                    : SalesCreationPushNotifier.Ready.quoteCreated(created.id(), created.number(), creator));
        }
        return created;
    }

    /**
     * Converts a quote into an unsent draft invoice and archives its source.
     * Repeated requests return the active linked invoice under the same source
     * lock; scheduled advance terms have their own separate creation flow.
     */
    @Transactional
    public SalesOrder createInvoiceFrom(long quoteId) {
        return createInvoiceFrom(quoteId, false);
    }

    /**
     * {@link #createInvoiceFrom(long)}, also afterwards: {@code agreedOutsideLink} says staff confirmed
     * that the customer agreed outside the quote link (by phone, by mail, at a fair). A quote sent and
     * not answered, or a website order whose figures the customer never approved, is invoiced only
     * with it; the quote then stands as accepted, unsigned, and its history says who noted it.
     */
    @Transactional
    public SalesOrder createInvoiceFrom(long quoteId, boolean agreedOutsideLink) {
        return createInvoiceFrom(quoteId, agreedOutsideLink, null);
    }

    /**
     * The same, with how the customer agreed ("telefonisch", "per e-mail"), which the history then
     * names; null keeps "buiten de link".
     */
    @Transactional
    public SalesOrder createInvoiceFrom(long quoteId, boolean agreedOutsideLink, String agreedHow) {
        lockDocumentForMutation(quoteId);
        SalesOrder source = get(quoteId);
        if (source.isCreditNote()) throw new BusinessRuleException("Van een creditnota maak je geen factuur");
        if (source.isInvoice()) {
            throw new BusinessRuleException("Dit is al een factuur; maak facturen vanuit een offerte");
        }
        if (hasAdvanceAgreement(source))
            throw new BusinessRuleException("Deze offerte legt de voorschotafspraken vast. Maak de voorschotfacturen per afgesproken termijn vanuit de inkooporder; de eindafrekening volgt afzonderlijk");
        if (source.isPartnerAdvance() && purchaseOrders != null && purchaseOrders.isResolvable())
            purchaseOrders.get().lockForPartnerSettlement(source.linkedPurchaseOrderId());
        SalesOrder existing = orders.findAll().stream().filter(order -> order.isInvoice()
                && source.id().equals(order.sourceQuoteId()) && order.status() != QuoteStatus.GEANNULEERD)
                .findFirst().orElse(null);
        if (existing != null) {
            archive(quoteId);
            return existing;
        }
        /* A website order is invoiced unsent only while it is what the customer ordered, or approved,
           or once staff note that the customer agreed outside the link to the figures it holds now. */
        boolean webOrder = webOrders() != null && webOrders().find(quoteId).isPresent();
        PricedOrder pricedSource = webOrder ? price(source) : null;
        boolean awaitsAnswer = source.status() == QuoteStatus.VERZONDEN || source.status() == QuoteStatus.BEKEKEN;
        boolean noteAgreement = webOrder
                ? WebOrders.agreementOutsideLinkFits(source, webOrders().termsState(source, pricedSource))
                : awaitsAnswer;
        if (webOrder && !(noteAgreement && agreedOutsideLink)) webOrders().requireInvoiceable(source, pricedSource);
        if (noteAgreement && !agreedOutsideLink)
            throw new BusinessRuleException("De klant heeft deze offerte nog niet aanvaard. "
                    + "Bevestig dat de klant buiten de link akkoord ging om ze toch te factureren.");
        if (source.isPartnerAdvance() && orders.findAll().stream().anyMatch(order -> order.isInvoice()
                && order.isPartnerAdvance() && PartnerFinancingService.live(order)
                && Objects.equals(order.linkedPurchaseOrderId(), source.linkedPurchaseOrderId())))
            throw new BusinessRuleException("Er bestaat al een voorschotfactuur voor deze inkooporder zonder deze bronkoppeling; controleer eerst de bestaande facturen om dubbele financiering te voorkomen");
        /* A quote with advance invoices becomes its slotfactuur: every issued advance is deducted on a line of its own. */
        var deductions = advanceBilling() == null ? null : advanceBilling().prepareFinal(source);
        ActorRef creator = currentActor();
        LocalDate today = LocalDate.now();
        SalesOrder invoice = new SalesOrder(
                null, null, source.customerId(), source.countryCode(),
                today, BusinessDays.add(today, 30), QuoteStatus.CONCEPT, source.incoterm(),
                source.paymentTerms(), source.notes(),
                source.markupMode(), source.orderMarkupPct(),
                source.extraDiscountPct(), source.extraDiscountLabel(),
                null, null, null, 0, null, null, hasSplitOrder(source) ? source.customerMessage() : null, source.internalNotes(),
                DeliveryTermsState.VOLLEDIG, source.freight(), source.manualFreightEur(),
                source.loadMode(), source.palletProfile(), source.maxPalletHeightCm(),
                source.freightPricingStrategy(), source.freightRatePerCbmEur(),
                source.freightCarrierId(), source.freightCarrierExtraEur(),
                DocumentType.FACTUUR, BusinessDays.add(today, 30), null, source.id(), null,
                withQuotedPrices(source, source.lines().stream()
                        .map(line -> new SalesOrderLine(null, line.productId(), line.quantity(),
                                line.unitPriceEur(), line.manualDiscountPct(), line.deliveryWeek(), line.unitCostEur(), line.unavailable(), line.requestedQuantity(),
                                line.unitsPerOrderStep(), null, line.priceSource(), line.perPiece()))
                        .toList()),
                source.pallets().stream()
                        /* The copy source goes along: the ERP uses it only while profile and height still match
                           and the spill the document counts with is not below the copy's. */
                        .map(pallet -> new OrderPallet(null, pallet.label(), pallet.type(),
                                pallet.heightCm(), pallet.items(), pallet.source()))
                        .toList());
        List<SalesExtraLine> extras = new java.util.ArrayList<>(source.extraLines());
        if (deductions != null) extras.addAll(deductions.lines());
        invoice = invoice.withExtraLines(List.copyOf(extras))
                .withPartnerDeal(source.partnerPurchaseOrderId(), source.partnerSharePct())
                .withSalesChannel(source.rawSalesChannel())
                .withPurpose(source.purpose(), source.linkedPurchaseOrderId(), source.paymentPlan())
                /* The quote's spill as stored, none staying none: the invoice counts the floor its quote counted. */
                .withPalletSpillCm(source.palletSpillCm())
                .withFreightMarkup(source.freightMarkup());
        validatePartnerAdvanceReservation(invoice, null);
        /* The hand layout is copied as the quote stands, never brought in line here as a save and
           Overnemen do: a layout its lines outgrew (an omdoos content changed after acceptance) is
           refused by name, so an invoice never bills fewer hand pallets than its quote unannounced. */
        validateForSave(invoice);
        if (noteAgreement) noteAgreementOutsideLink(source, webOrder ? WebOrderTerms.of(pricedSource) : null, creator, agreedHow);
        /* The invoice, a slotfactuur included, bills the pallets its quote counted. */
        SalesOrder created = orders.create(invoice, palletRule(source));
        copyVatChoice(source.id(), created.id());
        if (splitOrders != null && splitOrders.isResolvable()) splitOrders.get().copyToInvoice(source, created);
        copyCustomerRequest(source, created);
        captureAdvanceContents(created);

        events.add(new QuoteEvent(null, created.id(), QuoteEvent.Type.OPGEMAAKT,
                java.time.Instant.now(), creator.displayName(), false,
                "Factuur opgemaakt vanuit " + source.numberOrConcept(), null));
        events.add(new QuoteEvent(null, source.id(), QuoteEvent.Type.GEFACTUREERD,
                java.time.Instant.now(), creator.displayName(), false,
                "Factuur " + created.numberOrConcept() + " aangemaakt", null));
        recordActivity(created, "Factuur aangemaakt vanuit offerte");
        if (deductions != null) advanceBilling().saveFinal(created, source, deductions);
        archive(quoteId);
        fireCreationPush(SalesCreationPushNotifier.Ready.invoiceFromQuoteCreated(
                created.id(), created.number(), source.number(), creator));
        return created;
    }

    /**
     * The lines of an invoice made from this quote. A quote that left concept before LEGACY_UNTIL priced
     * its catalogue lines half up; from then on cost + markup rounds up, so such a line would cost a
     * cent more on the invoice. It takes over the quoted unit price instead, so quote and invoice show
     * the same. Lines with their own price, and every line of a later quote, stay as they are.
     */
    private List<SalesOrderLine> withQuotedPrices(SalesOrder quote, List<SalesOrderLine> lines) {
        Map<Long, Product> byId = products.list().stream().collect(Collectors.toMap(Product::id, Function.identity()));
        if (!needsLeftConcept(quote, byId)) return lines;
        Instant left = leftConcept(quote);
        if (!LeftConcept.beforeTwoDecimals(left)) return lines;
        return lines.stream().map(line -> {
            Product product = byId.get(line.productId());
            if (!SalesPricingCalculator.followsCostPlusMarkup(line, quote, product)) return line;
            BigDecimal quoted = pricing.unitPriceFor(product, quote, null, left);
            /* Staff's choice of the catalogue price ends here: the line now holds that price itself. */
            String source = SalesOrderLine.PRICE_STANDARD.equals(line.priceSource()) ? null : line.priceSource();
            return quoted.signum() > 0 ? line.withPrice(quoted, source) : line;
        }).toList();
    }

    /**
     * The customer agreed outside the quote link and staff note it while making the invoice: the quote
     * stands as accepted from now, without a signature, so its link takes no second answer and the
     * customer reads it as confirmed. A website order keeps these figures as the approved ones, which
     * its invoice is held to when it is issued. No mail leaves; the history names who noted it.
     */
    private void noteAgreementOutsideLink(SalesOrder quote, String webOrderTerms, ActorRef by, String how) {
        Instant now = Instant.now();
        SalesOrder accepted = orders.save(quote.withAcceptance(now));
        if (webOrderTerms != null) webOrders().recordAccepted(quote.id(), webOrderTerms);
        String summary = "Akkoord van de klant " + (how == null || how.isBlank() ? "buiten de link" : how.strip()) + " genoteerd";
        events.add(new QuoteEvent(null, quote.id(), QuoteEvent.Type.GETEKEND, now, by.displayName(), false, summary, null));
        recordActivity(ActivityLogService.ACTION_UPDATED, accepted, summary);
    }

    /** What the sheet asks for when a container becomes a quote: whose, at which prices, with which of its costs. */
    public record FromPurchaseOrderRequest(Long purchaseOrderId, Long customerId, String pricing, BigDecimal markupPct,
                                           boolean partner, BigDecimal sharePct, BigDecimal costPct,
                                           boolean includeInspection, List<Integer> otherCostIndexes, String salesChannel,
                                           /** The week every line promises ("2026-W36"); empty takes the container's expected arrival. */
                                           String deliveryWeek, SalesPurpose purpose, SalesPaymentPlan paymentPlan,
                                           PartnerAdvanceScheduleService.Request advanceSchedule,
                                           BigDecimal markupEurPerUnit) {
        public FromPurchaseOrderRequest(Long purchaseOrderId, Long customerId, String pricing, BigDecimal markupPct,
                boolean partner, BigDecimal sharePct, BigDecimal costPct, boolean includeInspection,
                List<Integer> otherCostIndexes, String salesChannel, String deliveryWeek, SalesPurpose purpose,
                SalesPaymentPlan paymentPlan, PartnerAdvanceScheduleService.Request advanceSchedule) {
            this(purchaseOrderId, customerId, pricing, markupPct, partner, sharePct, costPct, includeInspection,
                    otherCostIndexes, salesChannel, deliveryWeek, purpose, paymentPlan, advanceSchedule, null);
        }
        public FromPurchaseOrderRequest(Long purchaseOrderId, Long customerId, String pricing, BigDecimal markupPct,
                boolean partner, BigDecimal sharePct, BigDecimal costPct, boolean includeInspection, List<Integer> otherCostIndexes,
                String salesChannel, String deliveryWeek, SalesPurpose purpose, SalesPaymentPlan paymentPlan) {
            this(purchaseOrderId, customerId, pricing, markupPct, partner, sharePct, costPct, includeInspection,
                    otherCostIndexes, salesChannel, deliveryWeek, purpose, paymentPlan, null);
        }
        public FromPurchaseOrderRequest(Long purchaseOrderId, Long customerId, String pricing, BigDecimal markupPct,
                boolean partner, BigDecimal sharePct, BigDecimal costPct, boolean includeInspection, List<Integer> otherCostIndexes,
                String salesChannel, String deliveryWeek) {
            this(purchaseOrderId, customerId, pricing, markupPct, partner, sharePct, costPct, includeInspection, otherCostIndexes, salesChannel, deliveryWeek, null, null);
        }
        /** Compatibility for callers written before the delivery week could be chosen. */
        public FromPurchaseOrderRequest(Long purchaseOrderId, Long customerId, String pricing, BigDecimal markupPct,
                                        boolean partner, BigDecimal sharePct, BigDecimal costPct,
                                        boolean includeInspection, List<Integer> otherCostIndexes, String salesChannel) {
            this(purchaseOrderId, customerId, pricing, markupPct, partner, sharePct, costPct,
                    includeInspection, otherCostIndexes, salesChannel, null);
        }
    }

    /**
     * A container becomes a sales document in one transaction: ordinary sales
     * remain quotations; partner financing creates unsent draft invoices.
     * Every product line carries its
     * pieces, at the customer's prices or at the container's landed cost,
     * the inspection and other costs as lines of their own, and for a
     * partner the deal itself. One save, one diary line, one log entry on
     * both documents; nothing half-made is left behind when a rule fails.
     */
    @Transactional
    public SalesOrder createFromPurchaseOrder(FromPurchaseOrderRequest request) {
        if (request == null || request.purchaseOrderId() == null) throw new BusinessRuleException("Kies een inkooporder");
        if (purchaseOrders == null || !purchaseOrders.isResolvable()) {
            throw new BusinessRuleException("Inkoop is niet beschikbaar; probeer straks opnieuw");
        }
        be.enrosed.sourcing.application.PurchaseOrderService sourcing = purchaseOrders.get();
        PurchaseOrder container = sourcing.get(request.purchaseOrderId());
        if (container.lines().isEmpty()) throw new BusinessRuleException("Deze inkooporder heeft nog geen productregels");
        /* Without a customer the quote goes to the container's own partner: no searching. */
        Long customerId = request.customerId() != null ? request.customerId() : container.partnerCustomerId();
        if (customerId == null) throw new BusinessRuleException("Kies de klant voor de offerte");
        Customer customer = customers.get(customerId);
        boolean atCost = "COST".equalsIgnoreCase(request.pricing());
        BigDecimal markup = request.markupPct() == null ? BigDecimal.ZERO : request.markupPct();
        if (markup.signum() < 0) throw new BusinessRuleException("De opslag op de kostprijs kan niet negatief zijn");
        BigDecimal unitMarkup = request.markupEurPerUnit() == null ? BigDecimal.ZERO : request.markupEurPerUnit();
        if (unitMarkup.signum() < 0 || unitMarkup.stripTrailingZeros().scale() > 4)
            throw new BusinessRuleException("De vaste opslag per stuk moet positief of nul zijn, met maximaal vier decimalen");
        if (request.markupEurPerUnit() != null && markup.signum() != 0)
            throw new BusinessRuleException("Kies een procentuele opslag of een vast bedrag per stuk");
        boolean containersPartner = customerId.equals(container.partnerCustomerId());
        boolean partner = request.purpose() == SalesPurpose.STANDARD ? false
                : request.purpose() == SalesPurpose.PARTNER_ADVANCE || atCost && (request.partner() || containersPartner);
        if (request.purpose() == SalesPurpose.PARTNER_SETTLEMENT) throw new BusinessRuleException("Maak de slotfactuur via de veilingafrekening");
        if (partner && container.partnerCustomerId() != null && !containersPartner)
            throw new BusinessRuleException("Deze container is aan een andere partner gekoppeld");
        if (partner) atCost = true;
        if (partner && (markup.signum() != 0 || unitMarkup.signum() != 0))
            throw new BusinessRuleException("Partnerfinanciering heeft geen verkoopopslag; beheer de winstdeling op de partnerafspraak");
        /* The container's own deal comes first, then the customer's standing agreement. */
        BigDecimal share = partner
                ? percentage(request.sharePct() != null ? request.sharePct()
                        : containersPartner ? container.partnerSharePctOrDefault() : customer.partnerSharePctOrDefault(), "Ons deel van de winst")
                : null;
        BigDecimal costPct = partner
                ? percentage(request.costPct() != null ? request.costPct()
                        : containersPartner ? container.partnerCostPctOrDefault() : customer.partnerCostPctOrDefault(),
                        "Het deel van de kost dat de partner vooraf betaalt")
                : HUNDRED;
        if (!partner && request.advanceSchedule() != null)
            throw new BusinessRuleException("Voorschotafspraken horen bij een partnerfactuur vanuit de inkooporder");
        if (partner) {
            if (costPct.signum() == 0)
                throw new BusinessRuleException("Bij 0 % financiering is geen voorschotfactuur nodig; bewaar de partnerafspraak op de inkooporder");
            container = sourcing.lockForPartnerSettlement(container.id());
            if (container.partnerCustomerId() != null && !Objects.equals(container.partnerCustomerId(), customer.id()))
                throw new BusinessRuleException("Deze inkooporder is aan een andere klant gekoppeld");
            boolean financingChanged = !samePercentage(container.partnerCostPctOrDefault(), costPct);
            if (container.partnerCustomerId() == null || financingChanged
                    || !samePercentage(container.partnerSharePctOrDefault(), share))
                container = sourcing.setPartner(container.id(), new be.enrosed.sourcing.application.PurchaseOrderService.PartnerRequest(customer.id(), costPct, share));
            if (advanceSchedules != null && advanceSchedules.isResolvable()
                    && (request.advanceSchedule() != null || advanceSchedules.get().hasRows(container.id()))) {
                var scheduleRequest = request.advanceSchedule();
                if (financingChanged) {
                    if (scheduleRequest == null)
                        throw new BusinessRuleException("Geef de voorschottermijnen opnieuw op wanneer het financieringspercentage wijzigt");
                    scheduleRequest = new PartnerAdvanceScheduleService.Request(scheduleRequest.rows(), true);
                }
                return advanceSchedules.get().createInvoices(container.id(), scheduleRequest).getFirst();
            }
        }
        BigDecimal factor = BigDecimal.ONE.add(markup.divide(HUNDRED, 6, java.math.RoundingMode.HALF_UP))
                .multiply(costPct).divide(HUNDRED, 6, java.math.RoundingMode.HALF_UP);

        if (partner) factor = costPct.divide(HUNDRED, 8, java.math.RoundingMode.HALF_UP);

        /* The container's costing gives every line its cost, whatever the customer pays. */
        Map<Long, LandedCost.Line> costLines = new HashMap<>();
        LandedCost costing = sourcing.calculate(container);
        if (costing != null && costing.lines() != null) {
            for (LandedCost.Line line : costing.lines()) costLines.put(line.productId(), line);
        }
        /* The goods are still on their way: every line promises the week asked for, else the week the container arrives. */
        String deliveryWeek = requestedDeliveryWeek(request.deliveryWeek(), containerArrivalWeek(container));
        List<SalesOrderLine> lines = new java.util.ArrayList<>();
        // An advance claims one exact financing amount; cargo belongs to its separate immutable snapshot.
        for (PurchaseOrderLine line : partner ? List.<PurchaseOrderLine>of() : container.lines()) {
            if (line.quantity() <= 0) continue;
            BigDecimal unit = null;
            BigDecimal snapshot = null;
            int quantity = line.quantity();
            LandedCost.Line cost = costLines.get(line.productId());
            if (atCost) {
                if (cost == null || cost.landedUnitEur() == null || cost.landedUnitEur().signum() <= 0) {
                    throw new BusinessRuleException("Geen gelande kost voor " + productName(line.productId())
                            + "; reken de calculatie van " + container.number() + " eerst door");
                }
                unit = cost.landedUnitEur().multiply(factor).add(unitMarkup).setScale(4, java.math.RoundingMode.HALF_UP);
                /* The landed cost per piece is spread over the pieces the calculation counts; the same
                   pieces go on the quote, so the quote adds up to what the container cost us. */
                if (cost.quantity() > 0) quantity = cost.quantity();
            }
            /* The container price includes our own planned revenue. Retain that sales price above,
               but keep it out of the external-cost snapshot used to measure the sale's margin.
               Inspection and other costs already allocated into the line remain part of its cost. */
            if (!partner && cost != null && cost.landedUnitEur() != null && cost.landedUnitEur().signum() > 0) {
                snapshot = cost.landedUnitEur();
                if (cost.quantity() > 0 && Money.nz(cost.extraRevenueEur()).signum() != 0)
                    snapshot = Money.nz(cost.totalEur()).subtract(Money.nz(cost.extraRevenueEur()))
                            .divide(BigDecimal.valueOf(cost.quantity()), 4, java.math.RoundingMode.HALF_UP);
            }
            lines.add(new SalesOrderLine(null, line.productId(), quantity, unit, null, deliveryWeek, snapshot));
        }
        if (!partner && lines.isEmpty()) throw new BusinessRuleException("Deze inkooporder heeft geen regels met een aantal");
        lines = withCostSnapshots(lines, null);
        /* At customer prices the container's exact pieces stay on the lines until the first save,
           which rounds them; the step they will round to is remembered from the start. */
        if (!atCost) lines = stampOrderSteps(lines);

        /* The inspection and the other named costs already sit in every landed piece price, so a
           cost quote carries them in its lines; the request's flags from before that are ignored. */
        List<SalesExtraLine> extras = new java.util.ArrayList<>();
        /* Apart from the piece price, the inspection and other named costs travel as lines of their own;
           spread by a key they are inside every piece price already and must not travel twice. */
        if (atCost && !partner && !container.separateInPiecePrice()) {
            String suffix = " · " + container.displayName();
            if (request.includeInspection() && container.inspectionCostEur() != null && container.inspectionCostEur().signum() > 0) {
                extras.add(new SalesExtraLine("Inspectie" + suffix, BigDecimal.ONE, part(container.inspectionCostEur(), costPct)));
            }
            for (Integer index : request.otherCostIndexes() == null ? List.<Integer>of() : request.otherCostIndexes()) {
                if (index == null || index < 0 || index >= container.otherCosts().size()) continue;
                OtherCost other = container.otherCosts().get(index);
                if (other.label() == null || other.label().isBlank() || other.amountEur() == null || other.amountEur().signum() <= 0) continue;
                extras.add(new SalesExtraLine(other.label().strip() + suffix, BigDecimal.ONE, part(other.amountEur(), costPct)));
            }
        }

        if (partner) {
            BigDecimal commitment = PartnerAdvanceBasis.amount(costing, costPct);
            if (commitment.signum() <= 0) throw new BusinessRuleException("Bereken eerst een positief voorschotbedrag voor deze inkooporder");
            extras.add(new SalesExtraLine("Voorschot · " + container.displayName(), BigDecimal.ONE, commitment));
        }
        String channel = !isBlank(request.salesChannel()) ? request.salesChannel() : partner ? "PARTNER" : null;
        String internalNotes = partner
                ? "Partnercontainer " + containerReference(container) + ": voorschot van " + pct(costPct)
                        + " % van het inkooptotaal inclusief Enrosed-kosten en aparte kosten. Na de veiling volgt een afzonderlijke resultaatverrekening met "
                        + pct(share) + " % winstdeling."
                : "Offerte gemaakt vanuit inkooporder " + containerReference(container) + (atCost ? " aan kostprijs." : ".");
        Carrier defaultCarrier = shippingCarriers.findAll().stream().filter(Carrier::active).findFirst().orElse(null);
        Long defaultCarrierId = defaultCarrier == null ? null : defaultCarrier.id();
        ActorRef creator = currentActor();
        LocalDate today = LocalDate.now();
        SalesOrder draft = new SalesOrder(
                null, partner ? null : nextNumber(), customer.id(), customer.countryCode(), today, BusinessDays.add(today, 30),
                QuoteStatus.CONCEPT, isBlank(customer.incoterm()) ? "DAP" : customer.incoterm(), null, "",
                atCost && !partner ? MarkupMode.CONTAINER_COST : MarkupMode.PRODUCT, settings.defaultMarkupPct(), null, null,
                null, null, null, 0, null, null, null, internalNotes,
                DeliveryTermsState.VOLLEDIG,
                /* The container's freight is already inside the landed cost; a cost quote adds none of its own. */
                atCost ? FreightState.AANGEVULD : FreightState.BEREKEND, atCost ? BigDecimal.ZERO : null,
                LoadMode.PALLETS, PalletProfile.EURO_120X80, settings.standardMaxHeightCm(),
                /* At cost the freight is a fixed zero, whatever carrier the house normally uses. */
                atCost ? FreightPricingStrategy.FIXED
                        : defaultCarrierId == null ? FreightPricingStrategy.COUNTRY_PALLET : FreightPricingStrategy.CARRIER,
                null, atCost ? null : defaultCarrierId, null,
                partner ? DocumentType.FACTUUR : DocumentType.OFFERTE,
                partner ? BusinessDays.add(today, 30) : null, null, null, null, lines, List.of())
                .withExtraLines(extras)
                .withPartnerDeal(partner ? container.id() : null, share)
                .withSalesChannel(channel)
                .withFreightMarkup(atCost || defaultCarrier == null ? CarrierMarkup.NONE : defaultCarrier.markup())
                .withPurpose(partner ? SalesPurpose.PARTNER_ADVANCE : SalesPurpose.STANDARD, container.id(),
                        request.paymentPlan() != null ? request.paymentPlan()
                                : partner ? SalesPaymentPlan.THIRD_TWO_THIRDS_PRODUCTION : SalesPaymentPlan.FULL)
                /* A new document: the standard spill with the standard height. */
                .withPalletSpillCm(settings.standardSpillCm());
        /* At sales prices the lines are new lines like any other: the customer's agreed prices come first. */
        if (!atCost) draft = withPriceSources(null, draft);
        if (partner) {
            List<SalesOrder> existing = orders.findAll().stream().filter(order -> order.isInvoice() && order.isPartnerAdvance()
                    && Objects.equals(order.linkedPurchaseOrderId(), request.purchaseOrderId()) && PartnerFinancingService.live(order)).toList();
            if (!existing.isEmpty()) {
                if (existing.size() == 1) {
                    SalesOrder previous = existing.getFirst();
                    if (Objects.equals(previous.customerId(), draft.customerId())
                            && samePercentage(previous.partnerSharePct(), draft.partnerSharePct())
                            && previous.paymentPlan() == draft.paymentPlan()
                            && sameQuotedLines(previous.lines(), draft.lines())
                            && sameQuotedExtras(previous.extraLines(), draft.extraLines())) return previous;
                }
                throw new BusinessRuleException("Er bestaat al een voorschotfactuur voor deze inkooporder; open die factuur of het bestaande termijnplan");
            }
            requireAdvanceBeforeSettlement(draft);
            if (advanceSchedules != null && advanceSchedules.isResolvable())
                advanceSchedules.get().prepareUnscheduledCreation(container.id());
            validatePartnerAdvanceReservation(draft, null);
        }
        validateForSave(draft);
        /* A container's goods on a new document: the rule for new documents. */
        SalesOrder created = orders.create(draft, PalletCountRule.forNew());

        String how = partner
                ? " als partnercontainer: " + pct(share) + " % winstdeling, " + pct(costPct) + " % van de kost vooraf"
                : atCost ? " aan kostprijs" : " aan klantprijzen";
        captureAdvanceContents(created, deliveryWeek);
        events.add(new QuoteEvent(null, created.id(), QuoteEvent.Type.OPGEMAAKT,
                java.time.Instant.now(), creator.displayName(), false,
                (partner ? "Conceptfactuur" : "Offerte") + " opgemaakt vanuit inkooporder " + containerReference(container) + how, null));
        recordActivity(created, (partner ? "Conceptfactuur" : "Offerte") + " aangemaakt vanuit inkooporder " + containerReference(container) + how);
        if (partner) adoptPartnerContainer(container.id(), customer.id(), costPct, share);
        recordPurchaseActivity(container.id(), container.number(),
                (partner ? "Conceptfactuur " : "Verkoopofferte ") + created.numberOrConcept() + " gemaakt voor " + customer.company() + how);
        fireCreationPush(partner ? SalesCreationPushNotifier.Ready.invoiceCreated(created.id(), created.number(), creator)
                : SalesCreationPushNotifier.Ready.quoteCreated(created.id(), created.number(), creator));
        return created;
    }

    private static BigDecimal part(BigDecimal amount, BigDecimal pct) {
        return amount.multiply(pct).divide(HUNDRED, 2, java.math.RoundingMode.HALF_UP);
    }

    private static final java.util.regex.Pattern ISO_WEEK = java.util.regex.Pattern.compile("^\\d{4}-W(0[1-9]|[1-4]\\d|5[0-3])$");

    /** The week the caller chose, checked; blank falls back to what the container promises. */
    static String requestedDeliveryWeek(String requested, String fallback) {
        if (requested == null || requested.isBlank()) return fallback;
        String week = requested.strip().toUpperCase();
        if (!ISO_WEEK.matcher(week).matches()) throw new BusinessRuleException("Kies een geldige leverweek, zoals 2026-W36");
        return week;
    }

    /**
     * The delivery week a quote from a container can promise: the ISO week the
     * container is expected, as logistics writes it ("2026-W36"). A container
     * that has already been received is stock, and stock needs no promise; a
     * container without an expected arrival leaves the week open.
     */
    static String containerArrivalWeek(PurchaseOrder container) {
        if (container == null || container.expectedArrival() == null || container.receivedOn() != null) return null;
        java.time.temporal.WeekFields week = java.time.temporal.WeekFields.ISO;
        return String.format("%d-W%02d",
                container.expectedArrival().get(week.weekBasedYear()),
                container.expectedArrival().get(week.weekOfWeekBasedYear()));
    }

    /** A profit share in a sentence: 50, 33,5 (a percentage, not an amount: half up). */
    private static String shareText(BigDecimal value) {
        return String.format(java.util.Locale.forLanguageTag("nl-BE"), "%,.2f",
                Money.nz(value).setScale(2, java.math.RoundingMode.HALF_UP)).replace(",00", "");
    }

    private static String pct(BigDecimal value) {
        return value == null ? "0" : value.stripTrailingZeros().toPlainString();
    }

    private String productName(Long productId) {
        return products.list().stream().filter(product -> product.id().equals(productId))
                .map(Product::name).findFirst().orElse("product " + productId);
    }

    /** The container's own diary line: what the partner side did with it. */
    /**
     * A container that gets its first partner document becomes a partner
     * container with that customer's deal; one that already has a partner keeps it.
     */
    private void adoptPartnerContainer(Long purchaseOrderId, Long customerId, BigDecimal costPct, BigDecimal sharePct) {
        if (purchaseOrderId == null || customerId == null || purchaseOrders == null || !purchaseOrders.isResolvable()) return;
        try {
            purchaseOrders.get().adoptPartner(purchaseOrderId, customerId, costPct, sharePct);
        } catch (NotFoundException gone) {
            /* A container that no longer exists cannot take a partner; the sales document keeps its own link. */
        }
    }

    /** Inspection and other costs booked apart from the piece price, spread per piece for the settlement. */
    private record SeparateCosts(BigDecimal total, int pieces, BigDecimal perPiece) {
        static final SeparateCosts NONE = new SeparateCosts(BigDecimal.ZERO, 0, BigDecimal.ZERO);
    }

    /**
     * The inspection and other named costs of the container that no key spread into the
     * piece prices. They cost us money all the same, so the settlement counts them per
     * piece over the whole container, as a PIECES key would; spread ones already sit in
     * the landed unit the request carries.
     */
    private SeparateCosts separateCostsApart(Long purchaseOrderId) {
        if (purchaseOrderId == null || purchaseOrders == null || !purchaseOrders.isResolvable()) return SeparateCosts.NONE;
        try {
            be.enrosed.sourcing.application.PurchaseOrderService sourcing = purchaseOrders.get();
            PurchaseOrder container = sourcing.get(purchaseOrderId);
            LandedCost costing = container == null ? null : sourcing.calculate(container);
            LandedCost.Totals totals = costing == null ? null : costing.totals();
            if (totals == null || totals.separateCostsInPiecePrice() || totals.pieces() <= 0
                    || totals.separateCostsEur() == null || totals.separateCostsEur().signum() <= 0) {
                return SeparateCosts.NONE;
            }
            return new SeparateCosts(totals.separateCostsEur(), totals.pieces(),
                    totals.separateCostsEur().divide(BigDecimal.valueOf(totals.pieces()), 4, java.math.RoundingMode.HALF_UP));
        } catch (NotFoundException gone) {
            return SeparateCosts.NONE;
        }
    }

    /** The part of the cost this customer pays up front by standing agreement; the whole cost when unknown. */
    private BigDecimal partnerCostPctOf(Long customerId) {
        try {
            return customers.get(customerId).partnerCostPctOrDefault();
        } catch (NotFoundException gone) {
            return HUNDRED;
        }
    }

    /**
     * The container for internal notes and events: the purchase order number
     * for the audit trail, with our own name behind it when that differs,
     * "PO-2026-011 (container/2026/002)".
     */
    static String containerReference(PurchaseOrder container) {
        String number = container.number() == null || container.number().isBlank() ? "#" + container.id() : container.number().strip();
        String name = container.displayName();
        return name.equals(number) ? number : number + " (" + name + ")";
    }

    /** The same reference by id; the bare id when purchasing cannot be asked or the order is gone. */
    private String linkedContainerReference(Long purchaseOrderId) {
        if (purchaseOrderId == null) return "";
        if (purchaseOrders != null && purchaseOrders.isResolvable()) {
            try {
                PurchaseOrder container = purchaseOrders.get().get(purchaseOrderId);
                if (container != null) return containerReference(container);
            } catch (RuntimeException gone) { /* the plain id still identifies it */ }
        }
        return purchaseOrderId.toString();
    }

    /** Number and name of the containers these documents come from, in one read. */
    public Map<Long, be.enrosed.sourcing.domain.PurchaseOrderName> containerNames(java.util.Collection<Long> purchaseOrderIds) {
        if (purchaseOrderIds == null || purchaseOrderIds.isEmpty() || purchaseOrders == null || !purchaseOrders.isResolvable())
            return Map.of();
        return purchaseOrders.get().names(purchaseOrderIds);
    }

    void recordPurchaseActivity(Long purchaseOrderId, String number, String summary) {
        if (activity == null || !activity.isResolvable() || purchaseOrderId == null) return;
        activity.get().record(ActivityLogService.ACTION_UPDATED, "PURCHASE_ORDER",
                purchaseOrderId.toString(), number, summary);
    }

    /** A single plan milestone is one invoice and never a second financing percentage. */
    @Transactional
    public SalesOrder createScheduledPartnerAdvance(PurchaseOrder purchase, long rowId, String label,
                                                    BigDecimal amount, LocalDate dueDate, String notes) {
        return createScheduledPartnerAdvance(purchase, rowId, label, amount, dueDate, notes, null);
    }

    @Transactional
    public SalesOrder createScheduledPartnerAdvance(PurchaseOrder purchase, long rowId, String label,
                                                    BigDecimal amount, LocalDate dueDate, String notes, Long sourceQuoteId) {
        Customer partner = customers.get(purchase.partnerCustomerId());
        LocalDate today = LocalDate.now();
        SalesOrder invoice = new SalesOrder(null, null, partner.id(), partner.countryCode(),
                today, BusinessDays.add(today, 30), QuoteStatus.CONCEPT,
                isBlank(partner.incoterm()) ? "DAP" : partner.incoterm(), null, notes,
                MarkupMode.PRODUCT, BigDecimal.ZERO, null, null, null, null, null, 0, null, null, null, null,
                DeliveryTermsState.VOLLEDIG, FreightState.AANGEVULD, BigDecimal.ZERO, LoadMode.PALLETS,
                PalletProfile.EURO_120X80, settings.standardMaxHeightCm(), FreightPricingStrategy.FIXED, null, null, null,
                DocumentType.FACTUUR, dueDate == null ? BusinessDays.add(today, 30) : dueDate, null, sourceQuoteId, null, List.of(), List.of())
                .withExtraLines(List.of(new SalesExtraLine("Voorschot · " + label, BigDecimal.ONE, amount)))
                .withPartnerDeal(purchase.id(), purchase.partnerSharePctOrDefault()).withSalesChannel("PARTNER")
                .withPurpose(SalesPurpose.PARTNER_ADVANCE, purchase.id(), SalesPaymentPlan.FULL)
                /* A new document: the standard spill with the standard height. */
                .withPalletSpillCm(settings.standardSpillCm());
        requireAdvanceBeforeSettlement(invoice);
        validatePartnerAdvanceReservation(invoice, rowId);
        validateForSave(invoice);
        /* A term made from a quote counts like that quote; a term of the plan alone is new (PalletCountRule.forNew, PACKED since 2026-11-25). */
        SalesOrder saved = orders.create(invoice,
                sourceQuoteId == null ? PalletCountRule.forNew() : orders.palletCountRule(sourceQuoteId));
        copyVatChoice(sourceQuoteId, saved.id());
        captureAdvanceContents(saved);
        events.add(new QuoteEvent(null, saved.id(), QuoteEvent.Type.OPGEMAAKT, Instant.now(), currentActor().displayName(), false,
                "Voorschottermijn " + label + " aangemaakt", null));
        recordActivity(saved, "Voorschottermijn " + label + " aangemaakt");
        if (sourceQuoteId != null) events.add(new QuoteEvent(null, sourceQuoteId, QuoteEvent.Type.GEFACTUREERD,
                Instant.now(), currentActor().displayName(), false, "Voorschotfactuur " + saved.numberOrConcept() + " aangemaakt voor " + label, null));
        return saved;
    }

    /**
     * The one rule for a partner advance term: its invoice is FIXED once it is
     * no longer a concept, has payment history (voided receipts and the legacy
     * paid marker included) or a live credit note. A concept, also one that was
     * issued and reopened, follows a new split of the plan. Deleting a reopened
     * concept stays refused: its number must not leave the series.
     */
    boolean scheduledAdvanceFixed(SalesOrder invoice) {
        if (invoice.status() != QuoteStatus.CONCEPT || invoice.paidAt() != null) return true;
        if (invoice.id() != null && incomingPayments != null && incomingPayments.isResolvable()
                && incomingPayments.get().hasHistory(invoice.id())) return true;
        return invoice.id() != null && !liveCreditNotesOf(invoice.id()).isEmpty();
    }

    /**
     * A concept, also an issued-then-reopened one, follows its re-split term in
     * place: the same number, its single "Voorschot · <label>" line at the new
     * amount and the term's due date. Called by the schedule save, in its
     * transaction, after the term itself was saved, so the reservation check
     * sees the new amount. The fixed rule is checked again under the lock.
     * A term sentence that older invoices stored in their notes names the old
     * label and share; it is dropped, the buyer's own note stays.
     */
    SalesOrder reviseScheduledPartnerAdvance(PurchaseOrder purchase, long invoiceId, String label, BigDecimal amount, LocalDate dueDate) {
        lockDocumentForMutation(invoiceId);
        SalesOrder current = get(invoiceId);
        if (!current.isInvoice() || !current.isPartnerAdvance() || current.status() != QuoteStatus.CONCEPT
                || !Objects.equals(current.linkedPurchaseOrderId(), purchase.id()))
            throw new BusinessRuleException("Alleen een conceptvoorschotfactuur van deze container volgt de nieuwe verdeling");
        if (scheduledAdvanceFixed(current))
            throw new BusinessRuleException("Factuur " + current.numberOrConcept()
                    + " heeft een betaalhistoriek of creditnota en staat vast; de termijn blijft ongewijzigd");
        BigDecimal before = Money.money(price(current).totals().total());
        SalesOrder revised = withTermDueDateAndNotes(current, dueDate == null ? current.invoiceDueDate() : dueDate,
                        withoutGeneratedTermNote(current.notes()))
                .withExtraLines(List.of(new SalesExtraLine("Voorschot · " + label, BigDecimal.ONE, Money.money(amount))));
        requireAdvanceBeforeSettlement(revised);
        validateForSave(revised);
        validatePartnerAdvanceReservation(revised, null);
        SalesOrder saved = orders.save(revised);
        String summary = "Voorschottermijn aangepast: € " + money(before) + " → € " + money(amount);
        events.add(new QuoteEvent(null, saved.id(), QuoteEvent.Type.OPGEMAAKT, Instant.now(), currentActor().displayName(), false,
                summary, null));
        recordActivity(ActivityLogService.ACTION_UPDATED, saved, summary + " (" + label + ")");
        return saved;
    }

    /**
     * The term sentence a scheduled advance stored in its notes between
     * 2026-09-08 and 2026-09-10 ("Voorschot · 2/3 na productie. Vast bedrag van
     * het afgesproken voorschot. Deze factuur betreft ..." and its older
     * "Partnervoorschot · ..." form), whatever label or share it named.
     */
    private static final Pattern GENERATED_TERM_NOTE = Pattern.compile(
            "^(?:Voorschot · .+?\\. (?:Vast bedrag|[0-9.]+%) van het afgesproken voorschot\\. "
                    + "Deze factuur betreft uitsluitend deze termijn; de eindafrekening volgt afzonderlijk\\."
                    + "|Partnervoorschot · .+?\\. (?:Vast bedrag|[0-9.]+%) van de afgesproken partnerbijdrage € [0-9.]+ "
                    + "\\([0-9.]+% van kostbasis € [0-9.]+\\)\\. Deze factuur betreft uitsluitend deze termijn\\.)(?=\\s|$)");

    /** The notes without a leading generated term sentence; the buyer's own note after it stays. */
    static String withoutGeneratedTermNote(String notes) {
        if (notes == null) return null;
        String stripped = notes.strip();
        var matcher = GENERATED_TERM_NOTE.matcher(stripped);
        if (!matcher.lookingAt()) return notes;
        String rest = stripped.substring(matcher.end()).strip();
        return rest.isEmpty() ? null : rest;
    }

    private static SalesOrder withTermDueDateAndNotes(SalesOrder order, LocalDate dueDate, String notes) {
        return new SalesOrder(order.id(), order.number(), order.customerId(), order.countryCode(),
                order.orderDate(), order.validUntil(), order.status(), order.incoterm(),
                order.paymentTerms(), notes, order.markupMode(), order.orderMarkupPct(),
                order.extraDiscountPct(), order.extraDiscountLabel(), order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(), order.decidedAt(),
                order.signedByName(), order.customerMessage(), order.internalNotes(),
                order.deliveryTerms(), order.freight(), order.manualFreightEur(),
                order.loadMode(), order.palletProfile(), order.maxPalletHeightCm(),
                order.freightPricingStrategy(), order.freightRatePerCbmEur(),
                order.freightCarrierId(), order.freightCarrierExtraEur(),
                order.docType(), dueDate, order.paidAt(), order.sourceQuoteId(),
                order.goodsShippedAt(), order.lines(), order.pallets()).carrying(order);
    }

    private void validatePartnerAdvanceReservation(SalesOrder invoice, Long scheduleRowId) {
        if (advanceSchedules != null && advanceSchedules.isResolvable()) advanceSchedules.get().validateReservation(invoice, scheduleRowId);
    }

    private void captureAdvanceContents(SalesOrder invoice) {
        if (advanceContents != null && advanceContents.isResolvable()) advanceContents.get().capture(invoice);
    }

    private void captureAdvanceContents(SalesOrder invoice, String deliveryWeek) {
        if (advanceContents != null && advanceContents.isResolvable()) advanceContents.get().capture(invoice, deliveryWeek);
    }

    /** Partner financial workflows lock the purchase before the invoice, including draft deletion. */
    void lockDocumentForMutation(long id) { lockDocument(id, true); }

    /** Customer-session writers and the token portal: the same row lock, never the staff gate. */
    void lockDocumentForCustomer(long id) { lockDocument(id, false); }

    /**
     * The staff gate of a website order runs after the document lock: it
     * refuses a screen the customer has since overtaken and takes the order
     * into processing on the first staff mutation.
     */
    private void lockDocument(long id, boolean staffGate) {
        if (documentLocks != null && documentLocks.isResolvable()) {
            documentLocks.get().lock(id);
            if (staffGate && webOrders != null && webOrders.isResolvable()) webOrders.get().afterStaffLock(id);
            return;
        }
        // Compatibility for isolated unit tests using in-memory repositories without a persistence context.
        SalesOrder beforeLock = get(id);
        Long purchaseId = beforeLock.isPartnerDeal() ? beforeLock.linkedPurchaseOrderId() : null;
        if (purchaseId != null && purchaseOrders != null && purchaseOrders.isResolvable())
            purchaseOrders.get().lockForPartnerSettlement(purchaseId);
        orders.lockById(id);
        SalesOrder locked = get(id);
        if (beforeLock.isPartnerDeal() != locked.isPartnerDeal()
                || !Objects.equals(beforeLock.linkedPurchaseOrderId(), locked.linkedPurchaseOrderId()))
            throw new BusinessRuleException("De containerkoppeling is intussen gewijzigd; laad het document opnieuw");
        if (staffGate && webOrders != null && webOrders.isResolvable()) webOrders.get().afterStaffLock(id);
    }

    /**
     * "In verwerking nemen": from here the customer can no longer change or
     * cancel the website order. Taking it twice changes nothing.
     */
    @Transactional
    public SalesOrder takeIntoProcessing(long id) {
        try {
            if (staffRevision != null && staffRevision.isResolvable()) staffRevision.get().markExplicitTake();
        } catch (RuntimeException outsideRequest) {
            // Without a request the take is recorded as automatic.
        }
        lockDocumentForMutation(id);
        WebOrders.Row row = webOrders() == null ? null : webOrders().find(id).orElse(null);
        if (row == null) throw new BusinessRuleException("Dit document is geen websitebestelling van een ingelogde klant.");
        if (row.customerCancelledAt() != null) throw new BusinessRuleException("De klant heeft deze bestelling geannuleerd.");
        return get(id);
    }

    private boolean hasAdvanceContents(SalesOrder invoice) {
        return advanceContents != null && advanceContents.isResolvable() && advanceContents.get().find(invoice).isPresent();
    }

    /** Net auction proceeds after auction fees; legacy client unit cost is ignored. */
    public record AuctionLine(Long productId, int quantity, BigDecimal proceedsEur, BigDecimal landedUnitCostEur) {}

    public record AuctionSettlementRequest(Long customerId, Long purchaseOrderId, String reference, Long sourceId,
                                           BigDecimal costSharePct, BigDecimal profitSharePct,
                                           List<AuctionLine> lines, String note, Boolean finalSettlement) {
        public AuctionSettlementRequest(Long customerId, Long purchaseOrderId, String reference, Long sourceId,
                                        BigDecimal costSharePct, BigDecimal profitSharePct, List<AuctionLine> lines, String note) {
            this(customerId, purchaseOrderId, reference, sourceId, costSharePct, profitSharePct, lines, note, null);
        }
    }

    /** The availability as the purchase screens show it: with what open meldingen still claim per line. */
    public PartnerSettlementLedger.Availability partnerSettlementAvailabilityWithReports(long purchaseId) {
        PartnerSettlementLedger.Availability availability = partnerSettlementAvailability(purchaseId);
        return reportBacking() == null ? availability : availability.withOpenReported(openReported(purchaseId));
    }

    /** Per product of this container: what open partner meldingen still claim (empty without the portal). */
    public Map<Long, PartnerReportBacking.OpenReported> openReported(long purchaseId) {
        return reportBacking() == null ? Map.of() : reportBacking().openReported(purchaseId);
    }

    public PartnerSettlementLedger.Availability partnerSettlementAvailability(long purchaseId) {
        PurchaseOrder purchase = purchaseOrders.get().get(purchaseId);
        return partnerSettlementAvailability(purchase, orders.findAll(), purchaseOrders.get().reconciliation(purchaseId), this::price);
    }

    /**
     * The same availability from what the caller already read (PartnerFinancingService, erp-traag.md F2): the
     * container, every sales document (as list()), its reconciliation and a pricing that answers as price().
     */
    PartnerSettlementLedger.Availability partnerSettlementAvailability(PurchaseOrder purchase, List<SalesOrder> all,
            be.enrosed.sourcing.domain.PurchaseReconciliation reconciliation, Function<SalesOrder, PricedOrder> pricing) {
        long purchaseId = purchase.id();
        var linked = all.stream().filter(order -> Objects.equals(purchaseId, order.linkedPurchaseOrderId())).toList();
        return PartnerSettlementLedger.calculate(purchaseId, purchase.partnerCustomerId(), reconciliation,
                linked, pricing, order -> partnerSettlements != null && partnerSettlements.isResolvable()
                        ? partnerSettlements.get().find(order.id()) : null);
    }

    /**
     * What a settlement of these lines on this container comes to: createAuctionSettlement's checks
     * and arithmetic (cost share of what remains, our value, advance credit, final true-up, snapshot
     * allocation, extra lines), computed once and shared with the Veilingverkopen preview. Nothing is
     * written. {@code balanceEur} = what the invoice still claims after the advance credit.
     * {@code correctionEur} = a slotfactuur's true-up of the earlier deelfacturen (the adjusted total
     * minus the sum of this document's own line values; it sits on the last snapshot line), else 0.
     */
    public record AuctionSettlementPlan(PurchaseOrder container, long customerId, BigDecimal profitSharePct,
                                        boolean finalSettlement, List<SalesOrderLine> lines,
                                        List<PartnerSettlements.Line> snapshotLines, List<SalesExtraLine> extras,
                                        BigDecimal costTotalEur, BigDecimal proceedsTotalEur, BigDecimal valueEur,
                                        BigDecimal advanceEur, String detail, SalesOrder source,
                                        BigDecimal correctionEur) {
        public BigDecimal balanceEur() {
            return valueEur.subtract(advanceEur);
        }
    }

    /**
     * The document texts of a settlement made by Veilingverkopen (an internal parameter, never a
     * REST body): the Documentnotitie and the internal note, written from the plan the document is
     * made with. The manual Veilingafrekening keeps the texts of {@link #createAuctionSettlement}.
     */
    public interface ReportTexts {
        String notes(AuctionSettlementPlan plan);

        String internalNotes(AuctionSettlementPlan plan);
    }

    /** What {@link #createAuctionSettlementFromReports(AuctionSettlementRequest, ReportTexts)} made, with the plan it used. */
    public record SettlementFromReports(SalesOrder order, AuctionSettlementPlan plan) {}

    /** A settlement's legal sentences, kept word for word in every settlement note. */
    public static final String SETTLEMENT_NEGATIVE_BALANCE = "Negatief saldo: tegoed voor de partner, geen inkomende betaling.";
    public static final String SETTLEMENT_OPEN_ADVANCES = "Open voorschotfacturen blijven afzonderlijk te betalen; ontvangen bedragen staan in het betaalregister.";

    /**
     * Settles every usable piece once at external container cost plus our agreed
     * share of the net profit or loss. Issued advances are credited in full,
     * independently of their cash receipts. The container lock serializes drafts;
     * cancelled documents keep their immutable snapshots and may be replaced.
     *
     * Pieces that open partner meldingen still claim (Veilingverkopen) are not available here: they
     * are invoiced through Veilingverkopen, which calls {@link #createAuctionSettlementFromReports}.
     */
    @Transactional
    public SalesOrder createAuctionSettlement(AuctionSettlementRequest request) {
        return createAuctionSettlement(request, false);
    }

    /**
     * The Veilingverkopen entry point: the lines ARE the open meldingen of this container, so the
     * plain ledger remaining applies (no limit for open meldingen). Runs in the caller's transaction,
     * which holds the partner, container and product locks.
     */
    @Transactional
    public SalesOrder createAuctionSettlementFromReports(AuctionSettlementRequest request) {
        return createAuctionSettlement(request, true, null).order();
    }

    /**
     * As {@link #createAuctionSettlementFromReports(AuctionSettlementRequest)}, with the document texts
     * written by Veilingverkopen from the plan this document is made with (the compact note); answers
     * the document and that plan, so the caller's figures are the document's own.
     */
    @Transactional
    public SettlementFromReports createAuctionSettlementFromReports(AuctionSettlementRequest request, ReportTexts texts) {
        return createAuctionSettlement(request, true, texts);
    }

    /** What {@link #createAuctionSettlementFromReports} would make, without the lock and without writing. */
    public AuctionSettlementPlan previewAuctionSettlementFromReports(AuctionSettlementRequest request) {
        return planAuctionSettlement(request, true, false);
    }

    private SalesOrder createAuctionSettlement(AuctionSettlementRequest request, boolean fromReports) {
        return createAuctionSettlement(request, fromReports, null).order();
    }

    private SettlementFromReports createAuctionSettlement(AuctionSettlementRequest request, boolean fromReports,
                                                          ReportTexts texts) {
        AuctionSettlementPlan plan = planAuctionSettlement(request, fromReports, true);
        PurchaseOrder container = plan.container();
        long purchaseId = container.id();
        SalesOrder source = plan.source();
        BigDecimal profitShare = plan.profitSharePct();
        boolean finalSettlement = plan.finalSettlement();
        BigDecimal costTotal = plan.costTotalEur();
        BigDecimal proceedsTotal = plan.proceedsTotalEur();
        BigDecimal fullTotal = plan.valueEur();
        BigDecimal advance = plan.advanceEur();
        Customer partner = customers.get(plan.customerId());
        String reference = container.number();
        String audited = containerReference(container);
        String documentName = finalSettlement ? "Slotfactuur" : "Deelfactuur";
        /* Veilingverkopen writes its own compact texts from this plan; the manual sheet keeps these. */
        String notes = texts != null ? texts.notes(plan)
                : documentName + " partnercontainer " + container.displayName() + " · " + pct(profitShare)
                + " % van netto veilingresultaat (ook verlies).\n" + plan.detail()
                + "Externe kost € " + money(costTotal) + "; netto opbrengst € " + money(proceedsTotal)
                + "; volledige waarde € " + money(fullTotal) + "; uitgereikte voorschotten verrekend € " + money(advance)
                + "; saldo € " + money(fullTotal.subtract(advance)) + "."
                + (fullTotal.compareTo(advance) < 0 ? " " + SETTLEMENT_NEGATIVE_BALANCE : "")
                + " " + SETTLEMENT_OPEN_ADVANCES;
        String internalNotes = texts != null ? texts.internalNotes(plan) : request.note();
        LocalDate today = LocalDate.now();
        SalesOrder invoice = new SalesOrder(null, null, partner.id(), partner.countryCode(),
                today, BusinessDays.add(today, 30), QuoteStatus.CONCEPT,
                isBlank(partner.incoterm()) ? "DAP" : partner.incoterm(), partner.paymentTerms(), notes,
                MarkupMode.PRODUCT, BigDecimal.ZERO, null, null,
                null, null, null, 0, null, null, null, internalNotes,
                DeliveryTermsState.VOLLEDIG, FreightState.AANGEVULD, BigDecimal.ZERO,
                LoadMode.PALLETS, PalletProfile.EURO_120X80, settings.standardMaxHeightCm(),
                FreightPricingStrategy.FIXED, null, null, null,
                DocumentType.FACTUUR, BusinessDays.add(today, 30), null, null, null, plan.lines(), List.of())
                .withExtraLines(plan.extras()).withPartnerDeal(purchaseId, profitShare).withSalesChannel("PARTNER").asPartnerSettlement()
                .withPurpose(SalesPurpose.PARTNER_SETTLEMENT, purchaseId, SalesPaymentPlan.FULL)
                /* A new document: the standard spill with the standard height. */
                .withPalletSpillCm(settings.standardSpillCm());
        validateForSave(invoice);
        /* The auction's own lines on a new document: the rule for new documents. */
        SalesOrder created = orders.create(invoice, PalletCountRule.forNew());
        if (partnerSettlements != null && partnerSettlements.isResolvable())
            partnerSettlements.get().save(created.id(), purchaseId, new PartnerSettlements.Snapshot(fullTotal, costTotal, advance,
                    finalSettlement, List.copyOf(plan.snapshotLines())));
        adoptPartnerContainer(purchaseId, partner.id(), request.costSharePct() == null ? container.partnerCostPctOrDefault()
                : HUNDRED.subtract(percentage(request.costSharePct(), "Eigen aandeel in de kost")), profitShare);
        String made = documentName + " partnercontainer " + audited + (fromReports ? " uit veilingverkopen" : "");
        events.add(new QuoteEvent(null, created.id(), QuoteEvent.Type.OPGEMAAKT, Instant.now(), currentActor().displayName(), false,
                made, null));
        if (source != null) events.add(new QuoteEvent(null, source.id(), QuoteEvent.Type.GEFACTUREERD, Instant.now(),
                currentActor().displayName(), false, documentName + " " + created.numberOrConcept() + " aangemaakt", null));
        recordActivity(created, made + " aangemaakt");
        recordPurchaseActivity(purchaseId, reference, documentName + " " + created.numberOrConcept() + ": € " + money(fullTotal.subtract(advance)));
        return new SettlementFromReports(created, plan);
    }

    /**
     * The checks and the arithmetic of a settlement, nothing written. {@code lock} takes the
     * container FOR UPDATE (a creation); the preview reads without it. Not from meldingen: what open
     * meldingen of the container still claim is not available ("n stuks staan nog open in
     * Veilingverkopen"), and a slotfactuur is refused while any is open (the Veilingverkopen
     * invoice of those pieces then becomes the slotfactuur by itself).
     */
    private AuctionSettlementPlan planAuctionSettlement(AuctionSettlementRequest request, boolean fromReports, boolean lock) {
        if (request == null || request.lines() == null || request.lines().isEmpty())
            throw new BusinessRuleException("Vul de netto veilingopbrengst per product in");
        if (purchaseOrders == null || !purchaseOrders.isResolvable()) throw new BusinessRuleException("Inkoop is niet beschikbaar");
        SalesOrder source = request.sourceId() == null ? null : get(request.sourceId());
        Long purchaseId = request.purchaseOrderId() != null ? request.purchaseOrderId()
                : source == null ? null : source.linkedPurchaseOrderId();
        if (purchaseId == null) throw new BusinessRuleException("Koppel de afrekening aan een container");
        PurchaseOrder container = lock ? purchaseOrders.get().lockForPartnerSettlement(purchaseId) : purchaseOrders.get().get(purchaseId);
        if (advanceSchedules != null && advanceSchedules.isResolvable()) advanceSchedules.get().requireReadyForSettlement(purchaseId);
        Long customerId = request.customerId() != null ? request.customerId()
                : source != null ? source.customerId() : container.partnerCustomerId();
        if (customerId == null) throw new BusinessRuleException("Kies de partner voor deze afrekening");
        if (container.partnerCustomerId() != null && !container.partnerCustomerId().equals(customerId))
            throw new BusinessRuleException("Deze container is aan een andere partner gekoppeld");
        if (source != null && (!source.isPartnerDeal() || !customerId.equals(source.customerId())
                || !purchaseId.equals(source.linkedPurchaseOrderId())))
            throw new BusinessRuleException("Het voorschotdocument hoort niet bij deze partner en container");
        List<SalesOrder> linked = orders.findAll().stream().filter(order -> purchaseId.equals(order.linkedPurchaseOrderId())).toList();
        if (linked.stream().anyMatch(order -> order.isPartnerAdvance() && PartnerFinancingService.issued(order)
                && !customerId.equals(order.customerId())))
            throw new BusinessRuleException("Er staat een uitgereikt voorschot van een andere partner op deze container; corrigeer eerst de koppeling");
        BigDecimal profitShare = percentage(request.profitSharePct() == null
                ? container.partnerSharePctOrDefault() : request.profitSharePct(), "Ons deel van de winst");
        if (container.partnerCustomerId() != null && profitShare.compareTo(container.partnerSharePctOrDefault()) != 0)
            throw new BusinessRuleException("De winstdeling van de afrekening moet overeenkomen met de partnerafspraak op de inkooporder");
        if (request.costSharePct() != null) percentage(request.costSharePct(), "Eigen aandeel in de kost");
        var availability = partnerSettlementAvailability(purchaseId);
        Map<Long, PartnerSettlementLedger.Line> external = availability.lines().stream()
                .collect(Collectors.toMap(PartnerSettlementLedger.Line::productId, Function.identity()));
        if (availability.lines().stream().anyMatch(line -> line.settledQuantity() > line.totalQuantity()
                || line.remainingCostEur().signum() < 0) || availability.creditedAdvanceEur().compareTo(availability.issuedAdvanceEur()) > 0)
            throw new BusinessRuleException("Eerdere afrekeningen overschrijden de huidige aantallen, kosten of voorschotten; controleer eerst de bestaande afrekeningen");
        List<SalesOrder> previous = linked.stream().filter(order -> order.isInvoice()
                && order.purpose() == SalesPurpose.PARTNER_SETTLEMENT && PartnerFinancingService.live(order)).toList();
        if (previous.stream().anyMatch(order -> order.partnerSharePct() != null && order.partnerSharePct().compareTo(profitShare) != 0))
            throw new BusinessRuleException("Gebruik dezelfde winstdeling als de eerdere deelafrekeningen van deze container");
        /* What open meldingen still claim per product: theirs, never a manual settlement's. */
        Map<Long, Integer> reported = new HashMap<>();
        /* Any open melding part on the container, a buyback waiting for a resale included (net 0 or below). */
        boolean anyReportedOpen = false;
        if (!fromReports && reportBacking() != null) {
            Map<Long, PartnerReportBacking.OpenReported> open = reportBacking().openReported(purchaseId);
            anyReportedOpen = !open.isEmpty();
            open.forEach((productId, part) -> {
                if (part.quantity() > 0) reported.put(productId, part.quantity());
            });
        }
        List<SalesOrderLine> lines = new java.util.ArrayList<>();
        List<PartnerSettlements.Line> snapshotLines = new java.util.ArrayList<>();
        BigDecimal costTotal = BigDecimal.ZERO;
        BigDecimal proceedsTotal = BigDecimal.ZERO;
        BigDecimal fullTotal = BigDecimal.ZERO;
        Set<Long> seen = new HashSet<>();
        StringBuilder detail = new StringBuilder();
        for (AuctionLine input : request.lines()) {
            if (input == null || input.productId() == null || input.quantity() <= 0 || !seen.add(input.productId()))
                throw new BusinessRuleException("Elke veilingregel heeft één uniek product en een positief aantal");
            var basis = external.get(input.productId());
            if (basis == null || basis.remainingQuantity() <= 0 || input.quantity() > basis.remainingQuantity())
                throw new BusinessRuleException("Het veilingaantal overschrijdt de nog af te rekenen containerstukken voor product " + input.productId());
            int open = reported.getOrDefault(input.productId(), 0);
            if (open > 0 && input.quantity() > basis.remainingQuantity() - open)
                throw new BusinessRuleException(basis.productName() + ": " + open + (open == 1 ? " stuk staat" : " stuks staan")
                        + " nog open in Veilingverkopen; bevestig en factureer die via Veilingverkopen");
            if (input.proceedsEur() == null) throw new BusinessRuleException("Vul voor elk product een netto veilingopbrengst in, ook bij nul");
            BigDecimal proceeds = input.proceedsEur();
            if (proceeds.signum() < 0) throw new BusinessRuleException("Netto veilingopbrengst kan niet negatief zijn");
            proceeds = proceeds.setScale(2, java.math.RoundingMode.HALF_UP);
            BigDecimal quantity = BigDecimal.valueOf(input.quantity());
            BigDecimal cost = input.quantity() == basis.remainingQuantity() ? basis.remainingCostEur()
                    : basis.remainingCostEur().multiply(quantity)
                    .divide(BigDecimal.valueOf(basis.remainingQuantity()), 2, java.math.RoundingMode.HALF_UP);
            BigDecimal profit = proceeds.subtract(cost);
            BigDecimal full = cost.add(profit.multiply(profitShare).divide(HUNDRED, 2, java.math.RoundingMode.HALF_UP));
            lines.add(new SalesOrderLine(null, input.productId(), input.quantity(),
                    full.divide(quantity, 4, java.math.RoundingMode.HALF_UP), null, null,
                    cost.divide(quantity, 4, java.math.RoundingMode.HALF_UP)));
            snapshotLines.add(new PartnerSettlements.Line(input.productId(), input.quantity(), proceeds, cost, full, BigDecimal.ZERO));
            costTotal = costTotal.add(cost); proceedsTotal = proceedsTotal.add(proceeds); fullTotal = fullTotal.add(full);
            detail.append(basis.productName()).append(": ").append(input.quantity()).append(" stuks; netto veiling € ")
                    .append(money(proceeds)).append("; externe kost € ").append(money(cost))
                    .append("; resultaat € ").append(money(profit)).append("; onze waarde € ").append(money(full)).append('\n');
        }
        boolean finalSettlement = external.values().stream().filter(row -> row.remainingQuantity() > 0)
                .allMatch(row -> request.lines().stream().anyMatch(line -> row.productId().equals(line.productId())
                        && line.quantity() == row.remainingQuantity()));
        int openTotal = reported.values().stream().mapToInt(Integer::intValue).sum();
        if (Boolean.TRUE.equals(request.finalSettlement()) && openTotal > 0)
            throw new BusinessRuleException("Er " + (openTotal == 1 ? "staat nog 1 stuk" : "staan nog " + openTotal + " stuks")
                    + " open in Veilingverkopen; maak een deelafrekening en factureer de rest via Veilingverkopen (dat wordt de slotfactuur)");
        /* After a slotfactuur nothing on the container can be invoiced, so a buyback still open there would stay open. */
        if (anyReportedOpen && (finalSettlement || Boolean.TRUE.equals(request.finalSettlement())))
            throw new BusinessRuleException("Er staat nog een terugkoop van deze container open in Veilingverkopen; "
                    + "maak een deelafrekening en factureer de rest via Veilingverkopen (dat wordt de slotfactuur)");
        if (Boolean.TRUE.equals(request.finalSettlement()) && !finalSettlement)
            throw new BusinessRuleException("Een slotfactuur rekent alle resterende bruikbare stukken af; kies een deelafrekening voor een kleiner aantal");
        BigDecimal remainingCost = availability.lines().stream().map(PartnerSettlementLedger.Line::remainingCostEur)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal correction = BigDecimal.ZERO.setScale(2);
        BigDecimal advance;
        if (finalSettlement) advance = availability.remainingAdvanceEur();
        else if (remainingCost.signum() > 0) advance = availability.remainingAdvanceEur().multiply(costTotal)
                .divide(remainingCost, 2, java.math.RoundingMode.HALF_UP).min(availability.remainingAdvanceEur());
        else advance = availability.remainingAdvanceEur().multiply(BigDecimal.valueOf(lines.stream().mapToInt(SalesOrderLine::quantity).sum()))
                .divide(BigDecimal.valueOf(availability.lines().stream().mapToInt(PartnerSettlementLedger.Line::remainingQuantity).sum()), 2, java.math.RoundingMode.HALF_UP);
        if (finalSettlement && !previous.isEmpty()) {
            BigDecimal previousRevenue = BigDecimal.ZERO, previousCost = BigDecimal.ZERO, previousProceeds = BigDecimal.ZERO;
            for (var earlier : previous) {
                var snapshot = PartnerSettlementLedger.normalizedSnapshot(earlier, price(earlier),
                        partnerSettlements != null && partnerSettlements.isResolvable() ? partnerSettlements.get().find(earlier.id()) : null);
                previousRevenue = previousRevenue.add(snapshot.revenueEur()); previousCost = previousCost.add(snapshot.costEur());
                previousProceeds = previousProceeds.add(snapshot.lines().stream().map(PartnerSettlements.Line::proceedsEur).reduce(BigDecimal.ZERO, BigDecimal::add));
            }
            BigDecimal allCost = previousCost.add(costTotal);
            BigDecimal allValue = allCost.add(previousProceeds.add(proceedsTotal).subtract(allCost)
                    .multiply(profitShare).divide(HUNDRED, 2, java.math.RoundingMode.HALF_UP));
            BigDecimal adjusted = allValue.subtract(previousRevenue);
            var last = snapshotLines.removeLast();
            snapshotLines.add(new PartnerSettlements.Line(last.productId(), last.quantity(), last.proceedsEur(), last.costEur(),
                    last.revenueEur().add(adjusted.subtract(fullTotal)), BigDecimal.ZERO));
            correction = adjusted.subtract(fullTotal);
            fullTotal = adjusted;
        }
        List<BigDecimal> advanceParts = PartnerSettlementLedger.allocate(advance,
                snapshotLines.stream().map(PartnerSettlements.Line::costEur).toList());
        for (int i = 0; i < snapshotLines.size(); i++) {
            var row = snapshotLines.get(i);
            snapshotLines.set(i, new PartnerSettlements.Line(row.productId(), row.quantity(), row.proceedsEur(), row.costEur(), row.revenueEur(), advanceParts.get(i)));
        }
        List<SalesExtraLine> extras = new java.util.ArrayList<>();
        BigDecimal roundedLines = lines.stream().map(line -> line.unitPriceEur().multiply(BigDecimal.valueOf(line.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, java.math.RoundingMode.HALF_UP);
        if (fullTotal.compareTo(roundedLines) != 0) extras.add(new SalesExtraLine("Afronding slotafrekening", BigDecimal.ONE, fullTotal.subtract(roundedLines)));
        if (advance.signum() > 0) extras.add(new SalesExtraLine("Voorschot verrekend · uitgereikte voorschotfacturen", BigDecimal.ONE, advance.negate()));
        return new AuctionSettlementPlan(container, customerId, profitShare, finalSettlement, List.copyOf(lines),
                List.copyOf(snapshotLines), List.copyOf(extras), costTotal, proceedsTotal, fullTotal, advance,
                detail.toString(), source, correction);
    }

    /**
     * Veilingverkopen from Enrosed's own stock: one concept invoice to the partner, built the way a
     * settlement is (container cost pricing at the given unit prices, freight filled in at 0, pallets,
     * no pallets, the customer's VAT treatment, purpose STANDARD, channel PARTNER, the normal invoice
     * series). The caller computes every figure; lines and extras then stay frozen
     * ({@link #isReportBacked}).
     */
    public record PartnerSalesInvoiceLine(long productId, int quantity, BigDecimal unitPriceEur, BigDecimal unitCostEur) {}

    public record PartnerSalesInvoiceRequest(long customerId, List<PartnerSalesInvoiceLine> lines,
                                             List<SalesExtraLine> extras, String notes, String internalNote) {}

    @Transactional
    public SalesOrder createPartnerSalesInvoice(PartnerSalesInvoiceRequest request) {
        if (request == null || (request.lines().isEmpty() && request.extras().isEmpty()))
            throw new BusinessRuleException("Er valt niets te factureren");
        Customer partner = customers.get(request.customerId());
        if (!partner.partner()) throw new BusinessRuleException("Deze klant is geen partner");
        LocalDate today = LocalDate.now();
        List<SalesOrderLine> lines = request.lines().stream().map(line -> new SalesOrderLine(null, line.productId(),
                line.quantity(), line.unitPriceEur(), null, null, line.unitCostEur())).toList();
        SalesOrder invoice = new SalesOrder(null, null, partner.id(), partner.countryCode(),
                today, BusinessDays.add(today, 30), QuoteStatus.CONCEPT,
                isBlank(partner.incoterm()) ? "DAP" : partner.incoterm(), partner.paymentTerms(), request.notes(),
                MarkupMode.CONTAINER_COST, BigDecimal.ZERO, null, null,
                null, null, null, 0, null, null, null, request.internalNote(),
                DeliveryTermsState.VOLLEDIG, FreightState.AANGEVULD, BigDecimal.ZERO,
                LoadMode.PALLETS, PalletProfile.EURO_120X80, settings.standardMaxHeightCm(),
                FreightPricingStrategy.FIXED, null, null, null,
                DocumentType.FACTUUR, BusinessDays.add(today, 30), null, null, null, lines, List.of())
                .withExtraLines(request.extras()).withSalesChannel("PARTNER")
                .withPurpose(SalesPurpose.STANDARD, null, SalesPaymentPlan.FULL)
                /* A new document: the standard spill with the standard height. */
                .withPalletSpillCm(settings.standardSpillCm());
        validateForSave(invoice);
        SalesOrder created = orders.create(invoice, PalletCountRule.forNew());
        events.add(new QuoteEvent(null, created.id(), QuoteEvent.Type.OPGEMAAKT, Instant.now(), currentActor().displayName(), false,
                "Factuur uit veilingverkopen (eigen voorraad)", null));
        recordActivity(created, "Factuur uit veilingverkopen (eigen voorraad) aangemaakt");
        return created;
    }

    private static final BigDecimal HUNDRED = new BigDecimal("100");

    private static BigDecimal percentage(BigDecimal value, String what) {
        if (value == null || value.signum() < 0 || value.compareTo(HUNDRED) > 0) {
            throw new BusinessRuleException(what + " ligt tussen 0 en 100 procent");
        }
        return value;
    }

    /** Ties a document to the container a partner co-finances, or cuts that tie with a null container. */
    public record PartnerDealRequest(Long purchaseOrderId, BigDecimal sharePct, String reference,
                                     SalesPurpose purpose, SalesPaymentPlan paymentPlan) {
        public PartnerDealRequest(Long purchaseOrderId, BigDecimal sharePct, String reference) {
            this(purchaseOrderId, sharePct, reference, null, null);
        }
    }

    /**
     * Links a quote or invoice to a partner container after the fact, so a
     * container we first paid ourselves can still be split with the partner
     * who takes it over, and the analyses can tell our money from theirs.
     */
    @Transactional
    public SalesOrder setPartnerDeal(long id, PartnerDealRequest request) {
        boolean linking = request != null && request.purchaseOrderId() != null;
        /* Before the lock: the purchasing screens present no order revision, and this refusal must reach them as it is. */
        if (linking && webOrders() != null) webOrders().requireNoPartnerDeal(get(id));
        lockDocumentForMutation(id);
        SalesOrder order = get(id);
        if (linking && webOrders() != null) webOrders().requireNoPartnerDeal(order);
        if (order.isCreditNote()) throw new BusinessRuleException("De partnerkoppeling van een creditnota volgt de factuur");
        if (order.goodsShippedAt() != null && order.status() == QuoteStatus.CONCEPT)
            throw new BusinessRuleException("De container van een verzonden bestelling ligt vast.");
        if (advanceBilling() != null && (advanceBilling().hasBilling(order) || advanceBilling().hasLiveAdvances(order)))
            throw new BusinessRuleException("Een offerte met voorschotfacturen en haar voorschot- en slotfacturen worden geen partnerdocument");
        if (splitOrders != null && splitOrders.isResolvable() && splitOrders.get().fulfillment(order) != null)
            throw new BusinessRuleException("Een gesplitste verkoopbestelling kan niet naar partnerfinanciering worden omgezet");
        if (hasAdvanceAgreement(order))
            throw new BusinessRuleException("De klant, inkooporder en betalingsafspraken van deze offerte staan vast; maak een nieuwe offerte vanuit de inkooporder voor een gewijzigde afspraak");
        Long purchaseOrderId = request == null ? null : request.purchaseOrderId();
        BigDecimal share = null;
        if (purchaseOrderId != null) {
            share = request.sharePct() != null ? request.sharePct()
                    : order.partnerSharePct() != null ? order.partnerSharePct() : new BigDecimal("50");
            if (share.signum() < 0 || share.compareTo(new BigDecimal("100")) > 0) {
                throw new BusinessRuleException("De winstdeling ligt tussen 0 en 100 procent");
            }
        }
        SalesPurpose purpose = request != null && request.purpose() != null ? request.purpose()
                : purchaseOrderId == null ? SalesPurpose.STANDARD : SalesPurpose.PARTNER_ADVANCE;
        if (!order.isInvoice() && purpose != SalesPurpose.STANDARD)
            throw new BusinessRuleException("Partnervoorschotten zijn conceptfacturen; maak de facturen vanuit het termijnplan van de inkooporder");
        if (purpose == SalesPurpose.PARTNER_SETTLEMENT) throw new BusinessRuleException("Maak de slotfactuur via de veilingafrekening");
        if (hasSettlementSnapshot(order))
            throw new BusinessRuleException("De partner en container van deze slotafrekening zijn vastgelegd; maak het concept opnieuw voor een correctie");
        if (isReportBacked(order)) throw new BusinessRuleException(REPORT_BACKED_FROZEN);
        if (purpose != SalesPurpose.STANDARD && purchaseOrderId == null)
            throw new BusinessRuleException("Koppel een partnervoorschot aan een inkooporder");
        if (hasAdvanceContents(order)
                && (purpose != order.purpose() || !Objects.equals(purchaseOrderId, order.linkedPurchaseOrderId())))
            throw new BusinessRuleException("De containerinhoud van deze voorschotfactuur is vastgelegd; maak een nieuw concept vanuit de juiste inkooporder");
        if (order.status() != QuoteStatus.CONCEPT && (purpose != order.purpose()
                || !Objects.equals(purchaseOrderId, order.linkedPurchaseOrderId())
                || !samePercentage(purpose == SalesPurpose.STANDARD ? null : share, order.partnerSharePct())))
            throw new BusinessRuleException("Het documenttype, de container en de winstdeling kunnen alleen op een concept worden gewijzigd");
        if (purchaseOrderId != null && purchaseOrders != null && purchaseOrders.isResolvable()) {
            PurchaseOrder container = purchaseOrders.get().lockForPartnerSettlement(purchaseOrderId);
            if (purpose != SalesPurpose.STANDARD && container.partnerCustomerId() != null
                    && !Objects.equals(container.partnerCustomerId(), order.customerId()))
                throw new BusinessRuleException("Deze container is aan een andere partner gekoppeld");
        }
        SalesOrder changed = order.withPartnerDeal(purchaseOrderId, share).withPurpose(purpose, purchaseOrderId,
                request != null && request.paymentPlan() != null ? request.paymentPlan() : order.paymentPlan());
        if (purchaseOrderId != null && purpose != SalesPurpose.STANDARD)
            adoptPartnerContainer(purchaseOrderId, order.customerId(), partnerCostPctOf(order.customerId()), share);
        if (changed.status() == QuoteStatus.CONCEPT) validatePartnerAdvanceReservation(changed, null);
        SalesOrder saved = orders.save(changed);
        captureAdvanceContents(saved);
        String reference = request != null && !isBlank(request.reference())
                ? request.reference().strip() : "inkooporder " + linkedContainerReference(purchaseOrderId);
        String summary = purchaseOrderId == null
                ? "Losgekoppeld van de partnercontainer"
                : "Gekoppeld aan partnercontainer " + reference + " · "
                        + shareText(share) + " % winstdeling";
        events.add(new QuoteEvent(null, id, QuoteEvent.Type.PARTNER_GEKOPPELD,
                java.time.Instant.now(), currentActor().displayName(), false, summary, null));
        recordActivity(ActivityLogService.ACTION_UPDATED, saved, summary);
        Long containerId = purchaseOrderId != null ? purchaseOrderId : order.partnerPurchaseOrderId();
        recordPurchaseActivity(containerId, request != null && !isBlank(request.reference()) ? request.reference().strip() : null,
                purchaseOrderId == null
                        ? saved.numberOrConcept() + " losgekoppeld als partnerdocument"
                        : saved.numberOrConcept() + " gekoppeld als partnerdocument · " + shareText(share) + " % winstdeling");
        return saved;
    }

    private static String money(BigDecimal amount) {
        return String.format(java.util.Locale.forLanguageTag("nl-BE"), "%,.2f", DocumentFormat.cents(amount));
    }

    /**
     * The goods physically leave: every line is written out of the stock
     * book, once. Nothing calls this automatically - the app asks for an
     * explicit confirmation first, because an unbooked shipment is easy to
     * fix and a double booking is not.
     */
    @Transactional
    public SalesOrder shipGoods(long id) {
        lockDocumentForMutation(id);
        if (get(id).isCreditNote()) throw new BusinessRuleException("Een creditnota verzendt geen goederen; boek een retour");
        if (splitOrders != null && splitOrders.isResolvable()) splitOrders.get().requireShippable(get(id));
        SalesOrder invoice = requireInvoice(get(id));
        if (invoice.isPartnerAdvance()) throw new BusinessRuleException("Een voorschotfactuur boekt geen voorraad af; gebruik de slotfactuur voor de levering");
        if (invoice.status() != QuoteStatus.VERZONDEN && invoice.status() != QuoteStatus.UITGEREIKT && invoice.status() != QuoteStatus.BETAALD) {
            throw new BusinessRuleException("Verstuur eerst de factuur; daarna kan de bestelling afgepunt worden");
        }
        /* Made from partner meldingen: their own stock lines already took the pieces out. */
        Map<Long, Integer> reportBooked = reportBookedQuantities(invoice);
        if (reportBooked != null && fullyBooked(invoice, reportBooked))
            throw new BusinessRuleException("De voorraad van deze factuur is al afgeboekt via veilingverkopen");
        if (invoice.goodsShippedAt() != null) {
            throw new BusinessRuleException("De voorraad van deze bestelling is al afgepunt");
        }
        if (invoice.lines().isEmpty()) {
            throw new BusinessRuleException("Deze factuur heeft geen productregels om af te punten");
        }
        Instant shippedAt = Instant.now();
        boolean historicalShipment = false;
        boolean entirelyHistorical = false;
        Map<Long, Integer> quantitiesToBook = shippedQuantities(invoice);
        /* A partly report-backed document (its lines are frozen, so only defensively) books only the rest. */
        if (reportBooked != null) reportBooked.forEach((productId, booked) ->
                quantitiesToBook.computeIfPresent(productId, (key, quantity) -> Math.max(0, quantity - booked)));
        if (invoice.purpose() == SalesPurpose.PARTNER_SETTLEMENT) {
            if (purchaseOrders != null && purchaseOrders.isResolvable())
                purchaseOrders.get().lockForPartnerSettlement(invoice.linkedPurchaseOrderId());
            List<SalesOrder> shippedAdvances = orders.findAll().stream().filter(order -> order.isPartnerAdvance()
                    && order.goodsShippedAt() != null
                    && Objects.equals(invoice.linkedPurchaseOrderId(), order.linkedPurchaseOrderId())).toList();
            if (!shippedAdvances.isEmpty()) {
                Map<Long, Integer> previouslyShipped = shippedAdvances.stream().flatMap(order -> order.lines().stream())
                        .filter(line -> line.quantity() > 0).collect(Collectors.toMap(SalesOrderLine::productId,
                                SalesOrderLine::quantity, Integer::sum));
                Map<Long, Integer> containerQuantities = purchaseOrders != null && purchaseOrders.isResolvable()
                        ? purchaseOrders.get().reconciliation(invoice.linkedPurchaseOrderId()).lines().stream().collect(Collectors.toMap(
                            be.enrosed.sourcing.domain.PurchaseReconciliation.Line::productId,
                            be.enrosed.sourcing.domain.PurchaseReconciliation.Line::unitCostQuantity))
                        : Map.copyOf(quantitiesToBook);
                if (previouslyShipped.entrySet().stream().anyMatch(entry -> entry.getValue() > containerQuantities.getOrDefault(entry.getKey(), 0)))
                    throw new BusinessRuleException("Op deze container is al voorraad afgepunt via historische voorschotfacturen, met andere aantallen; controleer eerst de voorraadboeking");
                List<SalesOrder> shippedSettlements = orders.findAll().stream().filter(order -> !Objects.equals(order.id(), invoice.id())
                        && order.purpose() == SalesPurpose.PARTNER_SETTLEMENT && order.goodsShippedAt() != null
                        && Objects.equals(order.linkedPurchaseOrderId(), invoice.linkedPurchaseOrderId())).toList();
                /* A settlement made from meldingen never absorbed historical pieces: its own went out through the meldingen. */
                Set<Long> reportBackedSettlements = reportBacking() == null ? Set.of()
                        : reportBacking().reportBacked(shippedSettlements.stream().map(SalesOrder::id).toList());
                Map<Long, Integer> settledShipments = shippedSettlements.stream()
                        .filter(order -> !reportBackedSettlements.contains(order.id()))
                        .flatMap(order -> order.lines().stream()).filter(line -> line.quantity() > 0)
                        .collect(Collectors.toMap(SalesOrderLine::productId, SalesOrderLine::quantity, Integer::sum));
                for (var entry : quantitiesToBook.entrySet()) {
                    int historicRemaining = Math.max(0, previouslyShipped.getOrDefault(entry.getKey(), 0) - settledShipments.getOrDefault(entry.getKey(), 0));
                    int reused = Math.min(entry.getValue(), historicRemaining);
                    if (reused > 0) historicalShipment = true;
                    entry.setValue(entry.getValue() - reused);
                }
                entirelyHistorical = quantitiesToBook.values().stream().allMatch(quantity -> quantity == 0);
                if (entirelyHistorical) shippedAt = shippedAdvances.stream().map(SalesOrder::goodsShippedAt).max(Instant::compareTo).orElseThrow();
            }
        }
        boolean batchesOn = stockBatches != null && stockBatches.isResolvable() && stock != null && stock.isResolvable()
                && stockBatches.get().active();
        /* A partner settlement takes its partner batch first, a container sale its container's batch. */
        Long pin = invoice.purpose() == SalesPurpose.PARTNER_SETTLEMENT ? invoice.linkedPurchaseOrderId()
                : invoice.sourcePurchaseOrderId();
        if (batchesOn && purchaseOrders != null && purchaseOrders.isResolvable()) {
            List<Long> leaving = quantitiesToBook.entrySet().stream().filter(entry -> entry.getValue() > 0)
                    .map(Map.Entry::getKey).toList();
            if (!leaving.isEmpty()) purchaseOrders.get().refreshCalculatedBatches(leaving);
        }
        for (var entry : quantitiesToBook.entrySet()) if (entry.getValue() > 0)
            products.sellStock(entry.getKey(), entry.getValue(), invoice.number(),
                    be.enrosed.catalog.domain.StockBatchContext.sale(invoice.id(), pin));
        ActorRef actor = currentActor();
        SalesOrder shipped = orders.save(withGoodsShipped(invoice, shippedAt));
        if (batchesOn && stockCostEligible(invoice)) {
            stampStockCosts(invoice);
            /* Re-read: the managed lines carry the stamp, so the answer shows the stock cost and margin at once. */
            shipped = get(id);
        }
        String summary = entirelyHistorical ? "Levering overgenomen uit historische voorschotfacturen; voorraad was al afgepunt"
                : historicalShipment ? "Historische voorraadboeking verrekend; resterende stukken afgepunt" : "Bestelling verzonden - voorraad afgepunt";
        events.add(new QuoteEvent(null, id, QuoteEvent.Type.BESTELLING_VERZONDEN,
                java.time.Instant.now(), actor.displayName(), false,
                summary, null));
        recordActivity(SALES_ACTION_SHIPPED, shipped, historicalShipment ? summary : "Bestelling verzonden en voorraad afgepunt");
        return shipped;
    }

    /** Only a regular invoice takes its margin from the batches; partner deals and container-cost documents keep theirs. */
    private static boolean stockCostEligible(SalesOrder invoice) {
        return invoice.purpose() == SalesPurpose.STANDARD && !invoice.isPartnerDeal()
                && invoice.markupMode() != MarkupMode.CONTAINER_COST;
    }

    /**
     * Writes on each product's lines what the pieces that just left cost, per sales unit: the batch takes of this
     * shipment, pieces without a batch or a cost at the line's expected cost. A container sale counts without the
     * Enrosed kost (as its quote does).
     */
    private void stampStockCosts(SalesOrder invoice) {
        Map<Long, be.enrosed.catalog.domain.StockBatchSaleCost> taken = stockBatches.get().saleCost(invoice.id());
        boolean exclEnrosed = invoice.sourcePurchaseOrderId() != null && invoice.partnerPurchaseOrderId() == null;
        for (var entry : taken.entrySet()) {
            long productId = entry.getKey();
            be.enrosed.catalog.domain.StockBatchSaleCost cost = entry.getValue();
            if (cost.pieces() <= 0) continue;
            int factor = Math.max(1, stock.get().unitPieces(productId));
            BigDecimal expected = invoice.lines().stream()
                    .filter(line -> !line.isUnavailable() && Objects.equals(line.productId(), productId))
                    .findFirst().filter(SalesOrderLine::hasUnitCost).map(SalesOrderLine::unitCostEur).orElse(null);
            if (expected == null) expected = Money.nz(products.get(productId).landedCostEur());
            BigDecimal value = Money.nz(exclEnrosed ? cost.valueExclEnrosedEur() : cost.valueEur())
                    .add(expected.multiply(BigDecimal.valueOf(cost.piecesWithoutCost()))
                            .divide(BigDecimal.valueOf(factor), 10, java.math.RoundingMode.HALF_UP));
            BigDecimal perUnit = value.multiply(BigDecimal.valueOf(factor))
                    .divide(BigDecimal.valueOf(cost.pieces()), 4, java.math.RoundingMode.HALF_UP);
            orders.setLineStockCost(invoice.id(), productId, perUnit);
        }
    }

    private static SalesOrder withGoodsShipped(SalesOrder order, java.time.Instant at) {
        return new SalesOrder(order.id(), order.number(), order.customerId(), order.countryCode(),
                order.orderDate(), order.validUntil(), order.status(), order.incoterm(),
                order.paymentTerms(), order.notes(), order.markupMode(), order.orderMarkupPct(),
                order.extraDiscountPct(), order.extraDiscountLabel(), order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(), order.decidedAt(),
                order.signedByName(), order.customerMessage(), order.internalNotes(),
                order.deliveryTerms(), order.freight(), order.manualFreightEur(),
                order.loadMode(), order.palletProfile(), order.maxPalletHeightCm(),
                order.freightPricingStrategy(), order.freightRatePerCbmEur(),
                order.freightCarrierId(), order.freightCarrierExtraEur(),
                order.docType(), order.invoiceDueDate(), order.paidAt(), order.sourceQuoteId(),
                at, order.lines(), order.pallets()).carrying(order);
    }

    /** Records an issued invoice without claiming that a customer message was sent. */
    @Transactional
    public SalesOrder issueInvoice(long id) {
        return issueInvoice(id, false);
    }

    /**
     * The same; {@code belowMinimumAccepted}: staff answered "Toch versturen" to an invoice under the
     * country's minimum order. The history then says it left under the minimum, with what it missed.
     */
    @Transactional
    public SalesOrder issueInvoice(long id, boolean belowMinimumAccepted) {
        lockDocumentForMutation(id);
        SalesOrder invoice = requireClaimDocument(get(id));
        if (invoice.status() == QuoteStatus.UITGEREIKT || invoice.status() == QuoteStatus.BETAALD) return invoice;
        if (invoice.status() != QuoteStatus.CONCEPT)
            throw new BusinessRuleException(invoice.isCreditNote() ? "Alleen een conceptcreditnota kan uitgereikt worden"
                    : "Alleen een conceptfactuur kan uitgereikt worden");
        if (invoice.isCreditNote()) {
            requireCreditNoteIssuable(invoice);
        } else {
            requireAdvanceBeforeSettlement(invoice);
            validatePartnerAdvanceReservation(invoice, null);
            requireWebOrderIssuable(invoice);
        }
        validateInvoiceForSend(invoice, belowMinimumAccepted);
        String belowMinimum = belowMinimumNote(invoice, belowMinimumAccepted);
        /* It leaves concept here: now, and only now, it takes its number. */
        invoice = numberOnLeave(invoice);
        PricedOrder leftWith = price(invoice);
        SalesOrder saved = orders.save(withStatus(invoice, QuoteStatus.UITGEREIKT, null, null));
        pinVat(saved, leftWith);
        String label = (invoice.isCreditNote() ? "Creditnota uitgereikt zonder verzending" : "Factuur uitgereikt zonder verzending") + belowMinimum;
        events.add(new QuoteEvent(null, id, QuoteEvent.Type.UITGEREIKT, Instant.now(),
                currentActor().displayName(), false, label, null));
        recordActivity(ActivityLogService.ACTION_UPDATED, saved, label);
        if (saved.isCreditNote()) recordCreditedEvent(saved, "Creditnota " + saved.numberOrConcept() + " uitgereikt · € "
                + money(price(saved).totals().totalInclVat()) + " incl. btw");
        else if (advanceBilling() != null) saved = advanceBilling().afterIssue(saved);
        return shipFromReports(saved);
    }

    /** Invoices skip the portal: sending is a bookkeeping fact, not a mail flow. */
    @Transactional
    public SalesOrder markInvoiceSent(long id) {
        return markInvoiceSent(id, false);
    }

    /** The same; {@code belowMinimumAccepted} as with {@link #issueInvoice(long, boolean)}. */
    @Transactional
    public SalesOrder markInvoiceSent(long id, boolean belowMinimumAccepted) {
        lockDocumentForMutation(id);
        SalesOrder invoice = requireClaimDocument(get(id));
        if ((invoice.status() == QuoteStatus.VERZONDEN || invoice.status() == QuoteStatus.BETAALD)
                && invoice.sentAt() != null) return invoice;
        validateInvoiceDispatch(invoice, belowMinimumAccepted);
        String belowMinimum = belowMinimumNote(invoice, belowMinimumAccepted);
        boolean fromConcept = invoice.status() == QuoteStatus.CONCEPT;
        /* Leaving concept: the number comes now (the mail flow numbered it already, before rendering). */
        if (fromConcept) invoice = numberOnLeave(invoice);
        SalesOrder sent = withStatus(invoice, invoice.status() == QuoteStatus.BETAALD ? QuoteStatus.BETAALD : QuoteStatus.VERZONDEN,
                java.time.Instant.now(), invoice.paidAt());
        PricedOrder leftWith = fromConcept ? price(invoice) : null;
        SalesOrder saved = orders.save(sent);
        if (fromConcept) pinVat(saved, leftWith);
        ActorRef actor = currentActor();
        /* A credit note that leaves straight from concept is issued by that act: its own
           history and the invoice's say so, as they do when it is issued without mail. */
        if (fromConcept && saved.isCreditNote()) {
            events.add(new QuoteEvent(null, id, QuoteEvent.Type.UITGEREIKT, java.time.Instant.now(), actor.displayName(), false,
                    "Creditnota uitgereikt", null));
            recordCreditedEvent(saved, "Creditnota " + saved.numberOrConcept() + " uitgereikt · € "
                    + money(price(saved).totals().totalInclVat()) + " incl. btw");
        }
        String label = (invoice.isCreditNote() ? "Creditnota gemarkeerd als verstuurd" : "Factuur verstuurd") + belowMinimum;
        events.add(new QuoteEvent(null, id, QuoteEvent.Type.VERSTUURD,
                java.time.Instant.now(), actor.displayName(), false,
                label, null));
        if (fromConcept && !saved.isCreditNote() && advanceBilling() != null) saved = advanceBilling().afterIssue(saved);
        recordActivity(SALES_ACTION_SENT, saved, label);
        saved = shipFromReports(saved);
        fireActivityPush(SalesActivityPushNotifier.Ready.staffInvoiceSent(
                saved.id(), saved.number(), actor));
        return saved;
    }

    @Transactional
    public SalesOrder markInvoicePaid(long id) {
        if (incomingPayments != null && incomingPayments.isResolvable()) return incomingPayments.get().markPaid(id);
        SalesOrder invoice = requireInvoice(get(id));
        if (invoice.status() == QuoteStatus.BETAALD) return invoice;
        if (invoice.status() == QuoteStatus.CONCEPT) {
            throw new BusinessRuleException("Verstuur de factuur voor je ze betaald meldt");
        }
        SalesOrder paid = withStatus(invoice, QuoteStatus.BETAALD,
                invoice.sentAt(), java.time.Instant.now());
        SalesOrder saved = orders.save(paid);
        ActorRef actor = currentActor();
        events.add(new QuoteEvent(null, id, QuoteEvent.Type.BETAALD,
                java.time.Instant.now(), actor.displayName(), false, "Factuur betaald", null));
        recordActivity(SALES_ACTION_PAID, saved, "Factuur als betaald gemarkeerd");
        return saved;
    }

    /**
     * A quote may leave with open ends - freight to be determined, delivery
     * in consultation. An invoice may not: it is a payment claim, and every
     * open end becomes a discussion about the amount. This is the line
     * between the two document sorts.
     */
    public void validateInvoiceForSend(SalesOrder invoice) {
        validateInvoiceForSend(invoice, false);
    }

    /**
     * The same; {@code belowMinimumAccepted}: staff answered "Toch versturen", so a concept under the
     * country's minimum order may leave. Without it that concept is refused with
     * {@link MinimumOrderNotMetException}, which the screen turns into the question.
     */
    public void validateInvoiceForSend(SalesOrder invoice, boolean belowMinimumAccepted) {
        requireActiveProductsWhenExcluded(invoice);
        if (invoice.purpose() == SalesPurpose.STANDARD && invoice.lines().stream().anyMatch(line -> !line.isUnavailable() && line.quantity() <= 0))
            throw new BusinessRuleException("Vul een positief productaantal in of markeer het product uitdrukkelijk als tijdelijk niet bestelbaar");
        /* A settlement invoice carries only its own line; that is a full document too. */
        if (invoice.lines().isEmpty() && invoice.extraLines().isEmpty()) {
            throw new BusinessRuleException(invoice.isCreditNote() ? "Een creditnota zonder regels kan niet uitgereikt worden"
                    : "Een factuur zonder regels kan niet verstuurd worden");
        }
        if (invoice.customerId() == null) {
            throw new BusinessRuleException("Koppel eerst een klant aan de factuur");
        }
        boolean service = isServiceDocument(invoice);
        /* A service ships nothing: a freight state left on 'later bepalen' prices nothing and blocks nothing. */
        if (invoice.freight() == FreightState.TE_BEPALEN && !service) {
            throw new BusinessRuleException(
                    "De vracht staat nog op 'later bepalen' - een factuur moet volledig geprijsd zijn");
        }
        /* Freight by hand on a Deense kar (Emre, 2026-11-25): an invoice never leaves on an empty fixed amount. */
        if (!invoice.isCreditNote() && !service && invoice.palletProfile() != null && invoice.palletProfile().isKar()
                && invoice.freightPricingStrategy() == FreightPricingStrategy.FIXED && invoice.manualFreightEur() == null) {
            throw new BusinessRuleException("Vul het vaste vrachtbedrag in");
        }
        if (invoice.invoiceDueDate() == null) {
            throw new BusinessRuleException("Vul de vervaldatum van de factuur in");
        }
        if (invoice.isCreditNote()) {
            /* The original must still stand, and every live credit note together may not exceed it. */
            SalesOrder original = creditedOriginal(invoice);
            if (!PartnerFinancingService.live(original))
                throw new BusinessRuleException("Factuur " + original.numberOrConcept() + " is intussen niet meer actief");
            requireWithinCreditCap(original, invoice);
        }
        if (!invoice.isCreditNote() && advanceBilling() != null) advanceBilling().requireIssuable(invoice);
        Customer customer = customers.get(invoice.customerId());
        /* An invoice without the customer's address is not valid; the sentence names what is missing. */
        String addressRefusal = CustomerInvoiceData.refusal(customer, invoice.isCreditNote(),
                invoice.status() == QuoteStatus.UITGEREIKT || invoice.status() == QuoteStatus.BETAALD);
        if (addressRefusal != null) throw new BusinessRuleException(addressRefusal);
        Country country = countries.find(invoice.countryCode());
        boolean intraEu = country != null && country.euMember()
                && !"BE".equalsIgnoreCase(invoice.countryCode());
        /* A service for an EU customer without VAT number is taxed at the Belgian rate: nothing is shifted. */
        if (intraEu && isBlank(customer.vatNumber()) && !service) {
            throw new BusinessRuleException("Vul het BTW-nummer van " + customer.company()
                    + " in - zonder geldig BTW-nummer kan de BTW niet verlegd worden");
        }
        if (invoiceDeclarations != null && invoiceDeclarations.isResolvable())
            invoiceDeclarations.get().validateForIssue(invoice, customer);
        /* Last, so every hard refusal comes first: the minimum is the one rule staff may overrule, once, when
           the concept leaves. An issued invoice is a fixed claim and is mailed as it stands. */
        PricedOrder.Validation missed = invoice.status() == QuoteStatus.CONCEPT ? missedMinimum(invoice) : null;
        if (missed != null && !belowMinimumAccepted)
            throw new MinimumOrderNotMetException(missed.minOrderValue(), missed.shortfall());
    }

    /** What the invoice misses of the country's minimum order; null when it meets it or is not held to it. */
    private PricedOrder.Validation missedMinimum(SalesOrder invoice) {
        /* An advance invoice claims part of a quote that met the minimum itself; Veilingverkopen bill what the partner sold. */
        if (invoice.isPartnerDeal() || invoice.isCreditNote() || (advanceBilling() != null && advanceBilling().isAdvance(invoice))
                || isReportBacked(invoice)) return null;
        PricedOrder priced = price(invoice);
        return priced == null || priced.validation().meetsMinimum() ? null : priced.validation();
    }

    /** The history's " · onder de minimumorder, € 250,00 tekort" for a concept that leaves under it on staff's word. */
    private String belowMinimumNote(SalesOrder invoice, boolean belowMinimumAccepted) {
        if (!belowMinimumAccepted || invoice.status() != QuoteStatus.CONCEPT) return "";
        PricedOrder.Validation missed = missedMinimum(invoice);
        return missed == null ? "" : " · onder de minimumorder, € " + money(missed.shortfall()) + " tekort";
    }

    /** Called before an email leaves as well as before a manual sent marker. */
    public void validateInvoiceDispatch(SalesOrder invoice) {
        validateInvoiceDispatch(invoice, false);
    }

    /** The same; {@code belowMinimumAccepted} as with {@link #validateInvoiceForSend(SalesOrder, boolean)}. */
    public void validateInvoiceDispatch(SalesOrder invoice, boolean belowMinimumAccepted) {
        if (invoice.status() != QuoteStatus.CONCEPT && invoice.status() != QuoteStatus.UITGEREIKT
                && invoice.status() != QuoteStatus.BETAALD)
            throw new BusinessRuleException("Alleen een actieve conceptfactuur of uitgereikte factuur kan verstuurd worden");
        if (invoice.status() == QuoteStatus.CONCEPT) {
            if (invoice.isCreditNote()) requireCreditNoteIssuable(invoice);
            else {
                requireAdvanceBeforeSettlement(invoice);
                validatePartnerAdvanceReservation(invoice, null);
                requireWebOrderIssuable(invoice);
            }
        }
        validateInvoiceForSend(invoice, belowMinimumAccepted);
    }

    /**
     * A draft invoice made from a website order is compared once more when it
     * stops being a draft: it leaves as what the customer ordered or approved.
     * A slotfactuur compares with its advance deductions added back.
     */
    private void requireWebOrderIssuable(SalesOrder invoice) {
        if (webOrders() == null) return;
        /*
         * A part of a split delivery carries its share only, and the later part has no source quote: the split
         * needed the customer's approval and kept the approved total, so a part is compared with how it was split.
         */
        if (isSplitPart(invoice)) {
            splitOrders.get().requireWebOrderPartIssuable(invoice);
            return;
        }
        if (invoice.sourceQuoteId() == null || webOrders().find(invoice.sourceQuoteId()).isEmpty()) return;
        SalesOrder sourceQuote = orders.findById(invoice.sourceQuoteId()).orElse(null);
        var presentation = advanceBilling() == null ? null : advanceBilling().presentation(invoice);
        BigDecimal deducted = presentation == null || presentation.deductions() == null ? BigDecimal.ZERO
                : presentation.deductions().stream().map(SalesAdvanceBillingService.AdvanceDeduction::exclEur)
                        .filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
        webOrders().requireIssuable(invoice, price(invoice), sourceQuote, deducted);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static boolean samePercentage(BigDecimal left, BigDecimal right) {
        return left == null ? right == null : right != null && left.compareTo(right) == 0;
    }

    private boolean hasSettlementSnapshot(SalesOrder order) {
        return order.id() != null && partnerSettlements != null && partnerSettlements.isResolvable()
                && partnerSettlements.get().find(order.id()) != null;
    }

    public boolean hasAdvanceAgreement(SalesOrder order) {
        return order != null && order.id() != null && advanceQuotes != null && advanceQuotes.isResolvable()
                && advanceQuotes.get().find(order.id()) != null;
    }

    /** The settlement has already fixed the advance credit; later issuance would collect it twice. */
    private void requireAdvanceBeforeSettlement(SalesOrder invoice) {
        if (!invoice.isPartnerAdvance()) return;
        Long purchaseId = invoice.linkedPurchaseOrderId();
        if (purchaseOrders != null && purchaseOrders.isResolvable())
            purchaseOrders.get().lockForPartnerSettlement(purchaseId);
        SalesOrder settlement = orders.findAll().stream().filter(order -> order.isInvoice()
                && order.purpose() == SalesPurpose.PARTNER_SETTLEMENT
                && Objects.equals(purchaseId, order.linkedPurchaseOrderId())
                && PartnerFinancingService.live(order)).findFirst().orElse(null);
        if (settlement != null)
            throw new BusinessRuleException("Afrekening " + settlement.numberOrConcept()
                    + " heeft de voorschotten al verrekend; nieuwe voorschotfacturen zijn niet meer mogelijk");
    }

    private static SalesOrder requireInvoice(SalesOrder order) {
        if (!order.isInvoice()) {
            throw new BusinessRuleException("Dit document is geen factuur");
        }
        return order;
    }

    /** An invoice or a credit note: the flows that issue and dispatch money documents. */
    private static SalesOrder requireClaimDocument(SalesOrder order) {
        if (!order.isClaimDocument()) {
            throw new BusinessRuleException("Dit document is geen factuur");
        }
        return order;
    }

    private static SalesOrder withStatus(SalesOrder order, QuoteStatus status,
                                         java.time.Instant sentAt, java.time.Instant paidAt) {
        return new SalesOrder(order.id(), order.number(), order.customerId(),
                order.countryCode(), order.orderDate(), order.validUntil(), status,
                order.incoterm(), order.paymentTerms(), order.notes(), order.markupMode(),
                order.orderMarkupPct(), order.extraDiscountPct(), order.extraDiscountLabel(),
                order.portalToken(), sentAt, order.viewedAt(), order.viewCount(),
                order.decidedAt(), order.signedByName(), order.customerMessage(),
                order.internalNotes(), order.deliveryTerms(), order.freight(),
                order.manualFreightEur(), order.loadMode(), order.palletProfile(),
                order.maxPalletHeightCm(), order.freightPricingStrategy(),
                order.freightRatePerCbmEur(), order.freightCarrierId(),
                order.freightCarrierExtraEur(), order.docType(),
                order.invoiceDueDate(), paidAt, order.sourceQuoteId(),
                order.goodsShippedAt(),
                order.lines(), order.pallets()).carrying(order);
    }

    /**
     * A staff save from the editor. {@code heightPicked}: the screen says the pallet height it sends
     * was changed there (heightAsked).
     */
    @Transactional
    public SalesOrder update(long id, SalesOrder changes, boolean heightPicked, String shipmentConfirmation) {
        return update(id, changes, false, true, heightPicked, shipmentConfirmation);
    }

    /**
     * The website's own intake of a new request: saved as a staff save is, but its lines keep the
     * prices and sources the website gave them (public prices, or the logged-in customer's own), so
     * nothing is pinned here. Staff saves of that request pin as on any quote.
     */
    @Transactional
    public SalesOrder updateWebsiteRequest(long id, SalesOrder changes) {
        return update(id, changes, false, false, true, null);
    }

    /**
     * The customer replaces their own website order. The caller holds the
     * idempotency transaction and has checked, after these locks, that the
     * order is still theirs to change; the staff gate never runs here, and
     * the customer's remark is replaced instead of guarded.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public SalesOrder updateByCustomer(long id, SalesOrder changes) {
        return update(id, changes, true, false, true, null);
    }

    /** {@code heightPicked}: the height in the changes is a choice; the website's paths pass the stored one themselves. */
    private SalesOrder update(long id, SalesOrder changes, boolean byCustomer, boolean settlesPrices,
                              boolean heightPicked, String shipmentConfirmation) {
        if (changes == null) throw new BusinessRuleException("Geen offertegegevens meegestuurd");
        if (byCustomer) lockDocumentForCustomer(id);
        else lockDocumentForMutation(id);
        SalesOrder beforeEdit = get(id);
        if (beforeEdit.goodsShippedAt() != null) {
            SalesLifecycle.requireEditable(beforeEdit);
            requireCorrectableShipment(beforeEdit);
            // A product removed and added back in the same edit keeps its original batch cost.
            // A replacement product never inherits the old line's cost or order step.
            Map<Long, Long> storedIds = beforeEdit.lines().stream()
                    .collect(Collectors.toMap(SalesOrderLine::productId, SalesOrderLine::id));
            changes = changes.withLinesAndPallets(changes.lines().stream().map(line -> line == null ? null
                    : line.withId(storedIds.get(line.productId()))).toList(), changes.pallets());
        }
        /* What the omdozen go on after this save: the client's pick, else what the document has. */
        PalletProfile palletProfile = palletProfileAfter(beforeEdit, changes.palletProfileOrNull());
        /* No height from the client (a website change, a screen that did not change it) keeps the document's
           own: the height a document was made with only changes when someone picks another. A move between
           a pallet and the Deense kar takes the standard of the one it moves to instead (unaskedHeight). */
        if (heightAsked(changes.maxPalletHeightCm(), beforeEdit.maxPalletHeightCm(), heightPicked) == null)
            changes = changes.withMaxPalletHeightCm(unaskedHeight(beforeEdit, palletProfile));
        /* No spill from the client (the website, a customer's change, an editor that did not change it)
           keeps the document's own, none staying none; a number, 0 included, sets it (spillAfter). A
           screen from before the spill sends none only until it has had an answer from this server:
           after that its full save echoes the number it got (the whole order goes back), so a spill
           changed in another window meanwhile is written over, as its pallet type and lines are. */
        BigDecimal palletSpill = spillAfter(beforeEdit, changes.palletSpillCm());
        changes = changes.withPalletSpillCm(palletSpill);
        /* Per piece is settled before anything compares or rounds the lines: the request decides on a
           document that rounds, the stored choice stays everywhere else and where the request is silent. */
        changes = changes.withLinesAndPallets(withPerPieceChoices(changes.lines(), beforeEdit.lines(),
                !keepsExactQuantities(beforeEdit, changes)), changes.pallets());
        if (lineAvailability != null && lineAvailability.isResolvable()) changes = lineAvailability.get().normalize(beforeEdit, changes);
        if (splitOrders != null && splitOrders.isResolvable()) splitOrders.get().requireUpdate(beforeEdit, changes);
        if (!byCustomer && customerMessages != null && customerMessages.isResolvable()) customerMessages.get().requireUpdate(beforeEdit, changes);
        if (hasAdvanceContents(beforeEdit) && (!sameCargoLines(beforeEdit.lines(), changes.lines())
                || !Objects.equals(beforeEdit.countryCode(), changes.countryCode())))
            throw new BusinessRuleException("De containerinhoud en bestemming van deze voorschotfactuur zijn vastgelegd; maak een nieuw concept vanuit de inkooporder voor gewijzigde goederen");
        if (hasAdvanceAgreement(beforeEdit) && (!sameQuotedLines(beforeEdit.lines(), changes.lines())
                || !sameQuotedExtras(beforeEdit.extraLines(), changes.extraLines())
                || !Objects.equals(beforeEdit.customerId(), changes.customerId())
                || !Objects.equals(beforeEdit.countryCode(), changes.countryCode())
                || !samePercentage(beforeEdit.extraDiscountPct(), changes.extraDiscountPct())
                || !Objects.equals(beforeEdit.paymentTerms(), changes.paymentTerms())
                || (changes.paymentPlanOrNull() != null && beforeEdit.paymentPlan() != changes.paymentPlan())
                || (changes.markupMode() != null && beforeEdit.markupMode() != changes.markupMode())
                || (changes.orderMarkupPct() != null && !samePercentage(beforeEdit.orderMarkupPct(), changes.orderMarkupPct()))
                || (changes.manualFreightEur() != null && changes.manualFreightEur().signum() != 0)
                || (changes.freightCarrierExtraEur() != null && changes.freightCarrierExtraEur().signum() != 0)
                || (changes.freightPricingStrategyOrNull() != null && changes.freightPricingStrategy() != FreightPricingStrategy.FIXED)))
            throw new BusinessRuleException("De producten en betalingsafspraken van deze offerte staan vast; maak een nieuwe offerte vanuit de inkooporder voor een gewijzigde afspraak");
        if (advanceBilling() != null) advanceBilling().requireParties(beforeEdit, changes);
        if (changes.partnerPurchaseOrderId() != null
                && (!Objects.equals(changes.partnerPurchaseOrderId(), beforeEdit.partnerPurchaseOrderId())
                    || !samePercentage(changes.partnerSharePct(), beforeEdit.partnerSharePct())))
            throw new BusinessRuleException("Wijzig de partnerkoppeling via de partnergegevens van het document");
        boolean settlementFrozen = hasSettlementSnapshot(beforeEdit);
        if (settlementFrozen || isReportBacked(beforeEdit)) {
            /* By value: a browser sends 9.8100 back as 9.81, which is the same frozen line. */
            if (!sameFrozenLines(beforeEdit.lines(), changes.lines())
                    || !sameFrozenExtras(beforeEdit.extraLines(), changes.extraLines())
                    || !Objects.equals(beforeEdit.customerId(), changes.customerId())
                    || !Objects.equals(beforeEdit.countryCode(), changes.countryCode())
                    || !samePercentage(beforeEdit.extraDiscountPct(), changes.extraDiscountPct())
                    || (!settlementFrozen && changes.markupMode() != null && changes.markupMode() != beforeEdit.markupMode())
                    || (changes.manualFreightEur() != null && changes.manualFreightEur().signum() != 0)
                    || (changes.freightCarrierExtraEur() != null && changes.freightCarrierExtraEur().signum() != 0)
                    || (changes.freightPricingStrategyOrNull() != null && changes.freightPricingStrategy() != FreightPricingStrategy.FIXED))
                throw new BusinessRuleException(settlementFrozen
                        ? "De bedragen van deze slotafrekening zijn vastgelegd; verwijder het concept en maak de afrekening opnieuw voor een correctie"
                        : REPORT_BACKED_FROZEN);
        }
        SalesOrder current = get(id);
        SalesLifecycle.requireEditable(current);
        if (changes == null) {
            throw new BusinessRuleException("Geen offertegegevens meegestuurd");
        }

        FreightPricingStrategy freightStrategy = freightStrategyForUpdate(current, changes);
        BigDecimal manualFreight = freightStrategy == FreightPricingStrategy.FIXED
                ? changes.manualFreightEur() : null;
        /* A Deense kar never stays on a per-pallet freight (also not through the legacy fallback above). */
        if (karFreightByHand(palletProfile, freightStrategy)) {
            freightStrategy = FreightPricingStrategy.FIXED;
            manualFreight = current.manualFreightEur();
        }
        BigDecimal cbmRate = freightStrategy == FreightPricingStrategy.PER_CBM
                ? changes.freightRatePerCbmEur()
                : null;
        /* The chosen organisation is remembered even while another strategy
           is selected, so switching back does not lose the pick. */
        Long carrierId = changes.freightCarrierId() == null
                ? current.freightCarrierId() : changes.freightCarrierId();

        SalesOrder updated = new SalesOrder(
                current.id(), numberFor(current, changes),
                changes.customerId(), changes.countryCode(),
                changes.orderDate(), changes.validUntil(),
                /* The status is driven by the quote workflow, not by a plain update. */
                current.status(),
                changes.incoterm(), changes.paymentTerms(), changes.notes(),
                changes.markupMode() == null ? current.markupMode() : changes.markupMode(),
                changes.orderMarkupPct() == null ? current.orderMarkupPct() : changes.orderMarkupPct(),
                changes.extraDiscountPct(), changes.extraDiscountLabel(),
                /* The portal link belongs to the customer the quote was sent to.
                   Under another customer the document gets a link of its own
                   at its next sending; the old one opens nothing any more. */
                Objects.equals(current.customerId(), changes.customerId()) ? current.portalToken() : null,
                current.sentAt(), current.viewedAt(), current.viewCount(),
                current.decidedAt(), current.signedByName(), current.customerMessage(),
                /* Internal notes DO come from the form. */
                changes.internalNotes(),
                /* The delivery-terms state is driven by the quote workflow: it
                   follows from what was sent, not from what is filled in. */
                current.deliveryTerms(),
                /* The freight state is ours to set on screen ("to be
                   determined later"), so it DOES come from the form. When not
                   sent along, what was there stays. */
                changes.freightOrNull() == null ? current.freight() : changes.freight(),
                manualFreight,
                changes.loadModeOrNull() == null ? current.loadMode() : changes.loadMode(),
                /* The client's pick, else what the document has (palletProfileAfter). */
                palletProfile,
                /* The document's own height when the client sent none (see above); "Standaard" sends the standard. */
                changes.maxPalletHeightCm(),
                freightStrategy, cbmRate, carrierId,
                changes.freightCarrierExtraEur() == null
                        ? current.freightCarrierExtraEur() : changes.freightCarrierExtraEur(),
                current.docType(),
                changes.invoiceDueDate() == null ? current.invoiceDueDate() : changes.invoiceDueDate(),
                current.paidAt(), current.sourceQuoteId(), current.goodsShippedAt(),
                /* A partner deal keeps the container's exact pieces; other documents round up to each
                   product's order step and remember it. A credit note's line costs are the invoice's,
                   never the client's or today's. */
                current.isCreditNote() ? storedCreditCosts(withStoredOrderSteps(changes.lines(), current.lines()), current.lines())
                        : withCostSnapshots(keepsExactQuantities(current, changes)
                        ? withStoredOrderSteps(changes.lines(), current.lines()) : stepsForEdit(current, changes.lines(), true), current.lines()),
                changes.pallets())
                .withExtraLines(keptExtraLines(changes.extraLines()))
                /* Null means an update client that does not know the deal: keep it. */
                .withPartnerDeal(
                        changes.partnerPurchaseOrderId() == null
                                ? current.partnerPurchaseOrderId() : changes.partnerPurchaseOrderId(),
                        changes.partnerPurchaseOrderId() == null
                                ? current.partnerSharePct() : changes.partnerSharePct())
                /* The raw field: an update client that never heard of channels leaves it as it was. */
                .withSalesChannel(changes.rawSalesChannel() == null ? current.rawSalesChannel() : changes.rawSalesChannel())
                .withPurpose(current.purpose(), current.linkedPurchaseOrderId(),
                        changes.paymentPlanOrNull() == null ? current.paymentPlan() : changes.paymentPlan())
                /* This rebuild carries nothing by itself: the spill settled above, or the document loses it here. */
                .withPalletSpillCm(palletSpill);
        updated = withCarrierMarkup(current, updated);
        /* The customer's own path (a website order) and the website's intake price their lines
           themselves; a staff save settles where each price comes from. */
        if (!byCustomer && settlesPrices) updated = withPriceSources(current, updated);
        if (current.isCreditNote()) updated = withCreditCosts(withExactCreditPrices(asStoredCreditNote(updated, current)));
        if (advanceBilling() != null) {
            updated = advanceBilling().withServerLines(current, updated);
            /* An advance claims its amount and nothing else: no freight of its own. */
            if (advanceBilling().isAdvance(current)) updated = copyWithTerms(updated, current.freight(), current.manualFreightEur(),
                    current.freightPricingStrategy(), current.freightRatePerCbmEur(), updated.lines());
        }
        updated = withPalletsFollowingLines(updated);
        requireEuroHeightWithinLimit(current, updated);
        /* A quote with advance invoices keeps its VAT regime (SalesVatChoices.lockedReason); gaining its first
           product line, or losing its last, would move it between service and goods behind that lock. */
        if (!current.isClaimDocument() && advanceBilling() != null && advanceBilling().hasLiveAdvances(current)
                && isServiceDocument(current) != isServiceDocument(updated))
            throw new BusinessRuleException("De btw-regeling ligt vast zolang er een voorschotfactuur op deze offerte bestaat:"
                    + " een dienst blijft zonder productregels, een goederenofferte houdt er minstens één");
        validateForSave(updated);
        validatePartnerAdvanceReservation(updated, null);
        boolean corrected = current.goodsShippedAt() != null && correctShipment(current, updated, shipmentConfirmation);
        SalesOrder saved = orders.save(updated);
        if (corrected && stockBatches.get().active() && stockCostEligible(saved)) {
            stampStockCosts(saved);
            saved = get(id);
        }
        if (byCustomer && customerMessages != null && customerMessages.isResolvable()) customerMessages.get().replace(saved);
        if (!saved.equals(current)) {
            recordActivity(ActivityLogService.ACTION_UPDATED, saved,
                    saved.isCreditNote() ? "Creditnota bijgewerkt" : saved.isInvoice() ? "Factuur bijgewerkt" : "Offerte bijgewerkt",
                    salesChanges(current, saved));
        }
        return saved;
    }

    /** Shipped drafts keep their original delivery date. Only a confirmed difference moves stock,
     * in this same transaction as the saved lines. The client never supplies the movements. */
    private boolean correctShipment(SalesOrder current, SalesOrder updated, String confirmation) {
        var before = shippedQuantities(current);
        var after = shippedQuantities(updated);
        var ids = new java.util.TreeSet<>(before.keySet());
        ids.addAll(after.keySet());
        ids.removeIf(id -> Objects.equals(before.get(id), after.get(id)));
        List<Change> changes = new java.util.ArrayList<>();
        for (long id : ids) {
            Product product = products.get(id);
            changes.add(new Change(id, product.sku(), product.name(), before.getOrDefault(id, 0),
                    after.getOrDefault(id, 0), stock.get().unitPieces(id)));
        }
        if (changes.isEmpty() && confirmation == null) return false;
        // A later correction, even back to the same quantities, invalidates the first answer.
        long revision = events.findByOrder(current.id()).stream().mapToLong(QuoteEvent::id).max().orElse(0);
        ShipmentCorrectionRequired.requireConfirmed(current + "|" + revision + "|" + currentActor().username(),
                changes, confirmation);
        var batches = stockBatches.get();
        if (batches.started() && !batches.active())
            throw new BusinessRuleException("Hervat eerst de voorraadbatches om deze levering te corrigeren.");
        List<Long> leaving = changes.stream().filter(c -> c.stockDelta() < 0).map(Change::productId).toList();
        if (batches.active() && !leaving.isEmpty()) purchaseOrders.get().refreshCalculatedBatches(leaving);
        for (Change c : changes) {
            stock.get().lockProduct(c.productId());
            if (stock.get().unitPieces(c.productId()) != c.unitPieces())
                throw new BusinessRuleException("De verkoopeenheid is intussen gewijzigd. Controleer de aantallen opnieuw.");
            if (c.stockDelta() < 0)
                products.sellStock(c.productId(), -c.stockDelta(), current.number(),
                        StockBatchContext.sale(current.id(), current.sourcePurchaseOrderId()));
            else
                products.returnStock(c.productId(), c.stockDelta(), current.number(),
                        StockBatchContext.saleReturn(current.id(), current.id()));
        }
        String detail = changes.stream().map(c -> c.sku() + " · " + c.name() + " · " + c.before() + " → " + c.after()
                + " · voorraad " + (c.stockDelta() > 0 ? "+" : "") + c.stockDelta()).collect(Collectors.joining("\n"));
        events.add(new QuoteEvent(null, current.id(), QuoteEvent.Type.VOORRAAD_GECORRIGEERD, Instant.now(),
                currentActor().displayName(), false, "Voorraadverschil bevestigd en geboekt", detail));
        return true;
    }

    private static Map<Long, Integer> shippedQuantities(SalesOrder order) {
        return order.lines().stream().filter(line -> !line.isUnavailable() && line.quantity() > 0)
                .collect(Collectors.toMap(SalesOrderLine::productId, SalesOrderLine::quantity,
                        Math::addExact, java.util.TreeMap::new));
    }

    private static boolean sameCargoLines(List<SalesOrderLine> before, List<SalesOrderLine> after) {
        if (after == null || before.size() != after.size()) return false;
        for (int i = 0; i < before.size(); i++) {
            var a = before.get(i); var b = after.get(i);
            /* Per piece is part of the quantity: clearing it would round the fixed pieces up on this save. */
            if (b == null || !Objects.equals(a.productId(), b.productId()) || a.quantity() != b.quantity()
                    || a.countsPerPiece() != b.countsPerPiece()
                    || !Objects.equals(clean(a.deliveryWeek()), clean(b.deliveryWeek()))) return false;
        }
        return true;
    }

    private static boolean sameQuotedLines(List<SalesOrderLine> before, List<SalesOrderLine> after) {
        if (after == null || before.size() != after.size()) return false;
        for (int i = 0; i < before.size(); i++) {
            var a = before.get(i); var b = after.get(i);
            if (b == null || !Objects.equals(a.productId(), b.productId()) || a.quantity() != b.quantity()
                    || a.countsPerPiece() != b.countsPerPiece()
                    || !samePercentage(a.unitPriceEur(), b.unitPriceEur())
                    || !samePercentage(a.manualDiscountPct(), b.manualDiscountPct())
                    || (b.unitCostEur() != null && !samePercentage(a.unitCostEur(), b.unitCostEur()))) return false;
        }
        return true;
    }

    /**
     * The lines of a frozen document (settlement snapshot, made from meldingen) against a save: every field as the
     * record compares it, the amounts by value, so 9.8100 and 9.81 are the same line.
     */
    private static boolean sameFrozenLines(List<SalesOrderLine> before, List<SalesOrderLine> after) {
        if (after == null || before.size() != after.size()) return false;
        for (int i = 0; i < before.size(); i++) {
            if (after.get(i) == null || !byValue(before.get(i)).equals(byValue(after.get(i)))) return false;
        }
        return true;
    }

    private static boolean sameFrozenExtras(List<SalesExtraLine> before, List<SalesExtraLine> after) {
        if (after == null || before.size() != after.size()) return false;
        for (int i = 0; i < before.size(); i++) {
            var a = before.get(i); var b = after.get(i);
            if (b == null || !Objects.equals(a.description(), b.description())
                    || !samePercentage(a.quantity(), b.quantity()) || !samePercentage(a.unitPriceEur(), b.unitPriceEur())) return false;
        }
        return true;
    }

    private static SalesOrderLine byValue(SalesOrderLine line) {
        return new SalesOrderLine(line.id(), line.productId(), line.quantity(), plainAmount(line.unitPriceEur()),
                plainAmount(line.manualDiscountPct()), line.deliveryWeek(), plainAmount(line.unitCostEur()),
                line.unavailable(), line.requestedQuantity(), line.unitsPerOrderStep(), plainAmount(line.stockCostEur()),
                line.priceSource(), Boolean.TRUE.equals(line.perPiece()) ? Boolean.TRUE : null);
    }

    private static BigDecimal plainAmount(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros();
    }

    private static boolean sameQuotedExtras(List<SalesExtraLine> before, List<SalesExtraLine> after) {
        if (after == null || before.size() != after.size()) return false;
        for (int i = 0; i < before.size(); i++) {
            var a = before.get(i); var b = after.get(i);
            if (b == null || !Objects.equals(a.description(), b.description())
                    || !samePercentage(a.quantity(), b.quantity()) || !samePercentage(a.unitPriceEur(), b.unitPriceEur())) return false;
        }
        return true;
    }

    /** One line whose promised delivery week may be filled in separately. */
    public record DeliveryWeekChange(Long productId, String deliveryWeek) {}

    /**
     * Complete transport snapshot; null optional values clear them, and an empty list clears the pallet
     * plan. A null height keeps the document's own height: "Standaard" sends the standard's number.
     * {@code palletSpillCm} likewise: absent keeps the document's own spill, a number (0 included) sets it.
     */
    public record ShippingUpdate(LoadMode loadMode, PalletProfile palletProfile,
                                 BigDecimal maxPalletHeightCm,
                                 BigDecimal palletSpillCm,
                                 FreightPricingStrategy freightPricingStrategy,
                                 BigDecimal freightRatePerCbmEur, BigDecimal manualFreightEur,
                                 Long freightCarrierId, BigDecimal freightCarrierExtraEur,
                                 FreightState freight, List<OrderPallet> pallets) {}

    /**
     * Changes transport only, including for an open sent quote, without reopening its commercial fields.
     * {@code heightPicked}: the screen says the pallet height it sends was changed there (heightAsked).
     */
    @Transactional
    public SalesOrder updateShipping(long id, ShippingUpdate request, boolean heightPicked) {
        lockDocumentForMutation(id);
        SalesOrder current = get(id);
        requireFreightEditable(current);
        if (request == null || request.loadMode() == null || request.palletProfile() == null
                || request.freightPricingStrategy() == null || request.freight() == null || request.pallets() == null) {
            throw new BusinessRuleException("Stuur de volledige transportinstellingen en palletindeling mee");
        }
        if (request.pallets().stream().anyMatch(pallet -> pallet == null
                || pallet.items().stream().anyMatch(Objects::isNull))) {
            throw new BusinessRuleException(request.palletProfile().isKar()
                    ? "Een kar of karregel mag niet leeg zijn" : "Een pallet of palletregel mag niet leeg zijn");
        }
        FreightState state = current.freight() == FreightState.TE_BEPALEN
                && request.freight() != FreightState.TE_BEPALEN
                ? FreightState.AANGEVULD : request.freight();
        BigDecimal askedHeight = heightAsked(request.maxPalletHeightCm(), current.maxPalletHeightCm(), heightPicked);
        /* No spill asked: the document's own, none staying none. */
        BigDecimal palletSpill = spillAfter(current, request.palletSpillCm());
        FreightPricingStrategy strategy = request.freightPricingStrategy();
        BigDecimal manualFreight = strategy == FreightPricingStrategy.FIXED ? request.manualFreightEur() : null;
        /* A Deense kar never stays on a per-pallet freight. */
        if (karFreightByHand(request.palletProfile(), strategy)) {
            strategy = FreightPricingStrategy.FIXED;
            manualFreight = current.manualFreightEur();
        }
        SalesOrder updated = new SalesOrder(current.id(), current.number(), current.customerId(), current.countryCode(),
                current.orderDate(), current.validUntil(), current.status(), current.incoterm(),
                current.paymentTerms(), current.notes(), current.markupMode(), current.orderMarkupPct(),
                current.extraDiscountPct(), current.extraDiscountLabel(), current.portalToken(),
                current.sentAt(), current.viewedAt(), current.viewCount(), current.decidedAt(),
                current.signedByName(), current.customerMessage(), current.internalNotes(), current.deliveryTerms(),
                state, manualFreight,
                request.loadMode(), request.palletProfile(),
                /* No height asked: the document's own, or on a move between a pallet and the Deense kar
                   the standard of the one it moves to (unaskedHeight). */
                askedHeight == null ? unaskedHeight(current, request.palletProfile()) : askedHeight,
                strategy,
                strategy == FreightPricingStrategy.PER_CBM ? request.freightRatePerCbmEur() : null,
                request.freightCarrierId(), request.freightCarrierExtraEur(), current.docType(), current.invoiceDueDate(),
                current.paidAt(), current.sourceQuoteId(), current.goodsShippedAt(), current.lines(), request.pallets())
                .carrying(current)
                .withPalletSpillCm(palletSpill);
        updated = withCarrierMarkup(current, updated);
        if (splitOrders != null && splitOrders.isResolvable()) splitOrders.get().requireUpdate(current, updated);
        requireNonNegative(request.manualFreightEur(), "Handmatige vracht");
        requireNonNegative(request.freightRatePerCbmEur(), "CBM-vrachttarief");
        requireNonNegative(request.freightCarrierExtraEur(), "Extra vervoerderskost");
        requireEuroHeightWithinLimit(current, updated);
        PalletSpec palletSpec = validatePalletHeight(updated);
        Map<Long, Product> byId = products.list().stream()
                .collect(Collectors.toMap(Product::id, Function.identity()));
        for (SalesOrderLine line : current.lines()) {
            if (line == null || line.productId() == null || !byId.containsKey(line.productId()))
                throw new BusinessRuleException("Een product op deze offerte bestaat niet meer; controleer de offerteregels");
        }
        validatePallets(updated, byId, palletSpec);
        // Draft autosave keeps its existing incomplete-input policy. A sent quote needs a priceable freight basis.
        if (current.status() != QuoteStatus.CONCEPT) {
            validateNarrowFreightUpdate(updated);
            if (updated.freight() != FreightState.TE_BEPALEN
                    && updated.freightPricingStrategy() == FreightPricingStrategy.CARRIER) {
                String issue = price(updated).validation().freightPricingIssue();
                if (issue != null) throw new BusinessRuleException(issue);
            }
        }
        validatePartnerAdvanceReservation(updated, null);
        SalesOrder saved = orders.save(updated);
        if (!saved.equals(current)) {
            recordActivity(ActivityLogService.ACTION_UPDATED, saved, "Transport en palletindeling bijgewerkt",
                    salesChanges(current, saved));
        }
        return saved;
    }

    private void requireFreightEditable(SalesOrder current) {
        if (current.isCreditNote()) throw new BusinessRuleException("Een creditnota heeft geen vracht of levering");
        if (advanceBilling() != null && advanceBilling().isAdvance(current))
            throw new BusinessRuleException("Een voorschotfactuur factureert alleen het voorschot; de vracht staat op de offerte en de slotfactuur");
        SalesLifecycle.requireTermsEditable(current);
        if (current.isInvoice() && current.status() != QuoteStatus.CONCEPT)
            throw new BusinessRuleException("De bedragen van een uitgereikte factuur kunnen niet meer worden gewijzigd");
        if (!current.isInvoice() && orders.existsBySourceQuoteId(current.id()))
            throw new BusinessRuleException("Er bestaat al een factuur uit deze offerte; open de gekoppelde factuur");
        if (current.paidAt() != null || incomingPayments != null && incomingPayments.isResolvable()
                && incomingPayments.get().hasHistory(current.id()))
            throw new BusinessRuleException("Transport van een document met betaalhistoriek kan niet meer worden gewijzigd");
        if (current.goodsShippedAt() != null || current.signedByName() != null && !current.signedByName().isBlank())
            throw new BusinessRuleException("Transport kan niet meer worden gewijzigd na ondertekening of verzending van de goederen");
        if (hasAdvanceAgreement(current))
            throw new BusinessRuleException("De betalingsafspraken van deze offerte staan vast; maak een nieuwe offerte vanuit de inkooporder om kosten toe te voegen");
        if (hasSettlementSnapshot(current))
            throw new BusinessRuleException("De bedragen van deze slotafrekening zijn vastgelegd; maak het concept opnieuw voor een correctie");
        if (isReportBacked(current)) throw new BusinessRuleException(REPORT_BACKED_FROZEN);
    }

    /**
     * Narrow update for a promise that was left open on a sent quotation.
     * Prices, quantities, customer data and every other field stay untouched.
     */
    @Transactional
    public SalesOrder updateDeliveryWeeks(long id, List<DeliveryWeekChange> requested) {
        lockDocumentForMutation(id);
        SalesOrder current = get(id);
        SalesLifecycle.requireTermsEditable(current);
        if (requested == null || requested.isEmpty()) {
            throw new BusinessRuleException("Geef minstens een levertermijn mee");
        }

        Map<Long, String> weeks = new HashMap<>();
        Set<Long> seen = new HashSet<>();
        Set<Long> productsOnOrder = current.lines().stream()
                .map(SalesOrderLine::productId)
                .collect(Collectors.toSet());
        for (DeliveryWeekChange change : requested) {
            if (change == null || change.productId() == null) {
                throw new BusinessRuleException("Elke levertermijn moet bij een product horen");
            }
            if (!productsOnOrder.contains(change.productId())) {
                throw new BusinessRuleException(
                        "Product " + change.productId() + " staat niet op deze offerte");
            }
            if (!seen.add(change.productId())) {
                throw new BusinessRuleException(
                        "Product " + change.productId() + " staat dubbel in de levertermijnen");
            }
            weeks.put(change.productId(), clean(change.deliveryWeek()));
        }

        List<SalesOrderLine> lines = current.lines().stream()
                .map(line -> weeks.containsKey(line.productId())
                        ? new SalesOrderLine(line.id(), line.productId(), line.quantity(),
                                line.unitPriceEur(), line.manualDiscountPct(), weeks.get(line.productId()), line.unitCostEur(), line.unavailable(), line.requestedQuantity(),
                                line.unitsPerOrderStep(), line.stockCostEur(), line.priceSource(), line.perPiece())
                        : line)
                .toList();
        if (hasAdvanceContents(current) && !sameCargoLines(current.lines(), lines))
            throw new BusinessRuleException("De levertermijn op deze voorschotfactuur is vastgelegd; maak een nieuw concept voor een gewijzigde afspraak");
        SalesOrder saved = orders.save(copyWithTerms(current, current.freight(), current.manualFreightEur(),
                current.freightPricingStrategy(), current.freightRatePerCbmEur(), lines));
        if (!saved.equals(current)) {
            recordActivity(ActivityLogService.ACTION_UPDATED, saved, "Levertermijnen bijgewerkt",
                    salesLineChanges(current, saved, true));
        }
        return saved;
    }

    /**
     * Narrow freight update for a sent quotation. Moving away from an open
     * freight item records AANGEVULD so the following mail can announce it.
     */
    @Transactional
    public SalesOrder updateFreight(long id, FreightState requestedState, BigDecimal manualFreightEur) {
        return updateFreight(id, requestedState, manualFreightEur, null, null);
    }

    /**
     * Narrow freight update including its calculation basis. Older clients
     * omit the two new fields: a supplied fixed amount keeps its old meaning.
     */
    @Transactional
    public SalesOrder updateFreight(long id, FreightState requestedState, BigDecimal manualFreightEur,
                                    FreightPricingStrategy requestedStrategy,
                                    BigDecimal freightRatePerCbmEur) {
        return updateFreight(id, requestedState, manualFreightEur, requestedStrategy,
                freightRatePerCbmEur, null);
    }

    @Transactional
    public SalesOrder updateFreight(long id, FreightState requestedState, BigDecimal manualFreightEur,
                                    FreightPricingStrategy requestedStrategy,
                                    BigDecimal freightRatePerCbmEur, Long freightCarrierId) {
        lockDocumentForMutation(id);
        SalesOrder current = get(id);
        requireFreightEditable(current);
        if (splitOrders != null && splitOrders.isResolvable() && splitOrders.get().pricing(current) != null
                && (requestedState != FreightState.BEREKEND || requestedStrategy != null && requestedStrategy != FreightPricingStrategy.FIXED))
            throw new BusinessRuleException("Gesplitste leveringen gebruiken een afgesproken vast transportbedrag");
        if (requestedState == null) {
            throw new BusinessRuleException("Kies of de vracht berekend of nog te bepalen is");
        }
        requireNonNegative(manualFreightEur, "Handmatige vracht");
        requireNonNegative(freightRatePerCbmEur, "CBM-vrachttarief");

        FreightState state = current.freight() == FreightState.TE_BEPALEN
                && requestedState != FreightState.TE_BEPALEN
                ? FreightState.AANGEVULD
                : requestedState;
        FreightPricingStrategy strategy = requestedStrategy;
        if (strategy == null) {
            if (manualFreightEur != null) strategy = FreightPricingStrategy.FIXED;
            else if (current.freightPricingStrategy() == FreightPricingStrategy.FIXED) {
                strategy = FreightPricingStrategy.COUNTRY_PALLET;
            } else strategy = current.freightPricingStrategy();
        }
        BigDecimal fixedTotal = strategy == FreightPricingStrategy.FIXED
                ? manualFreightEur : null;
        /* A Deense kar never stays on a per-pallet freight (also not through the legacy fallback above). */
        if (karFreightByHand(current.palletProfile(), strategy)) {
            strategy = FreightPricingStrategy.FIXED;
            fixedTotal = current.manualFreightEur();
        }
        BigDecimal cbmRate = strategy == FreightPricingStrategy.PER_CBM
                ? (freightRatePerCbmEur == null
                        ? current.freightRatePerCbmEur() : freightRatePerCbmEur)
                : null;
        SalesOrder updated = copyWithTerms(current, state, fixedTotal,
                strategy, cbmRate, current.lines());
        if (freightCarrierId != null) {
            updated = withCarrier(updated, freightCarrierId);
        }
        updated = withCarrierMarkup(current, updated);
        validateNarrowFreightUpdate(updated);
        validatePartnerAdvanceReservation(updated, null);
        SalesOrder saved = orders.save(updated);
        if (!saved.equals(current)) {
            recordActivity(ActivityLogService.ACTION_UPDATED, saved, "Vrachtgegevens bijgewerkt",
                    freightChanges(current, saved));
        }
        return saved;
    }

    /**
     * A sent legacy quote is commercially frozen. Filling its open freight
     * item must therefore validate only the selected tariff basis, not newly
     * reject historic pallet layouts or unrelated product data that the
     * narrow endpoint cannot repair.
     */
    private void validateNarrowFreightUpdate(SalesOrder order) {
        if (order.freight() == FreightState.TE_BEPALEN) return;

        switch (order.freightPricingStrategy()) {
            case FIXED -> {
                if (order.manualFreightEur() == null) {
                    throw new BusinessRuleException("Vul het vaste vrachtbedrag in");
                }
            }
            case PER_CBM -> {
                if (order.freightRatePerCbmEur() == null
                        || order.freightRatePerCbmEur().signum() <= 0) {
                    throw new BusinessRuleException("De vracht staat op een m3-tarief zonder bedrag"
                        + " - open Transport & levering en kies een andere vrachtberekening");
                }
                requireOuterCartonsForFreight(order, false);
            }
            case COUNTRY_PALLET -> {
                if (order.loadMode() == LoadMode.LOOSE_CARTONS) {
                    throw new BusinessRuleException(
                            "Kies bij losse dozen vracht per CBM of een vast vrachtbedrag");
                }
                /* A stored manual layout already supplies the billed number
                   of positions. Do not reopen its historic assignments. */
                if (order.pallets().isEmpty()) requireOuterCartonsForFreight(order, true);
            }
        }
    }

    private void requireOuterCartonsForFreight(SalesOrder order, boolean requirePalletFit) {
        Map<Long, Product> byId = products.list().stream()
                .collect(Collectors.toMap(Product::id, Function.identity()));
        PalletSpec palletSpec = palletSpec(order);
        for (SalesOrderLine line : order.lines()) {
            if (line == null || line.quantity() <= 0) continue;
            Product product = byId.get(line.productId());
            if (product == null || !hasValidOuterCarton(product.carton())) {
                String description = product == null ? "product " + line.productId() : product.describe();
                throw new BusinessRuleException(
                        "Vul geldige omdoosafmetingen en stuks per doos in voor " + description);
            }
            if (requirePalletFit
                    && palletCalculator.fit(product.carton(), palletSpec).cartonsPerPallet() <= 0) {
                throw new BusinessRuleException(product.describe() + noFitWords(order));
            }
        }
    }

    /** Why a product cannot be loaded, in pallet words or, on a Deense kar, in kar words. */
    private static String noFitWords(SalesOrder order) {
        return order.palletProfile().isKar()
                ? " past niet op de Deense kar binnen de hoogte of het gewicht"
                : " past niet binnen het gekozen palletprofiel, de hoogte of het gewicht";
    }

    /**
     * The order number as it should be after an update.
     *
     * Being able to set a number by hand matters: numbering carries on after
     * migrating from another system, and sometimes a quote belongs to an
     * existing file. But two orders with the same number make every reference
     * ambiguous - in a mail, on an invoice, in the books - so that is
     * refused. Leaving it empty means: keep what was there.
     */
    private String numberFor(SalesOrder current, SalesOrder changes) {
        String wanted = changes.number() == null ? null : changes.number().trim();
        if (wanted == null || wanted.isBlank() || wanted.equals(current.number())) {
            return current.number();
        }
        /* A concept invoice or credit note has no number: it gets the next of its series when it leaves. */
        if (current.awaitsNumber() && current.status() == QuoteStatus.CONCEPT) return current.number();
        if (current.goodsShippedAt() != null)
            throw new BusinessRuleException("Het factuurnummer hoort bij de voorraadboeking en blijft ongewijzigd.");
        orders.lockNumbers();
        boolean taken = orders.numbersIncludingDeleted().stream()
                .anyMatch(other -> !Objects.equals(other.id(), current.id())
                        && wanted.equalsIgnoreCase(other.number()));
        if (taken) {
            throw new BusinessRuleException("Er bestaat al een verkooporder met nummer " + wanted);
        }
        return wanted;
    }

    @Transactional
    public void delete(long id) {
        trashCatalogLock.acquire();
        lockDocumentForMutation(id);
        SalesOrder order = get(id);
        if (webOrders() != null) webOrders().requireDeletable(order);
        if (order.isPartnerDeal() && purchaseOrders != null && purchaseOrders.isResolvable())
            purchaseOrders.get().lockForPartnerSettlement(order.linkedPurchaseOrderId());
        requireDeletable(order);
        deletedItems.trashSales(order);
        if (advanceBilling() != null) advanceBilling().onDelete(order);
        recordActivity(ActivityLogService.ACTION_DELETED, order,
                order.isCreditNote() ? "Creditnota verwijderd" : order.isInvoice() ? "Factuur verwijderd" : "Offerte verwijderd");
    }

    /** Read-only preview uses the same guards; deletion rechecks them under the document lock. */
    void requireDeletable(SalesOrder order) {
        long id = order.id();
        requireNoLiveCreditNotes(order);
        if (advanceBilling() != null) {
            advanceBilling().requireQuoteWithoutAdvances(order);
            advanceBilling().requireAdvanceNotSettled(order, null);
        }
        if (incomingPayments != null && incomingPayments.isResolvable() && incomingPayments.get().hasHistory(id))
            throw new BusinessRuleException("Een factuur met een betaalhistoriek kan niet worden verwijderd, ook niet na intrekking van betalingen");
        boolean hasRevisions = !revisions.findByOrder(id).isEmpty();
        boolean issuedBefore = order.isClaimDocument()
                && events.findByOrder(id).stream().anyMatch(event -> event.type() == QuoteEvent.Type.UITGEREIKT);
        /* A reopened concept of a partner advance plan points to the way that does work: it follows a new split.
           An issued or sent term is fixed and keeps the general text. */
        if (order.status() == QuoteStatus.CONCEPT && (issuedBefore || !SalesLifecycle.unusedDraft(order, hasRevisions))
                && scheduledPartnerAdvanceTerm(order))
            throw new BusinessRuleException("Factuur " + order.numberOrConcept() + " was al uitgereikt; het nummer blijft bestaan. "
                    + "Pas de verdeling aan via Termijnen aanpassen op de inkooporder.");
        SalesLifecycle.requireDeletable(order, hasRevisions);
        if (issuedBefore)
            throw new BusinessRuleException(order.isCreditNote() ? "Een eerder uitgereikte creditnota blijft bewaard, ook nadat ze heropend is"
                    : "Een eerder uitgereikte factuur blijft bewaard, ook nadat ze heropend is");
        boolean hasDerivedInvoice = !order.isClaimDocument() && orders.existsBySourceQuoteId(id);
        if (hasDerivedInvoice) {
            throw new BusinessRuleException(
                    "Deze offerte kan niet verwijderd worden omdat er een factuur uit is aangemaakt");
        }
    }

    /** A partner advance invoice that is a term of its container's advance plan. */
    private boolean scheduledPartnerAdvanceTerm(SalesOrder order) {
        return order.isInvoice() && order.isPartnerAdvance() && order.id() != null
                && advanceSchedules != null && advanceSchedules.isResolvable() && advanceSchedules.get().isScheduledTerm(order.id());
    }

    /** Only a regular invoice owns the whole shipment and can reconcile it by itself. */
    private void requireCorrectableShipment(SalesOrder order) {
        if (order.isArchived()) throw new BusinessRuleException("Haal het document eerst uit het archief");
        if (!order.isInvoice() || order.purpose() != SalesPurpose.STANDARD
                || order.partnerPurchaseOrderId() != null || isReportBacked(order) || isSplitPart(order)
                || advanceBilling() != null && advanceBilling().hasBilling(order))
            throw new BusinessRuleException("Deze levering ligt vast via een afrekening, voorschot, veilingverkoop of gesplitste bestelling.");
    }

    /** Reopening changes financial participation; check it under the parent and document locks. */
    void requireReopenable(SalesOrder order) {
        if (order.isArchived()) throw new BusinessRuleException("Haal het document eerst uit het archief");
        if (order.goodsReturnedAt() != null)
            throw new BusinessRuleException("De retour van deze creditnota staat al in de voorraad; ze kan niet terug naar concept");
        requireNoLiveCreditNotes(order);
        if (advanceBilling() != null) {
            advanceBilling().requireQuoteWithoutAdvances(order);
            advanceBilling().requireAdvanceNotSettled(order, null);
        }
        if (order.goodsShippedAt() != null) requireCorrectableShipment(order);
        if (order.paidAt() != null || incomingPayments != null && incomingPayments.isResolvable()
                && incomingPayments.get().hasHistory(order.id()))
            throw new BusinessRuleException("Een factuur met betaalhistoriek kan niet terug naar concept");
        if (order.signedByName() != null && !order.signedByName().isBlank())
            throw new BusinessRuleException("Een ondertekend document kan niet terug naar concept");
        if (!order.isClaimDocument() && orders.existsBySourceQuoteId(order.id()))
            throw new BusinessRuleException("Er bestaat al een factuur uit deze offerte; open de gekoppelde factuur");
        if (revisions.findByOrder(order.id()).stream().anyMatch(revision -> revision.status() == RevisionStatus.IN_AFWACHTING))
            throw new BusinessRuleException("Behandel eerst het open wijzigingsvoorstel van de klant");
        if (order.isPartnerDeal() && orders.findAll().stream().anyMatch(other ->
                !Objects.equals(other.id(), order.id()) && (other.purpose() == SalesPurpose.PARTNER_SETTLEMENT || other.partnerSettlement())
                && Objects.equals(other.linkedPurchaseOrderId(), order.linkedPurchaseOrderId())
                && PartnerFinancingService.live(other)))
            throw new BusinessRuleException("Er bestaat al een gekoppelde partnerafrekening; het voorschot of de eerdere afrekening kan niet terug naar concept");
        if (order.isClaimDocument()) odooOutbox.beforeReopen(order.id());
    }

    /**
     * Archiving is a staff mutation like any other: it waits for the document
     * and passes the gate of a website order. Isolated unit tests have no
     * document locks and nothing to wait for.
     */
    private void lockForArchive(long id) {
        if (documentLocks != null && documentLocks.isResolvable()) lockDocumentForMutation(id);
    }

    /**
     * Puts a document away: it leaves the working list for the archive tab
     * and stays exactly as it was, links and history included.
     */
    @Transactional
    public SalesOrder archive(long id) {
        lockForArchive(id);
        SalesOrder order = get(id);
        if (order.isArchived()) return order;
        orders.setArchivedAt(id, Instant.now());
        SalesOrder archived = get(id);
        recordActivity(ActivityLogService.ACTION_UPDATED, archived,
                archived.isCreditNote() ? "Creditnota gearchiveerd" : archived.isInvoice() ? "Factuur gearchiveerd" : "Offerte gearchiveerd");
        return archived;
    }

    /** Back on the working list, where it left off. */
    @Transactional
    public SalesOrder unarchive(long id) {
        lockForArchive(id);
        SalesOrder order = get(id);
        if (!order.isArchived()) return order;
        orders.setArchivedAt(id, null);
        SalesOrder restored = get(id);
        recordActivity(ActivityLogService.ACTION_UPDATED, restored,
                restored.isCreditNote() ? "Creditnota uit het archief gehaald"
                        : restored.isInvoice() ? "Factuur uit het archief gehaald" : "Offerte uit het archief gehaald");
        return restored;
    }

    @Transactional
    public SalesOrder duplicate(long id) {
        SalesOrder source = get(id);
        if (source.isCreditNote()) throw new BusinessRuleException("Maak een nieuwe creditnota vanuit de factuur");
        if (splitOrders != null && splitOrders.isResolvable() && splitOrders.get().fulfillment(source) != null)
            throw new BusinessRuleException("Een gesplitste levering kan niet worden gekopieerd; maak een nieuwe bestelling om dubbele aantallen te voorkomen");
        if (source.isPartnerAdvance())
            throw new BusinessRuleException("Een partnervoorschot kan niet worden gekopieerd; beheer de conceptfacturen via het termijnplan van de inkooporder");
        /* A copy has no source quote, so nothing would compare it with what the customer ordered or approved. */
        if (source.isInvoice() && source.sourceQuoteId() != null && webOrders() != null
                && webOrders().find(source.sourceQuoteId()).isPresent())
            throw new BusinessRuleException("De factuur van een websitebestelling kopieer je niet. "
                    + "Maak een nieuwe kopie van de offerte en verstuur die ter goedkeuring.");
        if (advanceBilling() != null && advanceBilling().hasBilling(source))
            throw new BusinessRuleException("Een voorschot- of slotfactuur kan niet worden gekopieerd; maak ze opnieuw vanuit de offerte");
        if (hasAdvanceAgreement(source))
            throw new BusinessRuleException("Maak een nieuwe offerte vanuit de inkooporder om de juiste voorschotafspraken over te nemen");
        if (source.purpose() == SalesPurpose.PARTNER_SETTLEMENT)
            throw new BusinessRuleException("Een slotafrekening kan niet worden gekopieerd; maak de afrekening vanuit de inkooporder zodat kosten en voorschotten opnieuw worden gecontroleerd");
        if (isReportBacked(source))
            throw new BusinessRuleException("Een factuur uit Veilingverkopen kopieer je niet; factureer via Veilingverkopen");
        ActorRef actor = currentActor();
        LocalDate today = LocalDate.now();
        SalesOrder duplicate = new SalesOrder(
                null, source.isInvoice() ? null
                        : (source.isPartnerDeal() ? nextPartnerQuoteNumber() : nextNumber()),
                source.customerId(), source.countryCode(),
                today, BusinessDays.add(today, 30), QuoteStatus.CONCEPT, source.incoterm(),
                source.paymentTerms(), source.notes(),
                source.markupMode(), source.orderMarkupPct(),
                source.extraDiscountPct(), source.extraDiscountLabel(),
                null, null, null, 0, null, null, null, source.internalNotes(),
                /* A copy starts clean: that quote has not left yet. */
                DeliveryTermsState.VOLLEDIG, FreightState.BEREKEND, source.manualFreightEur(),
                /* A copy is a new document and gets today's standard height, unless the source has a height of
                   its own (copyHeight). */
                source.loadMode(), source.palletProfile(), copyHeight(source),
                source.freightPricingStrategy(), source.freightRatePerCbmEur(),
                source.freightCarrierId(), source.freightCarrierExtraEur(),
                source.docType(), source.isInvoice() ? BusinessDays.add(today, 30) : null, null, null, null,
                source.lines().stream()
                        .map(line -> new SalesOrderLine(null, line.productId(), line.quantity(),
                                line.unitPriceEur(), line.manualDiscountPct(), line.deliveryWeek(), line.unitCostEur(), line.unavailable(), line.requestedQuantity(),
                                line.unitsPerOrderStep(), null, line.priceSource(), line.perPiece()))
                        .toList(),
                source.pallets().stream()
                        /* The copy source goes along: the ERP uses it only while profile and height still match
                           and the spill the document counts with is not below the copy's. */
                        .map(pallet -> new OrderPallet(null, pallet.label(), pallet.type(),
                                pallet.heightCm(), pallet.items(), pallet.source()))
                        .toList());
        duplicate = duplicate.withExtraLines(source.extraLines())
                .withPartnerDeal(source.partnerPurchaseOrderId(), source.partnerSharePct())
                .withSalesChannel(source.rawSalesChannel())
                .withPurpose(source.purpose(), source.linkedPurchaseOrderId(), source.paymentPlan())
                /* The source's stored spill; a source without one takes today's standard unless its hand pallets go along (copySpill). */
                .withPalletSpillCm(copySpill(source));
        /* A copy is a new concept: never an agreed price that ended or changed unit since. */
        duplicate = withCarrierMarkup(null, withTodaysCustomerPrices(duplicate));
        validateForSave(duplicate);
        validatePartnerAdvanceReservation(duplicate, null);
        /* A copy is a new concept: it counts as a new document does (forNew, PACKED since 2026-11-25), whatever its source counts. */
        SalesOrder created = orders.create(duplicate, PalletCountRule.forNew());
        copyVatChoice(source.id(), created.id());
        /* A copy of a website order is priced and shipped on the address the customer ordered for. */
        if (deliveries() != null) deliveries().copy(source.id(), created.id());
        /* PalletHeightPicks reads the source's number back from this step: keep its wording. */
        events.add(new QuoteEvent(null, created.id(), QuoteEvent.Type.OPGEMAAKT,
                java.time.Instant.now(), actor.displayName(), false,
                (created.isInvoice() ? "Factuur" : "Offerte")
                        + PalletHeightPicks.COPIED_FROM + source.numberOrConcept(), null));
        /* A copy that keeps a height other than today's standard says so in its own log: the pick then
           travels with every further copy, and nothing later takes it for the standard of its day. A
           Deense kar compares with the kar's standard: a kar at 230 cm is no pick. */
        recordActivity(ActivityLogService.ACTION_DUPLICATED, created,
                (created.isInvoice() ? "Factuur" : "Offerte") + " gedupliceerd",
                ActivityChangeSet.create().add(PalletHeightPicks.FIELD, "Maximale pallethoogte",
                        settings.standardMaxHeightCm(created.palletProfile()), created.maxPalletHeightCm()).build());
        fireCreationPush(created.isInvoice()
                ? SalesCreationPushNotifier.Ready.invoiceDuplicated(
                        created.id(), created.number(), source.number(), actor)
                : SalesCreationPushNotifier.Ready.quoteDuplicated(
                        created.id(), created.number(), source.number(), actor));
        return created;
    }

    /**
     * The height a Nieuwe kopie starts with. A copy is a new document and gets today's standard,
     * unless its source has a height of its own.
     */
    private BigDecimal copyHeight(SalesOrder source) {
        BigDecimal own = source.maxPalletHeightCm();
        /* A Deense kar (2026-11-25) keeps its own height, else the kar's standard: no kar document
           predates stored heights, and the 220 cm of 7-10 November was a pallet standard, so a kar on
           220 was set by hand. */
        if (source.palletProfile().isKar()) return own == null ? settings.standardMaxHeightCm(source.palletProfile()) : own;
        BigDecimal standard = settings.standardMaxHeightCm();
        boolean handPallets = !source.pallets().isEmpty();
        /* No stored height: made before 2026-11-07 on 260 cm. Hand-built pallets were stacked under that, so
           the copy gets it written down and keeps it once its pallets go. */
        if (own == null) return handPallets ? SalesSettings.LEGACY_MAX_HEIGHT_CM : standard;
        /* The 220 cm of 7-10 November 2026 was the standard of those days, not a height of its own, unless
           someone set it by hand (on the source or on what the source came from). Pallets measured under
           220 also stand under a higher standard. */
        if (own.compareTo(SalesSettings.FORMER_STANDARD_HEIGHT_CM) == 0 && standard.compareTo(own) > 0
                && !palletHeightPickedByHand(source)) return standard;
        /* A picked height stays, but a copy is a new pick: on a europallet at most the limit, unless its
           measured pallets need the room. */
        if (!handPallets && source.palletProfile() == PalletProfile.EURO_120X80
                && own.compareTo(SalesSettings.EURO_HEIGHT_LIMIT_CM) > 0) return SalesSettings.EURO_HEIGHT_LIMIT_CM;
        return own;
    }

    /**
     * The spill a Nieuwe kopie starts with: the source's STORED spill, as a picked height stays (a
     * seller who set 0 or 3 on a document set it for that load). The stored pick, never the spill a
     * pricing happened to count with (totals.palletSpillCm). A source without a stored spill was made
     * before the spill existed: its copy is a new document and takes today's standard, unless
     * hand-built pallets go along with the copy. Those were built on the floor without spill, so the
     * copy then stores none either.
     */
    private BigDecimal copySpill(SalesOrder source) {
        BigDecimal own = source.palletSpillCm();
        if (own != null) return own;
        return source.pallets().isEmpty() ? settings.standardSpillCm() : null;
    }

    /**
     * The spill a save, a preview or a transport update leaves on the document: the number the change
     * sends (0 is a number: no spill), else the document's own, null staying null (a document made
     * before the spill existed counts without spill until someone sets one). "Absent keeps, a number sets".
     */
    static BigDecimal spillAfter(SalesOrder current, BigDecimal sent) {
        return sent == null ? current.palletSpillCm() : spillAsked(sent);
    }

    /**
     * A spill a client sends: a whole number of centimetres from 0 to SalesSettings.SPILL_LIMIT_CM
     * (Java and the ERP's packer agree on whole centimetres), refused otherwise. Returned on the
     * column's scale, so a save of the stored value compares equal and logs nothing.
     */
    static BigDecimal spillAsked(BigDecimal sent) {
        if (sent.signum() < 0 || sent.compareTo(SalesSettings.SPILL_LIMIT_CM) > 0 || sent.stripTrailingZeros().scale() > 0)
            throw new BusinessRuleException("Spill moet een heel aantal centimeter zijn, van 0 tot "
                    + SalesSettings.SPILL_LIMIT_CM.stripTrailingZeros().toPlainString());
        return sent.setScale(2);
    }

    /** Someone set this document's pallet height by hand, on it or on what it was made or copied from. */
    private boolean palletHeightPickedByHand(SalesOrder order) {
        return order.id() != null && heightPicks != null && heightPicks.isResolvable()
                && heightPicks.get().of(order.id()).byHand();
    }

    /**
     * The pallet height a staff save asks for; null when it asks for none and the document keeps its own.
     *
     * Since 2026-11-10 the editor sends a height only when it was changed on that screen, and says so
     * ({@code ?heightPicked=true}). A height without that mark comes from a window still on the bundle
     * of before: it sends the height it holds with every save, and its "Standaard" (or an emptied
     * field) means 220 cm, the standard of 7-10 November. Its 220 on a document that stores something
     * else is therefore no choice: left alone it would put a concept quote the one-time return moved to
     * 260 back on 220 and log that as a height set by hand, and it would set 220 on a new document where
     * the seller asked for the standard. Any other height from such a window is a pick, as before; to
     * set exactly 220 the window has to be loaded again.
     */
    static BigDecimal heightAsked(BigDecimal sent, BigDecimal stored, boolean picked) {
        if (sent == null || picked) return sent;
        boolean formerStandard = sent.compareTo(SalesSettings.FORMER_STANDARD_HEIGHT_CM) == 0;
        boolean asStored = stored != null && stored.compareTo(sent) == 0;
        return formerStandard && !asStored ? null : sent;
    }

    /** What the omdozen go on after a change: the profile the change sends, else the document's own. */
    private static PalletProfile palletProfileAfter(SalesOrder current, PalletProfile sent) {
        return sent == null ? current.palletProfile() : sent;
    }

    /**
     * The height a save stores when it asks for none (heightAsked): the document's own. A change that
     * moves the document between a pallet and the Deense kar takes the standard of the one it moves to
     * instead, 230 cm for the kar and the pallet standard for a pallet, because the height belonged to
     * the other one (2026-11-25); the ERP sends that height itself, and a height sent in the same change
     * wins. Between pallet types (Euro, Blok, Half) the height stays as before.
     */
    private BigDecimal unaskedHeight(SalesOrder current, PalletProfile palletProfile) {
        return palletProfile.isKar() != current.palletProfile().isKar()
                ? settings.standardMaxHeightCm(palletProfile) : current.maxPalletHeightCm();
    }

    /**
     * Emre, 2026-11-25 ("Vracht met de hand"): the freight of a Deense kar is filled in by hand. The
     * country tariff and the carrier staffels price per pallet (the staffels know Euro, Blok and Half
     * only), so a save that would leave a kar on one of them stores FIXED (Vast bedrag) instead, with the
     * amount the document stores, or none: sending refuses FIXED without an amount. PICKUP and PER_CBM
     * count no pallets and stay possible.
     */
    private static boolean karFreightByHand(PalletProfile palletProfile, FreightPricingStrategy strategy) {
        return palletProfile != null && palletProfile.isKar() && SalesPricingCalculator.perPallet(strategy);
    }

    /**
     * Emre, 2026-11-10: a europallet is loaded at most 260 cm high, the pallet included. Asked where a
     * height can be picked (a save, a transport update): a higher value the document already stores on
     * a europallet was picked before the limit and stays as it is; any other height above it is
     * refused. Other pallet types keep the general 300 cm of validatePalletHeight. Not asked where a
     * document is made from another (invoice, credit note, split, advance): those copy what is stored.
     */
    private static void requireEuroHeightWithinLimit(SalesOrder before, SalesOrder after) {
        BigDecimal height = after.maxPalletHeightCm();
        if (height == null || after.palletProfile() != PalletProfile.EURO_120X80
                || height.compareTo(SalesSettings.EURO_HEIGHT_LIMIT_CM) <= 0) return;
        if (before.palletProfile() == PalletProfile.EURO_120X80 && before.maxPalletHeightCm() != null
                && before.maxPalletHeightCm().compareTo(height) == 0) return;
        throw new BusinessRuleException("Maximale pallethoogte van een europallet kan niet hoger zijn dan "
                + SalesSettings.EURO_HEIGHT_LIMIT_CM.stripTrailingZeros().toPlainString() + " cm");
    }


    /* ============================================================ credit notes */

    /** One product line to credit; a null price means the invoiced net unit price. */
    public record CreditLine(Long productId, int quantity, BigDecimal unitPriceEur) {}
    /** A free amount to credit, quantity one. */
    public record CreditAmount(String description, BigDecimal amountEur) {}
    /**
     * {@code creditFreight} gives freight and handling back: {@code freightEur} of it (2026-12-15, excl. VAT),
     * or everything not yet credited when no amount is named.
     */
    public record CreditNoteRequest(CreditReason reason, List<CreditLine> lines, List<CreditAmount> amounts,
                                    boolean creditFreight, String note, BigDecimal freightEur) {}

    /**
     * What the sheet prefills: the invoice's lines, what was already credited and the receipt shortage.
     * {@code freightEur} is the invoice's freight and handling, {@code freightCreditedEur} what its live credit
     * notes already give back of it; {@code freightAlreadyCredited} only when nothing is left.
     */
    public record CreditNoteProposal(long invoiceId, String invoiceNumber, LocalDate invoiceDate, Long customerId,
                                     SalesPurpose purpose, BigDecimal invoiceTotalInclVatEur,
                                     BigDecimal alreadyCreditedInclVatEur, BigDecimal maxCreditInclVatEur,
                                     BigDecimal remainingEur, BigDecimal vatRatePct, boolean vatExempt,
                                     CreditReason suggestedReason, List<ProposalLine> lines, BigDecimal freightEur,
                                     boolean freightAlreadyCredited, List<ProposalExtraLine> extraLines,
                                     ProposalContainer container,
                                     PartnerFinancingService.PartnerCreditProposal partnerShortfall,
                                     BigDecimal freightCreditedEur) {
        public record ProposalLine(Long productId, String productName, String sku, String photoUrl, String unitLabel,
                                   int invoicedQuantity, int alreadyCreditedQuantity, int suggestedQuantity,
                                   BigDecimal netUnitPriceEur, BigDecimal unitCostEur) {}
        public record ProposalExtraLine(String description, BigDecimal quantity, BigDecimal unitPriceEur, BigDecimal totalEur) {}
        /** {@code containerName}: the container as sales names it ({@link PurchaseOrder#displayName()}). */
        public record ProposalContainer(long purchaseOrderId, String number, boolean received, int missingPieces, int damagedPieces,
                                        String containerName) {
            public ProposalContainer(long purchaseOrderId, String number, boolean received, int missingPieces, int damagedPieces) {
                this(purchaseOrderId, number, received, missingPieces, damagedPieces, null);
            }
        }
    }

    /** The extra line a credit note carries when the invoice's freight and handling are credited. */
    static final String FREIGHT_CREDIT_PREFIX = "Vracht en handling · ";
    private static final BigDecimal CENT = new BigDecimal("0.01");

    /** Every credit note on that invoice that still counts: not cancelled, concepts included. */
    public List<SalesOrder> liveCreditNotesOf(long invoiceId) {
        return orders.findAll().stream().filter(order -> order.isCreditNote()
                && Long.valueOf(invoiceId).equals(order.creditedInvoiceId()) && PartnerFinancingService.live(order))
                .sorted(java.util.Comparator.comparing(SalesOrder::id)).toList();
    }

    /** Read-only: what a credit note on this invoice could contain, prefilled from the container receipt. */
    public CreditNoteProposal proposeCreditNote(long invoiceId) {
        SalesOrder original = requireCreditable(get(invoiceId));
        PricedOrder priced = price(original);
        List<SalesOrder> existing = liveCreditNotesOf(invoiceId);
        Map<Long, Integer> credited = creditedQuantities(existing);
        Map<Long, SalesOrderLine> stored = original.lines().stream().filter(line -> line.productId() != null)
                .collect(Collectors.toMap(SalesOrderLine::productId, Function.identity(), (left, right) -> left));
        ProposalContainerFacts container = containerFacts(original);
        boolean anyMissing = false, anyDamaged = false;
        List<CreditNoteProposal.ProposalLine> lines = new java.util.ArrayList<>();
        for (PricedOrder.Line line : priced.lines()) {
            if (line.productId() == null || line.unavailable() || line.quantity() <= 0) continue;
            int already = credited.getOrDefault(line.productId(), 0);
            int remaining = Math.max(0, line.quantity() - already);
            int missing = container == null || !container.received ? 0 : container.missing.getOrDefault(line.productId(), 0);
            int damaged = container == null || !container.received ? 0 : container.damaged.getOrDefault(line.productId(), 0);
            int suggested = Math.min(remaining, missing + damaged);
            if (suggested > 0 && missing > 0) anyMissing = true;
            if (suggested > 0 && damaged > 0) anyDamaged = true;
            SalesOrderLine source = stored.get(line.productId());
            lines.add(new CreditNoteProposal.ProposalLine(line.productId(), line.description(), line.sku(), line.photoUrl(), "st",
                    line.quantity(), already, suggested, netUnit(priced, line),
                    source != null && source.stockCostEur() != null ? source.stockCostEur()
                            : source == null || source.unitCostEur() == null ? line.landedUnitCost() : source.unitCostEur()));
        }
        BigDecimal total = Money.money(priced.totals().totalInclVat());
        BigDecimal alreadyCredited = existing.stream().map(note -> Money.money(price(note).totals().totalInclVat()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal freight = invoicedFreight(priced);
        BigDecimal freightCredited = freightCredited(existing, original);
        BigDecimal remaining = incomingPayments != null && incomingPayments.isResolvable()
                ? incomingPayments.get().summary(original, priced).remainingEur() : total;
        CreditReason suggestedReason = original.purpose() == SalesPurpose.PARTNER_ADVANCE ? CreditReason.PARTNER_SHORTFALL
                : anyMissing ? CreditReason.SHORT_DELIVERY : anyDamaged ? CreditReason.DAMAGED
                : lines.isEmpty() ? CreditReason.PRICE_CORRECTION : CreditReason.RETURN;
        PartnerFinancingService.PartnerCreditProposal partnerShortfall = original.purpose() == SalesPurpose.PARTNER_ADVANCE
                && original.linkedPurchaseOrderId() != null && partnerFinancing != null && partnerFinancing.isResolvable()
                ? partnerFinancing.get().creditProposal(original.linkedPurchaseOrderId()) : null;
        return new CreditNoteProposal(original.id(), original.number(), original.orderDate(), original.customerId(),
                original.purpose(), total, Money.money(alreadyCredited),
                creditableInclVat(original).subtract(alreadyCredited).max(BigDecimal.ZERO),
                Money.money(remaining), Money.nz(priced.totals().vatRatePct()),
                priced.totals().vatTreatment() != null && priced.totals().vatTreatment().isExempt(),
                suggestedReason, List.copyOf(lines), freight,
                freightCredited.signum() > 0 && freightCredited.compareTo(freight) >= 0,
                priced.extraLines().stream().map(extra -> new CreditNoteProposal.ProposalExtraLine(
                        extra.description(), extra.quantity(), extra.unitPrice(), extra.total())).toList(),
                container == null ? null : new CreditNoteProposal.ProposalContainer(container.id, container.number,
                        container.received, container.missing.values().stream().mapToInt(Integer::intValue).sum(),
                        container.damaged.values().stream().mapToInt(Integer::intValue).sum(), container.name),
                partnerShortfall, freightCredited);
    }

    /**
     * A credit note on an issued invoice: positive lines and amounts, capped
     * per product and in total by what the invoice claimed. The container of a
     * partner document is locked first, as every partner money flow does.
     */
    @Transactional
    public SalesOrder createCreditNote(long invoiceId, CreditNoteRequest request) {
        if (request == null) throw new BusinessRuleException("Geen creditnotagegevens meegestuurd");
        SalesOrder beforeLock = requireCreditable(get(invoiceId));
        if (beforeLock.isPartnerDeal() && purchaseOrders != null && purchaseOrders.isResolvable())
            purchaseOrders.get().lockForPartnerSettlement(beforeLock.linkedPurchaseOrderId());
        lockDocumentForMutation(invoiceId);
        SalesOrder original = requireCreditable(get(invoiceId));
        if (advanceBilling() != null) advanceBilling().requireAdvanceNotSettled(original, "; maak de creditnota op de slotfactuur");
        if (request.reason() == null) throw new BusinessRuleException("Kies een reden voor de creditnota");
        CreditReason reason = request.reason();
        List<CreditLine> requestedLines = request.lines() == null ? List.of()
                : request.lines().stream().filter(Objects::nonNull).toList();
        List<CreditAmount> requestedAmounts = request.amounts() == null ? List.of()
                : request.amounts().stream().filter(Objects::nonNull).toList();
        if (requestedLines.isEmpty() && requestedAmounts.isEmpty() && !request.creditFreight())
            throw new BusinessRuleException("Kies minstens één regel of bedrag om te crediteren");
        if (original.purpose() == SalesPurpose.PARTNER_ADVANCE) {
            requireNoLiveSettlementFor(original);
            if (!requestedLines.isEmpty())
                throw new BusinessRuleException("Een creditnota op een voorschot bevat alleen een bedrag, geen producten");
        }
        PricedOrder priced = price(original);
        List<SalesOrder> existing = liveCreditNotesOf(invoiceId);
        Map<Long, Integer> credited = creditedQuantities(existing);
        Map<Long, PricedOrder.Line> invoiced = priced.lines().stream()
                .filter(line -> line.productId() != null && !line.unavailable() && line.quantity() > 0)
                .collect(Collectors.toMap(PricedOrder.Line::productId, Function.identity(), (left, right) -> left));
        Map<Long, SalesOrderLine> stored = original.lines().stream().filter(line -> line.productId() != null)
                .collect(Collectors.toMap(SalesOrderLine::productId, Function.identity(), (left, right) -> left));
        List<SalesOrderLine> lines = new java.util.ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (CreditLine line : requestedLines) {
            String product = productLabel(line.productId(), invoiced.get(line.productId()));
            if (line.productId() == null || !invoiced.containsKey(line.productId()))
                throw new BusinessRuleException(product + " staat niet op factuur " + original.numberOrConcept());
            if (!seen.add(line.productId()))
                throw new BusinessRuleException(product + " staat dubbel op de creditnota");
            if (line.quantity() < 1) throw new BusinessRuleException("Vul een aantal van minstens 1 in");
            PricedOrder.Line invoicedLine = invoiced.get(line.productId());
            int remaining = Math.max(0, invoicedLine.quantity() - credited.getOrDefault(line.productId(), 0));
            if (line.quantity() > remaining)
                throw new BusinessRuleException("Van " + product + " zijn nog " + remaining + " stuks te crediteren op " + original.numberOrConcept());
            BigDecimal invoicedUnit = netUnit(priced, invoicedLine);
            BigDecimal unitPrice = line.unitPriceEur() == null ? invoicedUnit : exactCreditPrice(Money.unit(line.unitPriceEur()), invoicedUnit);
            if (unitPrice.signum() <= 0 || unitPrice.compareTo(invoicedUnit) > 0)
                throw new BusinessRuleException("De creditprijs per stuk kan niet hoger zijn dan de gefactureerde prijs (€ "
                        + unitText(invoicedUnit) + ")");
            SalesOrderLine source = stored.get(line.productId());
            BigDecimal unitCost = reason == CreditReason.PRICE_CORRECTION ? BigDecimal.ZERO
                    : source != null && source.stockCostEur() != null ? source.stockCostEur()
                    : source != null && source.unitCostEur() != null ? source.unitCostEur() : Money.unit(invoicedLine.landedUnitCost());
            /* Credited from a line that counts per piece, the credit line says so too: its documents
               then read it in pieces, never as a carton it does not fill. */
            lines.add(new SalesOrderLine(null, line.productId(), line.quantity(), unitPrice, BigDecimal.ZERO, null,
                    unitCost, false, null).withPerPiece(source == null ? null : source.perPiece()));
        }
        List<SalesExtraLine> extras = new java.util.ArrayList<>();
        for (CreditAmount amount : requestedAmounts) {
            if (amount.amountEur() == null || Money.money(amount.amountEur()).signum() <= 0)
                throw new BusinessRuleException("Een creditbedrag is groter dan nul");
            extras.add(new SalesExtraLine(amount.description() == null ? "" : amount.description().strip(),
                    BigDecimal.ONE, Money.money(amount.amountEur())));
        }
        if (request.creditFreight()) {
            BigDecimal freight = invoicedFreight(priced);
            BigDecimal left = freight.subtract(freightCredited(existing, original)).max(BigDecimal.ZERO);
            if (freight.signum() > 0 && left.signum() == 0)
                throw new BusinessRuleException("De vracht van " + original.numberOrConcept() + " is al volledig gecrediteerd");
            BigDecimal asked = request.freightEur() == null ? left : Money.money(request.freightEur());
            if (request.freightEur() != null && asked.signum() <= 0)
                throw new BusinessRuleException("Een creditbedrag voor de vracht is groter dan nul");
            if (asked.compareTo(left) > 0) throw freightOverLeft(original, left);
            if (asked.signum() > 0) extras.add(new SalesExtraLine(FREIGHT_CREDIT_PREFIX + original.numberOrConcept(), BigDecimal.ONE, asked));
        }
        if (lines.isEmpty() && extras.isEmpty())
            throw new BusinessRuleException("Kies minstens één regel of bedrag om te crediteren");
        ActorRef creator = currentActor();
        LocalDate today = LocalDate.now();
        SalesOrder creditNote = new SalesOrder(
                null, null, original.customerId(), original.countryCode(),
                today, BusinessDays.add(today, 30), QuoteStatus.CONCEPT, original.incoterm(),
                original.paymentTerms(), request.note() == null || request.note().isBlank() ? null : request.note().strip(),
                MarkupMode.CONTAINER_COST, BigDecimal.ZERO, null, null,
                null, null, null, 0, null, null, null, original.internalNotes(),
                DeliveryTermsState.VOLLEDIG, FreightState.AANGEVULD, BigDecimal.ZERO,
                original.loadMode(), original.palletProfile(), original.maxPalletHeightCm(),
                FreightPricingStrategy.FIXED, null, original.freightCarrierId(), null,
                DocumentType.CREDITNOTA, today, null, null, null,
                lines, List.of(), null, null, extras,
                original.partnerPurchaseOrderId(), original.partnerSharePct(), false, original.rawSalesChannel(),
                original.purpose(), original.linkedPurchaseOrderId(), SalesPaymentPlan.FULL,
                original.id(), reason, null,
                /* The invoice's spill as stored, none staying none. */
                original.palletSpillCm(), CarrierMarkup.NONE, null);
        validateForSave(creditNote);
        requireWithinCreditCap(original, creditNote);
        /* A credit note counts as the invoice it corrects. */
        SalesOrder created = orders.create(creditNote, palletRule(original));
        copyVatChoice(original.id(), created.id());
        if (invoiceDeclarations != null && invoiceDeclarations.isResolvable())
            invoiceDeclarations.get().copy(original.id(), created.id());
        BigDecimal creditTotal = Money.money(price(created).totals().totalInclVat());
        events.add(new QuoteEvent(null, created.id(), QuoteEvent.Type.OPGEMAAKT, Instant.now(), creator.displayName(), false,
                "Creditnota opgemaakt op " + original.numberOrConcept() + " · " + reason.dutchLabel(), null));
        events.add(new QuoteEvent(null, original.id(), QuoteEvent.Type.GECREDITEERD, Instant.now(), creator.displayName(), false,
                "Creditnota " + created.numberOrConcept() + " in concept · € " + money(creditTotal) + " incl. btw", null));
        recordActivity(created, "Creditnota aangemaakt op " + original.numberOrConcept());
        recordActivity(ActivityLogService.ACTION_CREDITED, original, "Creditnota " + created.numberOrConcept() + " aangemaakt · "
                + reason.dutchLabel());
        if (created.isPartnerDeal())
            recordPurchaseActivity(created.linkedPurchaseOrderId(), null,
                    created.numberOrConcept() + " aangemaakt als creditnota op " + original.numberOrConcept());
        return created;
    }

    /**
     * Books the credited goods back into the warehouse, once, explicitly.
     * Damaged pieces are written off by hand afterwards: the stock book
     * first records what came back, then what it was worth.
     */
    @Transactional
    public SalesOrder returnGoods(long id) {
        lockDocumentForMutation(id);
        SalesOrder creditNote = get(id);
        if (!creditNote.isCreditNote() || creditNote.status() == QuoteStatus.CONCEPT
                || !PartnerFinancingService.live(creditNote)
                || creditNote.lines().stream().noneMatch(line -> !line.isUnavailable() && line.quantity() > 0))
            throw new BusinessRuleException("Alleen een uitgereikte creditnota met productregels neemt goederen terug");
        if (creditNote.purpose() != SalesPurpose.STANDARD || creditNote.isPartnerDeal())
            throw new BusinessRuleException("Een partnercreditnota boekt geen voorraad");
        SalesOrder original = creditedOriginal(creditNote);
        if (isReportBacked(original))
            throw new BusinessRuleException("De goederen van " + original.numberOrConcept() + " zijn via veilingverkopen afgeboekt;"
                    + " wat terugkomt meldt de partner als terugkoop");
        if (original.goodsShippedAt() == null)
            throw new BusinessRuleException("De goederen van " + original.numberOrConcept()
                    + " zijn nog niet als verzonden geboekt; er valt niets terug te nemen");
        if (creditNote.goodsReturnedAt() != null)
            throw new BusinessRuleException("De goederen van " + creditNote.numberOrConcept() + " staan al terug in voorraad");
        int pieces = 0;
        for (SalesOrderLine line : creditNote.lines()) {
            if (line.isUnavailable() || line.quantity() <= 0) continue;
            products.returnStock(line.productId(), line.quantity(), creditNote.number(),
                    be.enrosed.catalog.domain.StockBatchContext.saleReturn(creditNote.id(), original.id()));
            pieces += line.quantity();
        }
        SalesOrder saved = orders.save(creditNote.withGoodsReturnedAt(Instant.now()));
        events.add(new QuoteEvent(null, id, QuoteEvent.Type.GOEDEREN_RETOUR, Instant.now(), currentActor().displayName(), false,
                "Goederen terug in voorraad · " + pieces + " st", null));
        recordActivity(ActivityLogService.ACTION_STOCK_RETURNED, saved, "Goederen terug in voorraad · " + pieces + " st");
        return saved;
    }

    /** The invoice a credit note was made on; a credit note without one is corrupt data, not a rule. */
    SalesOrder creditedOriginal(SalesOrder creditNote) {
        if (creditNote.creditedInvoiceId() == null)
            throw new BusinessRuleException("Creditnota " + creditNote.numberOrConcept() + " is niet aan een factuur gekoppeld");
        return orders.findById(creditNote.creditedInvoiceId())
                .orElseThrow(() -> new BusinessRuleException("De factuur van creditnota " + creditNote.numberOrConcept() + " bestaat niet meer"));
    }

    /** The original must be an issued, live invoice; a concept is simply edited instead. */
    private static SalesOrder requireCreditable(SalesOrder original) {
        if (!original.isInvoice()) throw new BusinessRuleException("Een creditnota maak je op een factuur");
        if (original.status() == QuoteStatus.CONCEPT)
            throw new BusinessRuleException("Reik factuur " + original.numberOrConcept()
                    + " eerst uit. Een concept pas je gewoon aan, daar hoort geen creditnota bij");
        if (!PartnerFinancingService.live(original))
            throw new BusinessRuleException("Factuur " + original.numberOrConcept() + " is niet actief");
        return original;
    }

    /** Once a settlement has netted the advance, the correction belongs on that settlement. */
    private void requireNoLiveSettlementFor(SalesOrder advance) {
        Long purchaseId = advance.linkedPurchaseOrderId();
        SalesOrder settlement = orders.findAll().stream().filter(order -> order.isInvoice()
                && order.purpose() == SalesPurpose.PARTNER_SETTLEMENT
                && Objects.equals(purchaseId, order.linkedPurchaseOrderId())
                && PartnerFinancingService.live(order)).findFirst().orElse(null);
        if (settlement != null)
            throw new BusinessRuleException("Afrekening " + settlement.numberOrConcept()
                    + " heeft het voorschot al verrekend; maak de creditnota op die afrekening");
    }

    /** Issuing a credit note re-checks what creation checked, under the same container lock. */
    private void requireCreditNoteIssuable(SalesOrder creditNote) {
        if (creditNote.purpose() == SalesPurpose.PARTNER_ADVANCE && creditNote.linkedPurchaseOrderId() != null) {
            if (purchaseOrders != null && purchaseOrders.isResolvable())
                purchaseOrders.get().lockForPartnerSettlement(creditNote.linkedPurchaseOrderId());
            requireNoLiveSettlementFor(creditNote);
        }
    }

    /** An invoice with a live credit note, concept included, keeps its shape: cancel or delete that first. */
    private void requireNoLiveCreditNotes(SalesOrder order) {
        if (!order.isInvoice() || order.id() == null) return;
        List<SalesOrder> live = liveCreditNotesOf(order.id());
        if (!live.isEmpty())
            throw new BusinessRuleException("Factuur " + order.numberOrConcept() + " heeft creditnota " + live.getFirst().numberOrConcept()
                    + "; annuleer of verwijder die eerst");
    }

    /**
     * Together, the live credit notes on an invoice never credit more than it
     * claimed, a cent per line of rounding aside. A slotfactuur claims the
     * sale minus its advances; the advances it deducted count too, so a short
     * delivery after a full prepayment can still be credited on it.
     */
    private void requireWithinCreditCap(SalesOrder original, SalesOrder candidate) {
        BigDecimal claimed = creditableInclVat(original);
        BigDecimal cap = claimed.add(CENT.multiply(BigDecimal.valueOf(candidate.lines().size())));
        List<SalesOrder> others = liveCreditNotesOf(original.id()).stream()
                .filter(note -> !Objects.equals(note.id(), candidate.id())).toList();
        BigDecimal credited = others.stream().map(note -> Money.money(price(note).totals().totalInclVat()))
                .reduce(Money.money(price(candidate).totals().totalInclVat()), BigDecimal::add);
        if (credited.compareTo(cap) > 0) {
            String names = others.stream().map(SalesOrder::number).collect(Collectors.joining(", "));
            throw new BusinessRuleException("Samen met " + (names.isEmpty() ? "deze creditnota" : names)
                    + " zou meer gecrediteerd worden dan factuur " + original.numberOrConcept()
                    + " (€ " + money(claimed) + " incl. btw)");
        }
    }

    /** What credit notes on this invoice may reach incl. VAT: its total, plus the advances a slotfactuur deducted. */
    private BigDecimal creditableInclVat(SalesOrder original) {
        BigDecimal total = Money.money(price(original).totals().totalInclVat());
        return advanceBilling() == null ? total : total.add(advanceBilling().deductedInclEur(original));
    }

    /**
     * The stored row decides what a credit note is; an edit only changes its
     * lines, amounts, notes and number. The customer, country and terms follow
     * the invoice it credits: priced in another regime it would no longer be
     * a credit on that invoice, and the offset would refuse it.
     */
    private static SalesOrder asStoredCreditNote(SalesOrder updated, SalesOrder stored) {
        List<SalesOrderLine> lines = updated.lines().stream().map(line -> new SalesOrderLine(line.id(), line.productId(),
                line.quantity(), line.unitPriceEur(), BigDecimal.ZERO, null, line.unitCostEur(), false, null,
                line.unitsPerOrderStep()).withPerPiece(line.perPiece())).toList();
        return new SalesOrder(updated.id(), updated.number(), stored.customerId(), stored.countryCode(),
                updated.orderDate(), updated.validUntil(), updated.status(), stored.incoterm(),
                stored.paymentTerms(), updated.notes(), MarkupMode.CONTAINER_COST, BigDecimal.ZERO, null, null,
                updated.portalToken(), updated.sentAt(), updated.viewedAt(), updated.viewCount(), updated.decidedAt(),
                updated.signedByName(), updated.customerMessage(), updated.internalNotes(),
                DeliveryTermsState.VOLLEDIG, FreightState.AANGEVULD, BigDecimal.ZERO,
                updated.loadMode(), updated.palletProfile(), updated.maxPalletHeightCm(),
                FreightPricingStrategy.FIXED, null, updated.freightCarrierId(), null,
                DocumentType.CREDITNOTA, updated.invoiceDueDate(), updated.paidAt(), null, updated.goodsShippedAt(),
                lines, List.of(), null, updated.archivedAt(), updated.extraLines(),
                stored.partnerPurchaseOrderId(), stored.partnerSharePct(), false, updated.rawSalesChannel(),
                stored.purpose(), stored.linkedPurchaseOrderId(), SalesPaymentPlan.FULL,
                stored.creditedInvoiceId(), stored.creditReason(), stored.goodsReturnedAt(),
                /* As update settled it: the stored one unless the save sent a number. */
                updated.palletSpillCm(), CarrierMarkup.NONE, null);
    }

    /**
     * On an edit a stored credit line keeps the cost it was written with, an
     * explicit zero included; a line the client adds arrives without one, so
     * withCreditCosts gives it the invoice's snapshot. Whatever cost the
     * client sent is dropped: it was never the client's to decide.
     */
    private static List<SalesOrderLine> storedCreditCosts(List<SalesOrderLine> lines, List<SalesOrderLine> stored) {
        if (lines == null || lines.isEmpty()) return lines;
        Map<Long, SalesOrderLine> storedById = stored == null ? Map.of() : stored.stream()
                .filter(line -> line.id() != null)
                .collect(Collectors.toMap(SalesOrderLine::id, Function.identity(), (left, right) -> left));
        return lines.stream().map(line -> {
            if (line == null) return null;
            SalesOrderLine known = line.id() == null ? null : storedById.get(line.id());
            return line.withUnitCost(known == null ? null : known.unitCostEur());
        }).toList();
    }

    /**
     * The invoiced piece price reads with two decimals, rounded up (3.4205 reads 3,43). A credit price
     * typed as exactly that figure means the invoiced price itself, so the check "Hoogstens …" keeps
     * comparing the exact value and the credit never comes out a speck above the invoice.
     */
    static BigDecimal exactCreditPrice(BigDecimal typed, BigDecimal invoicedUnit) {
        if (typed == null || invoicedUnit == null || typed.compareTo(invoicedUnit) <= 0) return typed;
        return DocumentFormat.cents(invoicedUnit).compareTo(typed) == 0 ? invoicedUnit : typed;
    }

    /** {@link #exactCreditPrice} on every line of a concept credit note that is saved. */
    private SalesOrder withExactCreditPrices(SalesOrder creditNote) {
        if (creditNote.creditedInvoiceId() == null || creditNote.lines().isEmpty()) return creditNote;
        PricedOrder priced = price(creditedOriginal(creditNote));
        Map<Long, PricedOrder.Line> invoiced = priced.lines().stream()
                .filter(line -> line.productId() != null && !line.unavailable() && line.quantity() > 0)
                .collect(Collectors.toMap(PricedOrder.Line::productId, Function.identity(), (left, right) -> left));
        boolean changed = false;
        List<SalesOrderLine> lines = new java.util.ArrayList<>();
        for (SalesOrderLine line : creditNote.lines()) {
            PricedOrder.Line source = line == null || line.unitPriceEur() == null ? null : invoiced.get(line.productId());
            if (source == null) { lines.add(line); continue; }
            BigDecimal exact = exactCreditPrice(Money.unit(line.unitPriceEur()), netUnit(priced, source));
            if (exact.compareTo(Money.unit(line.unitPriceEur())) == 0) { lines.add(line); continue; }
            lines.add(line.withPrice(exact, line.priceSource()));
            changed = true;
        }
        return changed ? creditNote.withLinesAndPallets(lines, creditNote.pallets()) : creditNote;
    }

    /**
     * A line added to a concept credit note takes the cost the invoice wrote, zero on a price
     * correction, and the invoice line's per-piece choice (as a line credited at creation does).
     */
    private SalesOrder withCreditCosts(SalesOrder creditNote) {
        if (creditNote.lines().stream().allMatch(line -> line == null || line.unitCostEur() != null)) return creditNote;
        Map<Long, SalesOrderLine> original = creditedOriginal(creditNote).lines().stream().filter(line -> line.productId() != null)
                .collect(Collectors.toMap(SalesOrderLine::productId, Function.identity(), (left, right) -> left));
        List<SalesOrderLine> lines = creditNote.lines().stream().map(line -> {
            if (line == null || line.unitCostEur() != null) return line;
            SalesOrderLine source = original.get(line.productId());
            BigDecimal cost = creditNote.creditReason() == CreditReason.PRICE_CORRECTION ? BigDecimal.ZERO
                    : source == null ? null : source.stockCostEur() != null ? source.stockCostEur() : source.unitCostEur();
            SalesOrderLine added = source == null || line.id() != null ? line : line.withPerPiece(source.perPiece());
            return cost == null ? added : added.withUnitCost(cost);
        }).toList();
        return creditNote.withLinesAndPallets(lines, List.of());
    }

    /** Runs at creation and on every edit of a concept: caps against the original, positive amounts only. */
    private void validateCreditNoteForSave(SalesOrder creditNote) {
        if (creditNote.creditedInvoiceId() == null)
            throw new BusinessRuleException("Een creditnota hoort bij een factuur");
        if (creditNote.creditReason() == null) throw new BusinessRuleException("Kies een reden voor de creditnota");
        for (SalesExtraLine extra : creditNote.extraLines()) {
            if (extra.total().signum() < 0 || Money.nz(extra.unitPriceEur()).signum() < 0)
                throw new BusinessRuleException("Op een creditnota staan alleen positieve bedragen");
        }
        SalesOrder original = creditedOriginal(creditNote);
        PricedOrder priced = price(original);
        Map<Long, PricedOrder.Line> invoiced = priced.lines().stream()
                .filter(line -> line.productId() != null && !line.unavailable() && line.quantity() > 0)
                .collect(Collectors.toMap(PricedOrder.Line::productId, Function.identity(), (left, right) -> left));
        List<SalesOrder> others = liveCreditNotesOf(original.id()).stream()
                .filter(note -> !Objects.equals(note.id(), creditNote.id())).toList();
        BigDecimal freight = freightCredited(List.of(creditNote), original);
        if (freight.signum() > 0) {
            BigDecimal left = invoicedFreight(priced).subtract(freightCredited(others, original)).max(BigDecimal.ZERO);
            if (freight.compareTo(left) > 0) throw freightOverLeft(original, left);
        }
        Map<Long, Integer> credited = creditedQuantities(others);
        for (SalesOrderLine line : creditNote.lines()) {
            if (line == null || line.productId() == null) continue;
            PricedOrder.Line invoicedLine = invoiced.get(line.productId());
            String product = productLabel(line.productId(), invoicedLine);
            if (invoicedLine == null) throw new BusinessRuleException(product + " staat niet op factuur " + original.numberOrConcept());
            if (line.quantity() < 1) throw new BusinessRuleException("Vul een aantal van minstens 1 in");
            int remaining = Math.max(0, invoicedLine.quantity() - credited.getOrDefault(line.productId(), 0));
            if (line.quantity() > remaining)
                throw new BusinessRuleException("Van " + product + " zijn nog " + remaining + " stuks te crediteren op " + original.numberOrConcept());
            BigDecimal invoicedUnit = netUnit(priced, invoicedLine);
            if (line.unitPriceEur() == null || line.unitPriceEur().signum() <= 0 || Money.unit(line.unitPriceEur()).compareTo(invoicedUnit) > 0)
                throw new BusinessRuleException("De creditprijs per stuk kan niet hoger zijn dan de gefactureerde prijs (€ "
                        + unitText(invoicedUnit) + ")");
        }
        if (creditNote.id() != null) requireWithinCreditCap(original, creditNote);
    }

    /** GECREDITEERD on the original, so its history tells the whole story of its credit notes. */
    void recordCreditedEvent(SalesOrder creditNote, String summary) {
        if (creditNote.creditedInvoiceId() == null) return;
        events.add(new QuoteEvent(null, creditNote.creditedInvoiceId(), QuoteEvent.Type.GECREDITEERD, Instant.now(),
                currentActor().displayName(), false, summary, null));
    }

    private static Map<Long, Integer> creditedQuantities(List<SalesOrder> creditNotes) {
        Map<Long, Integer> credited = new HashMap<>();
        for (SalesOrder note : creditNotes)
            for (SalesOrderLine line : note.lines())
                if (line.productId() != null && !line.isUnavailable()) credited.merge(line.productId(), line.quantity(), Integer::sum);
        return credited;
    }

    /** Freight and handling as the invoice charged them, excl. VAT. */
    private static BigDecimal invoicedFreight(PricedOrder priced) {
        return Money.money(Money.nz(priced.totals().freight()).add(Money.nz(priced.totals().handling())));
    }

    /** What these credit notes give back of the invoice's freight: their own freight lines, by description. */
    private static BigDecimal freightCredited(List<SalesOrder> creditNotes, SalesOrder original) {
        String description = FREIGHT_CREDIT_PREFIX + original.numberOrConcept();
        return Money.money(creditNotes.stream().flatMap(note -> note.extraLines().stream())
                .filter(line -> description.equals(line.description()))
                .map(SalesExtraLine::total).reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    private static BusinessRuleException freightOverLeft(SalesOrder original, BigDecimal left) {
        return new BusinessRuleException("Van de vracht van " + original.numberOrConcept() + " is nog € " + money(left)
                + " excl. btw te crediteren");
    }

    /**
     * The invoiced net unit price: what one piece actually cost the customer
     * after every discount. The line carries its own tier and manual discount;
     * the order tier and the extra discount come off the subtotal, so they are
     * folded in here or a partial credit hands back more than was charged.
     */
    private static BigDecimal netUnit(PricedOrder priced, PricedOrder.Line line) {
        BigDecimal lineUnit = line.netUnitPrice() != null && line.netUnitPrice().signum() > 0 ? Money.unit(line.netUnitPrice())
                : line.quantity() > 0 ? Money.nz(line.net()).divide(BigDecimal.valueOf(line.quantity()), 4, java.math.RoundingMode.HALF_UP)
                : Money.unit(line.unitPrice());
        BigDecimal factor = orderLevelFactor(priced.totals());
        return factor.compareTo(BigDecimal.ONE) == 0 ? lineUnit : Money.unit(lineUnit.multiply(factor));
    }

    /** The share of a line's net that survives the order tier and the extra discount, in the calculator's order. */
    private static BigDecimal orderLevelFactor(PricedOrder.Totals totals) {
        BigDecimal afterTier = BigDecimal.ONE.subtract(Money.nz(totals.orderDiscountPercent()).divide(Money.HUNDRED, 6, java.math.RoundingMode.HALF_UP));
        BigDecimal afterExtra = BigDecimal.ONE.subtract(Money.nz(totals.extraDiscountPercent()).divide(Money.HUNDRED, 6, java.math.RoundingMode.HALF_UP));
        return afterTier.multiply(afterExtra);
    }

    private String productLabel(Long productId, PricedOrder.Line invoicedLine) {
        if (invoicedLine != null && invoicedLine.description() != null) return invoicedLine.description();
        if (productId == null) return "Het product";
        try { return products.get(productId).describe(); } catch (RuntimeException missing) { return "Product " + productId; }
    }

    /** A piece price in a message: two decimals, rounded up, like every amount he reads. */
    private static String unitText(BigDecimal amount) {
        return String.format(java.util.Locale.forLanguageTag("nl-BE"), "%,.2f", DocumentFormat.cents(amount));
    }

    private record ProposalContainerFacts(long id, String number, String name, boolean received, Map<Long, Integer> missing, Map<Long, Integer> damaged) {}

    /** The container the invoice came from, with its receipt shortage per product once it has arrived. */
    private ProposalContainerFacts containerFacts(SalesOrder original) {
        Long purchaseId = original.linkedPurchaseOrderId();
        if (purchaseId == null || purchaseOrders == null || !purchaseOrders.isResolvable()) return null;
        PurchaseOrder container;
        try { container = purchaseOrders.get().get(purchaseId); } catch (NotFoundException gone) { return null; }
        boolean received = container.status() == be.enrosed.sourcing.domain.PurchaseOrderStatus.ONTVANGEN || container.receivedOn() != null;
        Map<Long, Integer> missing = new HashMap<>();
        Map<Long, Integer> damaged = new HashMap<>();
        if (received) for (PurchaseOrderLine line : container.lines()) {
            if (line.productId() == null) continue;
            if (line.missing() > 0) missing.merge(line.productId(), line.missing(), Integer::sum);
            if (line.damaged() > 0) damaged.merge(line.productId(), line.damaged(), Integer::sum);
        }
        return new ProposalContainerFacts(container.id(), container.number(), container.displayName(), received, missing, damaged);
    }

    /** Rechecks an existing draft/open quotation before a document leaves. */
    public void validateForSend(SalesOrder order) {
        validateForSave(order);
        validateCommercialLinesReady(order);
        /* A service ships nothing: no freight to fill in, no pallets to lay out. */
        if (isServiceDocument(order)) return;
        validateLogisticsReady(order);
    }

    /**
     * Drafts may contain temporary zero quantities or products whose selling price still
     * needs a decision. Neither may silently disappear as a zero-value line in a customer PDF.
     */
    private void validateCommercialLinesReady(SalesOrder order) {
        requireActiveProductsWhenExcluded(order);
        boolean arrangementOnly = hasAdvanceAgreement(order);
        boolean websiteRequest = isWebsiteRequest(order);
        boolean hasZeroQuantity = order.lines().stream().anyMatch(line -> !line.isUnavailable() && line.quantity() <= 0);
        if (websiteRequest && hasZeroQuantity
                && order.internalNotes().contains(WEBSITE_CARTON_UNRESOLVED_MARKER)) {
            throw new BusinessRuleException(
                    "Los eerst de aangevraagde dozen met onbekende doosinhoud op voordat je de offerte verstuurt");
        }

        Map<Long, Product> byId = products.list().stream()
                .collect(Collectors.toMap(Product::id, Function.identity()));
        java.time.Instant leftConcept = needsLeftConcept(order, byId) ? leftConcept(order) : null;
        for (SalesOrderLine line : order.lines()) {
            if (line.isUnavailable()) continue;
            if (line.quantity() <= 0) {
                throw new BusinessRuleException(
                        "Vul voor elke offerteregel een positief productaantal in");
            }
            Product product = byId.get(line.productId());
            if (product == null) continue; // validateForSave already reports the missing product.
            BigDecimal effectivePrice = pricing.unitPriceFor(
                    product, order, line.unitPriceEur(), leftConcept);
            if (!arrangementOnly && (effectivePrice == null || effectivePrice.signum() <= 0)) {
                throw new BusinessRuleException(
                        "Vul een geldige stukprijs groter dan 0 EUR in voor " + product.describe());
            }
        }
    }

    private static void requireActiveProductsWhenExcluded(SalesOrder order) {
        if (order.lines().stream().anyMatch(SalesOrderLine::isUnavailable)
                && order.lines().stream().noneMatch(line -> !line.isUnavailable() && line.quantity() > 0))
            throw new BusinessRuleException("Alle producten zijn tijdelijk niet bestelbaar; dit concept kan niet uitgereikt of verstuurd worden");
    }

    void validateForSave(SalesOrder order) {
        if (order == null) {
            throw new BusinessRuleException("Geen offertegegevens meegestuurd");
        }
        if (order.customerId() == null || order.customerId() <= 0) {
            throw new BusinessRuleException("Koppel een geldige klant aan de offerte");
        }
        try {
            customers.get(order.customerId());
        } catch (NotFoundException exception) {
            throw new BusinessRuleException("De gekozen klant bestaat niet meer");
        }
        if (order.countryCode() == null || order.countryCode().isBlank()) {
            throw new BusinessRuleException("Kies een geldig bestemmingsland");
        }
        if (countries.find(order.countryCode()) == null) {
            /* Say which code is the problem: nine times out of ten the customer
               carries a country that Landen & vracht does not ship to yet. */
            throw new BusinessRuleException("Bestemmingsland " + order.countryCode()
                    + " staat niet bij Landen & vracht; voeg het daar toe of pas het land van de klant aan");
        }
        if (order.orderDate() == null || order.validUntil() == null) {
            throw new BusinessRuleException("Orderdatum en geldigheidsdatum zijn verplicht");
        }
        if (order.validUntil().isBefore(order.orderDate())) {
            throw new BusinessRuleException("De geldigheidsdatum kan niet vóór de orderdatum liggen");
        }
        if (order.partnerSharePct() != null
                && (order.partnerSharePct().signum() < 0
                        || order.partnerSharePct().compareTo(new BigDecimal("100")) > 0)) {
            throw new BusinessRuleException("De winstdeling ligt tussen 0 en 100 procent");
        }
        if (order.incoterm() == null || order.incoterm().isBlank()) {
            throw new BusinessRuleException("Incoterm is verplicht");
        }
        requireValidExtraLines(order.extraLines());
        if (order.isCreditNote()) validateCreditNoteForSave(order);
        if (order.markupMode() == null) {
            throw new BusinessRuleException("Kies hoe de opslag wordt berekend");
        }
        requireNonNegative(order.orderMarkupPct(), "Opslagpercentage");
        requirePercentage(order.extraDiscountPct(), "Extra korting");
        requireNonNegative(order.manualFreightEur(), "Handmatige vracht");
        requireNonNegative(order.freightRatePerCbmEur(), "CBM-vrachttarief");

        /* Whatever built this document: it never stores a spill outside 0 to 5 whole centimetres. */
        if (order.palletSpillCm() != null) spillAsked(order.palletSpillCm());
        PalletSpec palletSpec = validatePalletHeight(order);

        Map<Long, Product> byId = products.list().stream()
                .collect(Collectors.toMap(Product::id, Function.identity()));
        Set<Long> seen = new HashSet<>();
        for (SalesOrderLine line : order.lines()) {
            if (line == null || line.productId() == null) {
                throw new BusinessRuleException("Elke offerteregel moet bij een product horen");
            }
            if (!seen.add(line.productId())) {
                throw new BusinessRuleException("Product " + line.productId() + " staat dubbel op de offerte");
            }
            if (!byId.containsKey(line.productId())) {
                throw new BusinessRuleException("Product " + line.productId() + " bestaat niet meer");
            }
            if (line.quantity() < 0) {
                throw new BusinessRuleException("Een productaantal kan niet negatief zijn");
            }
            if (line.isUnavailable() && (line.quantity() != 0 || order.isPartnerDeal() || order.purpose() != SalesPurpose.STANDARD))
                throw new BusinessRuleException("Een uitgesloten product moet nul actieve stuks hebben op een standaarddocument");
            requireNonNegative(line.unitPriceEur(), "Handmatige stukprijs");
            requirePercentage(line.manualDiscountPct(), "Regelkorting");
        }
        validatePallets(order, byId, palletSpec);
    }

    /** Above the base, at most 300 cm: on every pallet type and on the Deense kar (its limit is the same 300 cm). */
    private PalletSpec validatePalletHeight(SalesOrder order) {
        PalletSpec palletSpec = palletSpec(order);
        boolean kar = order.palletProfile().isKar();
        if (order.maxPalletHeightCm() != null) {
            if (order.maxPalletHeightCm().compareTo(palletSpec.baseHeightCm()) <= 0) {
                throw new BusinessRuleException((kar
                        ? "Maximale karhoogte moet hoger zijn dan de bodem van de kar van "
                        : "Maximale pallethoogte moet hoger zijn dan de palletbasis van ")
                                + palletSpec.baseHeightCm().stripTrailingZeros().toPlainString() + " cm");
            }
            if (order.maxPalletHeightCm().compareTo(BigDecimal.valueOf(300)) > 0) {
                throw new BusinessRuleException(kar ? "Maximale karhoogte kan niet hoger zijn dan 300 cm"
                        : "Maximale pallethoogte kan niet hoger zijn dan 300 cm");
            }
        }
        return palletSpec;
    }

    /**
     * Draft autosave may be incomplete while a seller picks a strategy and
     * then types its amount. A quote may only leave once logistics is fully
     * priceable and every shipping carton can be measured.
     */
    private void validateLogisticsReady(SalesOrder order) {
        boolean kar = order.palletProfile().isKar();
        if (order.freight() != FreightState.TE_BEPALEN) {
            if (order.loadMode() == LoadMode.LOOSE_CARTONS
                    && order.freightPricingStrategy() == FreightPricingStrategy.COUNTRY_PALLET) {
                throw new BusinessRuleException(
                        "Kies bij losse dozen vracht per CBM of een vast vrachtbedrag");
            }
            /* Saves never leave a kar on a per-pallet freight (karFreightByHand); never send one that is. */
            if (karFreightByHand(order.palletProfile(), order.freightPricingStrategy()))
                throw new BusinessRuleException(SalesPricingCalculator.KAR_FREIGHT_BY_HAND);
            if (order.freightPricingStrategy() == FreightPricingStrategy.PER_CBM
                    && (order.freightRatePerCbmEur() == null
                        || order.freightRatePerCbmEur().signum() <= 0)) {
                throw new BusinessRuleException("De vracht staat op een m3-tarief zonder bedrag"
                        + " - open Transport & levering en kies een andere vrachtberekening");
            }
            if (order.freightPricingStrategy() == FreightPricingStrategy.FIXED
                    && order.manualFreightEur() == null) {
                throw new BusinessRuleException("Vul het vaste vrachtbedrag in");
            }
        }

        Map<Long, Product> byId = products.list().stream()
                .collect(Collectors.toMap(Product::id, Function.identity()));
        PalletSpec palletSpec = palletSpec(order);
        for (SalesOrderLine line : order.lines()) {
            if (line == null || line.quantity() <= 0) continue;
            Product product = byId.get(line.productId());
            if (product == null) continue; // validateForSave reports the clearer missing-product error.
            if (!hasValidOuterCarton(product.carton())) {
                throw new BusinessRuleException("Vul geldige omdoosafmetingen en stuks per doos in voor "
                        + product.describe());
            }
            if (order.loadMode() == LoadMode.PALLETS
                    && palletCalculator.fit(product.carton(), palletSpec).cartonsPerPallet() <= 0) {
                throw new BusinessRuleException(product.describe() + noFitWords(order));
            }
        }

        if (order.loadMode() == LoadMode.PALLETS && !order.pallets().isEmpty()) {
            Map<Long, Integer> assigned = new HashMap<>();
            for (OrderPallet pallet : order.pallets()) {
                if (pallet.items().isEmpty()) {
                    throw new BusinessRuleException(kar
                            ? "Verwijder lege karren of zet er minstens één doos op"
                            : "Verwijder lege pallets of zet er minstens één doos op");
                }
                for (OrderPallet.Item item : pallet.items()) {
                    assigned.merge(item.productId(), item.cartons(), Integer::sum);
                }
            }
            for (SalesOrderLine line : order.lines()) {
                Product product = byId.get(line.productId());
                if (product == null) continue;
                int ordered = product.carton() == null
                        ? Math.max(0, line.quantity())
                        : product.carton().cartonsFor(line.quantity());
                if (assigned.getOrDefault(line.productId(), 0) != ordered) {
                    throw new BusinessRuleException("Verdeel alle " + ordered
                            + " dozen van " + product.describe() + (kar ? " over de karren" : " over de pallets"));
                }
            }
        }
    }

    /**
     * The document with its hand layout following its lines as they are stored: rounded to their step,
     * or exact on the documents that keep their pieces (SalesLineAvailability.reconcilePallets).
     */
    private SalesOrder withPalletsFollowingLines(SalesOrder order) {
        if (order.pallets().isEmpty()) return order;
        Map<Long, Product> byId = products.list().stream()
                .collect(Collectors.toMap(Product::id, Function.identity(), (left, right) -> left));
        List<OrderPallet> pallets = SalesLineAvailability.reconcilePallets(order.pallets(), order.lines(), byId::get);
        return pallets.equals(order.pallets()) ? order : order.withLinesAndPallets(order.lines(), pallets);
    }

    private void validatePallets(SalesOrder order, Map<Long, Product> byId, PalletSpec palletSpec) {
        /* A loose-carton draft keeps its previous warehouse layout so the
           seller can switch back without rebuilding it. While loose, that
           hidden layout is deliberately ignored and may temporarily be stale. */
        if (order.loadMode() == LoadMode.LOOSE_CARTONS) return;

        Set<Long> productsOnOrder = order.lines().stream()
                .map(SalesOrderLine::productId)
                .collect(Collectors.toSet());
        Map<Long, Integer> assigned = new HashMap<>();
        /* The hand units of a Deense kar are karren: the same rules in kar words. */
        boolean kar = order.palletProfile().isKar();

        for (OrderPallet pallet : order.pallets()) {
            if (pallet == null) {
                throw new BusinessRuleException(kar ? "Een kar mag niet leeg zijn" : "Een pallet mag niet leeg zijn");
            }
            if (pallet.heightCm() != null
                    && BigDecimal.valueOf(pallet.heightCm()).compareTo(palletSpec.baseHeightCm()) < 0) {
                throw new BusinessRuleException(kar ? "Karhoogte kan niet lager zijn dan de bodem van de kar"
                        : "Pallethoogte kan niet lager zijn dan de palletbasis");
            }
            if (pallet.heightCm() != null
                    && BigDecimal.valueOf(pallet.heightCm()).compareTo(palletSpec.maxHeightCm()) > 0) {
                throw new BusinessRuleException((kar ? "Karhoogte kan niet hoger zijn dan " : "Pallethoogte kan niet hoger zijn dan ")
                        + palletSpec.maxHeightCm().stripTrailingZeros().toPlainString() + " cm");
            }
            for (OrderPallet.Item item : pallet.items()) {
                if (item == null || item.productId() <= 0 || item.cartons() <= 0) {
                    throw new BusinessRuleException(kar ? "Elke karregel moet een product en positief aantal dozen hebben"
                            : "Elke palletregel moet een product en positief aantal dozen hebben");
                }
                if (!productsOnOrder.contains(item.productId()) || !byId.containsKey(item.productId())) {
                    Product stray = byId.get(item.productId());
                    throw new BusinessRuleException((stray == null ? "Een verwijderd product" : stray.describe())
                            + (kar ? " staat nog op een kar" : " staat nog op een pallet")
                            + "; haal het eraf of maak de indeling opnieuw");
                }
                assigned.merge(item.productId(), item.cartons(), Integer::sum);
            }
        }

        for (SalesOrderLine line : order.lines()) {
            Product product = byId.get(line.productId());
            int orderedCartons = product.carton() == null
                    ? Math.max(0, line.quantity())
                    : product.carton().cartonsFor(line.quantity());
            if (assigned.getOrDefault(line.productId(), 0) > orderedCartons) {
                throw new BusinessRuleException(
                        "Er staan meer dozen van " + product.describe() + (kar ? " op karren" : " op pallets") + " dan op de offerte");
            }
        }
    }

    private static SalesOrder withCarrier(SalesOrder order, Long freightCarrierId) {
        return new SalesOrder(order.id(), order.number(), order.customerId(), order.countryCode(),
                order.orderDate(), order.validUntil(), order.status(), order.incoterm(),
                order.paymentTerms(), order.notes(), order.markupMode(), order.orderMarkupPct(),
                order.extraDiscountPct(), order.extraDiscountLabel(), order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(), order.decidedAt(),
                order.signedByName(), order.customerMessage(), order.internalNotes(),
                order.deliveryTerms(), order.freight(), order.manualFreightEur(),
                order.loadMode(), order.palletProfile(), order.maxPalletHeightCm(),
                order.freightPricingStrategy(), order.freightRatePerCbmEur(), freightCarrierId,
                order.freightCarrierExtraEur(),
                order.docType(), order.invoiceDueDate(), order.paidAt(), order.sourceQuoteId(),
                order.goodsShippedAt(),
                order.lines(), order.pallets()).carrying(order);
    }

    private static SalesOrder copyWithTerms(SalesOrder order, FreightState freight,
                                            BigDecimal manualFreightEur,
                                            FreightPricingStrategy freightPricingStrategy,
                                            BigDecimal freightRatePerCbmEur,
                                            List<SalesOrderLine> lines) {
        return new SalesOrder(order.id(), order.number(), order.customerId(), order.countryCode(),
                order.orderDate(), order.validUntil(), order.status(), order.incoterm(),
                order.paymentTerms(), order.notes(), order.markupMode(), order.orderMarkupPct(),
                order.extraDiscountPct(), order.extraDiscountLabel(), order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(), order.decidedAt(),
                order.signedByName(), order.customerMessage(), order.internalNotes(),
                order.deliveryTerms(), freight, manualFreightEur,
                order.loadMode(), order.palletProfile(), order.maxPalletHeightCm(),
                freightPricingStrategy, freightRatePerCbmEur, order.freightCarrierId(),
                order.freightCarrierExtraEur(),
                order.docType(), order.invoiceDueDate(), order.paidAt(), order.sourceQuoteId(),
                order.goodsShippedAt(),
                lines, order.pallets()).carrying(order);
    }

    private static FreightPricingStrategy freightStrategyForUpdate(SalesOrder current,
                                                                    SalesOrder changes) {
        if (changes.freightPricingStrategyOrNull() != null) {
            return changes.freightPricingStrategy();
        }
        if (changes.manualFreightEur() != null) return FreightPricingStrategy.FIXED;
        if (current.freightPricingStrategy() == FreightPricingStrategy.FIXED) {
            return FreightPricingStrategy.COUNTRY_PALLET;
        }
        return current.freightPricingStrategy();
    }

    private static boolean hasValidOuterCarton(Carton carton) {
        if (carton == null || carton.piecesPerCarton() <= 0 || carton.dimensions() == null) {
            return false;
        }
        Dimensions size = carton.dimensions();
        return positive(size.lengthCm()) && positive(size.widthCm()) && positive(size.heightCm());
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    private static void requirePercentage(BigDecimal value, String label) {
        if (value != null && (value.signum() < 0 || value.compareTo(BigDecimal.valueOf(100)) > 0)) {
            throw new BusinessRuleException(label + " moet tussen 0 en 100% liggen");
        }
    }

    private static void requireNonNegative(BigDecimal value, String label) {
        if (value != null && value.signum() < 0) {
            throw new BusinessRuleException(label + " kan niet negatief zijn");
        }
    }

    ActorRef currentActor() {
        return actor != null && actor.isResolvable() ? actor.get().current() : ActorRef.SYSTEM;
    }

    /** Audit and order creation share one transaction, so neither can survive the other failing. */
    void recordActivity(SalesOrder order, String summary) {
        recordActivity(ActivityLogService.ACTION_CREATED, order, summary);
    }

    private void recordActivity(String action, SalesOrder order, String summary) {
        if (activity == null || !activity.isResolvable()) return;
        activity.get().record(action, SALES_ORDER_ACTIVITY_TYPE,
                order.id() == null ? null : order.id().toString(), order.numberOrConceptLabel(), summary);
    }

    private void recordActivity(String action, SalesOrder order, String summary,
                                List<ActivityChangeDto> changes) {
        if (activity == null || !activity.isResolvable()) return;
        activity.get().record(action, SALES_ORDER_ACTIVITY_TYPE,
                order.id() == null ? null : order.id().toString(), order.numberOrConceptLabel(), summary, changes);
    }

    private static List<ActivityChangeDto> salesChanges(SalesOrder before, SalesOrder after) {
        ActivityChangeSet changes = ActivityChangeSet.create()
                .add("customerId", "Klant", before.customerId(), after.customerId())
                .add("countryCode", "Land", before.countryCode(), after.countryCode())
                .add("orderDate", "Datum", before.orderDate(), after.orderDate())
                .add("validUntil", "Geldig tot", before.validUntil(), after.validUntil())
                .add("incoterm", "Incoterm", before.incoterm(), after.incoterm())
                .add("paymentTerms", "Betaalvoorwaarden", before.paymentTerms(), after.paymentTerms())
                .add("markupMode", "Margeberekening", before.markupMode(), after.markupMode())
                .add("orderMarkupPct", "Ordermarge", before.orderMarkupPct(), after.orderMarkupPct())
                .add("extraDiscountPct", "Extra korting", before.extraDiscountPct(), after.extraDiscountPct())
                .privateValue("extraDiscountLabel", "Reden extra korting",
                        before.extraDiscountLabel(), after.extraDiscountLabel())
                .add("freight", "Vrachtstatus", before.freight(), after.freight())
                .add("manualFreightEur", "Vrachtbedrag", before.manualFreightEur(), after.manualFreightEur())
                .add("freightPricingStrategy", "Vrachtberekening",
                        before.freightPricingStrategy(), after.freightPricingStrategy())
                .add("freightRatePerCbmEur", "Vrachttarief per m³",
                        before.freightRatePerCbmEur(), after.freightRatePerCbmEur())
                .add("freightCarrierId", "Vervoerder", before.freightCarrierId(), after.freightCarrierId())
                .add("loadMode", "Laadwijze", before.loadMode(), after.loadMode())
                .add("palletProfile", "Pallettype", before.palletProfile(), after.palletProfile())
                /* PalletHeightPicks reads this field's name back: a logged change of it is a height set by hand. */
                .add(PalletHeightPicks.FIELD, "Maximale pallethoogte",
                        before.maxPalletHeightCm(), after.maxPalletHeightCm())
                /* The stored values: an older document that gets its first spill reads "leeg → 2". */
                .add("palletSpillCm", "Spill", before.palletSpillCm(), after.palletSpillCm())
                .add("freightCarrierExtraEur", "Extra vervoerderskost",
                        before.freightCarrierExtraEur(), after.freightCarrierExtraEur())
                .add("palletCount", "Aantal handmatige pallets",
                        before.pallets().size(), after.pallets().size())
                .privateValue("palletLayout", "Handmatige palletindeling",
                        before.pallets(), after.pallets())
                .add("invoiceDueDate", "Vervaldatum", before.invoiceDueDate(), after.invoiceDueDate())
                .add("salesChannel", "Verkoopkanaal", before.salesChannel(), after.salesChannel())
                .add("partnerPurchaseOrderId", "Partnercontainer", before.partnerPurchaseOrderId(), after.partnerPurchaseOrderId())
                .add("partnerSharePct", "Winstdeling partner", before.partnerSharePct(), after.partnerSharePct())
                .add("lineCount", "Aantal productregels", before.lines().size(), after.lines().size())
                .add("pieceCount", "Totaal aantal stuks", totalSalesPieces(before), totalSalesPieces(after))
                .privateValue("notes", "Notitie voor klant", before.notes(), after.notes())
                .privateValue("internalNotes", "Interne notitie", before.internalNotes(), after.internalNotes());
        salesLineChanges(before, after, false).forEach(change ->
                changes.add(change.field(), change.label(), change.beforeValue(), change.afterValue()));
        return changes.build();
    }

    private static List<ActivityChangeDto> freightChanges(SalesOrder before, SalesOrder after) {
        return ActivityChangeSet.create()
                .add("freight", "Vrachtstatus", before.freight(), after.freight())
                .add("manualFreightEur", "Vrachtbedrag", before.manualFreightEur(), after.manualFreightEur())
                .add("freightPricingStrategy", "Vrachtberekening",
                        before.freightPricingStrategy(), after.freightPricingStrategy())
                .add("freightRatePerCbmEur", "Vrachttarief per m³",
                        before.freightRatePerCbmEur(), after.freightRatePerCbmEur())
                .add("freightCarrierId", "Vervoerder", before.freightCarrierId(), after.freightCarrierId())
                .build();
    }

    private static List<ActivityChangeDto> salesLineChanges(
            SalesOrder before, SalesOrder after, boolean deliveryOnly) {
        ActivityChangeSet changes = ActivityChangeSet.create();
        Map<Long, SalesOrderLine> beforeLines = before.lines().stream()
                .filter(line -> line.productId() != null)
                .collect(Collectors.toMap(SalesOrderLine::productId, Function.identity(), (left, right) -> right));
        Map<Long, SalesOrderLine> afterLines = after.lines().stream()
                .filter(line -> line.productId() != null)
                .collect(Collectors.toMap(SalesOrderLine::productId, Function.identity(), (left, right) -> right));
        Set<Long> productIds = new java.util.TreeSet<>();
        productIds.addAll(beforeLines.keySet());
        productIds.addAll(afterLines.keySet());
        for (Long productId : productIds) {
            SalesOrderLine oldLine = beforeLines.get(productId);
            SalesOrderLine newLine = afterLines.get(productId);
            String suffix = " · Product " + productId;
            if (!deliveryOnly) {
                changes.add("line." + productId + ".quantity", "Aantal" + suffix,
                        oldLine == null ? null : oldLine.quantity(), newLine == null ? null : newLine.quantity());
                changes.add("line." + productId + ".unitPrice", "Stukprijs" + suffix,
                        oldLine == null ? null : oldLine.unitPriceEur(), newLine == null ? null : newLine.unitPriceEur());
                changes.add("line." + productId + ".discount", "Korting" + suffix,
                        oldLine == null ? null : oldLine.manualDiscountPct(),
                        newLine == null ? null : newLine.manualDiscountPct());
                changes.add("line." + productId + ".priceSource", "Prijsbron" + suffix,
                        oldLine == null ? null : SalesLinePrices.dutch(oldLine.priceSource()),
                        newLine == null ? null : SalesLinePrices.dutch(newLine.priceSource()));
                changes.add("line." + productId + ".perPiece", "Aantal per stuk" + suffix,
                        oldLine != null && oldLine.countsPerPiece() ? "ja" : null,
                        newLine != null && newLine.countsPerPiece() ? "ja" : null);
            }
            changes.add("line." + productId + ".deliveryWeek", "Levertermijn" + suffix,
                    oldLine == null ? null : oldLine.deliveryWeek(),
                    newLine == null ? null : newLine.deliveryWeek());
        }
        return changes.build();
    }

    private static int totalSalesPieces(SalesOrder order) {
        return order.lines().stream().mapToInt(SalesOrderLine::quantity).sum();
    }

    /** CDI delivers this payload only after the transaction has committed successfully. */
    void fireCreationPush(SalesCreationPushNotifier.Ready ready) {
        if (salesCreationPush != null) salesCreationPush.fire(ready);
    }

    private void fireActivityPush(SalesActivityPushNotifier.Ready ready) {
        if (salesActivityPush != null) salesActivityPush.fire(ready);
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** A free line the seller added and never filled in is dropped, not rejected. */
    static List<SalesExtraLine> keptExtraLines(List<SalesExtraLine> lines) {
        if (lines == null) return List.of();
        return lines.stream()
                .filter(line -> line != null && !line.blank())
                .map(line -> new SalesExtraLine(line.description().strip(), line.quantity(), line.unitPriceEur()))
                .toList();
    }

    /** Every free line needs words the document can print, a quantity and a price. */
    private static void requireValidExtraLines(List<SalesExtraLine> lines) {
        if (lines.size() > 20) {
            throw new BusinessRuleException("Maximaal 20 extra regels per document");
        }
        for (SalesExtraLine line : lines) {
            if (line.description().isBlank()) {
                throw new BusinessRuleException("Geef elke extra regel een omschrijving");
            }
            if (line.description().length() > 120) {
                throw new BusinessRuleException("De omschrijving van een extra regel mag hoogstens 120 tekens lang zijn");
            }
            if (line.quantity() == null || line.quantity().signum() <= 0) {
                throw new BusinessRuleException("Extra regel " + line.description() + " heeft een aantal boven nul nodig");
            }
            if (line.unitPriceEur() == null) {
                throw new BusinessRuleException("Extra regel " + line.description() + " heeft een prijs nodig");
            }
        }
    }

    /**
     * A product sells per its order step (a full carton unless the product says
     * otherwise): every quantity rounds up to that step on save, and the line
     * remembers the step, so a later change on the product never re-prices this
     * document. A line staff set to per piece keeps its quantity and remembers 1.
     * The screen announces the correction; this makes it true no matter which
     * client wrote the order. A price-only correction must not re-round
     * shipped lines when today's carton size changed.
     */
    private List<SalesOrderLine> stepsForEdit(SalesOrder stored, List<SalesOrderLine> lines, boolean round) {
        if (stored.goodsShippedAt() == null) return withOrderSteps(lines, round);
        Map<Long, SalesOrderLine> original = stored.lines().stream()
                .collect(Collectors.toMap(SalesOrderLine::id, Function.identity()));
        List<SalesOrderLine> stepped = new java.util.ArrayList<>(withOrderSteps(lines, round));
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            var prior = line == null ? null : original.get(line.id());
            if (prior != null && Objects.equals(line.productId(), prior.productId())
                    && line.quantity() == prior.quantity() && line.countsPerPiece() == prior.countsPerPiece())
                stepped.set(i, line.withOrderStep(line.quantity(), prior.unitsPerOrderStep()));
        }
        return stepped;
    }

    /** The same remembering without rounding: the preview, and container quotes that keep their pieces until a save. */
    private List<SalesOrderLine> stampOrderSteps(List<SalesOrderLine> lines) {
        return withOrderSteps(lines, false);
    }

    private List<SalesOrderLine> withOrderSteps(List<SalesOrderLine> lines, boolean round) {
        if (lines == null || lines.isEmpty()) return lines;
        Map<Long, Product> byId = products.list().stream()
                .collect(Collectors.toMap(Product::id, Function.identity(), (left, right) -> left));
        return withOrderSteps(lines, byId::get, round);
    }

    /**
     * Each line at its product's step of today, or at 1 where staff chose per piece for the line;
     * a line whose product is gone keeps its quantity and no step.
     */
    static List<SalesOrderLine> withOrderSteps(List<SalesOrderLine> lines, Function<Long, Product> products,
                                               boolean round) {
        if (lines == null || lines.isEmpty()) return lines;
        return lines.stream().map(line -> {
            if (line == null) return null;
            Product product = line.productId() == null ? null : products.apply(line.productId());
            if (product == null) return line.withOrderStep(line.quantity(), null);
            int step = line.countsPerPiece() ? 1 : OrderSteps.unitsPerStep(product);
            return line.withOrderStep(round ? OrderSteps.roundUp(line.quantity(), step) : line.quantity(), step);
        }).toList();
    }

    /**
     * The step each line keeps on a document that does not round: the one stored on the
     * same line, never one a client sent along. A new line has none.
     */
    private static List<SalesOrderLine> withStoredOrderSteps(List<SalesOrderLine> lines, List<SalesOrderLine> stored) {
        if (lines == null || lines.isEmpty()) return lines;
        Map<Long, SalesOrderLine> storedById = stored == null ? Map.of() : stored.stream()
                .filter(line -> line != null && line.id() != null)
                .collect(Collectors.toMap(SalesOrderLine::id, Function.identity(), (left, right) -> left));
        return lines.stream().map(line -> {
            if (line == null) return null;
            SalesOrderLine known = line.id() == null ? null : storedById.get(line.id());
            Integer step = known == null ? null : known.unitsPerOrderStep();
            return Objects.equals(step, line.unitsPerOrderStep()) ? line : line.withOrderStep(line.quantity(), step);
        }).toList();
    }

    /**
     * The per-piece choice each line carries into a save or a preview. Where the document rounds
     * ({@code takesRequest}) the request decides: true or false sets it, a line that says nothing
     * keeps what is stored on the same line (an older screen, the website), and a new line that
     * says nothing is not per piece. A document that keeps exact pieces offers no choice: the
     * stored one stays whatever the request says, a new line has none. Never false on the result.
     */
    static List<SalesOrderLine> withPerPieceChoices(List<SalesOrderLine> lines, List<SalesOrderLine> stored,
                                                    boolean takesRequest) {
        if (lines == null || lines.isEmpty()) return lines;
        Map<Long, SalesOrderLine> storedById = stored == null ? Map.of() : stored.stream()
                .filter(line -> line != null && line.id() != null)
                .collect(Collectors.toMap(SalesOrderLine::id, Function.identity(), (left, right) -> left));
        return lines.stream().map(line -> {
            if (line == null) return null;
            SalesOrderLine known = line.id() == null ? null : storedById.get(line.id());
            /* A line id that now names another product is another line: it starts without a choice. */
            if (known != null && !Objects.equals(known.productId(), line.productId())) known = null;
            Boolean wanted = takesRequest && line.perPiece() != null ? line.perPiece()
                    : known == null ? null : known.perPiece();
            Boolean choice = Boolean.TRUE.equals(wanted) ? Boolean.TRUE : null;
            return Objects.equals(choice, line.perPiece()) ? line : line.withPerPiece(choice);
        }).toList();
    }

    /**
     * Documents that keep their exact pieces, the calculator's exemptions: a partner deal, a
     * container-cost document (every credit note is one) and a part of a delivery split.
     */
    public boolean keepsExactQuantities(SalesOrder order) {
        return order.isCreditNote() || order.isPartnerDeal() || order.markupMode() == MarkupMode.CONTAINER_COST
                || isSplitPriced(order);
    }

    /**
     * The same while {@code changes} are being written onto {@code current}; a save also keeps
     * the pieces of a document that is being tied to a container.
     */
    private boolean keepsExactQuantities(SalesOrder current, SalesOrder changes) {
        MarkupMode markup = changes == null || changes.markupMode() == null ? current.markupMode() : changes.markupMode();
        return current.isCreditNote() || current.isPartnerDeal()
                || changes != null && changes.partnerPurchaseOrderId() != null
                || markup == MarkupMode.CONTAINER_COST
                || isSplitPriced(current);
    }

    private boolean isSplitPriced(SalesOrder order) {
        return splitOrders != null && splitOrders.isResolvable() && splitOrders.get().pricing(order) != null;
    }

    /**
     * Every line remembers what a piece cost us when it was written, so an
     * old quote's margin does not drift with the product's later containers.
     * A line that carries a cost keeps it; one the client sends back without
     * it keeps what was stored; a new one takes the product's cost of today.
     */
    private List<SalesOrderLine> withCostSnapshots(List<SalesOrderLine> lines, List<SalesOrderLine> stored) {
        if (lines == null || lines.isEmpty()) return lines;
        Map<Long, SalesOrderLine> storedById = stored == null ? Map.of() : stored.stream()
                .filter(line -> line.id() != null)
                .collect(Collectors.toMap(SalesOrderLine::id, Function.identity(), (left, right) -> left));
        Map<Long, Product> byId = null;
        List<SalesOrderLine> remembered = new java.util.ArrayList<>();
        for (SalesOrderLine line : lines) {
            if (line == null || line.hasUnitCost()) {
                remembered.add(line);
                continue;
            }
            SalesOrderLine known = line.id() == null ? null : storedById.get(line.id());
            if (known != null && known.hasUnitCost()) {
                remembered.add(line.withUnitCost(known.unitCostEur()));
                continue;
            }
            if (byId == null) {
                byId = products.list().stream().collect(Collectors.toMap(Product::id, Function.identity(), (left, right) -> left));
            }
            Product product = byId.get(line.productId());
            BigDecimal cost = product == null ? null : product.landedCostEur();
            remembered.add(cost == null || cost.signum() <= 0 ? line
                    : line.withUnitCost(cost.setScale(4, java.math.RoundingMode.HALF_UP)));
        }
        return remembered;
    }

    private String nextNumber() {
        return nextNumber(profile().quotePrefix() + "-{jaar}-{nr}", DocumentType.OFFERTE, null);
    }

    /**
     * A concept invoice or credit note carries no number (Emre, 2026-12-10: "Concept facturen mogen geen
     * nummers hebben"): it takes the next one of its series at the moment it leaves concept - issued, marked
     * sent or mailed - inside that same transaction and before anything is rendered, mailed or exported. A
     * document that already has a number (every concept made before this rule) keeps it. The series is the
     * one creation used to pick: a credit note the credit-note journal, a partner deal the container series,
     * every other invoice the invoice series.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public SalesOrder numberOnLeave(SalesOrder document) {
        if (document == null) return document;
        /* Emre, 2026-12-10: the invoice date is the day it leaves, so number and date run in the same order.
           The due date moves along by as many days: the payment term stays what it was. */
        if (document.isClaimDocument() && document.status() == QuoteStatus.CONCEPT) {
            LocalDate today = LocalDate.now();
            if (!today.equals(document.orderDate())) {
                LocalDate before = document.orderDate();
                document = orders.save(document.withLeaveDate(today));
                recordActivity(ActivityLogService.ACTION_UPDATED, document, (document.isCreditNote() ? "Creditnota" : "Factuur")
                        + " gedateerd op de dag van vertrek (was " + before + ")");
            }
        }
        if (!document.awaitsNumber()) return document;
        String number = document.isCreditNote() ? nextCreditNoteNumber()
                : document.isPartnerDeal() ? nextPartnerInvoiceNumber() : nextInvoiceNumber();
        SalesOrder numbered = orders.save(document.withNumber(number));
        recordActivity(ActivityLogService.ACTION_UPDATED, numbered,
                (document.isCreditNote() ? "Creditnota" : "Factuur") + " kreeg nummer " + number + " bij vertrek uit concept");
        return numbered;
    }

    /** Invoices number their own gapless-enough series: F-2026-0001. */
    String nextInvoiceNumber() {
        return nextNumber(profile().invoicePrefix() + "-{jaar}-{nr}", DocumentType.FACTUUR, null);
    }

    /** Container quotes carry their own series, retaining sequence continuity with legacy numbers. */
    private String nextPartnerQuoteNumber() {
        return nextNumber(profile().partnerQuotePattern(), DocumentType.OFFERTE, profile().partnerQuoteNextNumber());
    }

    /** Advance and final invoices share a neutral container series. */
    private String nextPartnerInvoiceNumber() {
        return nextNumber(profile().partnerInvoicePattern(), DocumentType.FACTUUR, profile().partnerInvoiceNextNumber());
    }

    /** Standard and partner credit notes share one journal: CN-2026-0001. */
    private String nextCreditNoteNumber() {
        return nextNumber(profile().creditNotePrefix() + "-{jaar}-{nr}", DocumentType.CREDITNOTA, null);
    }

    private be.enrosed.shared.company.CompanyProfile profile() {
        return companyProfile == null || !companyProfile.isResolvable()
                ? be.enrosed.shared.company.CompanyProfile.empty() : companyProfile.get().get();
    }

    /**
     * The next number in this year's series of quotes or of invoices. The
     * series counts on whatever the letters in front were: change the prefix
     * in settings and the numbering simply carries on under the new one.
     */
    private String nextNumber(String pattern, DocumentType series, Integer floor) {
        orders.lockNumbers();
        int year = LocalDate.now().getYear();
        /* The plain series accept any letters in front, so a changed prefix carries on; a partner
           pattern is matched as written. The document type keeps the series apart: a credit note
           never consumes an invoice number and vice versa. */
        java.util.regex.Pattern matcher = pattern.matches("^[A-Z0-9]+-\\{jaar\\}-\\{nr\\}$")
                ? java.util.regex.Pattern.compile("^[A-Za-z0-9]+-" + year + "-(\\d+)$")
                : NumberSeries.continuingContainerSeries(pattern, year);
        int highest = orders.numbersIncludingDeleted().stream()
                .filter(order -> order.docType() == series)
                .map(SalesRepositories.Orders.ReservedNumber::number)
                .filter(java.util.Objects::nonNull)
                .map(matcher::matcher)
                .filter(java.util.regex.Matcher::matches)
                .mapToInt(hit -> Integer.parseInt(hit.group(1)))
                .max()
                .orElse(0);
        int next = Math.max(highest + 1, floor == null ? 1 : floor);
        return NumberSeries.format(pattern, year, next);
    }
}
