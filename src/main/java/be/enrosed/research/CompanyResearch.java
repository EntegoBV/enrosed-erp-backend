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

    public enum Kind { LOGIN, CONTACT, SALE, CUSTOMER }
    public record CustomerStatus(long customerId, Instant checkedAt, boolean running) {}
    public record Hint(String label, boolean attention) {}
    /** Only the identifiers on the stored customer, never the address, e-mail, phone or contact person. */
    public record Basis(String company, String country, String number, String issue, boolean countryMismatch,
                        boolean canSearchName) {
        static Basis of(CompanyInput input) {
            return new Basis(input.company(), input.country(), input.vat().number(), input.vat().problem(),
                    input.vat().countryMismatch(), input.canSearchName() && !input.vat().countryMismatch());
        }
    }
    public record View(String state, Instant startedAt, Instant refreshAt, Report report, Basis basis) {
        View(String state, Instant startedAt, Instant refreshAt, Report report) {
            this(state, startedAt, refreshAt, report, null);
        }
        static View empty(String state) { return new View(state, null, null, null); }
        View forCustomer(CompanyInput input) { return new View(state, startedAt, refreshAt, report, Basis.of(input)); }
    }

    /** The submitted name is always shown beside information relating to the number. */
    public record Report(String company, Vat vat, Registry registry, String aiState,
                         Fact activity, Fact founded, Revenue turnover, List<String> warnings,
                         Fact market, List<Accounts> accounts, Suggestion suggestion, boolean identityConflict,
                         Analysis analysis, List<Retained> retained) {
        public Report {
            // Records stored before these fields were added still deserialize. Redact old conflicting matches too.
            accounts = accounts == null ? List.of() : List.copyOf(accounts);
            retained = retained == null ? List.of() : List.copyOf(retained);
            identityConflict = conflict(company, vat, registry);
            if (identityConflict) {
                if (registry != null) {
                    registry = new Registry(registry.state(), registry.source(), registry.url(), registry.name(), null,
                            null, null, registry.registration(), null, null, null);
                }
                if (analysis != null && !analysis.byName()) analysis = null;
                if (analysis != null && analysis.holder() != null
                        && (!"VALID".equals(vat.status()) || vat.countryMismatch() || vat.fromMessage()
                        || !analysis.holder().number().equals(vat.number()))) analysis = analysis.withHolder(null);
                retained = analysis != null && analysis.holder() != null
                        ? retained.stream().filter(field -> "Btw-houder".equals(field.field())).toList() : List.of();
                market = null;
                activity = null;
                founded = null;
                turnover = null;
                accounts = List.of();
                suggestion = null;
            }
        }
        @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public Suggestion reviewAddress() {
            if (!identityConflict || registry != null && "FOUND".equals(registry.state())
                    && !"MATCH".equals(CompanyInput.compare(registry.name(), vat.name()))) return null;
            return Address.review(vat);
        }

        Report withSuggestion(Suggestion alternative) {
            return new Report(company, vat, registry, aiState, activity, founded, turnover, warnings,
                    market, accounts, alternative, identityConflict, analysis, retained);
        }
        Report withNote(String message) {
            var notes = new ArrayList<>(warnings);
            notes.addFirst(message);
            return new Report(company, vat, registry, aiState, activity, founded, turnover, List.copyOf(notes),
                    market, accounts, suggestion, identityConflict, analysis, retained);
        }
    }
    public record Vat(String status, String number, String name, String address, Instant checkedAt,
                      String nameMatch, boolean countryMismatch, boolean fromMessage) {}
    public record Registry(String state, String source, String url, String name, String situation,
                           String activity, String startDate, String registration, String legalForm,
                           String address, List<String> otherActivities, RegisterInfo details) {
        Registry(String state, String source, String url, String name, String situation, String activity, String startDate,
                 String registration, String legalForm, String address, List<String> otherActivities) {
            this(state, source, url, name, situation, activity, startDate, registration, legalForm, address, otherActivities, null);
        }
        public Registry {
            otherActivities = otherActivities == null ? List.of() : List.copyOf(otherActivities);
        }
    }
    public record Detail(String label, Fact fact) {}
    public record RegisterInfo(Integer sites, boolean peppolInvoices, List<Publication> publications, List<Detail> facts) {
        public RegisterInfo {
            publications = publications == null ? List.of() : List.copyOf(publications);
            facts = facts == null ? List.of() : List.copyOf(facts);
        }
        RegisterInfo(Integer sites, boolean peppolInvoices, List<Publication> publications) {
            this(sites, peppolInvoices, publications, List.of());
        }
    }
    public record Publication(String date, String subject, String url) {}
    /** Separate period-average headcount from closing full-time equivalents. No conversion between currencies. */
    public record Balance(String periodEnd, String fixedAssets, String currentAssets, String creditorsWithinYear,
                          String netCurrentAssets, String averageEmployees) {}
    public record Accounts(int year, String turnover, String netResult, String equity, String source, String url,
                           String grossMargin, String operatingProfit, String assets, String turnoverChange,
                           String staffFte, String cash, String debt, String netMargin, String equityRatio, Balance balance) {
        Accounts(int year, String turnover, String netResult, String equity, String source, String url,
                 String grossMargin, String operatingProfit, String assets, String turnoverChange,
                 String staffFte, String cash, String debt, String netMargin, String equityRatio) {
            this(year, turnover, netResult, equity, source, url, grossMargin, operatingProfit, assets, turnoverChange,
                    staffFte, cash, debt, netMargin, equityRatio, null);
        }
    }
    /** Named facts have a traceable source. Unverified model context and suggested questions are deliberately separate. */
    public record Analysis(Fact products, Fact channels, Fact reach, Fact nameActivity, String modelActivity,
                           String opportunity, String question, boolean byName, boolean accountsSearched,
                           Profile profile, NumberProfile holder) {
        Analysis withHolder(NumberProfile data) {
            return new Analysis(products, channels, reach, nameActivity, modelActivity, opportunity, question,
                    byName, accountsSearched, profile, data);
        }
    }
    /** Each link is a provider result, never a URL generated by a model. */
    public record Presence(String label, String source, String url) {}
    public record Dossier(List<Detail> findings, String role, String testOffer, String followUp,
                          String localQuestion, String translation, String language,
                          List<Presence> references, int sourcesRead, boolean partial, Presence directory) {
        public Dossier {
            findings = findings == null ? List.of() : List.copyOf(findings);
            references = references == null ? List.of() : List.copyOf(references);
        }
    }
    public record Profile(Fact positioning, Fact audience, Fact online, List<Presence> links,
                          String context, String consideration, String nextStep, boolean searched,
                          Fact classification, Fact registration, Fact legalForm, Dossier dossier) {
        Profile(Fact positioning, Fact audience, Fact online, List<Presence> links,
                String context, String consideration, String nextStep, boolean searched,
                Fact classification, Fact registration, Fact legalForm) {
            this(positioning, audience, online, links, context, consideration, nextStep, searched,
                    classification, registration, legalForm, null);
        }
        public Profile { links = links == null ? List.of() : List.copyOf(links); }
    }

    /** Evidence about an exact VAT identifier. It is never a company alias or a source for form autofill. */
    public record NumberProfile(String number, Fact activity, Fact classification, Fact registration,
                                Fact legalForm, Fact founded, Revenue turnover, Fact office, Fact reference,
                                Fact employees, String context, String question, List<Fact> sources) {
        public NumberProfile { sources = sources == null ? List.of() : List.copyOf(sources); }
    }
    public record Retained(String field, Instant checkedAt) {}
    public record Suggestion(String company, String vatNumber, String countryCode, String address, String postalCode,
                             String city, String source, String url, Instant checkedAt, boolean alternative, Fact foundBy) {}
    public record Preview(Vat vat, Suggestion suggestion, Suggestion reviewAddress) {}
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

    record Filing(Registry registry, Revenue turnover, List<Accounts> accounts) {
        Filing(Registry registry, Revenue turnover) { this(registry, turnover, List.of()); }
        static Filing unavailable(String source) {
            return new Filing(new Registry("UNAVAILABLE", source, null, null, null, null, null, null, null, null, null), null);
        }
        static Filing none() { return new Filing(null, null); }
    }
    record Web(String state, Fact activity, Fact founded, Revenue turnover, Fact market, Fact candidate,
               Address citedAddress, Analysis analysis) {
        static Web empty(String state) { return new Web(state, null, null, null, null, null, null, null); }
    }

    static boolean different(CompanyInput input, Vat vat, Registry registry) {
        return "DIFFERENT".equals(vat.nameMatch())
                || registry != null && "DIFFERENT".equals(CompanyInput.compare(input.company(), registry.name()));
    }

    static boolean conflict(String name, Vat vat, Registry registry) {
        return vat.countryMismatch() || "DIFFERENT".equals(vat.nameMatch())
                || registry != null && "DIFFERENT".equals(CompanyInput.compare(name, registry.name()));
    }

    static Report combine(CompanyInput input, Vat vat, Filing filing, Web web) {
        Registry register = filing.registry();
        List<String> notes = new ArrayList<>();
        if (vat.fromMessage()) notes.add("Btw-nummer herkend in het bericht. Controleer het met de aanvrager.");
        if (vat.countryMismatch()) notes.add("Het btw-land wijkt af van het opgegeven bedrijfsland.");
        if (different(input, vat, register)) {
            notes.add("De naam bij dit nummer wijkt af van de opgegeven bedrijfsnaam. Controleer of het om dezelfde onderneming gaat.");
        } else if ("VALID".equals(vat.status()) && "UNKNOWN".equals(vat.nameMatch())) {
            notes.add("VIES bevestigt het nummer zonder de bedrijfsnaam te bevestigen.");
        }
        if ("MISSING".equals(vat.status())) notes.add("Er is geen btw-nummer opgegeven. Een naam alleen bewijst de identiteit niet.");
        if ("FORMAT".equals(vat.status())) {
            notes.add("Controleer de landcode, lengte en cijfers van het btw-nummer. Het opgegeven nummer kon niet naar VIES.");
        }
        if ("UNSUPPORTED".equals(vat.status())) {
            if (CompaniesHouse.isCompanyNumber(input)) {
                notes.add(register != null && "FOUND".equals(register.state()) && !different(input, vat, register)
                        ? "Dit nummer hoort bij een inschrijving bij Companies House. Vraag het Britse btw-nummer apart op en controleer het bij HMRC."
                        : "Dit lijkt op een Brits bedrijfsnummer. Controleer het btw-nummer apart bij HMRC.");
            } else notes.add("Dit btw-land valt buiten VIES. Controleer het nummer bij de lokale belastingdienst.");
        }
        if ("INVALID".equals(vat.status())) {
            notes.add("VIES bevestigt geen registratie voor EU-handel. Vraag de klant het nummer te controleren.");
        }
        if ("UNAVAILABLE".equals(vat.status())) notes.add("VIES kon geen uitsluitsel geven. Probeer het later opnieuw.");
        if (register != null && "UNAVAILABLE".equals(register.state())) {
            notes.add(register.source() + " is tijdelijk niet bereikbaar.");
        }
        if (!conflict(input.company(), vat, register) && register != null && "INACTIVE".equals(register.situation())) {
            notes.add("Volgens het register is deze onderneming niet actief.");
        }
        if (web.activity() != null || web.market() != null || web.founded() != null || web.turnover() != null) {
            if (!"VALID".equals(vat.status()) && (register == null || register.name() == null)) {
                notes.add("Het webonderzoek is op naam uitgevoerd. Controleer de bron om naamgenoten uit te sluiten.");
            }
        }
        Fact founded = register != null && register.startDate() != null
                ? new Fact(register.startDate().substring(0, 4), register.source(), register.url()) : web.founded();
        return new Report(input.company(), vat, register, web.state(), web.activity(), founded,
                filing.turnover() != null ? filing.turnover() : web.turnover(), List.copyOf(notes), web.market(),
                filing.accounts(), Address.suggest(input, vat, register, web.citedAddress(), null),
                conflict(input.company(), vat, register), web.analysis(), List.of());
    }
}
