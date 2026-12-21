package be.enrosed.research;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.Year;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;

import static be.enrosed.research.CompanyResearch.*;
import static be.enrosed.research.CompanyWebSearch.Evidence;

/** Deterministic fields in a cited register excerpt. Never map a registration date to incorporation. */
final class RegisterEvidence {
    private final List<Evidence> evidence;
    Fact classification, registration, legalForm, office, reference, employees;

    RegisterEvidence(List<Evidence> evidence) {
        this.evidence = evidence.stream().filter(Evidence::exactEntity).toList();
        for (var item : this.evidence) {
            String text = item.text().replaceAll("[*|\\p{Z}\\s]+", " ");
            if (classification == null) {
                var code = match(text, "(?:(?:cod(?:ice)?\\.?\\s+)?ATECO(?:\\s+2025)?|classificazione ATECO)\\s*[:\\-]?\\s*(\\d{2}\\.?\\d{2}\\.?\\d{2})(?!\\d)");
                if (code != null) {
                    String digits = code.replace(".", "");
                    classification = item.fact("ATECO " + digits.substring(0, 2) + "." + digits.substring(2, 4) + "." + digits.substring(4));
                }
            }
            if (registration == null) {
                var date = match(text, "(?:data (?:di )?iscrizione|datum (?:van )?inschrijving|date d.immatriculation|registration date)\\s*:?\\s*(\\d{1,2}[./-]\\d{1,2}[./-]\\d{4})");
                if (date != null) {
                    var fields = date.split("[./-]");
                    try {
                        var parsed = LocalDate.of(Integer.parseInt(fields[2]), Integer.parseInt(fields[1]), Integer.parseInt(fields[0]));
                        if (parsed.getYear() >= 1600 && !parsed.isAfter(LocalDate.now())) registration = item.fact(parsed.toString());
                    } catch (DateTimeException ignored) { /* Ambiguous publication. */ }
                }
            }
            if (legalForm == null) {
                var form = match(text, "forma giuridica\\s*:?\\s*(impresa individuale|ditta individuale|societ[àa] (?:per azioni|a responsabilit[àa] limitata(?: semplificata)?|in nome collettivo|in accomandita semplice|cooperativa))\\b");
                if (form != null) legalForm = item.fact(form.matches("(?iu).*individuale") ? "Eenmanszaak" : form);
            }
            if (reference == null) {
                String rea = match(text, "\\b(?:n\\.?\\s*)?REA\\s*:?\\s*((?:[A-Z]{2}\\s*[- ]\\s*)?\\d{4,9})(?!\\d)");
                if (rea != null) reference = item.fact("REA " + rea);
            }
            if (employees == null) {
                var staff = Pattern.compile("(?iu)\\bdipendenti\\s*:?\\s*(\\d{1,7})\\s*\\(((?:19|20)\\d{2})\\)").matcher(text);
                if (staff.find() && Integer.parseInt(staff.group(2)) <= Year.now().getValue())
                    employees = item.fact(staff.group(1) + " (" + staff.group(2) + ")");
            }
            if (office == null) {
                String address = match(text, "\\b(?:indirizzo|sede legale)\\s*:?\\s*((?:via|viale|piazza|corso|strada|vicolo|largo|contrada) [\\p{L}\\p{M} .,’'/°\\d-]{3,125}?\\s*[-,]?\\s+\\d{5}\\s*[-,]?\\s+[\\p{L}\\p{M} .’'-]{2,65}?\\s*\\([A-Z]{2}\\))");
                if (address != null) office = item.fact(address);
            }
        }
    }

    private static String match(String text, String rule) {
        var matcher = Pattern.compile("(?iu)" + rule).matcher(text);
        return matcher.find() ? matcher.group(1).strip() : null;
    }

    NumberProfile profile(String number, Fact activity, Fact founded, Revenue amount, String context, String question) {
        var sources = new LinkedHashMap<String, Fact>();
        for (var item : evidence) sources.putIfAbsent(item.url(), item.fact("Bedrijfsfiche op btw-nummer"));
        return new NumberProfile(number, activity, classification, registration, legalForm, founded, amount, office, reference,
                employees, context, question, sources.values().stream().limit(4).toList());
    }
}
