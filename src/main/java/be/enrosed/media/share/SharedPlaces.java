package be.enrosed.media.share;

import be.enrosed.shared.DocumentFormat;
import be.enrosed.sourcing.domain.PurchaseDocument;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Where a shared document belongs, and how sure the server is (Gedeeld, 2026-12-18). Claude only describes; this
 * plain code decides from the server's own records:
 * - exact evidence: a container or B/L number of a PO, one of its purchase invoice numbers, its PO number together with
 *   its supplier (a PO number alone, as an instruction in a file could write it, is never enough); a cost's reference
 *   equal to the printed invoice number; a product's SKU or a valid EAN; a customer's VAT number, e-mail or phone;
 * - strong evidence: the PO's supplier when that supplier has one open or recent PO, the container Claude chose from
 *   the offered list, the amount within € 0,02 with the same party within 60 days, the catalogue keys Claude chose,
 *   an offered folder.
 * HIGH: exactly one place with exact evidence that fits the kind. MEDIUM: strong evidence (the line ends with "?").
 * LOW: nothing, or two places with exact evidence (both shown): no default place. At most 3 alternatives. The Dutch
 * `line` (at most 48 characters) and `why` (at most 40) are written here, so the app and the web say the same.
 */
final class SharedPlaces {
    private SharedPlaces() {}

    static final int MAX_LINE = 48;
    static final int MAX_WHY = 40;
    private static final int MAX_ALTERNATIVES = 3;
    private static final BigDecimal TOLERANCE = new BigDecimal("0.02");
    private static final Locale NL = Locale.forLanguageTag("nl-BE");
    private static final String[] MONTHS = {"jan", "feb", "mrt", "apr", "mei", "jun", "jul", "aug", "sep", "okt", "nov", "dec"};

    /* ------------------------------------------------------------------ what the server knows */

    /**
     * `invoices`: purchase invoice number to whether it has its file; `payees`: the same numbers to who sent them
     * (SUPPLIER, LOGISTICS, ...); `documents`: the dossier's files per kind, outside payments (addDocument's count).
     */
    record Po(long id, String number, String alias, Long supplierId, String supplier, String status, List<String> references,
              LocalDate shipped, LocalDate arrival, boolean offered, Map<String, Boolean> invoices, Map<String, String> payees,
              Map<String, Integer> documents) {
        String label() {
            return alias == null || alias.isBlank() ? number : number + " · " + alias.strip();
        }
    }

    record Cost(long id, LocalDate date, String party, String description, BigDecimal incl, String reference, boolean hasFile) {
        String label() {
            return label(MAX_LINE);
        }

        /**
         * "kost LINC & PARTNERS NV · 4 mei" within `room` characters: the party is cut to leave the date whole, and
         * the date goes when the party would keep fewer than 8 letters (a line never ends in half a date).
         */
        String label(int room) {
            String who = party == null || party.isBlank() ? description : party;
            who = SharedReadingPrompt.cut(who == null ? "" : who.strip(), 26);
            String when = date == null ? "" : " · " + shortDate(date);
            int left = room - "kost ".length() - when.length();
            if (who.codePointCount(0, who.length()) <= left) return "kost " + who + when;
            if (left >= 8) return "kost " + SharedReadingPrompt.cut(who, left) + when;
            return "kost " + SharedReadingPrompt.cut(who, room - "kost ".length());
        }
    }

    record Product(long id, String key, String sku, String name, String colour, String family, Set<String> eans) {
        String label() {
            String base = name == null ? sku : name.strip();
            return colour == null || colour.isBlank() ? base : base + " " + colour.strip().toLowerCase(Locale.ROOT);
        }
    }

    record Customer(long id, String label, String vat, String email, String phone) {}

    record Supplier(long id, String name, String country) {}

    record Folder(long id, String path) {}

    /** Our own name and VAT number, and the numbers of our own quotes and invoices. */
    record Own(String name, String legalName, String vat, String address, Set<String> numbers) {}

    record World(List<Po> orders, List<Cost> costs, List<Product> products, List<Customer> customers, List<Supplier> suppliers,
                 List<Folder> folders, Own own, LocalDate today) {
        Po po(String number) {
            for (Po po : orders) if (po.number() != null && po.number().equalsIgnoreCase(number)) return po;
            return null;
        }

        List<Po> offered() {
            return orders.stream().filter(Po::offered).toList();
        }
    }

    /* ------------------------------------------------------------------ one document, checked */

