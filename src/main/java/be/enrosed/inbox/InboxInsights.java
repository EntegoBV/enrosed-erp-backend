package be.enrosed.inbox;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a mail says about itself, read with plain rules inside the ERP (no service outside it): the language it is
 * written in, what it is about, whether it asks for haste, and what the sender's signature gives away (telephone,
 * website, VAT number, a person and a company name). Hints for the screen, never a decision: a wrong guess costs a
 * chip, nothing else. Emre, 2026-12-07: "slimme functionaliteiten per email".
 */
public final class InboxInsights {
    private InboxInsights() {}

    public static final String QUOTE = "QUOTE";
    public static final String ORDER = "ORDER";
    public static final String INVOICE = "INVOICE";
    public static final String DELIVERY = "DELIVERY";
    public static final String COMPLAINT = "COMPLAINT";
    public static final String SAMPLE = "SAMPLE";
    /**
     * Not a topic these rules ever give: what the automatic reading (InboxAnalysis) files a mail under that fits none
     * of the six. It only ever stands in inbox_thread.ai_category, never in topic.
     */
    public static final String OTHER = "OTHER";
    /** The six topics, for checking a code that came from outside. */
    public static final Set<String> TOPIC_CODES = Set.of(QUOTE, ORDER, INVOICE, DELIVERY, COMPLAINT, SAMPLE);

    /** language: a two-letter code of shared.Language or null; topic: one of the six topic codes or null. */
    public record Reading(String language, String topic, boolean urgent) {}

    /** What the signature of a mail gives away; every field may be empty or null. */
    public record Found(List<String> phones, List<String> websites, String vatNumber, String person, String company) {
        public boolean isEmpty() {
            return phones.isEmpty() && websites.isEmpty() && vatNumber == null && person == null && company == null;
        }
    }

    private static final int SAMPLE_CHARS = 6_000;

    /* ------------------------------------------------------------ language */

    /** Everyday words that give a language away; words two languages share (de, en, in, is, je) are left out. */
    private static final Map<String, Set<String>> WORDS = new LinkedHashMap<>();
    static {
        WORDS.put("nl", Set.of("het", "een", "van", "voor", "met", "niet", "graag", "bedankt", "groeten", "vriendelijke",
                "wij", "onze", "kunnen", "naar", "bij", "ook", "maar", "dat", "zijn", "nog", "heb", "hebben", "wat", "als",
                "dan", "uw", "jullie", "deze", "geen", "goed", "alvast", "beste", "dag", "hoe", "wel", "worden", "zou",
                "mvg", "ik", "aan", "om", "er"));
        WORDS.put("fr", Set.of("le", "la", "les", "des", "et", "est", "pour", "vous", "nous", "ne", "pas", "que", "qui",
                "dans", "sur", "avec", "bonjour", "merci", "cordialement", "votre", "notre", "une", "au", "aux", "du",
                "ce", "cette", "sont", "mais", "bien", "salutations", "nos", "vos", "avons", "avez", "serait", "plus",
                "comme", "je", "j'ai", "c'est", "d'un", "madame", "monsieur"));
        WORDS.put("en", Set.of("the", "and", "to", "you", "for", "we", "that", "this", "with", "have", "are", "your",
                "our", "please", "thanks", "thank", "regards", "hello", "hi", "dear", "would", "could", "can", "from",
                "be", "will", "not", "but", "it", "at", "as", "an", "i", "my", "us", "if", "about", "best", "kind"));
        WORDS.put("de", Set.of("der", "das", "und", "ist", "nicht", "mit", "für", "sie", "wir", "ich", "ein", "eine",
                "auf", "zu", "dem", "von", "bitte", "danke", "grüße", "grüßen", "freundlichen", "guten", "sehr",
                "geehrte", "geehrter", "haben", "können", "auch", "oder", "wie", "uns", "ihre", "ihr", "vielen", "dank",
                "mfg", "wäre", "gerne", "noch", "bei", "einen"));
        WORDS.put("es", Set.of("el", "los", "las", "y", "con", "una", "gracias", "hola", "saludos", "usted", "nosotros",
                "estimado", "estimada", "buenos", "días", "pero", "más", "muy", "tiene", "quiero", "pedido", "precio",
                "del", "al", "lo", "su", "sus", "para", "por", "que", "como", "nos", "favor", "cordial", "un", "es"));
        WORDS.put("pt", Set.of("os", "as", "com", "uma", "não", "obrigado", "obrigada", "olá", "cumprimentos", "você",
                "nós", "bom", "dia", "mas", "mais", "seu", "sua", "do", "da", "dos", "das", "em", "no", "na", "muito",
                "tem", "preço", "encomenda", "estou", "são", "para", "por", "que", "como", "um", "ao", "pelo", "pela"));
        WORDS.put("pl", Set.of("w", "z", "na", "do", "nie", "się", "że", "jest", "to", "dla", "proszę", "dziękuję",
                "dzień", "dobry", "pozdrawiam", "pozdrowienia", "czy", "jak", "oraz", "od", "po", "za", "są", "mam",
                "zamówienie", "cena", "witam", "szanowni", "państwo", "i", "o", "bardzo"));
        WORDS.put("tr", Set.of("ve", "bir", "bu", "için", "ile", "merhaba", "teşekkürler", "teşekkür", "saygılar",
                "saygılarımla", "lütfen", "fiyat", "sipariş", "iyi", "günler", "çok", "var", "mı", "mi", "olarak",
                "bilgi", "rica", "ederim", "selam", "daha", "kadar", "gibi", "ama", "bize", "size"));
    }
    private static final Pattern WORD_SPLIT = Pattern.compile("[^\\p{L}']+");

