package be.enrosed.finance.reading;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A second look at a reading without AI (2026-12-17): do the totals add up, do the checksums of IBAN, VAT number and
 * structured reference hold, is the supplier not Enrosed itself, are the dates sane, and (for a PDF with a text layer)
 * do the totals and the invoice number stand in the document's own text. Pure: no database, no clock, no I/O.
 *
 * A failed total, own-party or text check, or no total at all on an invoice that needs one, asks for the one repair
 * round; the other failures only mark the field and add a Dutch sentence for the screen.
 */
final class InvoiceReadingChecks {

    private InvoiceReadingChecks() {}

    /** Below this many characters a PDF's text layer is too thin to judge (a scan with a stamp, a cover page). */
    static final int MIN_TEXT = 200;
    private static final BigDecimal CENTS_2 = new BigDecimal("0.02");
    private static final BigDecimal CENTS_5 = new BigDecimal("0.05");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final Set<String> NEEDS_TOTAL = Set.of("COST", "CONTAINER", "RECEIPT");
    private static final Set<String> LEGAL_FORMS = Set.of("bv", "nv", "bvba", "srl", "sa", "vof", "comm", "commv", "cv",
            "gcv", "sprl", "scs", "ltd", "llc", "gmbh", "inc", "vzw");
    /** Countries whose VAT numbers are checked for their shape; any other number (a Chinese USCI ...) is left alone. */
    private static final Set<String> VAT_COUNTRIES = Set.of("AT", "BE", "BG", "CY", "CZ", "DE", "DK", "EE", "EL", "ES", "FI",
            "FR", "HR", "HU", "IE", "IT", "LT", "LU", "LV", "MT", "NL", "PL", "PT", "RO", "SE", "SI", "SK", "XI", "GB", "CH", "NO");
    private static final Map<String, Integer> IBAN_LENGTHS = Map.ofEntries(Map.entry("BE", 16), Map.entry("NL", 18),
            Map.entry("DE", 22), Map.entry("FR", 27), Map.entry("LU", 20), Map.entry("GB", 22), Map.entry("IE", 22),
            Map.entry("ES", 24), Map.entry("IT", 27), Map.entry("AT", 20), Map.entry("PL", 28), Map.entry("DK", 18),
            Map.entry("PT", 25), Map.entry("CH", 21), Map.entry("SE", 24), Map.entry("FI", 18), Map.entry("LT", 20),
            Map.entry("CZ", 24), Map.entry("NO", 15), Map.entry("HK", 23));
    /** A run of digits with the separators a printed amount may carry. */
    private static final Pattern NUMBER_RUN = Pattern.compile("\\d[\\d .,'\\u2019\\u00A0\\u2007\\u2009\\u202F]*\\d|\\d");

    private static final Pattern SPACED = Pattern.compile("(?<!\\d)\\d{1,3}(?:[ \\u00A0\\u2007\\u2009\\u202F]\\d{3})+(?:[.,]\\d{1,2})?(?!\\d)");

    /** Enrosed's own VAT number (compact), names and account numbers, from the company settings and the bank accounts. */
    record Own(String vatNumber, List<String> names, Set<String> ibans) {
        Own(String vatNumber, List<String> names) {
            this(vatNumber, names, Set.of());
        }
    }

    /**
     * What the checks found. `sentences`: short Dutch lines for the screen; `doubtful`: field names they dispute;
     * `problems`: the same in plain English with the values, for the repair round; `failures`: how many checks failed.
     */
    record Outcome(List<String> sentences, Set<String> doubtful, List<String> problems, int failures, boolean repair) {}

    /** `rowsComplete`: the rows of the VAT summary may be added up (none was left out). */
    static Outcome check(InvoiceReadingResource.Result reading, Own own, String pdfText, LocalDate today, boolean rowsComplete) {
        Found found = new Found();
        totals(reading, rowsComplete, found);
        if (reading.supplier() != null) {
            iban(reading.supplier().iban(), found);
            vatNumber(reading.supplier().vatNumber(), found);
        }
        reference(reading.paymentReference(), found);
        ownParty(reading, own, found);
        dates(reading, today, found);
        text(reading, pdfText, found);
        return new Outcome(List.copyOf(found.sentences), Set.copyOf(found.doubtful), List.copyOf(found.problems),
                found.failures, found.repair);
    }

    private static final class Found {
        final List<String> sentences = new ArrayList<>();
        final Set<String> doubtful = new LinkedHashSet<>();
        final List<String> problems = new ArrayList<>();
        int failures;
        boolean repair;

