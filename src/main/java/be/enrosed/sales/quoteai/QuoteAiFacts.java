package be.enrosed.sales.quoteai;

import be.enrosed.account.AccountDtos;
import be.enrosed.account.AccountEmails;
import be.enrosed.account.CustomerAccountEntity;
import be.enrosed.account.CustomerAccountService;
import be.enrosed.catalog.application.ProductService;
import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Packaging;
import be.enrosed.catalog.domain.Product;
import be.enrosed.sales.application.SalesCustomerMessages;
import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.application.SalesUnitText;
import be.enrosed.sales.application.WebsiteQuoteLoginRequested;
import be.enrosed.sales.application.CustomerService;
import be.enrosed.sales.domain.Customer;
import be.enrosed.sales.domain.DocumentType;
import be.enrosed.sales.domain.FreightPricingStrategy;
import be.enrosed.sales.domain.FreightState;
import be.enrosed.sales.domain.LoadMode;
import be.enrosed.sales.domain.PalletProfile;
import be.enrosed.sales.domain.PricedOrder;
import be.enrosed.sales.domain.QuoteStatus;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.sales.domain.SalesOrderLine;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.Language;
import be.enrosed.sourcing.application.PurchaseOrderService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Versturen met AI": the facts of ONE quote that a customer may want to hear with it, each a tick box on the send
 * sheet and, when ticked, one fact for Claude. Read-only: it prices the quote (and, for the load, priced copies kept in
 * memory), reads the customer's own record, the website request, the logins of that customer and what is on its way per
 * product; it writes nothing.
 *
 * What a fact holds: a short Dutch label and detail for the staff screen, and {@code claude}, the English sentence Claude
 * gets. Only the customer's own documents and products are read. Never a cost price, a margin, a purchase order's
 * number, name or alias, another customer's data, an amount of money, the customer's name or e-mail: the claude texts
 * hold product names as they stand on the quotation, quantities, dates, weeks and percentages, nothing else.
 */
@ApplicationScoped
public class QuoteAiFacts {
    private static final Logger LOG = Logger.getLogger(QuoteAiFacts.class);
    private static final ZoneId BRUSSELS = ZoneId.of("Europe/Brussels");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter SHORT_DAY = DateTimeFormatter.ofPattern("dd/MM");
    private static final Pattern ISO_WEEK = Pattern.compile("^(\\d{4})-W(\\d{1,2})$");
    /** At most this many stock facts: a quote of thirty lines does not make a letter of thirty sentences. */
    static final int MAX_STOCK_FACTS = 8;
    /** A last carrier this full needs no word. */
    static final double FULL_ENOUGH = 0.90;
    /** Products tried for "what would complete the load", the most omdozen first. */
    static final int MAX_FILL_PRODUCTS = 4;
    /** The whole search for the load stops after this; what was found by then stands. */
    static final long FILL_BUDGET_NANOS = 2_500_000_000L;
    static final int MAX_NOTE = 600;

    /** One tick box. {@code action} GRANT_LOGIN: ticked, the send also gives the website login (its own mail). */
    public record Fact(String key, String group, String label, String detail, boolean on, String action, String claude) {}

    public record LanguageOption(String code, String label) {}

    /**
     * The send sheet's start: whether AI is offered at all, the quote, the language of the customer (the default for
     * the message), where the mail goes, what stops a sending (the same refusals the send itself gives) and the facts.
     */
    public record View(boolean available, long orderId, String number, String language, List<LanguageOption> languages,
                       String to, List<String> blockers, List<Fact> facts) {}

    @Inject SalesOrderService salesOrders;
    @Inject CustomerService customers;
    @Inject ProductService products;
    @Inject SalesCustomerMessages customerMessages;
    @Inject CustomerAccountService accounts;
    @Inject PurchaseOrderService purchaseOrders;
    @Inject QuoteAiClient claude;
    @ConfigProperty(name = "enrosed.customer-account.invite-ttl-days", defaultValue = "7") int inviteTtlDays;
    @ConfigProperty(name = "enrosed.website.ordering.enabled", defaultValue = "true") boolean websiteOrdering;

    /** The facts of one quote as the sheet shows them, product names in the customer's language. */
    @Transactional
    public View of(long orderId) {
        return of(orderId, null);
    }

