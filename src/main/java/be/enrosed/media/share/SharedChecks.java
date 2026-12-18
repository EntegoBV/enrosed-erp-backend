package be.enrosed.media.share;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The server's checks on Claude's answer (Gedeeld, 2026-12-18), plain code. Wrong file positions give one document per
 * file; an unknown kind becomes OTHER and an unknown confidence LOW; the container, the catalogue keys, the supplier
 * name and the folder must be values the server offered, anything else is dropped; dates fall between 1990 and 2100;
 * an identity document keeps no run of five or more digits and no numbers, dates or phones anywhere; our own VAT
 * number is never taken as the issuer's.
 */
final class SharedChecks {
    private SharedChecks() {}

    private static final int MAX_NUMBERS = 12;
    private static final int MAX_TITLE = 60;
    private static final int MAX_NOTES = 120;

    /** One file of a reading unit: its number in the prompt (1, 2, ...), what the server read of it, its type and size. */
    record UnitFile(int number, long assetId, String name, String contentType, long size, SharedText.PreRead preRead) {
        boolean picture() {
            return contentType != null && contentType.startsWith("image/");
        }
    }

    /** What Offerte uit tekst reads as a file (ErpAiService: PDF or picture of at most 20 MB). */
    private static final long QUOTE_FILE_BYTES = 20L * 1024 * 1024;

    /**
     * Whether Offerte uit tekst can take this document: pictures (one at most 20 MB, or several as their PDF), a PDF of
     * at most 20 MB, or any file the server read text from (GET /{id}/text gives that text).
     */
    private static boolean quotable(List<UnitFile> files, boolean textLayer) {
        if (textLayer) return true;
        if (files.stream().allMatch(UnitFile::picture)) return files.size() > 1 || files.get(0).size() <= QUOTE_FILE_BYTES;
        return files.size() == 1 && SharedText.PDF.equals(files.get(0).contentType()) && files.get(0).size() <= QUOTE_FILE_BYTES;
    }

    /** One document as found: its files (by unit number) and the checked description. */
    record Found(List<Integer> numbers, SharedPlaces.Doc doc, String title, String notes, Map<String, String> facts) {}

    static String kindLabel(String kind) {
        return switch (kind == null ? "" : kind) {
            case "SUPPLIER_INVOICE" -> "Factuur";
            case "RECEIPT" -> "Kasticket";
            case "CREDIT_NOTE" -> "Creditnota";
            case "COMMERCIAL_INVOICE" -> "Commercial invoice";
            case "PROFORMA_INVOICE" -> "Proforma (PI)";
            case "PACKING_LIST" -> "Packing list";
            case "BILL_OF_LADING" -> "Bill of lading";
            case "CUSTOMS" -> "Douanedocument";
            case "INSPECTION_REPORT" -> "Inspectierapport";
            case "PAYMENT_PROOF" -> "Betaalbewijs";
            case "CUSTOMER_ORDER" -> "Bestelling klant";
            case "PRODUCT_PHOTO" -> "Productfoto";
            case "LABEL_ARTWORK" -> "Etiket of drukproef";
            case "ID_DOCUMENT" -> "Identiteitsbewijs";
            case "CONTRACT" -> "Contract";
            case "OWN_DOCUMENT" -> "Eigen document";
            default -> "Ander bestand";
        };
    }

    /** Claude's documents, checked against the unit and what the server offered. */
    static List<Found> documents(SharedReadingPrompt.SharedSorting answer, List<UnitFile> files, SharedPlaces.World world) {
        List<SharedReadingPrompt.Document> documents = answer == null || answer.documents() == null ? List.of() : answer.documents();
        List<SharedReadingPrompt.Document> valid = documents.stream().filter(document -> document != null).toList();
        List<List<Integer>> groups = groups(valid, files);
        List<Found> found = new ArrayList<>();
        if (groups != null) {
            for (int index = 0; index < valid.size(); index++) found.add(checked(valid.get(index), groups.get(index), files, world));
            return found;
        }
        /* Wrong positions: one document per file, each with the first description that names it, else the first one. */
        for (UnitFile file : files) {
            SharedReadingPrompt.Document chosen = valid.stream()
                    .filter(document -> document.files() != null && document.files().contains(file.number()))
                    .findFirst().orElse(valid.isEmpty() ? null : valid.get(0));
            found.add(chosen == null ? unread(List.of(file), world, false) : checked(chosen, List.of(file.number()), files, world));
        }
        return found;
    }

