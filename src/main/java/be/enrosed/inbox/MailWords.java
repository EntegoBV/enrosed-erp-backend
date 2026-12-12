package be.enrosed.inbox;

import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Round 9 (be-build.md 6.3 C1, maps/be-threading.md 8.3): the words the cleaner (MailChain, MailSignature) knows, per
 * language. Pure tables and small tests on one line; no state. The three older prefix lists of the backend
 * (ThreadStore.REPLY_PREFIX, InboxChats.REPLY_MARK, InboxInsights.REPLY) stay where they are: they belong to other
 * code paths. Only new code uses these.
 *
 * Every test here runs on one line of at most MAX_LINE characters (longer lines are never matched): no pattern can
 * backtrack over a whole mail.
 */
public final class MailWords {
    private MailWords() {}

    /** Lines longer than this are never run through a pattern (they are text, never a header or a marker). */
    static final int MAX_LINE = 1_000;

    /* ------------------------------------------------------------------ subject marks */

    /** Reply marks in front of a subject, lower case ("Re:", "Antw:", "YNT:", "回复：" …). */
    static final Set<String> REPLY_MARKS = Set.copyOf(List.of("re", "aw", "antw", "antwoord", "sv", "r", "rif", "res", "odp", "ynt",
            "απ", "回复", "答复", "回覆", "ref", "réf", "vs", "svar"));
    /** Forward marks ("Fwd:", "TR:", "WG:", "Doorst.:", "İLT:", "转发：" …). */
    static final Set<String> FORWARD_MARKS = Set.copyOf(List.of("fw", "fwd", "wg", "tr", "doorst", "rv", "reenv", "i", "enc", "pd", "ilt",
            "i̇lt", "πρθ", "转发", "轉寄", "fs", "vb", "wd", "doorgestuurd", "trans", "inoltro"));

    /** One mark with its punctuation: "Re:", "RE :", "Re[2]:", "Doorst.:", "回复：". */
    private static final Pattern MARK = Pattern.compile("^\\s*([\\p{L}]{1,12})\\.?\\s*(?:\\[\\d{1,3}]|\\(\\d{1,3}\\))?\\s*[:：]\\s*");

    /** The kinds of subject marks: REPLY or FORWARD. */
    enum Mark { REPLY, FORWARD }

    /** The kind of a subject's first mark, or null when it starts without one. */
    static Mark firstMark(String subject) {
        if (subject == null) return null;
        Matcher matcher = MARK.matcher(subject.length() > MAX_LINE ? subject.substring(0, MAX_LINE) : subject);
        if (!matcher.find()) return null;
        return markOf(matcher.group(1));
    }

    private static Mark markOf(String word) {
        String mark = word.toLowerCase(Locale.ROOT);
        if (REPLY_MARKS.contains(mark)) return Mark.REPLY;
        if (FORWARD_MARKS.contains(mark) || FORWARD_MARKS.contains(word.toLowerCase(Locale.forLanguageTag("tr")))) return Mark.FORWARD;
        return null;
    }

    /** The subject without any reply or forward marks in front ("RE: Fwd: Offerte" is "Offerte"), stripped. */
    static String bare(String subject) {
        if (subject == null) return "";
        String rest = subject.length() > MAX_LINE ? subject.substring(0, MAX_LINE) : subject;
        for (int round = 0; round < 12; round++) {
            Matcher matcher = MARK.matcher(rest);
            if (!matcher.find() || markOf(matcher.group(1)) == null) break;
            rest = rest.substring(matcher.end());
        }
        return rest.strip();
    }

    /* ------------------------------------------------------------------ header blocks */

    /** What a label of a quoted header block names. */
    enum Role { FROM, SENT, TO, CC, SUBJECT, OTHER }

    /** Header labels per language (be-threading 8.3, plus the Nordic languages and Russian), lower case. */
    static final Map<String, Role> LABELS = labels();

