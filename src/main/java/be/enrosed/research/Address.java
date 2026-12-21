package be.enrosed.research;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

import static be.enrosed.research.CompanyResearch.*;

/** Derive a proposed registered office, never a delivery address. No ERP address is sent to any provider. */
record Address(String street, String postalCode, String city) {
    private static final String VIES = "https://ec.europa.eu/taxation_customs/vies/?locale=nl";
    private static final Pattern TOWN = Pattern.compile("[\\p{L}\\p{M}][\\p{L}\\p{M} .’'()/\\-]{1,89}");

    static Suggestion suggest(CompanyInput input, Vat vat, Registry registry, Address cited, Fact alternative) {
        if (conflict(input.company(), vat, registry) || input.vat().problem() != null || vat.number() == null) return null;
        boolean valid = "VALID".equals(vat.status());
        boolean found = registry != null && "FOUND".equals(registry.state());
        if (found && "INACTIVE".equals(registry.situation())) return null;
        if (!valid && (!found || !"UNAVAILABLE".equals(vat.status()))) return null;
        String legalName = found && registry.name() != null ? registry.name() : vat.name();
        if (legalName == null || (!input.company().isBlank() && !"MATCH".equals(CompanyInput.compare(input.company(), legalName)))) return null;
        // A number found by name is a separate proposal. The original number and its VIES verdict never change.
        if (alternative != null && (!valid || !"MATCH".equals(vat.nameMatch()))) return null;
        String country = switch (input.vat().prefix()) {
            case "EL" -> "GR";
            case "XI" -> "GB";
            default -> input.vat().prefix();
        };
        Address official = parse(country, vat.address(), cited);
        Address registered = found ? parse(country, registry.address(), cited) : null;
        boolean useRegister = found && (registered != null || official == null);
        Address address = registered != null ? registered : official;
        if (official != null && registered != null && !official.equivalent(registered, country)) {
            // Different official offices: keep both raw sources visible for manual review.
            address = null;
        }
        return new Suggestion(legalName, valid ? vat.number() : null, country,
                address == null ? null : address.street(), address == null ? null : address.postalCode(),
                address == null ? null : address.city(), useRegister ? registry.source() : "EU VIES",
                useRegister ? registry.url() : VIES, vat.checkedAt(), alternative != null, alternative);
    }

    /**
     * A different name is not proof of an alias. Keep this out of the automatic suggestion field
     * (including for older clients). Only the VIES office may be reviewed, never the number or name.
     */
    static Suggestion review(Vat vat) {
        if (vat == null || vat.fromMessage() || vat.countryMismatch() || !"VALID".equals(vat.status())
                || !"DIFFERENT".equals(vat.nameMatch()) || vat.name() == null || vat.checkedAt() == null) return null;
        VatId id = VatId.parse("", vat.number());
        if (id.problem() != null || !vat.number().equals(id.number())) return null;
        String country = switch (id.prefix()) {
            case "EL" -> "GR";
            case "XI" -> "GB";
            default -> id.prefix();
        };
        Address address = parse(country, vat.address(), null);
        return address == null ? null : new Suggestion(null, null, country, address.street(), address.postalCode(),
                address.city(), "EU VIES", VIES, vat.checkedAt(), false, null);
    }

    /** If the model helped split an address, every token in order must match a verified public record. */
    static Address parse(String country, String raw, Address cited) {
        if (raw == null || raw.length() > 350) return null;
        String code = switch (country) {
            case "BE", "AT", "LU", "DK", "CY", "HU", "SI", "BG" -> "\\d{4}";
            case "NL" -> "\\d{4}\\s?[A-Za-z]{2}";
            case "FR", "DE", "ES", "IT", "FI", "EE", "HR", "LT" -> "\\d{5}";
            case "CZ", "SK", "SE", "GR" -> "\\d{3}\\s?\\d{2}";
            case "PT" -> "\\d{4}-\\d{3}";
            case "PL" -> "\\d{2}-\\d{3}";
            case "RO" -> "\\d{6}";
            case "IE" -> "[A-Za-z]\\d[\\dWw]\\s?[A-Za-z0-9]{4}";
            case "GB" -> "[Bb][Tt]\\d{1,2}\\s?\\d[A-Za-z]{2}";
            default -> null;
        };
        if (code == null) return null;
        String text = raw.strip().replaceAll("\\s+", " ");
        if ("FR".equals(country)) text = text.replaceFirst("^\\.\\s+", "");
        if ("BE".equals(country)) text = text.replaceFirst("(?iu),\\s*(belgium|belgië|belgique|belgien|BE)$", "");
        // Italian last lines end in CAP + locality + province, sometimes in parentheses.
        if ("IT".equals(country)) {
            text = text.replaceFirst("(?iu)\\s*,?\\s+(?:ITALIA|ITALY)$", "")
                    .replaceFirst("(?iu)(\\b\\d{5}\\s+\\p{L}.*?)\\s+(?:\\([A-Z]{2}\\)|[A-Z]{2})$", "$1");
        }
        if (cited != null && cited.plausible(code) && cited.key().equals(compact(text))) return cited.formatted(country);
        var match = Pattern.compile("^(.+?)\\s*,?\\s+(?:(?:" + country + ")-)?(" + code + ")\\s+(.+)$",
                Pattern.CASE_INSENSITIVE).matcher(text);
        if (!match.matches()) return null;
        Address parsed = new Address(match.group(1).strip(), match.group(2), match.group(3).strip());
        return parsed.plausible(code) ? parsed.formatted(country) : null;
    }

    private boolean plausible(String code) {
        return street != null && postalCode != null && city != null && postalCode.matches(code) && TOWN.matcher(city).matches()
                && street.matches("[\\p{L}\\p{M}\\d .,'’()°/\\-]{3,145}") && street.matches(".*\\p{L}.*")
                && street.matches(".*\\d.*") && !street.contains("  ") && !city.contains("  ");
    }

    private Address formatted(String country) {
        if (!"NL".equals(country)) return this;
        String code = postalCode.replace(" ", "").toUpperCase(Locale.ROOT);
        return new Address(street, code.substring(0, 4) + " " + code.substring(4), city);
    }

    private boolean equivalent(Address other, String country) {
        if (key().equals(other.key())) return true;
        if (!"FR".equals(country) || !postalCode.equals(other.postalCode) || !compact(city).equals(compact(other.city))) return false;
        return frenchStreet(street).equals(frenchStreet(other.street));
    }

    private static String frenchStreet(String street) {
        return compact(street.toUpperCase(Locale.ROOT).replaceAll("\\bBD\\b", "BOULEVARD")
                .replaceAll("\\bAV\\b", "AVENUE").replaceAll("\\bRTE\\b", "ROUTE").replaceAll("\\bR\\b", "RUE"));
    }

    private String key() { return compact(street + postalCode + city); }
    private static String compact(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKD).toUpperCase(Locale.ROOT).replaceAll("[^\\p{L}\\d]", "");
    }
}