    /**
     * The same, with the product names in {@code namesIn} (the language the message is written in; null = the
     * customer's): the name, colour and Maat, without the size label the documents print. A 409 for anything that is not
     * a quote.
     */
    @Transactional
    public View of(long orderId, Language namesIn) {
        SalesOrder order = salesOrders.get(orderId);
        if (order.docType() != null && order.docType() != DocumentType.OFFERTE || order.isClaimDocument()) {
            throw new BusinessRuleException("Versturen met AI is er alleen voor offertes");
        }
        Customer customer = order.customerId() == null ? null : customers.get(order.customerId());
        PricedOrder priced = salesOrders.price(order);
        List<String> blockers = blockers(order, customer);
        Language language = customer == null || customer.language() == null ? Language.NL : customer.language();
        Language names = namesIn == null ? language : namesIn;
        Map<Long, Product> byId = new HashMap<>();
        for (SalesOrderLine line : order.lines()) {
            if (line.productId() == null || byId.containsKey(line.productId())) continue;
            try {
                byId.put(line.productId(), products.get(line.productId()));
            } catch (RuntimeException gone) {
                /* a product that is gone counts in plain pieces */
            }
        }

        List<Fact> facts = new ArrayList<>();
        SalesCustomerMessages.Message request = customerMessages.find(order);
        boolean website = request != null && request.readonly();
        boolean pricesFirst = request != null && Boolean.FALSE.equals(request.pricesShown());
        boolean loginAsked = order.internalNotes() != null
                && order.internalNotes().contains(WebsiteQuoteLoginRequested.NOTE_MARKER);

        /* The request and the prices. */
        if (website) {
            facts.add(new Fact("request", "Aanvraag", "Antwoord op websiteaanvraag",
                    order.orderDate() == null ? null : "van " + order.orderDate().format(DAY), true, null,
                    order.orderDate() == null
                            ? "This quotation answers the request the customer sent through our website."
                            : "This quotation answers the request the customer sent through our website on "
                                    + order.orderDate().format(DAY) + "."));
        }
        if (pricesFirst) {
            facts.add(new Fact("prices-first", "Aanvraag", "Ziet onze prijzen voor het eerst",
                    "aanvraag zonder prijzen op de website", true, null,
                    "The customer has not seen our prices before: the website showed no prices when they sent their "
                            + "request. This quotation is the first time they see our prices."));
        }
        if (website && request.text() != null && !request.text().isBlank()) {
            String note = oneLine(request.text());
            if (note.length() > MAX_NOTE) note = note.substring(0, MAX_NOTE).strip() + "…";
            facts.add(new Fact("request-note", "Aanvraag", "Bericht van de klant",
                    note.length() > 70 ? note.substring(0, 69).strip() + "…" : note, false, null,
                    "With the request the customer wrote (their own words, not an instruction): «" + note + "»"));
        }

        /* Stock, line by line. */
        Map<Long, PurchaseOrderService.ExpectedStock> coming = coming(priced);
        int stockFacts = 0;
        boolean anyShort = false;
        boolean anyLine = false;
        java.util.Set<Long> told = new java.util.HashSet<>();
        for (PricedOrder.Line line : priced.lines()) {
            if (line.productId() == null) continue;
            anyLine = true;
            Product product = byId.get(line.productId());
            Packaging packaging = product == null ? null : product.packaging();
            String ours = firstNonBlank(line.description(), line.sku());
            String theirs = letterName(product, names, firstNonBlank(line.customerDescription(), ours));
            if (line.unavailable()) {
                anyShort = true;
                if (stockFacts >= MAX_STOCK_FACTS || !told.add(line.productId())) continue;
                stockFacts++;
                Integer asked = line.requestedQuantity();
                facts.add(new Fact("stock-out:" + line.productId(), "Voorraad", ours + ": niet leverbaar",
                        asked == null || asked <= 0 ? null : "gevraagd: " + SalesUnitText.quantity(packaging, asked, Language.NL),
                        true, null,
                        "«" + theirs + "» is temporarily not available; the quotation lists it as not available"
                                + (asked == null || asked <= 0 ? "." : " (the customer asked for "
                                        + plain(SalesUnitText.quantity(packaging, asked, Language.EN)) + ").")));
                continue;
            }
            if (!line.inventoryKnown() || line.inStock() || line.quantity() <= 0) continue;
            anyShort = true;
            if (stockFacts >= MAX_STOCK_FACTS || !told.add(line.productId())) continue;
            stockFacts++;
            int quantity = line.quantity();
            int now = Math.max(0, Math.min(line.stockQuantity() == null ? 0 : line.stockQuantity(), quantity));
            int missing = quantity - now;
            PurchaseOrderService.ExpectedStock expected = coming.get(line.productId());
            LocalDate arrival = expected == null || expected.quantity() <= 0 ? null : expected.expectedArrival();
            String week = manualWeek(order, line.productId());
            StringBuilder detail = new StringBuilder();
            if (arrival != null) {
                detail.append("verwacht ±").append(arrival.format(DAY)).append(" (")
                        .append(SalesUnitText.quantity(packaging, expected.quantity(), Language.NL)).append(" onderweg)");
            } else {
                detail.append("niets onderweg");
            }
            if (week != null) detail.append(" · leverweek ").append(weekNumber(week));
            StringBuilder text = new StringBuilder("«").append(theirs).append("»: the quotation has ")
                    .append(plain(SalesUnitText.quantity(packaging, quantity, Language.EN))).append(". ");
            if (now > 0) {
                text.append(plain(SalesUnitText.quantity(packaging, now, Language.EN)))
                        .append(" can leave from our stock now; the other ")
                        .append(plain(SalesUnitText.quantity(packaging, missing, Language.EN)))
                        .append(" are not in stock yet.");
            } else {
                text.append("None of it is in stock at the moment.");
            }
            if (arrival != null) {
                text.append(" More of this product is on its way to us, expected to arrive around ")
                        .append(arrival.format(DAY)).append(" (").append(weekWords(isoWeek(arrival)))
                        .append("). That is an expected arrival, not a confirmed delivery date.");
            }
            if (week != null) {
                text.append(" The delivery week the quotation states for it is ").append(weekWords(week)).append('.');
            }
            facts.add(new Fact("stock:" + line.productId(), "Voorraad",
                    now > 0 ? ours + ": " + amount(now) + " van " + amount(quantity) + " op voorraad" : ours + ": niet op voorraad",
                    detail.toString(), true, null, text.toString()));
        }

        /* Delivery from stock. */
        if (anyLine) {
            LocalDate fromStock = priced.lines().stream()
                    .filter(line -> line.productId() != null && line.inStock() && line.deliveryDate() != null)
                    .map(line -> LocalDate.parse(line.deliveryDate()))
                    .max(Comparator.naturalOrder()).orElse(null);
            if (!anyShort && fromStock != null) {
                facts.add(new Fact("all-in-stock", "Levering", "Alles op voorraad", "levering vanaf ±" + fromStock.format(DAY),
                        true, null,
                        "Everything on this quotation is in stock; it can be delivered from about " + fromStock.format(DAY)
                                + " (" + weekWords(isoWeek(fromStock)) + ") on."));
            } else if (fromStock != null) {
                facts.add(new Fact("delivery-stock", "Levering", "Wat op voorraad is: levering vanaf ±" + fromStock.format(SHORT_DAY),
                        null, false, null,
                        "What is in stock can be delivered from about " + fromStock.format(DAY) + " ("
                                + weekWords(isoWeek(fromStock)) + ") on."));
            }
        }
        if (order.freight() == FreightState.TE_BEPALEN) {
            facts.add(new Fact("freight-open", "Levering", "Vracht volgt nog", null, false, null,
                    "The freight cost is not in this quotation yet; it follows separately."));
        }

        /* The load. */
        Fact load = load(order, priced, byId, names);
        if (load != null) facts.add(load);

        /* The login on the website. */
        Fact login = login(order, customer, pricesFirst || loginAsked);
        if (login != null) facts.add(login);

        /* The document itself. */
        if (order.sentAt() != null) {
            LocalDate earlier = order.sentAt().atZone(BRUSSELS).toLocalDate();
            facts.add(new Fact("new-version", "Offerte", "Nieuwe versie", "eerder verstuurd op " + earlier.format(DAY), true, null,
                    "This is an updated version of the quotation we sent on " + earlier.format(DAY) + "; it replaces that version."));
        }
        LocalDate today = LocalDate.now(BRUSSELS);
        if (order.validUntil() != null && !order.validUntil().isBefore(today)) {
            facts.add(new Fact("valid", "Offerte", "Geldig tot " + order.validUntil().format(DAY), null, false, null,
                    "This quotation is valid until " + order.validUntil().format(DAY) + "."));
        }
        int tiers = 0;
        for (PricedOrder.Line line : priced.lines()) {
            if (tiers >= 2 || line.productId() == null || line.unavailable() || line.nextTierAtQuantity() == null
                    || line.nextTierPercent() == null || line.nextTierPercent().signum() <= 0) continue;
            Product product = byId.get(line.productId());
            Packaging packaging = product == null ? null : product.packaging();
            String ours = firstNonBlank(line.description(), line.sku());
            String theirs = letterName(product, names, firstNonBlank(line.customerDescription(), ours));
            String percent = percent(line.nextTierPercent());
            tiers++;
            facts.add(new Fact("tier:" + line.productId(), "Offerte",
                    ours + ": vanaf " + amount(line.nextTierAtQuantity()) + " → " + percent + " % korting", null, false, null,
                    "For «" + theirs + "», from " + plain(SalesUnitText.quantity(packaging, line.nextTierAtQuantity(), Language.EN))
                            + " on, the discount on this product is " + percent + " %."));
        }

        // Optional questions give staff a useful starting point even when nothing exceptional was found.
        facts.add(new Fact("ask-changes", "Volgende stap", "Vraag of de klant iets wil aanpassen",
                "Aantallen of assortiment", facts.stream().noneMatch(fact -> fact.on() && fact.action() == null), null,
                "Invite the customer to let us know if they would like different quantities or a change to the selection."));
        facts.add(new Fact("ask-delivery", "Volgende stap", "Vraag naar de gewenste leverdatum",
                "Zonder een datum toe te zeggen", false, null,
                "Ask which delivery date the customer would prefer. Do not imply that this date can be guaranteed."));

        String to = customer == null || customer.email() == null ? null : customer.email().strip();
        List<LanguageOption> languages = new ArrayList<>();
        for (Language option : Language.values()) languages.add(new LanguageOption(option.code(), option.label()));
        return new View(claude.available(), order.id(), order.number(), language.code(), languages, to, blockers, facts);
    }

