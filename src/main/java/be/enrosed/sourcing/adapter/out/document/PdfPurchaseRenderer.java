package be.enrosed.sourcing.adapter.out.document;

import be.enrosed.catalog.adapter.out.document.CartonLabelPdf;
import be.enrosed.catalog.adapter.out.document.PdfImageEncoder;
import be.enrosed.catalog.application.CartonBarcodeService;
import be.enrosed.catalog.application.ProductService;
import be.enrosed.catalog.application.ProductSupplierAgreementPhotoService;
import be.enrosed.catalog.application.ProductSupplierAgreementService;
import be.enrosed.catalog.application.StockService;
import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.catalog.domain.Packaging;
import be.enrosed.catalog.domain.Photo;
import be.enrosed.catalog.domain.Product;
import be.enrosed.catalog.domain.ProductSupplier;
import be.enrosed.shared.Brand;
import be.enrosed.shared.Currency;
import be.enrosed.shared.DocumentFormat;
import be.enrosed.shared.Money;
import be.enrosed.shared.Language;
import be.enrosed.shared.PdfFonts;
import be.enrosed.catalog.adapter.out.document.CatalogPdfFonts;
import be.enrosed.shared.UnitNames;
import be.enrosed.shared.company.CompanyProfileService;
import be.enrosed.sourcing.application.CurrencyConverter;
import be.enrosed.sourcing.application.LandedCostCalculator;
import be.enrosed.sourcing.application.InvoiceAssignment;
import be.enrosed.sourcing.application.PurchaseOrderService;
import be.enrosed.sourcing.application.PurchasePriceResolver;
import be.enrosed.sourcing.application.PurchaseReconciliationCalculator;
import be.enrosed.sourcing.application.ReconciliationUnits;
import be.enrosed.sourcing.domain.ContainerType;
import be.enrosed.sourcing.domain.LandedCost;
import be.enrosed.sourcing.domain.OtherCost;
import be.enrosed.sourcing.domain.PaymentTerms;
import be.enrosed.sourcing.domain.PurchaseCostLabels;
import be.enrosed.sourcing.domain.PurchaseOrder;
import be.enrosed.sourcing.domain.PurchaseOrderLine;
import be.enrosed.sourcing.domain.PurchaseOrderStatus;
import be.enrosed.sourcing.domain.PurchasePayment;
import be.enrosed.sourcing.domain.PurchaseReconciliation;
import be.enrosed.sourcing.domain.Supplier;
import io.quarkus.qute.Location;
import io.quarkus.qute.Template;
import io.quarkus.qute.TemplateInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.awt.Color;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.regex.Pattern;
import java.util.regex.Matcher;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;


/**
 * Two explicit paper jobs for one purchase dossier.
 *
 * <p>Both layouts can render the same supplier-facing purchase order. The
 * landscape layout can additionally carry Enrosed's internal summary when
 * explicitly requested. The standard portrait layout can show one combined
 * Enrosed cost per product line without exposing its individual freight,
 * duty or handling components. Both orientations use the ordered quantity
 * and agreed purchase-line price/currency.</p>
 */
@ApplicationScoped
public class PdfPurchaseRenderer {

    private static final Logger LOG = Logger.getLogger(PdfPurchaseRenderer.class);

    /** Two deliberately different paper jobs, not one table rotated ninety degrees. */
    public enum Layout {
        /** Wide purchase order, optionally followed by Enrosed's internal summary. */
        LANDSCAPE,
        /** Compact purchase order, optionally with one combined Enrosed cost column. */
        PORTRAIT;

        public static Layout parse(String value) {
            if (value == null || value.isBlank()) return LANDSCAPE;
            try {
                return valueOf(value.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException exception) {
                throw new BadRequestException("Onbekende PDF-layout. Kies PORTRAIT of LANDSCAPE");
            }
        }
    }

    /**
     * Who the generated document is meant for.
     *
     * <p>{@link #INTERNAL} and {@link #STANDARD} deliberately retain the
     * historical {@code showRevenue + layout} behaviour. {@link #SUPPLIER}
     * is a separate, minimal contract and can only use the portrait sheet.</p>
     */
    public enum Audience {
        INTERNAL,
        STANDARD,
        SUPPLIER;

        public static Audience parse(String value) {
            if (value == null || value.isBlank()) return STANDARD;
            try {
                return valueOf(value.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException exception) {
                throw new BadRequestException(
                        "Onbekend PDF-publiek. Kies INTERNAL, STANDARD of SUPPLIER");
            }
        }

        public void validate(Layout layout) {
            if (this == SUPPLIER && layout != Layout.PORTRAIT) {
                throw new BadRequestException(
                        "De leveranciers-PDF is alleen beschikbaar in PORTRAIT-layout");
            }
        }
    }

    /**
     * The purchase order's two designs. {@link #V2} went live on 2026-11-18 (white cards, the
     * catalogue's typefaces); {@link #V1} is the design before it, kept as the "Klassiek" choice.
     */
    public enum Design {
        V1,
        V2;

        /** "v1" asks for the classic design; anything else, or nothing, keeps the current one. */
        public static Design parse(String value) {
            return value != null && value.strip().equalsIgnoreCase("v1") ? V1 : V2;
        }
    }

    private final Template landscapeTemplate;
    private final Template portraitTemplate;
    /* The design before 2026-11-18 (Design.V1): its own templates, set in DejaVu Sans as it always was. */
    private final Template classicLandscapeTemplate;
    private final Template classicPortraitTemplate;
    private final PdfFonts classicFonts;
    private final Brand brand;
    private final CompanyProfileService company;
    /** The brand typefaces (Jost, Cormorant Garamond) the catalogue uses, with DejaVu Sans for every glyph they lack. */
    private final CatalogPdfFonts fonts;
    private final ProductService products;
    private final ProductSupplierAgreementPhotoService supplierAgreementPhotos;
    private final PdfImageEncoder imageEncoder;
    private final CurrencyConverter currencies;
    private final LandedCostCalculator landedCosts;
    private final be.enrosed.sourcing.application.port.out.SourcingRepositories.PurchaseOrders orders;

    /** Optional in pure tests; production resolves names such as Zaltbommel. */
    @Inject
    Instance<StockService> locations;

    @Inject
    ProductSupplierAgreementService effectiveSupplierAgreements;

    @Inject
    CartonBarcodeService cartonBarcodes;

    /* What the order's supplier asks per product (its row); hand-built renderers in pure tests price as before. */
    @Inject
    Instance<PurchasePriceResolver> prices;

    private PurchasePriceResolver resolver() {
        return prices != null && prices.isResolvable() ? prices.get() : PurchasePriceResolver.legacy();
    }

    public PdfPurchaseRenderer(@Location("purchase.html") Template landscapeTemplate,
                               @Location("purchase-portrait.html") Template portraitTemplate,
                               @Location("purchase-v1.html") Template classicLandscapeTemplate,
                               @Location("purchase-portrait-v1.html") Template classicPortraitTemplate,
                               Brand brand, CompanyProfileService company, CatalogPdfFonts fonts,
                               PdfFonts classicFonts,
                               ProductService products, PdfImageEncoder imageEncoder,
                               CurrencyConverter currencies, LandedCostCalculator landedCosts,
                               ProductSupplierAgreementPhotoService supplierAgreementPhotos,
                               be.enrosed.sourcing.application.port.out.SourcingRepositories.PurchaseOrders orders) {
        this.orders = orders;
        this.landscapeTemplate = landscapeTemplate;
        this.portraitTemplate = portraitTemplate;
        this.classicLandscapeTemplate = classicLandscapeTemplate;
        this.classicPortraitTemplate = classicPortraitTemplate;
        this.classicFonts = classicFonts;
        this.brand = brand;
        this.company = company;
        this.fonts = fonts;
        this.products = products;
        this.supplierAgreementPhotos = supplierAgreementPhotos;
        this.imageEncoder = imageEncoder;
        this.currencies = currencies;
        this.landedCosts = landedCosts;
    }

    public record Document(String filename, byte[] content, String contentType) {}

    /** One shipping moment on the sheet: what happened (or is expected) when. */
    public record Moment(String label, String date) {}

    /** One instalment of the payment plan, with whether its moment has come. */
    public record ScheduleRow(String label, String amount, boolean done) {}

    /** One registered payment, formatted for paper. */
    public record PaymentRow(String date, String label, String payee,
                             String amount, String original) {}

    /** The supplier/logistics/Enrosed split plus where the payments stand. */
    public record PayableView(String supplier, String logistics, String enrosed,
                              boolean freightInSupplierPrice, boolean ddp,
                              String paidSupplier, String paidLogistics,
                              String openSupplier, boolean overpaid,
                              /** CIF: the supplier is also owed the sea freight and the local costs in China. */
                              boolean cif,
                              /**
                               * The inspection paid to the supplier in the goods' transfers, formatted;
                               * null when the container does not pay it through the supplier.
                               */
                              String paidInspectionViaSupplier) {
        /** Compatibility for callers written before the inspection could be paid through the supplier. */
        public PayableView(String supplier, String logistics, String enrosed, boolean freightInSupplierPrice,
                           boolean ddp, String paidSupplier, String paidLogistics, String openSupplier,
                           boolean overpaid, boolean cif) {
            this(supplier, logistics, enrosed, freightInSupplierPrice, ddp, paidSupplier, paidLogistics,
                    openSupplier, overpaid, cif, null);
        }
    }