        void fail(String sentence, String problem, boolean asksRepair, String... fields) {
            failures++;
            if (!sentences.contains(sentence)) sentences.add(sentence);
            problems.add(problem);
            doubtful.addAll(List.of(fields));
            repair |= asksRepair;
        }
    }

    /* ------------------------------------------------------------------ totals */

    private static void totals(InvoiceReadingResource.Result r, boolean rowsComplete, Found found) {
        BigDecimal excl = r.totalExcl();
        BigDecimal vat = r.vatAmount();
        BigDecimal incl = r.totalIncl();
        int lines = r.lines() == null ? 0 : r.lines().size();
        BigDecimal margin = lines > 20 ? CENTS_5 : CENTS_2;
        if (incl == null && excl == null && NEEDS_TOTAL.contains(r.kind())) {
            found.fail("Geen totaal gelezen", "No total was read (totalIncl and totalExcl are empty), but the document is an invoice or receipt.",
                    true, "totalIncl");
        }
        if (excl != null && vat != null && incl != null && excl.add(vat).subtract(incl).abs().compareTo(margin) > 0) {
            found.fail("Excl. en btw tellen niet op tot het totaal",
                    "totalExcl " + plain(excl) + " + vatAmount " + plain(vat) + " = " + plain(excl.add(vat))
                            + ", which is not totalIncl " + plain(incl) + ".", true, "totalExcl", "vatAmount", "totalIncl");
        }
        List<InvoiceReadingResource.VatLine> rows = r.vatLines() == null ? List.of() : r.vatLines();
        if (rows.isEmpty()) return;
        BigDecimal bases = BigDecimal.ZERO;
        BigDecimal vats = BigDecimal.ZERO;
        boolean rowWrong = false;
        for (InvoiceReadingResource.VatLine row : rows) {
            bases = bases.add(row.base());
            vats = vats.add(row.vat());
            BigDecimal expected = row.base().multiply(row.rate()).divide(HUNDRED, 2, RoundingMode.HALF_UP);
            /* Reverse charge may print its rate with no VAT: "21 % over 244,00: 0,00". */
            if (row.vat().signum() == 0 && (vat == null || vat.signum() == 0)) continue;
            if (expected.subtract(row.vat()).abs().compareTo(CENTS_5) > 0) {
                rowWrong = true;
                found.problems.add("VAT row at " + plain(row.rate()) + " %: base " + plain(row.base()) + " x rate gives "
                        + plain(expected) + ", but its vat is " + plain(row.vat()) + ".");
            }
        }
        if (rowWrong) {
            found.failures++;
            add(found, "Btw per tarief klopt niet met het tarief", "vatLines");
        }
        if (!rowsComplete) return;
        if (excl == null && vat == null && incl != null && bases.add(vats).subtract(incl).abs().compareTo(CENTS_5) > 0) {
            found.fail("De btw per tarief telt niet op tot het totaal", "The rows of vatLines add up to " + plain(bases.add(vats))
                    + " including VAT, which is not totalIncl " + plain(incl) + ".", true, "totalIncl", "vatLines");
        }
        boolean sumsWrong = false;
        /* Totals that add up by themselves are right: the rows may leave out a part without VAT or a cash discount ("korting contant"). */
        boolean addsUp = excl != null && vat != null && incl != null && excl.add(vat).subtract(incl).abs().compareTo(margin) <= 0;
        if (!addsUp && excl != null && bases.subtract(excl).abs().compareTo(margin) > 0) {
            sumsWrong = true;
            found.problems.add("The bases of vatLines add up to " + plain(bases) + ", which is not totalExcl " + plain(excl) + ".");
        }
        if (vat != null && vats.subtract(vat).abs().compareTo(margin) > 0) {
            sumsWrong = true;
            found.problems.add("The vat of vatLines adds up to " + plain(vats) + ", which is not vatAmount " + plain(vat) + ".");
        }
        if (sumsWrong) {
            found.failures++;
            found.repair = true;
            add(found, "De btw per tarief telt niet op tot de totalen", "vatLines");
        }
    }

    private static void add(Found found, String sentence, String... fields) {
        if (!found.sentences.contains(sentence)) found.sentences.add(sentence);
        found.doubtful.addAll(List.of(fields));
    }

    /* ------------------------------------------------------------------ checksums */