    /**
     * One document as the server takes it: Claude's description after SharedChecks, and what the server read itself.
     * `haystack` is the text the numbers are looked for in: the text layer, or for photos and scans what Claude read.
     */
    record Doc(String kind, String kindConfidence, String title, String issuer, String issuerKnownAs, String issuerVat,
               String documentNumber, LocalDate documentDate, List<String> numbers, BigDecimal total, String currency,
               String containerOrder, List<Long> productIds, Long folderId, List<String> phones, String notes,
               String haystack, boolean textLayer, Set<String> containers, Set<String> eans, Set<String> emails,
               Set<String> vatNumbers, boolean pictures, boolean aiRead, String fileName, boolean quotable) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Target(String type, Long id, String label, List<Long> ids) {}

    /** One choice: the proposal (choice 0) or an alternative. Only FILE choices can be accepted with one tap. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Choice(int choice, String action, String line, String why, Target target, String documentKind, Boolean asPdf,
                  String documentLabel) {
        Choice numbered(int number) {
            return new Choice(number, action, line, why, target, documentKind, asPdf, documentLabel);
        }
    }

    record CustomerHint(long id, String label) {}

    record Decision(String kind, String certainty, Choice proposal, List<Choice> alternatives, CustomerHint customer) {}

    /* ------------------------------------------------------------------ the decision */

    private record Place(String type, long id, String why, boolean exact) {}

    /** The why of a container invoice's number without its party (the line then asks). */
    private static final String SAME_NUMBER = "zelfde factuurnummer";

    static Decision decide(World world, Doc doc) {
        String kind = doc.kind();
        /*
         * Our own quote or invoice. HIGH only by one of our own numbers as its number (checked against the text for a
         * file with text). Claude's kind alone, or our VAT number as the issuer (SharedChecks keeps that only with the
         * kind OWN_DOCUMENT: our number is printed on every invoice to us), only asks: MEDIUM, the line ends with "?".
         */
        String ownNumber = ownNumber(world, doc);
        if (ownNumber != null) {
            String word = ownNumber.toUpperCase(Locale.ROOT).startsWith("F") ? "factuur"
                    : ownNumber.toUpperCase(Locale.ROOT).startsWith("C") ? "creditnota" : "offerte";
            String line = "Eigen " + word + " " + ownNumber + " · niet nodig";
            return new Decision("OWN_DOCUMENT", "HIGH", choice("ASIDE", line, "ons eigen document", null, null, false, null), List.of(), null);
        }
        if ("OWN_DOCUMENT".equals(kind)) {
            return new Decision("OWN_DOCUMENT", "MEDIUM", choice("ASIDE", line("Eigen document · niet nodig", true), "AI: ons eigen document", null, null, false, null),
                    List.of(), null);
        }
        boolean aiSure = doc.aiRead() && !"LOW".equals(doc.kindConfidence());
        return switch (kind) {
            case "PROFORMA_INVOICE", "PACKING_LIST", "BILL_OF_LADING", "CUSTOMS", "INSPECTION_REPORT", "PAYMENT_PROOF" -> dossier(world, doc, aiSure);
            case "COMMERCIAL_INVOICE" -> commercial(world, doc, aiSure);
            case "SUPPLIER_INVOICE", "RECEIPT" -> invoice(world, doc, aiSure);
            case "CREDIT_NOTE" -> new Decision(kind, sure(doc), choice("BOOK", "Creditnota boeken", null, null, null, doc.pictures(), null), List.of(), null);
            /* Offerte uit tekst reads the file, or the server's text of it (GET /{id}/text); for anything else he chooses. */
            case "CUSTOMER_ORDER" -> doc.quotable()
                    ? new Decision(kind, sure(doc), choice("QUOTE", "Offerte maken", null, null, null, false, null), List.of(), customer(world, doc))
                    : new Decision(kind, "LOW", choice("CHOOSE", "Kies waar het hoort", null, null, null, false, null), List.of(), customer(world, doc));
            case "PRODUCT_PHOTO", "LABEL_ARTWORK" -> products(world, doc, aiSure);
            case "ID_DOCUMENT" -> {
                List<Choice> alternatives = new ArrayList<>();
                if (doc.folderId() != null) alternatives.add(folderChoice(world, doc.folderId(), false, false));
                yield new Decision(kind, "LOW", choice("CHOOSE", "Kies een map", null, null, null, false, null), numbered(alternatives), null);
            }
            default -> {
                boolean paper = "CONTRACT".equals(kind);
                if (doc.folderId() != null) {
                    yield new Decision(kind, "MEDIUM", folderChoice(world, doc.folderId(), true, paper && doc.pictures()), List.of(), null);
                }
                yield new Decision(kind, "LOW", choice("CHOOSE", "Kies waar het hoort", null, null, null, false, null), List.of(), null);
            }
        };
    }