    /** Every file exactly once, no document or text file joined with another: the groups; else null. */
    private static List<List<Integer>> groups(List<SharedReadingPrompt.Document> documents, List<UnitFile> files) {
        if (documents.isEmpty()) return null;
        Map<Integer, UnitFile> byNumber = new LinkedHashMap<>();
        for (UnitFile file : files) byNumber.put(file.number(), file);
        Set<Integer> seen = new LinkedHashSet<>();
        List<List<Integer>> groups = new ArrayList<>();
        for (SharedReadingPrompt.Document document : documents) {
            if (document.files() == null || document.files().isEmpty()) return null;
            List<Integer> group = new ArrayList<>();
            for (Integer number : document.files()) {
                if (number == null || !byNumber.containsKey(number) || !seen.add(number)) return null;
                group.add(number);
            }
            if (group.size() > 1 && group.stream().anyMatch(number -> !byNumber.get(number).picture())) return null;
            groups.add(group);
        }
        return seen.size() == files.size() ? groups : null;
    }

    private static Found checked(SharedReadingPrompt.Document document, List<Integer> numbers, List<UnitFile> files,
                                 SharedPlaces.World world) {
        List<UnitFile> mine = files.stream().filter(file -> numbers.contains(file.number())).toList();
        boolean pictures = mine.stream().allMatch(UnitFile::picture);
        SharedText.PreRead preRead = pictures || mine.size() != 1 ? SharedText.PreRead.NONE : mine.get(0).preRead();
        String kind = SharedReadingPrompt.KINDS.contains(text(document.kind())) ? text(document.kind()) : "OTHER";
        boolean personal = document.personalId() || "ID_DOCUMENT".equals(kind);
        if (personal) kind = "ID_DOCUMENT";
        String confidence = switch (text(document.kindConfidence())) {
            case "HIGH", "MEDIUM" -> text(document.kindConfidence());
            default -> "LOW";
        };
        List<String> numbersRead = new ArrayList<>();
        if (!personal && document.numbers() != null) {
            for (String number : document.numbers()) {
                String clean = SharedReadingPrompt.line(number, 60);
                if (!clean.isEmpty() && numbersRead.stream().noneMatch(clean::equalsIgnoreCase)) numbersRead.add(clean);
                if (numbersRead.size() >= MAX_NUMBERS) break;
            }
        }
        String documentNumber = personal ? null : blankToNull(SharedReadingPrompt.line(document.documentNumber(), 60));
        /* A file with text: a number or VAT number that is not in that text was not read but written by the answer. */
        if (preRead.textLayer() && !printed(preRead.text(), documentNumber)) documentNumber = null;
        /* An identity document keeps no date either: on an ID it is a birth, issue or expiry date. */
        LocalDate date = personal ? null : date(document.documentDate());
        BigDecimal total = personal ? null : amount(document.total());
        String currency = text(document.currency()).toUpperCase(Locale.ROOT);
        if (!currency.matches("[A-Z]{3}")) currency = null;
        String issuer = personal ? null : blankToNull(SharedReadingPrompt.line(document.issuer(), 120));
        String knownAs = null;
        if (!personal && document.issuerKnownAs() != null) {
            for (SharedPlaces.Supplier supplier : world.suppliers()) if (supplier.name().equals(document.issuerKnownAs())) knownAs = supplier.name();
        }
        String issuerVat = personal ? null : blankToNull(SharedPlaces.compact(document.issuerVatNumber()));
        if (preRead.textLayer() && !printed(preRead.text(), issuerVat)) issuerVat = null;
        /* Our own VAT number stands on every invoice to us, as the receiver: as the issuer it is a misread, unless the
           answer itself calls the file our own document (SharedPlaces then still only asks, MEDIUM). */
        if (issuerVat != null && !"OWN_DOCUMENT".equals(kind) && SharedPlaces.sameVat(issuerVat, world.own().vat())) issuerVat = null;
        String containerOrder = null;
        if (!personal && document.containerOrder() != null) {
            for (SharedPlaces.Po po : world.offered()) if (po.number().equalsIgnoreCase(document.containerOrder().strip())) containerOrder = po.number();
        }
        List<Long> productIds = new ArrayList<>();
        if (pictures && !personal && document.productKeys() != null) {
            for (String key : document.productKeys()) {
                for (SharedPlaces.Product product : world.products()) {
                    if (product.key().equals(key) && !productIds.contains(product.id()) && productIds.size() < 10) productIds.add(product.id());
                }
            }
        }
        Long folderId = null;
        if (document.folder() != null && Set.of("CONTRACT", "OTHER", "ID_DOCUMENT").contains(kind)) {
            for (SharedPlaces.Folder folder : world.folders()) if (folder.path().equalsIgnoreCase(document.folder().strip())) folderId = folder.id();
        }
        List<String> phones = new ArrayList<>();
        if (!personal && document.phones() != null) {
            for (String phone : document.phones()) if (phone != null && phones.size() < 3) phones.add(phone.replaceAll("[^0-9+]", ""));
        }
        String haystack;
        Set<String> containers;
        Set<String> eans;
        if (preRead.textLayer()) {
            haystack = preRead.text();
            containers = preRead.containers();
            eans = preRead.eans();
        } else {
            List<String> read = new ArrayList<>(numbersRead);
            if (documentNumber != null) read.add(documentNumber);
            haystack = String.join("\n", read);
            containers = SharedText.containers(haystack);
            eans = SharedText.eans(haystack.replace(" ", ""));
        }
        String title = SharedReadingPrompt.line(document.title(), MAX_TITLE);
        String notes = SharedReadingPrompt.line(document.notes(), MAX_NOTES);
        if (personal) {
            title = noDigitRuns(title);
            notes = noDigitRuns(notes);
        }
        if (title.isBlank()) title = personal ? "Identiteitsbewijs" : mine.get(0).name();
        Set<String> vats = new LinkedHashSet<>();
        for (String vat : preRead.facts().vatNumbers()) vats.add(SharedPlaces.compact(vat));
        SharedPlaces.Doc doc = new SharedPlaces.Doc(kind, confidence, title, issuer, knownAs, issuerVat, documentNumber, date, numbersRead,
                total, currency, containerOrder, productIds, folderId, phones, blankToNull(notes), haystack, preRead.textLayer(),
                containers, eans, personal ? Set.of() : preRead.emails(), vats, pictures, true, mine.get(0).name(),
                quotable(mine, preRead.textLayer()));
        return new Found(numbers, doc, title, blankToNull(notes), facts(documentNumber, date, total, currency));
    }