    private static void iban(String iban, Found found) {
        /* A Chinese supplier's account number is no IBAN: nothing to check. */
        if (iban == null || !iban.matches("[A-Z]{2}\\d{2}.*")) return;
        if (!validIban(iban)) found.fail("IBAN klopt niet", "The IBAN " + iban + " fails its checksum.", false, "iban");
    }

    static boolean validIban(String iban) {
        if (!iban.matches("[A-Z]{2}\\d{2}[A-Z0-9]{11,30}")) return false;
        Integer length = IBAN_LENGTHS.get(iban.substring(0, 2));
        if (length != null && iban.length() != length) return false;
        return mod97(iban.substring(4) + iban.substring(0, 4)) == 1;
    }

    private static void vatNumber(String vat, Found found) {
        if (vat == null) return;
        if (!validVat(vat)) found.fail("Btw-nummer klopt niet", "The VAT number " + vat + " fails its checksum or shape.", false, "vatNumber");
    }

    /** BE and NL by their checksums, other European numbers by their shape; numbers of other countries pass. */
    static boolean validVat(String vat) {
        if (vat.length() < 3) return false;
        String country = vat.substring(0, 2);
        String rest = vat.substring(2);
        if (!VAT_COUNTRIES.contains(country)) return true;
        return switch (country) {
            case "BE" -> {
                String digits = rest.length() == 9 ? "0" + rest : rest;
                if (!digits.matches("[01]\\d{9}")) yield false;
                long first = Long.parseLong(digits.substring(0, 8));
                yield 97 - first % 97 == Long.parseLong(digits.substring(8));
            }
            case "NL" -> rest.matches("\\d{9}B\\d{2}") && (nlEleven(rest.substring(0, 9)) || mod97(vat) == 1);
            case "DE" -> rest.matches("\\d{9}");
            case "FR" -> rest.matches("[0-9A-Z]{2}\\d{9}");
            case "CH" -> rest.matches("E\\d{9}(MWST|TVA|IVA)?");
            default -> rest.matches("[0-9A-Z+*]{2,13}");
        };
    }

    private static boolean nlEleven(String digits) {
        int sum = 0;
        for (int i = 0; i < 8; i++) sum += (digits.charAt(i) - '0') * (9 - i);
        return sum % 11 == digits.charAt(8) - '0';
    }

    private static void reference(String reference, Found found) {
        if (reference == null) return;
        String compact = reference.replaceAll("[\\s]", "").toUpperCase(Locale.ROOT);
        Boolean valid = null;
        if (compact.startsWith("+++") || compact.startsWith("***") || compact.matches("\\d{3}/\\d{4}/\\d{5}")) {
            String digits = compact.replaceAll("\\D", "");
            if (digits.length() != 12) valid = false;
            else {
                long first = Long.parseLong(digits.substring(0, 10)) % 97;
                valid = (first == 0 ? 97 : first) == Long.parseLong(digits.substring(10));
            }
        } else if (compact.matches("RF\\d{2}[A-Z0-9]{1,21}")) {
            valid = mod97(compact.substring(4) + compact.substring(0, 4)) == 1;
        }
        if (Boolean.FALSE.equals(valid)) {
            found.fail("Gestructureerde mededeling klopt niet", "The payment reference " + reference + " fails its checksum.", false,
                    "paymentReference");
        }
    }

    /** ISO 7064 mod 97 over letters (A = 10) and digits. */
    private static int mod97(String text) {
        StringBuilder digits = new StringBuilder();
        for (char c : text.toCharArray()) {
            if (Character.isDigit(c)) digits.append(c);
            else if (c >= 'A' && c <= 'Z') digits.append(c - 'A' + 10);
            else return -1;
        }
        return new BigInteger(digits.toString()).mod(BigInteger.valueOf(97)).intValue();
    }

    /* ------------------------------------------------------------------ who and when */

    private static void ownParty(InvoiceReadingResource.Result r, Own own, Found found) {
        if (r.supplier() == null || "SALES".equals(r.kind()) || own == null) return;
        String vat = r.supplier().vatNumber();
        boolean sameVat = vat != null && own.vatNumber() != null && digits(vat).equals(digits(own.vatNumber()))
                && !digits(vat).isEmpty();
        String name = nameKey(r.supplier().name());
        boolean sameName = !name.isEmpty() && own.names().stream().map(InvoiceReadingChecks::nameKey).anyMatch(name::equals);
        if (sameVat || sameName) {
            found.fail("Als leverancier staat Enrosed zelf",
                    "The supplier you gave is Enrosed itself (" + (sameVat ? "its VAT number" : "its name")
                            + "). Enrosed is the buyer; give the party that issued the document.", true, "name", "vatNumber");
        }
    }