    /**
     * Optional fields on the normal portrait export. Supplier and landscape
     * documents intentionally retain their fixed historical contracts.
     */
    public record PdfOptions(boolean showSupplier, boolean showPrices, boolean showEur,
                             boolean eurOnly, boolean showFreight, boolean includeFreight,
                             boolean includeEnrosedCost, boolean includeUnitPrice,
                             boolean includeEnrosedUnitCost, boolean showPaymentTerms,
                             boolean showOuterCarton, boolean showBarcode,
                             /** Inspection and other named costs under the order total; on unless switched off. */
                             boolean showSeparateCosts) {
        /** Compatibility for callers written before the separate costs could be hidden. */
        public PdfOptions(boolean showSupplier, boolean showPrices, boolean showEur,
                          boolean eurOnly, boolean showFreight, boolean includeFreight,
                          boolean includeEnrosedCost, boolean includeUnitPrice,
                          boolean includeEnrosedUnitCost, boolean showPaymentTerms,
                          boolean showOuterCarton, boolean showBarcode) {
            this(showSupplier, showPrices, showEur, eurOnly, showFreight, includeFreight,
                    includeEnrosedCost, includeUnitPrice, includeEnrosedUnitCost,
                    showPaymentTerms, showOuterCarton, showBarcode, true);
        }

        /** Compatibility for callers written before optional packing details. */
        public PdfOptions(boolean showSupplier, boolean showPrices, boolean showEur,
                          boolean eurOnly, boolean showFreight, boolean includeFreight,
                          boolean includeEnrosedCost, boolean includeUnitPrice,
                          boolean includeEnrosedUnitCost, boolean showPaymentTerms) {
            this(showSupplier, showPrices, showEur, eurOnly, showFreight, includeFreight,
                    includeEnrosedCost, includeUnitPrice, includeEnrosedUnitCost,
                    showPaymentTerms, false, false);
        }

        /** Compatibility for callers written before unit landed cost and payment terms. */
        public PdfOptions(boolean showSupplier, boolean showPrices, boolean showEur,
                          boolean eurOnly, boolean showFreight, boolean includeFreight,
                          boolean includeEnrosedCost, boolean includeUnitPrice) {
            this(showSupplier, showPrices, showEur, eurOnly, showFreight, includeFreight,
                    includeEnrosedCost, includeUnitPrice, false, false);
        }

        /** Compatibility for callers written before the unit-price switch. */
        public PdfOptions(boolean showSupplier, boolean showPrices, boolean showEur,
                          boolean eurOnly, boolean showFreight, boolean includeFreight,
                          boolean includeEnrosedCost) {
            this(showSupplier, showPrices, showEur, eurOnly, showFreight, includeFreight,
                    includeEnrosedCost, true);
        }

        /** Compatibility for callers written before the EUR-only option. */
        public PdfOptions(boolean showSupplier, boolean showPrices, boolean showEur,
                          boolean showFreight, boolean includeFreight,
                          boolean includeEnrosedCost) {
            this(showSupplier, showPrices, showEur, false,
                    showFreight, includeFreight, includeEnrosedCost);
        }

        /** Compatibility for callers written before the combined-cost option. */
        public PdfOptions(boolean showSupplier, boolean showPrices, boolean showEur,
                          boolean showFreight, boolean includeFreight) {
            this(showSupplier, showPrices, showEur, false,
                    showFreight, includeFreight, false);
        }

        public static PdfOptions defaults() {
            return new PdfOptions(false, false, false, false, false, false,
                    false, false, false, false, false, false, true);
        }

        PdfOptions normalized(Layout layout, Audience audience) {
            if (layout != Layout.PORTRAIT || audience != Audience.STANDARD) return defaults();
            boolean prices = showPrices;
            boolean unitPrice = includeUnitPrice;
            /* Freight components are never printed separately anymore. The
               legacy flags stay in the API contract but normalize off. */
            boolean onlyEur = eurOnly && prices;
            return new PdfOptions(showSupplier, prices, showEur && prices && !onlyEur,
                    onlyEur, false, false, includeEnrosedCost, unitPrice,
                    includeEnrosedUnitCost, showPaymentTerms, showOuterCarton, showBarcode,
                    showSeparateCosts);
        }
    }

    /** One cost printed under the landed total: the inspection or a named other cost. */
    public record SeparateCostRow(String label, String note, BigDecimal amount) {}

    /** The packing of one piece as printed: kind and size, pieces per display, the EAN, each its own line. */
    public record PackagingFacts(String main, String pieces, String ean) {
        static final PackagingFacts NONE = new PackagingFacts(null, null, null);
    }

    /** One compact, explicitly labelled product fact in a purchase-order row. */
    /** One labelled product fact: parts that stay whole on the page, and a code on its own line. */
    public record ProductSpec(String label, List<String> parts, String code) {
        public ProductSpec(String label, String value) {
            this(label, value == null || value.isBlank() ? List.of() : List.of(value.strip()), null);
        }

        /** The row as one line of text, for callers and tests that read it that way. */
        public String value() {
            String joined = String.join(" · ", parts);
            if (code == null) return joined;
            return joined.isEmpty() ? code : joined + " · " + code;
        }
    }

    /**
     * One PDF line enriched with print-safe catalogue data.
     *
     * <p>The thumbnail is embedded in the server-rendered HTML as a data URI.
     * No browser token, private API URL or external image host is written into
     * the PDF. Purchase price and currency come from the line override first,
     * and only then from the current product master data.</p>
     */
    public record LineView(
            Long productId, String sku, String productName, String photoDataUri,
            List<ProductSpec> productSpecs, Integer piecesPerCarton,
            int quantity, int cartons, int purchaseQuantity, int purchaseCartons, BigDecimal cbm,
            BigDecimal goodsUsd, BigDecimal goodsEur, BigDecimal originEur,
            BigDecimal freightEur, BigDecimal customsValueEur,
            BigDecimal dutyRatePct, BigDecimal dutyEur,
            BigDecimal destinationEur, BigDecimal extraRevenueEur,
            BigDecimal totalEur, BigDecimal landedUnitEur, BigDecimal totalDeliveryCostEur,
            BigDecimal totalDeliveryUnitCostEur,
            BigDecimal purchaseUnitPrice, BigDecimal purchaseLineTotal,
            BigDecimal purchaseUnitEur, BigDecimal purchaseLineTotalEur,
            Currency purchaseCurrency, String priceBasis, boolean purchasePriceAvailable,
            boolean eurPriceAvailable, boolean eurEquivalentAvailable,
            String cbmText,
            /** Line number as printed, the colour and the packing facts of the internal sheet. */
            int position, String ean, String colour, String productSize, String packagingText,
            String cartonSize, String cartonWeight, String cartonCbmText, String cartonEan,
            /** "12 stuks per display" and "EAN …": the small lines under the packaging. */
            String packagingPieces, String packagingEan,
            /** Inspection and other costs spread into this line; zero while they stay apart. */
            BigDecimal separateEur,
            /** A display (of 12 roses, say): its landed unit cost is per display, this is per stuk; null otherwise. */
            BigDecimal landedPieceEur) {

        /** Compatibility for callers written before the packing column existed. */
        public LineView(
                Long productId, String sku, String productName, String photoDataUri,
                List<ProductSpec> productSpecs, Integer piecesPerCarton,
                int quantity, int cartons, int purchaseQuantity, int purchaseCartons, BigDecimal cbm,
                BigDecimal goodsUsd, BigDecimal goodsEur, BigDecimal originEur,
                BigDecimal freightEur, BigDecimal customsValueEur,
                BigDecimal dutyRatePct, BigDecimal dutyEur,
                BigDecimal destinationEur, BigDecimal extraRevenueEur,
                BigDecimal totalEur, BigDecimal landedUnitEur, BigDecimal totalDeliveryCostEur,
                BigDecimal totalDeliveryUnitCostEur,
                BigDecimal purchaseUnitPrice, BigDecimal purchaseLineTotal,
                BigDecimal purchaseUnitEur, BigDecimal purchaseLineTotalEur,
                Currency purchaseCurrency, String priceBasis, boolean purchasePriceAvailable,
                boolean eurPriceAvailable, boolean eurEquivalentAvailable,
                String cbmText) {
            this(productId, sku, productName, photoDataUri, productSpecs, piecesPerCarton, quantity, cartons,
                    purchaseQuantity, purchaseCartons, cbm, goodsUsd, goodsEur, originEur, freightEur,
                    customsValueEur, dutyRatePct, dutyEur, destinationEur, extraRevenueEur, totalEur,
                    landedUnitEur, totalDeliveryCostEur, totalDeliveryUnitCostEur, purchaseUnitPrice,
                    purchaseLineTotal, purchaseUnitEur, purchaseLineTotalEur, purchaseCurrency, priceBasis,
                    purchasePriceAvailable, eurPriceAvailable, eurEquivalentAvailable, cbmText,
                    0, null, null, null, null, null, null, null, null, null, null, null, null);
        }

        /** The name already says the colour ("Rose In Dome - 12*25 - Red"), so the sheet need not repeat it. */
        public boolean colourInName() {
            return nameCarriesColour(productName, colour);
        }
    }

    /** True when the colour stands in the name as a whole word, in any letter case. */
    static boolean nameCarriesColour(String name, String colour) {
        if (name == null || colour == null || colour.isBlank()) return false;
        return Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(colour.strip()) + "(?![\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(name).find();
    }

    /**
     * Deliberately small supplier contract. No landed costs, revenue,
     * payment figures or calculated line totals can enter this view.
     */
    public record SupplierLineView(
            Long productId, String sku, String productName, String photoDataUri,
            List<ProductSpec> productSpecs, Integer piecesPerCarton, String ean,
            List<NoteLine> supplierNoteLines,
            List<SupplierAgreementPhotoView> agreementPhotos,
            /** Earlier containers on which this product arrived short or damaged. */
            List<be.enrosed.sourcing.application.ReceiptIssues.ReceiptIssue> priorIssues,
            int orderedQuantity, int orderedCartons,
            String cartonCbm, String lineCbm, BigDecimal lineCbmValue, BigDecimal agreedUnitPrice, Currency currency,
            String priceBasis, boolean priceAvailable,
            /** Line number as printed, the colour and the packing facts the carton label repeats. */
            int position, String colour, String productSize, String packagingText,
            String cartonSize, String cartonWeight, String cartonEan,
            /** "12 pieces per display" and "EAN …": the small lines under the packaging. */
            String packagingPieces, String packagingEan,
            /** The supplier's own article code ("Your ref."): the line's snapshot, a concept's live row. */
            String supplierReference, boolean display, String cartonReference) {
        public String quantityUnit() {
            if (display) return orderedQuantity == 1 ? "display" : "displays";
            return orderedQuantity == 1 ? "pc" : "pcs";
        }

        public String packingUnit() {
            boolean one = Integer.valueOf(1).equals(piecesPerCarton);
            if (display) return one ? "display" : "displays";
            return one ? "piece" : "pieces";
        }

        /** The line has an instruction, reference images or a history worth their own block. */
        public boolean hasAgreement() {
            return !supplierNoteLines.isEmpty() || !agreementPhotos.isEmpty() || !priorIssues.isEmpty();
        }

        /** The name already says the colour (a supplier line's name ends in " - colour"), so the sheet need not repeat it. */
        public boolean colourInName() {
            return nameCarriesColour(productName, colour);
        }
    }