    private static Map<String, Role> labels() {
        Map<String, Role> map = new LinkedHashMap<>();
        /* "gönderen": Turkish Outlook's From (version 4: "Gönderen: / Gönderildi: / Kime: / Konu:"). */
        for (String word : List.of("from", "van", "de", "von", "da", "kimden", "gönderen", "od", "από", "发件人", "寄件者", "från",
                "fra", "lähettäjä", "от")) map.put(word, Role.FROM);
        for (String word : List.of("sent", "date", "verzonden", "datum", "envoyé", "envoyé le", "gesendet", "gesendet am",
                "enviado", "enviado el", "enviada", "enviada em", "fecha", "data", "inviato", "gönderilen", "gönderildi",
                "tarih", "wysłano", "αποστολή", "στάλθηκε", "ημερομηνία", "发送时间", "日期", "时间", "時間", "寄件日期", "skickat",
                "sendt", "dato", "lähetetty", "päivämäärä", "отправлено", "дата")) map.put(word, Role.SENT);
        for (String word : List.of("to", "aan", "à", "a", "an", "para", "kime", "do", "προς", "收件人", "收件者", "till", "til",
                "vastaanottaja", "кому")) map.put(word, Role.TO);
        for (String word : List.of("cc", "bcc", "cci", "cco", "ccn", "bilgi", "dw", "udw", "κοιν.", "κοιν", "抄送", "副本",
                "kopia", "копия")) map.put(word, Role.CC);
        for (String word : List.of("subject", "onderwerp", "objet", "betreff", "asunto", "assunto", "oggetto", "konu", "temat",
                "θέμα", "主题", "主旨", "ämne", "emne", "aihe", "тема")) map.put(word, Role.SUBJECT);
        for (String word : List.of("reply-to", "antwoord aan", "importance", "priority", "attachments", "bijlagen", "urgentie",
                "prioriteit", "pièces jointes", "anlagen", "wichtigkeit", "datos adjuntos", "importancia", "anexos", "allegati",
                "priorità", "ekler", "önem", "załączniki", "συνημμένα", "附件", "bifogade filer", "vedhæftede filer"))
            map.put(word, Role.OTHER);
        return Map.copyOf(map);
    }

    /** "Label: value" (also "Label :", "Label：", a no-break space before the colon); the label at most four words. */
    private static final Pattern LABEL_LINE = Pattern.compile(
            "^[\\s\\u00a0\\u202f]*([\\p{L}][\\p{L}.\\-]*(?:[ \\u00a0][\\p{L}][\\p{L}.\\-]*){0,3})[\\s\\u00a0\\u202f]*[:：][\\s\\u00a0\\u202f]*(.*)$");

    /** A label line: its role and its value (stripped, possibly empty), or null when the line is not one. */
    record Label(Role role, String value) {}

    static Label label(String line) {
        if (line == null || line.length() > MAX_LINE) return null;
        Matcher matcher = LABEL_LINE.matcher(line);
        if (!matcher.matches()) return null;
        String word = lower(matcher.group(1).replace('\u00a0', ' ').strip());
        Role role = LABELS.get(word);
        if (role == null) return null;
        String value = matcher.group(2).replace('\u00a0', ' ').replace('\u202f', ' ').strip();
        return new Label(role, value);
    }

    /** A clock time ("14:32", "2:32 PM", "下午2:32", "14.32 Uhr" is not needed: every header writes a colon). */
    static final Pattern TIME = Pattern.compile("(?<![\\d])\\d{1,2}[:：]\\d{2}(?![\\d])");
    /** A year from this century or the last. */
    static final Pattern YEAR = Pattern.compile("(?<![\\d])(?:19|20)\\d{2}(?![\\d])");
    /** An address in a line (loose: what a header or an attribution holds). */
    static final Pattern EMAIL = Pattern.compile("[\\p{L}\\p{N}._%+'\\-]{1,64}@[\\p{L}\\p{N}\\-]{1,63}(?:\\.[\\p{L}\\p{N}\\-]{1,63})+");
    /** A date written with numbers ("07/12/2026", "07-12-2026", "2026-12-07", "7.12.2026"). */
    static final Pattern NUMERIC_DATE = Pattern.compile("(?<!\\d)\\d{1,4}[/.\\-]\\d{1,2}[/.\\-]\\d{2,4}(?!\\d)");

    /* ------------------------------------------------------------------ markers */

