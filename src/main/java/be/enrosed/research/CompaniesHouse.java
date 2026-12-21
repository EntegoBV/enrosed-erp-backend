package be.enrosed.research;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static be.enrosed.research.CompanyResearch.*;

/** Public corporate data only. Registration, UK VAT and the EU VAT check have different meanings. */
final class CompaniesHouse {
    private static final String SITE = "https://find-and-update.company-information.service.gov.uk";
    private static final String NAME = "Companies House";
    private static final String HMRC = "https://www.gov.uk/check-uk-vat-number";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMMM uuuu", Locale.UK);
    private static final DateTimeFormatter SHORT = DateTimeFormatter.ofPattern("d MMM uuuu", Locale.UK);
    private final HttpClient http;

    CompaniesHouse(HttpClient http) { this.http = http; }

    static boolean isCompanyNumber(CompanyInput company) {
        var vat = company.vat();
        return "GB".equals(company.country()) && !vat.countryMismatch() && "GB".equals(vat.prefix())
                && vat.domestic().matches("(?:\\d{8}|(?:SC|NI|OC|SO|NC|FC|BR)\\d{6})");
    }

    Filing lookup(CompanyInput input) {
        String id = input.vat().domestic();
        String url = SITE + "/company/" + id;
        try {
            Document page = page(url);
            if (!id.equals(value(page, "#company-number strong"))) return Filing.none();
            String name = value(page, ".company-name-row h1");
            if (name == null) return Filing.unavailable(NAME);
            if (!"MATCH".equals(CompanyInput.compare(input.company(), name))) {
                // A coincidental number does not grant access to the other company's facts.
                return new Filing(new Registry("FOUND", NAME, url, name, null, null, null, id, null, null, null), null);
            }
            String status = value(page, "#company-status");
            String state = status == null ? null : "Active".equalsIgnoreCase(status) ? "ACTIVE"
                    : Set.of("Dissolved","Converted / Closed","Removed").contains(status) ? "INACTIVE" : null;
            String form = value(page, "#company-type-value");
            String created = day(value(page, "#company-creation-date"), DATE);
            String office = value(page, "#roa-address");
            List<String> activities = new ArrayList<>();
            for (Element node : page.select("#sic-title + ul li span[id^=sic]")) {
                String text = node.text().strip();
                if (text.matches("\\d{5} - .{3,180}") && activities.size() < 5) activities.add(sic(text));
            }
            var facts = new ArrayList<Detail>();
            add(facts, "Ondernemingsstatus", status, url);
            add(facts, "Eerdere naam", value(page, "#previous-name-1"), url);
            add(facts, "Naamwijziging", value(page, "#previous-date-1"), url);
            facts.add(new Detail("Btw in het VK", new Fact("Controleer het afzonderlijke Britse btw-nummer bij HMRC.", "HMRC", HMRC)));
            String history = url + "/filing-history";
            var publications = new ArrayList<Publication>();
            List<Accounts> books = List.of();
            try {
                Document list = page(history);
                if (id.equals(value(list, "#company-number strong"))) {
                    for (Element row : list.select("tr")) {
                        var cells = row.select("td");
                        if (cells.size() != 4 || !"AA".equals(cells.get(1).text())) continue;
                        String filed = day(cells.get(0).text(), SHORT);
                        String text = cells.get(2).text();
                        if (filed == null || !text.matches("(?i).{0,80}accounts made up to .{6,25}")) continue;
                        String end = day(text.replaceFirst("(?i)^.*made up to ", ""), DATE);
                        if (end == null) continue;
                        boolean first = publications.isEmpty();
                        publications.add(new Publication(filed, "Jaarrekening tot " + end, history));
                        // Read just the latest filing and its own comparatives. Do not mix in older accounts.
                        if (first) {
                            add(facts, "Laatste gedeponeerde jaarrekening", "Boekjaar tot " + end + " · ingediend op " + filed, history);
                            var download = cells.get(3).selectFirst("a[href*=format=xhtml]");
                            if (download != null && !text.toLowerCase(Locale.ROOT).contains("group")) {
                                books = accounts(id, name, end, download.attr("href"), history);
                            }
                        }
                        if (publications.size() == 3) break;
                    }
                }
            } catch (IOException | RuntimeException unavailable) {
                // A missing filing cannot suppress the independently obtained identity.
            }
            if (!books.isEmpty() && books.getFirst().turnover() == null) {
                add(facts, "Openbare omzet", "In de uitgelezen jaarrekening staat geen afzonderlijk omzetbedrag.", history);
            }
            var first = activities.isEmpty() ? null : activities.removeFirst();
            var register = new Registry("FOUND", NAME, url, name, state, first, created, id, form, office,
                    activities, new RegisterInfo(null, false, publications, facts));
            Revenue revenue = books.stream().filter(row -> row.turnover() != null).findFirst()
                    .map(row -> new Revenue(row.turnover(), row.year(), row.source(), row.url())).orElse(null);
            return new Filing(register, revenue, books);
        } catch (IOException | RuntimeException unavailable) {
            return Filing.unavailable(NAME);
        }
    }