    /** One private, supplier-facing visual instruction embedded into the PDF. */
    public record SupplierAgreementPhotoView(
            int position, String caption, String dataUri) {}

    record AgreedUnitPrice(BigDecimal amount, Currency currency) {
        boolean available() {
            return amount != null && currency != null;
        }
    }

    /** Only order fields that may enter the external supplier template context. */
    public record SupplierOrderView(
            String number, ContainerType containerType, LocalDate expectedArrival,
            String trackingReference) {
        static SupplierOrderView from(PurchaseOrder order) {
            return new SupplierOrderView(order.number(), order.containerType(),
                    order.expectedArrival(), order.trackingReference());
        }
    }

    /** One portrait-order total; separate currencies are never silently combined. */
    public record PurchaseTotal(String currency, String amount) {}

    private record Prepared(List<LineView> lines, List<PurchaseTotal> purchaseTotals,
                            BigDecimal purchaseTotalEur, int missingPurchasePrices,
                            int missingEurPrices, int purchasePieces,
                            int purchaseCartons, BigDecimal totalDeliveryCostEur,
                            String purchaseCbm,
                            /* The different products, and whether one figure per stuk for the container means anything. */
                            int productCount, boolean containerAverage,
                            /* Under the landed total: the one product's figure, or the range of the products' own. */
                            List<UnitRow> unitRows,
                            /* One product sold per display: the container's landed unit cost is per display. */
                            boolean perSet) {
        boolean hasExtraColumn() {
            return lines.stream().anyMatch(line ->
                    line.extraRevenueEur() != null && line.extraRevenueEur().signum() != 0);
        }

        /** Inspection and other costs get their own column once a key spreads them over the lines. */
        boolean hasSeparateColumn() {
            return lines.stream().anyMatch(line ->
                    line.separateEur() != null && line.separateEur().signum() != 0);
        }

        /** Header span of the cost breakdown group on the landscape sheet. */
        int breakdownColumns() {
            return 5 + (hasExtraColumn() ? 1 : 0) + (hasSeparateColumn() ? 1 : 0);
        }

        /** The product column gives 15 mm to every optional cost column, matching the colgroup. */
        int landscapeProductMm() {
            return 93 - 15 * (breakdownColumns() - 5);
        }
    }

    public record SupplierAgreementGroup(String reference, List<String> appliesTo,
            List<NoteLine> noteLines, List<SupplierAgreementPhotoView> photos) {
        /** A compact source identity repeats on continuation pages; the full applicability list can paginate. */
        public String firstVariant() { return appliesTo.isEmpty() ? "" : appliesTo.getFirst(); }
    }

    private record SupplierPrepared(List<SupplierLineView> lines, List<SupplierAgreementGroup> agreements,
                                    Map<String, CartonLabelPdf.Label> sheets) {}

    /**
     * @param showRevenue shows the desired extra revenue as its own line.
     *                    Off, it stays in the total but out of sight.
     */
    public Document render(PurchaseOrder order, LandedCost costing, Supplier supplier,
                           boolean showRevenue, List<PurchasePayment> payments,
                           PurchaseOrderService.Payable payable) {
        return render(order, costing, supplier, showRevenue, payments, payable, Layout.LANDSCAPE);
    }

    /**
     * Builds either the wide internal calculation or the portrait read copy.
     * Portrait is always supplier-safe: a stray {@code showRevenue=true}
     * cannot make landed cost, margin or payment history appear on it.
     */
    public Document render(PurchaseOrder order, LandedCost costing, Supplier supplier,
                           boolean showRevenue, List<PurchasePayment> payments,
                           PurchaseOrderService.Payable payable, Layout requestedLayout) {
        return render(order, costing, supplier, showRevenue, payments, payable,
                requestedLayout, Audience.STANDARD);
    }

    /**
     * Renders an explicit audience. Supplier output uses a distinct minimal
     * data model even though it reuses the portrait paper design.
     */
    public Document render(PurchaseOrder order, LandedCost costing, Supplier supplier,
                           boolean showRevenue, List<PurchasePayment> payments,
                           PurchaseOrderService.Payable payable, Layout requestedLayout,
                           Audience requestedAudience) {
        return render(order, costing, supplier, showRevenue, payments, payable,
                requestedLayout, requestedAudience, PdfOptions.defaults());
    }

    /** Renders the optional normal-portrait fields without changing the other contracts. */
    public Document render(PurchaseOrder order, LandedCost costing, Supplier supplier,
                           boolean showRevenue, List<PurchasePayment> payments,
                           PurchaseOrderService.Payable payable, Layout requestedLayout,
                           Audience requestedAudience, PdfOptions requestedOptions) {
        return render(order, costing, supplier, showRevenue, payments, payable,
                requestedLayout, requestedAudience, requestedOptions, null);
    }

    /** The endpoint passes the reconciliation of the same payment-ledger snapshot. */
    public Document render(PurchaseOrder order, LandedCost costing, Supplier supplier,
                           boolean showRevenue, List<PurchasePayment> payments,
                           PurchaseOrderService.Payable payable, Layout requestedLayout,
                           Audience requestedAudience, PdfOptions requestedOptions,
                           PurchaseReconciliation reconciliation) {
        return render(order, costing, supplier, showRevenue, payments, payable, requestedLayout,
                requestedAudience, requestedOptions, reconciliation, Design.V2);
    }

    /**
     * The same document in the chosen design. Both designs read the same data; V1 renders the
     * templates of before 2026-11-18 in DejaVu Sans, exactly as they printed then.
     */
    public Document render(PurchaseOrder order, LandedCost costing, Supplier supplier,
                           boolean showRevenue, List<PurchasePayment> payments,
                           PurchaseOrderService.Payable payable, Layout requestedLayout,
                           Audience requestedAudience, PdfOptions requestedOptions,
                           PurchaseReconciliation reconciliation, Design requestedDesign) {
        boolean classic = requestedDesign == Design.V1;
        Layout layout = requestedLayout == null ? Layout.LANDSCAPE : requestedLayout;
        Audience audience = requestedAudience == null ? Audience.STANDARD : requestedAudience;
        audience.validate(layout);
        PdfOptions options = (requestedOptions == null ? PdfOptions.defaults() : requestedOptions)
                .normalized(layout, audience);
        boolean supplierAudience = audience == Audience.SUPPLIER;
        boolean internal = !supplierAudience && layout == Layout.LANDSCAPE && showRevenue;
        PurchaseCostLabels costLabels = PurchaseCostLabels.forOrder(
                order, supplier, receivingLocationName(order));
        String notes = order.notes() == null || order.notes().isBlank()
                ? null : order.notes().strip();
        Template template = layout == Layout.PORTRAIT
                ? (classic ? classicPortraitTemplate : portraitTemplate)
                : (classic ? classicLandscapeTemplate : landscapeTemplate);
        TemplateInstance instance = template
                .data("order", supplierAudience ? SupplierOrderView.from(order) : order)
                .data("supplierName", supplier == null ? "-" : supplier.name())
                .data("supplierAddressLines", supplierAddress(supplier))
                .data("supplierContactLine", contactLine(supplier))
                .data("costLabels", costLabels)
                .data("orderDate", DocumentFormat.be(order.orderDate()))
                .data("logo", brand.logoDataUri())
                .data("company", company.get())
                .data("portrait", layout == Layout.PORTRAIT)
                .data("supplierMode", supplierAudience)
                .data("showSupplier", options.showSupplier())
                .data("showPrices", options.showPrices())
                .data("showUnitPrice", options.showPrices() && options.includeUnitPrice())
                .data("showEur", options.showEur())
                .data("eurOnly", options.eurOnly())
                .data("priceBasis", priceBasis(order))
                .data("showEnrosedCost", options.includeEnrosedCost())
                .data("showEnrosedUnitCost", options.includeEnrosedUnitCost())
                .data("showPaymentTerms", options.showPaymentTerms());

        Map<String, CartonLabelPdf.Label> sheets = Map.of();
        if (supplierAudience) {
            SupplierPrepared prepared = prepareSupplier(order, costing, !classic);
            sheets = prepared.sheets();
            // Do not expose the image storage keys or product objects to the supplier template.
            instance.data("cartonReferences", List.copyOf(sheets.keySet()));
            instance.data("supplierLines", prepared.lines())
                    .data("supplierTotals", supplierTotals(prepared.lines()))
                    .data("supplierAgreements", prepared.agreements())
                    .data("hasAgreements", !prepared.agreements().isEmpty()
                            || prepared.lines().stream().anyMatch(SupplierLineView::hasAgreement))
                    .data("supplierTradeTerm", supplierTradeTerm(prepared.lines()));
        } else {
            /* Landscape keeps its historical contract: every packing fact, always. */
            boolean fullPacking = layout == Layout.LANDSCAPE;
            Prepared prepared = prepare(order, costing,
                    options.includeEnrosedCost() || options.includeEnrosedUnitCost(),
                    fullPacking || options.showOuterCarton(), fullPacking || options.showBarcode());
            List<SeparateCostRow> separateCosts = separateCostRows(costing,
                    fullPacking || options.showSeparateCosts());
            instance.data("costing", costing)
                    .data("lines", prepared.lines())
                    .data("purchaseTotals", prepared.purchaseTotals())
                    .data("purchaseTotalEur", prepared.purchaseTotalEur())
                    .data("purchaseTotalEurAvailable", prepared.missingEurPrices() == 0)
                    .data("missingPurchasePrices", prepared.missingPurchasePrices())
                    .data("missingDisplayedPrices", options.eurOnly()
                            ? prepared.missingEurPrices() : prepared.missingPurchasePrices())
                    .data("purchasePieces", prepared.purchasePieces())
                    .data("purchaseCartons", prepared.purchaseCartons())
                    .data("purchaseCbm", prepared.purchaseCbm())
                    .data("hasExtraColumn", prepared.hasExtraColumn())
                    .data("hasSeparateColumn", prepared.hasSeparateColumn())
                    /* An average per stuk over different products says nothing: then it is read per product. */
                    .data("containerAverage", prepared.containerAverage())
                    .data("containerPerSet", prepared.perSet())
                    .data("unitRows", prepared.unitRows())
                    .data("dutyRateRange", dutyRateRange(costing))
                    .data("breakdownColumns", prepared.breakdownColumns())
                    .data("landscapeProductMm", prepared.landscapeProductMm())
                    .data("productColumnMm", productColumnMm(options))
                    /* Apart from the piece price, the printed costs join the bottom line; spread by a key they are in it already. */
                    .data("totalDeliveryCostEur", deliveryTotalPrinted(prepared.totalDeliveryCostEur(), costing, separateCosts))
                    /* Landscape keeps every internal figure; portrait lets the buyer
                       leave the inspection and other costs off a copy. */
                    .data("separateCosts", separateCosts)
                    .data("hasSeparateCosts", !separateCosts.isEmpty())
                    .data("separateCostsTotalLabel", separateCostsTotalLabel(costing))
                    .data("totalWithSeparateCostsEur", layout == Layout.PORTRAIT
                            ? deliveryTotalPrinted(prepared.totalDeliveryCostEur(), costing, separateCosts)
                            : costing.totals().totalWithSeparateCostsEur())
                    .data("statusLabel", statusLabel(order.status()))
                    .data("unifiedUsdToEur", sameRate(order))
                    .data("timeline", timeline(order))
                    .data("createdBy", internal ? order.createdBy() : null)
                    .data("paymentTermsLabel", order.paymentTermsLabel())
                    .data("schedule", schedule(order, payable))
                    .data("paymentRows", paymentRows(payments))
                    .data("payableView", payableView(payments, payable, reconciliation != null
                            ? reconciliation : payable == null ? null
                            : new PurchaseReconciliationCalculator().calculate(order, costing, payable,
                                    payments == null ? List.of() : payments), order.inspectionPaidViaSupplier()))
                    .data("notesText", internal ? notes : null)
                    .data("usdRateGoods", rate(order.usdToEurGoods()))
                    .data("usdRateTransport", rate(order.usdToEurTransport()))
                    .data("cnyRate", rate(order.cnyToUsd()))
                    .data("showRevenue", internal);
        }
        String html = instance.render();

        String suffix = supplierAudience
                ? "-supplier"
                : layout == Layout.PORTRAIT
                ? "-inkooporder-verticaal"
                : internal ? "-interne-calculatie" : "-inkooporder-horizontaal";
        byte[] content = classic ? classicFonts.render(html)
                : sheets.isEmpty() ? fonts.render(html) : renderSupplier(html, sheets);
        return new Document(order.number() + suffix + ".pdf", content, "application/pdf");
    }