    /** Proforma, packing list, B/L, customs, inspection report, payment proof: into the PO's dossier. */
    private static Decision dossier(World world, Doc doc, boolean aiSure) {
        String kind = doc.kind();
        String documentKind = switch (kind) {
            case "INSPECTION_REPORT" -> "OTHER";
            default -> kind;
        };
        String label = "INSPECTION_REPORT".equals(kind) ? "Inspectierapport" : null;
        List<Place> places = poPlaces(world, doc);
        return poDecision(world, doc, places, aiSure, place -> fileOnPo(world, place, documentKind, label, doc.pictures()),
                "PAYMENT_PROOF".equals(kind) ? "Kies waar het hoort" : SharedChecks.kindLabel(kind) + " · kies de container");
    }

    private static Decision commercial(World world, Doc doc, boolean aiSure) {
        Decision booked = alreadyBooked(world, doc);
        if (booked != null) return booked;
        List<Place> places = poPlaces(world, doc);
        Decision decision = poDecision(world, doc, places, aiSure, place -> {
            Po po = po(world, place.id());
            return choice("BOOK", "Boeken · " + po.number(), place.why(), poTarget(po), "COMMERCIAL_INVOICE", doc.pictures(), null);
        }, "Boeken" + amount(doc));
        if (decision.proposal() != null && decision.proposal().target() != null) {
            List<Choice> alternatives = new ArrayList<>();
            Po po = po(world, decision.proposal().target().id());
            alternatives.add(new Choice(0, "FILE", "Alleen in dossier", "zonder te boeken", poTarget(po), "COMMERCIAL_INVOICE", doc.pictures(), null));
            alternatives.addAll(decision.alternatives());
            return new Decision(decision.kind(), decision.certainty(), decision.proposal(), numbered(alternatives), null);
        }
        return decision;
    }

    /** A supplier's invoice or a receipt: booked, unless it belongs to a cost that has no file yet. */
    private static Decision invoice(World world, Doc doc, boolean aiSure) {
        Decision booked = alreadyBooked(world, doc);
        if (booked != null) return booked;
        String kind = doc.kind();
        List<Cost> exact = new ArrayList<>();
        List<Cost> strong = new ArrayList<>();
        Map<Long, String> reasons = new LinkedHashMap<>();
        for (Cost cost : world.costs()) {
            if (cost.hasFile()) continue;
            Match match = referenceMatch(doc, cost);
            if (match == Match.SAME_PARTY) exact.add(cost);
            else if (amountMatches(doc, cost)) {
                strong.add(cost);
                reasons.put(cost.id(), "bedrag en partij kloppen");
            } else if (match == Match.NUMBER_ONLY) {
                strong.add(cost);
                reasons.put(cost.id(), "factuurnummer klopt");
            }
        }
        if (exact.size() == 1 || (exact.isEmpty() && strong.size() == 1)) {
            Cost cost = exact.isEmpty() ? strong.get(0) : exact.get(0);
            boolean high = !exact.isEmpty() && aiSure;
            Choice proposal = choice("FILE", line("Bij " + cost.label(MAX_LINE - "Bij ".length() - 1), !high),
                    exact.isEmpty() ? reasons.get(cost.id()) : "factuurnummer en partij kloppen",
                    new Target("COMPANY_COST", cost.id(), cost.label(), null), null, doc.pictures(), null);
            List<Choice> alternatives = List.of(choice("BOOK", "Toch apart boeken" + amount(doc), null, null, null, doc.pictures(), null));
            return new Decision(kind, high ? "HIGH" : "MEDIUM", proposal, numbered(alternatives), null);
        }
        /* A forwarder's or inspector's invoice for a container (esta): booked on that PO. */
        List<Place> all = poPlaces(world, doc);
        List<Place> places = all.stream().filter(Place::exact).toList();
        if (places.size() == 1) {
            Po po = po(world, places.get(0).id());
            Choice proposal = choice("BOOK", line("Boeken · " + po.number(), !aiSure), places.get(0).why(), poTarget(po), "INVOICE", doc.pictures(), null);
            List<Choice> alternatives = List.of(choice("BOOK", "Boeken als kost" + amount(doc), null, null, null, doc.pictures(), null));
            return new Decision(kind, aiSure ? "HIGH" : "MEDIUM", proposal, numbered(alternatives), null);
        }
        /* The number of a container invoice without its party: it only asks. */
        List<Place> sameNumber = all.stream().filter(place -> SAME_NUMBER.equals(place.why())).toList();
        if (places.isEmpty() && sameNumber.size() == 1) {
            Po po = po(world, sameNumber.get(0).id());
            Choice proposal = choice("BOOK", line("Boeken · " + po.number(), true), SAME_NUMBER, poTarget(po), "INVOICE", doc.pictures(), null);
            List<Choice> alternatives = List.of(choice("BOOK", "Boeken als kost" + amount(doc), null, null, null, doc.pictures(), null));
            return new Decision(kind, "MEDIUM", proposal, numbered(alternatives), null);
        }
        return new Decision(kind, sure(doc), choice("BOOK", line("Boeken" + amount(doc), !aiSure), null, null, null, doc.pictures(), null),
                List.of(), null);
    }

