package be.enrosed.research;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.TreeMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

import static be.enrosed.research.CompanyResearch.*;

/** VIES decides only intra-EU VAT validity. Company registers are separate evidence. */
@ApplicationScoped
public class CompanyRegisters {
    private static final Logger LOG = Logger.getLogger(CompanyRegisters.class);
    private static final String VIES = "https://ec.europa.eu/taxation_customs/vies/rest-api/check-vat-number";
    private static final String BELGIUM = "KBO via Busibee";
    private static final String FRANCE = "Annuaire des Entreprises";
    private static final String GLEIF = "GLEIF · LEI";
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json;
    private final Properties activities = new Properties();

    public CompanyRegisters(ObjectMapper mapper) throws IOException {
        try (var source = CompanyRegisters.class.getResourceAsStream("/research/nace-bel-nl.properties")) {
            activities.load(new InputStreamReader(source, StandardCharsets.UTF_8));
        }
        this.json = mapper.copy().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    Vat check(CompanyInput company) {
        VatId id = company.vat();
        if (id.problem() != null) return new Vat(id.problem(), id.number(), null, null, null, "UNKNOWN",
                id.countryMismatch(), company.fromMessage());
        Answer answer = answer(id);
        return new Vat(answer.state(), id.number(), answer.name(), answer.address(), answer.time(),
                CompanyInput.compare(company.company(), answer.name()), id.countryMismatch(), company.fromMessage());
    }

    private record Answer(String state, String name, String address, Instant time) {}
    private final Map<String, Answer> checked = new HashMap<>();

    /** VIES limits simultaneous checks. Coalesce only near-simultaneous calls, comparing each name independently. */
    private synchronized Answer answer(VatId id) {
        checked.values().removeIf(previous -> previous.time().isBefore(Instant.now().minusSeconds(20)));
        if (checked.containsKey(id.number())) return checked.get(id.number());
        Answer result = lookup(id, false);
        if (result == null && !Thread.currentThread().isInterrupted()) result = lookup(id, true);
        if (result == null) return new Answer("UNAVAILABLE", null, null, Instant.now());
        checked.put(id.number(), result);
        return result;
    }

    private Answer lookup(VatId id, boolean retry) {
        try {
            HttpRequest.Builder request;
            if (retry) {
                String url = "https://ec.europa.eu/taxation_customs/vies/rest-api/ms/" + id.prefix() + "/vat/"
                        + id.domestic().replace("+", "%2B");
                request = HttpRequest.newBuilder(URI.create(url)).GET();
            } else {
                String body = json.writeValueAsString(Map.of("countryCode", id.prefix(), "vatNumber", id.domestic()));
                request = HttpRequest.newBuilder(URI.create(VIES)).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body));
            }
            JsonNode reply = send(request, retry ? 12 : 9, 65_536);
            JsonNode valid = reply.path(retry ? "isValid" : "valid");
            if (!valid.isBoolean() || reply.path("errorWrappers").size() > 0
                    || !id.domestic().equals(reply.path("vatNumber").asText())) return null;
            if (retry) {
                // isValid=false alone also covers service outages on this endpoint.
                if (!(valid.booleanValue() ? "VALID" : "INVALID").equals(reply.path("userError").asText())
                        || !id.domestic().equals(reply.path("originalVatNumber").asText())) return null;
            } else if (!id.prefix().equals(reply.path("countryCode").asText())) return null;
            if (!valid.booleanValue()) return new Answer("INVALID", null, null, Instant.now());
            return new Answer("VALID", field(reply, "name", 220), field(reply, "address", 350), Instant.now());
        } catch (IOException | RuntimeException failed) {
            LOG.warnf("Company VAT service unavailable (%s)", failed.getClass().getSimpleName());
            return null;
        }
    }

    Filing filing(CompanyInput company, Vat vat) {
        VatId id = company.vat();
        if (CompaniesHouse.isCompanyNumber(company) && company.canSearchName() && !company.fromMessage()) {
            return new CompaniesHouse(http).lookup(company);
        }
        if (id.problem() != null) return Filing.none();
        try {
            if ("BE".equals(id.prefix())) return belgium(id.domestic());
            // The Annuaire publishes full VAT identifiers. It can corroborate an entity independently of VIES.
            if ("FR".equals(id.prefix())) return france(company, id, vat);
            if ("VALID".equals(vat.status()) && company.canSearchName() && "MATCH".equals(vat.nameMatch())
                    && !vat.countryMismatch() && vat.address() != null) return lei(id.prefix(), vat);
            return Filing.none();
        } catch (IOException | RuntimeException failed) {
            LOG.warnf("Company register unavailable (%s)", failed.getClass().getSimpleName());
            return Filing.unavailable(switch (id.prefix()) {
                case "BE" -> BELGIUM;
                case "FR" -> FRANCE;
                default -> GLEIF;
            });
        }
    }

    /** A search result is a lead only. Reject partial/fuzzy names and ambiguity, and verify in VIES independently. */
    Fact numberByName(CompanyInput company) {
        if (!company.canSearchName() || company.vat().countryMismatch()) return null;
        try {
            String q = URLEncoder.encode(company.company(), StandardCharsets.UTF_8);
            if ("FR".equals(company.country())) return frenchNumber(company, q);
            if (!"BE".equals(company.country())) return null;
            var results = get("https://api.busibee.be/enterprises?q=" + q + "&limit=20").path("data");
            if (!results.isArray() || results.size() >= 20) return null;
            Fact match = null;
            for (var entry : results) {
                if (!"MATCH".equals(CompanyInput.compare(company.company(), field(entry, "name", 220)))) continue;
                if (match != null || !"active".equals(entry.path("status").asText())
                        || !"BE".equals(entry.path("country").asText())) return null;
                VatId vat = VatId.parse("BE", entry.path("vat_number").asText(null));
                if (vat.problem() != null || vat.countryMismatch() || !vat.domestic().equals(entry.path("cbe_number").asText())) {
                    return null;
                }
                match = new Fact(vat.number(), BELGIUM,
                        "https://kbopub.economie.fgov.be/kbopub/zoeknummerform.html?nummer=" + vat.domestic());
            }
            return match;
        } catch (IOException | RuntimeException failed) {
            return null;
        }
    }

    private Fact frenchNumber(CompanyInput company, String q) throws IOException {
        var response = get("https://recherche-entreprises.api.gouv.fr/search?q=" + q + "&per_page=20&minimal=true&include=tva");
        var results = response.path("results");
        if (!results.isArray() || response.path("total_results").asInt(-1) != results.size()) return null;
        Fact match = null;
        for (var entry : results) {
            if (!"MATCH".equals(CompanyInput.compare(company.company(), frenchName(entry)))) continue;
            if (match != null || !"A".equals(entry.path("etat_administratif").asText())
                    || entry.path("tva").size() != 1) return null;
            VatId number = VatId.parse("FR", entry.path("tva").path(0).asText(null));
            String siren = entry.path("siren").asText();
            if (number.problem() != null || number.countryMismatch() || !number.domestic().substring(2).equals(siren)) return null;
            match = new Fact(number.number(), FRANCE, "https://annuaire-entreprises.data.gouv.fr/entreprise/" + siren);
        }
        return match;
    }

    private Filing belgium(String number) throws IOException {
        JsonNode data = get("https://api.busibee.be/enterprises/" + number).path("data");
        if (!number.equals(data.path("cbe_number").asText())) return Filing.unavailable(BELGIUM);
        String url = data.path("uri").asText();
        if (!url.matches("https://busibee\\.be/(en|fr|nl|de)/" + number + "[-a-zA-Z0-9%._]*")) {
            url = "https://kbopub.economie.fgov.be/kbopub/zoeknummerform.html?nummer=" + number;
        }
        String activity = null;
        List<String> others = new ArrayList<>();
        for (JsonNode code : data.path("activities")) {
            String description = field(code, "description", 320);
            String nace = field(code, "code", 8);
            if (nace != null) description = activities.getProperty(nace, description);
            if (description == null) continue;
            String label = description + (nace == null ? "" : " · NACE-BEL " + nace);
            if (code.path("is_primary").asBoolean(false) && activity == null) activity = label;
            else if (others.size() < 5 && !others.contains(label)) others.add(label);
        }
        others.remove(activity);
        String situation = switch (data.path("status").asText()) {
            case "active" -> "ACTIVE";
            case "inactive", "stopped", "ceased" -> "INACTIVE";
            default -> null;
        };
        Registry register = new Registry("FOUND", BELGIUM, url, field(data, "name", 220), situation,
                activity, date(data, "start_date"), "KBO " + number, belgianForm(data),
                field(data, "address", 350), others, belgianInfo(data));
        var books = new TreeMap<Integer, FilingYear>(Comparator.reverseOrder());
        Revenue newest = null;
        for (JsonNode year : data.path("financials")) {
            // In particular, never substitute gross_margin, operating_profit or a missing value for turnover.
            JsonNode turnover = year.path("turnover");
            String pdf = year.path("uri").asText();
            if (!pdf.matches("https://cdn\\.busibee\\.be/balance-sheets/[a-zA-Z0-9_-]+\\.pdf")) pdf = url;
            Revenue amount = Revenue.reported(decimal(turnover.path("value")), turnover.path("currency").asText(),
                    year(year.path("reporting_year").asText()), "NBB via Busibee", pdf);
            if (amount != null && (newest == null || amount.year() > newest.year())) newest = amount;
            addAccounts(books, year(year.path("reporting_year").asText()), amount,
                    signedAmount(year.path("pnl")), signedAmount(year.path("equity")), "NBB via Busibee", pdf,
                    year, turnover.path("value"), year.path("pnl").path("value"));
        }
        return new Filing(register, newest, financials(books));
    }

    /** No directors, personal names, support contacts or technical delivery addresses are retained. */
    private static RegisterInfo belgianInfo(JsonNode company) {
        boolean invoicing = false;
        for (var item : company.path("peppol").path("supported_documents")) {
            if ("Peppol BIS Billing UBL Invoice V3".equals(item.asText())) invoicing = true;
        }
        List<Publication> events = new ArrayList<>();
        for (var item : company.path("publications")) {
            String day = date(item, "publish_date");
            String url = item.path("uri").asText();
            if (day == null || !url.matches("https://www\\.ejustice\\.just\\.fgov\\.be/tsv_pdf/"
                    + day.replace('-', '/') + "/\\d{6,14}\\.pdf")) continue;
            String title = switch (item.path("subject").asText()) {
                case "Resignations - Appointments" -> "Benoemingen en ontslagen";
                case "Share Capital - Shares" -> "Kapitaal en aandelen";
                case "Registered Office", "Change of Registered Office" -> "Maatschappelijke zetel";
                case "Articles of Association", "Amendment of Articles of Association" -> "Statuten";
                case "Incorporation", "Constitution" -> "Oprichting";
                default -> "Publicatie in het Belgisch Staatsblad";
            };
            events.add(new Publication(day, title, url));
        }
        return new RegisterInfo(null, invoicing, events.stream().distinct()
                .sorted(Comparator.comparing(Publication::date).reversed()).limit(3).toList());
    }

    private static String belgianForm(JsonNode data) {
        String form = field(data.path("juridical_form"), "name", 120);
        if (form == null) return null;
        return switch (form) {
            case "Public limited company" -> "Naamloze vennootschap (NV)";
            case "Private limited company" -> "Besloten vennootschap (BV)";
            case "Cooperative company" -> "Coöperatieve vennootschap (CV)";
            case "Non-profit association" -> "Vereniging zonder winstoogmerk (vzw)";
            default -> form;
        };
    }

    private record FilingYear(Accounts row, BigDecimal revenue, boolean annual, String currency) {}

    private static void addAccounts(Map<Integer, FilingYear> books, int year, Revenue amount, String result,
                                    String equity, String source, String url, JsonNode belgian, JsonNode rawRevenue, JsonNode rawResult) {
        if (year < 1900 || year > LocalDate.now().getYear()) return;
        String margin = belgian == null ? null : signedAmount(belgian.path("gross_margin"));
        String operating = belgian == null ? null : signedAmount(belgian.path("operating_profit"));
        String assets = belgian == null ? null : signedAmount(belgian.path("assets"));
        if (amount == null && result == null && equity == null && margin == null && operating == null && assets == null) return;
        boolean annual = false;
        if (belgian != null) {
            String from = date(belgian, "period_start"), to = date(belgian, "period_end");
            annual = from != null && to != null && LocalDate.parse(from).plusYears(1).minusDays(1).equals(LocalDate.parse(to));
        }
        String staff = null, cash = null, debt = null, netMargin = null, equityRatio = null;
        if (amount != null && result != null && (belgian == null || "EUR".equals(belgian.path("turnover").path("currency").asText()))) {
            netMargin = percentage(decimal(rawResult), decimal(rawRevenue));
        }
        if (belgian != null) {
            BigDecimal size = decimal(belgian.path("employees").path("total"));
            if (size != null && size.signum() >= 0 && size.precision() <= 10 && size.scale() >= -6 && size.scale() <= 3) {
                staff = size.stripTrailingZeros().toPlainString().replace('.', ',');
            }
            cash = signedAmount(belgian.path("cash"));
            debt = signedAmount(belgian.path("total_debt"));
            if (equity != null && assets != null) {
                equityRatio = percentage(decimal(belgian.path("equity").path("value")), decimal(belgian.path("assets").path("value")));
            }
        }
        var entry = new Accounts(year, amount == null ? null : amount.amount(), result, equity, source, url,
                margin, operating, assets, null, staff, cash, debt, netMargin, equityRatio);
        books.putIfAbsent(year, new FilingYear(entry, amount == null ? null : decimal(rawRevenue), annual,
                belgian == null ? "EUR" : belgian.path("turnover").path("currency").asText()));
    }

    /** Compare consecutive full years only, using unrounded public figures in the same currency. */
    private static List<Accounts> financials(Map<Integer, FilingYear> books) {
        return books.values().stream().limit(3).map(year -> {
            Accounts row = year.row();
            FilingYear prior = books.get(row.year() - 1);
            if (!year.annual() || year.revenue() == null || prior == null || !prior.annual() || prior.revenue() == null
                    || prior.revenue().signum() <= 0 || !year.currency().equals(prior.currency())) return row;
            BigDecimal change = year.revenue().subtract(prior.revenue()).movePointRight(2)
                    .divide(prior.revenue(), 1, java.math.RoundingMode.HALF_UP);
            String display = (change.signum() > 0 ? "+" : "") + change.toPlainString().replace('.', ',') + "%";
            return new Accounts(row.year(), row.turnover(), row.netResult(), row.equity(), row.source(), row.url(),
                    row.grossMargin(), row.operatingProfit(), row.assets(), display,
                    row.staffFte(), row.cash(), row.debt(), row.netMargin(), row.equityRatio());
        }).toList();
    }

    private static String percentage(BigDecimal part, BigDecimal total) {
        if (part == null || total == null || total.signum() <= 0) return null;
        return part.movePointRight(2).divide(total, 1, java.math.RoundingMode.HALF_UP).toPlainString().replace('.', ',') + "%";
    }

    private static String signedAmount(JsonNode amount) {
        return "EUR".equals(amount.path("currency").asText()) ? euros(amount.path("value")) : null;
    }

    private static String euros(JsonNode node) {
        BigDecimal value = decimal(node);
        return value != null && value.precision() <= 19 && value.scale() >= -16 && value.scale() <= 6
                ? be.enrosed.shared.DocumentFormat.eur(value) : null;
    }

    private static String frenchName(JsonNode data) {
        // The display name can append a parenthesized acronym. Compare the legal name whenever published.
        String legal = field(data, "nom_raison_sociale", 220);
        return legal != null ? legal : field(data, "nom_complet", 220);
    }

    private static String frenchForm(String code) {
        return switch (code) {
            case "5710" -> "Société par actions simplifiée (SAS)";
            case "5720" -> "SAS met één aandeelhouder (SASU)";
            case "5499" -> "Société à responsabilité limitée (SARL)";
            case "5498" -> "SARL met één aandeelhouder (EURL)";
            case "5485" -> "Société d’exercice libéral à responsabilité limitée (SELARL)";
            case "1000" -> "Eenmanszaak";
            default -> null;
        };
    }

    private static String staffBand(String code) {
        return switch (code) {
            case "01" -> "1–2"; case "02" -> "3–5"; case "03" -> "6–9"; case "11" -> "10–19";
            case "12" -> "20–49"; case "21" -> "50–99"; case "22" -> "100–199"; case "31" -> "200–249";
            case "32" -> "250–499"; case "41" -> "500–999"; case "42" -> "1.000–1.999"; case "51" -> "2.000–4.999";
            case "52" -> "5.000–9.999"; case "53" -> "10.000 of meer"; default -> null;
        };
    }

    private static String frenchActivity(String code) {
        if (code == null) return null;
        String description = switch (code) {
            case "46.22Z" -> "Groothandel in bloemen en planten";
            case "47.76Z" -> "Winkelverkoop van bloemen, planten, zaden, meststoffen, huisdieren en dierenvoeding";
            case "46.49Z" -> "Groothandel in overige huishoudelijke artikelen";
            case "46.90Z" -> "Niet-gespecialiseerde groothandel";
            case "47.91A" -> "Postorder en online verkoop van een algemeen assortiment";
            case "47.91B" -> "Gespecialiseerde postorder en online verkoop";
            case "47.78C" -> "Overige gespecialiseerde winkels";
            case "70.10Z" -> "Hoofdkantoor en bedrijfsleiding";
            case "01.30Z" -> "Plantenvermeerdering";
            default -> null;
        };
        return description == null ? "NAF " + code : description + " · NAF " + code;
    }

    private void frenchLocations(CompanyInput input, String siren, String office, List<Detail> facts) {
        if (!input.canSearchName() || input.vat().countryMismatch() || input.fromMessage()) return;
        try {
            // Numeric SIREN queries can omit matching establishments. Search the name only and
            // keep public, open sites for this exact legal entity. Never offer branch addresses for autofill.
            String query = URLEncoder.encode(input.company(), StandardCharsets.UTF_8);
            var results = get("https://recherche-entreprises.api.gouv.fr/search?q=" + query
                    + "&per_page=10&minimal=true&include=matching_etablissements").path("results");
            for (var hit : results) {
                if (!siren.equals(hit.path("siren").asText()) || !"O".equals(hit.path("statut_diffusion").asText())) continue;
                int count = 0;
                for (var site : hit.path("matching_etablissements")) {
                    String number = field(site, "siret", 14);
                    if (number == null || !number.matches(siren + "[0-9]{5}") || number.equals(office)
                            || !"A".equals(site.path("etat_administratif").asText())
                            || !"O".equals(site.path("statut_diffusion_etablissement").asText())) continue;
                    String address = field(site, "adresse", 260);
                    if (address == null) continue;
                    String sector = frenchActivity(field(site, "activite_principale", 8));
                    String created = date(site, "date_creation");
                    String text = address + " · SIRET " + number + (sector == null ? "" : " · " + sector)
                            + (created == null ? "" : " · sinds " + created);
                    String url = "https://annuaire-entreprises.data.gouv.fr/etablissement/" + number;
                    facts.add(new Detail("Vestiging " + (++count), new Fact(text, FRANCE, url)));
                    if (count >= 4) return;
                }
                return;
            }
        } catch (IOException | RuntimeException unavailable) {
            LOG.debug("French branch information unavailable");
        }
    }

    private Filing france(CompanyInput input, VatId id, Vat vat) throws IOException {
        String siren = id.domestic().substring(2);
        JsonNode data = get("https://recherche-entreprises.api.gouv.fr/search?q=" + siren
                + "&per_page=1&minimal=true&include=siege,tva,finances")
                .path("results").path(0);
        if (!siren.equals(data.path("siren").asText()) || !"O".equals(data.path("statut_diffusion").asText())) return Filing.none();
        boolean exact = false;
        for (JsonNode number : data.path("tva")) {
            if (id.number().equals(number.asText())) exact = true;
        }
        if (!exact && (!"VALID".equals(vat.status()) || !data.path("tva").isEmpty())) return Filing.none();
        String url = "https://annuaire-entreprises.data.gouv.fr/entreprise/" + siren;
        String code = field(data, "activite_principale", 12);
        String situation = switch (data.path("etat_administratif").asText()) {
            case "A" -> "ACTIVE";
            case "C" -> "INACTIVE";
            default -> null;
        };
        int open = data.path("nombre_etablissements_ouverts").asInt(-1);
        var details = new ArrayList<Detail>();
        var head = data.path("siege");
        boolean published = "O".equals(head.path("statut_diffusion_etablissement").asText());
        String siret = published ? field(head, "siret", 14) : null;
        if (siret != null && siret.matches(siren + "[0-9]{5}"))
            details.add(new Detail("SIRET van de zetel", new Fact(siret, FRANCE, url)));
        String initials = field(data, "sigle", 25);
        if (initials != null) details.add(new Detail("Afkorting", new Fact(initials, FRANCE, url)));
        String category = switch (data.path("categorie_entreprise").asText()) {
            case "PME" -> "Kleine of middelgrote onderneming";
            case "ETI" -> "Middelgrote onderneming (ETI)";
            case "GE" -> "Grote onderneming";
            default -> null;
        };
        if (category != null) details.add(new Detail("Bedrijfsgrootte", new Fact(category, FRANCE, url)));
        String band = staffBand(data.path("tranche_effectif_salarie").asText());
        int staffYear = data.path("annee_tranche_effectif_salarie").asInt();
        if (band != null && staffYear >= 1990 && staffYear <= LocalDate.now().getYear())
            details.add(new Detail("Personeel · " + staffYear, new Fact(band + " werknemers", FRANCE, url)));
        if (code != null && code.matches("[0-9]{2}\\.[0-9]{2}[A-Z]")) {
            details.add(new Detail("Activiteitscode", new Fact("NAF " + code, "Insee",
                    "https://www.insee.fr/fr/metadonnees/nafr2/sousClasse/" + code.toLowerCase(Locale.ROOT))));
        }
        if (open > 1 && published && siret != null && !"1000".equals(data.path("nature_juridique").asText())
                && "MATCH".equals(CompanyInput.compare(input.company(), frenchName(data)))) {
            frenchLocations(input, siren, siret, details);
        }
        Registry register = new Registry("FOUND", FRANCE, url, frenchName(data), situation, frenchActivity(code),
                date(data, "date_creation"), "SIREN " + siren, frenchForm(data.path("nature_juridique").asText()),
                published ? field(head, "adresse", 350) : null, null,
                new RegisterInfo(open >= 0 && open < 1_000_000 ? open : null, false, List.of(), details));
        var books = new TreeMap<Integer, FilingYear>(Comparator.reverseOrder());
        Revenue newest = null;
        for (var entry : data.path("finances").properties()) {
            Revenue amount = Revenue.reported(decimal(entry.getValue().path("ca")), "EUR", year(entry.getKey()), FRANCE, url);
            if (amount != null && (newest == null || amount.year() > newest.year())) newest = amount;
            addAccounts(books, year(entry.getKey()), amount, euros(entry.getValue().path("resultat_net")), null, FRANCE, url, null, entry.getValue().path("ca"), entry.getValue().path("resultat_net"));
        }
        return new Filing(register, newest, financials(books));
    }

    /** GLEIF is useful only for companies with an LEI. Never substitute the date the LEI was issued. */
    private Filing lei(String prefix, Vat vat) throws IOException {
        String country = switch (prefix) {
            case "EL" -> "GR";
            case "XI" -> "GB";
            default -> prefix;
        };
        String name = URLEncoder.encode(vat.name(), StandardCharsets.UTF_8).replace("+", "%20");
        JsonNode response = get("https://api.gleif.org/api/v1/lei-records?filter%5Bentity.legalName%5D=" + name
                + "&filter%5Bentity.legalAddress.country%5D=" + country + "&page%5Bsize%5D=2");
        if (response.path("meta").path("pagination").path("total").asInt(-1) != 1
                || response.path("data").size() != 1) return Filing.none();
        JsonNode entry = response.path("data").path(0);
        String lei = entry.path("id").asText();
        JsonNode company = entry.path("attributes").path("entity");
        String registered = field(company.path("legalName"), "name", 220);
        JsonNode address = company.path("legalAddress");
        String postcode = compact(address.path("postalCode").asText(""));
        // Match the exact legal name, country and postal code locally. Never send the VIES address to GLEIF.
        if (!lei.matches("[A-Z0-9]{20}") || !"GENERAL".equals(company.path("category").asText())
                || !"ACTIVE".equals(company.path("status").asText()) || registered == null
                || !country.equals(address.path("country").asText()) || !compact(vat.name()).equals(compact(registered))
                || postcode.length() < 4 || !compact(vat.address()).contains(postcode)) return Filing.none();
        String registeredAs = field(company, "registeredAs", 30);
        String origin = "https://search.gleif.org/#/record/" + lei;
        // Timestamps may represent local midnight, e.g. 31 December at 23:00Z in the Netherlands.
        ZoneId zone = ZoneId.of(switch (country) {
            case "NL" -> "Europe/Amsterdam";
            case "IE" -> "Europe/Dublin";
            case "PT" -> "Europe/Lisbon";
            case "GB" -> "Europe/London";
            case "BG", "RO", "LT", "EE", "LV", "FI", "GR", "CY" -> "Europe/Helsinki";
            default -> "Europe/Brussels";
        });
        String created = null;
        try {
            LocalDate day = Instant.parse(company.path("creationDate").asText()).atZone(zone).toLocalDate();
            if (day.getYear() >= 1000 && !day.isAfter(LocalDate.now(zone))) created = day.toString();
        } catch (java.time.DateTimeException unknown) {
            // An undated registration can still corroborate a name. The AI may find a sourced creation year.
        }
        String source = "NL".equals(country) && registeredAs != null && registeredAs.matches("\\d{8}")
                ? "GLEIF · KVK " + registeredAs : GLEIF;
        return new Filing(new Registry("FOUND", source, origin, registered, "ACTIVE", null, created, "LEI " + lei,
                null, null, null), null);
    }

    private static String compact(String value) {
        return value.toUpperCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private JsonNode get(String url) throws IOException {
        return send(HttpRequest.newBuilder(URI.create(url)).GET(), 10, 2_000_000);
    }

    private JsonNode send(HttpRequest.Builder request, long seconds, long bytes) throws IOException {
        try {
            HttpResponse<byte[]> response = http.send(request.timeout(Duration.ofSeconds(seconds))
                    .header("Accept", "application/json").header("User-Agent", "Enrosed-ERP/1.0").build(),
                    HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), bytes));
            if (response.statusCode() != 200) throw new IOException("Provider unavailable");
            return json.readTree(response.body());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException(stopped);
        }
    }

    private static String field(JsonNode parent, String key, int limit) {
        JsonNode field = parent.path(key);
        if (!field.isTextual()) return null;
        String value = field.textValue().replaceAll("[\\p{Cc}\\p{Cf}\\s]+", " ").strip();
        return value.isBlank() || value.matches("[-.]+|(?i:null|n/a)") || value.length() > limit ? null : value;
    }

    private static BigDecimal decimal(JsonNode node) {
        if (node.isNumber()) return node.decimalValue();
        String text = node.asText();
        return text.matches("-?[0-9]{1,16}(?:\\.[0-9]{1,2})?") ? new BigDecimal(text) : null;
    }

    private static int year(String value) { return value.matches("\\d{4}") ? Integer.parseInt(value) : 0; }

    private static String date(JsonNode data, String key) {
        try {
            LocalDate date = LocalDate.parse(data.path(key).asText());
            return date.getYear() < 1000 || date.isAfter(LocalDate.now()) ? null : date.toString();
        } catch (java.time.DateTimeException unknown) {
            return null;
        }
    }
}
