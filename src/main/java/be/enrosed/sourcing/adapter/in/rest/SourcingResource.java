package be.enrosed.sourcing.adapter.in.rest;

import be.enrosed.catalog.adapter.out.document.CartonLabelPdf;
import be.enrosed.sourcing.adapter.out.document.PdfPurchaseRenderer;
import be.enrosed.sourcing.adapter.out.document.PdfPurchasePaymentsRenderer;
import be.enrosed.sourcing.application.PurchaseInvoiceService;
import be.enrosed.sourcing.application.PurchaseOrderService;
import be.enrosed.sourcing.application.PurchaseSupplierCreditService;
import be.enrosed.sourcing.application.ReceiptIssues;
import be.enrosed.sourcing.application.SupplierService;
import be.enrosed.sourcing.domain.LandedCost;
import be.enrosed.sourcing.domain.ContainerType;
import be.enrosed.sourcing.domain.PurchaseOrder;
import be.enrosed.sourcing.domain.PurchaseDocument;
import be.enrosed.sourcing.domain.PurchasePayment;
import be.enrosed.sourcing.domain.PurchaseReconciliation;
import be.enrosed.sourcing.domain.PurchaseCostLabels;
import be.enrosed.sourcing.domain.Supplier;
import be.enrosed.sourcing.tracking.ArrivalPlanStore;
import be.enrosed.sourcing.tracking.ContainerTrackingService;
import be.enrosed.sourcing.tracking.TrackingDateSync;
import be.enrosed.sourcing.tracking.bill.BillOfLadingService;
import be.enrosed.shared.security.AdminIdentityProvider;
import be.enrosed.shared.security.ActorRef;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@Path("/api")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
public class SourcingResource {

    private final SupplierService suppliers;
    private final PurchaseOrderService purchaseOrders;
    private final PdfPurchaseRenderer purchasePdf;
    @jakarta.inject.Inject PdfPurchasePaymentsRenderer paymentsPdf;
    @jakarta.inject.Inject be.enrosed.sourcing.adapter.out.document.PdfPurchaseInspectionRenderer inspectionPdf;
    @jakarta.inject.Inject be.enrosed.catalog.application.CartonBarcodeService cartonBarcodes;
    @jakarta.inject.Inject PurchaseSupplierCreditService supplierCredits;
    @jakarta.inject.Inject PurchaseInvoiceService invoices;
    @jakarta.inject.Inject ArrivalPlanStore arrivals;
    @jakarta.inject.Inject ContainerTrackingService tracking;
    @jakarta.inject.Inject TrackingDateSync trackingDates;
    @jakarta.inject.Inject BillOfLadingService billsOfLading;

    public SourcingResource(SupplierService suppliers, PurchaseOrderService purchaseOrders,
                            PdfPurchaseRenderer purchasePdf) {
        this.suppliers = suppliers;
        this.purchaseOrders = purchaseOrders;
        this.purchasePdf = purchasePdf;
    }

    /** Every payment on every container from a day on: what left the bank for purchasing. */
    @GET
    @be.enrosed.shared.http.ListETag
    @Path("/purchase-payments")
    public List<PurchaseOrderService.PaymentRow> purchasePayments(@QueryParam("from") String from) {
        return purchaseOrders.paymentsSince(from == null || from.isBlank() ? null : java.time.LocalDate.parse(from.strip()));
    }

    /** freightViaSupplier: CIF or not; absent, a supplier quoting CIF or CFR starts the container as CIF. */
    public record CreatePurchaseOrder(long supplierId, BigDecimal cnyToUsd, BigDecimal usdToEur,
                                      BigDecimal defaultDutyRatePct, ContainerType containerType,
                                      Boolean freightViaSupplier) {
        /** Compatibility for callers written before a container could be CIF. */
        public CreatePurchaseOrder(long supplierId, BigDecimal cnyToUsd, BigDecimal usdToEur,
                                   BigDecimal defaultDutyRatePct, ContainerType containerType) {
            this(supplierId, cnyToUsd, usdToEur, defaultDutyRatePct, containerType, null);
        }
    }

    public record PurchaseOrderView(PurchaseOrder order, LandedCost costing,
                                    List<PurchaseOrderService.CartonAdjustment> adjustments,
                                    PurchaseCostLabels costLabels,
                                    /** Who is owed what: supplier, road, and our own share. */
                                    PurchaseOrderService.Payable payable,
                                    /** What the order waits on from us, in words; empty when nothing. */
                                    List<String> attention,
                                    /** Durable shortage/damage totals for this received order. */
                                    PurchaseOrderService.ReceiptVarianceTotals receiptVariance,
                                    /** Immutable server-owned creator; null on historical rows. */
                                    ActorRef createdBy,
                                    java.time.Instant createdAt,
                                    /** Damage and shortages on this container: at receipt and reported afterwards. */
                                    List<PurchaseOrderService.ReceiptReport> receiptReports,
                                    PurchaseReconciliation reconciliation,
                                    /** What the supplier owes on this container ("Tegoed leverancier"); never null. */
                                    List<PurchaseSupplierCreditService.CreditView> supplierCredits,
                                    /** Credits of other containers paid as a supplier payment on this one; never null. */
                                    List<PurchaseSupplierCreditService.CreditOffsetView> creditOffsets,
                                    /** The container's invoices with the payments that belong to them; never null. */
                                    List<PurchaseInvoiceService.PurchaseInvoiceView> invoices,
                                    /** Invoice files no invoice holds yet ("Gegevens invullen"); never null. */
                                    List<PurchaseInvoiceService.InvoiceFileView> invoiceFiles,
                                    /** The arrival set by hand: the container's hour, by hand or not, the warehouse day and hour; never null. */
                                    ArrivalPlanStore.View arrival) {
        public PurchaseOrderView {
            supplierCredits = supplierCredits == null ? List.of() : supplierCredits;
            creditOffsets = creditOffsets == null ? List.of() : creditOffsets;
            invoices = invoices == null ? List.of() : invoices;
            invoiceFiles = invoiceFiles == null ? List.of() : invoiceFiles;
            arrival = arrival == null ? ArrivalPlanStore.View.of(null) : arrival;
        }
        /** Compatibility for callers written before the arrival by hand. */
        public PurchaseOrderView(PurchaseOrder order, LandedCost costing,
                                 List<PurchaseOrderService.CartonAdjustment> adjustments,
                                 PurchaseCostLabels costLabels, PurchaseOrderService.Payable payable,
                                 List<String> attention, PurchaseOrderService.ReceiptVarianceTotals receiptVariance,
                                 ActorRef createdBy, java.time.Instant createdAt,
                                 List<PurchaseOrderService.ReceiptReport> receiptReports,
                                 PurchaseReconciliation reconciliation,
                                 List<PurchaseSupplierCreditService.CreditView> supplierCredits,
                                 List<PurchaseSupplierCreditService.CreditOffsetView> creditOffsets,
                                 List<PurchaseInvoiceService.PurchaseInvoiceView> invoices,
                                 List<PurchaseInvoiceService.InvoiceFileView> invoiceFiles) {
            this(order, costing, adjustments, costLabels, payable, attention, receiptVariance, createdBy, createdAt,
                    receiptReports, reconciliation, supplierCredits, creditOffsets, invoices, invoiceFiles, null);
        }
        /** Compatibility for callers written before containers had invoices. */
        public PurchaseOrderView(PurchaseOrder order, LandedCost costing,
                                 List<PurchaseOrderService.CartonAdjustment> adjustments,
                                 PurchaseCostLabels costLabels, PurchaseOrderService.Payable payable,
                                 List<String> attention, PurchaseOrderService.ReceiptVarianceTotals receiptVariance,
                                 ActorRef createdBy, java.time.Instant createdAt,
                                 List<PurchaseOrderService.ReceiptReport> receiptReports,
                                 PurchaseReconciliation reconciliation,
                                 List<PurchaseSupplierCreditService.CreditView> supplierCredits,
                                 List<PurchaseSupplierCreditService.CreditOffsetView> creditOffsets) {
            this(order, costing, adjustments, costLabels, payable, attention, receiptVariance, createdBy, createdAt,
                    receiptReports, reconciliation, supplierCredits, creditOffsets, List.of(), List.of());
        }
        /** Compatibility for callers written before supplier credits. */
        public PurchaseOrderView(PurchaseOrder order, LandedCost costing,
                                 List<PurchaseOrderService.CartonAdjustment> adjustments,
                                 PurchaseCostLabels costLabels, PurchaseOrderService.Payable payable,
                                 List<String> attention, PurchaseOrderService.ReceiptVarianceTotals receiptVariance,
                                 ActorRef createdBy, java.time.Instant createdAt,
                                 List<PurchaseOrderService.ReceiptReport> receiptReports,
                                 PurchaseReconciliation reconciliation) {
            this(order, costing, adjustments, costLabels, payable, attention, receiptVariance,
                    createdBy, createdAt, receiptReports, reconciliation, List.of(), List.of());
        }
        public PurchaseOrderView(PurchaseOrder order, LandedCost costing,
                                 List<PurchaseOrderService.CartonAdjustment> adjustments,
                                 PurchaseCostLabels costLabels, PurchaseOrderService.Payable payable,
                                 List<String> attention, PurchaseOrderService.ReceiptVarianceTotals receiptVariance,
                                 ActorRef createdBy, java.time.Instant createdAt,
                                 List<PurchaseOrderService.ReceiptReport> receiptReports) {
            this(order, costing, adjustments, costLabels, payable, attention, receiptVariance,
                    createdBy, createdAt, receiptReports, null);
        }
        /** Compatibility for callers written before the dossier listed its complaints. */
        public PurchaseOrderView(PurchaseOrder order, LandedCost costing,
                                 List<PurchaseOrderService.CartonAdjustment> adjustments,
                                 PurchaseCostLabels costLabels, PurchaseOrderService.Payable payable,
                                 List<String> attention, PurchaseOrderService.ReceiptVarianceTotals receiptVariance,
                                 ActorRef createdBy, java.time.Instant createdAt) {
            this(order, costing, adjustments, costLabels, payable, attention, receiptVariance, createdBy, createdAt,
                    List.of());
        }
    }

