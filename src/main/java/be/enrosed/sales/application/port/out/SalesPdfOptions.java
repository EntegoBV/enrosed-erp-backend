package be.enrosed.sales.application.port.out;

/**
 * Optional presentation choices for an explicitly downloaded sales PDF.
 *
 * <p>The canonical document sent to a customer always uses {@link #defaults()}.
 * These switches only remove supporting presentation detail; invoice identity,
 * quantities and the amount due remain mandatory. Invoice prices, VAT and
 * totals remain mandatory. An advance-agreement quotation carries its frozen
 * instalments, or just its agreed advance amount when payment details are hidden.</p>
 *
 * <p>Without {@code includeReceipts} an invoice or credit note prints as it was
 * issued: its own amount, and nothing about what was received, offset or
 * refunded since. That is the copy a customer downloads from their account.</p>
 */
public record SalesPdfOptions(
        boolean includePhotos,
        boolean includeProductDetails,
        boolean includeLogistics,
        boolean includeTerms,
        boolean showOuterCarton,
        boolean showBarcode,
        boolean includePaymentDetails,
        boolean includeReceipts,
        /* The pakbon in its second design (the purchase order's family); only the packing slip reads it. */
        boolean packingSlipV2,
        /* The pakbon as "Per pallet een blad": an overview page, then every pallet (or kar) on a page of its own
           to stick on it, the loose rest on its own last page. Only the packing slip reads it; without any
           pallet the slip prints as always. */
        boolean packingSlipPerPallet,
        /* The pakbon as "Zonder pallets" (2026-12-15): every product once in one list, no pallets, set as tightly
           as needed to fit one page. Only the packing slip reads it; it wins over the page per pallet. */
        boolean packingSlipPlain
) {
    /** Every caller from before the pakbon without pallets prints them. */
    public SalesPdfOptions(boolean includePhotos, boolean includeProductDetails,
                           boolean includeLogistics, boolean includeTerms,
                           boolean showOuterCarton, boolean showBarcode,
                           boolean includePaymentDetails, boolean includeReceipts,
                           boolean packingSlipV2, boolean packingSlipPerPallet) {
        this(includePhotos, includeProductDetails, includeLogistics, includeTerms,
                showOuterCarton, showBarcode, includePaymentDetails, includeReceipts, packingSlipV2,
                packingSlipPerPallet, false);
    }

    /** Every caller from before the per-pallet pakbon prints the grouped one. */
    public SalesPdfOptions(boolean includePhotos, boolean includeProductDetails,
                           boolean includeLogistics, boolean includeTerms,
                           boolean showOuterCarton, boolean showBarcode,
                           boolean includePaymentDetails, boolean includeReceipts,
                           boolean packingSlipV2) {
        this(includePhotos, includeProductDetails, includeLogistics, includeTerms,
                showOuterCarton, showBarcode, includePaymentDetails, includeReceipts, packingSlipV2, false);
    }

    /** Every caller from before the second pakbon design prints the first one. */
    public SalesPdfOptions(boolean includePhotos, boolean includeProductDetails,
                           boolean includeLogistics, boolean includeTerms,
                           boolean showOuterCarton, boolean showBarcode,
                           boolean includePaymentDetails, boolean includeReceipts) {
        this(includePhotos, includeProductDetails, includeLogistics, includeTerms,
                showOuterCarton, showBarcode, includePaymentDetails, includeReceipts, false);
    }

    /** Every download from before the account copy keeps showing how the document stands today. */
    public SalesPdfOptions(boolean includePhotos, boolean includeProductDetails,
                           boolean includeLogistics, boolean includeTerms,
                           boolean showOuterCarton, boolean showBarcode,
                           boolean includePaymentDetails) {
        this(includePhotos, includeProductDetails, includeLogistics, includeTerms,
                showOuterCarton, showBarcode, includePaymentDetails, true);
    }

    /** Existing downloads retain payment details unless explicitly hidden. */
    public SalesPdfOptions(boolean includePhotos, boolean includeProductDetails,
                           boolean includeLogistics, boolean includeTerms,
                           boolean showOuterCarton, boolean showBarcode) {
        this(includePhotos, includeProductDetails, includeLogistics, includeTerms,
                showOuterCarton, showBarcode, true);
    }

    /** Compatibility for callers written before printable master-data choices. */
    public SalesPdfOptions(boolean includePhotos, boolean includeProductDetails,
                           boolean includeLogistics, boolean includeTerms) {
        this(includePhotos, includeProductDetails, includeLogistics, includeTerms,
                false, false);
    }

    public static SalesPdfOptions defaults() {
        return new SalesPdfOptions(true, true, true, true, false, false);
    }

    /** The customer's own download: the document as issued, without payment sentences or receipts. */
    public static SalesPdfOptions accountCopy() {
        return new SalesPdfOptions(true, true, true, true, false, false, false, false);
    }

    /** The packing slip only consumes the two price-free product-data switches. */
    public static SalesPdfOptions forPackingSlip(boolean showOuterCarton,
                                                  boolean showBarcode) {
        return forPackingSlip(showOuterCarton, showBarcode, false);
    }

    /** The packing slip in its first (v1) or second (v2) design, with the same two switches. */
    public static SalesPdfOptions forPackingSlip(boolean showOuterCarton,
                                                  boolean showBarcode, boolean v2) {
        return forPackingSlip(showOuterCarton, showBarcode, v2, false);
    }

    /** The same, as one grouped pakbon ({@code perPallet} false) or with a page per pallet. */
    public static SalesPdfOptions forPackingSlip(boolean showOuterCarton,
                                                  boolean showBarcode, boolean v2, boolean perPallet) {
        return new SalesPdfOptions(false, false, false, false,
                showOuterCarton, showBarcode, true, true, v2, perPallet);
    }

    /** The pakbon without pallets: one list of every product, on one page while that fits. */
    public static SalesPdfOptions forPlainPackingSlip(boolean showOuterCarton,
                                                       boolean showBarcode, boolean v2) {
        return new SalesPdfOptions(false, false, false, false,
                showOuterCarton, showBarcode, true, true, v2, false, true);
    }
}