    /** The language most of the everyday words belong to; null when the text is too short or undecided. */
    public static String language(String text) {
        if (text == null || text.isBlank()) return null;
        String sample = (text.length() > SAMPLE_CHARS ? text.substring(0, SAMPLE_CHARS) : text).toLowerCase(Locale.ROOT);
        int letters = 0;
        int greek = 0;
        for (int index = 0; index < sample.length(); index++) {
            char c = sample.charAt(index);
            if (!Character.isLetter(c)) continue;
            letters++;
            if ((c >= 0x0370 && c <= 0x03FF) || (c >= 0x1F00 && c <= 0x1FFF)) greek++;
        }
        if (letters >= 12 && greek * 2 > letters) return "el";
        Map<String, Integer> score = new HashMap<>();
        int words = 0;
        for (String word : WORD_SPLIT.split(sample)) {
            if (word.isEmpty()) continue;
            words++;
            for (Map.Entry<String, Set<String>> entry : WORDS.entrySet()) {
                if (entry.getValue().contains(word)) score.merge(entry.getKey(), 1, Integer::sum);
            }
        }
        String best = null;
        int bestScore = 0;
        int second = 0;
        for (Map.Entry<String, Set<String>> entry : WORDS.entrySet()) {
            int value = score.getOrDefault(entry.getKey(), 0);
            if (value > bestScore) {
                second = bestScore;
                bestScore = value;
                best = entry.getKey();
            } else if (value > second) {
                second = value;
            }
        }
        int needed = words < 14 ? 2 : 3;
        /* Clearly ahead of the runner-up: Spanish and Portuguese, or Dutch and German, share many small words. */
        if (best == null || bestScore < needed || bestScore * 10 < second * 13) return null;
        return best;
    }

    /* --------------------------------------------------------------- topic */

