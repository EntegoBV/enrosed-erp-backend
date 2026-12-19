package be.enrosed.research;

import be.enrosed.shared.DocumentFormat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.Year;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;

/** Only the staff endpoints return these types. No research is added to a customer, quote or public response. */
public final class CompanyResearch {
    private CompanyResearch() {}

    public enum Kind { LOGIN, CONTACT, SALE }
    public record Hint(String label, boolean attention) {}
    public record View(String state, Instant startedAt, Instant refreshAt, Report report) {
        static View empty(String state) { return new View(state, null, null, null); }
    }

    /** The submitted name is always shown beside information relating to the number. */
    public record Report(String company, Vat vat, Registry registry, String aiState,
                         Fact activity, Fact founded, Revenue turnover, List<String> warnings) {
        Report withNote(String message) {
            var notes = new ArrayList<>(warnings);
            notes.addFirst(message);
            return new Report(company, vat, registry, aiState, activity, founded, turnover, List.copyOf(notes));
        }
    }
    public record Vat(String status, String number, String name, String address, Instant checkedAt,
                      String nameMatch, boolean countryMismatch, boolean fromMessage) {}
    public record Registry(String state, String source, String url, String name, String situation,
                           String activity, String startDate) {}
    public record Fact(String text, String source, String url) {}
    public record Revenue(String amount, int year, String source, String url) {
        static Revenue reported(BigDecimal amount, String currency, int year, String source, String url) {
            if (amount == null || amount.signum() < 0 || amount.precision() > 19 || amount.scale() < -16
                    || amount.scale() > 6 || year < 1900 || year > Year.now().getValue()
                    || url == null || currency == null || !currency.matches("[A-Z]{3}")) return null;
            try {
                Currency.getInstance(currency);
                return new Revenue(DocumentFormat.money(amount) + " " + currency, year, source, url);
            } catch (IllegalArgumentException unknownCurrency) {
                return null;
            }
        }
    }

    record Filing(Registry registry, Revenue turnover) {
        static Filing unavailable(String source) {
            return new Filing(new Registry("UNAVAILABLE", source, null, null, null, null, null), null);
        }
        static Filing none() { return new Filing(null, null); }
    }
    record Web(String state, Fact activity, Fact founded, Revenue turnover) {
        static Web empty(String state) { return new Web(state, null, null, null); }
    }

    static boolean different(CompanyInput input, Vat vat, Registry registry) {
        return "DIFFERENT".equals(vat.nameMatch())
                || registry != null && "DIFFERENT".equals(CompanyInput.compare(input.company(), registry.name()));
    }

    static Report combine(CompanyInput input, Vat vat, Filing filing, Web web) {
        Registry register = filing.registry();
        List<String> notes = new ArrayList<>();
        if (vat.fromMessage()) notes.add("Btw-nummer herkend in het bericht. Controleer het met de aanvrager.");
        if (vat.countryMismatch()) notes.add("Het btw-land wijkt af van het opgegeven bedrijfsland.");
        if (different(input, vat, register)) {
            notes.add("De naam bij dit nummer wijkt af van de aanvraag. Controleer de handelsnaam en de aanvrager.");
        } else if ("VALID".equals(vat.status()) && "UNKNOWN".equals(vat.nameMatch())) {
            notes.add("VIES bevestigt het nummer zonder de bedrijfsnaam te bevestigen.");
        }
        if ("FORMAT".equals(vat.status())) {
            notes.add("Controleer de landcode, lengte en cijfers van het btw-nummer. VIES is nog niet geraadpleegd.");
        }
        if ("UNSUPPORTED".equals(vat.status())) notes.add("Dit btw-land valt buiten VIES. Controleer het nummer bij de lokale belastingdienst.");
        if ("INVALID".equals(vat.status())) {
            notes.add("VIES bevestigt geen registratie voor EU-handel. Vraag de klant het nummer te controleren.");
        }
        if ("UNAVAILABLE".equals(vat.status())) notes.add("VIES kon geen uitsluitsel geven. Probeer het later opnieuw.");
        if (register != null && "UNAVAILABLE".equals(register.state())) {
            notes.add(register.source() + " is tijdelijk niet bereikbaar.");
        }
        if (register != null && "INACTIVE".equals(register.situation())) {
            notes.add("Volgens het register is deze onderneming niet actief.");
        }
        if (web.activity() != null || web.founded() != null || web.turnover() != null) {
            if (!"VALID".equals(vat.status()) && (register == null || register.name() == null)) {
                notes.add("Mogelijke naamsgenoot. Controleer de bron voordat je deze gegevens gebruikt.");
            }
        }
        Fact founded = register != null && register.startDate() != null
                ? new Fact(register.startDate().substring(0, 4), register.source(), register.url()) : web.founded();
        return new Report(input.company(), vat, register, web.state(), web.activity(), founded,
                filing.turnover() != null ? filing.turnover() : web.turnover(), List.copyOf(notes));
    }
}