    private static Decision products(World world, Doc doc, boolean aiSure) {
        String kind = doc.kind();
        Set<Long> exact = new LinkedHashSet<>();
        for (Product product : world.products()) {
            if (product.sku() != null && product.sku().length() >= 4 && whole(doc.haystack(), product.sku())) exact.add(product.id());
            for (String ean : doc.eans()) if (product.eans().contains(ean)) exact.add(product.id());
        }
        Set<Long> chosen = new LinkedHashSet<>(exact.isEmpty() ? doc.productIds() : exact);
        if (!chosen.isEmpty()) {
            List<Long> ids = chosen.stream().limit(10).toList();
            boolean high = !exact.isEmpty() && aiSure;
            String label = ids.size() == 1 ? product(world, ids.get(0)).label() : ids.size() + " producten";
            Choice proposal = choice("FILE", line("Bij " + label, !high), exact.isEmpty() ? "AI herkent het product" : "artikelcode klopt",
                    new Target("PRODUCT", ids.get(0), label, ids), null, false, null);
            return new Decision(kind, high ? "HIGH" : "MEDIUM", proposal, List.of(), null);
        }
        if ("PRODUCT_PHOTO".equals(kind)) {
            /* Goods photos of one container: one PDF "Inspectiefoto's" in that PO's dossier. */
            List<Place> places = poPlaces(world, doc);
            if (!places.isEmpty()) {
                return poDecision(world, doc, places, aiSure, place -> {
                    Po po = po(world, place.id());
                    return choice("FILE", "Bij " + po.number() + " · inspectiefoto's", place.why(), poTarget(po), "OTHER", true, "Inspectiefoto's");
                }, "Kies waar het hoort");
            }
        }
        return new Decision(kind, "LOW", choice("CHOOSE", "Kies het product", null, null, null, false, null), List.of(), null);
    }

    /** HIGH, MEDIUM or LOW over PO places; `make` writes the choice for one PO. */
    private static Decision poDecision(World world, Doc doc, List<Place> places, boolean aiSure,
                                       java.util.function.Function<Place, Choice> make, String lowLine) {
        List<Place> exact = places.stream().filter(Place::exact).toList();
        List<Place> strong = places.stream().filter(place -> !place.exact()).toList();
        List<Choice> alternatives = new ArrayList<>();
        Choice proposal;
        String certainty;
        if (exact.size() == 1) {
            certainty = aiSure ? "HIGH" : "MEDIUM";
            proposal = make.apply(exact.get(0));
            for (Place place : strong) alternatives.add(make.apply(place));
        } else if (exact.size() > 1) {
            certainty = "LOW";
            proposal = choice("CHOOSE", lowLine, "meerdere containers passen", null, null, false, null);
            for (Place place : exact) alternatives.add(make.apply(place));
        } else if (!strong.isEmpty()) {
            certainty = "MEDIUM";
            proposal = make.apply(strong.get(0));
            for (Place place : strong.subList(1, strong.size())) alternatives.add(make.apply(place));
        } else {
            certainty = "LOW";
            proposal = choice("CHOOSE", lowLine, null, null, null, false, null);
        }
        if ("MEDIUM".equals(certainty) && proposal.target() != null) proposal = withLine(proposal, line(proposal.line(), true));
        /* A dossier that already holds the most of this kind would refuse his one tap: then it only asks, and says why. */
        String full = full(world, proposal);
        if (full != null) {
            certainty = "MEDIUM";
            proposal = asked(proposal, full);
        }
        /* Other open containers of the same supplier, so a wrong guess is one tap away. */
        Set<Long> shown = new LinkedHashSet<>();
        if (proposal.target() != null) shown.add(proposal.target().id());
        for (Choice alternative : alternatives) if (alternative.target() != null) shown.add(alternative.target().id());
        Long supplierId = supplierOf(world, proposal, alternatives);
        if (supplierId != null) {
            for (Po po : world.offered()) {
                if (alternatives.size() >= MAX_ALTERNATIVES) break;
                if (!supplierId.equals(po.supplierId()) || shown.contains(po.id())) continue;
                Choice other = make.apply(new Place("PO", po.id(), "zelfde leverancier", false));
                alternatives.add(other);
                shown.add(po.id());
            }
        }
        return new Decision(doc.kind(), certainty, proposal, numbered(alternatives), null);
    }

