package be.enrosed.sales.application.port.out;

import be.enrosed.sales.domain.Customer;
import be.enrosed.sales.domain.PricedOrder;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.shared.Language;

import java.util.List;

/** Outbound port turning a quote into a PDF. */
public interface QuoteDocumentRenderer {

    record Document(String filename, byte[] content, String contentType) {}

    Document render(SalesOrder order, PricedOrder priced, Customer customer, String portalUrl);

    /**
     * Renders an explicitly configured staff download. Implementations that do
     * not support presentation options retain the canonical customer document.
     */
    default Document render(SalesOrder order, PricedOrder priced, Customer customer,
                            String portalUrl, Language language, SalesPdfOptions options) {
        return render(order, priced, customer, portalUrl);
    }

    /* ---- load plan in 3D (2026-12-11) ---------------------------------- */

    /** One product on a pictured pallet: its omdozen. */
    record LoadPlanItem(long productId, int cartons) {}

    /**
     * One picture of the load plan: a pallet (or kar) as the ERP's 3D draws it, or a run of pallets that are
     * loaded exactly alike ({@code positions} 1-based among {@code LoadPlan.total}, {@code labels} their names
     * in the ERP, "Pallet 3" or an own name). {@code image} is a checked JPEG or PNG data URI; {@code heightCm}
     * the top of the drawn load, the pallet itself included (null when unknown); {@code fillPct} how full it is,
     * 0..100, as the ERP counts it (the loaded height or the weight, whichever is nearer its limit; null unknown).
     */
    record LoadPlanUnit(String image, List<Integer> positions, List<String> labels,
                        Integer heightCm, List<LoadPlanItem> items, Integer fillPct) {
        public LoadPlanUnit {
            positions = positions == null ? List.of() : List.copyOf(positions);
            labels = labels == null ? List.of() : List.copyOf(labels);
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /**
     * The load plan a staff download may carry (Emre, 2026-12-11: "optie om de pallet vulling ook in 3d te
     * kunnen tonen op de pdf"): pictures the ERP drew of the order's own pallets, printed on a page of their own.
     * {@code kar}: the carrier is the Deense kar; {@code lengthCm} × {@code widthCm} its floor.
     */
    record LoadPlan(boolean kar, int total, java.math.BigDecimal lengthCm, java.math.BigDecimal widthCm,
                    List<LoadPlanUnit> units) {
        public LoadPlan {
            units = units == null ? List.of() : List.copyOf(units);
        }
    }

    /** A staff download with the load plan; renderers without one print the document as always. */
    default Document render(SalesOrder order, PricedOrder priced, Customer customer,
                            String portalUrl, Language language, SalesPdfOptions options, LoadPlan loadPlan) {
        return render(order, priced, customer, portalUrl, language, options);
    }

    /* ---- packing slip ------------------------------------------------ */

    /**
     * One product on a pallet (or in the loose rest), enriched without prices.
     * {@code pieces} counts stored sales units; the texts say what they are
     * ("40 bowls", "5 Displays") in the slip's language.
     */
    record PackingItem(String description, int cartons, int pieces,
                       String outerCartonDimensions, Integer piecesPerOuterCarton,
                       String barcode, String outerCartonBarcode,
                       String outerCartonVolume, String outerCartonWeight,
                       String quantityText, String cartonContentsText,
                       /* The parts the v2 pakbon prints apart, in the slip's language: the product's name
                          (its family name when it has one), its colour, the product size without its
                          "B × D × H:" label, and the Maat. */
                       String name, String colour, String size, String variantSize,
                       /* The name is the colour itself, so the slip does not print it twice. Never so for a
                          family name: all colours of a family share it, and "Rose" / "Rosa" names the
                          flower as well as the colour. */
                       boolean colourInName,
                       /* The product, so the v2 pakbon can print its small photo (the one the quote shows). */
                       Long productId) {
        /** Compatibility for callers written before the line carried its product. */
        public PackingItem(String description, int cartons, int pieces,
                           String outerCartonDimensions, Integer piecesPerOuterCarton,
                           String barcode, String outerCartonBarcode,
                           String outerCartonVolume, String outerCartonWeight,
                           String quantityText, String cartonContentsText,
                           String name, String colour, String size, String variantSize,
                           boolean colourInName) {
            this(description, cartons, pieces, outerCartonDimensions, piecesPerOuterCarton,
                    barcode, outerCartonBarcode, outerCartonVolume, outerCartonWeight,
                    quantityText, cartonContentsText, name, colour, size, variantSize, colourInName, null);
        }

        /** Compatibility for callers written before the description was split into its parts. */
        public PackingItem(String description, int cartons, int pieces,
                           String outerCartonDimensions, Integer piecesPerOuterCarton,
                           String barcode, String outerCartonBarcode,
                           String outerCartonVolume, String outerCartonWeight,
                           String quantityText, String cartonContentsText) {
            this(description, cartons, pieces, outerCartonDimensions, piecesPerOuterCarton,
                    barcode, outerCartonBarcode, outerCartonVolume, outerCartonWeight,
                    quantityText, cartonContentsText, description, null, null, null, false, null);
        }

        /** Compatibility for callers that only need the operational quantities. */
        public PackingItem(String description, int cartons, int pieces) {
            this(description, cartons, pieces, null, null, null, null, null, null);
        }

        /** Compatibility for callers written before the quantities carried their unit. */
        public PackingItem(String description, int cartons, int pieces,
                           String outerCartonDimensions, Integer piecesPerOuterCarton,
                           String barcode, String outerCartonBarcode,
                           String outerCartonVolume, String outerCartonWeight) {
            this(description, cartons, pieces, outerCartonDimensions, piecesPerOuterCarton,
                    barcode, outerCartonBarcode, outerCartonVolume, outerCartonWeight, null, null);
        }

        /** Compatibility for callers written before volume and weight travelled along. */
        public PackingItem(String description, int cartons, int pieces,
                           String outerCartonDimensions, Integer piecesPerOuterCarton,
                           String barcode, String outerCartonBarcode) {
            this(description, cartons, pieces, outerCartonDimensions, piecesPerOuterCarton,
                    barcode, outerCartonBarcode, null, null);
        }
    }

    /**
     * One pallet (or kar) as it will stand on the truck. {@code heading} is what its head prints, in the slip's
     * language: "Pallet 2 van 4" / "Kar 2 van 4" for an automatic name, the own name plus " · 2 van 4" otherwise;
     * {@code ownName} that own name (null for "Pallet n" / "Kar n") and {@code position} the "2 van 4" alone, for
     * the big head of the per-pallet page. {@code quantityText} sums the pieces when all its products count the
     * same unit, else null.
     */
    record PackingPallet(String label, String type, Integer heightCm, List<PackingItem> items,
                         String heading, String ownName, String position,
                         int cartons, int pieces, String quantityText) {
        public PackingPallet {
            items = items == null ? List.of() : List.copyOf(items);
            if (heading == null || heading.isBlank()) heading = label;
        }

        /** Compatibility for callers written before the "n van N" heads: the label is the head. */
        public PackingPallet(String label, String type, Integer heightCm, List<PackingItem> items) {
            this(label, type, heightCm, items, label, null, null,
                    items == null ? 0 : items.stream().mapToInt(PackingItem::cartons).sum(),
                    items == null ? 0 : items.stream().mapToInt(PackingItem::pieces).sum(), null);
        }
    }

    /**
     * Everything the warehouse needs to pick and the transporter to load.
     * No prices - this paper travels with the goods.
     */
    record PackingSlip(SalesOrder order, Customer customer,
                       List<PackingPallet> pallets, List<PackingItem> loose,
                       int totalCartons, int totalPieces,
                       boolean looseCartons,
                       /* "48 bowls"; null when the lines count different units and a sum would lie. */
                       String totalQuantityText,
                       /* The slip's language when chosen in the ERP (2026-12-11); null = the customer's. */
                       Language language) {
        /** Compatibility for callers written before the slip's language could be chosen. */
        public PackingSlip(SalesOrder order, Customer customer,
                           List<PackingPallet> pallets, List<PackingItem> loose,
                           int totalCartons, int totalPieces, boolean looseCartons, String totalQuantityText) {
            this(order, customer, pallets, loose, totalCartons, totalPieces, looseCartons, totalQuantityText, null);
        }

        /** The language the slip prints in: the chosen one, else the customer's, else Dutch. */
        public Language slipLanguage() {
            return language != null ? language : customer == null ? Language.NL : customer.language();
        }

        /** The omdozen of the loose rest, for the overview of the per-pallet pakbon. */
        public int looseCartonCount() {
            return loose == null ? 0 : loose.stream().mapToInt(PackingItem::cartons).sum();
        }

        /** Compatibility for callers written before the quantities carried their unit. */
        public PackingSlip(SalesOrder order, Customer customer,
                           List<PackingPallet> pallets, List<PackingItem> loose,
                           int totalCartons, int totalPieces, boolean looseCartons) {
            this(order, customer, pallets, loose, totalCartons, totalPieces, looseCartons, null, null);
        }
    }

    Document packingSlip(PackingSlip slip);

    /** Optional warehouse-facing product master data; prices remain impossible here. */
    default Document packingSlip(PackingSlip slip, SalesPdfOptions options) {
        return packingSlip(slip);
    }
}
