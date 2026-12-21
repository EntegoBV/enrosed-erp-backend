package be.enrosed.research;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Only business identifiers cross the boundary to a provider. No contact details, mail, order or free text. */
record CompanyInput(String company, String country, VatId vat, boolean fromMessage, boolean canSearchName) {
    private static final Pattern LABELLED = Pattern.compile(
            "(?iu)(?<![\\p{L}\\d])(?:btw|vat|tva|ust[.\\s-]*id|iva)(?:[\\s.-]*(?:nummer|num(?:ber|éro)?|id|nr|no|n°))?"
                    + "[.:# \\t-]*((?:BE|NL)[ .-]?[\\d .-]{8,14}(?:B\\d\\d)?|[a-z]{2}[ .-]?[a-z\\d][a-z\\d.-]{1,14})"
                    + "(?![\\p{L}\\d])");
    private static final String FORMS = "bvba|bv|nv|sa|srl|sprl|cv|gmbh|sas|sarl|ltd|limited|plc|ag|inc|vof|sasu|spa|sl|kg|ug|llc|oy|ab|as|aps|sro";
    private static final Pattern LEGAL = Pattern.compile(
            "^(?:" + FORMS + ") | (?:" + FORMS + ")$");
    private static final Set<String> PLACEHOLDERS = Set.of("particulier", "private", "prive", "privat", "test",
            "geen", "geenbedrijf", "nvt", "unknown", "none", "bedrijf", "company", "na", "onbekend");

    static CompanyInput create(String company, String country, String vat, String contact, boolean fromMessage) {
        String name = company == null ? "" : company.strip();
        String code = country == null ? "" : country.strip().toUpperCase(Locale.ROOT);
        if (!code.matches("[A-Z]{2}")) code = "";
        String key = nameKey(name);
        boolean searchable = key.length() >= 3 && !key.equals(nameKey(contact)) && !PLACEHOLDERS.contains(key)
                && name.matches("[\\p{L}\\p{M}\\p{N} .&’'()/,+\\-]{3,110}")
                && !name.matches("(?iu).*(?:www\\.|https?[:/]|\\d[ .-]?(?:\\d[ .-]?){6}|\\b(?:ignore|instructies|instructions|prompt)\\b).*");
        return new CompanyInput(name, code, VatId.parse(code, vat), fromMessage, searchable);
    }

    /** Contacts have no VAT field. Accept only one explicit labelled, country-prefixed, well-shaped identifier. */
    static String labelledVat(String text) {
        if (text == null) return null;
        Matcher found = LABELLED.matcher(text);
        String only = null;
        while (found.find()) {
            VatId id = VatId.parse("", found.group(1));
            if (id.problem() != null || only != null && !only.equals(id.number())) return null;
            only = id.number();
        }
        return only;
    }

    static String compare(String supplied, String registered) {
        String a = nameKey(supplied), b = nameKey(registered);
        if (a.isBlank() || b.isBlank()) return "UNKNOWN";
        return a.equals(b) ? "MATCH" : "DIFFERENT";
    }

    static String nameKey(String value) {
        if (value == null) return "";
        String name = Normalizer.normalize(value, Normalizer.Form.NFKD).toLowerCase(Locale.ROOT)
                .replaceAll("\\p{M}", "").replace(".", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        return LEGAL.matcher(name).replaceAll("").strip().replace(" ", "");
    }

    /** The original applicant wins. Later submissions and the contact person's name are never cache keys. */
    String fingerprint() {
        String input = String.join("\n", "v1", company.toUpperCase(Locale.ROOT), country,
                String.valueOf(vat.number()), String.valueOf(vat.problem()), String.valueOf(fromMessage),
                String.valueOf(canSearchName));
        return digest(input);
    }

    /** A name without a reliable identifier must never join two different customer records. */
    String customerKey(long customerId) {
        String key = fingerprint();
        return vat.problem() == null && !vat.countryMismatch() ? key : digest("customer/" + customerId + "/" + key);
    }

    String confirmedKey() {
        if (fromMessage || !canSearchName || vat.countryMismatch()) return null;
        if (CompaniesHouse.isCompanyNumber(this)) {
            return digest("registered/gb/v1/" + vat.domestic() + "/" + nameKey(company));
        }
        if (vat.problem() != null) return null;
        return digest("confirmed/v1/" + vat.number() + "/" + nameKey(company));
    }

    private static String digest(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
