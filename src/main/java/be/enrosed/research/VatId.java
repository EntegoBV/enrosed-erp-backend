package be.enrosed.research;

import java.util.Locale;
import java.util.Set;

/** A plausible shape permits a VIES lookup. Even a matching local check digit never means "valid". */
record VatId(String prefix, String domestic, String problem, boolean countryMismatch) {
    private static final Set<String> VIES = Set.of("AT","BE","BG","CY","CZ","DE","DK","EE","EL","ES","FI",
            "FR","HR","HU","IE","IT","LT","LU","LV","MT","NL","PL","PT","RO","SE","SI","SK","XI");

    static VatId parse(String country, String value) {
        String declared = prefix(country);
        if (value == null || value.isBlank()) return new VatId("", "", "MISSING", false);
        if (!value.matches("[a-zA-Z0-9+*.\\p{Zs}\\t-]{1,32}")) return new VatId("", "", "FORMAT", false);
        String clean = value.toUpperCase(Locale.ROOT).replaceAll("[.\\p{Zs}\\t-]+", "");
        if (clean.isBlank() || clean.matches("NVT|GEEN|NONE|ONBEKEND|NA|UNKNOWN|PARTICULIER")) {
            return new VatId("", "", "MISSING", false);
        }
        String code = declared;
        // A French national key can itself start with two letters.
        boolean britishRegistration = "GB".equals(declared) && clean.matches("(?:SC|NI|OC|SO|NC|FC|BR)\\d{6}");
        if (!britishRegistration && clean.matches("[A-Z]{2}.*") && !("FR".equals(declared) && clean.matches("[A-Z]{2}\\d{9}")
                && !VIES.contains(prefix(clean.substring(0, 2))))) {
            code = prefix(clean.substring(0, 2));
            clean = clean.substring(2);
        }
        boolean foreign = !declared.isBlank() && !declared.equals(code)
                && !(declared.equals("GB") && code.equals("XI"));
        if (!VIES.contains(code)) return new VatId(code, clean,
                code.isBlank() || !clean.matches(".*\\d.*") ? "FORMAT" : "UNSUPPORTED", foreign);
        if ("BE".equals(code) && clean.matches("\\d{9}")) clean = "0" + clean;
        String shape = switch (code) {
            case "AT" -> "U\\d{8}";
            case "BE" -> "[01]\\d{9}";
            case "BG" -> "\\d{9,10}";
            case "CY" -> "\\d{8}[A-Z]";
            case "CZ" -> "\\d{8,10}";
            case "DE", "EE", "EL", "PT" -> "\\d{9}";
            case "DK", "FI", "HU", "LU", "MT", "SI" -> "\\d{8}";
            case "ES" -> "[A-Z0-9]\\d{7}[A-Z0-9]";
            case "FR" -> "[A-HJ-NP-Z0-9]{2}\\d{9}";
            case "HR", "IT", "LV" -> "\\d{11}";
            case "IE" -> "(?:\\d{7}[A-Z]{1,2}|\\d[A-Z+*]\\d{5}[A-Z])";
            case "LT" -> "(?:\\d{9}|\\d{12})";
            case "NL" -> "\\d{9}B\\d{2}";
            case "PL", "SK" -> "\\d{10}";
            case "RO" -> "\\d{2,10}";
            case "SE" -> "\\d{12}";
            case "XI" -> "(?:\\d{9}|\\d{12}|(?:GD|HA)\\d{3})";
            default -> throw new IllegalStateException(code);
        };
        boolean plausible = clean.matches(shape);
        if (plausible && "BE".equals(code)) {
            plausible = 97 - Integer.parseInt(clean.substring(0, 8)) % 97 == Integer.parseInt(clean.substring(8));
        }
        return new VatId(code, clean, plausible ? null : "FORMAT", foreign);
    }

    private static String prefix(String country) { return "GR".equals(country) ? "EL" : country; }

    String number() { return domestic.isBlank() ? null : prefix + domestic; }
}
