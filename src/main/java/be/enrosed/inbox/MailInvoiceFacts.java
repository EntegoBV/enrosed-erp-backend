package be.enrosed.inbox;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Factuur zoeken in je mail (2026-12-17): what stands in a mailed invoice, without AI and without keeping its text.
 * Pure. From the text of a PDF (BillText) come the distinct amounts, the numbers (compact, at least four digits), the
 * valid IBANs, the VAT numbers and the one amount labelled as the total to pay. The same money parser reads a mail's
 * text. Stored as "|244.00|51.24|" (table inbox_invoice_fact).
 */
public final class MailInvoiceFacts {
    static final int MAX_COLUMN = 4000;
    static final int MAX_IBANS = 600;
    static final int MAX_VAT = 300;

    /** amounts in cents; numbers compact upper case; ibans and vatNumbers compact; total in cents or null. */
    public record Facts(Set<Long> amounts, Set<String> numbers, Set<String> ibans, Set<String> vatNumbers, Long total) {
        public static final Facts NONE = new Facts(Set.of(), Set.of(), Set.of(), Set.of(), null);

        public boolean isEmpty() {
            return amounts.isEmpty() && numbers.isEmpty() && ibans.isEmpty();
        }
    }

    /**
     * An amount with two decimals, either way round: 244,00 244.00 1.874,30 1,874.30 1 874,30; not a date (10.12.2026)
     * nor a longer number. The thousands sign must differ from the decimal sign (checked in code).
     */
    private static final Pattern MONEY = Pattern.compile(
            "(?<![\\d.,])(-?)(\\d{1,3}(?:[.,\\u00a0\\u202f' ]\\d{3})+|\\d{1,9})([.,])(\\d{2})(?!\\d|[.,]\\d)");
    /** "€ 244", "EUR 244", "244 EUR", "244,-": a whole amount. */
    private static final Pattern WHOLE = Pattern.compile(
            "(?i)(?:€|\\beur\\b)\\s?(\\d{1,3}(?:[.,]\\d{3})+|\\d{1,7})(?![\\d]|[.,]\\d)|(?<![\\d.,])(\\d{1,7}),-");
    private static final Pattern NUMBER_TOKEN = Pattern.compile("[\\p{L}\\p{N}]+(?:[-/._][\\p{L}\\p{N}]+)*");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final Pattern VAT = Pattern.compile(
            "(?<![A-Z0-9])(BE\\s?[01]\\d{3}[.\\s]?\\d{3}[.\\s]?\\d{3}|NL\\s?\\d{9}\\s?B\\s?\\d{2}|DE\\s?\\d{9}|FR\\s?[A-Z0-9]{2}\\s?\\d{9}"
                    + "|LU\\s?\\d{8}|ATU\\s?\\d{8}|ES\\s?[A-Z0-9]\\d{7}[A-Z0-9]|IT\\s?\\d{11}|GB\\s?\\d{9}|IE\\s?\\d{7}[A-Z]{1,2}|PL\\s?\\d{10}|DK\\s?\\d{8})(?![A-Z0-9])");
    /** Labels of the amount to pay, strongest first. */
    private static final List<Pattern> TOTAL_LABELS = List.of(
            Pattern.compile("(?i)(te betalen|totaal te betalen|amount due|balance due|total due|zu zahlen|zahlbetrag|à payer|a payer|net à payer|montant dû|rechnungsbetrag|gesamtbetrag|totaal incl|total incl|totaal inclusief|total ttc|grand total|totaalbedrag|endbetrag|brutto)"),
            Pattern.compile("(?i)(\\btotaal\\b|\\btotal\\b|\\bsumme\\b|\\bbedrag\\b|\\bamount\\b|\\btotale\\b)"));
    private static final Pattern EXCL = Pattern.compile("(?i)(excl|exkl|ohne|hors|netto|subtotaal|subtotal|zwischensumme|sous-total|btw|vat|mwst|tva|ust)");

    private MailInvoiceFacts() {}

    /** The facts of a PDF's text, line by line (BillText.flat). */
    public static Facts of(String text) {
        if (text == null || text.isBlank()) return Facts.NONE;
        Set<Long> amounts = new LinkedHashSet<>(amounts(text));
        Set<String> numbers = numbers(text);
        Set<String> ibans = new LinkedHashSet<>(MailNames.ibans(text));
        Set<String> vat = new LinkedHashSet<>();
        Matcher vatMatcher = VAT.matcher(text.toUpperCase(Locale.ROOT));
        while (vatMatcher.find()) vat.add(vatMatcher.group(1).replaceAll("[\\s.]", ""));
        return new Facts(amounts, numbers, ibans, vat, total(text));
    }

    /** Every amount written in a text, in cents (positive), in order, without doubles. */
    public static List<Long> amounts(String text) {
        Set<Long> found = new LinkedHashSet<>();
        if (text == null || text.isEmpty()) return List.of();
        Matcher money = MONEY.matcher(text);
        while (money.find()) {
            Long cents = cents(money);
            if (cents != null && cents > 0) found.add(cents);
            /* "1 244,00" may be a count and a price: the figure after the space counts too. */
            String grouped = money.group(2);
            int space = Math.max(grouped.lastIndexOf(' '), Math.max(grouped.lastIndexOf('\u00a0'), grouped.lastIndexOf('\u202f')));
            if (space >= 0) {
                try {
                    found.add(Long.parseLong(grouped.substring(space + 1)) * 100 + Long.parseLong(money.group(4)));
                } catch (NumberFormatException ignored) {
                    /* no figure */
                }
            }
        }
        Matcher whole = WHOLE.matcher(text);
        while (whole.find()) {
            String digits = (whole.group(1) != null ? whole.group(1) : whole.group(2)).replaceAll("[.,]", "");
            try {
                long euros = Long.parseLong(digits);
                if (euros > 0) found.add(euros * 100);
            } catch (NumberFormatException ignored) {
                /* too long: no amount */
            }
        }
        return List.copyOf(found);
    }