    /** Words of the "original message" separators ("-----Original Message-----", "原始邮件"), lower case. */
    static final List<String> ORIGINAL = List.of("original message", "oorspronkelijk bericht", "message d'origine",
            "message d\u2019origine", "ursprüngliche nachricht", "mensaje original", "mensagem original", "messaggio originale",
            "özgün ileti", "orijinal mesaj", "orijinal ileti", "wiadomość oryginalna", "αρχικό μήνυμα", "原始邮件", "原始郵件",
            "ursprungligt meddelande", "oprindelig meddelelse", "opprinnelig melding", "alkuperäinen viesti",
            "исходное сообщение");
    /** Words that say the mail below was passed on, lower case. */
    static final List<String> FORWARDED = List.of("forwarded message", "forwarded e-mail", "forwarded email",
            "begin forwarded message", "doorgestuurd bericht", "doorgestuurde e-mail", "begin doorgestuurd bericht",
            "message transféré", "message transfere", "début du message réexpédié", "début du message transféré",
            "weitergeleitete nachricht", "anfang der weitergeleiteten nachricht", "mensaje reenviado",
            "comienzo del mensaje reenviado", "mensagem encaminhada", "início da mensagem reencaminhada",
            "messaggio inoltrato", "inizio messaggio inoltrato", "iletilen ileti", "iletilen mesaj", "przekazana wiadomość",
            "wiadomość przekazana", "προωθημένο μήνυμα", "转发的邮件", "轉寄的郵件", "videresendt melding",
            "vidarebefordrat meddelande", "videresendt meddelelse", "välitetty viesti", "пересылаемое сообщение");

    /** A line of five or more dashes, underscores or equal signs, alone or around words. */
    private static final Pattern SEPARATOR = Pattern.compile("^[\\s\\u00a0]*([-_=—–]{5,})[\\s\\u00a0]*(.*?)[\\s\\u00a0]*([-_=—–]{0,})[\\s\\u00a0]*$");

    /** What a separator line says: nothing (only dashes), the original-message words, forward words, or other words. */
    enum Separator { BARE, ORIGINAL, FORWARD, WORDS }

    /** The kind of a separator line, or null when the line is not one. */
    static Separator separator(String line) {
        if (line == null || line.length() > 200) return null;
        Matcher matcher = SEPARATOR.matcher(line);
        if (!matcher.matches()) return null;
        String words = lower(matcher.group(2)).replace('\u00a0', ' ').strip();
        if (words.isEmpty()) return Separator.BARE;
        if (containsAny(words, FORWARDED)) return Separator.FORWARD;
        if (containsAny(words, ORIGINAL)) return Separator.ORIGINAL;
        return Separator.WORDS;
    }

    /** A line that only says the mail below was passed on ("Begin forwarded message:", "Doorgestuurd bericht:"). */
    static boolean forwardLine(String line) {
        if (line == null || line.length() > 120) return false;
        String text = lower(line).replace('\u00a0', ' ').strip();
        if (text.endsWith(":") || text.endsWith("：")) text = text.substring(0, text.length() - 1).strip();
        text = text.replaceAll("^[-_=—–\\s]+|[-_=—–\\s]+$", "");
        for (String words : FORWARDED) if (text.equals(words)) return true;
        return false;
    }

    /* ------------------------------------------------------------------ attribution lines */

    /** The verbs of an attribution line ("On … wrote:", "Op … schreef …:"), lower case. */
    static final List<String> WROTE = List.of("wrote", "writes", "schreef", "geschreven", "a écrit", "a ecrit", "schrieb",
            "geschrieben", "escribió", "escribio", "escreveu", "ha scritto", "yazdı", "napisał", "napisała", "napisał(a)",
            "έγραψε", "写道", "寫道", "skrev", "kirjoitti", "написал", "написала", "het volgende geschreven");

    static boolean hasWrote(String lower) {
        return containsAny(lower, WROTE);
    }

    /* ------------------------------------------------------------------ signatures */

    /** Closing words that end the own text ("Met vriendelijke groet,"); the name under them stays with the text. */
    static final List<String> CLOSINGS = List.of("met vriendelijke groet", "met vriendelijke groeten", "vriendelijke groet",
            "vriendelijke groeten", "met hartelijke groet", "hartelijke groeten", "hartelijke groet", "groeten", "groetjes",
            "groet", "mvg", "m.v.g.", "met dank", "alvast bedankt", "bedankt", "dank je", "dank u", "dank u wel",
            "kind regards", "best regards", "warm regards", "kindest regards", "regards", "best wishes", "best", "cheers",
            "thanks", "thank you", "many thanks", "thanks again", "sincerely", "yours sincerely", "yours faithfully",
            "all the best", "cordialement", "bien cordialement", "bien à vous", "bien a vous", "salutations",
            "meilleures salutations", "sincères salutations", "merci", "bonne journée", "mit freundlichen grüßen",
            "mit freundlichen grüssen", "freundliche grüße", "freundliche grüsse", "viele grüße", "viele grüsse",
            "liebe grüße", "beste grüße", "herzliche grüße", "gruß", "gruss", "mfg", "danke", "saygılarımla", "saygilarimla",
            "iyi çalışmalar", "iyi calismalar", "selamlar", "teşekkürler", "tesekkurler", "iyi günler", "saludos",
            "un saludo", "atentamente", "cordiales saludos", "saludos cordiales", "cumprimentos", "atenciosamente",
            "abraços", "cordiali saluti", "distinti saluti", "saluti", "un saluto", "pozdrawiam", "z poważaniem",
            "με εκτίμηση", "φιλικά", "ευχαριστώ", "此致", "谢谢", "謝謝", "祝好", "med vänlig hälsning", "vänliga hälsningar",
            "med venlig hilsen", "venlig hilsen", "med vennlig hilsen", "ystävällisin terveisin", "с уважением");