    /* ------------------------------------------------------ leveranciers */

    @GET
    @be.enrosed.shared.http.ListETag
    @Path("/suppliers")
    public List<Supplier> listSuppliers() {
        return suppliers.list();
    }

    @POST
    @Path("/suppliers")
    public Response createSupplier(Supplier supplier) {
        return Response.status(Response.Status.CREATED).entity(suppliers.save(supplier)).build();
    }

    @PUT
    @Path("/suppliers/{id}")
    public Supplier updateSupplier(@PathParam("id") long id, Supplier supplier) {
        suppliers.get(id);
        return suppliers.save(supplier.withId(id));
    }

    @DELETE
    @Path("/suppliers/{id}")
    public Response deleteSupplier(@PathParam("id") long id) {
        suppliers.delete(id);
        return Response.noContent().build();
    }

    @GET
    @Path("/suppliers/{id}/usage")
    public Map<String, Long> supplierUsage(@PathParam("id") long id) {
        return Map.of("products", suppliers.productCount(id), "costs", suppliers.costCount(id));
    }

    /* ------------------------------------------------------ inkooporders */

    /**
     * Every container with its view. The products, the invoices and the
     * invoice files are read once for the whole list, not once per container:
     * Kosten &amp; bank reads this list too.
     */
    @GET
    @be.enrosed.shared.http.ListETag
    @Path("/purchase-orders")
    public List<PurchaseOrderView> listPurchaseOrders() {
        List<PurchaseOrder> orders = purchaseOrders.list();
        Map<Long, be.enrosed.catalog.domain.Product> products = purchaseOrders.productsForOrders(orders);
        List<be.enrosed.sourcing.domain.PurchaseInvoice> allInvoices = invoices == null ? List.of() : invoices.all();
        Map<Long, List<be.enrosed.sourcing.domain.PurchaseInvoice>> invoicesByOrder = allInvoices.stream()
                .collect(java.util.stream.Collectors.groupingBy(be.enrosed.sourcing.domain.PurchaseInvoice::orderId));
        Map<Long, List<PurchaseDocument>> invoiceDocsByOrder = invoices == null ? Map.of()
                : invoices.invoiceDocuments(allInvoices).stream().collect(java.util.stream.Collectors.groupingBy(
                        PurchaseDocument::orderId));
        Map<Long, ArrivalPlanStore.Plan> plans = arrivals == null ? Map.of() : arrivals.all();
        /* Suppliers, payments, receipt movements and supplier credits once for the whole list (erp-traag.md O1). */
        ListReads reads = new ListReads(suppliers.list().stream().filter(supplier -> supplier.id() != null)
                .collect(java.util.stream.Collectors.toMap(Supplier::id, supplier -> supplier, (left, right) -> left)),
                purchaseOrders.listReads(), supplierCredits == null ? null : supplierCredits.listViews());
        return orders.stream()
                .map(order -> view(order, purchaseOrders.calculate(order, products), List.of(),
                        invoicesByOrder.getOrDefault(order.id(), List.of()),
                        invoiceDocsByOrder.getOrDefault(order.id(), List.of()), products,
                        plans.getOrDefault(order.id(), ArrivalPlanStore.Plan.NONE), reads))
                .toList();
    }

    /** The list's shared reads; every lookup falls back to its own read for what is not in them. */
    private record ListReads(Map<Long, Supplier> suppliers, PurchaseOrderService.ListReads purchase,
                             PurchaseSupplierCreditService.ListViews credits) {}

    /** Historical damaged and short receipts, with stable purchase-value metrics. */
    @GET
    @Path("/purchase-orders/receipt-variances")
    public PurchaseOrderService.ReceiptVarianceReport receiptVariances(
            @QueryParam("from") String from,
            @QueryParam("to") String to,
            @QueryParam("supplierId") Long supplierId,
            @QueryParam("productId") Long productId,
            @QueryParam("orderId") Long orderId) {
        return purchaseOrders.receiptVariances(dateFilter(from, "Begindatum"),
                dateFilter(to, "Einddatum"), supplierId, productId, orderId);
    }