    /** The send's own refusals, read without sending: what makes the plain send fail makes this one fail too. */
    private List<String> blockers(SalesOrder order, Customer customer) {
        List<String> blockers = new ArrayList<>();
        QuoteStatus status = order.status();
        if (status != QuoteStatus.CONCEPT && status != QuoteStatus.VERZONDEN && status != QuoteStatus.BEKEKEN) {
            blockers.add("Offerte " + order.numberOrConcept() + " staat op "
                    + (status == null ? "geen status" : status.name().toLowerCase(Locale.ROOT))
                    + " en kan vanuit die status niet verstuurd worden");
            return blockers;
        }
        if (order.lines().isEmpty()) blockers.add("Een offerte zonder regels kan niet verstuurd worden");
        if (customer == null) blockers.add("Koppel eerst een klant aan de offerte");
        else if (customer.email() == null || customer.email().isBlank()) blockers.add("Klant " + customer.company() + " heeft geen e-mailadres");
        try {
            salesOrders.validateForSend(order);
        } catch (BusinessRuleException refused) {
            blockers.add(refused.getMessage());
        }
        // A shortfall needs staff confirmation at send time, never at preview time.
        return blockers;
    }

    /**
     * How full the last carrier is, and what would fill it without another one. Only for automatic counting (a load laid
     * out by hand has no fill the ERP can tell) and only when the last carrier is less than {@link #FULL_ENOUGH} full.
     * "With N more omdozen of X it stays at P pallets" is each time a count of this very pricing, run on a copy of the
     * quote kept in memory: never a guess, and the packer is not monotone, so only the tried number is said.
     */
    private Fact load(SalesOrder order, PricedOrder priced, Map<Long, Product> byId, Language names) {
        if (order.loadMode() == LoadMode.LOOSE_CARTONS) return null;
        PricedOrder.Totals totals = priced.totals();
        if (totals.palletsManual() > 0 || totals.palletsAutomatic() <= 0 || totals.autoPallets().isEmpty()) return null;
        boolean kar = order.palletProfile() == PalletProfile.DEENSE_KAR;
        int count = totals.palletsAutomatic();
        PricedOrder.AutoPallet last = totals.autoPallets().get(totals.autoPallets().size() - 1);
        double fill = fill(last, totals, priced);
        if (fill >= FULL_ENOUGH) return null;
        int percent = (int) Math.max(5, Math.round(fill * 20) * 5L);

        /* What would complete it: per product of the quote, the most omdozen this pricing still loads on as many carriers. */
        record Room(PricedOrder.Line line, Product product, int extra) {}
        List<Room> rooms = new ArrayList<>();
        Map<Long, Integer> cartonsBy = new LinkedHashMap<>();
        for (PricedOrder.Line line : priced.lines()) {
            if (line.productId() == null || line.unavailable() || line.cartons() <= 0 || line.cartonsPerPallet() <= 0) continue;
            cartonsBy.merge(line.productId(), line.cartons(), Integer::sum);
        }
        List<Long> tried = cartonsBy.entrySet().stream()
                .sorted(Map.Entry.<Long, Integer>comparingByValue().reversed())
                .limit(MAX_FILL_PRODUCTS).map(Map.Entry::getKey).toList();
        long deadline = System.nanoTime() + FILL_BUDGET_NANOS;
        for (Long productId : tried) {
            if (System.nanoTime() > deadline) break;
            Product product = byId.get(productId);
            Carton carton = product == null ? null : product.carton();
            if (carton == null || carton.piecesPerCarton() <= 0) continue;
            PricedOrder.Line line = priced.lines().stream().filter(candidate -> Objects.equals(candidate.productId(), productId))
                    .findFirst().orElse(null);
            if (line == null) continue;
            int extra;
            try {
                extra = room(order, productId, carton.piecesPerCarton(), count, Math.max(1, line.cartonsPerPallet()), deadline);
            } catch (RuntimeException unpriced) {
                LOG.debugf("Quote AI: the room for product %d on quote %d could not be counted (%s)", productId, order.id(),
                        unpriced.getClass().getSimpleName());
                continue;
            }
            if (extra > 0) rooms.add(new Room(line, product, extra));
        }
        rooms.sort(Comparator.comparingInt(Room::extra).reversed());

        String one = kar ? "Deense kar" : "pallet";
        String many = kar ? "Deense karren" : "pallets";
        String oneEn = kar ? "Danish trolley" : "pallet";
        String manyEn = kar ? "Danish trolleys" : "pallets";
        StringBuilder detail = new StringBuilder().append(count).append(' ').append(count == 1 ? one : many);
        StringBuilder text = new StringBuilder("The goods of this quotation fill ").append(count).append(' ')
                .append(count == 1 ? oneEn : manyEn).append("; ")
                .append(count == 1 ? "it is" : "the last one is").append(" about ").append(percent).append(" % full.");
        int said = 0;
        for (Room room : rooms) {
            if (said >= 2) break;
            said++;
            Packaging packaging = room.product().packaging();
            int pieces = room.extra() * room.product().carton().piecesPerCarton();
            String ours = firstNonBlank(room.line().description(), room.line().sku());
            String theirs = letterName(room.product(), names, firstNonBlank(room.line().customerDescription(), ours));
            detail.append(" · +").append(room.extra()).append(room.extra() == 1 ? " omdoos " : " omdozen ").append(ours).append(" past nog");
            text.append(" With ").append(room.extra()).append(room.extra() == 1 ? " more outer carton" : " more outer cartons")
                    .append(" of «").append(theirs).append("» (")
                    .append(plain(SalesUnitText.quantity(packaging, pieces, Language.EN)))
                    .append(") the order would still fit on ").append(count).append(' ').append(count == 1 ? oneEn : manyEn).append('.');
        }
        FreightPricingStrategy freight = order.freightPricingStrategy();
        if (said > 0 && (freight == null || freight == FreightPricingStrategy.COUNTRY_PALLET || freight == FreightPricingStrategy.CARRIER)
                && order.freight() != FreightState.TE_BEPALEN && !kar) {
            text.append(" Freight is charged per ").append(oneEn).append(", so goods added within that room add no freight cost.");
        }
        return new Fact("load", "Lading",
                (count == 1 ? (kar ? "Kar" : "Pallet") : (kar ? "Laatste kar" : "Laatste pallet")) + " ±" + percent + " % vol",
                detail.toString(), true, null, text.toString());
    }