    private static void add(List<Detail> rows, String label, String text, String url) {
        if (text != null && !text.isBlank()) rows.add(new Detail(label, new Fact(text, NAME, url)));
    }

    private static String day(String value, DateTimeFormatter format) {
        if (value == null) return null;
        try {
            LocalDate date = LocalDate.parse(value.strip(), format.withResolverStyle(java.time.format.ResolverStyle.STRICT));
            return date.isAfter(LocalDate.now()) || date.getYear() < 1600 ? null : date.toString();
        } catch (java.time.DateTimeException unknown) { return null; }
    }

    private static String value(Document doc, String selector) {
        var node = doc.selectFirst(selector);
        if (node == null) return null;
        var text = node.text().strip();
        return text.isEmpty() || text.length() > 350 ? null : text;
    }

    private static String sic(String code) {
        String id = code.substring(0, 5);
        String description = switch (id) {
            case "47910" -> "Detailhandel via internet of postorder";
            case "46220" -> "Groothandel in bloemen en planten";
            case "46900" -> "Niet-gespecialiseerde groothandel";
            case "47760" -> "Winkelverkoop van bloemen, planten, zaden, meststoffen, huisdieren en diervoeding";
            case "73110" -> "Reclamebureaus";
            default -> code.substring(8);
        };
        return description + " · SIC " + id;
    }

    private Document page(String url) throws IOException {
        var reply = read(URI.create(url), 1_600_000, 6);
        if (reply.statusCode() != 200) throw new IOException("Register not available");
        return Jsoup.parse(new String(reply.body(), StandardCharsets.UTF_8));
    }

    /** A filing must start on this company's own official page. Follow only the government document bucket. */
    private List<Accounts> accounts(String number, String name, String period, String path, String history) {
        if (!path.matches("/company/" + number + "/filing-history/[\\w-]{8,100}/document\\?format=xhtml&download=1")) return List.of();
        try {
            var response = read(URI.create(SITE + path), 5_000_000, 7);
            if (response.statusCode() == 302 || response.statusCode() == 303) {
                URI to = URI.create(response.headers().firstValue("location").orElse(""));
                if (!"https".equals(to.getScheme()) || to.getPort() != -1 || to.getRawUserInfo() != null
                        || to.getFragment() != null || !"s3.eu-west-2.amazonaws.com".equals(to.getHost())
                        || !to.getRawPath().matches("/document-api-images-live\\.ch\\.gov\\.uk/docs/[a-zA-Z0-9._/-]+(?:%252[Bb]xml)?")
                        || !to.normalize().getPath().equals(to.getPath())) return List.of();
                response = read(to, 5_000_000, 8);
            }
            if (response.statusCode() != 200) return List.of();
            return BritishAccounts.read(response.body(), number, name, period, history);
        } catch (IOException | RuntimeException unavailable) { return List.of(); }
    }

    private HttpResponse<byte[]> read(URI uri, long limit, int seconds) throws IOException {
        try {
            return http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(seconds))
                    .header("User-Agent", "Enrosed-ERP/1.0").GET().build(),
                    HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), limit));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException(stopped);
        }
    }
}