    /** Earlier containers on which this product arrived short or damaged, newest first; one supplier's when given. */
    @GET
    @Path("/purchase-orders/receipt-issues")
    public List<ReceiptIssues.ReceiptIssue> receiptIssues(@QueryParam("productId") long productId,
                                                          @QueryParam("excludeOrderId") Long excludeOrderId,
                                                          @QueryParam("supplierId") Long supplierId) {
        return purchaseOrders.receiptIssuesFor(productId, excludeOrderId, supplierId);
    }

    @GET
    @Path("/purchase-orders/{id}")
    public PurchaseOrderView getPurchaseOrder(@PathParam("id") long id) {
        PurchaseOrder order = purchaseOrders.get(id);
        return view(order, purchaseOrders.calculate(order), List.of());
    }

    @GET
    @Path("/purchase-orders/{id}/reconciliation")
    public PurchaseReconciliation purchaseReconciliation(@PathParam("id") long id) {
        return purchaseOrders.reconciliation(id);
    }

    @GET
    @Path("/purchase-orders/{id}/payments/pdf")
    @Produces("application/pdf")
    public Response purchasePaymentsPdf(@PathParam("id") long id) {
        PurchaseOrder order = purchaseOrders.get(id);
        Supplier supplier = order.supplierId() == null ? null : suppliers.find(order.supplierId());
        List<PurchasePayment> recorded = purchaseOrders.payments(id);
        var document = paymentsPdf.render(order, supplier, purchaseOrders.reconciliation(order,
                purchaseOrders.calculate(order), recorded), recorded);
        return Response.ok(document.content()).header("Content-Disposition",
                "attachment; filename=\"" + document.filename() + "\"")
                .header("Cache-Control", "no-store").build();
    }

    @POST
    @Path("/purchase-orders")
    public Response createPurchaseOrder(CreatePurchaseOrder request) {
        PurchaseOrder created = purchaseOrders.create(request.supplierId(), request.cnyToUsd(),
                request.usdToEur(), request.defaultDutyRatePct(), request.containerType(),
                request.freightViaSupplier());
        return Response.status(Response.Status.CREATED)
                .entity(view(created, purchaseOrders.calculate(created), List.of()))
                .build();
    }

    /**
     * The form save. {@code stepBack=true} is sent only by the explicit
     * "Status terugzetten" step; an ordinary save with an earlier status is
     * an outdated screen and is refused.
     */
    @PUT
    @Path("/purchase-orders/{id}")
    public PurchaseOrderView updatePurchaseOrder(@PathParam("id") long id,
                                                 @QueryParam("stepBack") @DefaultValue("false") boolean stepBack,
                                                 PurchaseOrder order) {
        PurchaseOrderService.UpdateResult result = purchaseOrders.update(id, order, stepBack);
        return view(result.order(), purchaseOrders.calculate(result.order()), result.adjustments());
    }

    /**
     * The arrival by hand: the container's day and hour at the port (the order's expected arrival), and the day and
     * hour at the place it is unloaded at; since 2026-11-16 also the departure day, by hand. followTracking gives the
     * container's day back to track & trace, which applies the date it gave last when that is still fresh. A new
     * departure day lets tracking check at once, as taking over a bill of lading does. Answers the order as it
     * stands after that.
     */
    @PUT
    @Path("/purchase-orders/{id}/arrival")
    public PurchaseOrderView setArrival(@PathParam("id") long id, ArrivalPlanStore.Request request) {
        /* No read of the order before the write: outside a transaction this request would keep the order as it
           read it first, and answer with the day from before (TrackingDateSync.reread says the same). */
        ArrivalPlanStore.Result result = arrivals.set(id, request);
        /* The stored carrier date is judged against the order as it stands now, also against a new departure day;
           no source is asked. */
        if (result.followed() || result.departureChanged()) tracking.adoptStoredDates(id);
        if (!result.departureChanged()) return currentView(id);
        /* The departure day is the anchor of the voyage tests: the refusal of the last date check, the ship's port
           calls cut at the old day and an arrival that only counts with the new day would otherwise stay until the
           next scheduled check, up to six hours later. */
        try {
            tracking.refresh(id);
        } catch (RuntimeException ignored) {
            /* The day is saved; the check is a courtesy. A busy or cooled-down check asks nothing and the scheduled
               one finishes it; a check that fails, or an order without track & trace (404), must not fail this
               answer either. */
        }
        /* Not currentView(id): the check reads the orders outside a transaction before its date sync writes, so a
           plain read in this request would answer the dates from before (the trap TrackingDateSync.reread names). */
        PurchaseOrder order = trackingDates.reread(id)
                .orElseThrow(() -> new be.enrosed.shared.NotFoundException("Inkooporder", id));
        return view(order, purchaseOrders.calculate(order), List.of());
    }

    /**
     * Track &amp; trace from the bill of lading: what the bills in the order's dossier say (container, bill number,
     * ship and voyage, ports, on-board day) and what taking each of them over would change. Reads stored documents
     * only; no source is asked.
     */
    @GET
    @Path("/purchase-orders/{id}/bill-of-lading")
    public BillOfLadingService.Overview billOfLading(@PathParam("id") long id) {
        return billsOfLading.overview(id);
    }

    /**
     * Takes one bill over (reference, departure day, the bill's ship and the ship link), lets tracking check at
     * once, and answers the order as it stands after that check.
     */
    @POST
    @Path("/purchase-orders/{id}/bill-of-lading")
    public PurchaseOrderView applyBillOfLading(@PathParam("id") long id, BillOfLadingService.ApplyRequest request) {
        billsOfLading.apply(id, request);
        try {
            tracking.refresh(id);
        } catch (RuntimeException ignored) {
            /* The bill is taken over; the check is a courtesy. The reference may still be one the tracker cannot
               follow (it answers 404 then), and a source that fails must not fail this answer: the scheduled
               check comes by anyway. */
        }
        /* Not currentView(id): the check reads the orders outside a transaction before its date sync writes, so a
           plain read in this request would answer the dates from before (the trap TrackingDateSync.reread names).
           Read in its own transaction, the order carries the departure and the arrival the check just wrote. */
        PurchaseOrder order = trackingDates.reread(id)
                .orElseThrow(() -> new be.enrosed.shared.NotFoundException("Inkooporder", id));
        return view(order, purchaseOrders.calculate(order), List.of());
    }

    /** A partner comes in, the deal changes, or the partner leaves; the container carries the settings itself. */
    @PUT
    @Path("/purchase-orders/{id}/partner")
    public PurchaseOrderView setPartner(@PathParam("id") long id, PurchaseOrderService.PartnerRequest request) {
        PurchaseOrder saved = purchaseOrders.setPartner(id, request);
        return view(saved, purchaseOrders.calculate(saved), List.of());
    }

    /**
     * The calculation for an order as it stands on screen, without saving:
     * the editor keeps a draft and only writes on Opslaan, but the figures
     * must follow every keystroke.
     */
    @POST
    @Path("/purchase-orders/{id}/preview")
    public PurchaseOrderView previewPurchaseOrder(@PathParam("id") long id, PurchaseOrder order) {
        PurchaseOrder stored = purchaseOrders.get(id);
        /* The supplier link on the lines is server-owned: the draft shows what its next save would store. */
        PurchaseOrder draft = purchaseOrders.withServerSupplierLinks(withServerMetadata(order, id, stored), stored);
        return view(draft, purchaseOrders.calculate(draft), List.of());
    }