    /**
     * "al 5 keer Packing list" when filing this choice on its PO would pass addDocument's limit (5 a kind, 10 for the
     * invoice kinds, payment proofs of a payment apart), else null.
     */
    private static String full(World world, Choice choice) {
        if (!"FILE".equals(choice.action()) || choice.target() == null || !"PURCHASE_ORDER".equals(choice.target().type())) return null;
        PurchaseDocument.Kind kind;
        try {
            kind = choice.documentKind() == null ? PurchaseDocument.Kind.OTHER : PurchaseDocument.Kind.valueOf(choice.documentKind());
        } catch (IllegalArgumentException unknown) {
            return null;
        }
        Po po = po(world, choice.target().id());
        int count = po.documents().getOrDefault(kind.name(), 0);
        if (count < dossierMost(kind)) return null;
        return fullWhy(count, kind);
    }

    /** The most files of one kind a PO dossier holds, as PurchaseOrderService.addDocument counts (payment proofs apart). */
    static int dossierMost(PurchaseDocument.Kind kind) {
        boolean invoiceFile = kind == PurchaseDocument.Kind.COMMERCIAL_INVOICE || kind == PurchaseDocument.Kind.INVOICE
                || kind == PurchaseDocument.Kind.PROFORMA_INVOICE;
        return invoiceFile ? 10 : 5;
    }

    /** Why a FILE proposal on a full dossier only asks: "al 5 keer Packing list". */
    static String fullWhy(long count, PurchaseDocument.Kind kind) {
        return SharedReadingPrompt.cut("al " + count + " keer " + kind.dutchLabel(), MAX_WHY);
    }

    /** The same choice as a question (MEDIUM): the line ends with "?" and `why` says why. */
    static Choice asked(Choice choice, String why) {
        return new Choice(choice.choice(), choice.action(), line(choice.line(), true), why, choice.target(), choice.documentKind(),
                choice.asPdf(), choice.documentLabel());
    }

    private static Long supplierOf(World world, Choice proposal, List<Choice> alternatives) {
        Choice first = proposal.target() != null ? proposal : alternatives.isEmpty() ? null : alternatives.get(0);
        if (first == null || first.target() == null || !"PURCHASE_ORDER".equals(first.target().type())) return null;
        Po po = po(world, first.target().id());
        return po == null ? null : po.supplierId();
    }

    /**
     * Every PO the document points at, with its strongest evidence. A container invoice's number counts only as the
     * document's own number: exact with its party (sameOrderParty), a question without it, nothing from another party.
     */
    private static List<Place> poPlaces(World world, Doc doc) {
        Map<Long, Place> found = new LinkedHashMap<>();
        Map<Long, Place> numberOnly = new LinkedHashMap<>();
        Long issuerSupplier = supplierOfIssuer(world, doc);
        /* In a file with text the supplier is exact evidence only when its name stands in that text, not only in the answer. */
        boolean supplierPrinted = issuerSupplier != null && (!doc.textLayer() || world.suppliers().stream()
                .anyMatch(supplier -> supplier.id() == issuerSupplier && !key(supplier.name()).isBlank()
                        && (" " + letters(doc.haystack()) + " ").contains(" " + key(supplier.name()) + " ")));
        for (Po po : world.orders()) {
            String why = null;
            for (String reference : po.references()) {
                if (doc.containers().contains(reference) || whole(doc.haystack(), reference)) {
                    why = reference.matches("[A-Z]{4}[0-9]{7}") ? "containernummer klopt" : "B/L-nummer klopt";
                    break;
                }
            }
            if (why == null) {
                for (String number : po.invoices().keySet()) {
                    if (!worth(number) || !sameNumber(doc.documentNumber(), number)) continue;
                    String payee = po.payees().get(number);
                    if (sameOrderParty(world, doc, po, payee)) {
                        why = "factuurnummer klopt";
                        break;
                    }
                    if (!otherOrderParty(world, doc, po, payee)) numberOnly.putIfAbsent(po.id(), new Place("PO", po.id(), SAME_NUMBER, false));
                }
            }
            boolean named = po.number() != null && whole(doc.haystack(), po.number());
            boolean bySupplier = supplierPrinted && issuerSupplier.equals(po.supplierId());
            if (why == null && named && bySupplier) why = "ordernummer en leverancier kloppen";
            if (why != null) {
                found.put(po.id(), new Place("PO", po.id(), why, true));
            }
        }
        if (!found.isEmpty()) return new ArrayList<>(found.values());
        found.putAll(numberOnly);
        /* Strong: the container Claude chose from the list, or the issuer's only open container. */
        if (doc.containerOrder() != null) {
            Po po = world.po(doc.containerOrder());
            if (po != null) found.put(po.id(), new Place("PO", po.id(), "AI: hoort bij deze container", false));
        }
        if (issuerSupplier != null) {
            List<Po> open = world.offered().stream().filter(po -> issuerSupplier.equals(po.supplierId())).toList();
            if (open.size() == 1) found.putIfAbsent(open.get(0).id(), new Place("PO", open.get(0).id(), "enige open order leverancier", false));
            for (Po po : open) {
                if (po.number() != null && whole(doc.haystack(), po.number())) {
                    found.putIfAbsent(po.id(), new Place("PO", po.id(), "ordernummer klopt", false));
                }
            }
        }
        for (Po po : world.offered()) {
            if (po.number() != null && whole(doc.haystack(), po.number())) {
                found.putIfAbsent(po.id(), new Place("PO", po.id(), "ordernummer staat erop", false));
            }
        }
        return new ArrayList<>(found.values());
    }