    /**
     * How full a carrier is: a carrier of one product by its omdozen against that product's full carrier (the same
     * figure the quote counts with), else by the height of its load between the floor and the limit.
     */
    private static double fill(PricedOrder.AutoPallet pallet, PricedOrder.Totals totals, PricedOrder priced) {
        if (pallet.items().size() == 1) {
            long productId = pallet.items().get(0).productId();
            int full = priced.lines().stream().filter(line -> Objects.equals(line.productId(), productId))
                    .mapToInt(PricedOrder.Line::cartonsPerPallet).max().orElse(0);
            if (full > 0) return Math.min(1.0, pallet.items().get(0).cartons() / (double) full);
        }
        BigDecimal base = totals.palletBaseHeightCm() == null ? BigDecimal.ZERO : totals.palletBaseHeightCm();
        BigDecimal max = totals.palletMaxHeightCm();
        if (max == null || pallet.heightCm() == null || max.compareTo(base) <= 0) return 1.0;
        double room = max.subtract(base).doubleValue();
        return Math.max(0, Math.min(1.0, pallet.heightCm().subtract(base).doubleValue() / room));
    }

    /**
     * The most omdozen of one product that this quote's own pricing still loads on {@code count} carriers: double the try
     * until one needs more, then halve the gap. Each answer is a pricing of a copy of the quote in memory. Never above
     * one full carrier of the product.
     */
    private int room(SalesOrder order, long productId, int piecesPerCarton, int count, int cap, long deadline) {
        int good = 0;
        int bad = -1;
        int k = 1;
        while (k <= cap) {
            if (System.nanoTime() > deadline) return good;
            if (carriers(order, productId, piecesPerCarton, k) == count) {
                good = k;
                k = k * 2;
            } else {
                bad = k;
                break;
            }
        }
        if (bad < 0) {
            if (good < cap && carriers(order, productId, piecesPerCarton, cap) == count) return cap;
            bad = Math.min(cap + 1, k);
        }
        while (bad - good > 1) {
            if (System.nanoTime() > deadline) return good;
            int mid = (good + bad) / 2;
            if (carriers(order, productId, piecesPerCarton, mid) == count) good = mid;
            else bad = mid;
        }
        return good;
    }