    private static PurchaseOrder withServerMetadata(PurchaseOrder o, long id, PurchaseOrder stored) {
        ActorRef createdBy = stored.createdBy();
        java.time.Instant createdAt = stored.createdAt();
        return new PurchaseOrder(id, o.number(), o.alias(), o.supplierId(), o.orderDate(), o.status(),
                o.containerType(), o.cnyToUsd(), o.usdToEurGoods(), o.usdToEurTransport(), o.freightUsd(),
                o.originCosts(), o.originCurrency(), o.destinationCostsEur(), o.defaultDutyRatePct(),
                o.extraRevenueEur(), o.allocFreight(), o.allocOrigin(), o.allocDestination(), o.allocExtra(),
                o.departurePort(), o.destinationPort(), o.receivingLocationId(), o.groupVariants(),
                o.expectedArrival(), o.receivedOn(), o.paidTotalEur(), o.stockBooked(), o.paymentTerms(),
                o.shippedOn(), o.trackingReference(), createdBy, createdAt, o.notes(), o.lines())
                .withInspectionCost(o.inspectionCostEur())
                .withOtherCosts(o.otherCosts())
                /* The screen's draft keeps what it was given: the partner and the key for the separate costs. */
                .withPartner(o.partnerCustomerId(), o.partnerCostPct(), o.partnerSharePct())
                .withSeparateAllocation(o.allocSeparate())
                .withPaymentSplit(o.payPctOrdered(), o.payPctShipped(), o.payPctArrived())
                .withFreightViaSupplier(o.freightViaSupplier())
                /* Server-owned: the draft never sets it, the stored container does. */
                .withInspectionViaSupplier(stored.inspectionViaSupplier());
    }

    @DELETE
    @Path("/purchase-orders/{id}")
    public Response deletePurchaseOrder(@PathParam("id") long id) {
        purchaseOrders.delete(id);
        return Response.noContent().build();
    }

    /** Off the working list, into the archive tab; nothing else changes. */
    @POST
    @Path("/purchase-orders/{id}/archive")
    public PurchaseOrderView archivePurchaseOrder(@PathParam("id") long id) {
        PurchaseOrder order = purchaseOrders.archive(id);
        return view(order, purchaseOrders.calculate(order), List.of());
    }

    @POST
    @Path("/purchase-orders/{id}/unarchive")
    public PurchaseOrderView unarchivePurchaseOrder(@PathParam("id") long id) {
        PurchaseOrder order = purchaseOrders.unarchive(id);
        return view(order, purchaseOrders.calculate(order), List.of());
    }

    /**
     * The calculation as a PDF.
     *
     * @param showRevenue whether the desired extra revenue appears as its own
     *                    line on the sheet. Off by default: the sheet is then
     *                    safe to show, and the total still holds. The screen
     *                    sends an explicit choice here.
     * @param layout      LANDSCAPE keeps the historical wide calculation;
     *                    PORTRAIT is the compact purchase-order read copy.
     *                    Missing means LANDSCAPE for existing clients.
     * @param audience    SUPPLIER selects the minimal supplier contract and
     *                    requires PORTRAIT. INTERNAL and STANDARD keep the
     *                    existing layout/showRevenue behaviour. Missing keeps
     *                    the historical STANDARD behaviour.
     * @param showSupplier whether the supplier block appears on the normal
     *                     portrait export; ignored for other contracts.
     * @param showPrices whether product prices and their totals appear on the
     *                   normal portrait export; ignored for other contracts.
     * @param showEur whether a subtle euro equivalent appears below a foreign
     *                agreed product price, using the pinned goods rate.
     * @param eurOnly whether agreed product prices and their order total are
     *                printed exclusively in euro, using the pinned goods rate.
     * @param showFreight legacy option retained for compatible clients; the
     *                    portrait export no longer prints separate cost legs.
     * @param includeFreight legacy option retained for compatible clients;
     *                       separate freight totals are always suppressed.
     * @param includeEnrosedCost adds one total landed-cost column to the
     *                           standard portrait layout. Purchase, origin,
     *                           freight, duty, destination and internal costs
     *                           remain folded into that EUR amount.
     * @param includeUnitPrice whether the agreed price per piece appears on
     *                         the standard portrait export; totals remain
     *                         available when this column is hidden.
     * @param includeEnrosedUnitCost adds the complete allocated cost per
     *                               ordered piece through delivery, without
     *                               exposing the individual cost components.
     * @param showPaymentTerms whether the agreed payment term appears in the
     *                         standard portrait order facts.
     * @param showOuterCarton whether outer-carton dimensions and quantity are
     *                        included in standard portrait product details.
     * @param showBarcode whether product and packaging barcodes are included
     *                    in standard portrait product details.
     * @param design {@code v1} for the classic design of before 2026-11-18 ("Klassiek");
     *               anything else, or nothing, prints the current design.
     */
    @GET
    @Path("/purchase-orders/{id}/pdf")
    @Produces("application/pdf")
    public Response purchasePdf(@PathParam("id") long id,
                                @QueryParam("showRevenue") @DefaultValue("false") boolean showRevenue,
                                @QueryParam("layout") @DefaultValue("LANDSCAPE") String layout,
                                @QueryParam("audience") String audience,
                                @QueryParam("showSupplier") @DefaultValue("false") boolean showSupplier,
                                @QueryParam("showPrices") @DefaultValue("false") boolean showPrices,
                                @QueryParam("showEur") @DefaultValue("false") boolean showEur,
                                @QueryParam("eurOnly") @DefaultValue("false") boolean eurOnly,
                                @QueryParam("showFreight") @DefaultValue("false") boolean showFreight,
                                @QueryParam("includeFreight") @DefaultValue("false") boolean includeFreight,
                                @QueryParam("includeEnrosedCost") @DefaultValue("false")
                                boolean includeEnrosedCost,
                                @QueryParam("includeUnitPrice") @DefaultValue("false")
                                boolean includeUnitPrice,
                                @QueryParam("includeEnrosedUnitCost") @DefaultValue("false")
                                boolean includeEnrosedUnitCost,
                                @QueryParam("showPaymentTerms") @DefaultValue("false")
                                boolean showPaymentTerms,
                                @QueryParam("showOuterCarton") @DefaultValue("false")
                                boolean showOuterCarton,
                                @QueryParam("showBarcode") @DefaultValue("false")
                                boolean showBarcode,
                                @QueryParam("showSeparateCosts") @DefaultValue("true")
                                boolean showSeparateCosts,
                                @QueryParam("design") String design) {
        PdfPurchaseRenderer.Layout resolvedLayout = PdfPurchaseRenderer.Layout.parse(layout);
        PdfPurchaseRenderer.Audience resolvedAudience =
                PdfPurchaseRenderer.Audience.parse(audience);
        resolvedAudience.validate(resolvedLayout);
        PurchaseOrder order = purchaseOrders.get(id);
        Supplier supplier = order.supplierId() == null ? null : suppliers.find(order.supplierId());
        LandedCost costing = purchaseOrders.calculate(order);

        var recorded = purchaseOrders.payments(id);
        PdfPurchaseRenderer.Document document = purchasePdf.render(
                order, costing, supplier, showRevenue,
                recorded,
                purchaseOrders.payable(order, costing,
                        supplier == null ? null : supplier.incoterm()),
                resolvedLayout, resolvedAudience,
                new PdfPurchaseRenderer.PdfOptions(showSupplier, showPrices, showEur, eurOnly,
                        showFreight, includeFreight, includeEnrosedCost, includeUnitPrice,
                        includeEnrosedUnitCost, showPaymentTerms, showOuterCarton, showBarcode,
                        showSeparateCosts), purchaseOrders.reconciliation(order, costing, recorded),
                /* design=v1 prints the classic design of before 2026-11-18; without it, the current one. */
                PdfPurchaseRenderer.Design.parse(design));

        return Response.ok(document.content())
                .header("Content-Disposition",
                        "attachment; filename=\"" + document.filename() + "\"")
                .build();
    }