    /** The supplier the document is from: Claude's exact list name, else the first two words of a supplier's name in the issuer. */
    private static Long supplierOfIssuer(World world, Doc doc) {
        if (doc.issuerKnownAs() != null && !doc.issuerKnownAs().isBlank()) {
            for (Supplier supplier : world.suppliers()) if (supplier.name().equals(doc.issuerKnownAs())) return supplier.id();
        }
        String issuer = letters(doc.issuer());
        if (issuer.isBlank()) return null;
        Long found = null;
        for (Supplier supplier : world.suppliers()) {
            String key = key(supplier.name());
            if (key.length() >= 6 && issuer.contains(key)) {
                if (found != null && !found.equals(supplier.id())) return null;
                found = supplier.id();
            }
        }
        return found;
    }

    /**
     * "Staat al geboekt": the printed invoice number is the reference of a cost that has its file, or the number of a
     * container invoice with its file, and the party is the same: the cost's party printed as the issuer (or in the
     * text), the PO's supplier as the issuer, or for a forwarder's invoice the PO's own container, B/L or PO number in
     * it. The same number without the party only asks (MEDIUM, "?"), with booking as the other choice; the same number
     * from another, known party is not this invoice.
     */
    private static Decision alreadyBooked(World world, Doc doc) {
        Decision loose = null;
        for (Cost cost : world.costs()) {
            if (!cost.hasFile()) continue;
            Match match = referenceMatch(doc, cost);
            String prefix = "Staat al geboekt · ";
            if (match == Match.SAME_PARTY) {
                return booked(doc, "HIGH", line(prefix + cost.label(MAX_LINE - prefix.length()), false),
                        new Target("COMPANY_COST", cost.id(), cost.label(), null));
            }
            if (match == Match.NUMBER_ONLY && loose == null) {
                loose = booked(doc, "MEDIUM", line(prefix + cost.label(MAX_LINE - prefix.length() - 1), true),
                        new Target("COMPANY_COST", cost.id(), cost.label(), null));
            }
        }
        for (Po po : world.orders()) {
            for (Map.Entry<String, Boolean> invoice : po.invoices().entrySet()) {
                if (!invoice.getValue() || !worth(invoice.getKey()) || !sameNumber(doc.documentNumber(), invoice.getKey())) continue;
                if (sameOrderParty(world, doc, po, po.payees().get(invoice.getKey()))) {
                    return booked(doc, "HIGH", line("Staat al geboekt · " + po.number(), false), poTarget(po));
                }
                if (loose == null && !otherOrderParty(world, doc, po, po.payees().get(invoice.getKey()))) {
                    loose = booked(doc, "MEDIUM", line("Staat al geboekt · " + po.number(), true), poTarget(po));
                }
            }
        }
        return loose;
    }

    private static Decision booked(Doc doc, String certainty, String line, Target target) {
        List<Choice> alternatives = "HIGH".equals(certainty) ? List.of()
                : numbered(List.of(choice("BOOK", "Toch boeken" + amount(doc), null, null, null, doc.pictures(), null)));
        return new Decision(doc.kind(), certainty, choice("ASIDE", line, "HIGH".equals(certainty) ? "factuurnummer bestaat al" : "zelfde factuurnummer",
                target, null, false, null), alternatives, null);
    }