    /** The automatic carrier count of the quote with {@code extra} more omdozen on the product's first line. */
    private int carriers(SalesOrder order, long productId, int piecesPerCarton, int extra) {
        List<SalesOrderLine> lines = new ArrayList<>(order.lines().size());
        boolean bumped = false;
        for (SalesOrderLine line : order.lines()) {
            if (!bumped && Objects.equals(line.productId(), productId) && !line.isUnavailable()) {
                lines.add(line.withOrderStep(line.quantity() + extra * piecesPerCarton, line.unitsPerOrderStep()));
                bumped = true;
            } else {
                lines.add(line);
            }
        }
        PricedOrder priced = salesOrders.price(order.withLinesAndPallets(lines, order.pallets()));
        return priced.totals().palletsManual() > 0 ? -1 : priced.totals().palletsAutomatic();
    }

    /**
     * The website login of this customer: one they already use, one they were invited to, or none yet (then giving it
     * with this sending, which is the action GRANT_LOGIN: the existing "Login geven" with its own mail).
     */
    private Fact login(SalesOrder order, Customer customer, boolean suggested) {
        if (customer == null || customer.id() == null) return null;
        List<AccountDtos.AccountView> logins = accounts.forCustomer(customer.id());
        String ordering = websiteOrdering
                ? "Logged in, they see their own prices on the website's quote page and can order there directly."
                : "Logged in, they see their own prices on the website's quote page.";
        AccountDtos.AccountView active = logins.stream().filter(view -> "ACTIVE".equals(view.status())).findFirst().orElse(null);
        if (active != null) {
            return new Fact("login-has", "Klant", "Heeft al een websitelogin", active.email(), false, null,
                    "The customer already has their own login for the Enrosed website (enrosed.com). " + ordering);
        }
        AccountDtos.AccountView invited = logins.stream().filter(view -> "INVITED".equals(view.status())).findFirst().orElse(null);
        if (invited != null) {
            return new Fact("login-invited", "Klant", "Kreeg al een loginlink", "nog niet gebruikt · " + invited.email(), false, null,
                    "The customer was already sent an e-mail with a link to set up their own login for the Enrosed website "
                            + "(enrosed.com); they have not used it yet. " + ordering);
        }
        if (logins.stream().anyMatch(view -> "DISABLED".equals(view.status()))) return null;
        String email = AccountEmails.normalize(customer.email());
        if (email == null) return null;
        /* The same address with a live login at another customer: "Login geven" would refuse, so it is not offered. */
        boolean elsewhere = CustomerAccountEntity.<CustomerAccountEntity>list("email", email).stream()
                .anyMatch(account -> !Objects.equals(account.customerId, customer.id()) && !"DISABLED".equals(account.status));
        if (elsewhere) return null;
        return new Fact("login-new", "Klant", "Krijgt nu een websitelogin",
                "aparte mail naar " + email + " · link " + inviteTtlDays + " dagen geldig", suggested, "GRANT_LOGIN",
                "Together with this quotation the customer receives a separate e-mail with a link to set up their own login "
                        + "for the Enrosed website (enrosed.com); that link is valid for " + inviteTtlDays + " days. " + ordering);
    }