    private byte[] renderSupplier(String html, Map<String, CartonLabelPdf.Label> sheets) {
        return fonts.renderWithOverlay(html, renderer -> {
            // Resolve the reserved sheets by ID, never by guessing the length of the manual agreements.
            var slots = renderer.findPagePositionsByID(Pattern.compile("carton-C[0-9]+"));
            List<CartonLabelPdf.AgreementPage> pages = new ArrayList<>();
            var seen = new java.util.HashSet<Integer>();
            var remaining = new HashMap<>(sheets);
            for (var slot : slots) {
                String reference = slot.getId().substring("carton-".length());
                var label = remaining.remove(reference);
                int page = slot.getPageNo();
                if (label == null || page < 1 || page >= renderer.getPdfDocument().getNumberOfPages() - 1
                        || !seen.add(page)) {
                    throw new IllegalStateException("Invalid carton agreement page for " + reference);
                }
                pages.add(new CartonLabelPdf.AgreementPage(page, reference, label));
            }
            if (!remaining.isEmpty()) throw new IllegalStateException("Missing carton agreement pages");
            cartonBarcodes.drawAgreements(renderer.getPdfDocument(), pages);
        });
    }

    private SupplierPrepared prepareSupplier(PurchaseOrder order, LandedCost costing, boolean withCartons) {
        Map<String, CartonLabelPdf.Label> sheets = new java.util.LinkedHashMap<>();
        Map<Long, Product> catalog = products.list().stream()
                .filter(product -> product.id() != null)
                .collect(Collectors.toMap(Product::id, Function.identity(), (left, right) -> left));
        /* Who makes what at this supplier (its rows, else the product's own supplier), read once. */
        Map<Long, ProductSupplier> offers = resolver().offersFor(order.supplierId(), catalog);
        Map<Long, Product> byId = PurchasePriceResolver.priced(offers, catalog);
        Map<Long, LandedCost.Line> costingLines = costing.lines().stream()
                .filter(line -> line.productId() != null)
                .collect(Collectors.toMap(LandedCost.Line::productId, Function.identity(), (left, right) -> left));
        Map<String, String> photoCache = new HashMap<>();
        Map<String, List<SupplierAgreementPhotoView>> agreementPhotoCache = new HashMap<>();
        Map<Long, ProductSupplierAgreementService.ResolvedAgreement> resolvedAgreements = new HashMap<>();
        Map<String, SupplierAgreementGroup> groupedAgreements = new java.util.LinkedHashMap<>();
        List<SupplierLineView> lines = new ArrayList<>();
        /* One read of the order book serves every line: what arrived short or
           damaged before is printed as a warning the supplier signs for. */
        List<PurchaseOrder> history = orders == null ? List.of() : orders.findAll();

        int position = 0;
        for (PurchaseOrderLine orderLine : order.lines()) {
            if (orderLine == null) continue;
            position++;
            Product product = byId.get(orderLine.productId());
            LandedCost.Line costingLine = costingLines.get(orderLine.productId());
            AgreedUnitPrice price = agreedUnitPrice(orderLine, product);
            int orderedQuantity = orderLine.ordered();
            int orderedCartons = product == null || product.carton() == null
                    ? (costingLine == null ? 0 : Math.max(0, costingLine.cartons()))
                    : product.carton().cartonsFor(orderedQuantity);
            /* The supplier makes it (its row, or the product's own supplier): its agreement may print. */
            ProductSupplier offer = product == null ? null : offers.get(product.id());
            boolean matchingSupplier = product != null && order.supplierId() != null && offer != null;
            Carton carton = product == null ? null : product.carton();
            PackagingFacts packaging = supplierPackaging(product);
            boolean display = product != null && product.packaging().soldAsDisplay();
            String productName = product == null
                    ? (costingLine == null ? "Product #" + orderLine.productId() : costingLine.productName())
                    : supplierProductName(product);
            String cartonReference = null;
            String cartonEan = product == null || product.barcodes() == null
                    ? null : blankToNull(product.barcodes().outer());
            if (withCartons) {
                // A purchase order has one line per product. Colours with shared instructions
                // still need individual carton sheets, including orders without manual instructions.
                var label = cartonBarcodes.agreementLabel(product, orderedQuantity);
                if (label != null) {
                    cartonReference = "C" + position;
                    sheets.put(cartonReference, label);
                } else {
                    cartonEan = null;
                }
                if (product != null && CartonLabelPdf.isSleevedStem(product.sku())) {
                    productName = CartonLabelPdf.artworkName(product.sku(), productName);
                    packaging = new PackagingFacts(packaging.main(), null, packaging.ean());
                }
            }

            if (matchingSupplier) {
                /* The Voorkeur's agreement (colour-shared links included), or another supplier's row's own. */
                boolean voorkeur = Objects.equals(product.supplierId(), order.supplierId());
                var agreement = resolvedAgreements.computeIfAbsent(product.id(), id -> voorkeur
                        ? effectiveSupplierAgreements.resolve(id)
                        : effectiveSupplierAgreements.resolve(id, order.supplierId()));
                if (agreement.available() && Objects.equals(agreement.supplierId(), order.supplierId())
                        && (notBlank(agreement.note()) || !agreement.photos().isEmpty())) {
                    var group = groupedAgreements.computeIfAbsent(agreement.groupKey(), key ->
                            new SupplierAgreementGroup("A" + (groupedAgreements.size() + 1), new ArrayList<>(),
                                    noteLines(agreement.note()), agreementPhotoCache.computeIfAbsent(
                                            agreement.sourceProductId() + ":" + agreement.supplierId(),
                                            ignored -> supplierAgreementPhotoViews(agreement.sourceProductId(),
                                                    voorkeur ? null : agreement.supplierId()))));
                    String unit = withCartons && display ? (orderedQuantity == 1 ? " display" : " displays") : " pcs";
                    group.appliesTo().add("Line " + position + " · " + productName
                            + " · SKU " + product.sku() + " · " + supplierColour(product)
                            + " · " + orderedQuantity + unit);
                }
            }

            lines.add(new SupplierLineView(
                    orderLine.productId(), product == null ? null : product.sku(),
                    productName,
                    photo(product, photoCache, true), supplierProductSpecs(product),
                    piecesPerCarton(product), ean(product),
                    List.of(), List.of(),
                    orderLine.productId() == null ? List.of()
                            : be.enrosed.sourcing.application.ReceiptIssues.forProduct(history,
                                    reportedMovements(orderLine.productId()), orderLine.productId(), order.id(),
                                    order.supplierId()),
                    orderedQuantity, orderedCartons, cartonCbm(product),
                    lineCbm(product, orderedCartons), lineCbmValue(product, orderedCartons),
                    price.amount(), price.currency(),
                    orderLine == null ? "EXW" : orderLine.priceBasis().name(),
                    price.available(),
                    position, supplierColour(product),
                    product == null ? null : dimensionValue(product.dimensions()),
                    packaging.main(),
                    carton == null ? null : dimensionValue(carton.dimensions()),
                    carton == null ? null : DocumentFormat.kg(carton.weightKg()),
                    cartonEan, packaging.pieces(), packaging.ean(),
                    supplierReference(order, orderLine, offer), display, cartonReference));
        }
        return new SupplierPrepared(List.copyOf(lines), groupedAgreements.values().stream()
                .map(group -> new SupplierAgreementGroup(group.reference(), List.copyOf(group.appliesTo()),
                        group.noteLines(), group.photos())).toList(), sheets);
    }