    /** A container invoice of this party: the PO's supplier as the issuer, or (a forwarder, an inspector) this PO named in it. */
    private static boolean sameOrderParty(World world, Doc doc, Po po, String payee) {
        Long issuer = supplierOfIssuer(world, doc);
        if ("SUPPLIER".equals(payee) || payee == null) {
            if (issuer != null) return issuer.equals(po.supplierId());
        } else if (issuer != null && issuer.equals(po.supplierId())) {
            return false;
        }
        for (String reference : po.references()) if (doc.containers().contains(reference) || whole(doc.haystack(), reference)) return true;
        return po.number() != null && whole(doc.haystack(), po.number());
    }

    /**
     * Proven another party than the one of this container invoice: the issuer is a known supplier, and that supplier is
     * not the PO's supplier on a supplier's invoice, or is the PO's supplier on a forwarder's or inspector's invoice.
     */
    private static boolean otherOrderParty(World world, Doc doc, Po po, String payee) {
        Long issuer = supplierOfIssuer(world, doc);
        if (issuer == null) return false;
        boolean supplierInvoice = payee == null || "SUPPLIER".equals(payee);
        return supplierInvoice != issuer.equals(po.supplierId());
    }

    /** The customer of an order screenshot: only an exact VAT number, e-mail or phone, and only when exactly one matches. */
    private static CustomerHint customer(World world, Doc doc) {
        Set<String> vats = new LinkedHashSet<>(doc.vatNumbers());
        if (doc.issuerVat() != null) vats.add(compact(doc.issuerVat()));
        Set<String> phones = new LinkedHashSet<>();
        for (String phone : doc.phones()) {
            String digits = phone.replaceAll("\\D", "");
            if (digits.length() >= 9) phones.add(digits.substring(digits.length() - 9));
        }
        Set<Long> matched = new LinkedHashSet<>();
        CustomerHint hint = null;
        for (Customer customer : world.customers()) {
            boolean match = customer.vat() != null && vats.contains(customer.vat())
                    || customer.email() != null && doc.emails().contains(customer.email())
                    || customer.phone() != null && phones.contains(customer.phone());
            if (match) {
                matched.add(customer.id());
                hint = new CustomerHint(customer.id(), customer.label());
            }
        }
        return matched.size() == 1 ? hint : null;
    }

    /* ------------------------------------------------------------------ small parts */

    private static Choice fileOnPo(World world, Place place, String documentKind, String label, boolean pictures) {
        Po po = po(world, place.id());
        return choice("FILE", "Bij " + po.number(), place.why(), poTarget(po), documentKind, pictures, label);
    }

    private static Choice folderChoice(World world, long folderId, boolean question, boolean asPdf) {
        Folder folder = world.folders().stream().filter(candidate -> candidate.id() == folderId).findFirst().orElse(null);
        String path = folder == null ? "map" : folder.path();
        String name = path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path;
        return choice("FILE", line("In map " + name, question), "AI: past in deze map", new Target("FOLDER", folderId, path, null), null, asPdf, null);
    }

    private static Choice choice(String action, String line, String why, Target target, String documentKind, boolean asPdf, String label) {
        return new Choice(0, action, SharedReadingPrompt.cut(line, MAX_LINE), why == null ? null : SharedReadingPrompt.cut(why, MAX_WHY), target,
                documentKind, "FILE".equals(action) || "BOOK".equals(action) ? asPdf : null, label);
    }

    private static Choice withLine(Choice choice, String line) {
        return new Choice(choice.choice(), choice.action(), SharedReadingPrompt.cut(line, MAX_LINE), choice.why(), choice.target(),
                choice.documentKind(), choice.asPdf(), choice.documentLabel());
    }

    private static List<Choice> numbered(List<Choice> alternatives) {
        List<Choice> out = new ArrayList<>();
        for (Choice alternative : alternatives) {
            if (out.size() >= MAX_ALTERNATIVES) break;
            out.add(alternative.numbered(out.size() + 1));
        }
        return out;
    }

    /** MEDIUM ends the line with "?"; the "?" is kept within the 48 characters. */
    private static String line(String text, boolean question) {
        if (!question) return text;
        String cut = SharedReadingPrompt.cut(text, MAX_LINE - 1);
        return cut.endsWith("?") ? cut : cut + "?";
    }

    private static String sure(Doc doc) {
        return doc.aiRead() && "HIGH".equals(doc.kindConfidence()) ? "HIGH" : "MEDIUM";
    }

    private static Target poTarget(Po po) {
        String supplier = po.supplier() == null ? null : SharedReadingPrompt.cut(firstWords(po.supplier(), 2), 30);
        return new Target("PURCHASE_ORDER", po.id(), supplier == null || supplier.isBlank() ? po.label() : po.number() + " · " + supplier, null);
    }