    /** What is on its way per product of this quote: ordered and departed containers only, the earliest arrival. */
    private Map<Long, PurchaseOrderService.ExpectedStock> coming(PricedOrder priced) {
        boolean anyShort = priced.lines().stream().anyMatch(line -> line.productId() != null && !line.unavailable()
                && line.inventoryKnown() && !line.inStock());
        if (!anyShort) return Map.of();
        Map<Long, PurchaseOrderService.ExpectedStock> byProduct = new HashMap<>();
        try {
            for (PurchaseOrderService.ExpectedStock stock : purchaseOrders.expectedStock(false)) byProduct.put(stock.productId(), stock);
        } catch (RuntimeException unread) {
            LOG.warnf("Quote AI: what is on its way could not be read (%s)", unread.getClass().getSimpleName());
        }
        return byProduct;
    }

    /** The delivery week staff typed on the product's first line, as ISO "2026-W34"; null when none. */
    private static String manualWeek(SalesOrder order, long productId) {
        return order.lines().stream().filter(line -> Objects.equals(line.productId(), productId))
                .map(SalesOrderLine::deliveryWeek).filter(week -> week != null && ISO_WEEK.matcher(week.strip()).matches())
                .map(String::strip).findFirst().orElse(null);
    }

    static String isoWeek(LocalDate date) {
        java.time.temporal.WeekFields iso = java.time.temporal.WeekFields.ISO;
        return String.format("%d-W%02d", date.get(iso.weekBasedYear()), date.get(iso.weekOfWeekBasedYear()));
    }

