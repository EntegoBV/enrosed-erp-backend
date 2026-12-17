package be.enrosed.inbox;

import java.math.BigInteger;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Factuur zoeken in je mail (2026-12-17): the names a bank writes, made into what a mail carries. Pure.
 *
 * <p>Odoo cuts a name at its capitals ("EANcode.nl" arrives as "Ea Ncode .nl", "GmbH" as "Gmb H", "FloraHolland" as
 * "Flora Holland"), a card terminal adds its town ("COLRUYT GEEL") and a payment processor puts itself in front
 * ("PAYPAL *CANVA", "Stichting Mollie Payments"). Out come: the domains (everything before a lone ".nl" is one name:
 * {@code eancode.nl}), the glued labels a sender address writes ({@code eancode}, {@code qpark}, {@code royalfloraholland},
 * {@code 123inkt}, {@code q8}), the words as a phrase ("Linc Partners"), and from the references the numbers (compact,
 * at least four digits), IBANs (mod 97) and the domains written there ("Bestelling 4471 EANcode.nl").</p>
 *
 * <p>Never a variant: a legal form ("Nv", "GmbH"), a bank word, a town ("Geel", "Amsterdam"), a processor, a word that
 * names many firms ("Royal", "Partners") on its own. Later words of a name only count inside the whole name.</p>
 */
public final class MailNames {
    static final int MAX_NAMES = 8;
    static final int MAX_RAW = 120;
    static final int MAX_LABELS = 12;

    /**
     * domains: lower case, as a sender address ends ("eancode.nl"); labels: glued, lower case, letters and digits only
     * ("eancode", "eancodenl", "qpark"); phrases: the name in words as written, for a Gmail search ("Linc Partners");
     * numbers: compact upper case ("20264471", "4471"); strong: those that stand on their own (at least six characters
     * with five digits, or a +++ reference); ibans: valid ones, compact; shown: what was looked for, for the screen;
     * written: a number as the bank text writes it ("RE-88123" for RE88123); cardDay: the day a card payment was made
     * as its text writes it ("... via Debit Mastercard 11-12-2026 om 08.54"), null for any other payment.
     */
    public record Names(List<String> domains, List<String> labels, List<String> phrases, List<String> numbers,
                        Set<String> strong, List<String> ibans, List<String> shown, Map<String, String> written,
                        java.time.LocalDate cardDay) {
        public boolean isEmpty() {
            return domains.isEmpty() && labels.isEmpty() && phrases.isEmpty() && numbers.isEmpty() && ibans.isEmpty();
        }
    }