    private static Long cents(Matcher money) {
        String whole = money.group(2);
        String decimal = money.group(3);
        String separators = whole.replaceAll("\\d", "");
        if (!separators.isEmpty()) {
            char thousands = separators.charAt(0);
            if (thousands == decimal.charAt(0)) return null;
            for (char c : separators.toCharArray()) if (c != thousands) return null;
        }
        try {
            return Long.parseLong(whole.replaceAll("\\D", "")) * 100 + Long.parseLong(money.group(4));
        } catch (NumberFormatException tooLong) {
            return null;
        }
    }

    /** Compact numbers with at least four digits ("2026-4471" gives 20264471 and 4471), and their digit runs. */
    static Set<String> numbers(String text) {
        Set<String> found = new LinkedHashSet<>();
        Matcher token = NUMBER_TOKEN.matcher(text);
        while (token.find()) {
            String value = token.group();
            String whole = value.replaceAll("[^\\p{L}\\p{N}]", "").toUpperCase(Locale.ROOT);
            int digitCount = whole.replaceAll("\\D", "").length();
            if (digitCount < 4 || whole.length() > 40) continue;
            found.add(whole);
            Matcher runs = DIGITS.matcher(value);
            while (runs.find()) if (runs.group().length() >= 4) found.add(runs.group());
        }
        return found;
    }

    /**
     * The amount to pay: on a line with the strongest label (te betalen, amount due, totaal incl.), the last amount
     * there, else the largest amount on a line labelled total that is not an excl. or VAT line.
     */
    static Long total(String text) {
        String[] lines = text.split("\\R");
        for (int strength = 0; strength < TOTAL_LABELS.size(); strength++) {
            Long best = null;
            for (int index = 0; index < lines.length; index++) {
                String line = lines[index];
                if (!TOTAL_LABELS.get(strength).matcher(line).find()) continue;
                if (strength > 0 && EXCL.matcher(line).find()) continue;
                List<Long> here = moneyOnly(line);
                /* A label above its figure ("Totaal" then "€ 244,00" on the next line). */
                if (here.isEmpty() && index + 1 < lines.length) here = moneyOnly(lines[index + 1]);
                if (here.isEmpty()) continue;
                long last = here.get(here.size() - 1);
                if (strength == 0) return last;
                if (best == null || last > best) best = last;
            }
            if (best != null) return best;
        }
        return null;
    }

    private static List<Long> moneyOnly(String line) {
        List<Long> found = new ArrayList<>();
        Matcher money = MONEY.matcher(line);
        while (money.find()) {
            Long cents = cents(money);
            if (cents != null && cents > 0) found.add(cents);
        }
        return found;
    }

    /* -------------------------------------------------------------- storage */

    /** "|244.00|51.24|", at most the column's size (the first ones kept). */
    static String amountsColumn(Set<Long> amounts) {
        List<String> values = new ArrayList<>();
        for (Long cents : amounts) values.add(BigDecimal.valueOf(cents, 2).toPlainString());
        return column(values, MAX_COLUMN);
    }

    static String column(Iterable<String> values, int most) {
        StringBuilder out = new StringBuilder("|");
        for (String value : values) {
            if (value == null || value.isEmpty() || value.indexOf('|') >= 0) continue;
            if (out.length() + value.length() + 1 > most) break;
            out.append(value).append('|');
        }
        return out.length() == 1 ? null : out.toString();
    }

    static Set<Long> amountsOf(String column) {
        Set<Long> out = new LinkedHashSet<>();
        for (String value : valuesOf(column)) {
            try {
                out.add(new BigDecimal(value).movePointRight(2).longValueExact());
            } catch (ArithmeticException | NumberFormatException ignored) {
                /* not ours */
            }
        }
        return out;
    }

    static Set<String> valuesOf(String column) {
        Set<String> out = new LinkedHashSet<>();
        if (column == null) return out;
        for (String value : column.split("\\|")) if (!value.isEmpty()) out.add(value);
        return out;
    }

    /** "244.00" for 24400. */
    static String plain(long cents) {
        return BigDecimal.valueOf(cents, 2).toPlainString();
    }

    /** How a mail or a PDF may write this amount: 244,00 244.00 1.874,30 1,874.30 1874,30 1874.30. */
    static List<String> written(long cents) {
        long euros = cents / 100;
        String decimals = String.format(Locale.ROOT, "%02d", cents % 100);
        Set<String> out = new LinkedHashSet<>();
        out.add(euros + "," + decimals);
        out.add(euros + "." + decimals);
        if (euros >= 1000) {
            String grouped = String.format(Locale.ROOT, "%,d", euros);
            out.add(grouped.replace(',', '.') + "," + decimals);
            out.add(grouped + "." + decimals);
        }
        return List.copyOf(out);
    }
}