    /** Java-call compatibility for callers predating the design choice: the current design. */
    public Response purchasePdf(long id, boolean showRevenue, String layout, String audience,
                                boolean showSupplier, boolean showPrices, boolean showEur,
                                boolean eurOnly, boolean showFreight, boolean includeFreight,
                                boolean includeEnrosedCost, boolean includeUnitPrice,
                                boolean includeEnrosedUnitCost, boolean showPaymentTerms,
                                boolean showOuterCarton, boolean showBarcode,
                                boolean showSeparateCosts) {
        return purchasePdf(id, showRevenue, layout, audience, showSupplier, showPrices,
                showEur, eurOnly, showFreight, includeFreight, includeEnrosedCost,
                includeUnitPrice, includeEnrosedUnitCost, showPaymentTerms,
                showOuterCarton, showBarcode, showSeparateCosts, null);
    }

    /** This order's carton labels and artwork, with the number of stickers needed per product. */
    @GET
    @Path("/purchase-orders/{id}/carton-labels.pdf")
    @Produces({"application/pdf", "application/zip"})
    public Response cartonLabelsPdf(@PathParam("id") long id, @QueryParam("format") String format) {
        PurchaseOrder order = purchaseOrders.get(id);
        java.util.Map<Long, Integer> pieces = new java.util.LinkedHashMap<>();
        for (var line : order.lines()) {
            if (line != null && line.productId() != null) pieces.merge(line.productId(), line.ordered(), Integer::sum);
        }
        CartonLabelPdf.Format selected = CartonLabelPdf.Format.parse(format);
        String extension = selected == CartonLabelPdf.Format.ZIP ? "zip" : "pdf";
        return Response.ok(cartonBarcodes.labels(pieces, selected), "application/" + extension)
                .header("Cache-Control", "private, no-store")
                .header("Content-Disposition", "attachment; filename=\"carton-labels-" + id + "." + extension + "\"")
                .build();
    }

    /** Inspector-facing worksheet: no costing calculation or payment ledger enters the export. */
    @GET
    @Path("/purchase-orders/{id}/inspection.pdf")
    @Produces("application/pdf")
    public Response inspectionPdf(@PathParam("id") long id,
            @QueryParam("language") @DefaultValue("EN") String language,
            @QueryParam("includePhotos") @DefaultValue("true") boolean includePhotos,
            @QueryParam("includeSupplierAgreements") @DefaultValue("true") boolean includeSupplierAgreements,
            @QueryParam("includeCartonSheets") @DefaultValue("true") boolean includeCartonSheets) {
        var resolvedLanguage = be.enrosed.sourcing.adapter.out.document.PdfPurchaseInspectionRenderer.language(language);
        PurchaseOrder order = purchaseOrders.get(id);
        Supplier supplier = order.supplierId() == null ? null : suppliers.find(order.supplierId());
        var document = inspectionPdf.render(order, supplier,
                new be.enrosed.sourcing.adapter.out.document.PdfPurchaseInspectionRenderer.Options(
                        resolvedLanguage, includePhotos, includeSupplierAgreements, includeCartonSheets));
        return Response.ok(document.content()).header("Cache-Control", "private, no-store")
                .header("Content-Disposition", "attachment; filename=\"" + document.filename() + "\"")
                .build();
    }

    /** Java-call compatibility for callers predating the optional portrait fields. */
    public Response purchasePdf(long id, boolean showRevenue, String layout, String audience,
                                boolean showSupplier, boolean showPrices, boolean showEur,
                                boolean eurOnly, boolean showFreight, boolean includeFreight,
                                boolean includeEnrosedCost) {
        return purchasePdf(id, showRevenue, layout, audience, showSupplier, showPrices,
                showEur, eurOnly, showFreight, includeFreight, includeEnrosedCost,
                false, false, false, false, false, true);
    }

    /** Java-call compatibility for callers predating the separate-cost switch. */
    public Response purchasePdf(long id, boolean showRevenue, String layout, String audience,
                                boolean showSupplier, boolean showPrices, boolean showEur,
                                boolean eurOnly, boolean showFreight, boolean includeFreight,
                                boolean includeEnrosedCost, boolean includeUnitPrice,
                                boolean includeEnrosedUnitCost, boolean showPaymentTerms,
                                boolean showOuterCarton, boolean showBarcode) {
        return purchasePdf(id, showRevenue, layout, audience, showSupplier, showPrices,
                showEur, eurOnly, showFreight, includeFreight, includeEnrosedCost,
                includeUnitPrice, includeEnrosedUnitCost, showPaymentTerms,
                showOuterCarton, showBarcode, true);
    }

    /** Java-call compatibility for tests and callers predating portrait options. */
    public Response purchasePdf(long id, boolean showRevenue, String layout, String audience) {
        return purchasePdf(id, showRevenue, layout, audience,
                false, false, false, false, false, false, false,
                false, false, false, false, false, true);
    }

    /** Copies the calculation to price a variant quickly. */
    /** The container is in: counts, damage, payment, and optionally the booking. */
    @POST
    @Path("/purchase-orders/{id}/receive")
    public PurchaseOrderView receive(@PathParam("id") long id, PurchaseOrderService.Receipt receipt) {
        PurchaseOrder order = purchaseOrders.receive(id,
                receipt == null ? new PurchaseOrderService.Receipt(List.of(), true, null, null, null) : receipt);
        return view(order, purchaseOrders.calculate(order), List.of());
    }

    /** Books the usable pieces of a received container into stock - once. */
    @POST
    @Path("/purchase-orders/{id}/book-stock")
    public PurchaseOrderView bookStock(@PathParam("id") long id) {
        PurchaseOrder order = purchaseOrders.bookStock(id);
        return view(order, purchaseOrders.calculate(order), List.of());
    }

    public record ReceiptUnitValueRequest(BigDecimal unitValueEur) {}

    /** Adds, corrects, or clears the durable euro value attached to one receipt line. */
    @PUT
    @Path("/purchase-orders/{orderId}/receipt-lines/{lineId}/value")
    public Response setReceiptUnitValue(@PathParam("orderId") long orderId,
                                        @PathParam("lineId") long lineId,
                                        ReceiptUnitValueRequest request) {
        if (request == null) {
            throw new be.enrosed.shared.BusinessRuleException("Geen ontvangstwaarde meegestuurd");
        }
        purchaseOrders.setReceiptUnitValue(orderId, lineId, request.unitValueEur());
        return Response.noContent().build();
    }

