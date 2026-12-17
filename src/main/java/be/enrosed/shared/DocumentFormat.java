package be.enrosed.shared;

import io.quarkus.qute.TemplateExtension;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.util.Locale;

/**
 * Formatting helpers for the quote template.
 *
 * A customer document should look Belgian: dot for thousands, comma for
 * decimals. And percentages with one decimal, not four.
 */
@TemplateExtension
public class DocumentFormat {

    private static final Locale LOCALE = Locale.forLanguageTag("nl-BE");
    private static final java.time.format.DateTimeFormatter DATE =
            java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /**
     * Since LEGACY_UNTIL (December 2026) every amount reads with two decimals, rounded up at the third
     * (the owner's rule): 17.2763 reads 17,28, 2.5 reads 2,50. The hair of tolerance keeps
     * a stored 2-decimal amount, or one that picked up a rounding speck, from climbing a cent.
     * Below zero the size is rounded up: -12.341 reads -12,35. Only for what is shown; the
     * stored value and every sum keep their own figures.
     */
    public static BigDecimal cents(BigDecimal value) {
        if (value == null) return BigDecimal.ZERO.setScale(2);
        BigDecimal size = value.abs().subtract(HAIR).setScale(2, RoundingMode.CEILING).max(BigDecimal.ZERO.setScale(2));
        return value.signum() < 0 ? size.negate() : size;
    }

    /** Whether a price is a whole number of cents, so quantity x price is exactly what it reads. */
    public static boolean wholeCents(BigDecimal value) {
        return value == null || value.stripTrailingZeros().scale() <= 2;
    }

    private static final BigDecimal HAIR = new BigDecimal("0.000000001");

    private static String twoDecimals(BigDecimal value) {
        NumberFormat format = NumberFormat.getNumberInstance(LOCALE);
        format.setMinimumFractionDigits(2);
        format.setMaximumFractionDigits(2);
        return format.format(cents(value));
    }

    /** Bedrag in euro: 8.710,42 EUR */
    public static String eur(BigDecimal value) {
        return twoDecimals(value) + " EUR";
    }

    /** Piece price: two decimals, rounded up, like every amount. */
    public static String unit(BigDecimal value) {
        return twoDecimals(value) + " EUR";
    }

    /**
     * Piece price on a document for someone outside: a stored price that is not whole cents
     * (a converted purchase price, a container-cost line) gets "≈ ", because quantity x price
     * is then not exactly the line amount beside it.
     */
    public static String approxUnit(BigDecimal value) {
        return (wholeCents(value) ? "" : "≈ ") + unit(value);
    }

    /** Percentage without superfluous zeroes: 6 %, 6.5 %. */
    public static String pct(BigDecimal value) {
        if (value == null) return "0 %";
        BigDecimal rounded = value.setScale(1, RoundingMode.HALF_UP).stripTrailingZeros();
        NumberFormat format = NumberFormat.getNumberInstance(LOCALE);
        format.setMaximumFractionDigits(1);
        return format.format(rounded) + " %";
    }

    /** Money for dense tables: 8.710,42 - the column header names the unit. */
    public static String money(BigDecimal value) {
        return twoDecimals(value);
    }

    /** Piece price for dense tables: two decimals, rounded up. */
    public static String moneyUnit(BigDecimal value) {
        return twoDecimals(value);
    }

    /** {@link #moneyUnit} with "≈ " in front when the stored price is not whole cents; see {@link #approxUnit}. */
    public static String approxMoneyUnit(BigDecimal value) {
        return (wholeCents(value) ? "" : "≈ ") + moneyUnit(value);
    }

    /**
     * The piece price as documents printed it until 2026-12-17: up to three decimals, half even.
     * Only for a quote or invoice that left before {@link #LEGACY_UNTIL}, so it renders again
     * exactly as it was sent.
     */
    public static String legacyUnit(BigDecimal value) {
        NumberFormat format = NumberFormat.getNumberInstance(LOCALE);
        format.setMinimumFractionDigits(2);
        format.setMaximumFractionDigits(3);
        return format.format(value == null ? BigDecimal.ZERO : value) + " EUR";
    }

    /**
     * The release of the two decimals (Brussels time). A quote or invoice that left the house before it
     * keeps its three-decimal piece prices and its half-up catalogue prices; everything later, and every
     * concept, reads by the new rule.
     */
    public static final java.time.Instant LEGACY_UNTIL = java.time.LocalDateTime.of(2026, 12, 17, 21, 10)
            .atZone(java.time.ZoneId.of("Europe/Brussels")).toInstant();

    /** Not for money: a quantity or a weight with at most one decimal. */
    public static String amount(BigDecimal value) {
        NumberFormat format = NumberFormat.getNumberInstance(LOCALE);
        format.setMaximumFractionDigits(1);
        return format.format(value == null ? BigDecimal.ZERO : value);
    }

    /** Datum in Belgische notatie: 25/05/2026. */
    public static String be(java.time.LocalDate date) {
        return date == null ? "" : date.format(DATE);
    }

    /** Also works on the dates that arrive as text. */
    public static String beDate(String isoDate) {
        if (isoDate == null || isoDate.isBlank()) return "";
        try {
            return java.time.LocalDate.parse(isoDate).format(DATE);
        } catch (Exception e) {
            return isoDate;
        }
    }

    /**
     * Turns 2026-W42 into "week 42 (12/10 - 18/10/2026)".
     *
     * The raw notation is fine in a field but not on a quote: a customer
     * should not have to look up when week 42 falls.
     */
    public static String week(String isoWeek) {
        if (isoWeek == null || isoWeek.isBlank()) return "";
        java.util.regex.Matcher match =
                java.util.regex.Pattern.compile("^(\\d{4})-W(\\d{1,2})$").matcher(isoWeek.trim());
        if (!match.matches()) return isoWeek;

        int year = Integer.parseInt(match.group(1));
        int number = Integer.parseInt(match.group(2));
        try {
            java.time.LocalDate monday = java.time.LocalDate.of(year, 1, 4)
                    .with(java.time.temporal.WeekFields.ISO.weekOfWeekBasedYear(), number)
                    .with(java.time.DayOfWeek.MONDAY);
            java.time.LocalDate sunday = monday.plusDays(6);
            return "week %d (%s - %s)".formatted(number,
                    monday.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM")),
                    sunday.format(DATE));
        } catch (RuntimeException e) {
            return "week " + number;
        }
    }

    public static boolean isPositive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    /** "0,048 m³" for a volume; null when there is none. */
    public static String cbm(java.math.BigDecimal cbm) {
        String number = cbmNumber(cbm);
        return number == null ? null : number + " m\u00b3";
    }

    /** "9 kg", "0,8 kg": a weight with at most two decimals, or null when unknown. */
    public static String kg(java.math.BigDecimal kg) {
        if (kg == null || kg.signum() <= 0) return null;
        return kg.setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
                .replace('.', ',') + " kg";
    }

    /** "0,05": a volume with two decimals, the way every PDF prints m³; a sliver keeps three. */
    public static String cbmNumber(java.math.BigDecimal cbm) {
        if (cbm == null || cbm.signum() <= 0) return null;
        java.math.BigDecimal rounded = cbm.setScale(2, java.math.RoundingMode.HALF_UP);
        if (rounded.signum() == 0) {
            rounded = cbm.setScale(3, java.math.RoundingMode.HALF_UP).stripTrailingZeros();
        }
        return rounded.toPlainString().replace('.', ',');
    }
}