    private static void dates(InvoiceReadingResource.Result r, LocalDate today, Found found) {
        LocalDate invoice = day(r.invoiceDate());
        LocalDate due = day(r.dueDate());
        if (invoice != null && invoice.isAfter(today.plusDays(1))) {
            found.fail("Factuurdatum ligt in de toekomst", "The invoice date " + invoice + " lies in the future.", false, "invoiceDate");
        } else if (invoice != null && invoice.isBefore(today.minusYears(3))) {
            found.fail("Factuurdatum is ouder dan drie jaar", "The invoice date " + invoice + " is more than three years old.", false,
                    "invoiceDate");
        }
        if (invoice != null && due != null && due.isBefore(invoice)) {
            found.fail("Vervaldag ligt voor de factuurdatum", "The due date " + due + " lies before the invoice date " + invoice + ".",
                    false, "dueDate");
        }
    }

    /* ------------------------------------------------------------------ the PDF's own text */

    private static void text(InvoiceReadingResource.Result r, String pdfText, Found found) {
        if (pdfText == null || pdfText.strip().length() < MIN_TEXT) return;
        Set<BigDecimal> printed = amounts(pdfText);
        List<String> missing = new ArrayList<>();
        List<String> fields = new ArrayList<>();
        amountIn(printed, "totalIncl", r.totalIncl(), missing, fields);
        amountIn(printed, "totalExcl", r.totalExcl(), missing, fields);
        amountIn(printed, "vatAmount", r.vatAmount(), missing, fields);
        /* A figure worked out from others that do stand there needs no proof of its own. */
        Set<BigDecimal> follows = follows(r, printed);
        for (int i = fields.size() - 1; i >= 0; i--) {
            BigDecimal value = switch (fields.get(i)) {
                case "totalIncl" -> r.totalIncl();
                case "totalExcl" -> r.totalExcl();
                default -> r.vatAmount();
            };
            if (!follows.contains(value.setScale(2, RoundingMode.HALF_UP))) continue;
            fields.remove(i);
            missing.remove(i);
        }
        if (!missing.isEmpty()) {
            found.fail("Totaal niet teruggevonden in de PDF", "These figures do not stand in the PDF's text: " + String.join(", ", missing) + ".",
                    true, fields.toArray(String[]::new));
        }
        if (r.invoiceNumber() != null) {
            String number = alnum(r.invoiceNumber());
            if (!number.isEmpty() && !alnum(pdfText).contains(number)) {
                found.fail("Factuurnummer niet teruggevonden in de PDF", "The invoice number " + r.invoiceNumber()
                        + " does not stand in the PDF's text.", true, "invoiceNumber");
            }
        }
    }

    /** Sums and differences of figures that stand in the text: the rows of the VAT summary, and two of the three totals. */
    private static Set<BigDecimal> follows(InvoiceReadingResource.Result r, Set<BigDecimal> printed) {
        Set<BigDecimal> out = new HashSet<>();
        BigDecimal excl = r.totalExcl();
        BigDecimal vat = r.vatAmount();
        BigDecimal incl = r.totalIncl();
        if (stands(printed, incl) && stands(printed, vat)) out.add(incl.subtract(vat).setScale(2, RoundingMode.HALF_UP));
        if (stands(printed, incl) && stands(printed, excl)) out.add(incl.subtract(excl).setScale(2, RoundingMode.HALF_UP));
        if (stands(printed, excl) && stands(printed, vat)) out.add(excl.add(vat).setScale(2, RoundingMode.HALF_UP));
        /* "€ 12,50 incl. 21 % btw": excl. and VAT follow from the total and its rate. */
        if (stands(printed, incl) && r.vatPct() != null) {
            BigDecimal base = incl.multiply(HUNDRED).divide(HUNDRED.add(r.vatPct()), 2, RoundingMode.HALF_UP);
            out.add(base);
            out.add(incl.subtract(base).setScale(2, RoundingMode.HALF_UP));
        }
        List<InvoiceReadingResource.VatLine> rows = r.vatLines() == null ? List.of() : r.vatLines();
        if (rows.size() > 1 && rows.stream().allMatch(row -> stands(printed, row.base()))) {
            BigDecimal bases = rows.stream().map(InvoiceReadingResource.VatLine::base).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal vats = rows.stream().map(InvoiceReadingResource.VatLine::vat).reduce(BigDecimal.ZERO, BigDecimal::add);
            out.add(bases.setScale(2, RoundingMode.HALF_UP));
            out.add(vats.setScale(2, RoundingMode.HALF_UP));
            out.add(bases.add(vats).setScale(2, RoundingMode.HALF_UP));
            /* The printed total less the bases: a cash total rounded to 5 cents. */
            if (stands(printed, incl)) out.add(incl.subtract(bases).setScale(2, RoundingMode.HALF_UP));
        }
        return out;
    }