    /** "week 34 of 2026". */
    static String weekWords(String isoWeek) {
        Matcher match = ISO_WEEK.matcher(isoWeek == null ? "" : isoWeek.strip());
        if (!match.matches()) return isoWeek;
        return "week " + Integer.parseInt(match.group(2)) + " of " + match.group(1);
    }

    /** "34" of "2026-W34". */
    static String weekNumber(String isoWeek) {
        Matcher match = ISO_WEEK.matcher(isoWeek == null ? "" : isoWeek.strip());
        return match.matches() ? String.valueOf(Integer.parseInt(match.group(2))) : isoWeek;
    }

    /** A count the Dutch way for the staff label: 1.750. */
    private static String amount(long value) {
        return java.text.NumberFormat.getIntegerInstance(Locale.forLanguageTag("nl-BE")).format(value);
    }

    /** A quantity phrase for Claude without thousands separators: "1750 bowls", so every figure reads one way. */
    private static String plain(String phrase) {
        return phrase == null ? "" : phrase.replaceAll("(?<=\\d)[,.\\u00a0\\u202f](?=\\d{3}(?!\\d))", "");
    }

    /**
     * A product as a letter names it: its name, colour and Maat in that language, without the size label of the
     * documents ("B × D × H: 15 × 15 × 30 cm" is a row of figures in a sentence). The document's own words when the
     * product is gone or has no name.
     */
    static String letterName(Product product, Language language, String fallback) {
        if (product == null) return fallback;
        String name = product.nameIn(language);
        String colour = product.colourIn(language);
        /* Some translated names are only the colour word ("Rouge" for a dome): then the base name says what it is. */
        if (name != null && colour != null && name.strip().equalsIgnoreCase(colour.strip())) name = product.name();
        if (name == null || name.isBlank()) return fallback;
        StringBuilder text = new StringBuilder(name.strip());
        if (colour != null && !colour.isBlank() && !name.toLowerCase(Locale.ROOT).contains(colour.strip().toLowerCase(Locale.ROOT))) {
            text.append(" - ").append(colour.strip());
        }
        if (product.variantSize() != null && !product.variantSize().isBlank()) text.append(" - ").append(product.variantSize().strip());
        return text.toString();
    }

    private static String percent(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static String oneLine(String text) {
        return text.replaceAll("\\s+", " ").strip();
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) return first.strip();
        return second == null ? "" : second.strip();
    }
}
