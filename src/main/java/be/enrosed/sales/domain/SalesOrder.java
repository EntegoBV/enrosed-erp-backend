package be.enrosed.sales.domain;

import be.enrosed.shipping.domain.CarrierMarkup;
import be.enrosed.shared.PaymentReference;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * Sales order, doubling as the quote document that goes to the customer.
 *
 * {@code portalToken} is the key the customer opens the quote with, no
 * account needed. It is only created on sending and is long and random;
 * whoever holds it may view the quote, propose changes and sign.
 */
public record SalesOrder(
        Long id,
        String number,
        Long customerId,
        String countryCode,
        LocalDate orderDate,
        LocalDate validUntil,
        QuoteStatus status,
        String incoterm,
        /**
         * Payment terms for this specific order; empty means the customer's
         * default applies. A fair deal sometimes needs its own terms without
         * rewriting the customer record.
         */
        String paymentTerms,
        String notes,

        MarkupMode markupMode,
        BigDecimal orderMarkupPct,

        /**
         * Extra discount on top of the tiers, for instance a fair discount.
         * Optional: empty or zero means no extra discount.
         */
        BigDecimal extraDiscountPct,
        /** Why that discount exists; appears verbatim on the quote. */
        String extraDiscountLabel,

        String portalToken,
        Instant sentAt,
        Instant viewedAt,
        /** How many times the customer opened the quote. */
        int viewCount,
        Instant decidedAt,
        /* Name the customer types when accepting - the signature. */
        String signedByName,
        String customerMessage,
        /** Notes for ourselves; never appear on the customer document. */
        String internalNotes,

        /**
         * Whether a delivery term was still owed, and whether it has been
         * filled in. Drives what the customer reads in the portal and mail.
         */
        DeliveryTermsState deliveryTerms,

        /**
         * Whether the freight still has to be determined, and whether that
         * happened. Works just like {@link #deliveryTerms}.
         */
        FreightState freight,

        /**
         * Freight we fill in ourselves instead of using the country rate.
         *
         * Empty means: charge the destination country's rate. While the
         * freight is "to be determined", nothing counts towards the total.
         */
        BigDecimal manualFreightEur,

        /** Palletised by default; loose cartons keep their outer-carton CBM but use no pallet positions. */
        LoadMode loadMode,
        /** Footprint used by the automatic stacking calculation. */
        PalletProfile palletProfile,
        /**
         * Total pallet height in cm, including the wooden pallet itself: the standard when the
         * document was made unless someone changed it. Null only on documents made before
         * 2026-11-07, which count the 260 cm of that time (SalesSettings.LEGACY_MAX_HEIGHT_CM).
         */
        BigDecimal maxPalletHeightCm,
        /** Tariff basis underneath the optional {@link FreightState#TE_BEPALEN} overlay. */
        FreightPricingStrategy freightPricingStrategy,
        /** Own EUR/m3 rate when {@code freightPricingStrategy == PER_CBM}. */
        BigDecimal freightRatePerCbmEur,
        /** The shipping organisation whose staffel prices the freight, when {@code CARRIER}. */
        Long freightCarrierId,
        /**
         * Internal top-up on the staffel price. The customer sees one freight
         * amount; our own screens show the staffel and this extra apart.
         */
        BigDecimal freightCarrierExtraEur,

        /** Quote or invoice; empty means quote (every order predates invoices). */
        DocumentType docType,
        /** Invoices only: the day the money is due. */
        LocalDate invoiceDueDate,
        /** Invoices only: when it was marked paid. */
        Instant paidAt,
        /** Invoices only: the quote this invoice was made from, if any. */
        Long sourceQuoteId,
        /** Invoices only: when the goods left the door and the stock was written down. */
        Instant goodsShippedAt,

        List<SalesOrderLine> lines,

        /**
         * Hand-built pallet layout; empty means the calculator's stacking
         * applies. Once pallets exist the freight counts them instead.
         */
        List<OrderPallet> pallets,

        /** Public collection facts frozen when a website request was submitted. */
        PickupLocationSnapshot pickupLocation,

        /**
         * When the document was put away in the archive; null while it is
         * on the working list. Server-owned: only the archive and unarchive
         * flows change it, a plain save never does.
         */
        Instant archivedAt,

        /**
         * Free lines next to the products: assembly, an extra transport leg,
         * a sample, a lump-sum discount. Own lines on the document, outside
         * the tier discounts. Never null.
         */
        List<SalesExtraLine> extraLines,

        /**
         * The container a partner buys at our landed cost to sell on, when
         * this document is that partner deal; the settlement invoice for our
         * share of the profit is made from it later. Null otherwise.
         */
        Long partnerPurchaseOrderId,
        /** Our share of the profit the partner makes on that container, in percent. */
        BigDecimal partnerSharePct,
        /**
         * The auction settlement of a partner deal: the invoice that recovers
         * what we financed of the container and our share of the auction
         * profit, per product, from the partner's statement.
         */
        boolean partnerSettlement,
        /**
         * Where the sale comes from: direct, the website, a partner's
         * auction, the TICA stand or a fair. Free text so a new channel
         * needs no release; null reads as direct.
         */
        String salesChannel,
        SalesPurpose purpose,
        Long sourcePurchaseOrderId,
        SalesPaymentPlan paymentPlan,
        /** Credit notes only: the invoice this credit note corrects. Never {@link #sourceQuoteId}. */
        Long creditedInvoiceId,
        /** Credit notes only: why it exists. */
        CreditReason creditReason,
        /** Credit notes only: when the credited goods came back into the warehouse. */
        Instant goodsReturnedAt,
        /**
         * Spill in cm per edge: how far an omdoos may stick out past an edge of the pallet's floor
         * (on a Deense kar across its width only), whole centimetres from 0 to
         * SalesSettings.SPILL_LIMIT_CM. The standard when the document was made (2 cm since
         * 2026-11-26) unless someone changed it. Null on every document made before the spill existed
         * and on what was made from one: null counts as 0, never as today's standard, so those documents
         * keep the pallets they were sent and paid with. No constructor of the arity before it:
         * a positional caller that forgets it does not compile.
         */
        BigDecimal palletSpillCm,
        /** Server-owned schedule taken when the carrier was chosen. Older documents keep no automatic markup. */
        @JsonIgnore CarrierMarkup freightMarkup,
        /** Server-owned Belgian OGM assigned with the invoice number. Null on legacy documents. */
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String structuredReference
) {
    public SalesOrder {
        freightMarkup = freightMarkup == null ? CarrierMarkup.NONE : freightMarkup;
        extraLines = extraLines == null ? List.of()
                : extraLines.stream().filter(java.util.Objects::nonNull).toList();
    }

    /** Compatibility for callers written before credit notes existed. */
    public SalesOrder(Long id, String number, Long customerId, String countryCode,
                      LocalDate orderDate, LocalDate validUntil, QuoteStatus status,
                      String incoterm, String paymentTerms, String notes,
                      MarkupMode markupMode, BigDecimal orderMarkupPct,
                      BigDecimal extraDiscountPct, String extraDiscountLabel,
                      String portalToken, Instant sentAt, Instant viewedAt, int viewCount,
                      Instant decidedAt, String signedByName, String customerMessage,
                      String internalNotes, DeliveryTermsState deliveryTerms,
                      FreightState freight, BigDecimal manualFreightEur,
                      LoadMode loadMode, PalletProfile palletProfile,
                      BigDecimal maxPalletHeightCm,
                      FreightPricingStrategy freightPricingStrategy,
                      BigDecimal freightRatePerCbmEur, Long freightCarrierId,
                      BigDecimal freightCarrierExtraEur, DocumentType docType,
                      LocalDate invoiceDueDate, Instant paidAt, Long sourceQuoteId,
                      Instant goodsShippedAt, List<SalesOrderLine> lines,
                      List<OrderPallet> pallets, PickupLocationSnapshot pickupLocation,
                      Instant archivedAt, List<SalesExtraLine> extraLines,
                      Long partnerPurchaseOrderId, BigDecimal partnerSharePct, boolean partnerSettlement,
                      String salesChannel, SalesPurpose purpose, Long sourcePurchaseOrderId, SalesPaymentPlan paymentPlan) {
        this(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose,
                sourcePurchaseOrderId, paymentPlan, null, null, null, null, CarrierMarkup.NONE, null);
    }

    /** Compatibility for callers written before invoice purposes and incoming instalments existed. */
    public SalesOrder(Long id, String number, Long customerId, String countryCode,
                      LocalDate orderDate, LocalDate validUntil, QuoteStatus status,
                      String incoterm, String paymentTerms, String notes,
                      MarkupMode markupMode, BigDecimal orderMarkupPct,
                      BigDecimal extraDiscountPct, String extraDiscountLabel,
                      String portalToken, Instant sentAt, Instant viewedAt, int viewCount,
                      Instant decidedAt, String signedByName, String customerMessage,
                      String internalNotes, DeliveryTermsState deliveryTerms,
                      FreightState freight, BigDecimal manualFreightEur,
                      LoadMode loadMode, PalletProfile palletProfile,
                      BigDecimal maxPalletHeightCm,
                      FreightPricingStrategy freightPricingStrategy,
                      BigDecimal freightRatePerCbmEur, Long freightCarrierId,
                      BigDecimal freightCarrierExtraEur, DocumentType docType,
                      LocalDate invoiceDueDate, Instant paidAt, Long sourceQuoteId,
                      Instant goodsShippedAt, List<SalesOrderLine> lines,
                      List<OrderPallet> pallets, PickupLocationSnapshot pickupLocation,
                      Instant archivedAt, List<SalesExtraLine> extraLines,
                      Long partnerPurchaseOrderId, BigDecimal partnerSharePct, boolean partnerSettlement, String salesChannel) {
        this(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, null, null, null);
    }

    /** Compatibility for callers written before sales channels existed. */
    public SalesOrder(Long id, String number, Long customerId, String countryCode,
                      LocalDate orderDate, LocalDate validUntil, QuoteStatus status,
                      String incoterm, String paymentTerms, String notes,
                      MarkupMode markupMode, BigDecimal orderMarkupPct,
                      BigDecimal extraDiscountPct, String extraDiscountLabel,
                      String portalToken, Instant sentAt, Instant viewedAt, int viewCount,
                      Instant decidedAt, String signedByName, String customerMessage,
                      String internalNotes, DeliveryTermsState deliveryTerms,
                      FreightState freight, BigDecimal manualFreightEur,
                      LoadMode loadMode, PalletProfile palletProfile,
                      BigDecimal maxPalletHeightCm,
                      FreightPricingStrategy freightPricingStrategy,
                      BigDecimal freightRatePerCbmEur, Long freightCarrierId,
                      BigDecimal freightCarrierExtraEur, DocumentType docType,
                      LocalDate invoiceDueDate, Instant paidAt, Long sourceQuoteId,
                      Instant goodsShippedAt, List<SalesOrderLine> lines,
                      List<OrderPallet> pallets, PickupLocationSnapshot pickupLocation,
                      Instant archivedAt, List<SalesExtraLine> extraLines,
                      Long partnerPurchaseOrderId, BigDecimal partnerSharePct, boolean partnerSettlement) {
        this(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, null);
    }

    /** The channel every document without one belongs to. */
    public static final String DIRECT_CHANNEL = "DIRECT";

    /** The channel, never null: a document without one is a direct sale. */
    public String salesChannel() {
        return salesChannel == null || salesChannel.isBlank() ? DIRECT_CHANNEL : salesChannel;
    }

    /** The stored channel, null when none was ever chosen: for callers that must tell "unset" from direct. */
    public String rawSalesChannel() {
        return salesChannel == null || salesChannel.isBlank() ? null : salesChannel;
    }

    /** The same document sold through another channel; null or blank falls back to direct. */
    public SalesOrder withSalesChannel(String value) {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement,
                value == null || value.isBlank() ? null : value.strip().toUpperCase(), purpose, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    /** Compatibility for callers written before the auction settlement flag existed. */
    public SalesOrder(Long id, String number, Long customerId, String countryCode,
                      LocalDate orderDate, LocalDate validUntil, QuoteStatus status,
                      String incoterm, String paymentTerms, String notes,
                      MarkupMode markupMode, BigDecimal orderMarkupPct,
                      BigDecimal extraDiscountPct, String extraDiscountLabel,
                      String portalToken, Instant sentAt, Instant viewedAt, int viewCount,
                      Instant decidedAt, String signedByName, String customerMessage,
                      String internalNotes, DeliveryTermsState deliveryTerms,
                      FreightState freight, BigDecimal manualFreightEur,
                      LoadMode loadMode, PalletProfile palletProfile,
                      BigDecimal maxPalletHeightCm,
                      FreightPricingStrategy freightPricingStrategy,
                      BigDecimal freightRatePerCbmEur, Long freightCarrierId,
                      BigDecimal freightCarrierExtraEur, DocumentType docType,
                      LocalDate invoiceDueDate, Instant paidAt, Long sourceQuoteId,
                      Instant goodsShippedAt, List<SalesOrderLine> lines,
                      List<OrderPallet> pallets, PickupLocationSnapshot pickupLocation,
                      Instant archivedAt, List<SalesExtraLine> extraLines,
                      Long partnerPurchaseOrderId, BigDecimal partnerSharePct) {
        this(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, false);
    }

    /** The same document marked as the auction settlement of its partner deal. */
    public SalesOrder asPartnerSettlement() {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, true, salesChannel, SalesPurpose.PARTNER_SETTLEMENT, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    /** Compatibility for callers written before partner deals existed. */
    public SalesOrder(Long id, String number, Long customerId, String countryCode,
                      LocalDate orderDate, LocalDate validUntil, QuoteStatus status,
                      String incoterm, String paymentTerms, String notes,
                      MarkupMode markupMode, BigDecimal orderMarkupPct,
                      BigDecimal extraDiscountPct, String extraDiscountLabel,
                      String portalToken, Instant sentAt, Instant viewedAt, int viewCount,
                      Instant decidedAt, String signedByName, String customerMessage,
                      String internalNotes, DeliveryTermsState deliveryTerms,
                      FreightState freight, BigDecimal manualFreightEur,
                      LoadMode loadMode, PalletProfile palletProfile,
                      BigDecimal maxPalletHeightCm,
                      FreightPricingStrategy freightPricingStrategy,
                      BigDecimal freightRatePerCbmEur, Long freightCarrierId,
                      BigDecimal freightCarrierExtraEur, DocumentType docType,
                      LocalDate invoiceDueDate, Instant paidAt, Long sourceQuoteId,
                      Instant goodsShippedAt, List<SalesOrderLine> lines,
                      List<OrderPallet> pallets, PickupLocationSnapshot pickupLocation,
                      Instant archivedAt, List<SalesExtraLine> extraLines) {
        this(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines, null, null, false);
    }

    /** The same document as a partner deal on that container, or with the deal cleared. */
    public SalesOrder withPartnerDeal(Long purchaseOrderId, BigDecimal sharePct) {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                purchaseOrderId, sharePct, partnerSettlement, salesChannel,
                purchaseOrderId == null ? SalesPurpose.STANDARD : partnerSettlement ? SalesPurpose.PARTNER_SETTLEMENT : SalesPurpose.PARTNER_ADVANCE,
                purchaseOrderId == null ? sourcePurchaseOrderId : purchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    public boolean isPartnerDeal() {
        return purpose() != SalesPurpose.STANDARD && partnerPurchaseOrderId != null;
    }

    /**
     * A partner's cost document before the auction: the advance on the
     * container, never the final word. The final invoice is the settlement.
     */
    public boolean isPartnerAdvance() {
        return purpose() == SalesPurpose.PARTNER_ADVANCE && partnerPurchaseOrderId != null;
    }

    /**
     * The same document carrying the fields that positional callers written
     * before them leave empty: the pickup snapshot, the archive moment, the
     * free lines, the partner deal, the spill and carrier markup. Reconstructions that only change a
     * status or a freight state pass through here so a save never erases them.
     * A spill of 0 is a value and stays; only a missing one takes the source's.
     */
    public SalesOrder carrying(SalesOrder source) {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets,
                pickupLocation != null ? pickupLocation : source.pickupLocation(),
                archivedAt != null ? archivedAt : source.archivedAt(),
                extraLines.isEmpty() ? source.extraLines() : extraLines,
                partnerPurchaseOrderId != null ? partnerPurchaseOrderId : source.partnerPurchaseOrderId(),
                partnerPurchaseOrderId != null ? partnerSharePct : source.partnerSharePct(),
                partnerSettlement || source.partnerSettlement(),
                salesChannel != null ? salesChannel : source.salesChannel,
                purpose != null ? purpose : source.purpose,
                sourcePurchaseOrderId != null ? sourcePurchaseOrderId : source.sourcePurchaseOrderId,
                paymentPlan != null ? paymentPlan : source.paymentPlan,
                creditedInvoiceId != null ? creditedInvoiceId : source.creditedInvoiceId,
                creditReason != null ? creditReason : source.creditReason,
                goodsReturnedAt != null ? goodsReturnedAt : source.goodsReturnedAt,
                palletSpillCm != null ? palletSpillCm : source.palletSpillCm, source.freightMarkup,
                java.util.Objects.equals(id, source.id) ? source.structuredReference : null);
    }

    /** Compatibility for callers written before the free lines existed. */
    public SalesOrder(Long id, String number, Long customerId, String countryCode,
                      LocalDate orderDate, LocalDate validUntil, QuoteStatus status,
                      String incoterm, String paymentTerms, String notes,
                      MarkupMode markupMode, BigDecimal orderMarkupPct,
                      BigDecimal extraDiscountPct, String extraDiscountLabel,
                      String portalToken, Instant sentAt, Instant viewedAt, int viewCount,
                      Instant decidedAt, String signedByName, String customerMessage,
                      String internalNotes, DeliveryTermsState deliveryTerms,
                      FreightState freight, BigDecimal manualFreightEur,
                      LoadMode loadMode, PalletProfile palletProfile,
                      BigDecimal maxPalletHeightCm,
                      FreightPricingStrategy freightPricingStrategy,
                      BigDecimal freightRatePerCbmEur, Long freightCarrierId,
                      BigDecimal freightCarrierExtraEur, DocumentType docType,
                      LocalDate invoiceDueDate, Instant paidAt, Long sourceQuoteId,
                      Instant goodsShippedAt, List<SalesOrderLine> lines,
                      List<OrderPallet> pallets, PickupLocationSnapshot pickupLocation,
                      Instant archivedAt) {
        this(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, List.of());
    }

    /** The same document with its free lines replaced; null or empty clears them. */
    public SalesOrder withLinesAndPallets(List<SalesOrderLine> value, List<OrderPallet> layout) {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, value, layout, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    /** The same document under this number; a concept invoice or credit note gets its number only when it leaves. */
    public SalesOrder withNumber(String value) {
        if (java.util.Objects.equals(number, value)) return this;
        return new SalesOrder(id, value, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    /** The same document dated {@code date}, its due date moved by as many days, so the payment term stays the same. */
    public SalesOrder withLeaveDate(LocalDate date) {
        if (date == null || date.equals(orderDate)) return this;
        LocalDate due = invoiceDueDate == null || orderDate == null ? invoiceDueDate
                : invoiceDueDate.plusDays(java.time.temporal.ChronoUnit.DAYS.between(orderDate, date));
        return new SalesOrder(id, number, customerId, countryCode, date, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, due, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    /** All customer-facing instructions use the same reference, also on reprints and reminders. */
    public String paymentReference() {
        return structuredReference != null ? structuredReference : PaymentReference.normalized(number);
    }

    /** True for an invoice or credit note that has not left yet and so carries no number. */
    public boolean awaitsNumber() {
        return isClaimDocument() && (number == null || number.isBlank());
    }

    /** The number inside a sentence of our own ("Factuur (concept) aangemaakt") while a claim document has none yet. */
    public String numberOrConcept() {
        return number != null && !number.isBlank() ? number : "(concept)";
    }

    /** The number as a label on its own (activity log, lists): "Conceptfactuur" or "Conceptcreditnota" while it has none. */
    public String numberOrConceptLabel() {
        return number != null && !number.isBlank() ? number : isCreditNote() ? "Conceptcreditnota" : isInvoice() ? "Conceptfactuur" : "Concept";
    }

    /** The same draft under this id: priced, as an unsaved draft of that stored document, like the document. */
    public SalesOrder withId(Long value) {
        if (java.util.Objects.equals(id, value)) return this;
        return new SalesOrder(value, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, null);
    }

    /** The same document with another total pallet height (cm, the wooden pallet included). */
    public SalesOrder withMaxPalletHeightCm(BigDecimal value) {
        if (java.util.Objects.equals(maxPalletHeightCm, value)) return this;
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, value,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    /**
     * The same document with another spill (cm per edge); null is a document that stores none and
     * counts without spill.
     */
    public SalesOrder withPalletSpillCm(BigDecimal value) {
        if (java.util.Objects.equals(palletSpillCm, value)) return this;
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, value, freightMarkup, structuredReference);
    }

    public SalesOrder withFreightMarkup(CarrierMarkup value) {
        if (java.util.Objects.equals(freightMarkup, value)) return this;
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, value, structuredReference);
    }

    public SalesOrder withExtraLines(List<SalesExtraLine> value) {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, value,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    /** Compatibility for callers written before the archive existed. */
    public SalesOrder(Long id, String number, Long customerId, String countryCode,
                      LocalDate orderDate, LocalDate validUntil, QuoteStatus status,
                      String incoterm, String paymentTerms, String notes,
                      MarkupMode markupMode, BigDecimal orderMarkupPct,
                      BigDecimal extraDiscountPct, String extraDiscountLabel,
                      String portalToken, Instant sentAt, Instant viewedAt, int viewCount,
                      Instant decidedAt, String signedByName, String customerMessage,
                      String internalNotes, DeliveryTermsState deliveryTerms,
                      FreightState freight, BigDecimal manualFreightEur,
                      LoadMode loadMode, PalletProfile palletProfile,
                      BigDecimal maxPalletHeightCm,
                      FreightPricingStrategy freightPricingStrategy,
                      BigDecimal freightRatePerCbmEur, Long freightCarrierId,
                      BigDecimal freightCarrierExtraEur, DocumentType docType,
                      LocalDate invoiceDueDate, Instant paidAt, Long sourceQuoteId,
                      Instant goodsShippedAt, List<SalesOrderLine> lines,
                      List<OrderPallet> pallets, PickupLocationSnapshot pickupLocation) {
        this(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, null);
    }

    /** The same document as it reads from the archive, or back on the working list. */
    public SalesOrder withArchivedAt(Instant value) {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, value, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    public boolean isArchived() {
        return archivedAt != null;
    }

    /** Compatibility for order callers written before public collection points existed. */
    public SalesOrder(Long id, String number, Long customerId, String countryCode,
                      LocalDate orderDate, LocalDate validUntil, QuoteStatus status,
                      String incoterm, String paymentTerms, String notes,
                      MarkupMode markupMode, BigDecimal orderMarkupPct,
                      BigDecimal extraDiscountPct, String extraDiscountLabel,
                      String portalToken, Instant sentAt, Instant viewedAt, int viewCount,
                      Instant decidedAt, String signedByName, String customerMessage,
                      String internalNotes, DeliveryTermsState deliveryTerms,
                      FreightState freight, BigDecimal manualFreightEur,
                      LoadMode loadMode, PalletProfile palletProfile,
                      BigDecimal maxPalletHeightCm,
                      FreightPricingStrategy freightPricingStrategy,
                      BigDecimal freightRatePerCbmEur, Long freightCarrierId,
                      BigDecimal freightCarrierExtraEur, DocumentType docType,
                      LocalDate invoiceDueDate, Instant paidAt, Long sourceQuoteId,
                      Instant goodsShippedAt, List<SalesOrderLine> lines,
                      List<OrderPallet> pallets) {
        this(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, null);
    }



    /**
     * Accepted at this moment without a signature: staff noted that the customer agreed outside the
     * quote link. The name of a signature stays as it was (none), so nothing reads it as signed online.
     */
    public SalesOrder withAcceptance(Instant at) {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, QuoteStatus.GEACCEPTEERD, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, at,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel,
                purpose, sourcePurchaseOrderId, paymentPlan, creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    public SalesOrder withPaymentState(QuoteStatus value, Instant at) {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, value, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, at, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel,
                purpose, sourcePurchaseOrderId, paymentPlan, creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    public SalesPurpose purpose() {
        return purpose != null ? purpose : partnerPurchaseOrderId == null ? SalesPurpose.STANDARD
                : partnerSettlement ? SalesPurpose.PARTNER_SETTLEMENT : SalesPurpose.PARTNER_ADVANCE;
    }

    public SalesPaymentPlan paymentPlan() {
        return paymentPlan != null ? paymentPlan : purpose() == SalesPurpose.PARTNER_ADVANCE
                ? SalesPaymentPlan.THIRD_TWO_THIRDS_PRODUCTION : SalesPaymentPlan.FULL;
    }

    public SalesPurpose purposeOrNull() { return purpose; }
    public SalesPaymentPlan paymentPlanOrNull() { return paymentPlan; }
    public Long linkedPurchaseOrderId() { return sourcePurchaseOrderId != null ? sourcePurchaseOrderId : partnerPurchaseOrderId; }

    public SalesOrder withPurpose(SalesPurpose value, Long purchaseOrderId, SalesPaymentPlan plan) {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                value == SalesPurpose.STANDARD ? null : partnerPurchaseOrderId,
                value == SalesPurpose.STANDARD ? null : partnerSharePct,
                value == SalesPurpose.PARTNER_SETTLEMENT, salesChannel, value, purchaseOrderId, plan,
                creditedInvoiceId, creditReason, goodsReturnedAt, palletSpillCm, freightMarkup, structuredReference);
    }

    /** Every order that predates invoices is a quote. */
    public DocumentType docType() {
        return docType == null ? DocumentType.OFFERTE : docType;
    }

    /** The positive invoice only; a credit note is a claim document but never "the invoice". */
    public boolean isInvoice() {
        return docType() == DocumentType.FACTUUR;
    }

    public boolean isCreditNote() {
        return docType() == DocumentType.CREDITNOTA;
    }

    /** An invoice or a credit note: a document that moves money, as opposed to a quote. */
    public boolean isClaimDocument() {
        return isInvoice() || isCreditNote();
    }

    /** The same credit note with its goods booked back into stock at that moment. */
    public SalesOrder withGoodsReturnedAt(Instant value) {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, docType, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose, sourcePurchaseOrderId, paymentPlan,
                creditedInvoiceId, creditReason, value, palletSpillCm, freightMarkup, structuredReference);
    }

    /** The same document as a credit note on that invoice, for that reason. */
    public SalesOrder asCreditNoteOn(Long invoiceId, CreditReason reason) {
        return new SalesOrder(id, number, customerId, countryCode, orderDate, validUntil, status, incoterm,
                paymentTerms, notes, markupMode, orderMarkupPct, extraDiscountPct,
                extraDiscountLabel, portalToken, sentAt, viewedAt, viewCount, decidedAt,
                signedByName, customerMessage, internalNotes, deliveryTerms, freight,
                manualFreightEur, loadMode, palletProfile, maxPalletHeightCm,
                freightPricingStrategy, freightRatePerCbmEur, freightCarrierId,
                freightCarrierExtraEur, DocumentType.CREDITNOTA, invoiceDueDate, paidAt, sourceQuoteId,
                goodsShippedAt, lines, pallets, pickupLocation, archivedAt, extraLines,
                partnerPurchaseOrderId, partnerSharePct, partnerSettlement, salesChannel, purpose, sourcePurchaseOrderId, paymentPlan,
                invoiceId, reason, goodsReturnedAt, palletSpillCm, freightMarkup, null);
    }

    public List<SalesOrderLine> lines() {
        return lines == null ? List.of() : lines;
    }

    public List<OrderPallet> pallets() {
        return pallets == null ? List.of() : pallets;
    }

    /**
     * Customer-facing pallet positions containing one product. Automatic
     * stacking is the fallback; once a manual layout exists, that physical
     * layout is the truth. A mixed pallet may therefore count for more than
     * one product row without increasing the order's total pallet positions.
     */
    public int palletPositionsForProduct(long productId, int calculatedPallets) {
        if (loadMode() == LoadMode.LOOSE_CARTONS) return 0;
        if (pallets().isEmpty()) return Math.max(0, calculatedPallets);
        return (int) pallets().stream()
                .filter(pallet -> pallet != null && pallet.items().stream()
                        .anyMatch(item -> item != null && item.productId() == productId))
                .count();
    }

    /** Existing rows and older clients predate an explicit load mode. */
    public LoadMode loadMode() {
        return loadMode == null ? LoadMode.PALLETS : loadMode;
    }

    /** Raw value lets update code distinguish an omitted legacy JSON field. */
    public LoadMode loadModeOrNull() {
        return loadMode;
    }

    /** Existing palletised orders used the B × D: 120 × 80 cm footprint. */
    public PalletProfile palletProfile() {
        return palletProfile == null ? PalletProfile.EURO_120X80 : palletProfile;
    }

    /** Raw value lets update code distinguish an omitted legacy JSON field. */
    public PalletProfile palletProfileOrNull() {
        return palletProfile;
    }

    /**
     * The omdozen go on Deense karren (2026-11-25): the documents and messages say kar / karren where
     * a pallet order says pallet / pallets. Loose cartons go on neither.
     */
    public boolean onKar() {
        return loadMode() == LoadMode.PALLETS && palletProfile().isKar();
    }

    /**
     * Existing orders with an own total already behaved as fixed freight;
     * all other legacy rows used the destination-country pallet tariff.
     */
    public FreightPricingStrategy freightPricingStrategy() {
        if (freightPricingStrategy != null) return freightPricingStrategy;
        return manualFreightEur != null
                ? FreightPricingStrategy.FIXED
                : FreightPricingStrategy.COUNTRY_PALLET;
    }

    /** Raw value lets update code distinguish an omitted legacy JSON field. */
    public FreightPricingStrategy freightPricingStrategyOrNull() {
        return freightPricingStrategy;
    }

    public DeliveryTermsState deliveryTerms() {
        return deliveryTerms == null ? DeliveryTermsState.VOLLEDIG : deliveryTerms;
    }

    /** The terms that actually apply: the order's own, or the customer's. */
    public String paymentTermsOr(String customerDefault) {
        if (paymentTerms != null && !paymentTerms.isBlank()) return paymentTerms;
        if (customerDefault != null && !customerDefault.isBlank()) return customerDefault;
        /* Nobody said otherwise: the house standard is payment in advance. */
        return "Vooruitbetaling";
    }

    public FreightState freight() {
        return freight == null ? FreightState.BEREKEND : freight;
    }

    /**
     * The stored value without fallback.
     *
     * Needed on update: there, null means "the form did not send this
     * field", which is different from "set it to calculated".
     */
    public FreightState freightOrNull() {
        return freight;
    }
}