    /** The stock lines that name a container: what the warehouse reported after receipt. */
    private List<be.enrosed.catalog.domain.StockMovement> reportedMovements(long productId) {
        if (locations == null || !locations.isResolvable()) return List.of();
        return locations.get().movementsFor(productId);
    }

    /** The line's own snapshot; a concept line, not placed yet, prints the row's reference as it is now. */
    private static String supplierReference(PurchaseOrder order, PurchaseOrderLine line, ProductSupplier offer) {
        String snapshot = line == null ? null : blankToNull(line.supplierReference());
        if (snapshot != null) return snapshot;
        if (order.status() != PurchaseOrderStatus.CONCEPT || offer == null) return null;
        return blankToNull(offer.supplierReference());
    }

    /** The reference images of one supplier's agreement on its source product; null = that product's Voorkeur. */
    private List<SupplierAgreementPhotoView> supplierAgreementPhotoViews(long productId, Long supplierId) {
        List<SupplierAgreementPhotoView> views = new ArrayList<>();
        for (ProductSupplierAgreementPhotoService.AgreementPhoto photo : supplierId == null
                ? supplierAgreementPhotos.list(productId) : supplierAgreementPhotos.list(productId, supplierId)) {
            String dataUri = null;
            try (InputStream data = supplierAgreementPhotos.open(productId, photo.id()).data()) {
                dataUri = imageEncoder.encodeContained(data.readAllBytes(), 900, 600, Color.WHITE);
            } catch (Exception exception) {
                LOG.warnf("Afspraakfoto %d kon niet in leveranciers-PDF: %s",
                        photo.id(), exception.getMessage());
            }
            if (dataUri != null && !dataUri.isBlank()) {
                views.add(new SupplierAgreementPhotoView(
                        photo.position() + 1, photo.caption(), dataUri));
            }
        }
        return List.copyOf(views);
    }

    private static String supplierTradeTerm(List<SupplierLineView> lines) {
        List<String> bases = lines.stream()
                .filter(SupplierLineView::priceAvailable)
                .map(SupplierLineView::priceBasis)
                .filter(PdfPurchaseRenderer::notBlank)
                .map(String::strip)
                .distinct()
                .toList();
        return bases.size() == 1 ? bases.getFirst() : "Per line";
    }

    private Prepared prepare(PurchaseOrder order, LandedCost costing,
                             boolean includeOrderedCosts, boolean showOuterCarton,
                             boolean showBarcode) {
        /* The products as this container's supplier sells them, before the agreed unit price is read. */
        Map<Long, Product> byId = resolver().forOrder(order, products.list().stream()
                .filter(product -> product.id() != null)
                .collect(Collectors.toMap(Product::id, Function.identity(), (left, right) -> left)));
        LandedCost orderedCosting = includeOrderedCosts
                ? landedCosts.calculateForOrderedQuantities(order, byId) : null;
        Map<Long, LandedCost.Line> orderedCostsByProduct = orderedCosting == null
                ? Map.of()
                : orderedCosting.lines().stream().collect(Collectors.toMap(
                        LandedCost.Line::productId, Function.identity(), (left, right) -> left));
        Map<Long, PurchaseOrderLine> orderLines = order.lines().stream()
                .filter(line -> line != null && line.productId() != null)
                .collect(Collectors.toMap(PurchaseOrderLine::productId, Function.identity(),
                        (left, right) -> left));
        Map<String, String> photoCache = new HashMap<>();
        Map<Currency, BigDecimal> totals = new EnumMap<>(Currency.class);
        List<LineView> lines = new ArrayList<>();
        int missingPrices = 0;
        int missingEurPrices = 0;
        int purchasePieces = 0;
        int purchaseCartonCount = 0;
        BigDecimal purchaseCbmSum = null;
        BigDecimal purchaseTotalEur = BigDecimal.ZERO;
        BigDecimal totalDeliveryCostEur = orderedCosting == null
                ? BigDecimal.ZERO : orderedCosting.totals().totalEur();

        int position = 0;
        for (LandedCost.Line costingLine : costing.lines()) {
            position++;
            Product product = byId.get(costingLine.productId());
            PurchaseOrderLine orderLine = orderLines.get(costingLine.productId());
            AgreedUnitPrice price = agreedUnitPrice(orderLine, product);
            Carton carton = product == null ? null : product.carton();
            PackagingFacts packaging = internalPackaging(product, showBarcode);
            BigDecimal unitPrice = price.amount();
            Currency currency = price.currency();
            int purchaseQuantity = orderLine != null && orderLine.orderedQuantity() != null
                    ? orderLine.orderedQuantity() : costingLine.quantity();
            int purchaseCartons = product == null || product.carton() == null
                    ? costingLine.cartons() : product.carton().cartonsFor(purchaseQuantity);
            purchasePieces += purchaseQuantity;
            purchaseCartonCount += purchaseCartons;
            if (costingLine.cbm() != null) {
                purchaseCbmSum = (purchaseCbmSum == null ? BigDecimal.ZERO : purchaseCbmSum).add(costingLine.cbm());
            }
            LandedCost.Line orderedCostLine = orderedCostsByProduct.get(costingLine.productId());
            boolean priceAvailable = price.available();
            BigDecimal lineTotal = priceAvailable
                    ? unitPrice.multiply(BigDecimal.valueOf(purchaseQuantity)) : null;
            BigDecimal unitEur = priceAvailable
                    ? purchasePriceEur(unitPrice, currency, order) : null;
            BigDecimal lineTotalEur = unitEur == null
                    ? null : unitEur.multiply(BigDecimal.valueOf(purchaseQuantity));
            if (priceAvailable) {
                totals.merge(currency, lineTotal, BigDecimal::add);
            } else {
                missingPrices++;
            }
            boolean eurPriceAvailable = unitEur != null && lineTotalEur != null;
            if (eurPriceAvailable) {
                purchaseTotalEur = purchaseTotalEur.add(lineTotalEur);
            } else {
                missingEurPrices++;
            }
            String priceBasis = orderLine == null
                    ? "EXW" : orderLine.priceBasis().name();
            lines.add(new LineView(
                    costingLine.productId(), product == null ? null : product.sku(),
                    costingLine.productName(), photo(product, photoCache),
                    productSpecs(product, false, showOuterCarton, showBarcode),
                    piecesPerCarton(product),
                    costingLine.quantity(), costingLine.cartons(), purchaseQuantity, purchaseCartons,
                    costingLine.cbm(),
                    costingLine.goodsUsd(), costingLine.goodsEur(), costingLine.originEur(),
                    costingLine.freightEur(), costingLine.customsValueEur(),
                    costingLine.dutyRatePct(), costingLine.dutyEur(),
                    costingLine.destinationEur(), costingLine.extraRevenueEur(),
                    costingLine.totalEur(), costingLine.landedUnitEur(),
                    orderedCostLine == null ? null : orderedCostLine.totalEur(),
                    orderedCostLine == null ? null : orderedCostLine.landedUnitEur(),
                    unitPrice, lineTotal, unitEur, lineTotalEur,
                    currency, priceBasis, priceAvailable,
                    eurPriceAvailable,
                    priceAvailable && currency != Currency.EUR && unitEur != null,
                    cbmText(costingLine.cbm()),
                    position,
                    showBarcode ? blankToNull(ean(product)) : null,
                    product == null ? null : blankToNull(product.colour()),
                    product == null ? null : dimensionValue(product.dimensions()),
                    packaging.main(),
                    !showOuterCarton || carton == null ? null : dimensionValue(carton.dimensions()),
                    !showOuterCarton || carton == null ? null : DocumentFormat.kg(carton.weightKg()),
                    !showOuterCarton || carton == null ? null : cbmText(carton.cbm()),
                    !showOuterCarton || !showBarcode || product == null || product.barcodes() == null
                            ? null : blankToNull(product.barcodes().outer()),
                    packaging.pieces(), packaging.ean(),
                    Money.nz(costingLine.separateEur()),
                    landedPieceEur(costingLine, product)));
        }

        List<PurchaseTotal> purchaseTotals = new ArrayList<>();
        totals.forEach((currency, amount) -> purchaseTotals.add(
                new PurchaseTotal(currency.name(), DocumentFormat.money(amount))));
        List<Long> productIds = costing.lines().stream().map(LandedCost.Line::productId).toList();
        int productCount = ReconciliationUnits.productCount(productIds);
        boolean containerAverage = ReconciliationUnits.containerAverage(productIds);
        boolean perSet = containerAverage && costing.lines().stream()
                .anyMatch(line -> setPieces(byId.get(line.productId())) > 1);
        return new Prepared(List.copyOf(lines), List.copyOf(purchaseTotals), purchaseTotalEur,
                missingPrices, missingEurPrices, purchasePieces,
                purchaseCartonCount, totalDeliveryCostEur, cbmText(purchaseCbmSum),
                productCount, containerAverage, unitRows(costing, byId, productCount, containerAverage), perSet);
    }

    /** A row under the landed total of the internal calculation: "Gemiddeld per stuk", "Per display", a range. */
    public record UnitRow(String label, String note, String value) {}

