package be.enrosed.sales.application;

import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.catalog.domain.Product;
import be.enrosed.sales.application.port.out.QuoteDocumentRenderer;
import be.enrosed.sales.application.port.out.QuoteMailer;
import be.enrosed.sales.application.port.out.SalesRepositories;
import be.enrosed.sales.application.port.out.SalesPdfOptions;
import be.enrosed.sales.domain.*;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.BusinessDays;
import be.enrosed.shared.Language;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.audit.ActivityLogService;
import be.enrosed.shared.security.ActorRef;
import be.enrosed.shared.security.CurrentActor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.security.SecureRandom;
import java.time.Instant;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;

/**
 * The quote workflow: sending, being viewed, and receiving change requests
 * from the customer.
 *
 * The most important rule lives in {@link #proposeRevision}: the customer
 * never edits the quote directly. They put down a proposal and we approve,
 * adjust or reject it. A sent document must not change under our hands -
 * otherwise nobody knows which version was signed.
 *
 * The customer enters with a portal token instead of an account. Whoever has
 * the link may view the quote and respond to it; the link only exists in the
 * mail to that address.
 */
@ApplicationScoped
public class QuoteService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final SalesRepositories.Orders orders;
    private final SalesRepositories.Revisions revisions;
    private final SalesOrderService salesOrders;
    private final CustomerService customers;
    private final QuoteDocumentRenderer renderer;
    private final QuoteMailer mailer;
    private final be.enrosed.catalog.application.ProductService products;
    private final SalesRepositories.Events events;

    @ConfigProperty(name = "enrosed.portal.base-url")
    String portalBaseUrl;

    private final be.enrosed.shared.company.CompanyProfileService company;
    private final be.enrosed.push.WebPushNotifier phones;

    /* Field injection deliberately keeps the existing constructor available to small pure unit
       tests. Runtime requests always receive these CDI-owned, server-authoritative collaborators. */
    @Inject
    CurrentActor currentActor;

    @Inject
    ActivityLogService activityLog;

    @Inject
    Event<SalesActivityPushNotifier.Ready> salesPushReady;

    @Inject
    jakarta.enterprise.inject.Instance<IncomingPaymentService> incomingPayments;
    @Inject
    jakarta.enterprise.inject.Instance<PartnerAdvanceQuotes> advanceQuotes;
    /** Website orders of logged-in customers; absent in pure unit tests, where every document is a plain quote. */
    @Inject
    jakarta.enterprise.inject.Instance<WebOrders> webOrders;
    @Inject
    jakarta.enterprise.inject.Instance<WebOrderDeliveries> deliveries;
    @Inject
    jakarta.enterprise.inject.Instance<WebOrderRecipients> recipients;
    /** The family names the pakbon's second design prints as each product's title. */
    @Inject
    jakarta.enterprise.inject.Instance<be.enrosed.catalog.application.port.out.CatalogFamilyReader> families;
    /** The laadindeling the pakbon prints first; absent in pure unit tests. */
    @Inject
    jakarta.enterprise.inject.Instance<SalesLoadRecords> loadRecords;

    public QuoteService(SalesRepositories.Orders orders, SalesRepositories.Revisions revisions,
                        SalesOrderService salesOrders, CustomerService customers,
                        QuoteDocumentRenderer renderer, QuoteMailer mailer,
                        be.enrosed.catalog.application.ProductService products,
                        SalesRepositories.Events events,
                        be.enrosed.shared.company.CompanyProfileService company,
                        be.enrosed.push.WebPushNotifier phones) {
        this.company = company;
        this.phones = phones;
        this.orders = orders;
        this.revisions = revisions;
        this.salesOrders = salesOrders;
        this.customers = customers;
        this.renderer = renderer;
        this.mailer = mailer;
        this.products = products;
        this.events = events;
    }

    /** {@code belowMinimumAccepted}: staff answered "Toch versturen" to a concept under the minimum order. */
    private SalesOrder sendInvoiceByMail(SalesOrder order, String personalMessage, boolean belowMinimumAccepted) {
        salesOrders.lockDocumentForMutation(order.id());
        order = salesOrders.get(order.id());
        salesOrders.validateInvoiceDispatch(order, belowMinimumAccepted);
        Customer customer = customers.get(order.customerId());
        if (customer.email() == null || customer.email().isBlank()) {
            throw new BusinessRuleException(
                    "Klant " + customer.company() + " heeft geen e-mailadres");
        }

        /* A concept takes its number before the PDF is drawn: the mailed document carries it. */
        if (order.status() == QuoteStatus.CONCEPT) order = salesOrders.numberOnLeave(order);
        PricedOrder priced = salesOrders.price(order);
        QuoteDocumentRenderer.Document document = renderer.render(order, priced, customer, null);

        mailer.sendInvoice(order, customer, document, personalMessage, order.isCreditNote()
                ? creditNoteSentence(order, priced, customer) : invoicePaymentSentence(order, priced, customer),
                mailSummary(order, priced));
        /* SalesOrderService owns the single SENT audit + after-commit push for both
           this mail flow and the dashboard's manual 'mark sent' action. */
        return salesOrders.markInvoiceSent(order.id(), belowMinimumAccepted);
    }

    /** How the credit note stands: offset against which invoices, refunded, still open or fully settled. */
    public String creditNoteSentence(SalesOrder order, PricedOrder priced, Customer customer) {
        var text = be.enrosed.shared.DocumentText.of(customer == null ? be.enrosed.shared.Language.NL : customer.language());
        SalesPaymentSummary summary = incomingPayments != null && incomingPayments.isResolvable()
                ? incomingPayments.get().summary(order, priced) : null;
        List<String> sentences = new java.util.ArrayList<>();
        BigDecimal refunded = BigDecimal.ZERO;
        if (summary != null) {
            for (SalesPayment row : summary.payments()) {
                if (row.amountEur().signum() >= 0) continue;
                if (row.isOffset()) {
                    String number = orders.findById(row.offsetOrderId()).map(SalesOrder::number).orElse("-");
                    sentences.add(text.get("creditNoteOffset").formatted(number,
                            be.enrosed.shared.DocumentFormat.eur(row.amountEur().negate())));
                } else refunded = refunded.add(row.amountEur().negate());
            }
        }
        if (refunded.signum() > 0) sentences.add(text.get("creditNoteRefunded").formatted(be.enrosed.shared.DocumentFormat.eur(refunded)));
        BigDecimal open = summary == null ? priced.totals().totalInclVat() : summary.creditEur();
        sentences.add(open.signum() > 0 ? text.get("creditNoteOpen").formatted(be.enrosed.shared.DocumentFormat.eur(open))
                : text.get("creditNoteSettled"));
        return String.join(" ", sentences);
    }

    String invoicePaymentSentence(SalesOrder order, PricedOrder priced, Customer customer) {
        var text = be.enrosed.shared.DocumentText.of(customer.language());
        SalesPaymentSummary summary = incomingPayments != null && incomingPayments.isResolvable()
                ? incomingPayments.get().summary(order, priced) : null;
        BigDecimal claim = summary == null ? priced.totals().totalInclVat() : summary.remainingEur();
        BigDecimal credit = summary == null ? claim.negate().max(BigDecimal.ZERO) : summary.creditEur();
        if (credit.signum() > 0)
            return text.get("paymentCredit").formatted(be.enrosed.shared.DocumentFormat.eur(credit));
        if (claim.signum() <= 0) {
            String settled = text.get("paymentSettled");
            return summary != null && summary.overpaidEur().signum() > 0
                    ? settled + " " + text.get("paymentOverpaid").formatted(be.enrosed.shared.DocumentFormat.eur(summary.overpaidEur()))
                    : settled;
        }
        String iban = company.get().iban() == null || company.get().iban().isBlank() ? "-" : company.get().iban();
        String reference = order.paymentReference();
        if (order.structuredReference() != null) {
            String amount = be.enrosed.shared.DocumentFormat.eur(claim);
            boolean byPlan = order.paymentPlan() == SalesPaymentPlan.THIRD_TWO_THIRDS_PRODUCTION;
            String instruction = "-".equals(iban) ? text.get("reminderOpenFull").formatted(amount)
                    : byPlan ? text.get("paymentToAccountByPlan").formatted(amount, iban)
                    : text.get("paymentToAccount").formatted(amount,
                            be.enrosed.shared.DocumentText.date(order.invoiceDueDate(), customer.language()), iban);
            if (byPlan) instruction += " " + text.get("paymentPlanProduction") + ".";
            return instruction + " " + text.get("useStructuredReference").formatted(reference);
        }
        if (order.paymentPlan() == SalesPaymentPlan.THIRD_TWO_THIRDS_PRODUCTION)
            return text.get("paymentInstructionByPlan").formatted(be.enrosed.shared.DocumentFormat.eur(claim), iban, reference)
                    + " " + text.get("paymentPlanProduction");
        String sentence = text.get("paymentInstruction").formatted(be.enrosed.shared.DocumentFormat.eur(claim),
                be.enrosed.shared.DocumentText.date(order.invoiceDueDate(), customer.language()), iban, reference);
        return sentence;
    }

    /**
     * The packing slip: the laadindeling when one was saved, else the pallets as laid out by hand, else
     * the automatic pallets; simply the lines for loose cartons or a document without goods - pallets are
     * never a requirement, the paper adapts to how far the planning got. Every pallet head reads "Pallet n
     * van N" in the slip's language ({@link #slipUnits}, {@link #numbered}).
     */
    public QuoteDocumentRenderer.Document packingSlip(long orderId) {
        return packingSlip(orderId, SalesPdfOptions.forPackingSlip(false, false));
    }

    /** Warehouse export with opt-in, price-free product master data. */
    public QuoteDocumentRenderer.Document packingSlip(long orderId,
                                                       SalesPdfOptions requestedOptions) {
        return packingSlip(orderId, requestedOptions, null);
    }

    /** The same in a chosen language (2026-12-11); null keeps the customer's language. */
    public QuoteDocumentRenderer.Document packingSlip(long orderId,
                                                       SalesPdfOptions requestedOptions,
                                                       be.enrosed.shared.Language requestedLanguage) {
        return packingSlip(orderId, requestedOptions, requestedLanguage, null);
    }

    QuoteDocumentRenderer.Document packingSlip(long orderId, SalesPdfOptions requestedOptions,
                                                be.enrosed.shared.Language requestedLanguage, PalletScans.View picked) {
        SalesPdfOptions options = requestedOptions == null
                ? SalesPdfOptions.forPackingSlip(false, false) : requestedOptions;
        SalesOrder order = salesOrders.get(orderId);
        if (order.isCreditNote()) throw new BusinessRuleException("Een creditnota heeft geen pakbon");
        Customer customer = order.customerId() == null ? null : customers.get(order.customerId());
        /* The slip leaves in the language chosen in the ERP, else in the customer's. */
        be.enrosed.shared.Language language = requestedLanguage != null ? requestedLanguage
                : customer == null ? be.enrosed.shared.Language.NL : customer.language();
        /* The second design prints the product apart from its colour and size, under the name the
           catalogue and the website give it: its family name in the slip's language. A variant's own
           translated name is often only its colour ("Red", "Rouge"), now and then another variant's. */
        java.util.Map<Long, String> titles = options.packingSlipV2()
                ? familyTitles(order, language) : java.util.Map.of();

        java.util.Map<Long, Integer> assigned = new java.util.HashMap<>();
        Set<Long> unavailable = order.lines().stream().filter(SalesOrderLine::isUnavailable).map(SalesOrderLine::productId).collect(java.util.stream.Collectors.toSet());
        /* The pieces still to pick per product: what each line is charged, so the slip and the
           invoice agree (rounded to the line's step, or the exact pieces of a document that keeps
           them). A carton never holds more than that, so the last carton of a line sold per piece
           or per display may be part-filled. */
        boolean exact = salesOrders.keepsExactQuantities(order);
        java.util.List<Integer> charged = new java.util.ArrayList<>(order.lines().size());
        java.util.Map<Long, Integer> unpicked = new java.util.HashMap<>();
        for (var line : order.lines()) {
            int pieces = line.isUnavailable() ? 0
                    : SalesPricingCalculator.chargedQuantity(line, products.get(line.productId()), exact);
            charged.add(pieces);
            if (!line.isUnavailable()) unpicked.merge(line.productId(), pieces, Integer::sum);
        }
        java.util.List<QuoteDocumentRenderer.PackingPallet> pallets = new java.util.ArrayList<>();
        /* On a Deense kar every unit is a kar: "Kar n" where a pallet order prints "Pallet n" (an own
           name stays), and the kar's name in the slip's language as its type, whatever type is stored
           (a unit switched from a pallet may still carry "Europallet"). A pallet order prints as before. */
        boolean kar = order.onKar();
        java.util.Map<String, String> text = be.enrosed.shared.DocumentText.of(language);
        String karType = kar ? text.get("karType") : null;
        /* "Zonder pallets": nothing is on a pallet, so every product comes once, in the one list below. */
        java.util.List<SlipUnit> units = picked != null ? scannedUnits(picked)
                : options.packingSlipPlain() ? java.util.List.of() : slipUnits(order, null);
        for (int i = 0; i < units.size(); i++) {
            SlipUnit unit = units.get(i);
            java.util.List<QuoteDocumentRenderer.PackingItem> items = new java.util.ArrayList<>();
            int unitCartons = 0;
            int unitPieces = 0;
            Set<String> unitUnits = new HashSet<>();
            be.enrosed.catalog.domain.Packaging unitPackaging = null;
            for (OrderPallet.Item item : unit.items()) {
                if (picked == null && unavailable.contains(item.productId())) continue;
                var product = products.get(item.productId());
                int per = product.carton() == null ? 1
                        : Math.max(1, product.carton().piecesPerCarton());
                int wanted = item.cartons() * per;
                if (picked != null) {
                    var line = picked.units().get(i).lines().stream().filter(l -> l.productId() == item.productId()).findFirst().orElseThrow();
                    wanted = (line.scanned() - line.partials().size()) * line.perCarton()
                            + line.partials().stream().mapToInt(Integer::intValue).sum();
                }
                int pieces = pick(unpicked, item.productId(), wanted);
                if (picked != null && wanted != pieces) throw new BusinessRuleException("De order is gewijzigd. Controleer de telling opnieuw.");
                items.add(packingItem(product, item.cartons(), pieces, options, language, titles));
                assigned.merge(item.productId(), item.cartons(), Integer::sum);
                unitCartons += item.cartons();
                unitPieces += pieces;
                unitUnits.add(Objects.toString(SalesUnitText.comparisonKey(product.packaging()), "?"));
                unitPackaging = product.packaging();
            }
            String label = unit.label() == null || unit.label().isBlank()
                    ? (kar ? "Kar " : "Pallet ") + (i + 1) : kar ? asKarLabel(unit.label()) : unit.label();
            String unitQuantity = unitUnits.size() == 1 && !unitUnits.contains("?")
                    ? SalesUnitText.quantity(unitPackaging, unitPieces, language) : null;
            if (!items.isEmpty()) pallets.add(new QuoteDocumentRenderer.PackingPallet(
                    label, kar ? karType : unit.type(), unit.heightCm(), items, null, null, null,
                    unitCartons, unitPieces, unitQuantity));
        }
        pallets = numbered(pallets, text);
        if (picked != null && unpicked.values().stream().anyMatch(left -> left > 0)) {
            throw new BusinessRuleException("De telling is niet meer volledig. Open de scanner opnieuw.");
        }

        /* Lines not (fully) on a pallet: the loose rest. Without any manual
           pallets this simply lists the whole order. */
        java.util.List<QuoteDocumentRenderer.PackingItem> loose = new java.util.ArrayList<>();
        int totalCartons = 0;
        int totalPieces = 0;
        /* A total only adds up while every line counts the same thing: 40 bowls
           and 3 displays are not "43" of anything. */
        Set<String> countedUnits = new HashSet<>();
        be.enrosed.catalog.domain.Packaging countedPackaging = null;
        for (int index = 0; index < order.lines().size(); index++) {
            var line = order.lines().get(index);
            if (line.isUnavailable()) continue;
            var product = products.get(line.productId());
            int per = product.carton() == null ? 1
                    : Math.max(1, product.carton().piecesPerCarton());
            int pieces = charged.get(index);
            int cartons = (product.carton() == null ? be.enrosed.catalog.domain.Carton.empty() : product.carton())
                    .cartonsFor(pieces);
            totalCartons += cartons;
            /* What is picked is what the line is charged: full cartons for a carton step, part of
               one for 3 stolpen out of 12; the footer adds up the rows. */
            totalPieces += pieces;
            countedUnits.add(Objects.toString(SalesUnitText.comparisonKey(product.packaging()), "?"));
            countedPackaging = product.packaging();
            int left = cartons - assigned.getOrDefault(line.productId(), 0);
            if (left > 0) {
                loose.add(packingItem(product, left, pick(unpicked, line.productId(), left * per), options, language,
                        titles));
            }
        }
        String totalQuantity = countedUnits.isEmpty()
                ? SalesUnitText.quantity(null, 0, language)
                : countedUnits.size() == 1 && !countedUnits.contains("?")
                        ? SalesUnitText.quantity(countedPackaging, totalPieces, language) : null;

        /* A website order ships to the address and contact the customer typed for it, not to the record's. */
        var delivery = customer == null || deliveries == null || !deliveries.isResolvable() ? null
                : deliveries.get().forDocument(order)
                        .filter(row -> WebOrderDeliveries.DELIVERY.equals(row.fulfillment())).orElse(null);
        if (delivery != null) customer = customer.withDelivery(delivery.contactName(), delivery.address(),
                delivery.postalCode(), delivery.city(), order.countryCode());

        /* A concept invoice has no number yet: its slip reads "Concept" in the slip's language. */
        SalesOrder shown = order.awaitsNumber()
                ? order.withNumber(be.enrosed.shared.DocumentText.of(language).get("draft")) : order;
        return renderer.packingSlip(new QuoteDocumentRenderer.PackingSlip(
                shown, customer, pallets, loose, totalCartons, totalPieces,
                order.loadMode() == LoadMode.LOOSE_CARTONS, totalQuantity, language), options);
    }

    /** One pallet or kar the pakbon prints, whatever it comes from. */
    record SlipUnit(String label, String type, Integer heightCm, java.util.List<OrderPallet.Item> items) {}

    /** A separate export from the scanner. No height is implied by a free stack. Keep empty positions during
     * calculation, then exclude them from the printed pages without renaming the physical pallets. */
    private List<SlipUnit> scannedUnits(PalletScans.View picked) {
        List<SlipUnit> result = new ArrayList<>();
        boolean gaps = picked.units().stream().anyMatch(u -> u.lines().isEmpty());
        for (var unit : picked.units()) {
            String label = unit.label();
            if (gaps && OrderPallet.AUTOMATIC_LABEL.matcher(label).matches()) label += " (scan)";
            var items = unit.lines().stream().filter(line -> line.scanned() > 0)
                    .map(line -> new OrderPallet.Item(line.productId(), line.scanned())).toList();
            result.add(new SlipUnit(label, unit.type(), null, items));
        }
        return result;
    }

    /**
     * Where the pakbon's pallets come from, the first that applies (2026-12-10, laadindeling round):
     * loose cartons travel on no pallet; a saved laadindeling (what was really loaded); the order's hand
     * pallets; else the server's automatic pallets, the same list the planner shows as Automatisch and the
     * freight and the PDF count. A document without goods to pack (an advance invoice) has no automatic
     * pallets, so its slip stays as it was.
     *
     * <p>A laadindeling is printed only while it carries exactly the omdozen per product the order's own
     * pallets carry (2026-12-10, ENR-2026-0043: saved on 5 pallets, the order then grew to 6 and the pakbon
     * left 22 omdozen out). One that no longer does is kept, but the pakbon prints the order's pallets.</p>
     */
    java.util.List<SlipUnit> slipUnits(SalesOrder order, Map<Long, Product> loaded) {
        if (order.loadMode() != LoadMode.PALLETS) return java.util.List.of();
        java.util.List<SlipUnit> planned = plannedUnits(order, loaded);
        var record = loadRecords == null || !loadRecords.isResolvable() || order.id() == null
                ? java.util.Optional.<SalesLoadRecords.View>empty() : loadRecords.get().find(order.id());
        if (record.isPresent() && !record.get().units().isEmpty()
                && recordFits(record.get(), planned, !salesOrders.layoutFixed(order))) {
            /* The record was checked against the lines when it was saved; a product taken off the order since
               then is no longer printed (what the order still charges is, through pick). */
            Set<Long> onOrder = new HashSet<>();
            order.lines().forEach(line -> { if (line.productId() != null) onOrder.add(line.productId()); });
            java.util.List<SlipUnit> units = new java.util.ArrayList<>();
            for (var unit : record.get().units()) {
                java.util.List<OrderPallet.Item> items = new java.util.ArrayList<>();
                for (var item : unit.items())
                    if (onOrder.contains(item.productId())) items.add(new OrderPallet.Item(item.productId(), item.cartons()));
                String type = unit.type() == null || unit.type().isBlank() ? palletWord(order.palletProfileOrNull()) : unit.type();
                units.add(new SlipUnit(unit.label(), type, unit.heightCm(), items));
            }
            return units;
        }
        return planned;
    }

    /**
     * The laadindeling carries the same omdozen per product as the order's own pallets. On a concept, still being
     * planned, it must also stand pallet by pallet as the order's own pallets do (2026-12-11: 3D Bewaren on a concept
     * makes its pallets the order's hand layout; a layout changed after it, or Automatisch again, wins). Not on a
     * concept whose pallets are fixed, such as one part of a split order: there Bewaren cannot change them. Where the
     * order has no pallets to compare with (nothing priced right now), the laadindeling stands, as before.
     */
    private static boolean recordFits(SalesLoadRecords.View record, java.util.List<SlipUnit> planned, boolean planning) {
        if (planned.isEmpty()) return true;
        if (planning) {
            var units = record.units().stream().filter(unit -> unit.items().stream().anyMatch(item -> item.cartons() > 0)).toList();
            var own = planned.stream().filter(unit -> unit.items().stream().anyMatch(item -> item.cartons() > 0)).toList();
            if (units.size() != own.size()) return false;
            for (int i = 0; i < units.size(); i++) {
                if (!recordCartons(units.get(i).items()).equals(plannedCartons(own.get(i).items()))) return false;
            }
            return true;
        }
        java.util.Map<Long, Integer> kept = new java.util.HashMap<>();
        for (var unit : record.units()) recordCartons(unit.items()).forEach((id, n) -> kept.merge(id, n, Integer::sum));
        java.util.Map<Long, Integer> wanted = new java.util.HashMap<>();
        for (var unit : planned) plannedCartons(unit.items()).forEach((id, n) -> wanted.merge(id, n, Integer::sum));
        return kept.equals(wanted);
    }

    private static java.util.Map<Long, Integer> recordCartons(java.util.List<SalesLoadRecords.Item> items) {
        java.util.Map<Long, Integer> cartons = new java.util.HashMap<>();
        for (var item : items) if (item.cartons() > 0) cartons.merge(item.productId(), item.cartons(), Integer::sum);
        return cartons;
    }

    private static java.util.Map<Long, Integer> plannedCartons(java.util.List<OrderPallet.Item> items) {
        java.util.Map<Long, Integer> cartons = new java.util.HashMap<>();
        for (var item : items) if (item.cartons() > 0) cartons.merge(item.productId(), item.cartons(), Integer::sum);
        return cartons;
    }

    /** The order's own pallets for the pakbon: its hand pallets, else the server's automatic ones. */
    private java.util.List<SlipUnit> plannedUnits(SalesOrder order, Map<Long, Product> loaded) {
        if (!order.pallets().isEmpty()) {
            return order.pallets().stream()
                    .map(pallet -> new SlipUnit(pallet.label(), pallet.type(), pallet.heightCm(), pallet.items()))
                    .toList();
        }
        if (order.isClaimDocument() && !order.isCreditNote() && order.isPartnerAdvance()) return java.util.List.of();
        boolean goods = order.lines().stream().anyMatch(line -> line.productId() != null && !line.isUnavailable());
        if (!goods) return java.util.List.of();
        String word = order.onKar() ? "Kar " : "Pallet ";
        String type = palletWord(order.palletProfileOrNull());
        java.util.List<PricedOrder.AutoPallet> automatic;
        try {
            automatic = loaded == null ? salesOrders.price(order).totals().autoPallets() : salesOrders.scanPallets(order, loaded);
        } catch (RuntimeException unpriceable) {
            /* A document that cannot be priced right now still gets its pakbon, as before: plain lines. */
            automatic = java.util.List.of();
        }
        java.util.List<SlipUnit> units = new java.util.ArrayList<>();
        for (var pallet : automatic) {
            java.util.List<OrderPallet.Item> items = pallet.items().stream()
                    .map(item -> new OrderPallet.Item(item.productId(), item.cartons())).toList();
            Integer height = pallet.heightCm() == null || pallet.heightCm().signum() <= 0 ? null
                    : pallet.heightCm().setScale(0, java.math.RoundingMode.CEILING).intValueExact();
            units.add(new SlipUnit(word + (units.size() + 1), type, height, items));
        }
        return units;
    }

    /** The type word a hand pallet gets on this profile (the ERP's palletTypeLabel); the kar's is set apart. */
    private static String palletWord(PalletProfile profile) {
        if (profile == null) return "Europallet";
        return switch (profile) {
            case EURO_120X80 -> "Europallet";
            case BLOCK_120X100 -> "Blokpallet 120×100";
            case HALF_80X60 -> "Halve pallet 80×60";
            case DEENSE_KAR -> OrderPallet.KAR_TYPE;
        };
    }

    /**
     * Gives every printed unit its head in the slip's language, n of the units printed: "Pallet 2 van 4"
     * ("Kar 2 van 4") for an automatic name, the own name with "· 2 van 4" otherwise.
     */
    private static java.util.List<QuoteDocumentRenderer.PackingPallet> numbered(
            java.util.List<QuoteDocumentRenderer.PackingPallet> pallets, java.util.Map<String, String> text) {
        int count = pallets.size();
        java.util.List<QuoteDocumentRenderer.PackingPallet> numbered = new java.util.ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            var pallet = pallets.get(i);
            String n = Integer.toString(i + 1);
            String total = Integer.toString(count);
            String position = text.get("unitPosition").formatted(n, total);
            String label = pallet.label() == null ? "" : pallet.label().strip();
            var automatic = OrderPallet.AUTOMATIC_LABEL.matcher(label);
            String heading;
            String ownName = null;
            if (automatic.matches()) {
                heading = text.get("Kar".equals(automatic.group(1)) ? "karOf" : "palletOf").formatted(n, total);
            } else {
                ownName = label;
                heading = label + " · " + position;
            }
            numbered.add(new QuoteDocumentRenderer.PackingPallet(pallet.label(), pallet.type(), pallet.heightCm(),
                    pallet.items(), heading, ownName, position, pallet.cartons(), pallet.pieces(), pallet.quantityText()));
        }
        return numbered;
    }

    /** On a Deense kar a unit still called "Pallet n" (the ERP's automatic name) prints as "Kar n"; an own name stays. */
    static String asKarLabel(String label) {
        var automatic = OrderPallet.AUTOMATIC_LABEL.matcher(label.strip());
        return automatic.matches() && "Pallet".equals(automatic.group(1)) ? "Kar " + automatic.group(2) : label;
    }

    /** The family name of each product on the order, in the slip's language with the catalogue's fallback. */
    private java.util.Map<Long, String> familyTitles(SalesOrder order, be.enrosed.shared.Language language) {
        if (families == null || !families.isResolvable()) return java.util.Map.of();
        Set<Long> productIds = new HashSet<>();
        order.lines().forEach(line -> productIds.add(line.productId()));
        order.pallets().forEach(pallet -> pallet.items().forEach(item -> productIds.add(item.productId())));
        Set<Long> familyIds = new HashSet<>();
        for (Long productId : productIds) {
            if (productId == null) continue;
            Long familyId = products.get(productId).familyId();
            if (familyId != null) familyIds.add(familyId);
        }
        java.util.Map<Long, String> titles = new java.util.HashMap<>();
        for (var family : families.get().findByIds(familyIds)) {
            String name = family.nameIn(language);
            if (family.id() != null && name != null && !name.isBlank()) titles.put(family.id(), name.strip());
        }
        return titles;
    }

    /** Takes up to {@code wanted} pieces of a product from what is still to pick. */
    private static int pick(java.util.Map<Long, Integer> unpicked, Long productId, int wanted) {
        int left = unpicked.getOrDefault(productId, 0);
        int taken = Math.max(0, Math.min(wanted, left));
        unpicked.put(productId, left - taken);
        return taken;
    }

    private static QuoteDocumentRenderer.PackingItem packingItem(
            Product product, int cartons, int pieces, SalesPdfOptions options,
            be.enrosed.shared.Language language, java.util.Map<Long, String> titles) {
        String title = product.familyId() == null ? null : titles.get(product.familyId());
        String name = firstNonBlank(title, firstNonBlank(product.nameIn(language), product.name()));
        String colour = firstNonBlank(product.colourIn(language), null);
        boolean includeCarton = options.showOuterCarton() && product.carton() != null;
        /* v2 leaves out a carton content nobody measured: one piece without any other carton fact is
           the column's default, not a fact ("1 stuk per doos" would send the picker the wrong way). */
        boolean contentKnown = includeCarton && (!options.packingSlipV2()
                || be.enrosed.catalog.domain.OrderSteps.knownPiecesPerCarton(product.carton()) > 0);
        String productBarcode = options.showBarcode()
                ? firstNonBlank(product.canonicalBarcode(),
                        firstNonBlank(product.packaging().barcode(),
                                product.barcodes() == null ? null : product.barcodes().inner()))
                : null;
        String outerBarcode = includeCarton && options.showBarcode()
                && product.barcodes() != null ? product.barcodes().outer() : null;
        return new QuoteDocumentRenderer.PackingItem(
                product.describe(), cartons, pieces,
                includeCarton ? printableDimensions(product.carton().dimensions()) : null,
                contentKnown ? Math.max(1, product.carton().piecesPerCarton()) : null,
                productBarcode, outerBarcode,
                includeCarton ? be.enrosed.shared.DocumentFormat.cbm(product.carton().cbm()) : null,
                includeCarton ? be.enrosed.shared.DocumentFormat.kg(product.carton().weightKg()) : null,
                SalesUnitText.quantity(product.packaging(), pieces, language),
                contentKnown ? SalesUnitText.cartonContents(product.packaging(),
                        product.carton().piecesPerCarton(), language) : null,
                name, colour, printableDimensions(product.dimensions()), firstNonBlank(product.variantSize(), null),
                title == null && name != null && colour != null && name.equalsIgnoreCase(colour),
                product.id());
    }

    private static String printableDimensions(Dimensions dimensions) {
        if (dimensions == null || dimensions.isBlank()) return null;
        String label = dimensions.label();
        int separator = label.indexOf(':');
        return separator < 0 ? label : label.substring(separator + 1).strip();
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) return first.strip();
        return second == null || second.isBlank() ? null : second.strip();
    }

    /* ============================================================= sending */

    /**
     * Sends the quote to the customer: builds the PDF, adds a portal link
     * and mails the whole thing.
     */
    @Transactional
    public SalesOrder send(long orderId, String personalMessage) {
        return send(orderId, personalMessage, false);
    }

    /**
     * The same; {@code belowMinimumAccepted} allows this send below the minimum after staff confirmation.
     */
    @Transactional
    public SalesOrder send(long orderId, String personalMessage, boolean belowMinimumAccepted) {
        return send(orderId, personalMessage, belowMinimumAccepted, null);
    }

    /**
     * The same, with staff's extra words for a quote ("Versturen met AI": written with Claude from the ticked facts,
     * edited by hand): printed as paragraphs after the mail's opening sentence, which stays. Null or blank sends the
     * quote mail exactly as before; an invoice or credit note takes none.
     */
    @Transactional
    public SalesOrder send(long orderId, String personalMessage, boolean belowMinimumAccepted, String extraMessage) {
        return send(orderId, personalMessage, belowMinimumAccepted, extraMessage, null);
    }

    /** The language selected on the AI sheet belongs to this quote email. The PDF keeps the customer's language. */
    @Transactional
    public SalesOrder send(long orderId, String personalMessage, boolean belowMinimumAccepted, String extraMessage,
                           Language mailLanguage) {
        String extra = extraMessage == null || extraMessage.isBlank() ? null : extraMessage.strip();
        requireMessageLength(extra);
        SalesOrder order = salesOrders.get(orderId);
        /* Same door, different letter: an invoice or credit note mails the PDF
           with its payment line and skips the portal entirely. */
        if (order.isClaimDocument()) {
            if (extra != null) throw new BusinessRuleException("Een extra bericht met AI kan alleen bij een offerte");
            return sendInvoiceByMail(order, personalMessage, belowMinimumAccepted);
        }
        /* Under the document lock, so the PDF that is mailed is the version that is saved. */
        salesOrders.lockDocumentForMutation(orderId);
        order = salesOrders.get(orderId);
        SalesLifecycle.requireSendable(order);
        salesOrders.validateForSend(order);

        if (order.lines().isEmpty()) {
            throw new BusinessRuleException("Een offerte zonder regels kan niet verstuurd worden");
        }
        if (order.customerId() == null) {
            throw new BusinessRuleException("Koppel eerst een klant aan de offerte");
        }
        Customer customer = customers.get(order.customerId());
        if (customer.email() == null || customer.email().isBlank()) {
            throw new BusinessRuleException(
                    "Klant " + customer.company() + " heeft geen e-mailadres");
        }

        PricedOrder priced = salesOrders.price(order);
        boolean belowMinimum = !priced.validation().meetsMinimum();
        if (belowMinimum && !belowMinimumAccepted) {
            throw MinimumOrderNotMetException.forQuote(priced.validation());
        }

        /* The token survives a second sending: the customer already has the link.
           A token on a document that never went out was handed to nobody by a
           sending (an older cancellation mail left such tokens behind), so the
           first sending always makes its own. */
        String token = order.sentAt() == null || order.portalToken() == null || order.portalToken().isBlank()
                ? newToken() : order.portalToken();
        String portalUrl = portalUrl(token);

        QuoteDocumentRenderer.Document document = renderer.render(order, priced, customer, portalUrl);
        Customer mailCustomer = customer.withMailLanguage(mailLanguage);
        MailParts parts = mailParts(order, priced, mailCustomer);
        List<QuoteMailer.DeliveryLine> deliveryLines = parts.deliveryLines();
        DeliveryTermsState terms = parts.terms();
        FreightState freightState = parts.freight();

        if (extra == null) {
            mailer.sendQuote(order, mailCustomer, portalUrl, document, personalMessage, deliveryLines, parts.notice(),
                    mailSummary(order, priced));
        } else {
            mailer.sendQuote(order, mailCustomer, portalUrl, document, personalMessage, deliveryLines, parts.notice(),
                    mailSummary(order, priced), extra);
        }
        /* The customer of a website order approves these figures and no others. */
        if (webOrders != null && webOrders.isResolvable()) webOrders.get().recordSent(orderId, WebOrderTerms.of(priced));

        ActorRef actor = staffActor();
        WebOrderRecipients.Recipient recipient = recipient(order, customer);
        record(order, QuoteEvent.Type.VERSTUURD, false, actor.displayName(),
                (order.sentAt() == null ? "Offerte verstuurd" : "Offerte opnieuw verstuurd")
                        + (belowMinimum ? " · onder de minimumorder, € " + priced.validation().shortfall() + " tekort" : ""),
                "Naar " + recipient.to() + (recipient.cc() == null ? "" : ", kopie aan " + recipient.cc())
                        + (extra == null ? "" : " · met extra bericht (AI)"));
        if (terms == DeliveryTermsState.AANGEVULD) {
            record(order, QuoteEvent.Type.LEVERTERMIJN_INGEVULD, false, null,
                    "Levertermijn ingevuld", null);
        }
        if (freightState == FreightState.AANGEVULD) {
            record(order, QuoteEvent.Type.VRACHT_INGEVULD, false, null, "Vracht ingevuld", null);
        }

        SalesOrder sent = orders.save(withStatus(order, QuoteStatus.VERZONDEN,
                token, Instant.now(), order.viewedAt(), order.viewCount(),
                null, null, order.customerMessage(), terms, freightState));
        recordActivity("SENT", order,
                order.sentAt() == null ? "Offerte verstuurd" : "Offerte opnieuw verstuurd");
        notifyAfterCommit(SalesActivityPushNotifier.Ready.staffQuoteSent(
                order.id(), order.number(), actor));
        return sent;
    }

    /** What the quote mail says about delivery and freight, and the states a sending leaves them in. */
    private record MailParts(List<QuoteMailer.DeliveryLine> deliveryLines, DeliveryTermsState terms, FreightState freight,
                             QuoteMailer.Notice notice) {}

    private MailParts mailParts(SalesOrder order, PricedOrder priced, Customer customer) {
        /* The delivery terms travel along in the mail. When every line has a
           date or a week, that is the answer a customer who asked for a change
           has been waiting for - they should not have to discover it in the
           PDF. */
        List<QuoteMailer.DeliveryLine> deliveryLines = priced.lines().stream()
                .map(line -> new QuoteMailer.DeliveryLine(
                        line.description(),
                        line.unavailable() ? null : deliveryTermOf(line, customer.language()),
                        line.unavailable() || line.inStock() || (line.deliveryWeek() != null && !line.deliveryWeek().isBlank()),
                        line.unavailable(), line.requestedQuantity(), packagingOf(line.productId())))
                .toList();

        /* Track where the delivery terms stand. When a quote leaves with a
           line without a term, the customer knows we still owe them a date.
           When a later sending does have it, that is the news of that mail. */
        boolean allKnown = deliveryLines.stream().allMatch(QuoteMailer.DeliveryLine::known);
        DeliveryTermsState terms = !allKnown
                ? DeliveryTermsState.TE_BEPALEN
                : order.deliveryTerms() == DeliveryTermsState.TE_BEPALEN
                        ? DeliveryTermsState.AANGEVULD
                        : order.deliveryTerms();

        /* Same road for the freight: when it leaves as an open item, the
           customer knows the amount is still to follow. */
        FreightState freightState = order.freight() == FreightState.TE_BEPALEN
                ? FreightState.TE_BEPALEN
                : order.freight() == FreightState.AANGEVULD
                        ? FreightState.AANGEVULD
                        : FreightState.BEREKEND;
        return new MailParts(deliveryLines, terms, freightState, new QuoteMailer.Notice(
                terms == DeliveryTermsState.AANGEVULD,
                freightState == FreightState.TE_BEPALEN,
                freightState == FreightState.AANGEVULD));
    }

    /**
     * "Versturen met AI": the customer mail of this quote as {@link #send} would build it now, with the extra words,
     * without sending, storing or making anything: the link is a sample address, never the quote's own.
     */
    @Transactional
    public QuoteMailer.Preview previewQuoteMail(long orderId, String extraMessage) {
        return previewQuoteMail(orderId, extraMessage, null);
    }

    @Transactional
    public QuoteMailer.Preview previewQuoteMail(long orderId, String extraMessage, Language mailLanguage) {
        SalesOrder order = salesOrders.get(orderId);
        if (order.isClaimDocument()) throw new BusinessRuleException("Een voorbeeld met AI kan alleen bij een offerte");
        if (order.customerId() == null) throw new BusinessRuleException("Koppel eerst een klant aan de offerte");
        Customer customer = customers.get(order.customerId());
        if (customer.email() == null || customer.email().isBlank()) {
            throw new BusinessRuleException("Klant " + customer.company() + " heeft geen e-mailadres");
        }
        PricedOrder priced = salesOrders.price(order);
        Customer mailCustomer = customer.withMailLanguage(mailLanguage);
        MailParts parts = mailParts(order, priced, mailCustomer);
        String extra = extraMessage == null || extraMessage.isBlank() ? null : extraMessage.strip();
        QuoteMailer.Preview preview = mailer.previewQuote(order, mailCustomer, portalUrl("voorbeeld"), null, extra,
                parts.deliveryLines(), parts.notice(), mailSummary(order, priced));
        if (preview == null) throw new BusinessRuleException("Een voorbeeld van de mail kan hier niet gemaakt worden");
        return preview;
    }

    /** How a customer agreed to a website order outside the approval link, as staff record it. */
    public enum CustomerAgreement {
        TELEFOON("telefonisch"), EMAIL("per e-mail"), WHATSAPP("via WhatsApp"), TER_PLAATSE("ter plaatse");

        private final String words;

        CustomerAgreement(String words) { this.words = words; }

        /** "telefonisch", "per e-mail": how the history and the activity log say it. */
        public String words() { return words; }
    }

    /**
     * "Factuur versturen" on a website order: the customer already agreed, so
     * the invoice leaves instead of a request for approval. An order that is
     * what the customer ordered needs nothing more. Other figures (changed by
     * staff, open when ordered, or a version still waiting for the link)
     * need the way the customer agreed; {@link SalesOrderService#createInvoiceFrom(long, boolean, String)}
     * notes it as the agreement outside the link, the same rule "Factuur maken"
     * uses, and makes the invoice; then it is mailed. One transaction: when the
     * invoice or its mail is refused, nothing is noted, no invoice is left
     * behind and the order stays as it was.
     */
    @Transactional
    public SalesOrder invoiceWebOrder(long orderId, CustomerAgreement agreedVia, String personalMessage,
                                      boolean belowMinimumAccepted) {
        requireMessageLength(personalMessage);
        /* The staff gate first: a screen the customer has since overtaken is refused before anything is decided. */
        salesOrders.lockDocumentForMutation(orderId);
        SalesOrder order = salesOrders.get(orderId);
        WebOrders web = webOrders != null && webOrders.isResolvable() ? webOrders.get() : null;
        WebOrders.Row row = web == null ? null : web.find(orderId).orElse(null);
        if (row == null)
            throw new BusinessRuleException("Alleen een websitebestelling vertrekt zo als factuur. Maak de factuur vanuit de offerte.");
        if (row.customerCancelledAt() != null)
            throw new BusinessRuleException("Deze bestelling is door de klant geannuleerd.");
        if (order.isArchived() || orders.existsBySourceQuoteId(orderId))
            throw new BusinessRuleException("Er bestaat al een factuur uit deze bestelling; open de gekoppelde factuur");
        SalesLifecycle.requireSendable(order);
        if (revisions.findByOrder(orderId).stream().anyMatch(revision -> revision.status() == RevisionStatus.IN_AFWACHTING))
            throw new BusinessRuleException("Behandel eerst het open wijzigingsvoorstel van de klant");
        /* The checklist of sending holds here too; the invoice's own rules (address, VAT number, freight) follow below. */
        salesOrders.validateForSend(order);
        if (order.lines().isEmpty()) throw new BusinessRuleException("Een bestelling zonder regels kan niet gefactureerd worden");

        PricedOrder priced = salesOrders.price(order);
        boolean agreementNeeded = WebOrders.termsState(order, row, WebOrderTerms.of(priced)) != WebOrders.TermsState.ORDER_EQUAL;
        if (agreementNeeded && agreedVia == null)
            throw new BusinessRuleException("Deze bestelling wijkt af van wat de klant bestelde. "
                    + "Kies hoe de klant akkoord ging, of verstuur ze ter goedkeuring.");
        SalesOrder invoice = salesOrders.createInvoiceFrom(orderId, agreementNeeded,
                agreementNeeded ? agreedVia.words() : null);
        return sendInvoiceByMail(invoice, personalMessage, belowMinimumAccepted);
    }

    /** Whom the mailer reaches for this document: the login that placed a website order, else the customer record. */
    private WebOrderRecipients.Recipient recipient(SalesOrder order, Customer customer) {
        return recipients != null && recipients.isResolvable() ? recipients.get().of(order, customer)
                : new WebOrderRecipients.Recipient(customer.email(), null, customer.language());
    }

    private QuoteMailer.Summary mailSummary(SalesOrder order, PricedOrder priced) {
        var snapshot = !order.isClaimDocument() && order.isPartnerAdvance() && order.id() != null
                && advanceQuotes != null && advanceQuotes.isResolvable()
                ? advanceQuotes.get().find(order.id()) : null;
        var agreement = snapshot == null ? null : new QuoteMailer.AdvanceAgreement(snapshot.sharePct(),
                snapshot.rows().stream().map(row -> new QuoteMailer.AdvanceTerm(
                        row.label(), row.percentage(), row.amountEur(), row.dueDate())).toList());
        var extras = order.isClaimDocument() ? priced.extraLines() : List.<PricedOrder.ExtraLine>of();
        BigDecimal total = order.isClaimDocument() ? priced.totals().totalInclVat() : priced.totals().total();
        return new QuoteMailer.Summary(priced.totals().pieces(), priced.lines().size() + extras.size(),
                agreement == null ? priced.totals().goodsTotal() : null,
                agreement == null ? priced.totals().shippingTotal() : null,
                agreement == null ? total : null,
                priced.lines().stream().map(line -> new QuoteMailer.SummaryLine(
                        line.description(), line.quantity(), agreement == null ? line.net() : null,
                        line.unavailable(), line.requestedQuantity(), line.unavailable() ? packagingOf(line.productId()) : null)).toList(),
                agreement, extras);
    }

    /** What a line's quantity counts; a product that is gone reads as plain pieces. */
    private be.enrosed.catalog.domain.Packaging packagingOf(Long productId) {
        if (productId == null || products == null) return null;
        try {
            return products.get(productId).packaging();
        } catch (RuntimeException missing) {
            return null;
        }
    }

    /** Rebuild the PDF, for instance to review or download it ourselves. */
    public QuoteDocumentRenderer.Document document(long orderId) {
        return document(orderId, null, SalesPdfOptions.defaults());
    }

    /**
     * The same PDF in a language of choice.
     *
     * Default is the customer's - that is what sending uses. A download may
     * deviate for a moment: sometimes you want an English copy to pass around
     * internally, without changing the customer's language for it.
     */
    public QuoteDocumentRenderer.Document document(long orderId, be.enrosed.shared.Language language) {
        return document(orderId, language, SalesPdfOptions.defaults());
    }

    /** Staff download with presentation choices; customer mail and portal use defaults. */
    public QuoteDocumentRenderer.Document document(long orderId,
                                                    be.enrosed.shared.Language language,
                                                    SalesPdfOptions options) {
        SalesOrder order = salesOrders.get(orderId);
        Customer customer = order.customerId() == null ? null : customers.get(order.customerId());
        String portalUrl = activePortalUrl(order).orElse(null);
        return renderer.render(order, salesOrders.price(order), customer, portalUrl, language,
                options == null ? SalesPdfOptions.defaults() : options);
    }

    /**
     * The same staff download with the load plan in 3D: the pictures the ERP drew of the order's pallets,
     * checked by {@link SalesPdfLoadPlans}, on a page of their own. Without pictures it is the download above.
     * The document itself (lines, pallets, freight, price) is not touched.
     */
    public QuoteDocumentRenderer.Document document(long orderId,
                                                    be.enrosed.shared.Language language,
                                                    SalesPdfOptions options,
                                                    SalesPdfLoadPlans.PdfRequest request) {
        SalesOrder order = salesOrders.get(orderId);
        QuoteDocumentRenderer.LoadPlan plan = SalesPdfLoadPlans.check(order, request);
        if (plan == null) return document(orderId, language, options);
        Customer customer = order.customerId() == null ? null : customers.get(order.customerId());
        String portalUrl = activePortalUrl(order).orElse(null);
        return renderer.render(order, salesOrders.price(order), customer, portalUrl, language,
                options == null ? SalesPdfOptions.defaults() : options, plan);
    }

    /**
     * The PDF a logged-in customer downloads from their account: without the
     * signing link, and for an invoice or credit note as it was issued,
     * saying nothing about what was paid, offset or refunded since. The
     * caller passes the instance it tested for ownership and visibility.
     */
    public QuoteDocumentRenderer.Document documentForAccount(SalesOrder order, be.enrosed.shared.Language language) {
        Customer customer = order.customerId() == null ? null : customers.get(order.customerId());
        return renderer.render(order, salesOrders.price(order), customer, null, language,
                order.isClaimDocument() ? SalesPdfOptions.accountCopy() : SalesPdfOptions.defaults());
    }

    /* ======================================================= customer side */

    /**
     * Fetches the quote through the portal link and records that the customer
     * looked at it.
     *
     * The counter increases on every opening, even when the quote was already
     * viewed: a customer coming back three times tells you something, and you
     * want to see that before you call. The status only jumps from sent to
     * viewed the first time.
     */
    @Transactional
    public SalesOrder openByToken(String token) {
        SalesOrder order = byToken(token);
        if (order.status().isFinal()) return order;

        QuoteStatus status = order.status() == QuoteStatus.VERZONDEN
                ? QuoteStatus.BEKEKEN
                : order.status();

        /* Only the first opening enters the history. Recording every one turns
           the trail into a log where the real news drowns; the count is already
           on the order. */
        if (order.status() == QuoteStatus.VERZONDEN) {
            record(order, QuoteEvent.Type.BEKEKEN, true, null, "Klant heeft de offerte geopend", null);
            notifyAfterCommit(SalesActivityPushNotifier.Ready.customerOpened(
                    order.id(), order.number()));
        }

        return orders.save(withStatus(order, status, order.portalToken(),
                order.sentAt(), Instant.now(), order.viewCount() + 1,
                order.decidedAt(), order.signedByName(), order.customerMessage()));
    }

    public SalesOrder byToken(String token) {
        /* A token on a document that never went out answers exactly like a
           token that does not exist: no number, no state, no price. */
        SalesOrder order = orders.findByPortalToken(token)
                .filter(found -> !SalesLifecycle.neverSent(found))
                .orElseThrow(() -> new NotFoundException("Offertelink", token));
        try {
            SalesLifecycle.requirePortalVisible(order);
        } catch (PortalRefusal beingUpdated) {
            throw beingUpdated.in(customerLanguage(order));
        }
        /* Cancelled while staff had it reopened: what the document holds now was
           never sent and no copy of the sent version exists, so the link says
           that it is cancelled and shows nothing else, on every portal route. */
        if (cancelledAsUnsentDraft(order)) {
            throw PortalRefusal.cancelled(cancellationMessage(order).orElse(null)).in(customerLanguage(order));
        }
        return order;
    }

    /** The language on the customer's file, for a refusal that shows nothing else; null when it cannot be read. */
    private Language customerLanguage(SalesOrder order) {
        if (order.customerId() == null) return null;
        try {
            return customers.get(order.customerId()).language();
        } catch (RuntimeException unknownCustomer) {
            return null;
        }
    }

    /** What the portal answers for a quotation that was cancelled as an unsent draft. */
    static final String CANCELLED_NOTICE = PortalRefusal.CANCELLED_NOTICE;

    /** The steps that put a sent quotation back on concept: a reopening, or a customer proposal we adopted. */
    private static final Set<QuoteEvent.Type> BACK_TO_DRAFT =
            Set.of(QuoteEvent.Type.HEROPEND, QuoteEvent.Type.VOORSTEL_OVERGENOMEN);

    /**
     * Was this cancelled quotation a reopened draft, not sent again, at the
     * moment of the cancel? Then its lines, prices, discount, notes and PDF
     * are edits the customer was never sent.
     *
     * The history answers it, for a cancel of today and one of last year
     * alike: of the steps that decide what the customer holds - a sending,
     * a reopening, an adopted proposal - the latest is not a sending. Each of
     * those steps is recorded in the transaction that makes it, and a
     * cancelled document takes no further such step without leaving the
     * cancelled status. A document whose history shows no step back to
     * concept after its last sending was cancelled as it was sent.
     */
    public boolean cancelledAsUnsentDraft(SalesOrder order) {
        if (order == null || order.id() == null || order.status() != QuoteStatus.GEANNULEERD
                || order.sentAt() == null) {
            return false;
        }
        /* Newest first. */
        return events.findByOrder(order.id()).stream()
                .map(QuoteEvent::type)
                .filter(type -> type == QuoteEvent.Type.VERSTUURD || BACK_TO_DRAFT.contains(type))
                .findFirst()
                .filter(BACK_TO_DRAFT::contains)
                .isPresent();
    }

    /**
     * Full, server-configured customer URL when a real sent portal is live.
     *
     * A reopened quote deliberately keeps its historical token, but that token
     * must not become copyable while the aggregate contains unsent edits, nor
     * after it was cancelled in that state. The sent timestamp also prevents malformed or old draft data with a stray
     * token from being advertised as a customer link.
     */
    public Optional<String> activePortalUrl(SalesOrder order) {
        if (order == null
                || order.portalToken() == null || order.portalToken().isBlank()
                || order.sentAt() == null
                || !SalesLifecycle.portalVisible(order)
                || cancelledAsUnsentDraft(order)) {
            return Optional.empty();
        }
        return Optional.of(portalUrl(order.portalToken()));
    }

    /**
     * The customer signs for approval. The typed name is the signature;
     * together with the timestamp it is the proof of acceptance.
     */
    @Transactional
    public SalesOrder acceptByCustomer(String token, String signedByName, String message) {
        SalesOrder order = byToken(token);
        /* A quote can be reopened, changed and resent: the approval lands on what the lock shows, or not at all. */
        salesOrders.lockDocumentForCustomer(order.id());
        /* Read again by the link itself: it must still lead to this document, and the document must still be shown. */
        order = byToken(token);
        requireOpen(order);
        /* A website order is approved only as the version that was mailed. */
        String approvedTerms = null;
        if (webOrders != null && webOrders.isResolvable() && webOrders.get().find(order.id()).isPresent()) {
            PricedOrder priced = salesOrders.price(order);
            webOrders.get().requireAcceptable(order, priced);
            approvedTerms = WebOrderTerms.of(priced);
        }
        if (signedByName == null || signedByName.isBlank()) {
            throw new BusinessRuleException("Vul je naam in om te tekenen");
        }
        if (signedByName.trim().length() > 255) {
            throw new BusinessRuleException("De naam bij de handtekening is te lang");
        }
        requireMessageLength(message);
        SalesOrder accepted = orders.save(withStatus(order, QuoteStatus.GEACCEPTEERD,
                order.portalToken(), order.sentAt(), order.viewedAt(), order.viewCount(),
                Instant.now(), signedByName.trim(), message));
        if (approvedTerms != null) webOrders.get().recordAccepted(order.id(), approvedTerms);

        record(order, QuoteEvent.Type.GETEKEND, true, signedByName.trim(),
                "Offerte aanvaard en getekend", message);
        recordActivity("CUSTOMER_ACCEPTED", order, "Klant aanvaardde de offerte");

        mailer.notifyInternal("Offerte " + order.numberOrConcept() + " geaccepteerd",
                signedByName + " heeft offerte " + order.numberOrConcept() + " getekend.");
        notifyAfterCommit(SalesActivityPushNotifier.Ready.customerAccepted(
                order.id(), order.number()));
        return accepted;
    }

    @Transactional
    public SalesOrder rejectByCustomer(String token, String message) {
        SalesOrder order = byToken(token);
        requireOpen(order);
        requireMessageLength(message);
        SalesOrder rejected = orders.save(withStatus(order, QuoteStatus.AFGEWEZEN,
                order.portalToken(), order.sentAt(), order.viewedAt(), order.viewCount(),
                Instant.now(), null, message));

        record(order, QuoteEvent.Type.AFGEWEZEN, true, null, "Offerte afgewezen door de klant",
                message);
        recordActivity("CUSTOMER_REJECTED", order, "Klant wees de offerte af");

        mailer.notifyInternal("Offerte " + order.numberOrConcept() + " afgewezen",
                "Reden van de klant: " + (message == null ? "geen" : message));
        notifyAfterCommit(SalesActivityPushNotifier.Ready.customerRejected(
                order.id(), order.number()));
        return rejected;
    }

    /**
     * The customer proposes changes.
     *
     * This does not touch the quote. It puts down a proposal that comes to us
     * for review; the order itself stays exactly as it was sent.
     */
    @Transactional
    public QuoteRevision proposeRevision(String token, List<QuoteRevision.Line> proposedLines,
                                         String proposedBy, String message) {
        SalesOrder order = byToken(token);
        requireOpen(order);
        if ((proposedLines == null || proposedLines.isEmpty()) && (message == null || message.isBlank())) {
            throw new BusinessRuleException("Geef aan wat er moet wijzigen");
        }
        if (revisions.findByOrder(order.id()).stream()
                .anyMatch(revision -> revision.status() == RevisionStatus.IN_AFWACHTING)) {
            throw new BusinessRuleException(
                    "Er staat al een wijzigingsvoorstel open. Trek dat eerst in of wacht op verwerking.");
        }
        if (message != null && message.length() > 4000) {
            throw new BusinessRuleException("Het bericht bij het voorstel is te lang (maximaal 4000 tekens)");
        }
        if (proposedBy != null && proposedBy.trim().length() > 255) {
            throw new BusinessRuleException("De naam bij het voorstel is te lang");
        }

        /* Round the customer's quantities up to each product's order step (a full
           carton unless the product sells per verpakking or per stuk), exactly as
           our own lines and the pricing do, with the same exemptions: a partner
           deal or a container-cost quote keeps its pieces. Server-side, because a
           customer can bypass the screen. */
        List<QuoteRevision.Line> rounded = roundToOrderSteps(order, proposedLines);
        requireUnchangedAdvanceAgreement(order, rounded);

        QuoteRevision revision = revisions.save(new QuoteRevision(
                null, order.id(), RevisionStatus.IN_AFWACHTING, Instant.now(),
                proposedBy, message, null, null, null,
                rounded));

        orders.save(withStatus(order, QuoteStatus.WIJZIGING_GEVRAAGD, order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(), null, null, message));

        record(order, QuoteEvent.Type.VOORSTEL, true, proposedBy,
                "Klant stelt een wijziging voor", describe(order, rounded, message));
        recordActivity("CUSTOMER_CHANGE_REQUESTED", order,
                "Klant vroeg een wijziging aan");

        mailer.notifyInternal("Wijziging gevraagd op offerte " + order.numberOrConcept(),
                (proposedBy == null ? "De klant" : proposedBy)
                        + " stelt wijzigingen voor op offerte " + order.numberOrConcept()
                        + (message == null || message.isBlank() ? "" : ":\n\n" + message));
        notifyAfterCommit(SalesActivityPushNotifier.Ready.customerChangeRequested(
                order.id(), order.number()));

        return revision;
    }

    /**
     * What exactly the customer proposes, in plain words.
     *
     * The quantities also live in the revision itself, but that disappears
     * from view once handled. In the history you want to read, half a year
     * later, what was asked without opening a second table.
     */
    private String describe(SalesOrder order, List<QuoteRevision.Line> lines, String message) {
        StringBuilder text = new StringBuilder();
        for (QuoteRevision.Line line : lines) {
            int before = order.lines().stream()
                    .filter(existing -> existing.productId().equals(line.productId()))
                    .mapToInt(SalesOrderLine::quantity)
                    .findFirst()
                    .orElse(0);
            if (before == line.quantity()) continue;

            if (!text.isEmpty()) text.append('\n');
            String name;
            try {
                name = products.get(line.productId()).describe();
            } catch (RuntimeException e) {
                name = "Product " + line.productId();
            }
            text.append(name).append(": ").append(before).append(" naar ").append(line.quantity());
        }
        if (message != null && !message.isBlank()) {
            if (!text.isEmpty()) text.append('\n');
            text.append('"').append(message.trim()).append('"');
        }
        return text.isEmpty() ? null : text.toString();
    }

    /** Records one step in the history of a quote. */
    private void record(SalesOrder order, QuoteEvent.Type type, boolean byCustomer,
                        String actor, String summary, String detail) {
        events.add(new QuoteEvent(null, order.id(), type, Instant.now(),
                actor, byCustomer, summary, detail));
    }

    private ActorRef staffActor() {
        return currentActor == null ? ActorRef.SYSTEM : currentActor.current();
    }

    private void recordActivity(String action, SalesOrder order, String summary) {
        if (activityLog == null) return; // Direct constructor-only unit tests have no CDI fields.
        activityLog.record(action, "SALES_ORDER", String.valueOf(order.id()),
                order.numberOrConceptLabel(), summary);
    }

    private void notifyAfterCommit(SalesActivityPushNotifier.Ready ready) {
        if (salesPushReady == null) return;
        salesPushReady.fire(ready);
    }

    /** The history of a quote, oldest first. */
    public List<QuoteEvent> history(long orderId) {
        salesOrders.get(orderId);
        return events.findByOrder(orderId);
    }

    /**
     * Rounds every proposed quantity up to the product's order step, unless the
     * quote keeps exact pieces or staff set that product's line to per piece:
     * there the customer's number stands, as the quote link shows it.
     *
     * Zero stays zero: it means "drop this line" and is not a quantity.
     */
    private List<QuoteRevision.Line> roundToOrderSteps(SalesOrder order,
                                                       List<QuoteRevision.Line> lines) {
        if (lines == null || lines.isEmpty()) return List.of();
        boolean exact = salesOrders.keepsExactQuantities(order);

        List<QuoteRevision.Line> result = new ArrayList<>(lines.size());
        Set<Long> seen = new HashSet<>();
        for (QuoteRevision.Line line : lines) {
            if (line == null || line.productId() == null) {
                throw new BusinessRuleException("Elke voorgestelde regel moet bij een product horen");
            }
            if (!seen.add(line.productId())) {
                throw new BusinessRuleException(
                        "Product " + line.productId() + " staat dubbel in het voorstel");
            }
            int quantity = line.quantity();
            if (quantity < 0) {
                throw new BusinessRuleException("Een voorgesteld aantal kan niet negatief zijn");
            }
            if (quantity > 0) {
                be.enrosed.catalog.domain.Product product;
                try {
                    product = products.get(line.productId());
                } catch (NotFoundException exception) {
                    throw new BusinessRuleException(
                            "Product " + line.productId() + " bestaat niet meer");
                }
                boolean alreadyQuoted = order.lines().stream()
                        .anyMatch(existing -> existing.productId().equals(line.productId()));
                if (!alreadyQuoted && !product.active()) {
                    throw new BusinessRuleException(
                            "Product " + product.describe() + " is niet beschikbaar om toe te voegen");
                }
                boolean perPiece = order.lines().stream()
                        .anyMatch(existing -> existing.productId().equals(line.productId()) && existing.countsPerPiece());
                if (!exact && !perPiece) {
                    quantity = be.enrosed.catalog.domain.OrderSteps.roundUp(quantity,
                            be.enrosed.catalog.domain.OrderSteps.unitsPerStep(product));
                }
            }
            result.add(new QuoteRevision.Line(line.id(), line.productId(), quantity, line.note()));
        }
        return result;
    }

    /**
     * The customer withdraws their proposal.
     *
     * The proposal is not deleted but marked withdrawn: that it existed for a
     * while belongs to the story of this quote. The quote returns to viewed,
     * because it is back in the customer's court.
     *
     * Only on a quote that is still open, as for every other answer of the
     * customer: withdrawing on a cancelled, accepted, rejected or expired
     * quote would put it back on viewed and wipe how it was closed.
     */
    @Transactional
    public SalesOrder withdrawRevision(String token) {
        SalesOrder order = byToken(token);
        requireOpen(order);

        QuoteRevision pending = revisions.findByOrder(order.id()).stream()
                .filter(revision -> revision.status() == RevisionStatus.IN_AFWACHTING)
                .findFirst()
                .orElseThrow(() -> new BusinessRuleException("Er staat geen voorstel open"));

        revisions.save(new QuoteRevision(pending.id(), pending.salesOrderId(),
                RevisionStatus.INGETROKKEN, pending.proposedAt(), pending.proposedBy(),
                pending.message(), Instant.now(), pending.proposedBy(), null, pending.lines()));

        record(order, QuoteEvent.Type.VOORSTEL_INGETROKKEN, true, pending.proposedBy(),
                "Klant trekt zijn voorstel in", null);

        return orders.save(withStatus(order, QuoteStatus.BEKEKEN, order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(),
                null, null, order.customerMessage()));
    }

    /* ============================================================ our side */

    public List<QuoteRevision> pendingRevisions() {
        List<SalesOrder> documents = orders.findAll();
        Set<Long> closedQuoteIds = OpenQuoteWork.closedQuoteIds(documents);
        Set<Long> openQuoteIds = documents.stream()
                .filter(order -> !order.isClaimDocument() && !order.isArchived())
                .map(SalesOrder::id)
                .filter(java.util.Objects::nonNull)
                .filter(id -> !closedQuoteIds.contains(id))
                .collect(java.util.stream.Collectors.toSet());
        return revisions.findPending().stream()
                .filter(revision -> openQuoteIds.contains(revision.salesOrderId()))
                .toList();
    }

    public List<QuoteRevision> revisionsFor(long orderId) {
        salesOrders.get(orderId);
        return revisions.findByOrder(orderId);
    }

    /**
     * An adopted proposal puts the quote back on concept - but the customer
     * is still waiting for the new version. This stays true until the quote
     * actually goes out again, so the screen can keep saying so.
     */
    public boolean awaitsResend(SalesOrder order) {
        if (order.status() != QuoteStatus.CONCEPT || order.id() == null) return false;
        return revisions.findByOrder(order.id()).stream()
                .anyMatch(revision -> adoptedAfterLastSend(order, revision));
    }

    /** The list-screen variant: one query for all orders at once. */
    public Set<Long> awaitsResendIds(List<SalesOrder> orders) {
        if (orders.stream().noneMatch(QuoteService::mayAwaitResend)) return Set.of();
        return awaitsResendSince(orders, revisions.findApproved()).keySet();
    }

    /**
     * The same answer with the moment the customer started waiting: per
     * concept quote, the latest adoption of a proposal after its last send.
     * Static so the bell feed reads it with its own revisions, without a
     * QuoteService of its own.
     */
    static Map<Long, Instant> awaitsResendSince(List<SalesOrder> orders, List<QuoteRevision> approved) {
        Map<Long, SalesOrder> concepts = orders.stream()
                .filter(QuoteService::mayAwaitResend)
                .collect(java.util.stream.Collectors.toMap(SalesOrder::id, order -> order));
        Map<Long, Instant> since = new java.util.HashMap<>();
        if (concepts.isEmpty()) return since;
        for (QuoteRevision revision : approved) {
            SalesOrder order = concepts.get(revision.salesOrderId());
            if (order == null || !adoptedAfterLastSend(order, revision)) continue;
            since.merge(order.id(), revision.handledAt(), (a, b) -> a.isAfter(b) ? a : b);
        }
        return since;
    }

    private static boolean mayAwaitResend(SalesOrder order) {
        return order.status() == QuoteStatus.CONCEPT && order.id() != null;
    }

    private static boolean adoptedAfterLastSend(SalesOrder order, QuoteRevision revision) {
        return revision.status() == RevisionStatus.GOEDGEKEURD && revision.handledAt() != null
                && (order.sentAt() == null || revision.handledAt().isAfter(order.sentAt()));
    }

    /**
     * We adopt the proposal.
     *
     * The customer's quantities go onto the order; lines the customer zeroes
     * disappear. The quote returns to concept so we can still steer it -
     * prices, discount - before it goes out the door again.
     */
    @Transactional
    public SalesOrder approveRevision(long revisionId, String handledBy, String responseMessage) {
        QuoteRevision revision = revision(revisionId);
        requirePending(revision);
        SalesOrder order = salesOrders.get(revision.salesOrderId());
        /* Adopting puts the quote on concept. On one that was cancelled, signed
           or refused that would wipe how it was closed; such a proposal can
           only be closed as not adopted. */
        if (order.status().isFinal() && order.status() != QuoteStatus.VERLOPEN) {
            throw new BusinessRuleException("Offerte " + order.numberOrConcept() + " staat op "
                    + order.status().name().toLowerCase() + "; dit voorstel kan niet meer overgenomen worden."
                    + " Wijs het af, de offerte blijft dan zoals ze is.");
        }
        requireUnchangedAdvanceAgreement(order, revision.lines());

        List<SalesOrderLine> updated = new ArrayList<>();
        for (SalesOrderLine line : order.lines()) {
            QuoteRevision.Line proposal = revision.lines().stream()
                    .filter(candidate -> candidate.productId().equals(line.productId()))
                    .findFirst()
                    .orElse(null);

            if (proposal == null || line.isUnavailable()) {
                updated.add(line);
            } else if (proposal.quantity() > 0) {
                updated.add(new SalesOrderLine(line.id(), line.productId(), proposal.quantity(),
                        line.unitPriceEur(), line.manualDiscountPct(), line.deliveryWeek(), line.unitCostEur(), line.unavailable(), line.requestedQuantity(),
                        line.unitsPerOrderStep(), line.stockCostEur(), line.priceSource(), line.perPiece()));
            }
            /* quantity 0 means: drop this line */
        }

        /* Products not yet on the quote that the customer wants added. */
        for (QuoteRevision.Line proposal : revision.lines()) {
            boolean known = order.lines().stream()
                    .anyMatch(line -> line.productId().equals(proposal.productId()));
            if (!known && proposal.quantity() > 0) {
                /* A line added on the customer's word costs what the product costs today. */
                BigDecimal cost = products.get(proposal.productId()).landedCostEur();
                updated.add(new SalesOrderLine(null, proposal.productId(), proposal.quantity(),
                        null, null, null, cost == null || cost.signum() <= 0 ? null : cost));
            }
        }

        /* Written without the editor's save, so rounded and remembered here as a save would:
           a proposal made before the product's step changed lands on today's step. */
        if (!salesOrders.keepsExactQuantities(order)) {
            updated = SalesOrderService.withOrderSteps(updated, this::productOrNull, true);
        }

        revisions.save(handled(revision, RevisionStatus.GOEDGEKEURD, handledBy, responseMessage));
        record(order, QuoteEvent.Type.VOORSTEL_OVERGENOMEN, false, handledBy,
                "Voorstel van de klant overgenomen", responseMessage);

        /* Kept lines keep their price and its source; a product the customer added takes the
           customer's agreed price, as the quote link offered it, where the quote pins those. */
        return orders.save(salesOrders.withPriceSources(order, new SalesOrder(
                order.id(), order.number(), order.customerId(), order.countryCode(),
                order.orderDate(), BusinessDays.add(LocalDate.now(), 30), QuoteStatus.CONCEPT,
                order.incoterm(), order.paymentTerms(), order.notes(),
                order.markupMode(), order.orderMarkupPct(),
                order.extraDiscountPct(), order.extraDiscountLabel(),
                order.portalToken(), order.sentAt(), order.viewedAt(), order.viewCount(),
                null, null, order.customerMessage(), order.internalNotes(),
                order.deliveryTerms(), order.freight(), order.manualFreightEur(),
                order.loadMode(), order.palletProfile(), order.maxPalletHeightCm(),
                order.freightPricingStrategy(), order.freightRatePerCbmEur(),
                order.freightCarrierId(), order.freightCarrierExtraEur(),
                order.docType(), order.invoiceDueDate(), order.paidAt(), order.sourceQuoteId(),
                order.goodsShippedAt(),
                /* The hand layout follows the adopted quantities, as on a save. */
                updated, SalesLineAvailability.reconcilePallets(order.pallets(), updated, this::productOrNull))
                .carrying(order)));
    }

    private be.enrosed.catalog.domain.Product productOrNull(Long productId) {
        try {
            return products.get(productId);
        } catch (RuntimeException gone) {
            return null;
        }
    }

    /** A message can be answered, but a quoted financing arrangement cannot silently change its goods. */
    private void requireUnchangedAdvanceAgreement(SalesOrder order, List<QuoteRevision.Line> proposedLines) {
        if (proposedLines != null && proposedLines.stream().anyMatch(proposal -> proposal != null && proposal.quantity() > 0
                && order.lines().stream().anyMatch(line -> line.isUnavailable() && Objects.equals(line.productId(), proposal.productId()))))
            throw new BusinessRuleException("Dit product is tijdelijk niet bestelbaar; vraag Enrosed om de beschikbaarheid eerst te bevestigen");
        boolean split = salesOrders.hasSplitOrder(order);
        if ((!salesOrders.hasAdvanceAgreement(order) && !split) || proposedLines == null) return;
        boolean changed = proposedLines.stream().anyMatch(proposal -> proposal == null
                || proposal.productId() == null || order.lines().stream()
                        .filter(line -> line.productId().equals(proposal.productId()))
                        .mapToInt(SalesOrderLine::quantity).findFirst().orElse(0) != proposal.quantity());
        if (changed) throw new BusinessRuleException(split
                ? "Deze bestelling is verdeeld over gekoppelde leveringen. Bespreek gewijzigde aantallen met Enrosed; het bericht kan de vastgelegde verdeling niet wijzigen."
                : "Deze offerte bevat vastgelegde voorschotafspraken. Bespreek wijzigingen in een bericht en maak indien nodig een nieuwe offerte.");
    }

    /**
     * Puts a rejected or expired quote back on concept.
     *
     * A "no" from the customer is rarely the end: usually it was too expensive
     * or the delivery date did not suit. Then you want to adjust that same
     * quote and send it again, with the same number and the same history,
     * instead of building a new one.
     *
     * The portal link stays so the customer does not receive it twice. The
     * decision and the signature are wiped: they belonged to the previous
     * round and must not linger as if it were still signed.
     */
    @Transactional
    public SalesOrder reopen(long orderId) {
        salesOrders.lockDocumentForMutation(orderId);
        SalesOrder order = salesOrders.get(orderId);

        if (!order.status().canReopen()) {
            throw new BusinessRuleException(order.status() == QuoteStatus.GEACCEPTEERD
                    ? "Offerte " + order.numberOrConcept() + " is aanvaard en getekend. Maak een nieuwe"
                            + " offerte in plaats van deze open te breken."
                    : "Offerte " + order.numberOrConcept() + " staat op "
                            + order.status().name().toLowerCase() + " en hoeft niet heropend.");
        }
        salesOrders.requireReopenable(order);
        if (webOrders != null && webOrders.isResolvable()) webOrders.get().requireReopenable(order);

        record(order, QuoteEvent.Type.HEROPEND, false, null,
                (order.isCreditNote() ? "Creditnota" : order.isInvoice() ? "Factuur" : "Offerte")
                        + " heropend naar concept zonder e-mail", null);
        if (order.isCreditNote()) salesOrders.recordCreditedEvent(order, "Creditnota " + order.numberOrConcept() + " terug naar concept");

        /* A fresh validity date: the old one is usually the very reason the
           quote expired, and a quote leaving today with last month's date
           reads as sloppiness. */
        SalesOrder reopened = withStatus(order, QuoteStatus.CONCEPT, order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(),
                null, null, null);
        return orders.save(order.isClaimDocument() ? reopened : withValidity(reopened, BusinessDays.add(LocalDate.now(), 30)));
    }

    /**
     * Withdraws a quote that is still open. The link of a quote that was
     * sent then shows it as cancelled, and when asked we tell the customer
     * by mail with that link. A request that never went out is told by mail
     * too, but without a link and without a token: the portal shows prices,
     * and nobody sent this customer a quotation. A sent quote that is
     * cancelled while it is reopened holds edits that were never sent: its
     * mail carries no link either, and its link from then on only says that
     * the quote is cancelled ({@link #cancelledAsUnsentDraft}). A mail that
     * cannot leave keeps the quote open, so nothing looks cancelled that the
     * customer never heard of.
     *
     * A proposal of the customer that still lies open is closed as not
     * adopted: nothing can come of it any more, and left open it would keep
     * the quote from being reopened.
     */
    @Transactional
    public SalesOrder cancel(long orderId, String reason, boolean notifyCustomer) {
        SalesOrder order = salesOrders.get(orderId);
        if (order.isCreditNote()) return cancelCreditNote(orderId, reason);
        if (order.isInvoice()) {
            throw new BusinessRuleException("Een factuur annuleer je niet; maak een creditnota.");
        }
        salesOrders.lockDocumentForMutation(orderId);
        order = salesOrders.get(orderId);
        salesOrders.requireNoAdvanceInvoices(order);
        QuoteStatus status = order.status();
        if (status != QuoteStatus.CONCEPT && !status.isOpenForCustomer()) {
            throw new BusinessRuleException("Offerte " + order.numberOrConcept() + " staat op "
                    + status.name().toLowerCase() + " en kan niet meer geannuleerd worden.");
        }
        String message = reason == null || reason.isBlank() ? null : reason.strip();
        requireMessageLength(message);

        /* A document that never went out can still be cancelled with a word
           to the customer: often they typed it themselves on the website. That
           mail carries no link and no token is made for it; only a quote that
           was sent keeps its link, which then shows it as cancelled. */
        /* Only a sending makes a token. A sent quote without one was re-linked
           to another customer and not sent again: that customer is told
           without a link too. */
        String token = order.portalToken();
        boolean wasSent = order.sentAt() != null && token != null && !token.isBlank();
        /* A reopened draft is cancelled with edits nobody sent: the link will
           only say "cancelled", so the mail does not hand it out. */
        boolean linkShowsTheQuote = wasSent && status != QuoteStatus.CONCEPT;
        String toldCustomer = null;
        if (notifyCustomer && order.customerId() != null) {
            Customer customer = customers.get(order.customerId());
            if (customer.email() != null && !customer.email().isBlank()) {
                mailer.sendCancellation(order, customer, linkShowsTheQuote ? portalUrl(token) : null, message);
                toldCustomer = recipient(order, customer).to();
            }
        }

        ActorRef actor = staffActor();
        for (QuoteRevision pending : revisions.findByOrder(order.id())) {
            if (pending.status() != RevisionStatus.IN_AFWACHTING) continue;
            revisions.save(handled(pending, RevisionStatus.AFGEWEZEN, actor.displayName(), null));
            record(order, QuoteEvent.Type.VOORSTEL_AFGEWEZEN, false, actor.displayName(),
                    "Open voorstel van de klant vervalt door de annulering", null);
        }
        record(order, QuoteEvent.Type.GEANNULEERD, false, actor.displayName(),
                toldCustomer == null ? "Offerte geannuleerd" : "Offerte geannuleerd, klant verwittigd op " + toldCustomer,
                message);
        SalesOrder cancelled = orders.save(withStatus(order, QuoteStatus.GEANNULEERD, order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(), Instant.now(), null,
                order.customerMessage()));
        recordActivity("CANCELLED", order, "Offerte geannuleerd");
        return cancelled;
    }

    /**
     * The customer cancels their own website order before anyone at Enrosed
     * took it. The caller holds the document lock and has checked that the
     * order may still be changed, so no advance invoice can exist; nothing is
     * mailed and no portal link is made.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public SalesOrder cancelByCustomer(long orderId) {
        SalesOrder order = salesOrders.get(orderId);
        record(order, QuoteEvent.Type.GEANNULEERD, true, null, "Bestelling geannuleerd door de klant", null);
        SalesOrder cancelled = orders.save(withStatus(order, QuoteStatus.GEANNULEERD, order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(), Instant.now(), null,
                order.customerMessage()));
        recordActivity("CUSTOMER_CANCELLED", order, "Klant annuleerde de bestelling");
        return cancelled;
    }

    /**
     * Withdraws an issued credit note that nothing happened to yet: no offset,
     * no refund, no return. The number stays reserved; the invoice counts in
     * full again. The customer is not mailed: a credit note leaves by PDF.
     */
    private SalesOrder cancelCreditNote(long orderId, String reason) {
        salesOrders.lockDocumentForMutation(orderId);
        SalesOrder order = salesOrders.get(orderId);
        if (order.status() == QuoteStatus.CONCEPT)
            throw new BusinessRuleException("Een conceptcreditnota verwijder je in plaats van ze te annuleren");
        if (order.status() != QuoteStatus.UITGEREIKT && order.status() != QuoteStatus.VERZONDEN && order.status() != QuoteStatus.BEKEKEN)
            throw new BusinessRuleException("Creditnota " + order.numberOrConcept() + " staat op "
                    + order.status().name().toLowerCase(java.util.Locale.ROOT) + " en kan niet meer geannuleerd worden.");
        if (order.isArchived()) throw new BusinessRuleException("Haal het document eerst uit het archief");
        if (order.goodsReturnedAt() != null)
            throw new BusinessRuleException("De retour staat al in de voorraad; deze creditnota kan niet meer geannuleerd worden");
        if (incomingPayments != null && incomingPayments.isResolvable() && incomingPayments.get().hasHistory(orderId))
            throw new BusinessRuleException("Een creditnota met verrekeningen of terugbetalingen annuleer je niet; trek die eerst in");
        String message = reason == null || reason.isBlank() ? null : reason.strip();
        requireMessageLength(message);
        ActorRef actor = staffActor();
        record(order, QuoteEvent.Type.GEANNULEERD, false, actor.displayName(), "Creditnota geannuleerd", message);
        SalesOrder cancelled = orders.save(withStatus(order, QuoteStatus.GEANNULEERD, order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(), Instant.now(), null, order.customerMessage()));
        salesOrders.recordCreditedEvent(order, "Creditnota " + order.numberOrConcept() + " geannuleerd");
        recordActivity("CANCELLED", order, "Creditnota geannuleerd");
        return cancelled;
    }

    /** What we told the customer when cancelling, for the portal page. */
    public Optional<String> cancellationMessage(SalesOrder order) {
        if (order.status() != QuoteStatus.GEANNULEERD || order.id() == null) return Optional.empty();
        /* Newest first: a quote cancelled, reopened and cancelled again says what the last cancel said. */
        return events.findByOrder(order.id()).stream()
                .filter(event -> event.type() == QuoteEvent.Type.GEANNULEERD)
                .findFirst()
                .map(QuoteEvent::detail)
                .filter(detail -> detail != null && !detail.isBlank());
    }

    /**
     * We do not adopt the proposal; the quote stays as it was.
     *
     * Only a quote that waits on the proposal goes back to sent. A proposal
     * that outlived its quote - cancelled by the cancel of before 2026-10-08,
     * or signed or refused by the customer while it lay open - is closed and
     * nothing else: putting that quote on sent would wipe the cancellation or
     * the signature and let the customer answer again.
     */
    @Transactional
    public SalesOrder rejectRevision(long revisionId, String handledBy, String responseMessage) {
        QuoteRevision revision = revision(revisionId);
        requirePending(revision);
        SalesOrder order = salesOrders.get(revision.salesOrderId());

        revisions.save(handled(revision, RevisionStatus.AFGEWEZEN, handledBy, responseMessage));
        record(order, QuoteEvent.Type.VOORSTEL_AFGEWEZEN, false, handledBy,
                "Voorstel van de klant niet overgenomen", responseMessage);
        if (order.status() != QuoteStatus.WIJZIGING_GEVRAAGD) return order;

        return orders.save(withStatus(order, QuoteStatus.VERZONDEN, order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(), null, null,
                order.customerMessage()));
    }

    /* ============================================================ helpers */

    /** Delivery term as readable text, in Belgian date notation. */
    /* The mail travels in the customer's language, so these fragments come
       from the same bundle as the portal - hardcoded Dutch here leaked
       "leverbaar vanaf" into translated mails. */
    private static String deliveryTermOf(PricedOrder.Line line,
                                         be.enrosed.shared.Language language) {
        var text = be.enrosed.shared.DocumentText.of(language);
        if (line.inStock() && line.deliveryDate() != null) {
            return text.get("portalDeliverableFrom") + " " + be.enrosed.shared.DocumentText
                    .date(java.time.LocalDate.parse(line.deliveryDate()), language);
        }
        if (line.deliveryWeek() != null && !line.deliveryWeek().isBlank()) {
            return be.enrosed.shared.DocumentText.week(line.deliveryWeek(), language);
        }
        return text.get("portalTermToBeDetermined");
    }

    private QuoteRevision revision(long id) {
        QuoteRevision revision = revisions.findById(id).orElseThrow(() -> new NotFoundException("Wijzigingsvoorstel", id));
        salesOrders.get(revision.salesOrderId());
        return revision;
    }

    private void requirePending(QuoteRevision revision) {
        if (revision.status() != RevisionStatus.IN_AFWACHTING) {
            throw new BusinessRuleException("Dit voorstel is al behandeld");
        }
    }

    private void requireOpen(SalesOrder order) {
        if (!order.status().isOpenForCustomer()) {
            throw new BusinessRuleException(
                    "Deze offerte staat niet open voor een reactie (status "
                            + order.status().name().toLowerCase() + ")");
        }
        if (order.validUntil() != null && order.validUntil().isBefore(LocalDate.now())) {
            throw new BusinessRuleException("Deze offerte is vervallen op " + order.validUntil());
        }
    }

    private String portalUrl(String token) {
        return portalBaseUrl.replaceAll("/+$", "") + "/offerte/" + token;
    }

    /** 32 random bytes: too long to guess, short enough for a link. */
    private static String newToken() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static SalesOrder withStatus(SalesOrder order, QuoteStatus status, String token,
                                         Instant sentAt, Instant viewedAt, int viewCount,
                                         Instant decidedAt, String signedBy, String customerMessage) {
        return withStatus(order, status, token, sentAt, viewedAt, viewCount, decidedAt, signedBy,
                customerMessage, order.deliveryTerms(), order.freight());
    }

    private static SalesOrder withStatus(SalesOrder order, QuoteStatus status, String token,
                                         Instant sentAt, Instant viewedAt, int viewCount,
                                         Instant decidedAt, String signedBy, String customerMessage,
                                         DeliveryTermsState deliveryTerms, FreightState freight) {
        return new SalesOrder(order.id(), order.number(), order.customerId(), order.countryCode(),
                order.orderDate(), order.validUntil(), status, order.incoterm(),
                order.paymentTerms(), order.notes(),
                order.markupMode(), order.orderMarkupPct(),
                order.extraDiscountPct(), order.extraDiscountLabel(),
                token, sentAt, viewedAt, viewCount, decidedAt, signedBy, customerMessage,
                order.internalNotes(), deliveryTerms, freight, order.manualFreightEur(),
                order.loadMode(), order.palletProfile(), order.maxPalletHeightCm(),
                order.freightPricingStrategy(), order.freightRatePerCbmEur(),
                order.freightCarrierId(), order.freightCarrierExtraEur(),
                order.docType(), order.invoiceDueDate(), order.paidAt(), order.sourceQuoteId(),
                order.goodsShippedAt(),
                order.lines(), order.pallets()).carrying(order);
    }

    private static QuoteRevision handled(QuoteRevision revision, RevisionStatus status,
                                         String handledBy, String responseMessage) {
        return new QuoteRevision(revision.id(), revision.salesOrderId(), status,
                revision.proposedAt(), revision.proposedBy(), revision.message(),
                Instant.now(), handledBy, responseMessage, revision.lines());
    }

    private static void requireMessageLength(String message) {
        if (message != null && message.length() > 4000) {
            throw new BusinessRuleException("Het bericht is te lang (maximaal 4000 tekens)");
        }
    }

    private static SalesOrder withValidity(SalesOrder order, LocalDate validUntil) {
        return new SalesOrder(order.id(), order.number(), order.customerId(), order.countryCode(),
                order.orderDate(), validUntil, order.status(), order.incoterm(),
                order.paymentTerms(), order.notes(), order.markupMode(), order.orderMarkupPct(),
                order.extraDiscountPct(), order.extraDiscountLabel(), order.portalToken(),
                order.sentAt(), order.viewedAt(), order.viewCount(), order.decidedAt(),
                order.signedByName(), order.customerMessage(), order.internalNotes(),
                order.deliveryTerms(), order.freight(), order.manualFreightEur(),
                order.loadMode(), order.palletProfile(), order.maxPalletHeightCm(),
                order.freightPricingStrategy(), order.freightRatePerCbmEur(),
                order.freightCarrierId(), order.freightCarrierExtraEur(),
                order.docType(), order.invoiceDueDate(), order.paidAt(), order.sourceQuoteId(),
                order.goodsShippedAt(),
                order.lines(), order.pallets()).carrying(order);
    }
}
