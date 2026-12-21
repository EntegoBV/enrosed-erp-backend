package be.enrosed.research;

import be.enrosed.shared.DocumentFormat;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static be.enrosed.research.CompanyResearch.*;

/** Read iXBRL tagged numbers, never infer turnover from cash, current assets, debt or profit. */
final class BritishAccounts {
    private static final String SOURCE = "Companies House · iXBRL";
    private static final Set<String> DURATION = Set.of("TurnoverRevenue", "ProfitLoss", "AverageNumberEmployeesDuringPeriod");
    private static final Set<String> INSTANT = Set.of("FixedAssets", "CurrentAssets", "NetCurrentAssetsLiabilities",
            "Equity", "CashBankOnHand", "Assets");
    private record Period(LocalDate end, boolean duration, boolean currentDebt) {}

    private static final class Ledger {
        private final Map<String, BigDecimal> amounts = new HashMap<>();
        private final Set<String> ambiguous = new HashSet<>();

        void add(String key, BigDecimal value) {
            var old = amounts.putIfAbsent(key, value);
            if (old != null && old.compareTo(value) != 0) ambiguous.add(key);
        }
        BigDecimal value(String key) { return ambiguous.contains(key) ? null : amounts.get(key); }
        String money(String key) { return value(key) == null ? null : DocumentFormat.money(value(key)) + " GBP"; }

        Accounts toRow(LocalDate end, String url) {
            var count = value("AverageNumberEmployeesDuringPeriod");
            String employees = count == null || count.signum() < 0 || count.scale() > 0
                    || count.compareTo(BigDecimal.valueOf(10_000_000)) > 0 ? null : count.toPlainString();
            var sales = Revenue.reported(value("TurnoverRevenue"), "GBP", end.getYear(), SOURCE, url);
            if (sales == null && value("Equity") == null && value("ProfitLoss") == null && value("Assets") == null
                    && value("CurrentAssets") == null && value("FixedAssets") == null) return null;
            var details = new Balance(end.toString(), money("FixedAssets"), money("CurrentAssets"),
                    money("Creditors"), money("NetCurrentAssetsLiabilities"), employees);
            return new Accounts(end.getYear(), sales == null ? null : sales.amount(), money("ProfitLoss"), money("Equity"),
                    SOURCE, url, null, null, money("Assets"), null, null, money("CashBankOnHand"), null, null, null, details);
        }
    }

    static List<Accounts> read(byte[] xhtml, String id, String company, String end, String url) {
        var document = Jsoup.parse(new String(xhtml, StandardCharsets.UTF_8), "", Parser.xmlParser());
        // Require independent document identifiers and current registered name, not merely a matching link.
        boolean numberOK = false, nameOK = false;
        for (var item : document.getElementsByTag("ix:nonNumeric")) {
            String type = local(item.attr("name"));
            if ("UKCompaniesHouseRegisteredNumber".equals(type)) {
                if (!id.equals(item.text().strip())) return List.of();
                numberOK = true;
            } else if ("EntityCurrentLegalOrRegisteredName".equals(type)) {
                if (!"MATCH".equals(CompanyInput.compare(company, item.text()))) return List.of();
                nameOK = true;
            }
        }
        if (!numberOK || !nameOK) return List.of();
        var units = new HashMap<String, String>();
        for (var item : document.getElementsByTag("xbrli:unit")) {
            String unit = item.text().strip();
            if (unit.equals("iso4217:GBP") || unit.equals("xbrli:pure")) units.put(item.id(), unit);
        }
        LocalDate until = LocalDate.parse(end);
        var periods = new HashMap<String, Period>();
        for (var context : document.getElementsByTag("xbrli:context")) {
            if (!id.equals(one(context, "xbrli:identifier")) || context.id().isBlank()) continue;
            var dimensions = context.getElementsByTag("xbrldi:explicitMember");
            if (dimensions.stream().anyMatch(d -> d.text().toLowerCase(java.util.Locale.ROOT).contains("consolidated"))) return List.of();
            boolean current = dimensions.size() == 1 && "WithinOneYear".equals(local(dimensions.first().text()));
            if (!dimensions.isEmpty() && !current || !context.getElementsByTag("xbrldi:typedMember").isEmpty()) continue;
            try {
                String point = one(context, "xbrli:instant");
                boolean duration = point == null;
                String raw = duration ? one(context, "xbrli:endDate") : point;
                if (raw == null) continue;
                LocalDate date = LocalDate.parse(raw);
                if (!date.equals(until) && !date.equals(until.minusYears(1))) continue;
                if (duration) {
                    var from = one(context, "xbrli:startDate");
                    if (from == null || !LocalDate.parse(from).plusYears(1).minusDays(1).equals(date)) continue;
                }
                if (periods.putIfAbsent(context.id(), new Period(date, duration, current)) != null) return List.of();
            } catch (java.time.DateTimeException unknown) { /* Unusable period. */ }
        }
        var years = new TreeMap<LocalDate, Ledger>(Comparator.reverseOrder());
        for (var item : document.getElementsByTag("ix:nonFraction")) {
            var period = periods.get(item.attr("contextRef"));
            String type = local(item.attr("name"));
            if (period == null || item.hasAttr("xsi:nil") || !item.attr("name").startsWith("core:")) continue;
            if (period.currentDebt()) {
                if (period.duration() || !"Creditors".equals(type)) continue;
            } else if (!(period.duration() ? DURATION : INSTANT).contains(type)) continue;
            String unit = units.get(item.attr("unitRef"));
            boolean count = "AverageNumberEmployeesDuringPeriod".equals(type);
            if (!(count ? "xbrli:pure" : "iso4217:GBP").equals(unit)) continue;
            var amount = parse(item);
            if (amount != null) years.computeIfAbsent(period.end(), unused -> new Ledger()).add(type, amount);
        }
        var result = new ArrayList<Accounts>();
        years.forEach((date, book) -> {
            var row = book.toRow(date, url);
            if (row != null) result.add(row);
        });
        return result.isEmpty() || result.getFirst().year() != until.getYear() ? List.of() : List.copyOf(result);
    }

    private static BigDecimal parse(Element item) {
        String format = local(item.attr("format"));
        if (!Set.of("", "numcommadot", "numdotdecimal", "num-dot-decimal").contains(format)) return null;
        String raw = item.text().strip().replace("\u00a0", "").replace(" ", "");
        String sign = item.attr("sign");
        String scale = item.attr("scale");
        if (!raw.matches("(?:[0-9]{1,16}|\\d{1,3}(?:,\\d{3}){1,5})(?:\\.\\d{1,2})?")
                || !sign.matches("-?") || !scale.matches("[0-6]?")) return null;
        if (format.isEmpty() && raw.contains(",")) return null;
        BigDecimal amount = new BigDecimal(sign + raw.replace(",", "")).movePointRight(scale.isBlank() ? 0 : Integer.parseInt(scale));
        return amount.precision() <= 19 ? amount : null;
    }

    private static String local(String value) { return value.substring(value.lastIndexOf(':') + 1).strip(); }
    private static String one(Element parent, String tag) {
        var elements = parent.getElementsByTag(tag);
        return elements.size() == 1 ? elements.first().text().strip() : null;
    }
}