    private static boolean stands(Set<BigDecimal> printed, BigDecimal value) {
        return value != null && (value.signum() == 0 || printed.contains(value.abs().setScale(2, RoundingMode.HALF_UP)));
    }

    /** A zero needs no proof: reverse-charge and exempt invoices often print no VAT figure at all. */
    private static void amountIn(Set<BigDecimal> printed, String field, BigDecimal value, List<String> missing, List<String> fields) {
        if (value == null || value.signum() == 0) return;
        if (!printed.contains(value.abs().setScale(2, RoundingMode.HALF_UP))) {
            missing.add(field + " " + plain(value));
            fields.add(field);
        }
    }

    /**
     * Every amount the text could print, at two decimals: "1.234,56", "1,234.56", "1 234,56" and "1234.56" all give
     * 1234.56; a run of numbers separated by spaces also gives each part on its own ("2 244,00" is 2 and 244.00).
     */
    static Set<BigDecimal> amounts(String text) {
        Set<BigDecimal> out = new HashSet<>();
        Matcher matcher = NUMBER_RUN.matcher(text);
        while (matcher.find()) {
            String run = matcher.group();
            addAmount(out, run);
            for (String part : run.split("[ \\u00A0\\u2007\\u2009\\u202F]+")) addAmount(out, part);
            /* Several amounts on one line, each with a space in its thousands: "1 549,01  325,29  1 874,30". */
            Matcher spaced = SPACED.matcher(run);
            while (spaced.find()) addAmount(out, spaced.group());
        }
        return out;
    }

    private static void addAmount(Set<BigDecimal> out, String run) {
        String clean = run.replaceAll("[ '\\u2019\\u00A0\\u2007\\u2009\\u202F]", "");
        if (clean.isEmpty()) return;
        int dot = clean.lastIndexOf('.');
        int comma = clean.lastIndexOf(',');
        int last = Math.max(dot, comma);
        String whole;
        String fraction = "";
        int after = last < 0 ? 0 : clean.length() - last - 1;
        if (last >= 0 && after >= 1 && after <= 2) {
            whole = clean.substring(0, last).replaceAll("[.,]", "");
            fraction = clean.substring(last + 1);
        } else if (last >= 0 && after == 3 && dot >= 0 && comma < 0 && clean.indexOf('.') == dot) {
            /* "7.123" may be a rate written with a dot; also count it as a thousands group below. */
            whole = clean.replaceAll("[.,]", "");
            try {
                out.add(new BigDecimal(clean).setScale(2, RoundingMode.HALF_UP));
            } catch (NumberFormatException ignored) {
                /* not a number */
            }
        } else {
            whole = clean.replaceAll("[.,]", "");
        }
        if (whole.isEmpty()) whole = "0";
        if (whole.length() > 12) return;
        try {
            out.add(new BigDecimal(whole + (fraction.isEmpty() ? "" : "." + fraction)).setScale(2, RoundingMode.HALF_UP));
        } catch (NumberFormatException ignored) {
            /* not a number */
        }
    }

    /* ------------------------------------------------------------------ small parts */

    private static LocalDate day(String value) {
        try {
            return value == null ? null : LocalDate.parse(value);
        } catch (RuntimeException wrong) {
            return null;
        }
    }

    private static String plain(BigDecimal value) {
        return value.toPlainString();
    }

    private static String digits(String value) {
        return value.replaceAll("\\D", "");
    }

    private static String alnum(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /** A name without legal forms, punctuation and case: "Enrosed BV" and "ENROSED" are one name. */
    static String nameKey(String name) {
        if (name == null) return "";
        StringBuilder out = new StringBuilder();
        for (String word : name.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (word.isEmpty() || LEGAL_FORMS.contains(word)) continue;
            out.append(word);
        }
        return out.toString();
    }
}
