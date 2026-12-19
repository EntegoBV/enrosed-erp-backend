package be.enrosed.sales.application;

import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.catalog.domain.OrderSteps;
import be.enrosed.catalog.domain.Product;
import be.enrosed.sales.domain.*;
import be.enrosed.shared.Language;
import be.enrosed.shared.Money;
import be.enrosed.shipping.domain.CarrierQuote;
import jakarta.enterprise.context.ApplicationScoped;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Prices a sales order.
 *
 * The price starts from the cost price out of the purchase calculation plus
 * a markup. That markup comes from the product itself, or - when the order
 * says so - from a percentage over the whole order. Then the tier discounts:
 * first per line on that product's quantity, then on the order total.
 *
 * Freight follows the order's explicit strategy: the destination-country
 * tariff per pallet, an own rate per cubic metre, or one fixed total.
 * Physical packing stays separate: palletised and loose-carton loads both
 * retain their outer-carton CBM. A Deense kar counts karren on its own spec
 * (the context's pallet) but is never billed per pallet: its freight is
 * filled in by hand.
 *
 * The floor the load is counted on is chosen here, once per pricing ({@link #floorFor}): the
 * context's pallet with the document's own spill, or the same pallet without it when the spill
 * would cost a pallet. Every figure of one answer comes from that one floor, and
 * totals.palletSpillCm names it.
 */
@ApplicationScoped
public class SalesPricingCalculator {

    private final PalletCalculator pallets;

    public SalesPricingCalculator(PalletCalculator pallets, DeliveryCalculator delivery) {
        this.pallets = pallets;
        this.delivery = delivery;
    }

    public record Context(
            Country country,
            Customer customer,
            PalletSpec pallet,
            List<DiscountTier> lineTiers,
            List<DiscountTier> orderTiers,
            VatCalculator.Result vat,
            /** The shipping organisation, loaded when the order prices freight by staffel. */
            be.enrosed.shipping.domain.Carrier carrier,
            SalesSplitPricing splitPricing,
            /** How the automatic pallets are counted: the rule the document was stored with. */
            PalletCountRule palletRule,
            /** The staff figures on where each line's price comes from; null prices without them. */
            PriceHints priceHints,
            /** No country minimum order value: a document made from partner meldingen bills what was sold. */
            boolean minimumExempt,
            /**
             * When the document left concept (LeftConcept.moment), read by the caller only where a line
             * follows the catalogue; null for a concept, and where no line needs it.
             */
            java.time.Instant leftConcept
    ) {
        /** A context without a rule prices a document that is not stored yet: as a new one counts. */
        public Context {
            palletRule = palletRule == null ? PalletCountRule.forNew() : palletRule;
        }
        public Context(Country country, Customer customer, PalletSpec pallet,
                       List<DiscountTier> lineTiers, List<DiscountTier> orderTiers,
                       VatCalculator.Result vat, be.enrosed.shipping.domain.Carrier carrier,
                       SalesSplitPricing splitPricing, PalletCountRule palletRule, PriceHints priceHints,
                       boolean minimumExempt) {
            this(country, customer, pallet, lineTiers, orderTiers, vat, carrier, splitPricing, palletRule, priceHints,
                    minimumExempt, null);
        }
        public Context(Country country, Customer customer, PalletSpec pallet,
                       List<DiscountTier> lineTiers, List<DiscountTier> orderTiers,
                       VatCalculator.Result vat, be.enrosed.shipping.domain.Carrier carrier,
                       SalesSplitPricing splitPricing, PalletCountRule palletRule, PriceHints priceHints) {
            this(country, customer, pallet, lineTiers, orderTiers, vat, carrier, splitPricing, palletRule, priceHints, false);
        }
        public Context(Country country, Customer customer, PalletSpec pallet,
                       List<DiscountTier> lineTiers, List<DiscountTier> orderTiers,
                       VatCalculator.Result vat, be.enrosed.shipping.domain.Carrier carrier,
                       SalesSplitPricing splitPricing, PalletCountRule palletRule) {
            this(country, customer, pallet, lineTiers, orderTiers, vat, carrier, splitPricing, palletRule, null);
        }
        public Context(Country country, Customer customer, PalletSpec pallet,
                       List<DiscountTier> lineTiers, List<DiscountTier> orderTiers,
                       VatCalculator.Result vat, be.enrosed.shipping.domain.Carrier carrier,
                       SalesSplitPricing splitPricing) {
            this(country, customer, pallet, lineTiers, orderTiers, vat, carrier, splitPricing, null);
        }
        public Context(Country country, Customer customer, PalletSpec pallet,
                       List<DiscountTier> lineTiers, List<DiscountTier> orderTiers,
                       VatCalculator.Result vat, be.enrosed.shipping.domain.Carrier carrier) {
            this(country, customer, pallet, lineTiers, orderTiers, vat, carrier, null);
        }
        /** Pre-carrier signature for callers without a staffel. */
        public Context(Country country, Customer customer, PalletSpec pallet,
                       List<DiscountTier> lineTiers, List<DiscountTier> orderTiers,
                       VatCalculator.Result vat) {
            this(country, customer, pallet, lineTiers, orderTiers, vat, null);
        }
    }

    private final DeliveryCalculator delivery;

    /**
     * For the staff view of one document: the customer's active agreed prices of today, and whether a
     * line without a price source shows them too (a concept that pins them). A line with a source
     * always gets its standard and customer price.
     */
    public record PriceHints(Map<Long, BigDecimal> customerPrices, boolean unsourcedLines) {
        public PriceHints {
            customerPrices = customerPrices == null ? Map.of() : Map.copyOf(customerPrices);
        }
    }

    /**
     * The step a line rounds to when its document does not keep exact pieces: 1 on a line staff
     * set to per piece (the choice wins over whatever step is stamped), else the one the line
     * remembers from its last save, else the product's current step.
     */
    public static int unitsPerOrderStep(SalesOrderLine line, Product product) {
        if (line != null && line.countsPerPiece()) return 1;
        Integer remembered = line == null ? null : line.unitsPerOrderStep();
        return remembered != null && remembered >= 1 ? remembered : OrderSteps.unitsPerStep(product);
    }

    /**
     * The quantity a line is charged, and so delivered: what it says, rounded up to its step
     * unless its document keeps exact pieces. An unavailable line charges nothing.
     */
    public static int chargedQuantity(SalesOrderLine line, Product product, boolean exact) {
        int requested = line.isUnavailable() ? 0 : Math.max(0, line.quantity());
        return OrderSteps.roundUp(requested, exact ? 1 : unitsPerOrderStep(line, product));
    }

    public PricedOrder price(SalesOrder order, Map<Long, Product> productsById, Context context) {
        return price(order, productsById, context, false);
    }

    PricedOrder price(SalesOrder order, Map<Long, Product> productsById, Context context, boolean staffDetail) {

        SalesSplitPricing split = context.splitPricing();
        if (split != null && (split.lines().size() != order.lines().size()
                || context.vat() == null || split.vatTreatment() != context.vat().treatment()
                || split.vatRatePct().compareTo(context.vat().ratePct()) != 0))
            throw new be.enrosed.shared.BusinessRuleException("De vastgelegde orderverdeling past niet bij de huidige producten of btw-gegevens; controleer de oorspronkelijke bestelling");

        /* The one floor of this answer: with the document's spill, or without it where the spill would
           cost a pallet (floorFor). Nothing below reads context.pallet() again. */
        Floor floor = floorFor(order, productsById, context);
        PalletSpec spec = floor.pallet();

        List<PricedOrder.Line> lines = new ArrayList<>();
        List<PalletCalculator.Load> palletInput = new ArrayList<>();
        List<String> withoutCost = new ArrayList<>();
        List<String> withoutCartonDimensions = new ArrayList<>();
        List<String> withoutPalletFit = new ArrayList<>();
        /* The part of withoutPalletFit that fails on a missing omdoos size rather than on the pallet. */
        List<String> withoutPalletFitSize = new ArrayList<>();

        BigDecimal gross = BigDecimal.ZERO;
        BigDecimal lineDiscountTotal = BigDecimal.ZERO;
        BigDecimal costTotal = BigDecimal.ZERO;
        BigDecimal cbmTotal = BigDecimal.ZERO;
        BigDecimal weightTotal = BigDecimal.ZERO;
        int pieces = 0;
        int cartonsTotal = 0;
        boolean palletised = order.loadMode() == LoadMode.PALLETS;

        int splitIndex = 0;
        for (SalesOrderLine line : order.lines()) {
            SalesSplitPricing.Line allocated = split == null ? null : split.lines().get(splitIndex++);
            if (allocated != null && (allocated.productId() != line.productId() || allocated.quantity() != line.quantity()))
                throw new be.enrosed.shared.BusinessRuleException("Aantallen en producten van een gesplitste bestelling staan vast");
            Product product = productsById.get(line.productId());
            if (product == null && allocated != null) throw new be.enrosed.shared.BusinessRuleException("Een product uit de vastgelegde levering ontbreekt; herstel de productgegevens voordat je verdergaat");
            if (product == null) continue;

            Carton carton = product.carton() == null ? Carton.empty() : product.carton();
            /* Quantities are entered in sales units and sold per the product's order step: a full
               carton unless the product says per verpakking or per stuk. Rounding up happens right
               here, so what you see on screen is what actually goes out the door. A part carton
               still ships, and counts for volume, weight and pallets, as one full carton. */
            /* A partner deal follows the container: the pieces it holds, not a full last step. */
            boolean exact = exactPieces(order, allocated != null);
            int step = exact ? 1 : unitsPerOrderStep(line, product);
            int quantity = chargedQuantity(line, product, exact);
            int cartons = carton.cartonsFor(quantity);

            boolean validOuterCarton = hasValidOuterCarton(carton);
            if (quantity > 0 && !validOuterCarton) withoutCartonDimensions.add(product.sku());

            /* The line's omdozen on the chosen floor, built as floorFor builds them (loadOn). */
            PalletCalculator.Load load = palletised ? loadOn(spec, product, carton, cartons) : null;
            PalletCalculator.Fit fit = load != null ? load.fit() : PalletCalculator.Fit.none("losse dozen");
            if (palletised && quantity > 0 && fit.cartonsPerPallet() <= 0) {
                withoutPalletFit.add(product.sku());
                if (!hasCartonSize(carton)) withoutPalletFitSize.add(product.sku());
            }
            int linePallets = palletised
                    ? pallets.palletsFor(cartons, fit.cartonsPerPallet()) : 0;
            if (load != null) palletInput.add(load);
            int usedPalletLayers = palletised ? usedPalletLayers(fit, cartons) : 0;
            BigDecimal calculatedPalletHeight = load != null
                    ? calculatedPalletHeight(load.cartonHeightCm(), spec, usedPalletLayers)
                    : BigDecimal.ZERO;

            /* Keep exact carton volume for totals and per-CBM freight. Only
               the response field is rounded; rounding every line first can
               underprice a load made from many small cartons. */
            BigDecimal exactCbm = carton.cbm().multiply(BigDecimal.valueOf(cartons));
            BigDecimal cbm = exactCbm.setScale(3, RoundingMode.HALF_UP);
            BigDecimal exactWeight = Money.nz(carton.weightKg()).multiply(BigDecimal.valueOf(cartons));
            BigDecimal weight = exactWeight.setScale(1, RoundingMode.HALF_UP);

            BigDecimal manualPrice = line.unitPriceEur();
            if (order.markupMode() == MarkupMode.CONTAINER_COST && manualPrice == null && line.hasUnitCost())
                manualPrice = line.unitCostEur();
            BigDecimal unitPrice = allocated == null ? unitPriceFor(product, order, manualPrice, context.leftConcept()) : allocated.unitPrice();
            BigDecimal lineGross = allocated == null ? unitPrice.multiply(BigDecimal.valueOf(quantity)) : allocated.gross();

            List<DiscountTier> productLineTiers = lineTiersForProduct(
                    context.lineTiers(), product.id());
            /* A partner pays our landed cost: no staffel on top of it. */
            BigDecimal tierPct = allocated != null ? allocated.tierPercent() : automaticDiscountsExcluded(order) ? BigDecimal.ZERO : tierPercentFor(productLineTiers, quantity);
            BigDecimal manualPct = allocated == null ? Money.nz(line.manualDiscountPct()) : allocated.manualPercent();
            BigDecimal discountPct = tierPct.add(manualPct).min(Money.HUNDRED);
            BigDecimal discountAmount = allocated == null ? Money.percentOf(lineGross, discountPct) : allocated.discountAmount();
            BigDecimal net = allocated == null ? lineGross.subtract(discountAmount) : allocated.net();

            /* The cost the line was written with; a line without one (older
               documents, a product that had no cost yet) reads today's cost. */
            /* A credit note keeps the cost its line was written with, an explicit zero included: a
               price correction reverses revenue, not cost. */
            BigDecimal expectedUnit = allocated != null ? allocated.landedUnitCost()
                    : line.hasUnitCost() || order.isCreditNote() && line.unitCostEur() != null ? Money.nz(line.unitCostEur())
                    : Money.nz(product.landedCostEur());
            /* After shipment the margin uses what the pieces that left cost (FIFO over the batches); the documents
               with their own cost rule keep the expected cost. */
            boolean fromStock = allocated == null && line.stockCostEur() != null && !order.isCreditNote()
                    && !order.isPartnerDeal() && order.markupMode() != MarkupMode.CONTAINER_COST;
            BigDecimal landedUnit = fromStock ? line.stockCostEur() : expectedUnit;
            if (landedUnit.signum() == 0 && !line.isUnavailable() && !order.isCreditNote()) withoutCost.add(product.sku());
            BigDecimal lineCost = allocated == null ? landedUnit.multiply(BigDecimal.valueOf(quantity)) : allocated.costTotal();

            DiscountTier next = automaticDiscountsExcluded(order) ? null : nextTier(productLineTiers, quantity);

            /* Delivery term: from stock we count from the next working day
               plus transit time; otherwise no date, only what is short. */
            DeliveryCalculator.Estimate estimate =
                    delivery.estimate(context.country(), quantity, product.stockQuantity(),
                            product.inventoryKnown());
            String manualWeek = line.deliveryWeek();

            /* Where the price comes from, and on one staff view the catalogue and customer price of today. */
            PriceHints hints = context.priceHints();
            boolean hinted = hints != null && (line.priceSource() != null
                    || hints.unsourcedLines() && hints.customerPrices().containsKey(product.id()));
            BigDecimal standardPrice = hinted ? unitPriceFor(product, order, null, context.leftConcept()) : null;

            lines.add(new PricedOrder.Line(
                    /* Internal screens read the plain name with colour; the
                       dimensions live in their own columns. */
                    product.id(), product.sku(), product.nameWithColour(),
                    /* The same line in the customer's language; that goes to
                       the quote and the portal, while our screens keep showing
                       our own description. */
                    product.describeIn(context.customer() == null
                            ? Language.NL : context.customer().language()),
                    product.photoForSalesDocument() == null ? null
                            : "/api/products/" + product.id() + "/photos/" + product.photoForSalesDocument().id(),
                    quantity, cartons, fit.cartonsPerPallet(), linePallets,
                    fit.perLayer(), usedPalletLayers, calculatedPalletHeight,
                    cbm, weight,
                    Money.unit(unitPrice), Money.money(lineGross),
                    tierPct, manualPct, discountPct, Money.money(discountAmount),
                    Money.money(net),
                    quantity > 0 ? Money.unit(Money.divide(net, BigDecimal.valueOf(quantity))) : BigDecimal.ZERO,
                    Money.unit(landedUnit), Money.money(lineCost),
                    Money.money(net.subtract(lineCost)),
                    net.signum() > 0
                            ? Money.divide(net.subtract(lineCost).multiply(Money.HUNDRED), net)
                                    .setScale(2, RoundingMode.HALF_UP)
                            : BigDecimal.ZERO,
                    next == null || allocated != null ? null : next.minQuantity(),
                    next == null || allocated != null ? null : next.percent(),
                    product.inventoryKnown() ? product.stockQuantity() : null,
                    product.inventoryKnown(),
                    !line.isUnavailable() && estimate.fromStock(),
                    line.isUnavailable() ? Integer.valueOf(0) : estimate.shortfall(),
                    line.isUnavailable() || estimate.earliestDate() == null ? null : estimate.earliestDate().toString(),
                    line.isUnavailable() ? null : manualWeek != null && !manualWeek.isBlank() ? manualWeek : estimate.week(),
                    line.isUnavailable() ? null : estimate.explanation(), line.isUnavailable(), line.requestedQuantity(),
                    product.packaging().orderStep(), step,
                    Money.unit(expectedUnit), fromStock ? Money.unit(line.stockCostEur()) : null,
                    line.priceSource(),
                    standardPrice != null && standardPrice.signum() > 0 ? Money.unit(standardPrice) : null,
                    hinted && hints.customerPrices().containsKey(product.id())
                            ? Money.unit(hints.customerPrices().get(product.id())) : null,
                    /* The line's own choice, and whether a staff screen may offer it here: the document
                       rounds and the product's step of today is more than one unit. */
                    line.countsPerPiece() ? Boolean.TRUE : null,
                    !exact && OrderSteps.unitsPerStep(product) > 1 ? Boolean.TRUE : null));

            gross = gross.add(lineGross);
            lineDiscountTotal = lineDiscountTotal.add(discountAmount);
            costTotal = costTotal.add(lineCost);
            cbmTotal = cbmTotal.add(exactCbm);
            weightTotal = weightTotal.add(exactWeight);
            pieces += quantity;
            cartonsTotal += cartons;
        }

        /* ---- kortingen ------------------------------------------------- */
        BigDecimal subtotal = split == null ? gross.subtract(lineDiscountTotal)
                : split.lines().stream().map(SalesSplitPricing.Line::net).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal orderTierPct = split != null ? split.orderTierPercent() : automaticDiscountsExcluded(order) ? BigDecimal.ZERO : tierPercentFor(context.orderTiers(), pieces);
        BigDecimal orderDiscount = split == null ? Money.percentOf(subtotal, orderTierPct) : split.orderDiscountAmount();
        BigDecimal afterOrderTier = subtotal.subtract(orderDiscount);

        /* The extra discount comes after the tier and computes over what is
           left, so the two never run double over the same amount. */
        BigDecimal extraPct = split == null ? Money.nz(order.extraDiscountPct()) : split.extraDiscountPercent();
        BigDecimal extraDiscount = split == null ? Money.percentOf(afterOrderTier, extraPct) : split.extraDiscountAmount();
        BigDecimal goodsTotal = split == null ? afterOrderTier.subtract(extraDiscount) : split.goodsTotal();

        /* ---- vracht per pallet ----------------------------------------- */
        /* Counted once: where choosing the floor already counted these same loads on it, that count stands. */
        PalletCalculator.OrderPallets palletCounts = !palletised ? PalletCalculator.OrderPallets.NONE
                : floor.counted() != null ? floor.counted()
                : pallets.forOrder(palletInput, spec, context.palletRule());
        Country country = context.country();

        /* Hand-built pallets take over the freight count the moment they
           exist: the seller laid out the load and knows better than the
           formula. Cartons left off any pallet are reported, not silently
           re-added - the warning on screen is the guard rail. Without them
           the automatic count follows the document's rule: PACKED (made
           since 2026-11-25) loads the pallets one after the other, each as
           full as it goes; MIXED stacks whole layers per product; STRICT
           (left concept before 2026-11-04) puts every product on pallets of
           its own. */
        int manualPallets = palletised ? order.pallets().size() : 0;
        int assignedCartons = order.pallets().stream()
                .flatMap(pallet -> pallet.items().stream())
                .mapToInt(be.enrosed.sales.domain.OrderPallet.Item::cartons)
                .sum();
        int unassignedCartons = manualPallets == 0 ? 0
                : Math.max(0, cartonsTotal - assignedCartons);
        int palletsForFreight = manualPallets > 0 ? manualPallets : palletCounts.automatic();

        BigDecimal freight = BigDecimal.ZERO;
        BigDecimal handling = BigDecimal.ZERO;
        boolean freightIsMinimum = false;
        String carrierFreightIssue = null;
        CarrierQuote carrierQuote = null;

        boolean hasShipment = cartonsTotal > 0;
        if (country != null && hasShipment && !automaticDiscountsExcluded(order)) handling = Money.nz(country.handling());

        /* A Deense kar is never billed per pallet: the country tariff and the staffels count pallets
           (the staffels know Euro, Blok and Half only), so its freight is filled in by hand (Vast
           bedrag). A save never leaves a kar on either; should one be found, it gets no amount and
           its freight reads as open (freightPricingIssue), never as karren billed as europallets. */
        boolean kar = order.palletProfile().isKar();
        switch (order.freightPricingStrategy()) {
            case COUNTRY_PALLET -> {
                if (!kar && country != null && palletsForFreight > 0) {
                    BigDecimal byPallet = Money.nz(country.freightPerPallet())
                            .multiply(BigDecimal.valueOf(palletsForFreight));
                    BigDecimal minimum = Money.nz(country.minFreight());
                    freight = byPallet.max(minimum);
                    freightIsMinimum = freight.compareTo(byPallet) > 0;
                }
            }
            case PER_CBM -> freight = Money.money(
                    cbmTotal.multiply(Money.nz(order.freightRatePerCbmEur())));
            case FIXED -> freight = Money.money(order.manualFreightEur());
            case PICKUP -> {
                freight = BigDecimal.ZERO;
                handling = BigDecimal.ZERO;
            }
            case CARRIER -> {
                /* The staffel prices per zone (postcode) and per pallet rung.
                   Whatever cannot be resolved becomes a named validation
                   point, never a silently invented amount. */
                be.enrosed.shipping.domain.Carrier carrier = context.carrier();
                String postcode = context.customer() == null
                        ? null : context.customer().postalCode();
                be.enrosed.shipping.domain.CarrierPricing.PalletKind kind = staffelKind(order.palletProfile());
                if (kind == null) {
                    /* A Deense kar: no staffel prices it (see above); freightPricingIssue names the open freight. */
                } else if (carrier == null) {
                    carrierFreightIssue = "Kies een verzendorganisatie voor de staffelvracht";
                } else if (palletsForFreight <= 0) {
                    carrierFreightIssue = "De staffel rekent per pallet; dit order heeft er geen";
                } else {
                    CarrierQuote quote =
                            be.enrosed.shipping.domain.CarrierPricing.quote(carrier,
                                    order.countryCode(), postcode, palletsForFreight, kind,
                                    weightTotal, order.freightMarkup());
                    if (quote == null) {
                        carrierFreightIssue = carrier.lane(order.countryCode()) == null
                                ? carrier.name() + " heeft geen tarief voor dit land"
                                : "De zending past niet in de staffel van " + carrier.name()
                                        + " - vraag een prijs op en vul die vast in";
                    } else {
                        /* The internal top-up dissolves into the customer's
                           freight amount; our screens show it separately. */
                        if (staffDetail && split == null && order.freight() != FreightState.TE_BEPALEN)
                            carrierQuote = quote;
                        freight = quote.totalEur()
                                .add(Money.nz(order.freightCarrierExtraEur()));
                    }
                }
            }
        }

        /* While the freight is "to be determined", nothing counts yet.
           Inventing an amount and correcting later is worse than an open
           item: the customer counts on the total that was shown. */
        if (order.freight() == FreightState.TE_BEPALEN) {
            freight = BigDecimal.ZERO;
            handling = BigDecimal.ZERO;
            freightIsMinimum = false;
        }
        /* A product that cannot be stacked drops out of the calculated count, and with it out of
           a per-pallet freight: that freight reads as open, never as a silently low or zero amount.
           Hand-built pallets are billed as they stand; an agreed split keeps its own freight. Only
           on a concept that was never sent: a document that left concept keeps the validation it
           was sent or issued with, its freight shown and its transport saves accepted as before.
           Never on a Deense kar, which no per-pallet freight prices: what fits no kar is listed in
           productsWithoutPalletFit and refused at sending (SalesOrderService.validateLogisticsReady). */
        String palletFitIssue = palletised && !kar && manualPallets == 0 && split == null
                && order.status() == QuoteStatus.CONCEPT && order.sentAt() == null
                && order.freight() != FreightState.TE_BEPALEN && !withoutPalletFit.isEmpty()
                && (order.freightPricingStrategy() == FreightPricingStrategy.COUNTRY_PALLET
                    || order.freightPricingStrategy() == FreightPricingStrategy.CARRIER)
                ? palletFitIssue(withoutPalletFit, withoutPalletFitSize)
                : null;
        if (split != null) {
            freight = split.freight(); handling = split.handling();
            freightIsMinimum = false; carrierFreightIssue = null;
        }
        /* A service (SalesVatChoice.SERVICE, a document without product lines) ships nothing: no
           freight, no handling, and no freight left to settle. */
        boolean service = context.vat() != null && context.vat().treatment().isService();
        if (service) {
            freight = BigDecimal.ZERO; handling = BigDecimal.ZERO;
            freightIsMinimum = false; carrierFreightIssue = null; palletFitIssue = null;
        }

        /* The free lines count in the total as they stand: no tier, no order
           discount, no cost against them. The margin keeps reading the
           products alone. Toward the minimum order value a free line counts
           when it adds to the order (a custom line sold on its own, assembly);
           a negative one (a lump-sum discount, a slotfactuur's advance
           deduction) never lowers it, so no document that met the minimum
           stops meeting it. */
        List<PricedOrder.ExtraLine> extraLines = new ArrayList<>();
        BigDecimal extraLinesTotal = BigDecimal.ZERO;
        BigDecimal extraLinesTowardMinimum = BigDecimal.ZERO;
        for (SalesExtraLine extra : order.extraLines()) {
            BigDecimal lineTotal = extra.total();
            extraLines.add(new PricedOrder.ExtraLine(extra.description(), extra.quantity(),
                    Money.unit(Money.nz(extra.unitPriceEur())), lineTotal));
            extraLinesTotal = extraLinesTotal.add(lineTotal);
            if (lineTotal.signum() > 0) extraLinesTowardMinimum = extraLinesTowardMinimum.add(lineTotal);
        }

        BigDecimal shipping = freight.add(handling);
        BigDecimal total = goodsTotal.add(extraLinesTotal).add(shipping);

        /* The VAT rate comes from the regime, not directly from the country:
           for an intra-community supply or export it is zero. */
        BigDecimal vatRate = context.vat() == null
                ? (country == null ? BigDecimal.ZERO : Money.nz(country.vatRatePct()))
                : context.vat().ratePct();
        BigDecimal vat = Money.percentOf(total, vatRate);

        // Internal margin reconciles the same rounded goods and cost amounts shown to the operator.
        BigDecimal margin = Money.money(goodsTotal).subtract(Money.money(costTotal));
        BigDecimal minOrderValue = country == null ? BigDecimal.ZERO : Money.nz(country.minOrderValue());
        if (order.isPartnerDeal() || order.isCreditNote() || context.minimumExempt() || service) minOrderValue = BigDecimal.ZERO;
        if (split != null && split.sourceMeetsMinimum()) minOrderValue = BigDecimal.ZERO;
        BigDecimal minimumBasis = goodsTotal.add(extraLinesTowardMinimum);
        boolean meetsMinimum = minimumBasis.compareTo(minOrderValue) >= 0 || order.isPartnerDeal() || order.isCreditNote()
                || context.minimumExempt() || service;

        PricedOrder.Totals totals = new PricedOrder.Totals(
                pieces, cartonsTotal, palletCounts.strict(), palletCounts.optimised(),
                manualPallets, unassignedCartons,
                spec.baseHeightCm(), spec.maxHeightCm(),
                cbmTotal.setScale(3, RoundingMode.HALF_UP), weightTotal.setScale(1, RoundingMode.HALF_UP),
                Money.money(gross), Money.money(lineDiscountTotal), Money.money(subtotal),
                orderTierPct, Money.money(orderDiscount),
                extraPct, order.extraDiscountLabel(), Money.money(extraDiscount),
                Money.money(goodsTotal),
                Money.money(freight), freightIsMinimum, Money.money(handling), Money.money(shipping),
                Money.money(total), vatRate, Money.money(vat), Money.money(total.add(vat)),
                context.vat() == null ? VatTreatment.BINNENLAND : context.vat().treatment(),
                context.vat() == null ? null : context.vat().treatment().legalMention(),
                context.vat() == null ? null : context.vat().reason(),
                Money.money(costTotal), Money.money(margin),
                Money.money(goodsTotal).signum() > 0
                        ? Money.divide(margin.multiply(Money.HUNDRED), Money.money(goodsTotal)).setScale(2, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO,
                Money.money(margin.subtract(shipping)),
                Money.money(extraLinesTotal),
                context.palletRule(), palletCounts.automatic(), palletCounts.layout(),
                /* What every figure above loaded with: the spill of the chosen floor. 0 for a document
                   without one, and 0 where the document stores a spill that would have cost a pallet
                   (floorFor); the stored pick itself stays order.palletSpillCm and is never written from here. */
                spec.spillCm());

        PricedOrder.Validation validation = new PricedOrder.Validation(
                Money.money(minOrderValue), meetsMinimum,
                meetsMinimum ? BigDecimal.ZERO : Money.money(minOrderValue.subtract(minimumBasis)),
                !lines.isEmpty(), country != null, withoutCost,
                withoutCartonDimensions, withoutPalletFit,
                service ? null : palletFitIssue != null ? palletFitIssue
                        : carrierFreightIssue != null ? carrierFreightIssue : freightPricingIssue(order));

        // Customer-visible line nets remain before the separately printed order discounts.
        // Internal margins include those discounts and allocate residual cents consistently.
        List<BigDecimal> finalNets = allocate(lines, totals.goodsTotal(), PricedOrder.Line::net);
        List<BigDecimal> finalCosts = allocate(lines, totals.costTotal(), PricedOrder.Line::costTotal);
        List<PricedOrder.Line> finalLines = new ArrayList<>(lines.size());
        for (int index = 0; index < lines.size(); index++) {
            finalLines.add(lines.get(index).withFinalMargin(finalCosts.get(index), finalNets.get(index)));
        }
        return new PricedOrder(finalLines, totals, validation, extraLines, service ? null : carrierQuote);
    }

    /**
     * The floor one answer is priced on, and the automatic pallets when choosing it already counted
     * them on it (null: not counted yet).
     */
    private record Floor(PalletSpec pallet, PalletCalculator.OrderPallets counted) {}

    /**
     * A spill never costs a pallet (main's rule of 2026-11-26, on Emre's "Je mag ook standaard
     * maximaal 2cm spill doen": the spill is an allowance, a seller may always load inside the
     * floor). The packer is a search, not an optimum, and a lying omdoos may stand up on a larger
     * floor, so the same load now and then counts one pallet MORE with a spill than without (80
     * omdozen of 56 x 47 x 10,5 cm + 17 of 58 x 58 x 58 cm on a europallet at 260 cm: 3 pallets
     * without spill, 4 with 2 cm). Then the document is priced without its spill.
     *
     * The rule, a choice between two inputs of the counting classes, never a step inside them
     * (PalletCalculator and PalletPacker stay frozen):
     * - Only when the load goes on pallets or karren, the context's pallet carries a spill above 0
     *   and the document has no hand-built pallets. A hand layout was made on a floor and is judged
     *   on it by the ERP: such a document stays on its stored spill. A document without spill (every
     *   one made before the spill existed) never comes here and costs no second count.
     * - Only when the floor without spill takes every product the floor with spill takes. An omdoos
     *   that stands on the pallet or kar only thanks to the spill (58 x 58 x 58 cm across a Deense
     *   kar) would drop out of the count without it: fewer karren then is not the same load.
     * - The automatic pallets are counted by the document's own rule (STRICT / MIXED / PACKED) with
     *   the spill and without it. Fewer WITHOUT: the whole answer is priced on the floor without
     *   spill (per layer, per pallet, layers, heights, strict and optimised, the layout, freight).
     *   The same or more: with the spill.
     * - One pallet cannot become fewer, so a load of at most one pallet is not counted again.
     *
     * Lines are priced once, on the floor returned; the count made here for that floor is handed on,
     * so a document with a spill costs one extra count (PACKED: one more run of the packer), nothing
     * else. Nothing is stored: order.palletSpillCm keeps the seller's pick, totals.palletSpillCm says
     * which floor the figures came from, and the next pricing chooses again.
     */
    private Floor floorFor(SalesOrder order, Map<Long, Product> productsById, Context context) {
        PalletSpec own = context.pallet();
        if (order.loadMode() != LoadMode.PALLETS || own.spillCm().signum() <= 0 || !order.pallets().isEmpty())
            return new Floor(own, null);
        PalletSpec nominal = own.withSpill(null, false);
        boolean exact = exactPieces(order, context.splitPricing() != null);
        List<PalletCalculator.Load> withSpill = new ArrayList<>();
        List<PalletCalculator.Load> without = new ArrayList<>();
        for (SalesOrderLine line : order.lines()) {
            Product product = productsById.get(line.productId());
            if (product == null) continue;
            Carton carton = product.carton() == null ? Carton.empty() : product.carton();
            int cartons = carton.cartonsFor(chargedQuantity(line, product, exact));
            PalletCalculator.Load spilled = loadOn(own, product, carton, cartons);
            PalletCalculator.Load flat = loadOn(nominal, product, carton, cartons);
            if (spilled.fit().cartonsPerPallet() > 0 && flat.fit().cartonsPerPallet() <= 0) return new Floor(own, null);
            withSpill.add(spilled);
            without.add(flat);
        }
        PalletCalculator.OrderPallets counted = pallets.forOrder(withSpill, own, context.palletRule());
        if (counted.automatic() <= 1) return new Floor(own, counted);
        PalletCalculator.OrderPallets flatCount = pallets.forOrder(without, nominal, context.palletRule());
        return flatCount.automatic() < counted.automatic() ? new Floor(nominal, flatCount) : new Floor(own, counted);
    }

    /**
     * One line's omdozen as the stacking sees them on a floor: how they fit it and one layer's
     * height, the size that stands up, also when the carton had to be laid down. The one place a
     * load is built, so the count that chooses the floor and the lines priced on it read the same.
     */
    private PalletCalculator.Load loadOn(PalletSpec pallet, Product product, Carton carton, int cartons) {
        PalletCalculator.Fit fit = pallets.fit(carton, pallet);
        BigDecimal layerHeight = fit.layerHeightCm() != null ? fit.layerHeightCm()
                : carton.dimensions() == null ? null : carton.dimensions().heightCm();
        return new PalletCalculator.Load(product.id(), cartons, fit, layerHeight, carton.weightKg(), carton.dimensions());
    }

    /**
     * Whether a document keeps exact pieces instead of rounding each line up to its step: a partner
     * deal and a container-cost document follow the container, a split part its allocation.
     */
    private static boolean exactPieces(SalesOrder order, boolean allocated) {
        return order.isPartnerDeal() || order.markupMode() == MarkupMode.CONTAINER_COST || allocated;
    }

    private static boolean automaticDiscountsExcluded(SalesOrder order) {
        return order.isPartnerDeal() || order.markupMode() == MarkupMode.CONTAINER_COST;
    }

    private static List<BigDecimal> allocate(List<PricedOrder.Line> lines, BigDecimal total,
            java.util.function.Function<PricedOrder.Line, BigDecimal> value) {
        List<BigDecimal> weights = lines.stream().map(line -> line.unavailable() ? BigDecimal.ZERO
                : Money.nz(value.apply(line)).max(BigDecimal.ZERO)).toList();
        BigDecimal sum = weights.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        if (sum.signum() == 0) {
            weights = lines.stream().map(line -> BigDecimal.valueOf(Math.max(0, line.quantity()))).toList();
            sum = weights.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        }
        List<BigDecimal> shares = new ArrayList<>(lines.size());
        BigDecimal cumulative = BigDecimal.ZERO, previous = BigDecimal.ZERO;
        for (BigDecimal weight : weights) {
            cumulative = cumulative.add(weight);
            BigDecimal target = sum.signum() == 0 ? BigDecimal.ZERO
                    : total.multiply(cumulative).divide(sum, 2, RoundingMode.HALF_UP);
            shares.add(target.subtract(previous)); previous = target;
        }
        return shares;
    }

    private static boolean hasValidOuterCarton(Carton carton) {
        return carton != null && carton.piecesPerCarton() > 0 && hasCartonSize(carton);
    }

    /** All three omdoos sizes, the first thing PalletCalculator.fit asks for. */
    private static boolean hasCartonSize(Carton carton) {
        if (carton == null || carton.dimensions() == null) return false;
        Dimensions size = carton.dimensions();
        return positive(size.lengthCm()) && positive(size.widthCm()) && positive(size.heightCm());
    }

    /**
     * Why a per-pallet freight stays open, by cause: the omdoos sizes to fill in first; once those
     * are there, the products the chosen pallet cannot take within its height and weight.
     */
    private static String palletFitIssue(List<String> withoutFit, List<String> withoutSize) {
        if (!withoutSize.isEmpty())
            return "Pallets niet te berekenen voor " + String.join(", ", withoutSize) + ": vul de omdoosmaten in";
        return String.join(", ", withoutFit) + (withoutFit.size() == 1 ? " past" : " passen")
                + " niet binnen het gekozen palletprofiel, de hoogte of het gewicht:"
                + " kies een ander palletprofiel of een hogere maximale pallethoogte";
    }

    /**
     * Why a Deense kar's freight is open while it is on the country tariff or a staffel: both price per
     * pallet, so the freight of a kar is filled in by hand (Emre, 2026-11-25: "Vracht met de hand").
     */
    static final String KAR_FREIGHT_BY_HAND = "Bij een Deense kar vul je de vracht met de hand in (Vast bedrag)";

    /** Whether this freight basis bills per pallet: the country tariff and the carrier staffels. */
    static boolean perPallet(FreightPricingStrategy strategy) {
        return strategy == FreightPricingStrategy.COUNTRY_PALLET || strategy == FreightPricingStrategy.CARRIER;
    }

    /** The staffel's pallet kind of a profile; none for the Deense kar, which no staffel prices. */
    private static be.enrosed.shipping.domain.CarrierPricing.PalletKind staffelKind(PalletProfile profile) {
        return switch (profile) {
            case EURO_120X80 -> be.enrosed.shipping.domain.CarrierPricing.PalletKind.EUROPALLET;
            case BLOCK_120X100 -> be.enrosed.shipping.domain.CarrierPricing.PalletKind.BLOCKPALLET;
            case HALF_80X60 -> be.enrosed.shipping.domain.CarrierPricing.PalletKind.HALF_PALLET;
            case DEENSE_KAR -> null;
        };
    }

    private static String freightPricingIssue(SalesOrder order) {
        if (order.freight() == FreightState.TE_BEPALEN) return null;
        if (order.loadMode() == LoadMode.LOOSE_CARTONS
                && order.freightPricingStrategy() == FreightPricingStrategy.COUNTRY_PALLET) {
            return "Kies bij losse dozen vracht per CBM of een vast vrachtbedrag";
        }
        if (order.palletProfile().isKar() && perPallet(order.freightPricingStrategy())) return KAR_FREIGHT_BY_HAND;
        if (order.freightPricingStrategy() == FreightPricingStrategy.PER_CBM
                && (order.freightRatePerCbmEur() == null
                    || order.freightRatePerCbmEur().signum() <= 0)) {
            return "De vracht staat op 'tarief per m\u00b3' maar er is geen tarief ingevuld"
                    + " - open Transport & levering en kies hoe de vracht berekend wordt";
        }
        if (order.freightPricingStrategy() == FreightPricingStrategy.FIXED
                && order.manualFreightEur() == null) {
            return "Vul het vaste vrachtbedrag in";
        }
        if (order.freightPricingStrategy() == FreightPricingStrategy.CARRIER
                && order.freightCarrierId() == null) {
            return "Kies een verzendorganisatie voor de staffelvracht";
        }
        return null;
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    private static int usedPalletLayers(PalletCalculator.Fit fit, int cartons) {
        if (cartons <= 0 || fit.perLayer() <= 0 || fit.cartonsPerPallet() <= 0) return 0;
        int onTallestPallet = Math.min(cartons, fit.cartonsPerPallet());
        return (onTallestPallet + fit.perLayer() - 1) / fit.perLayer();
    }

    /** Tallest pallet needed by this line, not always a completely full pallet; {@code layerHeight} as the fit stands it. */
    private static BigDecimal calculatedPalletHeight(BigDecimal layerHeight, PalletSpec pallet, int usedLayers) {
        if (usedLayers <= 0 || !positive(layerHeight)) return BigDecimal.ZERO;
        return pallet.baseHeightCm().add(layerHeight.multiply(BigDecimal.valueOf(usedLayers)));
    }

    /**
     * Price of a line before discount.
     *
     * A manual price on the line wins. Then a fixed catalogue price on the
     * product - deliberately pinned, and it keeps holding under an
     * order-total markup. Otherwise: cost price plus markup, rounded up to the
     * cent; a document that left concept before LEGACY_UNTIL keeps the half-up
     * price it left with.
     *
     * @param leftConcept when the document left concept (LeftConcept.moment); null for a concept
     */
    public BigDecimal unitPriceFor(Product product, SalesOrder order, BigDecimal manualPrice, java.time.Instant leftConcept) {
        if (manualPrice != null && manualPrice.signum() > 0) return manualPrice;
        if (order.markupMode() == MarkupMode.CONTAINER_COST) return Money.unit(Money.nz(product.landedCostEur()));
        if (product.fixedSalesPriceEur() != null && product.fixedSalesPriceEur().signum() > 0) {
            return product.fixedSalesPriceEur();
        }
        BigDecimal cost = Money.nz(product.landedCostEur());
        BigDecimal markup = order.markupMode() == MarkupMode.ORDER
                ? Money.nz(order.orderMarkupPct())
                : Money.nz(product.markupPct());
        if (LeftConcept.beforeTwoDecimals(leftConcept)) return Money.addPercent(cost, markup).setScale(2, RoundingMode.HALF_UP);
        return Product.costPlusMarkup(cost, markup);
    }

    /**
     * Whether this line's price follows the catalogue's cost + markup, so it depends on when its
     * document left concept: no own price, no container cost, no fixed price on the product.
     */
    public static boolean followsCostPlusMarkup(SalesOrderLine line, SalesOrder order, Product product) {
        if (line == null || product == null) return false;
        if (line.unitPriceEur() != null && line.unitPriceEur().signum() > 0) return false;
        if (order.markupMode() == MarkupMode.CONTAINER_COST) return false;
        return product.fixedSalesPriceEur() == null || product.fixedSalesPriceEur().signum() <= 0;
    }

    /** Highest tier whose threshold has been reached. */
    private BigDecimal tierPercentFor(List<DiscountTier> tiers, int quantity) {
        if (tiers == null) return BigDecimal.ZERO;
        return tiers.stream()
                .filter(tier -> quantity >= tier.minQuantity())
                .map(DiscountTier::percent)
                .filter(java.util.Objects::nonNull)
                .max(Comparator.naturalOrder())
                .orElse(BigDecimal.ZERO);
    }

    /** Product-specific line tiers only; null-target rows are inert legacy global rules. */
    private List<DiscountTier> lineTiersForProduct(List<DiscountTier> tiers, Long productId) {
        if (tiers == null || productId == null) return List.of();
        return tiers.stream()
                .filter(Objects::nonNull)
                .filter(tier -> tier.scope() == TierScope.LINE)
                .filter(tier -> Objects.equals(tier.productId(), productId))
                .toList();
    }

    /** Next tier up, for the "this many pieces to go" hint. */
    private DiscountTier nextTier(List<DiscountTier> tiers, int quantity) {
        if (tiers == null) return null;
        return tiers.stream()
                .filter(tier -> tier.minQuantity() > quantity)
                .min(Comparator.comparingInt(DiscountTier::minQuantity))
                .orElse(null);
    }
}