    /**
     * A line that is a closing, alone or with a name after it ("Groeten,", "Best, Sarah", "Mit freundlichen Grüßen").
     * What follows the closing words must be a name (capitalised words, at most three): "Bedankt voor de levering" and
     * "Thanks for the quote" are sentences, not closings.
     */
    static boolean closing(String line) {
        if (line == null) return false;
        /* İ (Turkish) lower-cases to two characters; as I it keeps the text and its lower case the same length. */
        String original = line.replace('\u00a0', ' ').replace('\u2019', '\'').replace('\u0130', 'I').strip();
        String text = original.toLowerCase(Locale.ROOT);
        if (text.isEmpty() || text.length() > 60 || original.length() != text.length()) return false;
        for (String words : CLOSINGS) {
            if (!text.startsWith(words)) continue;
            String rest = original.substring(words.length());
            if (rest.isEmpty()) return true;
            if (Character.isLetterOrDigit(rest.charAt(0))) continue;
            rest = rest.replaceAll("^[\\s,.!;:—–\\-，！。、]+", "").replaceAll("[\\s,.!;:，！。]+$", "");
            if (rest.isEmpty()) return true;
            String[] name = rest.split("\\s+");
            if (name.length > 3 || rest.matches(".*\\d.*")) continue;
            boolean capitalised = true;
            for (String part : name) capitalised &= Character.isUpperCase(part.codePointAt(0));
            if (capitalised) return true;
        }
        return false;
    }

