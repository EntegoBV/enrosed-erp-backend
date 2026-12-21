package be.enrosed.research;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static be.enrosed.research.CompanyResearch.*;
import static be.enrosed.research.CompanyWebSearch.*;

/** Bounded, attributable observations. Commercial interpretation never creates an amount, ID or link. */
final class TradeDossier {
    private TradeDossier() {}
    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("ASSORTIMENT", "Productgroepen"), Map.entry("MERKEN", "Merken en collecties"),
            Map.entry("BESTELLEN", "Bestellen en verpakking"), Map.entry("LOGISTIEK", "Voorraad en levering"),
            Map.entry("VERKOOPPUNTEN", "Vestigingen en showroom"), Map.entry("DIGITAAL", "Online dienstverlening"),
            Map.entry("SEIZOENEN", "Seizoen en assortiment"), Map.entry("PARTNERS", "Inkoop en distributie"),
            Map.entry("ONTWIKKELING", "Ontwikkelingen"));
    private static final Pattern UNSAFE = Pattern.compile("(?iu)@|https?:|www\\.|[<>\\[\\]{}|\\p{Cf}\\p{Cc}€£$]|"
            + "\\b(?:btw|omzet|winst|geboortedatum|oprichtingsjaar|opgericht|bestuurder|directeur|kredietwaardig|"
            + "onbekend|niet gevonden|onvoldoende informatie|geen informatie|schatting|procent|aandeelhouder)\\b|\\d{7}|%");
    private static final Pattern DIGIT = Pattern.compile("\\d+(?:[.,]\\d+)?");
    private static final Pattern KVKNL = Pattern.compile("(?iu)\\b(?:K\\.?v\\.?K\\.?(?:[ -]?(?:nummer|nr\\.?|no\\.?))?|"
            + "chamber of commerce(?: number)?)\\s*[:#-]?\\s*(\\d{8})(?!\\d)");

    static Dossier empty(CompanyInput input, boolean partial) {
        var market = ResearchMarkets.forCompany(input);
        return new Dossier(List.of(), null, null, null, null, null, market.language(), List.of(), 0, partial, market.directory());
    }

    static Fact description(String raw, Evidence item) {
        if (item == null || raw == null) return null;
        String text = raw.strip();
        if (text.length() < 5 || text.length() > 350 || UNSAFE.matcher(text).find()) return null;
        var numbers = DIGIT.matcher(text.replaceAll("(?i)B2[BC]", ""));
        while (numbers.find()) {
            String literal = numbers.group();
            if (!Pattern.compile("(?<!\\d)" + Pattern.quote(literal) + "(?!\\d)")
                    .matcher(item.excerpt().titel() + " " + item.text()).find()) return null;
        }
        return item.fact(text);
    }

    static Dossier summarize(CompanyInput input, TradeBrief pick, List<Evidence> sources,
                             Fact activity, Fact products, Fact customers, Fact channels, Fact reach, Fact position, Fact online,
                             boolean grounded, boolean partial) {
        var market = ResearchMarkets.forCompany(input);
        var used = new HashSet<String>();
        var subjects = new ArrayList<Set<String>>();
        for (Fact fact : new Fact[]{activity, products, customers, channels, reach, position, online}) {
            if (fact != null) subjects.add(words(fact.text()));
        }
        var findings = new ArrayList<Detail>();
        var links = new LinkedHashMap<String, Presence>();
        Fact kvk = dutchRegistration(input, sources);
        if (kvk != null) {
            findings.add(new Detail("KVK-nummer", kvk));
            links.put(kvk.url(), new Presence("KVK-nummer", kvk.source(), kvk.url()));
        }
        if (pick.details() != null) {
            for (var point : pick.details()) {
                if (findings.size() >= 9 || point == null || point.onderwerp() == null) continue;
                String label = LABELS.get(point.onderwerp().strip().toUpperCase(Locale.ROOT));
                if (label == null || used.contains(label)) continue;
                var source = at(sources, point.bron());
                Fact fact = description(point.tekst(), source);
                if (fact == null || fact.text().matches("(?isu).*(?:ingeschreven|oprichting|opgestart|registratiedatum|aangemaakt|stichtingsdatum|oprichtingsdatum).*")) continue;
                var words = words(fact.text());
                if (words.isEmpty() || subjects.stream().anyMatch(known -> duplicates(words, known))) continue;
                used.add(label);
                subjects.add(words);
                findings.add(new Detail(label, fact));
                links.putIfAbsent(fact.url(), new Presence(label, fact.source(), fact.url()));
            }
        }
        grounded |= !input.vat().countryMismatch() && !findings.isEmpty()
                && findings.stream().anyMatch(d -> !d.label().equals("KVK-nummer"));
        int count = (int) sources.stream().map(Evidence::url).distinct().count();
        String translation = grounded ? question(pick.vertaling()) : null;
        String local = translation == null || "Nederlands".equals(market.language()) ? null : question(pick.lokaleVraag());
        if (local != null && CompanyInput.nameKey(local).equals(CompanyInput.nameKey(translation))) local = null;
        return new Dossier(findings, grounded ? prose(pick.handelsrol()) : null,
                grounded ? prose(pick.startvoorstel()) : null, grounded ? prose(pick.controlepunten()) : null,
                local, local == null ? null : translation, market.language(), List.copyOf(links.values()), count, partial, market.directory());
    }

    private static String question(String raw) {
        String value = prose(raw);
        if (value == null || !(value.endsWith("?") || value.endsWith("؟") || value.endsWith(";") || value.endsWith(";"))) return null;
        return value;
    }

    private static boolean duplicates(Set<String> current, Set<String> known) {
        long common = current.stream().filter(known::contains).count();
        return common >= current.size() * .82;
    }

    private static Set<String> words(String text) {
        var unique = new HashSet<String>();
        for (String word : Normalizer.normalize(text, Normalizer.Form.NFKD).toLowerCase(Locale.ROOT).replaceAll("\\p{M}", "")
                .split("[^\\p{L}\\p{N}]+")) if (word.length() > 3) unique.add(word);
        return unique;
    }

    /** Require the exact VAT and a unique KVK in the same short excerpt. Some pages have two different footers. */
    private static Fact dutchRegistration(CompanyInput input, List<Evidence> sources) {
        if (!"NL".equals(input.vat().prefix()) || input.vat().problem() != null || input.vat().countryMismatch()) return null;
        var matched = new LinkedHashMap<String, Fact>();
        for (var item : sources) {
            if (!item.exactEntity()) continue;
            var matcher = KVKNL.matcher(item.text());
            while (matcher.find()) {
                String surrounding = item.text().substring(Math.max(0, matcher.start() - 150),
                        Math.min(item.text().length(), matcher.end() + 150)).toUpperCase(Locale.ROOT).replaceAll("[.\\s-]", "");
                if (!surrounding.contains(input.vat().number()) || surrounding.matches(".*BE[01]\\d{9}.*")) continue;
                matched.putIfAbsent(matcher.group(1), item.fact(matcher.group(1)));
            }
        }
        return matched.size() == 1 ? matched.values().iterator().next() : null;
    }
}