    /**
     * What the internal calculation prints under its landed total. One
     * product keeps its figure ("Gemiddeld per stuk"; a display "Per display"
     * and "Per stuk"). Several products get no average: the lowest and highest
     * of their own figures per stuk, or per display and per stuk when every
     * product is sold per display; "per product" when none is known.
     */
    static List<UnitRow> unitRows(LandedCost costing, Map<Long, Product> byId, int productCount,
                                  boolean containerAverage) {
        LandedCost.Totals totals = costing.totals();
        if (containerAverage) {
            Product product = costing.lines().isEmpty() ? null : byId.get(costing.lines().getFirst().productId());
            int pieces = setPieces(product);
            if (pieces <= 1 || totals.pieces() <= 0) {
                return List.of(new UnitRow("Gemiddeld per stuk", null, DocumentFormat.unit(totals.averageUnitEur())));
            }
            BigDecimal perPiece = Money.nz(totals.totalEur()).divide(
                    BigDecimal.valueOf((long) totals.pieces() * pieces), Money.UNIT_SCALE, RoundingMode.HALF_UP);
            return List.of(new UnitRow("Per display", null, DocumentFormat.unit(totals.averageUnitEur())),
                    new UnitRow("Per stuk", pieces + " " + pieceNames(product) + " per display",
                            DocumentFormat.unit(perPiece)));
        }
        List<ReconciliationUnits.UnitFigure> figures = new ArrayList<>();
        for (LandedCost.Line line : costing.lines()) {
            if (line.quantity() <= 0 || line.landedUnitEur() == null) continue;
            Product product = byId.get(line.productId());
            BigDecimal perPiece = landedPieceEur(line, product);
            figures.add(new ReconciliationUnits.UnitFigure(line.landedUnitEur(),
                    perPiece == null ? line.landedUnitEur() : perPiece, perPiece != null));
        }
        ReconciliationUnits.UnitRange range = ReconciliationUnits.range(figures);
        String products = productCount + " producten";
        if (range == null) return List.of(new UnitRow("Per stuk", products, "per product"));
        if (range.perSet()) {
            return List.of(new UnitRow("Per display", products, rangeText(range.low(), range.high())),
                    new UnitRow("Per stuk", null, rangeText(range.pieceLow(), range.pieceHigh())));
        }
        boolean anySet = figures.stream().anyMatch(ReconciliationUnits.UnitFigure::set);
        return List.of(new UnitRow("Per stuk", anySet ? products + " · displays per stuk" : products,
                rangeText(range.low(), range.high())));
    }

    /**
     * The duty rates of products with different rates ("0 % – 12 % per
     * product"), where one effective rate over them would be an average that
     * matches none; null when every line has the same rate.
     */
    static String dutyRateRange(LandedCost costing) {
        List<BigDecimal> rates = costing.lines().stream().map(LandedCost.Line::dutyRatePct)
                .filter(Objects::nonNull).toList();
        BigDecimal low = rates.stream().min(BigDecimal::compareTo).orElse(null);
        BigDecimal high = rates.stream().max(BigDecimal::compareTo).orElse(null);
        if (low == null || low.compareTo(high) == 0) return null;
        return DocumentFormat.pct(low) + " – " + DocumentFormat.pct(high) + " per product";
    }

    /** "2,58 – 8,06 EUR"; one figure when every product has the same. */
    static String rangeText(BigDecimal low, BigDecimal high) {
        if (low == null || high == null) return "per product";
        return low.compareTo(high) == 0 ? DocumentFormat.unit(low)
                : DocumentFormat.moneyUnit(low) + " – " + DocumentFormat.unit(high);
    }

    /** The pieces in one sales unit of a product sold per display; 1 for a product sold per piece. */
    static int setPieces(Product product) {
        Packaging packaging = product == null ? null : product.packaging();
        return packaging != null && packaging.soldAsDisplay() ? Math.max(1, packaging.unitPieces()) : 1;
    }

    /** "rozen" for a display of roses, "stuks" otherwise. */
    private static String pieceNames(Product product) {
        Packaging packaging = product == null ? null : product.packaging();
        return packaging == null ? "stuks" : UnitNames.other(packaging.unitKey(), Language.NL);
    }

    /** A display line's landed cost per stuk: the line total over its pieces, never the rounded display figure divided. */
    static BigDecimal landedPieceEur(LandedCost.Line line, Product product) {
        int pieces = setPieces(product);
        if (pieces <= 1 || line.quantity() <= 0 || line.totalEur() == null) return null;
        return line.totalEur().divide(BigDecimal.valueOf((long) line.quantity() * pieces),
                Money.UNIT_SCALE, RoundingMode.HALF_UP);
    }

    /**
     * Converts the agreed purchase snapshot with the order's pinned goods
     * rate. It deliberately does not reuse landed-cost goodsEur: that figure
     * can contain extra unit costs and received rather than ordered quantity.
     */
    private BigDecimal purchasePriceEur(BigDecimal amount, Currency currency,
                                        PurchaseOrder order) {
        if (amount == null || currency == null) return null;
        if (currency == Currency.EUR) return amount;
        if (!positive(order.usdToEurGoods())) return null;
        if (currency == Currency.CNY && !positive(order.cnyToUsd())) return null;
        return currencies.toEur(amount, currency, order.cnyToUsd(), order.usdToEurGoods());
    }