    private static Po po(World world, long id) {
        for (Po po : world.orders()) if (po.id() == id) return po;
        throw new IllegalStateException("PO " + id);
    }

    private static Product product(World world, long id) {
        for (Product product : world.products()) if (product.id() == id) return product;
        throw new IllegalStateException("product " + id);
    }

    private static String ownNumber(World world, Doc doc) {
        if (doc.documentNumber() == null) return null;
        for (String own : world.own().numbers()) if (sameNumber(doc.documentNumber(), own)) return own;
        return null;
    }

    private enum Match { NONE, NUMBER_ONLY, SAME_PARTY }

    /**
     * A cost's reference against the printed invoice number (never a number found elsewhere in the text, such as a
     * customer number). SAME_PARTY: the cost's party is the issuer or printed in the text. NUMBER_ONLY: the issuer is
     * not known, so it may be the same party. A known issuer that is another party: NONE.
     */
    private static Match referenceMatch(Doc doc, Cost cost) {
        if (!worth(cost.reference()) || !sameNumber(doc.documentNumber(), cost.reference())) return Match.NONE;
        if (sameParty(doc, cost)) return Match.SAME_PARTY;
        return letters(doc.issuer()).isBlank() ? Match.NUMBER_ONLY : Match.NONE;
    }

    private static boolean sameParty(Doc doc, Cost cost) {
        String party = key(cost.party());
        return party.length() >= 4 && (letters(doc.issuer()).contains(party) || letters(doc.haystack()).contains(party));
    }

    private static boolean amountMatches(Doc doc, Cost cost) {
        if (doc.total() == null || cost.incl() == null || doc.total().subtract(cost.incl()).abs().compareTo(TOLERANCE) > 0) return false;
        if (doc.documentDate() != null && cost.date() != null
                && Math.abs(ChronoUnit.DAYS.between(doc.documentDate(), cost.date())) > 60) return false;
        return sameParty(doc, cost);
    }

    /** A number worth looking for (DocumentMails.add): five letters and digits with a digit, six when digits only. */
    static boolean worth(String value) {
        if (value == null) return false;
        String bare = value.replaceAll("[^\\p{L}\\p{N}]", "");
        if (bare.length() < 5 || !bare.matches(".*\\p{N}.*")) return false;
        return bare.matches(".*\\p{L}.*") || bare.length() >= 6;
    }

    static boolean sameNumber(String a, String b) {
        if (a == null || b == null) return false;
        String left = compact(a);
        return !left.isEmpty() && left.equals(compact(b));
    }

    /** The number with no letter or digit right before or after it (DocumentMails.whole): PO-2026-02 is not in PO-2026-021. */
    static boolean whole(String haystack, String number) {
        if (haystack == null || haystack.isEmpty() || number == null || number.isBlank()) return false;
        return Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(number.strip()) + "(?![\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(haystack).find();
    }

    static String compact(String value) {
        return value == null ? "" : value.replaceAll("[^\\p{L}\\p{N}]", "").toUpperCase(Locale.ROOT);
    }

    static boolean sameVat(String a, String b) {
        return a != null && b != null && !compact(a).isEmpty() && compact(a).equals(compact(b));
    }

    /** Letters and digits only, lower case, single spaces: for names. */
    static String letters(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }

    /** The first two words of a name, without the legal form: "yunnan pubei", "shenzen blossoming". */
    static String key(String name) {
        return firstWords(letters(name), 2);
    }

    private static String firstWords(String value, int count) {
        String[] words = value == null ? new String[0] : value.strip().split("\\s+");
        return String.join(" ", java.util.Arrays.copyOf(words, Math.min(count, words.length))).strip();
    }

    /** " · € 84,20" or " · USD 16.901,00"; "" without a total. Two decimals, rounded up at the third. */
    static String amount(Doc doc) {
        return doc.total() == null ? "" : " · " + money(doc.total(), doc.currency());
    }

    static String money(BigDecimal value, String currency) {
        NumberFormat format = NumberFormat.getNumberInstance(NL);
        format.setMinimumFractionDigits(2);
        format.setMaximumFractionDigits(2);
        String figure = format.format(DocumentFormat.cents(value));
        return currency == null || currency.isBlank() || "EUR".equalsIgnoreCase(currency) ? "€ " + figure : currency.toUpperCase(Locale.ROOT) + " " + figure;
    }

    static String shortDate(LocalDate date) {
        return date.getDayOfMonth() + " " + MONTHS[date.getMonthValue() - 1];
    }

    static boolean same(Object a, Object b) {
        return Objects.equals(a, b);
    }
}