    /* ---- payments ---- */

    public static final class PaymentRequest {
        public java.time.LocalDate paidOn;
        public java.math.BigDecimal amount;
        public be.enrosed.shared.Currency currency;
        public String label;
        public PurchasePayment.Payee payee;
        public Boolean settles;
        /** The euro value the bank actually charged; empty means the order rate converts. */
        public java.math.BigDecimal amountEur;
        private be.enrosed.sourcing.domain.PaymentTerms.Moment instalmentDue;
        private boolean instalmentDueProvided;
        private Long invoiceId;
        private boolean invoiceIdProvided;
        /** An inspection part paid through the supplier: true sets the container's flag (SEPARATE only). */
        public Boolean inspectionViaSupplier;
        /** PUT only: the description, payee, settlement, term and invoice go to every transfer of the payment. */
        public Boolean applyToGroup;

        // Missing in an older PUT preserves its existing scope; explicit null means the whole group.
        @com.fasterxml.jackson.annotation.JsonSetter("instalmentDue")
        public void setInstalmentDue(be.enrosed.sourcing.domain.PaymentTerms.Moment value) {
            instalmentDue = value;
            instalmentDueProvided = true;
        }

        // Missing in a PUT keeps the stored choice; explicit null means automatic.
        @com.fasterxml.jackson.annotation.JsonSetter("invoiceId")
        public void setInvoiceId(Long value) {
            invoiceId = value;
            invoiceIdProvided = true;
        }
        public Long invoiceId() { return invoiceId; }
        public boolean invoiceIdProvided() { return invoiceIdProvided; }
        public java.time.LocalDate paidOn() { return paidOn; }
        public java.math.BigDecimal amount() { return amount; }
        public be.enrosed.shared.Currency currency() { return currency; }
        public String label() { return label; }
        public PurchasePayment.Payee payee() { return payee; }
        public Boolean settles() { return settles; }
        public java.math.BigDecimal amountEur() { return amountEur; }
        public be.enrosed.sourcing.domain.PaymentTerms.Moment instalmentDue() { return instalmentDue; }
        public boolean instalmentDueProvided() { return instalmentDueProvided; }
    }

    @GET
    @Path("/purchase-orders/{id}/payments")
    public List<PurchasePayment> payments(@PathParam("id") long id) {
        return purchaseOrders.payments(id);
    }

    @POST
    @Path("/purchase-orders/{id}/payments")
    public Response addPayment(@PathParam("id") long id, PaymentRequest request) {
        if (request == null) throw new be.enrosed.shared.BusinessRuleException("Geef een bedrag op");
        PurchasePayment saved = purchaseOrders.addPayment(id, request.paidOn(), request.amount(),
                request.currency(), request.label(), request.payee(), Boolean.TRUE.equals(request.settles()),
                request.instalmentDue(), request.amountEur(), request.invoiceId(),
                Boolean.TRUE.equals(request.inspectionViaSupplier));
        return Response.status(Response.Status.CREATED).entity(saved).build();
    }

    @PUT
    @Path("/purchase-orders/{id}/payments/{paymentId}")
    public PurchasePayment updatePayment(@PathParam("id") long id, @PathParam("paymentId") long paymentId,
                                         PaymentRequest request) {
        if (request == null) throw new be.enrosed.shared.BusinessRuleException("Geef een bedrag op");
        return purchaseOrders.updatePaymentByHand(id, paymentId, request.paidOn(), request.amount(),
                request.currency(), request.label(), request.payee(), Boolean.TRUE.equals(request.settles()),
                request.instalmentDue(), request.instalmentDueProvided(), request.amountEur(),
                request.invoiceId(), request.invoiceIdProvided(), Boolean.TRUE.equals(request.applyToGroup));
    }

    @DELETE
    @Path("/purchase-orders/{id}/payments/{paymentId}")
    public Response deletePayment(@PathParam("id") long id, @PathParam("paymentId") long paymentId) {
        purchaseOrders.deletePayment(id, paymentId);
        return Response.noContent().build();
    }

    /* ---- invoices ---- */

    @GET
    @Path("/purchase-orders/{id}/invoices")
    public List<PurchaseInvoiceService.PurchaseInvoiceView> invoices(@PathParam("id") long id) {
        return invoices.list(id);
    }

    /** The file goes up first through the documents endpoint; the invoice names it by its id. */
    @POST
    @Path("/purchase-orders/{id}/invoices")
    public Response addInvoice(@PathParam("id") long id, PurchaseInvoiceService.InvoiceRequest request) {
        return Response.status(Response.Status.CREATED).entity(invoices.add(id, request)).build();
    }

    @PUT
    @Path("/purchase-orders/{id}/invoices/{invoiceId}")
    public PurchaseInvoiceService.PurchaseInvoiceView updateInvoice(@PathParam("id") long id,
                                                                  @PathParam("invoiceId") long invoiceId,
                                                                  PurchaseInvoiceService.InvoiceRequest request) {
        return invoices.update(id, invoiceId, request);
    }

    @DELETE
    @Path("/purchase-orders/{id}/invoices/{invoiceId}")
    public Response deleteInvoice(@PathParam("id") long id, @PathParam("invoiceId") long invoiceId) {
        invoices.delete(id, invoiceId);
        return Response.noContent().build();
    }

    /**
     * A new invoice with its file in one step (multipart): the fields of the
     * JSON request as form fields, plus {@code file} and {@code assignAll}
     * ("voor alle deelbetalingen"). The file goes to the container, never to
     * a single payment.
     */
    @POST
    @Path("/purchase-orders/{id}/invoices")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public Response addInvoiceWithFile(@PathParam("id") long id,
                                       @org.jboss.resteasy.reactive.RestForm("file") org.jboss.resteasy.reactive.multipart.FileUpload file,
                                       @org.jboss.resteasy.reactive.RestForm("payee") String payee,
                                       @org.jboss.resteasy.reactive.RestForm("number") String number,
                                       @org.jboss.resteasy.reactive.RestForm("invoiceDate") String invoiceDate,
                                       @org.jboss.resteasy.reactive.RestForm("amount") String amount,
                                       @org.jboss.resteasy.reactive.RestForm("currency") String currency,
                                       @org.jboss.resteasy.reactive.RestForm("amountEur") String amountEur,
                                       @org.jboss.resteasy.reactive.RestForm("notes") String notes,
                                       @org.jboss.resteasy.reactive.RestForm("assignAll") String assignAll) throws java.io.IOException {
        if (file == null) throw new BadRequestException("Geen bestand meegestuurd");
        var request = new PurchaseInvoiceService.InvoiceRequest(formPayee(payee), number, formDay(invoiceDate),
                formAmount(amount, "Geef een factuurbedrag groter dan nul op"), formCurrency(currency),
                formAmount(amountEur, "Geef een eurobedrag groter dan nul op"), null, notes);
        var created = invoices.addWithFile(id, request, file.fileName(), file.contentType(),
                java.nio.file.Files.readAllBytes(file.uploadedFile()), Boolean.parseBoolean(blankToNull(assignAll)));
        return Response.status(Response.Status.CREATED).entity(created).build();
    }