    private String receivingLocationName(PurchaseOrder order) {
        if (order == null || order.receivingLocationId() == null
                || locations == null || !locations.isResolvable()) return null;
        try {
            String name = locations.get().location(order.receivingLocationId()).name();
            return name == null || name.isBlank() ? null : name.strip();
        } catch (RuntimeException unavailable) {
            LOG.warnf("Ontvangstlocatie %s kon niet in inkoop-PDF worden benoemd: %s",
                    order.receivingLocationId(), unavailable.getMessage());
            return null;
        }
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    /**
     * A purchase amount and its currency are one value. An explicit line pair
     * wins; a wholly empty legacy line falls back to the complete product pair.
     * A partial pair is treated as unavailable instead of inventing a mixture.
     */
    static AgreedUnitPrice agreedUnitPrice(PurchaseOrderLine line, Product product) {
        if (line != null) {
            boolean hasAmount = line.exwPrice() != null;
            boolean hasCurrency = line.exwCurrency() != null;
            if (hasAmount && hasCurrency) {
                return new AgreedUnitPrice(line.exwPrice(), line.exwCurrency());
            }
            if (hasAmount || hasCurrency) {
                return new AgreedUnitPrice(null, null);
            }
        }
        if (product != null && product.exwPrice() != null && product.exwCurrency() != null) {
            return new AgreedUnitPrice(product.exwPrice(), product.exwCurrency());
        }
        return new AgreedUnitPrice(null, null);
    }

    private String photo(Product product, Map<String, String> cache) {
        return photo(product, cache, false);
    }

    private String photo(Product product, Map<String, String> cache, boolean contained) {
        Photo photo = product == null ? null : product.primaryPhoto();
        if (photo == null || photo.storageKey() == null || photo.storageKey().isBlank()) return null;
        String encoded = cache.computeIfAbsent(photo.storageKey(), storageKey -> {
            try (InputStream data = products.photoData(storageKey)) {
                byte[] bytes = data.readAllBytes();
                String value = contained
                        ? imageEncoder.encodeContained(bytes, 360, 360, Color.WHITE)
                        : imageEncoder.encode(bytes, 320);
                return value == null ? "" : value;
            } catch (Exception exception) {
                LOG.warnf("Productfoto %s kon niet in inkoop-PDF: %s",
                        storageKey, exception.getMessage());
                return "";
            }
        });
        return encoded.isBlank() ? null : encoded;
    }

    private static List<String> supplierAddress(Supplier supplier) {
        return supplier == null ? List.of() : supplier.documentAddressLines();
    }

    /** Compact, factual product and packing detail; no long marketing copy. */
    static List<ProductSpec> productSpecs(Product product) {
        return productSpecs(product, false, true, true);
    }

    /** English product and packing detail for the supplier agreement. */
    static List<ProductSpec> supplierProductSpecs(Product product) {
        return productSpecs(product, true, true, true);
    }

    private static List<ProductSpec> productSpecs(Product product, boolean supplierFacing,
                                                  boolean showOuterCarton,
                                                  boolean showBarcode) {
        if (product == null) return List.of();
        List<ProductSpec> details = new ArrayList<>();
        String variant = product.variantSize(); // One language-neutral Maat for supplier and us.
        if (notBlank(variant)) details.add(new ProductSpec("Variant", variant.strip()));

        /* One row per thing you can hold - product, packaging, carton - each
           reading sizes, count, volume, weight and, on its own line, the
           barcode. Sizes are bare numbers; the axis order (W × D × H) is
           said once above the table. */
        String pieceBarcode = showBarcode && !supplierFacing ? ean(product) : null;
        addSpec(details, "Product",
                parts(dimensionValue(product.dimensions()), weightText(product.dimensions())),
                eanText(pieceBarcode));

        Packaging packaging = product.packaging();
        if (packaging != null && packaging.isPresent()) {
            boolean display = packaging.kind() == be.enrosed.catalog.domain.PackagingKind.DISPLAY;
            Integer packagedPieces = packaging.unitPieces() > 1 ? packaging.unitPieces() : null;
            String packagingLabel = display ? "Display" : (supplierFacing ? "Gift packaging" : "Geschenkverpakking");
            addSpec(details, packagingLabel,
                    parts(dimensionValue(packaging.dimensions()),
                            packagedPieces == null ? null : packagedPieces
                                    + (supplierFacing ? " pieces" : " stuks") + (display ? " per display" : ""),
                            weightText(packaging.dimensions())),
                    showBarcode ? eanText(packaging.barcode()) : null);
        }

        Carton carton = product.carton();
        String outerBarcode = !showBarcode || product.barcodes() == null ? null : product.barcodes().outer();
        if (showOuterCarton) {
            Integer cartonPieces = carton == null || carton.piecesPerCarton() <= 0 ? null : carton.piecesPerCarton();
            addSpec(details, supplierFacing ? "Carton" : "Omdoos",
                    parts(carton == null ? null : dimensionValue(carton.dimensions()),
                            cartonPieces == null ? null : cartonPieces + (supplierFacing
                                    ? (cartonPieces == 1 ? " piece per carton" : " pieces per carton")
                                    : (cartonPieces == 1 ? " stuk per karton" : " stuks per karton")),
                            carton == null ? null : cbmText(carton.cbm()),
                            carton == null ? null : DocumentFormat.kg(carton.weightKg())),
                    eanText(outerBarcode));
        }
        return List.copyOf(details);
    }

    private static void addSpec(List<ProductSpec> target, String label, List<String> parts, String code) {
        if (parts.isEmpty() && code == null) return;
        target.add(new ProductSpec(label, parts, code));
    }

    /** The non-blank values, each kept whole on the page. */
    private static List<String> parts(String... values) {
        List<String> result = new ArrayList<>();
        for (String value : values) if (notBlank(value)) result.add(value.strip());
        return List.copyOf(result);
    }

    /** "0,8 kg" for the thing these sizes describe, or null without a weight. */
    private static String weightText(Dimensions dimensions) {
        return dimensions == null ? null : DocumentFormat.kg(dimensions.weightKg());
    }

    /** "EAN 8712345678906", or null without a barcode. */
    private static String eanText(String barcode) {
        return notBlank(barcode) ? "EAN " + barcode.strip() : null;
    }

    /** "18 × 18 × 22 cm", or null when the sizes are not known. */
    static String dimensionValue(Dimensions dimensions) {
        if (dimensions == null || dimensions.isBlank()) return null;
        return dimension(dimensions.lengthCm()) + " × " + dimension(dimensions.widthCm())
                + " × " + dimension(dimensions.heightCm()) + " cm";
    }

    private static String join(String... parts) {
        List<String> values = new ArrayList<>();
        for (String part : parts) if (notBlank(part)) values.add(part.strip());
        return values.isEmpty() ? null : String.join(" · ", values);
    }

    /**
     * Portrait product column in mm: the 190 mm print width minus every
     * number column the chosen options add. Pinning it keeps the product
     * name and its facts readable whatever the option mix.
     */
    static int productColumnMm(PdfOptions options) {
        int fixed = 6 + 26 + 13 + 14 + 17;
        if (options.showPrices()) fixed += 21 + (options.includeUnitPrice() ? 19 : 0);
        if (options.includeEnrosedCost() || options.includeEnrosedUnitCost()) fixed += 24;
        return 190 - fixed;
    }

    /** "0,048 m³", or null when there is no volume. */
    static String cbmText(BigDecimal cbm) {
        return DocumentFormat.cbm(cbm);
    }

    static BigDecimal lineCbmValue(Product product, int cartons) {
        if (product == null || product.carton() == null || product.carton().cbm() == null || cartons <= 0) return null;
        return product.carton().cbm().multiply(BigDecimal.valueOf(cartons));
    }

    /** The volume of a whole line: cartons times the carton's volume. */
    static String lineCbm(Product product, int cartons) {
        if (product == null || product.carton() == null || product.carton().cbm() == null || cartons <= 0) return null;
        return cbmText(product.carton().cbm().multiply(BigDecimal.valueOf(cartons)));
    }

    /**
     * The inspection and the named other costs as printed inside the landed
     * total, each with the note that it is spread over the piece prices.
     * Empty when nothing is booked or the buyer left them off this copy.
     */
    static List<SeparateCostRow> separateCostRows(LandedCost costing, boolean show) {
        if (!show || costing == null || costing.totals() == null) return List.of();
        List<SeparateCostRow> rows = new ArrayList<>();
        boolean inside = costing.totals().separateCostsInPiecePrice();
        String first = inside ? "in de stukprijs verdeeld" : "apart, niet in de stukprijs";
        String next = inside ? "verdeeld" : "apart";
        BigDecimal inspection = costing.totals().inspectionEur();
        if (inspection != null && inspection.signum() > 0) {
            rows.add(new SeparateCostRow("Inspectie", first, inspection));
        }
        List<OtherCost> others = costing.totals().otherCosts() == null ? List.of() : costing.totals().otherCosts();
        for (OtherCost cost : others) {
            if (!cost.charged()) continue;
            rows.add(new SeparateCostRow(cost.label(), rows.isEmpty() ? first : next, cost.amountEur()));
        }
        return List.copyOf(rows);
    }

    /** The bottom line of the portrait sheet: the piece totals, plus the printed costs when they sit apart from the piece price. */
    static BigDecimal deliveryTotalPrinted(BigDecimal delivery, LandedCost costing, List<SeparateCostRow> printed) {
        if (delivery == null) return null;
        boolean inside = costing != null && costing.totals() != null && costing.totals().separateCostsInPiecePrice();
        if (inside || printed == null || printed.isEmpty()) return delivery;
        return delivery.add(Money.nz(costing.totals().separateCostsEur()));
    }

    /** "Totaal geland incl. inspectie" while the inspection is the only named cost inside the total. */
    static String separateCostsTotalLabel(LandedCost costing) {
        boolean others = costing != null && costing.totals() != null && costing.totals().otherCosts() != null
                && costing.totals().otherCosts().stream().anyMatch(OtherCost::charged);
        if (costing != null && costing.totals() != null && !costing.totals().separateCostsInPiecePrice()) {
            return "Totaal incl. aparte kosten";
        }
        return others ? "Totaal geland incl. inspectie en andere kosten" : "Totaal geland incl. inspectie";
    }

    public record SupplierTotals(int pieces, int cartons, String cbm) {}

    /** Pieces, cartons and volume; the supplier sheet deliberately carries no calculated amounts. */
    static SupplierTotals supplierTotals(List<SupplierLineView> lines) {
        int pieces = 0;
        int cartons = 0;
        BigDecimal cbm = BigDecimal.ZERO;
        boolean anyCbm = false;
        for (SupplierLineView line : lines) {
            pieces += line.orderedQuantity();
            cartons += line.orderedCartons();
            if (line.lineCbmValue() != null) {
                cbm = cbm.add(line.lineCbmValue());
                anyCbm = true;
            }
        }
        return new SupplierTotals(pieces, cartons, anyCbm ? cbmText(cbm) : null);
    }

    /**
     * The supplier knows the article by the internal master name, the one on
     * every earlier order and sample, not by a customer-facing translation.
     * The colour follows in English so a label reads the same in both offices.
     */
    static String supplierProductName(Product product) {
        if (product == null) return null;
        String name = notBlank(product.name()) ? product.name().strip() : product.nameIn(Language.EN);
        String colour = supplierColour(product);
        if (!notBlank(colour)) return name;
        return name + " - " + colour;
    }

    /** English colour when translated, else the colour as entered. */
    static String supplierColour(Product product) {
        if (product == null) return null;
        String colour = product.colourIn(Language.EN);
        if (!notBlank(colour)) colour = product.colour();
        return notBlank(colour) ? colour.strip() : null;
    }

    /** "Geschenkverpakking 20 × 12 × 30 cm", "6 stuks per display" and "EAN …" as three lines; none when sold bare. */
    static PackagingFacts internalPackaging(Product product, boolean showBarcode) {
        return packagingFacts(product, "Geschenkverpakking", "Display", " stuks per display", showBarcode);
    }

    /** "Gift box 20 × 12 × 30 cm", "6 pieces per display" and "EAN …" as three lines; none when sold bare. */
    static PackagingFacts supplierPackaging(Product product) {
        return packagingFacts(product, "Gift box", "Display", " pieces per display", true);
    }

    private static PackagingFacts packagingFacts(Product product, String boxLabel, String displayLabel,
                                                 String piecesSuffix, boolean showBarcode) {
        Packaging packaging = product == null ? null : product.packaging();
        if (packaging == null || !packaging.isPresent()) return PackagingFacts.NONE;
        boolean display = packaging.kind() == be.enrosed.catalog.domain.PackagingKind.DISPLAY;
        String size = dimensionValue(packaging.dimensions());
        String kind = display ? displayLabel : boxLabel;
        return new PackagingFacts(size == null ? kind : kind + " " + size,
                display && packaging.unitPieces() > 1 ? packaging.unitPieces() + piecesSuffix : null,
                showBarcode ? eanText(packaging.barcode()) : null);
    }

    private static String blankToNull(String value) {
        return notBlank(value) ? value.strip() : null;
    }

    private static String supplierDimensionLabel(Dimensions dimensions) {
        return "W × D × H: " + dimension(dimensions.lengthCm())
                + " × " + dimension(dimensions.widthCm())
                + " × " + dimension(dimensions.heightCm()) + " cm";
    }

    private static String dimension(BigDecimal value) {
        return value == null || value.signum() <= 0
                ? "—" : value.stripTrailingZeros().toPlainString();
    }

    /** Null means unknown; never turn missing carton master data into '1'. */
    static Integer piecesPerCarton(Product product) {
        if (product == null || product.carton() == null
                || product.carton().piecesPerCarton() < 1) return null;
        return product.carton().piecesPerCarton();
    }

    /** Product EAN, with the legacy editable piece barcode as a truthful fallback. */
    static String ean(Product product) {
        if (product == null) return null;
        if (notBlank(product.canonicalBarcode())) return product.canonicalBarcode().strip();
        if (product.barcodes() == null || !notBlank(product.barcodes().inner())) return null;
        return product.barcodes().inner().strip();
    }

    /** Supplier instructions are trimmed, but line breaks remain meaningful on paper. */
    static String supplierNote(Product product) {
        if (product == null || !notBlank(product.supplierNote())) return null;
        return product.supplierNote().strip();
    }

    /**
     * One line of the supplier note as the PDF prints it: level 0 is a
     * paragraph line, 1 a point ("- ..."), 2 a sub-point (indented "- ...").
     */
    public record NoteLine(int level, String text) {}

    private static final Pattern NOTE_POINT = Pattern.compile("^(\\s*)[-*\u2022]\\s+(.*)$");

    /**
     * The supplier instruction as the PDF prints it: one table row per line,
     * so a note of up to 4,000 characters paginates without ever cutting a
     * line in two. A paragraph longer than one row is cut at whitespace.
     */
    static List<NoteLine> supplierNoteLines(Product product) {
        return noteLines(supplierNote(product));
    }

    /** The note line by line; blank lines drop, over-long lines are cut at whitespace. */
    static List<NoteLine> noteLines(String note) {
        if (note == null || note.isBlank()) return List.of();
        List<NoteLine> lines = new ArrayList<>();
        for (String raw : note.split("\\r?\\n")) {
            Matcher point = NOTE_POINT.matcher(raw);
            int level = 0;
            String text = raw.strip();
            if (point.matches()) {
                level = point.group(1).replace("\t", "  ").length() >= 2 ? 2 : 1;
                text = point.group(2).strip();
            }
            if (text.isEmpty()) continue;
            for (String piece : cut(text, 1500)) lines.add(new NoteLine(level, piece));
        }
        return lines;
    }

    private static List<String> cut(String text, int targetSize) {
        List<String> pieces = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = Math.min(text.length(), start + targetSize);
            if (end < text.length()) {
                int whitespace = -1;
                for (int index = end; index > start + targetSize / 2; index--) {
                    if (Character.isWhitespace(text.charAt(index - 1))) {
                        whitespace = index - 1;
                        break;
                    }
                }
                if (whitespace > start) end = whitespace;
            }
            String piece = text.substring(start, end).strip();
            if (!piece.isEmpty()) pieces.add(piece);
            start = end;
            while (start < text.length() && Character.isWhitespace(text.charAt(start))) start++;
        }
        return pieces;
    }

