package be.enrosed.shared;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/** Belgian structured communication (OGM/BBA) and the old free-text invoice reference. */
public final class PaymentReference {
    private PaymentReference() {}

    public static String normalized(String value) {
        return value == null ? "" : value.replace('/', '-');
    }

    /** One namespace for all invoice journals. Avoid leading zeroes even on numeric imports. */
    public static String forInvoice(long salesOrderId) {
        if (salesOrderId <= 0 || salesOrderId > 8_999_999_999L) {
            throw new IllegalArgumentException("Invoice id outside the structured reference range");
        }
        long base = 1_000_000_000L + salesOrderId;
        return formatted(Long.toString(base) + String.format(Locale.ROOT, "%02d", check(base)));
    }

    private static int check(long base) {
        int rest = (int) (base % 97);
        return rest == 0 ? 97 : rest;
    }

    public static boolean validDigits(String digits) {
        return digits != null && digits.matches("[0-9]{12}")
                && check(Long.parseLong(digits.substring(0, 10))) == Integer.parseInt(digits.substring(10));
    }

    private static String formatted(String digits) {
        return "+++" + digits.substring(0, 3) + "/" + digits.substring(3, 7) + "/" + digits.substring(7) + "+++";
    }

    /** A malformed or ambiguous OGM must not silently fall back to a match on amount. */
    public record Reading(boolean present, String reference) {}
    private static final Reading NONE = new Reading(false, null);
    private static final Reading UNCLEAR = new Reading(true, null);
    // Keep in sync with web shared/structured-reference.ts and iOS BankSuggestions.Remittance.
    private static final String MARK = "(?:\\+{3}|\\*{3})";
    private static final String SEPARATOR = "(?:\\s*/\\s*|\\s+)";
    private static final Pattern TOKEN = Pattern.compile("(?:(" + MARK + ")\\s*|(?<![\\p{L}\\p{N}+*]))"
            + "([0-9]{12}|[0-9]{3}" + SEPARATOR + "[0-9]{4}" + SEPARATOR + "[0-9]{5})"
            + "(?:\\s*(" + MARK + ")|(?![\\p{L}\\p{N}+*]))", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern MARKED_NUMBER = Pattern.compile(MARK + "\\s*[0-9]|[0-9]\\s*" + MARK,
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern IBAN_PREFIX = Pattern.compile("\\b[A-Za-z]{2}[0-9]{2}\\s+$",
            Pattern.UNICODE_CHARACTER_CLASS);

    /** Bank feeds carry the printed reference or its twelve digits, sometimes surrounded by other text. */
    public static Reading read(String line) {
        if (line == null || line.isBlank()) return NONE;
        var hit = TOKEN.matcher(line);
        if (!hit.find()) return MARKED_NUMBER.matcher(line).find() ? UNCLEAR : NONE;
        String before = line.substring(0, hit.start());
        String after = line.substring(hit.end());
        if (!Objects.equals(hit.group(1), hit.group(3))
                || MARKED_NUMBER.matcher(before).find() || MARKED_NUMBER.matcher(after).find()
                || (hit.group(1) == null && IBAN_PREFIX.matcher(before).find())) return UNCLEAR;
        String digits = hit.group(2).replaceAll("[^0-9]", "");
        return hit.find() || !validDigits(digits) ? UNCLEAR : new Reading(true, formatted(digits));
    }
}