    /**
     * A unit nobody read with AI: one document of all its files. A text the server read itself still gets a kind from
     * its words and its own matching (at most MEDIUM); a picture gets its file name as title and nothing more.
     */
    static Found unread(List<UnitFile> files, SharedPlaces.World world, boolean useText) {
        boolean pictures = files.stream().allMatch(UnitFile::picture);
        SharedText.PreRead preRead = useText && !pictures && files.size() == 1 ? files.get(0).preRead() : SharedText.PreRead.NONE;
        String name = files.get(0).name();
        String kind = preRead.kindGuess() == null ? "OTHER" : preRead.kindGuess();
        BigDecimal total = preRead.facts().total() == null ? null : BigDecimal.valueOf(preRead.facts().total(), 2);
        Set<String> vats = new LinkedHashSet<>();
        for (String vat : preRead.facts().vatNumbers()) vats.add(SharedPlaces.compact(vat));
        List<Integer> numbers = files.stream().map(UnitFile::number).toList();
        SharedPlaces.Doc doc = new SharedPlaces.Doc(kind, "LOW", name, null, null, null, null, null, List.of(), total, null, null,
                List.of(), null, List.of(), null, preRead.text(), preRead.textLayer(), preRead.containers(), preRead.eans(), preRead.emails(),
                vats, pictures, false, name, quotable(files, preRead.textLayer()));
        return new Found(numbers, doc, SharedReadingPrompt.cut(name, MAX_TITLE), null, facts(null, null, total, null));
    }

    private static Map<String, String> facts(String number, LocalDate date, BigDecimal total, String currency) {
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("number", number);
        facts.put("date", date == null ? null : date.toString());
        facts.put("total", total == null ? null : be.enrosed.shared.DocumentFormat.cents(total).toPlainString());
        facts.put("currency", total == null ? null : currency == null ? "EUR" : currency);
        return facts;
    }

    static LocalDate date(String value) {
        try {
            LocalDate date = LocalDate.parse(text(value));
            return date.getYear() < 1990 || date.getYear() > 2100 ? null : date;
        } catch (DateTimeParseException unreadable) {
            return null;
        }
    }

    static BigDecimal amount(String value) {
        String text = text(value).replace(" ", "");
        if (!text.matches("-?[0-9]{1,12}(\\.[0-9]{1,4})?")) return null;
        return new BigDecimal(text);
    }

    /** Whether the value stands in the text, letters and digits only (so "INV 2026/14" is "INV-2026-14"). */
    static boolean printed(String text, String value) {
        String wanted = SharedPlaces.compact(value);
        return !wanted.isEmpty() && SharedPlaces.compact(text).contains(wanted);
    }

    private static String noDigitRuns(String value) {
        return value == null ? "" : value.replaceAll("[0-9][0-9 .-]{3,}[0-9]", "").replaceAll(" {2,}", " ").strip();
    }

    private static String text(String value) {
        return value == null ? "" : value.strip();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