    /** The file of an invoice that has none yet (multipart {@code file}, optional {@code assignAll}). */
    @POST
    @Path("/purchase-orders/{id}/invoices/{invoiceId}/document")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public PurchaseInvoiceService.PurchaseInvoiceView attachInvoiceFile(@PathParam("id") long id,
                                       @PathParam("invoiceId") long invoiceId,
                                       @org.jboss.resteasy.reactive.RestForm("file") org.jboss.resteasy.reactive.multipart.FileUpload file,
                                       @org.jboss.resteasy.reactive.RestForm("assignAll") String assignAll) throws java.io.IOException {
        if (file == null) throw new BadRequestException("Geen bestand meegestuurd");
        return invoices.attachFile(id, invoiceId, file.fileName(), file.contentType(),
                java.nio.file.Files.readAllBytes(file.uploadedFile()), Boolean.parseBoolean(blankToNull(assignAll)));
    }

    /** "Toewijzen aan alle betalingen": every payment of the invoice's payee names it; answers with every invoice. */
    @POST
    @Path("/purchase-orders/{id}/invoices/{invoiceId}/assign-all")
    public List<PurchaseInvoiceService.PurchaseInvoiceView> assignInvoiceToAll(@PathParam("id") long id,
                                                                              @PathParam("invoiceId") long invoiceId) {
        return invoices.assignToAll(id, invoiceId);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static PurchasePayment.Payee formPayee(String value) {
        String cleaned = blankToNull(value);
        if (cleaned == null) return null;
        try {
            return PurchasePayment.Payee.valueOf(cleaned);
        } catch (IllegalArgumentException unknown) {
            throw new be.enrosed.shared.BusinessRuleException("Kies bij wie de factuur hoort");
        }
    }

    private static java.time.LocalDate formDay(String value) {
        String cleaned = blankToNull(value);
        if (cleaned == null) return null;
        try {
            return java.time.LocalDate.parse(cleaned);
        } catch (java.time.format.DateTimeParseException invalid) {
            throw new be.enrosed.shared.BusinessRuleException("De factuurdatum moet JJJJ-MM-DD zijn");
        }
    }

    private static java.math.BigDecimal formAmount(String value, String refusal) {
        String cleaned = blankToNull(value);
        if (cleaned == null) return null;
        try {
            return new java.math.BigDecimal(cleaned);
        } catch (NumberFormatException invalid) {
            throw new be.enrosed.shared.BusinessRuleException(refusal);
        }
    }

    private static be.enrosed.shared.Currency formCurrency(String value) {
        String cleaned = blankToNull(value);
        if (cleaned == null) return null;
        try {
            return be.enrosed.shared.Currency.valueOf(cleaned);
        } catch (IllegalArgumentException unknown) {
            throw new be.enrosed.shared.BusinessRuleException("Kies EUR, USD of CNY");
        }
    }

    public record FlagRequest(Boolean value) {}

    /** "Inspectie via leverancier": the inspection travels in the goods' transfer; answers with the container. */
    @PUT
    @Path("/purchase-orders/{id}/inspection-via-supplier")
    public PurchaseOrderView setInspectionViaSupplier(@PathParam("id") long id, FlagRequest request) {
        purchaseOrders.setInspectionViaSupplier(id, request != null && Boolean.TRUE.equals(request.value()));
        return currentView(id);
    }

    /* ---- supplier credits ("Tegoed leverancier") ---- */

    /** Notes what the supplier owes on this container; answers with the container as it now stands. */
    @POST
    @Path("/purchase-orders/{id}/supplier-credits")
    public PurchaseOrderView addSupplierCredit(@PathParam("id") long id,
                                               PurchaseSupplierCreditService.CreditRequest request) {
        supplierCredits.add(id, request);
        return currentView(id);
    }

    /** Changes an open credit, marks it refunded, or undoes the refund. */
    @PUT
    @Path("/purchase-orders/{id}/supplier-credits/{creditId}")
    public PurchaseOrderView updateSupplierCredit(@PathParam("id") long id, @PathParam("creditId") long creditId,
                                                  PurchaseSupplierCreditService.CreditChange change) {
        supplierCredits.update(id, creditId, change);
        return currentView(id);
    }

    @DELETE
    @Path("/purchase-orders/{id}/supplier-credits/{creditId}")
    public PurchaseOrderView deleteSupplierCredit(@PathParam("id") long id, @PathParam("creditId") long creditId) {
        supplierCredits.delete(id, creditId);
        return currentView(id);
    }

    /** Pays part of another container of the same supplier with this credit. */
    @POST
    @Path("/purchase-orders/{id}/supplier-credits/{creditId}/offset")
    public PurchaseOrderView offsetSupplierCredit(@PathParam("id") long id, @PathParam("creditId") long creditId,
                                                  PurchaseSupplierCreditService.OffsetRequest request) {
        supplierCredits.offset(id, creditId, request);
        return currentView(id);
    }

    /* ---- documents ---- */

    public record DocumentDto(Long id, PurchaseDocument.Kind kind, String kindLabel, String label, String originalFilename,
                              String contentType, long sizeBytes, Long paymentId, String actor, java.time.Instant addedAt) {
        static DocumentDto from(PurchaseDocument d) {
            return new DocumentDto(d.id(), d.kind(), d.kind().dutchLabel(), d.label(), d.originalFilename(), d.contentType(),
                    d.sizeBytes(), d.paymentId(), d.actor(), d.addedAt());
        }
    }

    @GET
    @Path("/purchase-orders/{id}/documents")
    public List<DocumentDto> documents(@PathParam("id") long id) {
        return purchaseOrders.documents(id).stream().map(DocumentDto::from).toList();
    }

    @POST
    @Path("/purchase-orders/{id}/documents")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public Response addDocument(@PathParam("id") long id,
                                @org.jboss.resteasy.reactive.RestForm("file") org.jboss.resteasy.reactive.multipart.FileUpload file,
                                @org.jboss.resteasy.reactive.RestForm("kind") String kind,
                                @org.jboss.resteasy.reactive.RestForm("label") String label,
                                @org.jboss.resteasy.reactive.RestForm("paymentId") Long paymentId) throws java.io.IOException {
        if (file == null) throw new BadRequestException("Geen bestand meegestuurd");
        byte[] bytes = java.nio.file.Files.readAllBytes(file.uploadedFile());
        PurchaseDocument.Kind documentKind;
        try { documentKind = kind == null ? PurchaseDocument.Kind.OTHER : PurchaseDocument.Kind.valueOf(kind); }
        catch (IllegalArgumentException unknown) { documentKind = PurchaseDocument.Kind.OTHER; }
        PurchaseDocument saved = purchaseOrders.addDocument(id, documentKind, label, paymentId, file.fileName(),
                file.contentType(), bytes);
        return Response.status(Response.Status.CREATED).entity(DocumentDto.from(saved)).build();
    }

    @GET
    @Path("/purchase-orders/{id}/documents/{documentId}/file")
    @Produces(MediaType.WILDCARD)
    public Response documentFile(@PathParam("id") long id, @PathParam("documentId") long documentId) {
        PurchaseDocument document = purchaseOrders.document(id, documentId);
        String name = document.originalFilename().replace("\"", "");
        return Response.ok(purchaseOrders.documentData(document))
                .type(document.contentType())
                .header("Content-Disposition", "attachment; filename=\"" + name + "\"")
                .build();
    }

    public record DocumentLabelRequest(String label) {}

    @PUT
    @Path("/purchase-orders/{id}/documents/{documentId}/label")
    public DocumentDto renameDocument(@PathParam("id") long id, @PathParam("documentId") long documentId,
                                      DocumentLabelRequest request) {
        return DocumentDto.from(purchaseOrders.renameDocument(id, documentId,
                request == null ? null : request.label()));
    }

    @DELETE
    @Path("/purchase-orders/{id}/documents/{documentId}")
    public Response deleteDocument(@PathParam("id") long id, @PathParam("documentId") long documentId) {
        purchaseOrders.deleteDocument(id, documentId);
        return Response.noContent().build();
    }

    /**
     * Pieces on the water, per product: what the catalogue may promise soon, with every order behind the figure.
     * {@code ?arrived=true} adds received containers that still wait for their stock booking; without it the
     * entries are the ones every caller always got.
     */
    @GET
    @Path("/purchase-orders/expected-stock")
    public List<PurchaseOrderService.ExpectedStock> expectedStock(@QueryParam("arrived") boolean arrived) {
        return purchaseOrders.expectedStock(arrived);
    }

    @POST
    @Path("/purchase-orders/{id}/duplicate")
    public PurchaseOrderView duplicatePurchaseOrder(@PathParam("id") long id) {
        PurchaseOrder copy = purchaseOrders.duplicate(id);
        return view(copy, purchaseOrders.calculate(copy), List.of());
    }

    /** The products whose card carries a newer container's cost and still take this one ("Ook op de productkaart"). */
    public record ApplyBody(List<Long> overwriteNewerProductIds) {}

    /**
     * Writes the calculated cost prices onto this container's batches and the products. A missing body or field is an
     * empty list: today's {@code {}} keeps working, with the newer-card guard on.
     */
    @POST
    @Path("/purchase-orders/{id}/apply")
    public LandedCost applyToProducts(@PathParam("id") long id, ApplyBody body) {
        return purchaseOrders.applyToProducts(id, new PurchaseOrderService.ApplyRequest(
                body == null ? null : body.overwriteNewerProductIds()));
    }

    private PurchaseOrderView view(PurchaseOrder order, LandedCost costing,
                                   List<PurchaseOrderService.CartonAdjustment> adjustments) {
        boolean saved = order.id() != null && invoices != null;
        List<PurchaseDocument> documents = saved ? purchaseOrders.documents(order.id()) : List.of();
        return view(order, costing, adjustments, saved ? purchaseOrders.invoices(order.id()) : List.of(),
                documents, purchaseOrders.productsById(),
                order.id() == null || arrivals == null ? ArrivalPlanStore.Plan.NONE : arrivals.find(order.id()));
    }

    /**
     * The view with what a list read once: every product, the order's
     * invoices and its invoice documents. The order's payments are read once
     * here and serve the reconciliation and the invoices alike.
     */
    private PurchaseOrderView view(PurchaseOrder order, LandedCost costing,
                                   List<PurchaseOrderService.CartonAdjustment> adjustments,
                                   List<be.enrosed.sourcing.domain.PurchaseInvoice> invoicesOfOrder,
                                   List<PurchaseDocument> invoiceDocsOfOrder,
                                   Map<Long, be.enrosed.catalog.domain.Product> productsById,
                                   ArrivalPlanStore.Plan arrivalPlan) {
        return view(order, costing, adjustments, invoicesOfOrder, invoiceDocsOfOrder, productsById, arrivalPlan, null);
    }

    private PurchaseOrderView view(PurchaseOrder order, LandedCost costing,
                                   List<PurchaseOrderService.CartonAdjustment> adjustments,
                                   List<be.enrosed.sourcing.domain.PurchaseInvoice> invoicesOfOrder,
                                   List<PurchaseDocument> invoiceDocsOfOrder,
                                   Map<Long, be.enrosed.catalog.domain.Product> productsById,
                                   ArrivalPlanStore.Plan arrivalPlan, ListReads reads) {
        Supplier supplier = order.supplierId() == null ? null
                : reads != null && reads.suppliers().containsKey(order.supplierId()) ? reads.suppliers().get(order.supplierId())
                : suppliers.find(order.supplierId());
        PurchaseOrderService.Payable payable = purchaseOrders.payable(order, costing,
                supplier == null ? null : supplier.incoterm());
        boolean credits = supplierCredits != null && order.id() != null;
        List<PurchasePayment> recorded = order.id() == null ? List.of()
                : reads != null ? reads.purchase().payments().getOrDefault(order.id(), List.of())
                : purchaseOrders.payments(order.id());
        /* One reconciliation for the tab and the attention list, so both read the same netted terms. */
        PurchaseReconciliation reconciliation = purchaseOrders.reconciliation(order, costing, recorded, productsById);
        return new PurchaseOrderView(order, costing, adjustments,
                PurchaseCostLabels.forOrder(order, supplier), payable, purchaseOrders.attention(order, reconciliation),
                purchaseOrders.receiptVarianceSummary(order),
                order.createdBy(), order.createdAt(),
                purchaseOrders.receiptReports(order, reads == null ? null : reads.purchase()),
                reconciliation,
                !credits ? List.of() : reads != null && reads.credits() != null
                        ? reads.credits().views().getOrDefault(order.id(), List.of()) : supplierCredits.views(order.id()),
                !credits ? List.of() : reads != null && reads.credits() != null
                        ? reads.credits().offsets().getOrDefault(order.id(), List.of()) : supplierCredits.offsetsOnto(order.id()),
                PurchaseInvoiceService.views(order, invoicesOfOrder, recorded, invoiceDocsOfOrder),
                PurchaseInvoiceService.files(invoicesOfOrder, recorded, invoiceDocsOfOrder),
                ArrivalPlanStore.View.of(arrivalPlan));
    }

    private PurchaseOrderView currentView(long id) {
        PurchaseOrder order = purchaseOrders.get(id);
        return view(order, purchaseOrders.calculate(order), List.of());
    }

    /** Damage or a shortage found while unpacking: booked against this container. */
    @POST
    @Path("/purchase-orders/{id}/receipt-reports")
    public PurchaseOrderView reportAfterReceipt(@PathParam("id") long id,
                                                PurchaseOrderService.AfterReceiptReport report) {
        PurchaseOrder order = purchaseOrders.reportAfterReceipt(id, report);
        return view(order, purchaseOrders.calculate(order), List.of());
    }

    private static java.time.LocalDate dateFilter(String value, String label) {
        if (value == null || value.isBlank()) return null;
        try {
            return java.time.LocalDate.parse(value.strip());
        } catch (java.time.format.DateTimeParseException invalid) {
            throw new be.enrosed.shared.BusinessRuleException(label + " moet JJJJ-MM-DD zijn");
        }
    }
}