    /** One outer carton's volume, not the full order-line volume. */
    static String cartonCbm(Product product) {
        if (product == null || product.carton() == null || product.carton().cbm() == null
                || product.carton().cbm().signum() <= 0) return null;
        return DocumentFormat.cbmNumber(product.carton().cbm());
    }

    static boolean sameRate(PurchaseOrder order) {
        return order != null && order.usdToEurGoods() != null
                && order.usdToEurTransport() != null
                && order.usdToEurGoods().compareTo(order.usdToEurTransport()) == 0;
    }

    static String statusLabel(PurchaseOrderStatus status) {
        return switch (status) {
            case CONCEPT -> "Concept";
            case BESTELD -> "Besteld";
            case ONDERWEG -> "Onderweg";
            case ONTVANGEN -> "Ontvangen";
        };
    }

    static String contactLine(Supplier supplier) {
        if (supplier == null) return null;
        List<String> parts = new ArrayList<>();
        if (notBlank(supplier.contact())) parts.add(supplier.contact());
        if (notBlank(supplier.email())) parts.add(supplier.email());
        if (notBlank(supplier.phone())) parts.add(supplier.phone());
        return parts.isEmpty() ? null : String.join(" · ", parts);
    }

    /** The life of the box, in the order it happens. */
    static List<Moment> timeline(PurchaseOrder order) {
        List<Moment> moments = new ArrayList<>();
        if (order.orderDate() != null) {
            moments.add(new Moment("Besteld", DocumentFormat.be(order.orderDate())));
        }
        if (order.shippedOn() != null) {
            moments.add(new Moment("Vertrokken", DocumentFormat.be(order.shippedOn())));
        }
        if (order.receivedOn() != null) {
            moments.add(new Moment("Ontvangen", DocumentFormat.be(order.receivedOn())));
        } else if (order.expectedArrival() != null) {
            moments.add(new Moment("Verwacht", DocumentFormat.be(order.expectedArrival())));
        }
        return moments;
    }

    /**
     * The container's own price basis, as the order says it: DDP when every
     * line is, CIF when the supplier is paid the freight, else EXW; mixed
     * lines say so. Never the supplier's incoterm on paper (a new supplier
     * defaults to FOB, which contradicted DDP and CIF containers).
     */
    static String priceBasis(PurchaseOrder order) {
        if (order.lines().isEmpty()) return "Per productregel";
        if (order.deliveredDutyPaid()) return "DDP";
        if (order.lines().stream().anyMatch(be.enrosed.sourcing.domain.PurchaseOrderLine::deliveredDutyPaid)) {
            return "Per productregel";
        }
        return order.cif() ? "CIF" : "EXW";
    }

    /**
     * The agreed instalments, priced against the supplier's goods value; a
     * CIF container adds its freight term before the arrival term.
     */
    static List<ScheduleRow> schedule(PurchaseOrder order, PurchaseOrderService.Payable payable) {
        if (payable == null || payable.supplierEur() == null) return List.of();
        BigDecimal freight = payable.supplierFreightEur() == null ? BigDecimal.ZERO : payable.supplierFreightEur();
        BigDecimal goods = payable.supplierEur().subtract(freight);
        List<ScheduleRow> rows = new ArrayList<>();
        boolean freightShown = freight.signum() <= 0;
        for (PaymentTerms.Instalment instalment : order.paymentInstalments()) {
            if (!freightShown && instalment.due() == PaymentTerms.Moment.ARRIVED) {
                rows.add(freightRow(order, freight));
                freightShown = true;
            }
            BigDecimal amount = goods.multiply(instalment.share())
                    .setScale(2, RoundingMode.HALF_UP);
            rows.add(new ScheduleRow(instalment.label(), DocumentFormat.eur(amount),
                    momentReached(order, instalment.due())));
        }
        if (!freightShown && !rows.isEmpty()) rows.add(freightRow(order, freight));
        return rows;
    }

    private static ScheduleRow freightRow(PurchaseOrder order, BigDecimal freight) {
        return new ScheduleRow(PaymentTerms.FREIGHT_LABEL, DocumentFormat.eur(freight.setScale(2, RoundingMode.HALF_UP)),
                momentReached(order, PaymentTerms.Moment.FREIGHT));
    }

    static boolean momentReached(PurchaseOrder order, PaymentTerms.Moment due) {
        return switch (due) {
            case ORDERED -> order.status() != PurchaseOrderStatus.CONCEPT;
            case SHIPPED, FREIGHT -> order.shippedOn() != null
                    || order.status() == PurchaseOrderStatus.ONDERWEG
                    || order.status() == PurchaseOrderStatus.ONTVANGEN;
            case ARRIVED -> order.receivedOn() != null
                    || order.status() == PurchaseOrderStatus.ONTVANGEN;
        };
    }

    static List<PaymentRow> paymentRows(List<PurchasePayment> payments) {
        if (payments == null) return List.of();
        List<PaymentRow> rows = new ArrayList<>();
        for (PurchasePayment payment : payments) {
            String original = payment.currency() == null || payment.currency() == Currency.EUR
                    || payment.amount() == null
                    ? null
                    : DocumentFormat.amount(payment.amount()) + " " + payment.currency();
            rows.add(new PaymentRow(
                    payment.paidOn() == null ? "—" : DocumentFormat.be(payment.paidOn()),
                    paymentLabel(payment),
                    payment.payee().dutchLabel(),
                    DocumentFormat.eur(payment.amountEur()),
                    original));
        }
        return rows;
    }

    /** Differences up to this much are the cost of paying, not an open amount. */
    static final BigDecimal PAYMENT_TOLERANCE_EUR = new BigDecimal("10");

    static PayableView payableView(List<PurchasePayment> payments,
                                   PurchaseOrderService.Payable payable) {
        return payableView(payments, payable, null);
    }

    static PayableView payableView(List<PurchasePayment> payments,
                                   PurchaseOrderService.Payable payable,
                                   PurchaseReconciliation reconciliation) {
        return payableView(payments, payable, reconciliation, false);
    }

    /**
     * With the inspection paid through the supplier: what of the inspection
     * and other named costs went in a supplier transfer (or is not on the bank
     * yet), apart from the goods.
     */
    static PayableView payableView(List<PurchasePayment> payments,
                                   PurchaseOrderService.Payable payable,
                                   PurchaseReconciliation reconciliation,
                                   boolean inspectionViaSupplier) {
        if (payable == null) return null;
        List<PurchasePayment> recorded = payments == null ? List.of() : payments;
        List<PurchasePayment> viaSupplier = recorded.stream()
                .filter(payment -> payment != null && InvoiceAssignment.viaSupplier(payment, recorded, inspectionViaSupplier))
                .toList();
        String paidInspection = viaSupplier.isEmpty() ? null : DocumentFormat.eur(viaSupplier.stream()
                .map(PurchasePayment::amountEur).filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
        BigDecimal paidSupplier = paidTo(payments, PurchasePayment.Payee.SUPPLIER);
        BigDecimal paidLogistics = paidTo(payments, PurchasePayment.Payee.LOGISTICS);
        boolean settled = payments != null && payments.stream()
                .anyMatch(payment -> payment.payee() == PurchasePayment.Payee.SUPPLIER && payment.settlesWholeGroup());
        /* Only a whole-group close affects the compatibility path without a reconciliation. */
        BigDecimal open = payable.supplierEur() == null || settled
                ? BigDecimal.ZERO : payable.supplierEur().subtract(paidSupplier);
        var supplier = reconciliation == null ? null : reconciliation.streams().stream()
                .filter(stream -> stream.payee() == PurchasePayment.Payee.SUPPLIER).findFirst().orElse(null);
        if (supplier != null) {
            paidSupplier = supplier.paidEur();
            open = supplier.remainingEur();
            if (open.signum() == 0 && supplier.overpaidEur().signum() > 0) open = supplier.overpaidEur().negate();
        } else if (paidSupplier.signum() > 0 && open.signum() > 0 && open.compareTo(PAYMENT_TOLERANCE_EUR) <= 0) {
            open = BigDecimal.ZERO;
        }
        return new PayableView(
                DocumentFormat.eur(payable.supplierEur()),
                DocumentFormat.eur(payable.logisticsEur()),
                DocumentFormat.eur(payable.enrosedEur()),
                payable.freightInSupplierPrice(), payable.ddp(),
                DocumentFormat.eur(paidSupplier), DocumentFormat.eur(paidLogistics),
                DocumentFormat.eur(open.abs()), open.signum() < 0,
                payable.freightInSupplierPrice() && !payable.ddp(), paidInspection);
    }

    static String paymentLabel(PurchasePayment payment) {
        String label = notBlank(payment.label()) ? payment.label() : "Betaling";
        if (payment.origin() != null) label += " · " + payment.origin().label();
        String scope = paymentScopeLabel(payment);
        return scope == null ? label : label + " - " + scope;
    }

    static String paymentScopeLabel(PurchasePayment payment) {
        if (payment.instalmentDue() != null) {
            return (payment.settles() ? "Slotbetaling termijn: " : "Termijn: ")
                    + switch (payment.instalmentDue()) {
                        case ORDERED -> "bij bestelling";
                        case SHIPPED -> "bij vertrek";
                        case FREIGHT -> PaymentTerms.FREIGHT_LABEL;
                        case ARRIVED -> "bij aankomst";
                    };
        }
        return payment.settlesWholeGroup() ? "Slotbetaling hele groep: " + payment.payee().dutchLabel() : null;
    }

    static BigDecimal paidTo(List<PurchasePayment> payments, PurchasePayment.Payee payee) {
        if (payments == null) return BigDecimal.ZERO;
        return payments.stream()
                .filter(payment -> payment.payee() == payee)
                .map(PurchasePayment::amountEur)
                .filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** An exchange rate exactly as entered: 0,8900 - never rounded. */
    static String rate(BigDecimal value) {
        return value == null ? null : value.toPlainString().replace('.', ',');
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