    private static final String TLD = "nl|be|com|eu|de|fr|net|org|io|co|shop|store|app|ai|uk|lu|it|es|pl|at|ch|dk|se|nu"
            + "|info|biz|online|tech|cloud|us|cn|pt|ie|cz|tv|me";
    /** A dot with a TLD that stands alone or is cut off by a space ("Ea Ncode .nl", "Bol .com"). */
    private static final Pattern LONE_TLD = Pattern.compile("\\s+\\.(" + TLD + ")(?![\\p{L}\\p{N}])", Pattern.CASE_INSENSITIVE);
    /** A token that ends in a TLD: "EANcode.nl", "Booking.com", "co.uk" handled by the label rule. */
    private static final Pattern DOMAIN_TOKEN = Pattern.compile("^([\\p{L}\\p{N}][\\p{L}\\p{N}-]*(?:\\.[\\p{L}\\p{N}-]+)*)\\.(" + TLD + ")$",
            Pattern.CASE_INSENSITIVE);
    /** "Gmb H", "Thuis B": a single capital after a word in lower case was cut from it. */
    private static final Pattern CUT_CAPITAL = Pattern.compile("(\\p{Ll})\\s+(\\p{Lu})(?=[\\s,*]|$)");
    /** Processors that stand in front of the merchant ("PAYPAL *CANVA", "SUMUP *BAKKER", "CCV*SHOP"). */
    private static final Pattern PROCESSOR_PREFIX = Pattern.compile(
            "^\\s*(paypal|pp|mollie|sumup|sum up|ccv|zettle|izettle|sq|stripe|adyen|buckaroo|multisafepay|payconiq|worldline|klarna)\\s*\\*+\\s*",
            Pattern.CASE_INSENSITIVE);
    /** A merchant's own descriptor: "ANTHROPIC* CLAUDE SUB" = Anthropic, product Claude. */
    private static final Pattern MERCHANT_STAR = Pattern.compile("^([^*]{2,})\\*+\\s*(.*)$");
    /** Words of payment processors: a name made only of these (and legal forms) is no merchant. */
    private static final Set<String> PROCESSORS = Set.of("mollie", "paypal", "stripe", "adyen", "buckaroo", "multisafepay",
            "sumup", "ccv", "zettle", "izettle", "worldline", "payconiq", "klarna", "pay", "payments", "payment", "europe",
            "stichting", "derdengelden", "third", "party", "funds", "sarl", "cie", "sca", "et", "online", "services", "ingenico",
            "ogone", "afterpay", "riverty", "tikkie", "bunq", "nexi", "global", "collect", "betaaldiensten");
    private static final Set<String> PROCESSOR_CORE = Set.of("mollie", "paypal", "stripe", "adyen", "buckaroo", "multisafepay",
            "sumup", "ccv", "zettle", "izettle", "worldline", "payconiq", "klarna", "ingenico", "ogone", "afterpay", "riverty",
            "tikkie", "nexi");
    /** Legal forms a bank or a mail adds or drops (dots taken out). */
    private static final Set<String> LEGAL = Set.of("bv", "bvba", "nv", "sa", "sas", "srl", "sprl", "sarl", "gmbh", "ag",
            "ltd", "limited", "lda", "inc", "llc", "plc", "vof", "cv", "ua", "vzw", "aps", "ab", "oy", "kft", "spa", "cvba",
            "commv", "scrl", "sca", "kg", "ohg", "ug", "ek", "bvio", "pbc", "corp", "co", "gmbhcokg", "sl", "slu", "sro", "as");
    /** Words of the bank and the card terminal, and our own name. */
    private static final Set<String> BANK = Set.of("kaartbetaling", "banktransactie", "betaling", "overschrijving", "europese",
            "instantoverschrijving", "domiciliering", "domiciliëring", "correctie", "via", "enrosed", "bic", "iban", "uur",
            "om", "met", "debit", "mastercard", "visa", "maestro", "bancontact", "card", "kaart",
            "contactless", "terugbetaling", "storting", "mededeling", "referentie", "ref", "sepa", "incasso", "transfer",
            "bestelling", "order", "factuur", "invoice", "nr", "no", "nummer", "klant", "klantnummer", "datum",
            "naar", "van", "aan", "pos", "atm", "eur", "euro");
    /** Wallets that are a bank word only before "Pay" ("Apple Pay", "Google Pay"); alone they are the merchant. */
    private static final Set<String> WALLETS = Set.of("apple", "google", "samsung");
    /** Words a company name starts with that no mail searches on. */
    private static final Set<String> LEADING = Set.of("coöperatie", "cooperatie", "coop", "stichting", "vereniging", "firma",
            "the", "de", "het", "la", "le", "les", "die", "der", "das", "ets", "établissements", "etablissements");
    /** Words that name many firms: never a variant alone (only inside the whole name). */
    private static final Set<String> COMMON = Set.of("royal", "international", "internationaal", "european", "europe", "global",
            "service", "services", "group", "groep", "holding", "holdings", "trading", "handel", "new", "best", "general",
            "digital", "online", "shop", "store", "web", "mail", "flower", "flowers", "bloemen", "media", "solutions",
            "consulting", "partners", "partner", "company", "transport", "logistics", "logistiek", "shipping", "systems",
            "technologies", "tech", "invest", "management", "agency", "studio", "design", "products", "parking", "post",
            "nederland", "belgie", "belgië", "belgium", "benelux", "deutschland", "france", "china", "sub", "pro",
            "verpackung", "packaging", "verpakking", "print", "druk", "drukkerij", "office", "kantoor", "auto", "garage",
            "energie", "energy", "water", "gas", "telecom", "mobile", "insurance", "verzekering", "verzekeringen", "bank");
    /** Towns a card terminal writes after the merchant; never a name of their own. */
    private static final Set<String> PLACES = Set.of("geel", "amsterdam", "rotterdam", "utrecht", "eindhoven", "aalsmeer",
            "naaldwijk", "honselersdijk", "rijnsburg", "denhaag", "haag", "antwerpen", "anvers", "brussel", "bruxelles",
            "brussels", "gent", "ghent", "brugge", "leuven", "mechelen", "hasselt", "genk", "turnhout", "herentals", "mol",
            "kasterlee", "westerlo", "lier", "aalst", "kortrijk", "oostende", "namur", "liege", "luik", "charleroi",
            "dublin", "london", "paris", "berlin", "luxembourg", "luxemburg", "amstelveen", "schiphol", "hamburg",
            "duesseldorf", "düsseldorf", "koeln", "köln", "venlo", "breda", "tilburg", "zaventem", "machelen", "kunming",
            "shanghai", "shenzhen", "guangzhou", "sanfrancisco", "francisco", "san", "nl", "be", "de", "fr", "lu", "us",
            "usa", "ie", "gb", "uk", "cn");
    /** Short words that join two others and are no cut-off piece of a name. */
    private static final Set<String> CONNECTORS = Set.of("de", "la", "le", "en", "et", "of", "y", "da", "di", "du", "op", "in",
            "im", "am", "an", "to", "&", "and", "und", "a", "e", "i", "o", "u");
    private static final Map<String, Integer> IBAN_LENGTH = Map.ofEntries(Map.entry("BE", 16), Map.entry("NL", 18),
            Map.entry("DE", 22), Map.entry("FR", 27), Map.entry("LU", 20), Map.entry("GB", 22), Map.entry("IE", 22),
            Map.entry("ES", 24), Map.entry("IT", 27), Map.entry("AT", 20), Map.entry("CH", 21), Map.entry("DK", 18),
            Map.entry("PL", 28), Map.entry("PT", 25), Map.entry("SE", 24), Map.entry("FI", 18), Map.entry("LT", 20),
            Map.entry("EE", 20), Map.entry("LV", 21), Map.entry("CZ", 24), Map.entry("SK", 24), Map.entry("NO", 15),
            Map.entry("MT", 31), Map.entry("CY", 28), Map.entry("GR", 27), Map.entry("HU", 28), Map.entry("RO", 24),
            Map.entry("BG", 22), Map.entry("SI", 19), Map.entry("HR", 21), Map.entry("TR", 26));
    /** The start of an IBAN, also glued to the word before it (a PDF that lost its spaces: "IBANNL20...", "BelfiusBE88..."); the country's length and mod 97 guard it. */
    private static final Pattern IBAN_START = Pattern.compile("(?<![0-9])([A-Z]{2})(\\d{2})(?=\\s?[A-Z0-9])");
    private static final Pattern STRUCTURED = Pattern.compile("\\+\\+\\+\\s*(\\d{3})\\s*/\\s*(\\d{4})\\s*/\\s*(\\d{5})\\s*\\+\\+\\+|\\*\\*\\*\\s*(\\d{3})\\s*/\\s*(\\d{4})\\s*/\\s*(\\d{5})\\s*\\*\\*\\*");
    private static final Pattern BIC_AFTER = Pattern.compile("(?i)\\bBIC\\s*:?\\s*[A-Z0-9]{8,11}\\b");
    private static final Pattern DATE = Pattern.compile("\\b\\d{1,2}[-/.]\\d{1,2}[-/.]\\d{2,4}\\b|\\b\\d{4}-\\d{2}-\\d{2}\\b");
    private static final Pattern TIME = Pattern.compile("\\b\\d{1,2}[.:]\\d{2}\\s*(uur|u|h)?\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern MASKED_CARD = Pattern.compile("(?i)\\b\\d{0,4}X{2,4}\\b");
    private static final Pattern REF_TOKEN = Pattern.compile("[\\p{L}\\p{N}]+(?:[-/._][\\p{L}\\p{N}]+)*");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    /** Four letters or more with a long number stuck to them. */
    private static final Pattern GLUED_TICKET = Pattern.compile("(?<![\\p{L}\\p{N}])(\\p{L}{4,})(\\d{8,16})(?![\\p{L}\\p{N}])");
    /** A month or a quarter with its year ("12/2026", "2026-12", "Q4/2026", "11.2026"): only a weak number (beside the name). */
    private static final Pattern PERIOD = Pattern.compile("(?i)(?<![\\p{L}\\p{N}])(?:(?:0?[1-9]|1[0-2])[-/.]20\\d{2}(?!\\d)"
            + "|20\\d{2}[-/.](?:0?[1-9]|1[0-2])(?![\\d])|q[1-4][-/. ]?20\\d{2}(?!\\d)|20\\d{2}[-/. ]?q[1-4])(?![\\p{L}\\p{N}])");
    /** Day and month without a year ("01/12"). */
    private static final Pattern DAY_MONTH = Pattern.compile("(?<![\\p{L}\\p{N}/])(?:0?[1-9]|[12]\\d|3[01])/(?:0?[1-9]|1[0-2])(?![\\p{N}/])");
    /** A country's two letters with a post code, glued as a card terminal writes it ("US94104", "SG068811", "BE2440"). */
    private static final Pattern COUNTRY_POSTCODE = Pattern.compile("(US|SG|GB|UK|NL|BE|DE|FR|LU|IE|CN|HK|CA|AU|ES|IT|AT|CH|DK|SE"
            + "|NO|PL|PT|CZ|JP|IN|AE|TR|IL|NZ|FI)\\d{4,6}");
    /** Words of a card payment: the four-digit groups in such a text are the card number's, also when the masked part was cut off. */
    private static final Pattern CARD_WORDS = Pattern.compile("(?i)\\b(mastercard|maestro|visa|debetkaart|kredietkaart|bancontact|debit card|credit card)\\b");
    /** A postal code a card terminal writes ("BE2440", "NL1017AB", "2440"). */
    private static final Pattern POSTAL = Pattern.compile("[a-z]{0,2}\\d{4,5}[a-z]{0,2}");

    private MailNames() {}

    /** Raw names and references (at most 8 each, 120 characters each are used) to what to look for. */
    public static Names of(List<String> rawNames, List<String> rawRefs) {
        return of(rawNames, rawRefs, Set.of());
    }

    /**
     * The same, without our own numbers: own = compact upper case VAT number, company number and IBAN of Enrosed
     * (printed on many invoices to us, so never a reason).
     */
    public static Names of(List<String> rawNames, List<String> rawRefs, Set<String> own) {
        Set<String> domains = new LinkedHashSet<>();
        Set<String> labels = new LinkedHashSet<>();
        Set<String> phrases = new LinkedHashSet<>();
        Set<String> numbers = new LinkedHashSet<>();
        Set<String> strong = new LinkedHashSet<>();
        Set<String> ibans = new LinkedHashSet<>();
        Map<String, String> written = new java.util.LinkedHashMap<>();
        for (String raw : limited(rawNames)) {
            name(ticketOff(raw, numbers, strong), domains, labels, phrases);
            ibans.addAll(ibans(raw));
        }
        for (String raw : limited(rawRefs)) {
            /* Domains written in a reference count as the merchant's ("Bestelling 4471 EANcode.nl"). */
            List<String> words = new ArrayList<>();
            for (String token : repaired(raw).split("\\s+")) {
                String domain = glued(edge(token), words);
                if (domain != null) addDomain(domain, domains, labels);
                else words.add(edge(token));
            }
            ibans.addAll(ibans(raw));
            references(raw, numbers, strong, written);
        }
        /* No name at all ("88123" typed in the search field): the numbers written as names count on their own. */
        if (domains.isEmpty() && labels.isEmpty() && phrases.isEmpty()) {
            for (String raw : limited(rawNames)) references(raw, numbers, strong, written);
        }
        if (own != null && !own.isEmpty()) {
            numbers.removeIf(own::contains);
            strong.removeIf(own::contains);
            ibans.removeIf(own::contains);
        }
        List<String> labelList = new ArrayList<>(labels);
        if (labelList.size() > MAX_LABELS) labelList = new ArrayList<>(labelList.subList(0, MAX_LABELS));
        List<String> shown = new ArrayList<>();
        for (String domain : domains) if (shown.size() < 4) shown.add(domain);
        for (String phrase : phrases) {
            String key = compact(phrase);
            if (shown.size() >= 5) break;
            if (shown.stream().noneMatch(one -> compact(one).startsWith(key) || key.startsWith(stripTld(compact(one))))) shown.add(phrase);
        }
        for (String number : numbers) {
            if (shown.size() >= 7) break;
            /* A number typed on its own is shown too, also a short one. */
            if (strong.contains(number) || (domains.isEmpty() && labels.isEmpty() && phrases.isEmpty())) {
                shown.add(written.getOrDefault(number, number));
            }
        }
        return new Names(List.copyOf(domains), List.copyOf(labelList), List.copyOf(phrases), List.copyOf(numbers),
                Set.copyOf(strong), List.copyOf(ibans), List.copyOf(shown), Map.copyOf(written), cardDay(rawRefs));
    }

    private static final Pattern CARD_DAY = Pattern.compile("\\b(\\d{2})-(\\d{2})-(20\\d{2})\\b");

    /** The day of a card payment: the date its text writes after the card words. */
    static java.time.LocalDate cardDay(List<String> rawRefs) {
        for (String raw : limited(rawRefs)) {
            Matcher words = CARD_WORDS.matcher(raw);
            if (!words.find()) continue;
            Matcher day = CARD_DAY.matcher(raw);
            if (!day.find(words.start())) continue;
            try {
                return java.time.LocalDate.of(Integer.parseInt(day.group(3)), Integer.parseInt(day.group(2)), Integer.parseInt(day.group(1)));
            } catch (java.time.DateTimeException invalid) {
                return null;
            }
        }
        return null;
    }

    private static List<String> limited(List<String> raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        for (String one : raw) {
            if (one == null || one.isBlank()) continue;
            String text = Normalizer.normalize(one, Normalizer.Form.NFC).strip();
            out.add(text.length() > MAX_RAW ? text.substring(0, MAX_RAW) : text);
            if (out.size() >= MAX_NAMES) break;
        }
        return out;
    }

    /**
     * A card terminal glues the ticket number to the name ("ETIHADAIR6072419883975"): the letters are the name, the
     * digits a number; an airline's own prefix (three digits before the ten of the ticket) also goes without.
     */
    private static String ticketOff(String raw, Set<String> numbers, Set<String> strong) {
        Matcher glued = GLUED_TICKET.matcher(raw);
        StringBuilder out = new StringBuilder();
        while (glued.find()) {
            String digits = glued.group(2);
            numbers.add(digits);
            strong.add(digits);
            if (digits.length() == 13) {
                numbers.add(digits.substring(3));
                strong.add(digits.substring(3));
            }
            glued.appendReplacement(out, Matcher.quoteReplacement(glued.group(1) + " "));
        }
        return glued.appendTail(out).toString();
    }

    /**
     * A name he typed himself that leaves nothing (every word a bank word, legal form or town: "Order Champ" is kept,
     * "Card" alone is not): searched as typed, as one label and one phrase, so his own word is always looked for.
     */
    public static Names withTyped(Names names, List<String> typed) {
        if (!names.domains().isEmpty() || !names.labels().isEmpty() || !names.phrases().isEmpty() || typed == null) return names;
        List<String> labels = new ArrayList<>();
        List<String> phrases = new ArrayList<>();
        for (String raw : limited(typed)) {
            String phrase = raw.replaceAll("\\s+", " ").strip();
            String label = compact(phrase);
            if (!label.matches(".*\\p{L}.*") || label.length() < 2) continue;
            if (!labels.contains(label)) labels.add(label);
            if (phrase.length() <= 60 && !phrases.contains(phrase)) phrases.add(phrase);
        }
        if (labels.isEmpty()) return names;
        List<String> shown = new ArrayList<>(phrases);
        shown.addAll(names.shown());
        return new Names(names.domains(), List.copyOf(labels), List.copyOf(phrases), names.numbers(), names.strong(),
                names.ibans(), List.copyOf(shown), names.written(), names.cardDay());
    }

    /* ------------------------------------------------------------- one name */

    private static void name(String raw, Set<String> domains, Set<String> labels, Set<String> phrases) {
        String text = raw;
        Matcher processor = PROCESSOR_PREFIX.matcher(text);
        if (processor.find()) text = text.substring(processor.end());
        else {
            Matcher star = MERCHANT_STAR.matcher(text);
            /* "ANTHROPIC* CLAUDE SUB": the merchant before the star; what follows is its product. */
            if (star.matches()) text = star.group(1);
        }
        text = repaired(text);
        /* Tokens: a domain token gives its domain and label; the rest are words. */
        List<String> words = new ArrayList<>();
        List<String> tokens = new ArrayList<>(List.of(text.split("[\\s,;:()\"/+|*]+")));
        for (int index = 0; index < tokens.size(); index++) {
            String token = edge(tokens.get(index));
            if (token.isEmpty()) continue;
            String domain = glued(token, words);
            if (domain != null) {
                addDomain(domain, domains, labels);
                words.add(domain.substring(0, domain.indexOf('.')));
                continue;
            }
            words.add(token);
        }
        /* Drop what never names the merchant; a name made only of a processor's words is none. */
        List<String> kept = new ArrayList<>();
        boolean processorOnly = true;
        boolean anyWord = false;
        for (int index = 0; index < words.size(); index++) {
            String word = words.get(index);
            String lower = plain(word);
            if (lower.isEmpty()) continue;
            anyWord = true;
            /* "Apple Pay", "Google Pay": the bank's words; "Google Ireland", "Apple" alone: the merchant. */
            if (WALLETS.contains(lower) && index + 1 < words.size() && "pay".equals(plain(words.get(index + 1)))) {
                if (!kept.isEmpty()) break;
                index++;
                continue;
            }
            if (!PROCESSORS.contains(lower) && !LEGAL.contains(lower)) processorOnly = false;
            /* After the name the bank's own text begins ("COLRUYT GEEL ... Betaling met Apple Pay"). */
            if (BANK.contains(lower) && !kept.isEmpty()) break;
            if (LEGAL.contains(lower) || BANK.contains(lower) || PLACES.contains(lower)) continue;
            if (POSTAL.matcher(lower).matches()) continue;
            if (kept.isEmpty() && LEADING.contains(lower)) continue;
            if (!kept.isEmpty() && CONNECTORS.contains(lower)) continue;
            if (!lower.matches(".*\\p{L}.*")) continue;
            if (lower.matches("x{2,}")) continue;
            kept.add(word);
        }
        if (anyWord && processorOnly && kept.stream().anyMatch(word -> PROCESSOR_CORE.contains(plain(word)))) return;
        if (kept.stream().map(MailNames::plain).allMatch(word -> PROCESSORS.contains(word) || PROCESSOR_CORE.contains(word))
                && kept.stream().anyMatch(word -> PROCESSOR_CORE.contains(plain(word)))) return;
        /* Join pieces Odoo cut: a lone one or two letters with the next word ("Q PARK" = Q-Park, "Ea Ncode" = EANcode). */
        List<String> joined = new ArrayList<>();
        for (int index = 0; index < kept.size(); index++) {
            String word = kept.get(index);
            String lower = plain(word);
            if (index + 1 < kept.size() && lower.length() <= 2 && lower.matches("\\p{L}+") && !CONNECTORS.contains(lower)) {
                joined.add(word + kept.get(++index));
                continue;
            }
            joined.add(word);
        }
        if (joined.isEmpty()) return;
        /* A firm of four words or more writes its initials in its address: European Shipping (And) Transport Agencies = esta. */
        StringBuilder initials = new StringBuilder();
        for (String word : kept) if (plain(word).length() > 1) initials.append(plain(word).charAt(0));
        if (initials.length() >= 4 && initials.length() <= 6 && initials.toString().matches("[a-z]+")) labels.add(initials.toString());
        List<String> core = joined.subList(0, Math.min(3, joined.size()));
        String whole = compact(String.join("", core));
        if (label(whole)) labels.add(whole);
        if (core.size() >= 3) {
            String two = compact(core.get(0) + core.get(1));
            if (label(two) && two.length() >= 6) labels.add(two);
        }
        String first = compact(core.get(0));
        if (core.size() == 1 || (first.length() >= 4 && !COMMON.contains(first) && !common(first))) {
            if (label(first)) labels.add(first);
        }
        /* "Royal FloraHolland": the rest when the first word names many firms. */
        if (core.size() >= 2 && COMMON.contains(first)) {
            String rest = compact(String.join("", core.subList(1, core.size())));
            if (rest.length() >= 5 && !COMMON.contains(rest)) labels.add(rest);
        }
        String phrase = String.join(" ", core).replaceAll("\\s+", " ").strip();
        if (phrase.length() > 60) phrase = phrase.substring(0, 60).strip();
        if (compact(phrase).length() >= 2) phrases.add(phrase);
    }

    /**
     * The domain a token ends in, with the pieces cut off before it glued on ("Ea" + "Ncode.nl" = eancode.nl); those
     * pieces are taken off words. Null when the token is no domain.
     */
    private static String glued(String token, List<String> words) {
        String domain = domainOf(token);
        if (domain == null) return null;
        StringBuilder label = new StringBuilder(domain.substring(0, domain.indexOf('.')));
        int back = words.size() - 1;
        while (back >= 0 && words.size() - back <= 2 && piece(words.get(back))) {
            label.insert(0, compact(words.get(back)));
            back--;
        }
        while (words.size() > back + 1) words.remove(words.size() - 1);
        return label + domain.substring(domain.indexOf('.'));
    }

    /** A cut-off piece of a name: one to three letters ("Ea", "Q"), not a joining word. */
    private static boolean piece(String word) {
        String lower = plain(word);
        return lower.length() <= 3 && lower.matches("\\p{L}+") && !CONNECTORS.contains(lower) && !LEGAL.contains(lower)
                && !BANK.contains(lower);
    }

    private static boolean common(String word) {
        return COMMON.contains(word) || PLACES.contains(word) || LEGAL.contains(word) || BANK.contains(word);
    }

    /** A label worth comparing: three characters, or two with a digit ("q8"); never a legal form, town or bank word. */
    private static boolean label(String value) {
        if (value == null || value.isEmpty() || value.length() > 60) return false;
        if (common(value) && !value.matches(".*\\d.*")) return false;
        if (!value.matches(".*\\p{L}.*")) return false;
        return value.length() >= 3 || (value.length() == 2 && value.matches(".*\\d.*"));
    }

    private static void addDomain(String domain, Set<String> domains, Set<String> labels) {
        String lower = domain.toLowerCase(Locale.ROOT);
        String label = registeredLabel(lower);
        if (label == null || label.length() < 2 || OWN.contains(lower)) return;
        domains.add(lower);
        String compactLabel = compact(label);
        if (label(compactLabel) || compactLabel.length() >= 2) labels.add(compactLabel);
        labels.add(compact(lower));
    }

    private static final Set<String> OWN = Set.of("enrosed.com", "enrosed.be");

    /** "Ea Ncode .nl" to "Ea Ncode.nl", "Gmb H" to "GmbH". */
    static String repaired(String raw) {
        if (raw == null) return "";
        String text = Normalizer.normalize(raw, Normalizer.Form.NFC);
        text = LONE_TLD.matcher(text).replaceAll(".$1");
        text = CUT_CAPITAL.matcher(text).replaceAll("$1$2");
        return text.replaceAll("\\s{2,}", " ").strip();
    }

    /** A token that is a domain ("EANcode.nl", "eancode.nl/"), lower case; else null. */
    static String domainOf(String token) {
        String bare = edge(token);
        int at = bare.lastIndexOf('@');
        if (at >= 0) bare = bare.substring(at + 1);
        bare = bare.replaceFirst("(?i)^(https?://)?(www\\.)?", "");
        int slash = bare.indexOf('/');
        if (slash >= 0) bare = bare.substring(0, slash);
        Matcher matcher = DOMAIN_TOKEN.matcher(bare);
        if (!matcher.matches()) return null;
        String domain = bare.toLowerCase(Locale.ROOT);
        String first = domain.substring(0, domain.indexOf('.'));
        if (!first.matches(".*\\p{L}.*")) return null;
        return domain;
    }

    /** The name in a domain: "mail.anthropic.com" anthropic, "q-park.nl" q-park, "x.co.uk" x. */
    static String registeredLabel(String domain) {
        if (domain == null) return null;
        String[] parts = domain.toLowerCase(Locale.ROOT).split("\\.");
        if (parts.length < 2) return null;
        int index = parts.length - 2;
        if (parts.length >= 3 && Set.of("co", "com", "org", "net", "ac", "gov").contains(parts[parts.length - 2])
                && parts[parts.length - 1].length() == 2) index = parts.length - 3;
        return parts[index];
    }

    /* ------------------------------------------------------------ references */

    private static void references(String raw, Set<String> numbers, Set<String> strong, Map<String, String> written) {
        String text = Normalizer.normalize(raw, Normalizer.Form.NFC);
        Matcher structured = STRUCTURED.matcher(text);
        StringBuilder rest = new StringBuilder();
        int last = 0;
        while (structured.find()) {
            String digits = structured.group(1) != null ? structured.group(1) + structured.group(2) + structured.group(3)
                    : structured.group(4) + structured.group(5) + structured.group(6);
            numbers.add(digits);
            strong.add(digits);
            written.putIfAbsent(digits, "+++" + digits.substring(0, 3) + "/" + digits.substring(3, 7) + "/" + digits.substring(7) + "+++");
            rest.append(text, last, structured.start()).append(' ');
            last = structured.end();
        }
        rest.append(text.substring(last));
        String plain = rest.toString();
        for (String iban : ibanSpans(plain)) plain = plain.replace(iban, " ");
        plain = BIC_AFTER.matcher(plain).replaceAll(" ");
        boolean card = MASKED_CARD.matcher(plain).find() || CARD_WORDS.matcher(plain).find();
        plain = DATE.matcher(plain).replaceAll(" ");
        plain = TIME.matcher(plain).replaceAll(" ");
        Matcher period = PERIOD.matcher(plain);
        while (period.find()) {
            String whole = period.group().replaceAll("[^\\p{L}\\p{N}]", "").toUpperCase(Locale.ROOT);
            if (whole.replaceAll("\\D", "").length() >= 4) {
                numbers.add(whole);
                written.putIfAbsent(whole, period.group());
            }
        }
        plain = period.replaceAll(" ");
        plain = DAY_MONTH.matcher(plain).replaceAll(" ");
        plain = TIME.matcher(plain).replaceAll(" ");
        plain = MASKED_CARD.matcher(plain).replaceAll(" ");
        Matcher token = REF_TOKEN.matcher(plain);
        while (token.find()) {
            String value = token.group();
            if (domainOf(value) != null) continue;
            String whole = value.replaceAll("[^\\p{L}\\p{N}]", "").toUpperCase(Locale.ROOT);
            int digitCount = whole.replaceAll("\\D", "").length();
            if (digitCount < 4) continue;
            /* The groups of a card number are no reference. */
            if (card && whole.matches("\\d{4}")) continue;
            if (whole.matches("[A-Z]{2}\\d{4}")) continue;
            if (card && value.equals(whole) && COUNTRY_POSTCODE.matcher(whole).matches()) continue;
            if (!year(whole)) numbers.add(whole);
            written.putIfAbsent(whole, value);
            if (whole.length() >= 6 && digitCount >= 5 || digitCount >= 7) strong.add(whole);
            Matcher runs = DIGITS.matcher(value);
            while (runs.find()) {
                String run = runs.group();
                if (run.length() < 4 || run.equals(whole) || year(run)) continue;
                if (card && run.length() == 4) continue;
                numbers.add(run);
                if (run.length() >= 6) strong.add(run);
            }
        }
    }

    private static boolean year(String value) {
        if (!value.matches("\\d{4}")) return false;
        int year = Integer.parseInt(value);
        return year >= 2015 && year <= 2040;
    }

    /** Valid IBANs in a text, compact upper case. */
    public static List<String> ibans(String text) {
        List<String> found = new ArrayList<>();
        for (String span : ibanSpans(text == null ? "" : text)) {
            String compact = span.replace(" ", "").toUpperCase(Locale.ROOT);
            if (!found.contains(compact)) found.add(compact);
        }
        return found;
    }

    /** The IBANs as written (with their spaces), each checked by its country's length and mod 97. */
    private static List<String> ibanSpans(String text) {
        List<String> spans = new ArrayList<>();
        /* Upper case letter by letter, so every index stays the one of the text ("ß" and "ﬁ" stay one character). */
        char[] same = text.toCharArray();
        for (int index = 0; index < same.length; index++) same[index] = Character.toUpperCase(same[index]);
        String upper = new String(same);
        Matcher start = IBAN_START.matcher(upper);
        while (start.find()) {
            Integer length = IBAN_LENGTH.get(start.group(1));
            if (length == null) continue;
            StringBuilder compact = new StringBuilder();
            int end = start.start();
            while (end < upper.length() && compact.length() < length) {
                char c = upper.charAt(end);
                if (Character.isLetterOrDigit(c)) compact.append(c);
                else if (c != ' ') break;
                end++;
            }
            if (compact.length() != length) continue;
            if (end < upper.length() && Character.isLetterOrDigit(upper.charAt(end))
                    && end > 0 && upper.charAt(end - 1) != ' ') continue;
            if (!ibanValid(compact.toString())) continue;
            spans.add(text.substring(start.start(), end));
        }
        return spans;
    }

    public static boolean ibanValid(String compact) {
        if (compact == null || compact.length() < 15 || compact.length() > 34) return false;
        String moved = compact.substring(4) + compact.substring(0, 4);
        StringBuilder digits = new StringBuilder();
        for (char c : moved.toCharArray()) {
            if (Character.isDigit(c)) digits.append(c);
            else if (c >= 'A' && c <= 'Z') digits.append(c - 'A' + 10);
            else return false;
        }
        return new BigInteger(digits.toString()).mod(BigInteger.valueOf(97)).intValue() == 1;
    }

    /* ---------------------------------------------------------------- shared */

    /** Lower case, accents off, letters and digits only: "Q-Park.nl" qparknl, "Coöperatie" cooperatie. */
    public static String compact(String text) {
        if (text == null) return "";
        String bare = Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return bare.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static String plain(String word) {
        return compact(word);
    }

    private static String edge(String token) {
        return token == null ? "" : token.replaceAll("^[^\\p{L}\\p{N}]+|[^\\p{L}\\p{N}]+$", "");
    }

    private static String stripTld(String compactDomain) {
        return compactDomain.replaceFirst("(" + TLD + ")$", "");
    }
}