    private static Pattern words(String alternatives) {
        return Pattern.compile("(?<![\\p{L}\\p{N}])(?:" + alternatives + ")(?![\\p{L}\\p{N}])",
                Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    /** In the order a tie is settled: a complaint about an order is a complaint. */
    private static final Map<String, Pattern> TOPICS = new LinkedHashMap<>();
    static {
        TOPICS.put(COMPLAINT, words("klacht\\p{L}*|beschadig\\p{L}*|kapot\\p{L}*|defect\\p{L}*|ontbre[ek]\\p{L}*|verkeerd\\p{L}*"
                + "|complaint\\p{L}*|damaged?|broken|missing|defective|r[ée]clamation\\p{L}*|endommag\\p{L}*|cass[ée]e?s?"
                + "|manquant\\p{L}*|ab[iî]m[ée]e?s?|reklamation\\p{L}*|beschädigt\\p{L}*|kaputt\\p{L}*|fehlt|fehlen|defekt\\p{L}*"
                + "|reclamaci[oó]n\\p{L}*|dañad\\p{L}*|reclama[cç][aã]o|danificad\\p{L}*|reklamacj\\p{L}*|uszkodz\\p{L}*"
                + "|şikayet\\p{L}*|hasarl\\p{L}*|kırık\\p{L}*|παράπον\\p{L}*|ζημι\\p{L}*"));
        TOPICS.put(ORDER, words("bestel\\p{L}*|(?<!in )order(?! to)|orders|purchase order|commande\\p{L}*|commander|pedidos?"
                + "|encomenda\\p{L}*|zamówieni\\p{L}*|sipariş\\p{L}*|παραγγελ\\p{L}*"));
        TOPICS.put(QUOTE, words("offerte\\p{L}*|prijs\\p{L}*|prijzen|quotation\\p{L}*|quote|offers?|price ?list\\p{L}*|pricing"
                + "|prices?|devis|offres?|tarifs?|prix|angebot\\p{L}*|preisliste\\p{L}*|preise?"
                + "|cotizaci[oó]n\\p{L}*|presupuesto\\p{L}*|precios?|or[cç]amento\\p{L}*|pre[cç]os?|wycen\\p{L}*|cennik\\p{L}*|cen[ay]"
                + "|teklif\\p{L}*|fiyat\\p{L}*|προσφορ\\p{L}*|τιμοκατάλογ\\p{L}*|τιμές"));
        TOPICS.put(INVOICE, words("factu\\p{L}*|betal\\p{L}*|betaald|creditnota\\p{L}*|invoice\\p{L}*|payment\\p{L}*|paid"
                + "|credit note\\p{L}*|paiement\\p{L}*|rechnung\\p{L}*|zahlung\\p{L}*|bezahlt|überweisung\\p{L}*"
                + "|overschrijving\\p{L}*|pagos?|fatura\\p{L}*|pagamento\\p{L}*|faktur\\p{L}*|płatnoś\\p{L}*|ödeme\\p{L}*"
                + "|τιμολόγι\\p{L}*|πληρωμ\\p{L}*"));
        TOPICS.put(DELIVERY, words("lever(?!ancier)\\p{L}*|gelever\\p{L}*|verzend\\p{L}*|verzonden|zending\\p{L}*|track(?:ing)?"
                + "|track ?& ?trace|deliver\\p{L}*|shipping|shipment\\p{L}*|shipped|livraison\\p{L}*|exp[ée]dition\\p{L}*"
                + "|lieferung\\p{L}*|geliefert|versand\\p{L}*|entrega\\p{L}*|env[ií]os?|dostaw\\p{L}*|wysyłk\\p{L}*"
                + "|teslimat\\p{L}*|kargo\\p{L}*|παράδοσ\\p{L}*|αποστολ\\p{L}*"));
        TOPICS.put(SAMPLE, words("sta(?:al|len)|samples?|catalog\\p{L}*|[ée]chantillon\\p{L}*|muster|katalog\\p{L}*|muestras?"
                + "|cat[aá]logo\\p{L}*|amostras?|pr[oó]bk\\p{L}*|numune\\p{L}*|δείγμα\\p{L}*|κατάλογ\\p{L}*"));
    }
    private static final Pattern URGENT = words("dringend\\p{L}*|spoed\\p{L}*|zo snel mogelijk|z\\.?s\\.?m\\.?|urgent\\p{L}*|asap"
            + "|as soon as possible|immediately|d[èe]s que possible|au plus vite|dringlich|eilt|sofort|umgehend"
            + "|lo antes posible|pilne|pilnie|acil|επείγον\\p{L}*");

    private static final Pattern REPLY = Pattern.compile("^\\s*(?:re|aw|antw|sv|fwd?|tr|wg)\\s*(?:\\[\\d+])?\\s*:", Pattern.CASE_INSENSITIVE);

    /**
     * What the mail is about: the topic its subject and text name most often. A fresh subject counts twice; the
     * subject of an answer is the earlier mail's and counts once, so "Re: Offerte" with "we bestellen" is an order.
     */
    public static String topic(String subject, String text) {
        String head = subject == null ? "" : subject;
        int weight = REPLY.matcher(head).find() ? 1 : 2;
        String body = text == null ? "" : text.length() > SAMPLE_CHARS ? text.substring(0, SAMPLE_CHARS) : text;
        String best = null;
        int bestScore = 0;
        for (Map.Entry<String, Pattern> entry : TOPICS.entrySet()) {
            int value = weight * count(entry.getValue(), head) + count(entry.getValue(), body);
            if (value > bestScore) {
                bestScore = value;
                best = entry.getKey();
            }
        }
        return best;
    }

    public static boolean urgent(String subject, String text) {
        if (subject != null && URGENT.matcher(subject).find()) return true;
        if (text == null) return false;
        return URGENT.matcher(text.length() > SAMPLE_CHARS ? text.substring(0, SAMPLE_CHARS) : text).find();
    }

    public static Reading read(String subject, String text) {
        String both = (subject == null ? "" : subject + "\n") + (text == null ? "" : text);
        return new Reading(language(both), topic(subject, text), urgent(subject, text));
    }

    private static int count(Pattern pattern, String text) {
        if (text.isEmpty()) return 0;
        int found = 0;
        Matcher matcher = pattern.matcher(text);
        while (matcher.find() && found < 20) found++;
        return found;
    }

    /* ----------------------------------------------------------- signature */

    /* Not right after two capitals ("BE 0123.456.789" is a VAT number, "NL12 ..." a bank account). */
    private static final Pattern PHONE = Pattern.compile("(?<![\\w@/.])(?<![A-Z]{2} )(?:\\+|00)?\\(?\\d[\\d ().\\-/]{6,20}\\d(?![\\w@])");
    private static final Pattern PHONE_LABEL = Pattern.compile(
            "(?<![\\p{L}])(?:tel|telefoon|telefon|t[ée]l[ée]phone|phone|gsm|mob|mobile|mobiel|mobil|cell|handy|whatsapp|t|m|p)\\s*[.:)]",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern NOT_A_PHONE = Pattern.compile(
            "(?<![\\p{L}])(?:iban|bic|swift|btw|vat|tva|ust|mwst|kvk|rpr|kbo|siret|siren|nip|regon|order|bestel\\p{L}*|factu\\p{L}*"
                    + "|invoice|ref|nr|no|n°)(?![\\p{L}])", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern DATE = Pattern.compile("\\d{1,4}[/.\\-]\\d{1,2}[/.\\-]\\d{2,4}");
    private static final Pattern WEBSITE = Pattern.compile(
            "(?<![\\w@.])(?:https?://(?:www\\.)?|www\\.)([a-z0-9][a-z0-9-]*(?:\\.[a-z0-9-]+)*\\.[a-z]{2,12})", Pattern.CASE_INSENSITIVE);
    private static final List<String> NOT_A_WEBSITE = List.of("facebook.", "instagram.", "linkedin.", "twitter.", "youtube.",
            "tiktok.", "pinterest.", "wa.me", "whatsapp.", "google.", "goo.gl", "bit.ly", "mailchi.mp", "list-manage.",
            "outlook.", "office.", "microsoft.", "apple.", "teams.", "zoom.", "calendly.", "w3.org", "schema.org", "x.com",
            "youtu.be", "t.co", "aka.ms", "avast.", "avg.", "norton.");
    private static final Pattern VAT_LABELLED = Pattern.compile(
            "(?<![\\p{L}])(?:btw|b\\.t\\.w\\.?|vat|tva|t\\.v\\.a\\.?|ust-?id\\p{L}*|mwst|iva|nip|kdv|αφμ|ondernemingsnummer|kbo)"
                    + "[^\\n\\d]{0,14}?((?:[A-Za-z]{2}[ .]?)?\\d[\\dA-Za-z .]{6,16}[\\dA-Za-z])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern VAT_BELGIAN = Pattern.compile("(?<![A-Za-z0-9])BE ?0\\d{3}[. ]?\\d{3}[. ]?\\d{3}(?![0-9])");
    private static final Pattern VAT_SHAPE = Pattern.compile("^[A-Z]{2}[0-9A-Z]{8,12}$");
    private static final Pattern PERSON = Pattern.compile("^[\\p{L}][\\p{L}'.\\-]*(?: [\\p{L}][\\p{L}'.\\-]*){1,3}$");
    private static final Pattern NAME_SPLIT = Pattern.compile("\\s+(?:\\||-|–|—|@|/|via)\\s+", Pattern.CASE_INSENSITIVE);
    private static final int SIGNATURE_LINES = 40;

    /**
     * What the sender's own text (never the quoted mail under it) gives away. fromName and fromEmail are the mail's
     * sender; ownDomains are ours, whose website is not a find.
     */
    public static Found found(String text, String fromName, String fromEmail, List<String> ownDomains) {
        List<String> phones = new ArrayList<>();
        List<String> websites = new ArrayList<>();
        String vat = null;
        if (text != null && !text.isBlank()) {
            String bounded = text.length() > SAMPLE_CHARS * 2 ? text.substring(text.length() - SAMPLE_CHARS * 2) : text;
            String[] lines = bounded.split("\\R");
            int from = Math.max(0, lines.length - SIGNATURE_LINES);
            Set<String> seenPhones = new LinkedHashSet<>();
            Set<String> seenSites = new LinkedHashSet<>();
            for (int index = from; index < lines.length; index++) {
                String line = lines[index].strip();
                if (line.isEmpty() || line.length() > 400) continue;
                collectPhones(line, phones, seenPhones);
                collectWebsites(line, websites, seenSites, ownDomains);
                if (vat == null) vat = vatIn(line, fromEmail);
            }
        }
        String person = null;
        String company = null;
        String name = fromName == null ? "" : fromName.replace("\"", "").strip();
        if (!name.isEmpty() && !name.contains("@")) {
            String[] parts = NAME_SPLIT.split(name, 2);
            String first = parts[0].strip();
            /* One word from a private address is someone's first name; from a company's domain it is the company. */
            boolean privateAddress = InboxDirectory.isPublicDomain(InboxDirectory.domainOf(fromEmail));
            if (PERSON.matcher(first).matches() || (privateAddress && first.matches("^[\\p{L}][\\p{L}'.\\-]+$"))) person = first;
            if (parts.length > 1 && !parts[1].isBlank()) company = parts[1].strip();
            else if (person == null && first.length() >= 3) company = first;
        }
        if (company == null) company = companyOf(fromEmail);
        return new Found(List.copyOf(phones), List.copyOf(websites), vat, person, company);
    }

    private static void collectPhones(String line, List<String> phones, Set<String> seen) {
        if (phones.size() >= 3) return;
        boolean labelled = PHONE_LABEL.matcher(line).find();
        boolean other = NOT_A_PHONE.matcher(line).find();
        Matcher matcher = PHONE.matcher(line);
        while (matcher.find() && phones.size() < 3) {
            String raw = matcher.group().strip();
            if (DATE.matcher(raw).find()) continue;
            String digits = raw.replaceAll("\\D", "");
            if (digits.length() < 9 || digits.length() > 15) continue;
            boolean international = raw.startsWith("+") || raw.startsWith("00");
            boolean local = raw.startsWith("0") || raw.startsWith("(0");
            if (!labelled && (other || !(international || (local && digits.length() <= 10 && line.length() <= 60)))) continue;
            if (!seen.add(international && raw.startsWith("00") ? digits.substring(2) : digits.replaceFirst("^0", ""))) continue;
            phones.add(raw.replaceAll("\\s+", " "));
        }
    }

    private static void collectWebsites(String line, List<String> websites, Set<String> seen, List<String> ownDomains) {
        if (websites.size() >= 2) return;
        Matcher matcher = WEBSITE.matcher(line);
        while (matcher.find() && websites.size() < 2) {
            String host = matcher.group(1).toLowerCase(Locale.ROOT);
            if (host.startsWith("www.")) host = host.substring(4);
            String probe = host;
            if (NOT_A_WEBSITE.stream().anyMatch(part -> probe.startsWith(part) || probe.contains("." + part) || probe.equals(part))) continue;
            if (ownDomains != null && ownDomains.stream().anyMatch(own -> probe.equals(own) || probe.endsWith("." + own))) continue;
            if (seen.add(host)) websites.add(host);
        }
    }

    private static String vatIn(String line, String fromEmail) {
        Matcher belgian = VAT_BELGIAN.matcher(line);
        if (belgian.find() && !line.toLowerCase(Locale.ROOT).contains("iban")) return belgian.group().replaceAll("[ .]", "");
        Matcher labelled = VAT_LABELLED.matcher(line);
        if (!labelled.find()) return null;
        String value = labelled.group(1).replaceAll("[ .]", "").toUpperCase(Locale.ROOT);
        long digits = value.chars().filter(Character::isDigit).count();
        if (digits < 8) return null;
        if (VAT_SHAPE.matcher(value).matches()) return value;
        if (value.matches("^\\d{9,10}$") && fromEmail != null && fromEmail.toLowerCase(Locale.ROOT).endsWith(".be")) {
            return "BE" + (value.length() == 9 ? "0" + value : value);
        }
        return null;
    }

    /** A company name guessed from a business address: info@bloemen-janssens.be gives "Bloemen Janssens". */
    static String companyOf(String email) {
        String domain = InboxDirectory.domainOf(email);
        if (domain == null || InboxDirectory.isPublicDomain(domain)) return null;
        String label = InboxDirectory.domainLabel(domain);
        if (label == null || label.length() < 3) return null;
        StringBuilder out = new StringBuilder();
        for (String word : label.split("[-_]+")) {
            if (word.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        return out.length() == 0 ? null : out.toString();
    }
}
