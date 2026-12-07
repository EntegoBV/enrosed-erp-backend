package be.enrosed.sales.adapter.in.rest;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** Customer-safe wire contract for the public website quote builder. */
public final class PublicQuoteDtos {

    private PublicQuoteDtos() {}

    public record Destination(
            String countryCode,
            String postalCode,
            String city,
            String address
    ) {}

    /**
     * One product of a request, with exactly one of two quantities. {@code cartons} counts full
     * outer cartons (every client before order steps, and products sold per carton); the server
     * multiplies by the carton content. {@code quantity} counts sales units, for a product sold per
     * verpakking or per stuk (allowed for any product whose carton content is known when it sells
     * per carton); the server rounds it up to the product's order step. An absent field is not
     * written, so a carton item reads exactly as it always did.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ItemRequest(Long productId, Integer cartons, Integer quantity) {
        /** The carton contract of every client written before order steps. */
        public ItemRequest(Long productId, Integer cartons) {
            this(productId, cartons, null);
        }
    }

    public record PreviewRequest(
            String language,
            String fulfillment,
            String vatNumber,
            Destination destination,
            List<ItemRequest> items,
            Long pickupLocationId
    ) {
        /** Compatibility for clients written before selectable collection points. */
        public PreviewRequest(String language, String fulfillment, String vatNumber,
                              Destination destination, List<ItemRequest> items) {
            this(language, fulfillment, vatNumber, destination, items, null);
        }
    }

    public record SubmitRequest(
            String language,
            String fulfillment,
            String vatNumber,
            Destination destination,
            List<ItemRequest> items,
            /** Legal/home country of the buyer; distinct from a delivery destination. */
            String companyCountryCode,
            String companyName,
            String contactName,
            String email,
            String phone,
            String notes,
            Boolean privacyAccepted,
            /** Honeypot. Real clients leave this field empty. */
            String website,
            Long pickupLocationId,
            /** Server-minted proof that this form was open for a plausible amount of time. */
            String formToken,
            /** Cloudflare Turnstile token; required only when Turnstile is configured. */
            String challengeToken,
            /** Tick box "I would also like a login"; the answer never tells whether it was stored. */
            Boolean loginRequested
    ) {
        /** Compatibility for clients and tests written before the login tick box. */
        public SubmitRequest(String language, String fulfillment, String vatNumber,
                             Destination destination, List<ItemRequest> items,
                             String companyCountryCode, String companyName, String contactName,
                             String email, String phone, String notes, Boolean privacyAccepted,
                             String website, Long pickupLocationId, String formToken,
                             String challengeToken) {
            this(language, fulfillment, vatNumber, destination, items, companyCountryCode,
                    companyName, contactName, email, phone, notes, privacyAccepted, website,
                    pickupLocationId, formToken, challengeToken, null);
        }

        /** Compatibility for clients written before selectable collection points. */
        public SubmitRequest(String language, String fulfillment, String vatNumber,
                             Destination destination, List<ItemRequest> items,
                             String companyCountryCode, String companyName, String contactName,
                             String email, String phone, String notes, Boolean privacyAccepted,
                             String website) {
            this(language, fulfillment, vatNumber, destination, items, companyCountryCode,
                    companyName, contactName, email, phone, notes, privacyAccepted, website,
                    null, null, null);
        }

        /** Compatibility for clients/tests with collection points but before form protection. */
        public SubmitRequest(String language, String fulfillment, String vatNumber,
                             Destination destination, List<ItemRequest> items,
                             String companyCountryCode, String companyName, String contactName,
                             String email, String phone, String notes, Boolean privacyAccepted,
                             String website, Long pickupLocationId) {
            this(language, fulfillment, vatNumber, destination, items, companyCountryCode,
                    companyName, contactName, email, phone, notes, privacyAccepted, website,
                    pickupLocationId, null, null);
        }
    }

    public record ConfigurationResponse(
            String currency,
            String priceBasis,
            String quantityBasis,
            List<String> fulfillmentMethods,
            String disclaimerCode,
            List<CountryOption> countries,
            List<ProductPrice> products,
            List<PickupLocation> pickupLocations,
            boolean pricesVisible,
            /**
             * "PER_PRODUCT": each product publishes its own order step and a request may carry
             * {@code quantity} items. {@code quantityBasis} stays "FULL_CARTONS" for older sites.
             */
            String quantitySteps
    ) {
        public static final String PER_PRODUCT = "PER_PRODUCT";

        public ConfigurationResponse(String currency, String priceBasis, String quantityBasis,
                                     List<String> fulfillmentMethods, String disclaimerCode,
                                     List<CountryOption> countries, List<ProductPrice> products,
                                     List<PickupLocation> pickupLocations) {
            this(currency, priceBasis, quantityBasis, fulfillmentMethods, disclaimerCode,
                    countries, products, pickupLocations, true, PER_PRODUCT);
        }
        /** Compatibility for server/resource tests predating public pickup choices. */
        public ConfigurationResponse(String currency, String priceBasis, String quantityBasis,
                                     List<String> fulfillmentMethods, String disclaimerCode,
                                     List<CountryOption> countries, List<ProductPrice> products) {
            this(currency, priceBasis, quantityBasis, fulfillmentMethods, disclaimerCode,
                    countries, products, List.of());
        }
    }

    /** Public, customer-safe projection of one enabled stock location. */
    public record PickupLocation(
            Long id,
            String label,
            String address,
            String instructions,
            int position
    ) {}

    public record CountryOption(
            String code,
            String name,
            BigDecimal minimumOrderNet,
            int transitDays
    ) {}

    public record ProductPrice(
            Long productId,
            BigDecimal unitPriceNet,
            boolean priceAvailable,
            int piecesPerCarton,
            String salesUnit,
            Integer piecesPerDisplay,
            /* What one piece is called in the requested language; not a price, so never hidden. */
            be.enrosed.catalog.adapter.in.rest.UnitDto unit,
            /* "Verkocht per": CARTON, PACKAGE or UNIT, never null; not a price, so never hidden. */
            String orderStep,
            /* Sales units one order step moves; null for a carton step whose carton content is unknown. */
            Integer unitsPerOrderStep,
            /*
             * "CUSTOMER" when unitPriceNet is the logged-in customer's own agreed price; absent otherwise,
             * so the anonymous answer reads exactly as before. Only the account route sets it.
             */
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String priceSource
    ) {
        public static final String CUSTOMER = "CUSTOMER";

        /** A public list price: every anonymous product and a logged-in one without an agreed price. */
        public ProductPrice(Long productId, BigDecimal unitPriceNet, boolean priceAvailable, int piecesPerCarton,
                            String salesUnit, Integer piecesPerDisplay, be.enrosed.catalog.adapter.in.rest.UnitDto unit,
                            String orderStep, Integer unitsPerOrderStep) {
            this(productId, unitPriceNet, priceAvailable, piecesPerCarton, salesUnit, piecesPerDisplay, unit,
                    orderStep, unitsPerOrderStep, null);
        }

        public ProductPrice(Long productId, BigDecimal unitPriceNet, boolean priceAvailable, int piecesPerCarton,
                            String salesUnit, Integer piecesPerDisplay) {
            this(productId, unitPriceNet, priceAvailable, piecesPerCarton, salesUnit, piecesPerDisplay, null,
                    "CARTON", piecesPerCarton > 0 ? piecesPerCarton : null);
        }

        public ProductPrice(Long productId, BigDecimal unitPriceNet, boolean priceAvailable, int piecesPerCarton) {
            this(productId, unitPriceNet, priceAvailable, piecesPerCarton, "PIECE", null);
        }
    }

    public record EstimateResponse(
            String currency,
            String priceBasis,
            String fulfillment,
            PickupLocation pickupLocation,
            String estimateStatus,
            String disclaimerCode,
            List<LineEstimate> lines,
            ShippingEstimate shipping,
            TotalsEstimate totals,
            ValidationSummary validation,
            boolean pricesVisible
    ) {
        public EstimateResponse(String currency, String priceBasis, String fulfillment,
                                PickupLocation pickupLocation, String estimateStatus,
                                String disclaimerCode, List<LineEstimate> lines,
                                ShippingEstimate shipping, TotalsEstimate totals,
                                ValidationSummary validation) {
            this(currency, priceBasis, fulfillment, pickupLocation, estimateStatus,
                    disclaimerCode, lines, shipping, totals, validation, true);
        }
    }

    /**
     * {@code cartons} is what ships (a part carton is one carton), or the cartons asked for when
     * their content is still unknown; {@code quantityPieces} is the stored, rounded quantity in
     * sales units. {@code orderStep} names the product's step, {@code unitsPerOrderStep} the step
     * applied to this line (null for a carton step whose content is unknown).
     */
    public record LineEstimate(
            Long productId,
            String sku,
            int cartons,
            int quantityPieces,
            int piecesPerCarton,
            BigDecimal unitPriceNet,
            BigDecimal discountPct,
            BigDecimal lineTotalNet,
            boolean priceAvailable,
            String orderStep,
            Integer unitsPerOrderStep,
            /*
             * "CUSTOMER" when the line is priced at the logged-in customer's own agreed price (for a
             * product kept on a changed order: when it was ordered at one); absent otherwise, so an
             * anonymous estimate reads exactly as before.
             */
            @JsonInclude(JsonInclude.Include.NON_NULL)
            String priceSource
    ) {
        /** A line at the public list price. */
        public LineEstimate(Long productId, String sku, int cartons, int quantityPieces, int piecesPerCarton,
                            BigDecimal unitPriceNet, BigDecimal discountPct, BigDecimal lineTotalNet,
                            boolean priceAvailable, String orderStep, Integer unitsPerOrderStep) {
            this(productId, sku, cartons, quantityPieces, piecesPerCarton, unitPriceNet, discountPct, lineTotalNet,
                    priceAvailable, orderStep, unitsPerOrderStep, null);
        }
    }

    /**
     * The logged-in customer's own agreed prices of the products the website sells (never the list
     * price), for the product pages: {@code GET /api/v1/public/account/prices}.
     */
    public record AccountPriceList(String currency, String priceBasis, List<AccountPrice> prices) {}

    /**
     * One agreed price, EUR excl. VAT per sales unit like {@code unitPriceNet} of the configuration;
     * {@code piecesPerDisplay} follows the configuration's rule (set for a display packaging).
     */
    public record AccountPrice(Long productId, BigDecimal unitPriceNet, String salesUnit, Integer piecesPerDisplay) {}

    public record ShippingEstimate(
            String status,
            String source,
            BigDecimal freightNet,
            BigDecimal handlingNet,
            BigDecimal totalNet,
            int pallets,
            int cartons
    ) {}

    public record TotalsEstimate(
            BigDecimal goodsGrossNet,
            BigDecimal lineDiscountNet,
            BigDecimal goodsAfterLineDiscountNet,
            BigDecimal orderDiscountPct,
            BigDecimal orderDiscountNet,
            BigDecimal goodsNet,
            BigDecimal shippingNet,
            BigDecimal totalNet,
            BigDecimal vatRatePct,
            BigDecimal vatAmount,
            BigDecimal totalInclVat,
            String vatTreatment,
            boolean vatProvisional
    ) {}

    public record ValidationSummary(
            boolean canSubmit,
            boolean requiresReview,
            Boolean meetsMinimum,
            BigDecimal minimumOrderNet,
            BigDecimal minimumShortfallNet,
            List<String> messageCodes
    ) {}

    public record SubmissionResponse(
            String reference,
            String status,
            String bindingStatus,
            String disclaimerCode,
            EstimateResponse estimate
    ) {}

    /**
     * The load plan of a basket: {@code POST /api/v1/public/quotes/load}. {@code carrier} is "PALLET"
     * (also when null or blank) or "DEENSE_KAR"; {@code items} exactly as an estimate takes them.
     * {@code full}: true asks the places of every carrier up to the larger drawing cap, anything else
     * only those of the first carriers.
     */
    public record LoadRequest(String carrier, List<ItemRequest> items, Boolean full) {}

    /**
     * How a basket loads on pallets or Deense karren. It holds no price, no stock and no weight.
     * {@code count}: the carriers the selection counts, for PALLET what {@code shipping.pallets} of an
     * estimate of the same items says. {@code cartons}: the outer cartons standing on those carriers.
     * {@code products}: every product that stands on a carrier, in line order; a box points at one by
     * its index. {@code units}: one per carrier, in loading order. {@code unplaced}: what stands on no
     * carrier, and why. {@code boxesCapped}: one or more units carry no boxes only because of the
     * drawing cap.
     */
    public record LoadResponse(
            String carrier,
            LoadFloor floor,
            int count,
            int cartons,
            List<LoadProduct> products,
            List<LoadUnit> units,
            List<LoadLeft> unplaced,
            boolean boxesCapped
    ) {}

    /**
     * The carrier as documents print it (the nominal floor, the base inside the maximum height) and the
     * allowance per edge this count loaded with: 0 where it counted on the nominal floor, and along
     * the length of a Deense kar always 0. All in cm.
     */
    public record LoadFloor(
            BigDecimal lengthCm,
            BigDecimal widthCm,
            BigDecimal baseHeightCm,
            BigDecimal maxHeightCm,
            BigDecimal spillLengthCm,
            BigDecimal spillWidthCm
    ) {}

    /** The outer carton as it was loaded: the product's own carton sizes in cm. */
    public record LoadProduct(long productId, BigDecimal lengthCm, BigDecimal widthCm, BigDecimal heightCm) {}

    /**
     * One carrier. {@code heightCm}: the loaded height including the pallet's wood or the kar's base, to
     * one decimal. {@code layout}: "PACKED" when the boxes are the whole load as the count packed it,
     * "UNIT" when they are this carrier's cartons packed on their own, null when there is no picture.
     * {@code items}: the products on this carrier, in the layout's order. {@code boxes}: null without a
     * layout or past the drawing cap, else one {@code [product, x, y, z, up, turned]} per carton:
     * {@code product} the index into {@code LoadResponse.products}; {@code x, y, z} the lowest corner in
     * hundredths of a cm, x along the floor's length and z along its width from the corner of the
     * nominal floor (so as low as minus the spill), y up from the floor's surface; {@code up} 0 upright
     * (the height stands), 1 on its long side (the width stands), 2 on its end (the length stands);
     * {@code turned} 1 for a quarter turn on the floor (the footprint's sides swap), else 0.
     */
    public record LoadUnit(int cartons, BigDecimal heightCm, String layout, List<LoadItem> items, List<int[]> boxes) {}

    public record LoadItem(long productId, int cartons) {}

    /**
     * {@code reason}: "NO_SIZE" (the carton sizes are missing), "NO_FIT" (it fits no carrier of this
     * kind: too large, too high or too heavy) or "NO_CONTENT" (the carton content is unknown, so
     * nothing could be counted; {@code cartons} is then what was asked).
     */
    public record LoadLeft(long productId, int cartons, String reason) {}

    public record ErrorResponse(
            String code,
            String message,
            Map<String, String> fieldErrors
    ) {}
}