    /** The product words of a device line ("Verstuurd vanaf mijn iPhone", "Get Outlook for iOS", "Outlook für iOS beziehen"). */
    private static final Pattern DEVICE_THING = Pattern.compile(
            "(?<![\\p{L}])(iphone|ipad|android|samsung|galaxy|blackberry|huawei|xiaomi|pixel|outlook|proton\\s?mail|yahoo\\s?mail"
                    + "|mail (?:for|voor|pour|für) windows|gmail|mobiel|mobile|smartphone|tablet)(?![\\p{L}])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /**
     * The verb a device line starts with ("Sent from my iPhone", "Verstuurd vanaf mijn iPhone", "Get Outlook for iOS",
     * "Von meinem iPhone gesendet", "Skickat från min iPhone"): a mail program writes it first, a person's sentence does not.
     */
    private static final Pattern DEVICE_LEAD = Pattern.compile(
            "^(?:sent|get|download|verstuurd|verzonden|envoy[ée]|obtenir|t[ée]l[ée]charger|gesendet|von meinem|von meiner"
                    + "|enviado|obtener|descargar|baixe|obter|inviato|scarica|ottieni|wysłane|wysłano|pobierz|στάλθηκε|λήψη"
                    + "|отправлено|skickat|sendt|获取|取得)(?![\\p{L}])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** The verb a device line ends with in the languages that put it last ("Outlook für iOS beziehen", "iPhone'umdan gönderildi"). */
    private static final Pattern DEVICE_TRAIL = Pattern.compile(
            "(?<![\\p{L}])(?:gesendet|beziehen|herunterladen|downloaden|g[öo]nderildi|edinin|indirin)[.!]?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** A link target a plain part writes after a link's text ("Outlook for iOS<https://aka.ms/o0ukef>"). */
    private static final Pattern LINK_TARGET = Pattern.compile("<(?:https?://|mailto:)[^>\\s]{0,300}>");
    /**
     * The only words that stand between a device line's verb and its product ("Sent from my iPhone", "Envoyé à partir de
     * Outlook", "Στάλθηκε από το iPhone"), lower case: "Sent the invoice from Gmail." is a sentence.
     */
    private static final Set<String> DEVICE_GLUE = Set.copyOf(List.of("from", "my", "with", "via", "the", "on", "for", "using",
            "a", "an", "vanaf", "vanuit", "mijn", "met", "de", "mon", "ma", "depuis", "à", "partir", "d'", "von", "meinem",
            "meiner", "mit", "der", "desde", "mi", "do", "meu", "minha", "da", "dal", "mio", "mia", "z", "mojego", "mojej",
            "από", "το", "του", "с", "från", "min", "mitt", "fra", "mine", "o", "aplikację", "aplikacji"));

    /**
     * A short line a mail program or phone writes under the text ("Sent from my iPhone", "Get Outlook for iOS", "Sent with
     * Proton Mail secure email."): it starts with the program's verb and names the product right after it (only "from
     * my" and its kin between them), or ends with the verb in the languages that put it last; never a question. "De
     * factuur heb ik verzonden via Gmail." and "Can I get your mobile number?" are the writer's sentences.
     */
    static boolean deviceLine(String line) {
        if (line == null) return false;
        String text = LINK_TARGET.matcher(line.length() > 400 ? "" : line).replaceAll("").replace(' ', ' ').strip();
        if (text.isEmpty() || text.length() > 90 || text.contains("?") || text.contains("？")) return false;
        String[] words = text.split("\\s+");
        if (words.length > 10) return false;
        if (text.startsWith("发自") || text.startsWith("發自")) return true;
        Matcher thing = DEVICE_THING.matcher(text);
        if (!thing.find()) return false;
        Matcher lead = DEVICE_LEAD.matcher(text);
        if (lead.find()) {
            String between = text.substring(lead.end(), Math.max(lead.end(), thing.start())).strip();
            if (between.isEmpty()) return true;
            for (String word : between.toLowerCase(Locale.ROOT).replace('’', '\'').split("\\s+")) {
                if (!DEVICE_GLUE.contains(word)) return false;
            }
            return true;
        }
        return words.length <= 6 && DEVICE_TRAIL.matcher(text).find();
    }

    /* Contact lines (InboxInsights.java's telephone, website and VAT patterns, which are private there). */
    private static final Pattern PHONE = Pattern.compile("(?<![\\w@/.])(?:\\+|00)?\\(?\\d[\\d ().\\-/]{6,20}\\d(?![\\w@])");
    private static final Pattern PHONE_LABEL = Pattern.compile(
            "(?<![\\p{L}])(?:tel|telefoon|telefon|t[ée]l[ée]phone|t[ée]l|phone|gsm|mob|mobile|mobiel|mobil|cell|handy|whatsapp"
                    + "|fax|t|m|p|f)\\s*[.:)]?\\s*(?:\\+|00|0|\\()",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern WEBSITE = Pattern.compile(
            "(?<![\\w@.])(?:https?://|www\\.)[a-z0-9][a-z0-9-]*(?:\\.[a-z0-9-]+)*\\.[a-z]{2,12}", Pattern.CASE_INSENSITIVE);
    private static final Pattern VAT = Pattern.compile(
            "(?<![\\p{L}])(?:btw|b\\.t\\.w\\.?|vat|tva|t\\.v\\.a\\.?|ust-?id\\p{L}*|mwst|iva|nip|kdv|αφμ|ondernemingsnummer|kbo"
                    + "|kvk|siret|rpr)[^\\n\\d]{0,14}?(?:[A-Za-z]{2}[ .]?)?\\d",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** A postal code with a place after it ("2800 Mechelen", "50667 Köln", "75008 Paris", "1012 AB Amsterdam"). */
    private static final Pattern POSTAL = Pattern.compile("(?<![\\d])\\d{4,5}(?: ?[A-Z]{2})?\\s+\\p{Lu}[\\p{L}'\\-]+");

    /** A line of a signature that says how to reach someone: a telephone, a site, an address, a VAT number, a postal code. */
    static boolean contactLine(String line) {
        if (line == null || line.length() > 160) return false;
        return PHONE_LABEL.matcher(line).find() || PHONE.matcher(line).find() || WEBSITE.matcher(line).find()
                || EMAIL.matcher(line).find() || VAT.matcher(line).find() || POSTAL.matcher(line).find();
    }

    /** A short line that can be a person's name ("Anna", "Katrin Schmidt", "Karin (boekhouding)"). */
    static boolean nameLine(String line) {
        if (line == null) return false;
        String text = line.strip();
        if (text.isEmpty() || text.length() > 40) return false;
        if (text.matches(".*[\\d@].*") || text.toLowerCase(Locale.ROOT).contains("www.") || text.contains("://")) return false;
        return text.split("\\s+").length <= 4;
    }

    /* ------------------------------------------------------------------ legal footers */

    /** Marker phrases of a legal footer, per language; a footer paragraph holds two of one language. Lower case. */
    static final Map<String, List<String>> FOOTER = Map.of(
            "nl", List.of("vertrouwelijk", "uitsluitend bestemd", "geadresseerde", "niet de geadresseerde", "verwijder",
                    "onbevoegd", "aansprakelijk", "denk aan het milieu", "virus", "bestemd voor"),
            "en", List.of("confidential", "intended recipient", "intended solely", "privileged", "addressee",
                    "if you are not the", "unauthorised", "unauthorized", "disclaimer", "consider the environment",
                    "think before you print", "virus", "liability", "notify the sender", "delete this"),
            "fr", List.of("confidentiel", "destinataire", "strictement", "interdite", "si vous n'êtes pas",
                    "si vous avez reçu", "pensez à l'environnement", "virus", "responsabilité"),
            "de", List.of("vertraulich", "empfänger", "nicht der richtige", "irrtümlich", "unbefugte", "bitte denken sie",
                    "umwelt", "virus", "haftung"),
            "tr", List.of("gizli", "alıcı", "alici", "yalnızca", "muhatab", "sorumluluk", "virüs", "çevreyi", "yetkisiz"),
            "es", List.of("confidencial", "destinatario", "exclusivamente", "si usted no es", "prohibida", "medio ambiente",
                    "virus"),
            "it", List.of("riservat", "destinatario", "esclusivamente", "se non siete", "se ha ricevuto", "vietat",
                    "ambiente", "virus"));

    /**
     * The most marker phrases of one language that a text holds, each place counted once: phrases that overlap
     * ("uitsluitend bestemd" and "bestemd voor" in "uitsluitend bestemd voor", "geadresseerde" inside "niet de
     * geadresseerde") are one mark.
     */
    static int footerMarks(String text) {
        if (text == null || text.isEmpty()) return 0;
        String lower = text.toLowerCase(Locale.ROOT);
        int best = 0;
        for (List<String> phrases : FOOTER.values()) {
            List<int[]> found = new java.util.ArrayList<>();
            for (String phrase : phrases) {
                int at = lower.indexOf(phrase);
                if (at >= 0) found.add(new int[] {at, at + phrase.length()});
            }
            found.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
            int count = 0;
            int end = -1;
            for (int[] place : found) {
                if (place[0] < end) {
                    end = Math.max(end, place[1]);
                    continue;
                }
                count++;
                end = place[1];
            }
            best = Math.max(best, count);
        }
        return best;
    }

    /* ------------------------------------------------------------------ own text pointing down */

    /** Own words that say the answers stand inside the quoted mail ("zie hieronder", "see below", "in het rood"). */
    static final List<String> POINTS_DOWN = List.of("zie hieronder", "zie onder", "zie beneden", "zie mijn antwoorden",
            "zie antwoorden", "antwoorden hieronder", "antwoorden in het", "in het rood", "in het blauw", "in het groen",
            "zie in het", "tussen je vragen", "tussen uw vragen", "see below", "see my answers", "see answers", "answers below",
            "my comments below", "comments below", "see inline", "answers inline", "in red", "in blue", "voir ci-dessous",
            "ci-dessous", "voir mes réponses", "en rouge", "en bleu", "siehe unten", "siehe meine antworten",
            "antworten unten", "in rot", "in blau", "aşağıda", "asagida", "kırmızı ile", "véase abajo", "ver abajo",
            "en rojo", "vedi sotto", "in rosso", "zobacz poniżej", "na czerwono", "δείτε παρακάτω", "见下", "見下");

    static boolean pointsDown(String text) {
        if (text == null || text.isEmpty()) return false;
        return containsAny(text.toLowerCase(Locale.ROOT), POINTS_DOWN);
    }

    /* ------------------------------------------------------------------ greetings (the row's words) */

    /** Words a greeting starts with ("Dag Emre,", "Hi Emre,", "Bonjour,", "Merhaba Emre Bey,"), lower case. */
    static final List<String> GREETINGS = List.of("dag", "hallo", "hoi", "hey", "hi", "hello", "dear", "beste", "geachte",
            "goedemorgen", "goedemiddag", "goedenavond", "goeiedag", "bonjour", "bonsoir", "cher", "chère", "chers", "madame",
            "monsieur", "salut", "guten tag", "guten morgen", "sehr geehrte", "sehr geehrter", "liebe", "lieber", "moin",
            "servus", "merhaba", "sayın", "sayin", "selam", "iyi günler", "hola", "buenos días", "buenas tardes", "estimado",
            "estimada", "olá", "ola", "bom dia", "boa tarde", "prezado", "prezada", "caro", "cara", "ciao", "buongiorno",
            "buonasera", "gentile", "dzień dobry", "szanowni", "szanowny", "szanowna", "witam", "καλημέρα", "καλησπέρα",
            "γεια", "αγαπητέ", "αγαπητή", "您好", "你好", "good morning", "good afternoon", "good evening", "greetings", "hej",
            "hei", "здравствуйте", "добрый день");

    /** Chinese greetings that stand after the name ("Emre，您好！"). */
    private static final Pattern HAN_GREETING_END = Pattern.compile("(?:您好|你好|大家好)[\\s,，!！]*$");

    /**
     * A first line that is only a greeting (be-contract.md 3.7: "Dag Emre," is not a preview): a greeting word with at most
     * five more words, or one name and a comma, or a name and a Chinese greeting ("Emre，您好！"). Nothing may follow its
     * comma and it holds no sentence mark: "Hi Emre, we nemen 8 dozen." and "Hallo, kan je me bellen?" carry the message.
     */
    static boolean greetingLine(String line) {
        if (line == null) return false;
        String text = line.strip();
        if (text.isEmpty() || text.length() > 60) return false;
        if (text.matches(".*[.?？。:：;].*")) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        String[] words = lower.split("\\s+");
        if (words.length > 6) return false;
        /* "Emre，您好！": a Chinese greeting stands after the name, at the end. */
        if (lower.length() <= 20 && HAN_GREETING_END.matcher(lower).find()) return true;
        int comma = firstComma(text);
        if (comma >= 0 && !text.substring(comma + 1).replaceAll("[\\s!！]", "").isEmpty()) return false;
        for (String greeting : GREETINGS) {
            if (lower.startsWith(greeting) && (lower.length() == greeting.length()
                    || !Character.isLetterOrDigit(lower.charAt(greeting.length())))) return true;
        }
        /* "Emre," or "Anna Peeters,": a name and a comma, nothing else; "Prima," "Ja," "Bedankt," are answers. A name is
           written with capitals, every word of it: "Zie hieronder," and "Kijk eens," open a sentence (review R6), and so
           do the words of OPENERS ("Overigens, de levering is morgen."). */
        if (words.length > 2 || !text.endsWith(",")) return false;
        for (String word : text.substring(0, text.length() - 1).strip().split("\\s+")) {
            if (word.isEmpty() || !Character.isUpperCase(word.codePointAt(0))) return false;
        }
        String head = words[0].replaceAll("[,!！]+$", "");
        return !ANSWER_WORDS.contains(head) && !OPENERS.contains(head) && !closing(text);
    }

    /**
     * Words that open a sentence and are no name, so "<Word>," in front of a message is not a greeting (review R6):
     * "Overigens, de levering is morgen." "Kijk, dit is de prijs." Lower case.
     */
    private static final Set<String> OPENERS = Set.copyOf(List.of("zie", "kijk", "hierbij", "bijgaand", "bijgevoegd",
            "overigens", "trouwens", "echter", "daarom", "dus", "maar", "ook", "nu", "toch", "inmiddels", "intussen",
            "ondertussen", "bovendien", "verder", "tenslotte", "eventueel", "misschien", "vandaag", "morgen", "gisteren",
            "alvast", "sowieso", "uiteindelijk", "gelukkig", "eigenlijk", "nogmaals", "daarnaast", "hieronder", "hierboven",
            "onderstaand", "see", "please", "attached", "however", "also", "so", "but", "well", "anyway", "actually",
            "unfortunately", "meanwhile", "today", "tomorrow", "yesterday", "besides", "otherwise", "finally", "below",
            "above", "voir", "voici", "voilà", "cependant", "donc", "mais", "aussi", "alors", "ensuite", "enfin",
            "aujourd'hui", "demain", "siehe", "anbei", "bitte", "aber", "doch", "leider", "übrigens", "außerdem", "heute",
            "ekte", "ancak", "fakat", "ama", "yani", "bugün", "yarın", "adjunto", "pero", "entonces", "hoy", "mañana",
            "allegato", "però", "quindi", "oggi", "domani"));

    /** Words an answer starts with, never a name ("Prima, dan nemen we er 12."), lower case. */
    private static final Set<String> ANSWER_WORDS = Set.copyOf(List.of("ja", "nee", "neen", "ok", "oké", "oke", "okay",
            "prima", "top", "super", "perfect", "goed", "bedankt", "dank", "merci", "thanks", "thank", "yes", "no", "sure",
            "great", "fine", "oui", "non", "parfait", "evet", "hayır", "tamam", "danke", "gut", "genau", "klar", "nein", "sí",
            "si", "vale", "perfetto", "grazie", "akkoord", "zeker", "inderdaad", "correct", "juist", "helaas", "sorry",
            "excuses", "graag", "natuurlijk", "uiteraard", "jawel", "allright", "alright", "noted"));

    /**
     * The greeting in front of a first line that goes on after it ("Hi Emre, we nemen 8 dozen." gives "Hi Emre,"): the
     * text up to and with its first comma when that part alone is a greeting line that starts with a greeting word;
     * null otherwise.
     */
    static String leadingGreeting(String line) {
        if (line == null) return null;
        String text = line.strip();
        int comma = firstComma(text);
        if (comma <= 0 || comma >= 40 || text.substring(comma + 1).isBlank()) return null;
        String head = text.substring(0, comma + 1);
        String lower = head.toLowerCase(Locale.ROOT);
        boolean word = false;
        for (String greeting : GREETINGS) {
            if (lower.startsWith(greeting) && (lower.length() == greeting.length()
                    || !Character.isLetterOrDigit(lower.charAt(greeting.length())))) word = true;
        }
        return word && greetingLine(head) ? head : null;
    }

    private static int firstComma(String text) {
        int ascii = text.indexOf(',');
        int wide = text.indexOf('，');
        if (ascii < 0) return wide;
        return wide < 0 ? ascii : Math.min(ascii, wide);
    }

    /* ------------------------------------------------------------------ the sender's name */

    /**
     * Whether a line is the sender's name as the From header gives it (review F1/R1): every word of the line is a word
     * of the display name, compared without case and accents ("Griet Van den Groot" or "Griet" for "Griet Van den
     * Groot", "Griet Van den Groot" for "Van den Groot, Griet"). A display name that is empty or an address names
     * nobody, and so does a line of only one-letter words.
     */
    static boolean namesSender(String line, String sender) {
        if (line == null || sender == null || sender.isBlank() || sender.contains("@")) return false;
        Set<String> name = Set.copyOf(List.of(fold(sender).split("[^\\p{L}\\p{N}]+")));
        boolean real = false;
        for (String word : fold(line).split("[^\\p{L}\\p{N}]+")) {
            if (word.isEmpty()) continue;
            if (!name.contains(word)) return false;
            if (word.length() >= 2) real = true;
        }
        return real;
    }

    /* ------------------------------------------------------------------ helpers */

    /**
     * Lower case for comparing with the tables (review F4): the Turkish İ as I first, because Locale.ROOT makes it two
     * characters ("i̇") and "-----Özgün İleti-----" or "İletilen ileti" would no longer hold the table's words.
     */
    static String lower(String text) {
        return text.replace('İ', 'I').toLowerCase(Locale.ROOT);
    }

    static boolean containsAny(String lower, List<String> phrases) {
        for (String phrase : phrases) if (lower.contains(phrase)) return true;
        return false;
    }

    /** Lower case, typographic apostrophes as plain ones, no-break spaces as spaces, stripped. */
    static String clean(String line) {
        return line.replace('\u00a0', ' ').replace('\u2019', '\'').strip().toLowerCase(Locale.ROOT);
    }

    /** Lower case without accents (for comparing names: "Lucía" is "lucia"). */
    static String fold(String text) {
        if (text == null) return "";
        String decomposed = Normalizer.normalize(text, Normalizer.Form.NFD);
        StringBuilder out = new StringBuilder(decomposed.length());
        for (int index = 0; index < decomposed.length(); index++) {
            char c = decomposed.charAt(index);
            if (Character.getType(c) != Character.NON_SPACING_MARK) out.append(c);
        }
        return out.toString().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").strip();
    }
}
