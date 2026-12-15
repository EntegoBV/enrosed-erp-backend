package be.enrosed.inbox;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeTraversor;
import org.jsoup.select.NodeVisitor;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Round 9 (be-build.md 6.2, maps/be-threading.md 8): one mail comes apart. Pure: no I/O, no CDI, never throws (a
 * failure answers the mail WHOLE), linear in the size of the mail. The throwaway driver of be-build 13.1 calls it.
 *
 * One detector for HTML and text. The HTML is read into lines (what the text of each block says, how deep it is
 * quoted, which node it starts at); the same boundary rules then run over those lines as over the lines of a plain
 * part. A boundary is where an earlier mail starts: a mail program's own container (gmail_quote, divRplyFwdMsg,
 * blockquote type=cite …), a header block (Van/Verzonden/Aan/Onderwerp in eleven languages), a separator ("-----Original
 * Message-----", a line of underscores before a header block), an attribution line ("Op … schreef …:") or a block of
 * ">" lines. Everything before the first boundary is the writer's own part; everything after it is the earlier mails,
 * one part per further boundary.
 *
 * Safety (be-build.md 6.5): a doubt gives more text, never less. Text after a quote at the writer's own level, or own
 * words that point down ("zie hieronder"), make the mail INTERLEAVED (nothing taken off); a split that would leave no
 * words, no file and no forward is WHOLE; automatic mail only splits at a program's container. Every line of the input
 * stays in one of the texts (checked after every split, D10: else WHOLE).
 */
public final class MailChain {
    private MailChain() {}

    /**
     * The version of these rules: a row split by an older one is split again by the clean pass (chain_v). 2 (round 9
     * fix, 2026-12-10): the earlier mails' parts count for "nothing lost" (EE-2), a mail of only files or a forward
     * loses its signature (EE-6), Portuguese "Enviada:" and more Outlook mobile device lines. 3 (the same day, after
     * the reviews of that fix): an unmarked signature under no words comes off only when it starts with the sender's
     * name (a note above it stays), Gmail's *bold* in a plain part is no word, the Turkish "-----Özgün İleti-----", and
     * the stored HTML keeps the line break before the rest inside a paragraph. 4 (2026-12-10, broken letters): the
     * clean pass repairs stored bodies that hold UTF-8 read as a single-byte charset (MailCharset) before it splits
     * them, and takes every row again, the ones kept whole included; Turkish Outlook's "Gönderen:" is a From label.
     * 5 (2026-12-10, the mails production kept whole "plain-only"): when the old texts come from the HTML, a plain line
     * that is only the plain part's rendering of the HTML's markup no longer keeps the mail whole (Rendered: a
     * picture's "[name]", "*" "_" "~" around words, an address, link or phone number the HTML holds in a link or with
     * other spacing, a line a wrap cut out of a longer one); the pass takes every row again, the kept-whole ones included.
     * 6 (2026-12-10, the six mails version 5 still kept whole "plain-only"): Rendered also takes out a link target that
     * is a phone number written without "tel:" ("<+32%2047%20123%2045%2067>", Outlook quoting Gmail) and callto:, sip:,
     * skype: targets; places a line with a phone number, e-mail or web address word by word and number by number (other
     * grouping, "+32 (0) 47" as "+32 47"); and knows Outlook's placeholders for a picture it did not send or blocked
     * ("[Afbeelding verwijderd door afzender.]"). The pass takes every row again. 7 (2026-12-11, the last mail version 6
     * kept whole "plain-only"): such a placeholder also counts after Gmail's picture word ("[image: Afbeelding verwijderd
     * door afzender.]", Outlook quoting a Gmail chain). The pass takes every row again. 8 (2026-12-15, "Eerder bericht ·
     * onbekend" in every Dutch chain): Gmail's Dutch attribution line has no colon ("Op ma 30 nov 2026 om 12:32 schreef
     * Anna Peeters <anna@x.example>"); it names the part again, so the part is found back among the stored mails and is
     * not drawn a second time. The pass takes every row again.
     */
    public static final int VERSION = 8;

    public enum Kind { REPLY, FORWARD }

    public enum State { NONE, SPLIT, INTERLEAVED, WHOLE }

    /** One earlier mail carried inside a mail, in the order it stands in it (index 0: the mail answered or forwarded). */
    public record Part(Kind kind, String fromName, String fromEmail, String sentText, Instant sentAt, String subject,
                       String text, boolean truncated) {}

    /**
     * One result fills every body column: body_html, body_text, quoted_text, has_quote, own_text, signature_text,
     * footer_text, own_rich, chain_state and the parts for chain_json. problem: null, or why the mail was answered
     * WHOLE after all (the "nothing lost" check failed, or the splitter met something it did not expect): the caller
     * logs it with the row's id. missed (version 4): for a "lost" problem, where the first line the check could not
     * place stood (own, rest, part or plain-only) and its shape (MailChain.shape: no letter or digit of the mail), for
     * the log; else null.
     */
    public record Result(State state, String html, String bodyText, String quotedText, boolean hasQuote, String ownText,
                         String signatureText, String footerText, boolean rich, List<Part> parts, String problem,
                         String missed) {
        public Result(State state, String html, String bodyText, String quotedText, boolean hasQuote, String ownText,
                      String signatureText, String footerText, boolean rich, List<Part> parts, String problem) {
            this(state, html, bodyText, quotedText, hasQuote, ownText, signatureText, footerText, rich, parts, problem, null);
        }
    }

    /** At most this many characters of one earlier mail go in its part (its whole text stays in quotedText). */
    static final int PART_CHARS = 8_000;
    static final int MAX_PARTS = 12;
    static final int CHAIN_CHARS = 60_000;
    static final int PREVIEW_CHARS = 200;
    /** An attribution line is at most this long (joined over up to three lines). */
    private static final int ATTRIBUTION_CHARS = 500;

    /* The containers in which mail programs put the earlier mail (be-threading 8.2 rule 1), also with the "x_" prefix
       Outlook on the web gives ids and classes inside a quoted mail. */
    private static final String QUOTE_BOXES = "blockquote[type=cite], [class*=gmail_quote], [class*=gmail_attr],"
            + " [id$=divRplyFwdMsg], [id$=appendonsend], [class*=yahoo_quoted], [class*=moz-cite-prefix],"
            + " [class*=moz-forward-container], [class*=protonmail_quote], [id$=mail-editor-reference-message-container],"
            + " [class*=ms-outlook-mobile-reference-message], [class*=zmail_extra], [id$=isReplyContent],"
            + " [id$=divNeteaseMailCard], hr[id$=zwchr], [class*=OutlookMessageHeader], [id$=OLK_SRC_BODY_SECTION],"
            + " [class*=AppleOriginalContents]";
    /* The blocks in which mail programs put the writer's signature (be-build.md D6 rule 1); ours is div.signature. */
    private static final String SIGNATURE_BOXES = "[class*=gmail_signature], [id^=Signature], [id$=ms-outlook-mobile-signature],"
            + " [id$=AppleMailSignature], [class*=moz-signature], [class*=protonmail_signature_block],"
            + " [class*=yahoo-signature], [class*=yahoo_signature], div.signature";
    private static final Set<String> BLOCKS = Set.copyOf(List.of("p", "div", "tr", "li", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote",
            "table", "hr", "pre", "section", "article", "header", "footer", "ul", "ol", "center", "dl", "dt", "dd", "figure",
            "figcaption", "address", "main", "caption"));
    /* Elements whose children cannot stand in a div (a wrapper there would be moved out of the table by a browser). */
    private static final Set<String> TABLE_LIKE = Set.copyOf(List.of("table", "tbody", "thead", "tfoot", "tr", "colgroup", "ul", "ol", "dl",
            "select"));
    private static final Set<String> INLINE = Set.copyOf(List.of("p", "span", "font", "b", "i", "u", "a", "em", "strong", "small", "big",
            "sub", "sup", "code", "s", "strike", "tt", "mark", "abbr", "cite", "q", "kbd", "del", "ins", "h1", "h2", "h3", "h4",
            "h5", "h6"));
    /* Words in front of the date of an attribution line ("On", "Op", "Le", "Am", "El", "Em", "Il giorno", "Στις"). */
    private static final Set<String> DATE_LEAD = Set.copyOf(List.of("on", "op", "le", "am", "el", "em", "il", "giorno", "στις", "w", "dniu",
            "den", "dne", "в"));
    /* Words between the date and the name, or around the verb, that are never part of a name ("Marc De Smet": the
       particles de, van, le stay possible in a name; a date always ends on a digit, a comma or one of these). */
    private static final Set<String> NOT_NAME = Set.copyOf(List.of("on", "op", "am", "el", "em", "il", "giorno", "alle", "ore",
            "at", "om", "um", "uhr", "à", "las", "às", "στις", "ο/η", "heeft", "het", "volgende", "schreef", "schrieb",
            "wrote", "writes", "pm", "gmt", "cet", "cest", "utc", "tarihinde", "şunu", "于", "於", "via"));
    /* What may stand after the date of an attribution and is no part of it (the clock's AM and PM are). */
    private static final Set<String> AFTER_DATE = Set.copyOf(List.of("at", "om", "um", "à", "a", "às", "alle", "ore", "o",
            "στις", "ο/η", "heeft", "het", "volgende", "schreef", "schrieb", "wrote", "writes", "de", "der", "den", "le",
            "tarihinde", "şunu", "via", "the"));
    private static final Pattern ZERO_WIDTH = Pattern.compile("[\\u200b\\u200c\\u200d\\u2060\\ufeff]");
    private static final Pattern RFC_DATE = Pattern.compile(
            "(?:(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun), )?\\d{1,2} (?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec) \\d{4} \\d{2}:\\d{2}(?::\\d{2})? [+-]\\d{4}");
    /* One line of a row's words: where an earlier mail starts inside Gmail's first words (be-contract.md 3.7). */
    private static final Pattern EARLIER_IN_LINE = Pattern.compile(
            "(?:(?<=\\s)|^)(?:(?:from|van|de|von|da|kimden|gönderen|od|από|发件人)\\s*[:：]\\s.{1,160}?\\s(?:sent|date|verzonden|datum|envoyé|gesendet|enviado|data|inviato|gönderilen|gönderildi|tarih|wysłano|αποστολή|στάλθηκε|发送时间)\\s*[:：]"
                    + "|(?:on|op|le|am|el|em|il)\\s.{4,160}?\\s(?:wrote|schreef|het volgende geschreven|a\\s+écrit|schrieb|escribió|escreveu|ha scritto)\\b"
                    + "|-{5,}|_{8,}|begin forwarded message)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /* ================================================================== entry points */

    /**
     * html: sanitised (MailHtml.sanitise without the quote mark), without any mark of ours; plain: the text part; either
     * may be null. automated: the mail was taken for automatic mail (text rules off). subject: the mail's own subject
     * (its first mark says whether an Outlook header block is a forward). hasFiles: the mail carries a real file.
     */
    public static Result split(String html, String plain, boolean automated, String subject, boolean hasFiles) {
        return split(html, plain, automated, subject, hasFiles, null);
    }

    /**
     * As split(html, plain, automated, subject, hasFiles); sender: the display name of the mail's From header (null when
     * not known). Only an unmarked signature block with no words above it needs it: in a mail of only files or a
     * forward it comes off when its first line names the sender (MailSignature.bare).
     */
    public static Result split(String html, String plain, boolean automated, String subject, boolean hasFiles,
                               String sender) {
        try {
            return new Splitter(html, plain, automated, subject, hasFiles, sender).run();
        } catch (RuntimeException | StackOverflowError failure) {
            return whole(html, plain, State.WHOLE, "error " + failure.getClass().getSimpleName());
        }
    }

    /**
     * A mail shown whole because its writer answered inside the earlier mail (CleanStore found a part that holds more
     * than the mail it was matched to): html unmarked, the whole text as own words, nothing folded.
     */
    public static Result interleaved(String html, String plain) {
        try {
            return whole(html, plain, State.INTERLEAVED, null);
        } catch (RuntimeException | StackOverflowError failure) {
            return new Result(State.INTERLEAVED, html, plain, null, false, plain == null ? "" : plain, null, null, false,
                    List.of(), "error " + failure.getClass().getSimpleName());
        }
    }

    /**
     * A stored body_html as the splitter wants it again (be-build.md 12.1): our wrappers (data-inbox-quote,
     * data-inbox-rest) unwrapped, the part, signature and footer marks dropped; pictures and everything else kept.
     */
    public static String unmarked(String html) {
        if (html == null || html.isBlank()) return html;
        if (!html.contains("data-inbox-")) return html;
        Document document = Jsoup.parseBodyFragment(html);
        document.outputSettings().prettyPrint(false);
        for (Element wrapper : document.select("[" + MailHtml.QUOTE_ATTRIBUTE + "], [" + MailHtml.REST_ATTRIBUTE + "]")) {
            boolean ours = wrapper.attributes().size() <= 2 && ("div".equals(wrapper.tagName()) || "span".equals(wrapper.tagName()));
            if (ours) wrapper.unwrap();
            else wrapper.removeAttr(MailHtml.QUOTE_ATTRIBUTE).removeAttr(MailHtml.REST_ATTRIBUTE);
        }
        for (String mark : List.of(MailHtml.PART_ATTRIBUTE, MailHtml.SIGNATURE_ATTRIBUTE, MailHtml.FOOTER_ATTRIBUTE)) {
            document.select("[" + mark + "]").removeAttr(mark);
        }
        return document.body().html();
    }

    /**
     * Whether text holds the start of what a stored round-7 body_html folds (its data-inbox-quote wrapper): then text
     * is a whole plain part, quote included (the clean pass, be-build.md 12.1).
     */
    static boolean holdsFolded(String html, String text) {
        if (html == null || text == null || text.isBlank() || !html.contains(MailHtml.QUOTE_ATTRIBUTE)) return false;
        try {
            Document document = Jsoup.parseBodyFragment(html);
            Element fold = document.selectFirst("[" + MailHtml.QUOTE_ATTRIBUTE + "]");
            if (fold == null) return false;
            String start = compact(fold.text());
            if (start.length() < 6) return false;
            if (start.length() > 60) start = start.substring(0, 60);
            return compact(text).contains(start);
        } catch (RuntimeException | StackOverflowError unreadable) {
            return false;
        }
    }

    /**
     * The row's words (be-contract.md 3.7): own text (or Gmail's first words) on one line, a lone greeting skipped
     * ("Dag Emre," is not a preview), cut where an earlier mail starts, at most 200 characters.
     */
    public static String preview(String text) {
        return preview(text, true);
    }

    /**
     * The row's words. cutEarlier: the text may still hold an earlier mail (Gmail's first words, a mail kept whole or
     * INTERLEAVED, a body stored before round 9), so it is cut where one starts; false for the own words of a mail the
     * cleaner split (SPLIT or NONE), where "Zoals ik op 12 december schreef, nemen we 8 dozen." or a line of dashes is
     * the writer's own.
     */
    public static String preview(String text, boolean cutEarlier) {
        return preview(text, cutEarlier, false);
    }

    /**
     * The row's words. keep (UX round, 2026-12-10, Emre: "het groeten gedeelte ook nog zeker tonen wanneer we versturen,
     * niet eraf halen"; be-contract.md 13.6): the mail is ours, so its greeting stays in front of its words, as its
     * closing already does; an incoming mail's greeting still goes.
     */
    public static String preview(String text, boolean cutEarlier, boolean keep) {
        if (text == null || text.isBlank()) return "";
        String value = ZERO_WIDTH.matcher(text.length() > 4_000 ? text.substring(0, 4_000) : text).replaceAll("")
                .replace('\u00a0', ' ').replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = value.split("\n", -1);
        int first = 0;
        while (first < lines.length && lines[first].isBlank()) first++;
        if (keep) {
            /* Our own mail: the greeting is part of what we wrote and stays. */
        } else if (first < lines.length && MailWords.greetingLine(lines[first])) {
            int next = first + 1;
            while (next < lines.length && lines[next].isBlank()) next++;
            if (next < lines.length) first = next;
        } else if (first < lines.length) {
            /* "Hi Emre, we nemen 8 dozen.": the greeting goes, the message stays. */
            String greeting = MailWords.leadingGreeting(lines[first]);
            if (greeting != null) lines[first] = lines[first].strip().substring(greeting.length()).strip();
        }
        /* Lines quoted with ">" (the writer answered between them: INTERLEAVED) and the attribution right above them are
           not the writer's words; the row shows the answers. When nothing else is left, everything is shown. */
        StringBuilder joined = new StringBuilder();
        StringBuilder all = new StringBuilder();
        for (int index = first; index < lines.length; index++) {
            String line = lines[index].strip();
            if (line.isEmpty()) continue;
            if (!all.isEmpty()) all.append(' ');
            all.append(line);
            if (line.startsWith(">")) continue;
            int next = index + 1;
            while (next < lines.length && lines[next].isBlank()) next++;
            if ((line.endsWith(":") || line.endsWith("：")) && next < lines.length && lines[next].strip().startsWith(">")) continue;
            if (!joined.isEmpty()) joined.append(' ');
            joined.append(line);
        }
        String one = (joined.isEmpty() ? all : joined).toString().replaceAll("\\s+", " ").strip();
        /* A text that may hold an earlier mail and opens with one has no words of its own for the row (round 9 fix,
           EE-6): a forward without a note kept whole, Gmail's first words of one. The row shows its files or its subject
           then. Never for the own words of a mail the cleaner split (SPLIT, NONE): "Van: Aalsmeer / Naar: Gent / Datum:
           dinsdag" or "Doorgestuurd bericht van onze klant: …" are the writer's (review F3/R4). */
        if (cutEarlier && opensWithEarlier(one)) return "";
        /* Gmail's first words run on into the earlier mail: cut where it starts, unless nothing would be left. */
        if (cutEarlier) {
            String head = one.length() > MailWords.MAX_LINE ? one.substring(0, MailWords.MAX_LINE) : one;
            Matcher earlier = EARLIER_IN_LINE.matcher(head);
            if (earlier.find() && earlier.start() > 0) one = one.substring(0, earlier.start()).strip();
        }
        /* A one-line text that starts with a greeting ("Dag Emre, Akkoord met 2,80."): the greeting goes too. */
        int comma = one.indexOf(',');
        if (!keep && lines.length - first <= 1 && comma > 0 && comma < 40 && comma + 1 < one.length()
                && MailWords.greetingLine(one.substring(0, comma + 1))) {
            one = one.substring(comma + 1).strip();
        }
        return clip(one, PREVIEW_CHARS);
    }

    /**
     * Whether own words are nothing but a signature block (review R5): a "-- " block, a device line ("Verstuurd vanaf
     * mijn iPhone"), or an unmarked block whose first line names the sender. D6 keeps such a block as the bubble's text
     * when nothing else would remain (an answer written in Gmail of only its signature); the row and the banner say the
     * files or the subject instead (be-contract.md 3.7: a mail without words). Only the rules that read text (the HTML's
     * marks are not kept with the words).
     */
    public static boolean onlySignature(String ownText, String sender) {
        if (ownText == null || ownText.isBlank()) return false;
        try {
            List<Line> lines = plainLines(ownText);
            MailSignature.Found found = MailSignature.find(lines, List.of(), true, sender);
            return found.any() && !hasWords(render(lines, found, false));
        } catch (RuntimeException | StackOverflowError unreadable) {
            return false;
        }
    }

    /** A rule of dashes, underscores or equal signs in front of a separator's words ("----------", "-----"). */
    private static final Pattern LEADING_RULE = Pattern.compile("^[-_=—–]{2,}\\s*");
    /** A header label with its colon, anywhere on a line ("Van:", "Verzonden :", "Envoyé le :"), lower case. */
    private static final Pattern LABEL_IN_LINE = Pattern.compile("(?<![\\p{L}\\p{N}])("
            + MailWords.LABELS.keySet().stream().sorted((a, b) -> Integer.compare(b.length(), a.length()))
                    .map(Pattern::quote).collect(java.util.stream.Collectors.joining("|"))
            + ")\\s*[:：]");

    /**
     * Whether a text that may hold an earlier mail (Gmail's first words, a mail kept whole, a stored row's words) opens
     * with one instead of words of its own (round 9 fix, EE-6; made strict after the review F3/R4), on one line:
     * - a separator: a rule, the words of a forwarded or original message, then a rule, a colon or nothing
     *   ("---------- Doorgestuurd bericht ---------", "-----Original Message-----", "-----Özgün İleti-----"), or those
     *   words without a rule but with a colon and a header label right after them ("Begin forwarded message: From: …");
     * - a header block: a From label first, a Sent or Date label later, and a To, Cc or Subject label after that
     *   ("Van: … Verzonden: … Aan: …", "From: … Date: … Subject: …", Apple's "Van: … Onderwerp: … Datum: … Aan: …").
     * Words a person types ("Doorgestuurd bericht van onze klant: …", "Van: Aalsmeer Naar: Gent Datum: dinsdag …",
     * "From: Aalsmeer To: Ghent Date: Tuesday …") are no earlier mail.
     */
    static boolean opensWithEarlier(String text) {
        if (text == null || text.isBlank()) return false;
        String head = ZERO_WIDTH.matcher(text.length() > 600 ? text.substring(0, 600) : text).replaceAll("")
                .replace('\u00a0', ' ').replaceAll("\\s+", " ").strip();
        String lower = MailWords.lower(head);
        Matcher rule = LEADING_RULE.matcher(lower);
        boolean ruled = rule.lookingAt();
        String words = ruled ? lower.substring(rule.end()) : lower;
        for (List<String> phrases : List.of(MailWords.FORWARDED, MailWords.ORIGINAL)) {
            for (String phrase : phrases) {
                if (!words.startsWith(phrase)) continue;
                String after = words.substring(phrase.length()).strip();
                boolean colon = after.startsWith(":") || after.startsWith("：");
                if (ruled && (after.isEmpty() || colon || LEADING_RULE.matcher(after).lookingAt())) return true;
                if (colon) {
                    Matcher label = LABEL_IN_LINE.matcher(after.substring(1).strip());
                    if (label.lookingAt()) {
                        MailWords.Role role = MailWords.LABELS.get(label.group(1));
                        if (role == MailWords.Role.FROM || role == MailWords.Role.SUBJECT) return true;
                    }
                }
            }
        }
        return headerAt(lower);
    }

    /** A header block from the very start of a lower-case line (opensWithEarlier). */
    private static boolean headerAt(String lower) {
        Matcher label = LABEL_IN_LINE.matcher(lower.length() > 400 ? lower.substring(0, 400) : lower);
        boolean first = true;
        boolean sent = false;
        while (label.find()) {
            MailWords.Role role = MailWords.LABELS.get(label.group(1));
            if (first) {
                if (label.start() != 0 || role != MailWords.Role.FROM) return false;
                first = false;
                continue;
            }
            if (role == MailWords.Role.SENT) sent = true;
            else if (sent && (role == MailWords.Role.TO || role == MailWords.Role.CC || role == MailWords.Role.SUBJECT)) {
                return true;
            }
        }
        return false;
    }

    /**
     * At most maxBytes bytes in UTF-8, cut between two whole characters (with an ellipsis where it was cut). For a
     * varchar column: a database in SQL_ASCII (every local one) counts bytes, not characters, and a value that does not
     * fit would stop the whole store of a conversation.
     */
    static String fit(String text, int maxBytes) {
        if (text == null) return null;
        int bytes = 0;
        for (int index = 0; index < text.length(); ) {
            int point = text.codePointAt(index);
            int size = point < 0x80 ? 1 : point < 0x800 ? 2 : point < 0x10000 ? 3 : 4;
            if (bytes + size > maxBytes) {
                int end = index;
                int room = bytes;
                /* Room for the ellipsis (three bytes): give back whole characters until it fits. */
                while (end > 0 && room + 3 > maxBytes) {
                    int before = text.codePointBefore(end);
                    end -= Character.charCount(before);
                    room -= before < 0x80 ? 1 : before < 0x800 ? 2 : before < 0x10000 ? 3 : 4;
                }
                return text.substring(0, end).stripTrailing() + "…";
            }
            bytes += size;
            index += Character.charCount(point);
        }
        return text;
    }

    /** At most max characters, cut between two whole characters, with an ellipsis where it was cut. */
    static String clip(String text, int max) {
        if (text.length() <= max) return text;
        int end = max - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end).stripTrailing() + "…";
    }

    /* ================================================================== the lines */

    /** One line of a mail's text, read from the HTML or from the plain part. */
    static final class Line {
        final int index;
        /** As shown: no quote marks in front, no-break spaces as spaces, no spaces at the end. */
        final String text;
        /** How deep it is quoted: quoting blockquotes around it, plus ">" marks in front of it. */
        final int depth;
        /** HTML: the first node with content on it (a text node or a picture); null for plain text. */
        final Node node;
        /** HTML: a picture stands on it. */
        final boolean media;

        Line(int index, String text, int depth, Node node, boolean media) {
            this.index = index;
            this.text = text;
            this.depth = depth;
            this.node = node;
            this.media = media;
        }

        boolean blank() {
            return text.isBlank() && !media;
        }

        @Override
        public String toString() {
            return index + "[" + depth + "] " + text;
        }
    }

    /** An element of the HTML that marks something (an earlier mail, a signature), with the lines inside it [start, end). */
    record Box(Element element, int start, int end, int order) {}

    /** The HTML read into lines. */
    static final class Html {
        final Document document;
        final List<Line> lines = new ArrayList<>();
        final List<Box> quotes = new ArrayList<>();
        final List<Box> signatures = new ArrayList<>();
        /** Every node's place in document order. */
        final Map<Node, Integer> order = new IdentityHashMap<>();
        /** The line an element's content starts on. */
        final Map<Node, Integer> lineOf = new IdentityHashMap<>();

        Html(Document document) {
            this.document = document;
        }

        boolean hasText() {
            for (Line line : lines) if (!line.text.isBlank()) return true;
            return false;
        }
    }

    /** Reads sanitised HTML into lines as MailHtml.textOf does (blocks and br end a line), keeping where each came from. */
    static Html read(String html) {
        Document document = Jsoup.parseBodyFragment(html);
        document.outputSettings().prettyPrint(false);
        Html model = new Html(document);
        Set<Element> quoteBoxes = identity(document.select(QUOTE_BOXES));
        Set<Element> signatureBoxes = identity(document.select(SIGNATURE_BOXES));
        Map<Element, Integer> opened = new IdentityHashMap<>();
        NodeTraversor.traverse(new NodeVisitor() {
            private final StringBuilder current = new StringBuilder();
            private Node first;
            private boolean media;
            private int depth = -1;
            private int quoteDepth;
            private int preDepth;
            private int position;

            @Override
            public void head(Node node, int level) {
                model.order.put(node, position++);
                if (node instanceof TextNode text) {
                    if (preDepth > 0) {
                        String[] pieces = text.getWholeText().split("\n", -1);
                        for (int index = 0; index < pieces.length; index++) {
                            if (index > 0) emit();
                            append(pieces[index], text);
                        }
                    } else {
                        String value = text.text();
                        if (current.isEmpty() && value.isBlank()) {
                            /* Whitespace between blocks is no line; a no-break space alone is a blank line on purpose
                               (Outlook's <p>&nbsp;</p>): it keeps the line, which comes out blank. */
                            if (text.getWholeText().indexOf('\u00a0') >= 0) current.append('\u00a0');
                            return;
                        }
                        append(value, text);
                    }
                    return;
                }
                if (!(node instanceof Element element)) return;
                String tag = element.tagName();
                if (BLOCKS.contains(tag) && !current.isEmpty()) emit();
                if ("br".equals(tag)) emit();
                if (spaced(element)) gap();
                if ("li".equals(tag)) bullet = bulletOf(element);
                if ("img".equals(tag)) {
                    media = true;
                    if (first == null) first = element;
                    if (depth < 0) depth = quoteDepth;
                }
                model.lineOf.put(element, model.lines.size());
                if (quoting(element)) quoteDepth++;
                if ("pre".equals(tag)) preDepth++;
                if (quoteBoxes.contains(element) || signatureBoxes.contains(element)) opened.put(element, model.lines.size());
            }

            @Override
            public void tail(Node node, int level) {
                if (!(node instanceof Element element)) return;
                String tag = element.tagName();
                if (("td".equals(tag) || "th".equals(tag)) && !current.isEmpty() && current.charAt(current.length() - 1) != ' ') {
                    current.append(' ');
                }
                if (BLOCKS.contains(tag) && !current.isEmpty()) emit();
                if ("li".equals(tag)) bullet = null;
                if (spaced(element)) gapAfter = true;
                if (quoting(element)) quoteDepth--;
                if ("pre".equals(tag)) preDepth--;
                Integer start = opened.remove(element);
                if (start != null) {
                    int end = model.lines.size() + (current.isEmpty() ? 0 : 1);
                    Box box = new Box(element, start, end, model.order.get(element));
                    if (quoteBoxes.contains(element)) model.quotes.add(box);
                    else model.signatures.add(box);
                }
                if (element == document.body() && !current.isEmpty()) emit();
            }

            /** The mark of the list item whose first line is still to come ("• ", "2. "), as a mail program draws it. */
            private String bullet;

            private void append(String value, Node from) {
                if (value.isEmpty()) return;
                if (first == null && !ZERO_WIDTH.matcher(value).replaceAll("").isBlank()) {
                    first = from;
                    depth = quoteDepth;
                    if (bullet != null && current.toString().isBlank()) {
                        current.setLength(0);
                        current.append(bullet);
                        value = value.stripLeading();
                    }
                    bullet = null;
                }
                current.append(value);
            }

            /** A paragraph (<p>) stands apart from the lines around it, as a mail program draws it. */
            private boolean gapAfter;

            private void gap() {
                gapAfter = false;
                if (!model.lines.isEmpty() && !model.lines.get(model.lines.size() - 1).text.isBlank()) {
                    model.lines.add(new Line(model.lines.size(), "", quoteDepth, null, false));
                }
            }

            private void emit() {
                if (gapAfter && !ZERO_WIDTH.matcher(current.toString()).replaceAll("").replace('\u00a0', ' ').isBlank()) gap();
                String raw = ZERO_WIDTH.matcher(current.toString()).replaceAll("").replace('\u00a0', ' ').replace('\u202f', ' ');
                String text = preDepth > 0 ? raw.stripTrailing() : raw.strip();
                int marks = 0;
                if (text.startsWith(">")) {
                    int[] taken = quoteMarks(text);
                    marks = taken[0];
                    text = text.substring(taken[1]);
                }
                int lineDepth = (depth < 0 ? quoteDepth : depth) + marks;
                model.lines.add(new Line(model.lines.size(), text, lineDepth, first, media));
                current.setLength(0);
                first = null;
                media = false;
                depth = -1;
            }
        }, document.body());
        model.quotes.sort((a, b) -> Integer.compare(a.order(), b.order()));
        model.signatures.sort((a, b) -> Integer.compare(a.order(), b.order()));
        return model;
    }

    /** "• " for an item of a list, its number for an item of a numbered list ("3. ", from the list's start). */
    static String bulletOf(Element item) {
        Element list = item.parent();
        if (list == null || !"ol".equals(list.tagName())) return "• ";
        int number = 1;
        String start = list.attr("start").strip();
        if (start.matches("\\d{1,4}")) number = Integer.parseInt(start);
        for (Element sibling : list.children()) {
            if (sibling == item) break;
            if ("li".equals(sibling.tagName())) number++;
        }
        return number + ". ";
    }

    /**
     * A paragraph with the space a browser puts around it: a p, except Outlook's (class Mso…, whose style sets no
     * margin; Outlook writes an empty paragraph for a blank line), one in a list item, and one whose style takes the
     * margin away.
     */
    static boolean spaced(Element element) {
        if (!"p".equals(element.tagName())) return false;
        if (element.parent() != null && "li".equals(element.parent().tagName())) return false;
        if (element.className().startsWith("Mso") || element.className().contains(" Mso")) return false;
        String style = element.attr("style").toLowerCase(Locale.ROOT).replace(" ", "");
        return !(style.contains("margin:0") || style.contains("margin-top:0") && style.contains("margin-bottom:0"));
    }

    /** A blockquote that quotes (type cite, a quote class, a left border or no style at all), not one that indents. */
    static boolean quoting(Element element) {
        if (!"blockquote".equals(element.tagName())) return false;
        if ("cite".equalsIgnoreCase(element.attr("type")) || element.hasAttr("cite")) return true;
        if (element.className().toLowerCase(Locale.ROOT).contains("quote")) return true;
        String style = element.attr("style").toLowerCase(Locale.ROOT).replace(" ", "");
        if (style.isEmpty()) return true;
        return style.contains("border-left:") && !style.contains("border-left:none") && !style.contains("border-left:0");
    }

    /** The lines of a plain part, with the ">" marks in front taken off and counted as depth. */
    static List<Line> plainLines(String plain) {
        String text = ZERO_WIDTH.matcher(plain).replaceAll("").replace("\r\n", "\n").replace('\r', '\n');
        String[] raw = text.split("\n", -1);
        List<Line> lines = new ArrayList<>(raw.length);
        for (String line : raw) {
            String value = line.replace('\u00a0', ' ').replace('\u202f', ' ').stripTrailing();
            int[] taken = quoteMarks(value);
            lines.add(new Line(lines.size(), taken[0] == 0 ? value : value.substring(taken[1]), taken[0], null, false));
        }
        return lines;
    }

    /** {marks, length}: how many ">" a line starts with (up to three spaces in front, one space after each) and where its text starts. */
    static int[] quoteMarks(String line) {
        int at = 0;
        while (at < line.length() && at < 3 && line.charAt(at) == ' ') at++;
        int marks = 0;
        int cut = 0;
        while (at < line.length() && line.charAt(at) == '>') {
            marks++;
            at++;
            cut = at;
            if (at < line.length() && line.charAt(at) == ' ') {
                at++;
                cut = at;
            }
        }
        return new int[] {marks, marks == 0 ? 0 : cut};
    }

    private static Set<Element> identity(List<Element> elements) {
        Set<Element> set = Collections.newSetFromMap(new IdentityHashMap<>());
        set.addAll(elements);
        return set;
    }

    /* ================================================================== boundaries */

    enum Signal { BOX, HEADER, SEPARATOR, ATTRIBUTION, QUOTE }

    /** Something on the lines that says an earlier mail starts here: lines [start, end] are its own (a BOX or QUOTE has none). */
    static final class Mark {
        final Signal signal;
        final int start;
        final int end;
        Box box;
        boolean forward;
        String fromName;
        String fromEmail;
        String sentText;
        Instant sentAt;
        String subject;

        Mark(Signal signal, int start, int end) {
            this.signal = signal;
            this.start = start;
            this.end = end;
        }

        boolean text() {
            return signal == Signal.HEADER || signal == Signal.SEPARATOR || signal == Signal.ATTRIBUTION;
        }
    }

    /** Every boundary signal on the lines, by start. Automatic mail: the programs' containers only. */
    static List<Mark> marks(List<Line> lines, List<Box> boxes, boolean automated) {
        List<Mark> marks = new ArrayList<>();
        boolean[] inBox = new boolean[lines.size() + 1];
        boolean[] attributed = new boolean[lines.size() + 1];
        if (boxes != null) {
            for (Box box : boxes) {
                Mark mark = new Mark(Signal.BOX, box.start(), box.start() - 1);
                mark.box = box;
                String type = box.element().className().toLowerCase(Locale.ROOT);
                mark.forward = type.contains("moz-forward-container");
                marks.add(mark);
                for (int index = Math.max(0, box.start()); index < Math.min(box.end(), lines.size()); index++) inBox[index] = true;
                Mark said = boxAttribution(lines, box, type);
                if (said != null) {
                    marks.add(said);
                    for (int index = said.start; index <= said.end; index++) attributed[index] = true;
                }
            }
        }
        if (automated) {
            marks.sort((a, b) -> Integer.compare(a.start, b.start));
            return marks;
        }
        int skipUntil = -1;
        int previousDepth = 0;
        int previousSeparator = -10;
        int deepest = 0;
        for (int index = 0; index < lines.size(); index++) {
            Line line = lines.get(index);
            if (line.blank()) continue;
            int depthBefore = previousDepth;
            previousDepth = line.depth;
            if (line.depth > depthBefore && line.depth > 0) {
                marks.add(new Mark(Signal.QUOTE, index, index - 1));
            }
            deepest = Math.max(deepest, line.depth);
            if (index <= skipUntil || attributed[index] || line.text.length() > MailWords.MAX_LINE) continue;
            MailWords.Separator separator = MailWords.separator(line.text);
            boolean forwardLine = separator == null && MailWords.forwardLine(line.text);
            if (separator == MailWords.Separator.ORIGINAL || separator == MailWords.Separator.FORWARD || forwardLine) {
                Mark mark = new Mark(Signal.SEPARATOR, index, index);
                mark.forward = separator == MailWords.Separator.FORWARD || forwardLine;
                marks.add(mark);
                previousSeparator = index;
                continue;
            }
            if (separator == MailWords.Separator.BARE) {
                int next = nextText(lines, index + 1, 3);
                if (next >= 0 && (header(lines, next, true) != null || attribution(lines, next) != null)) {
                    marks.add(new Mark(Signal.SEPARATOR, index, index));
                    previousSeparator = index;
                }
                continue;
            }
            boolean introduced = inBox[index] || previousTextIs(lines, index, previousSeparator);
            Mark header = header(lines, index, introduced);
            if (header != null) {
                marks.add(header);
                skipUntil = header.end;
                continue;
            }
            Mark attribution = attribution(lines, index);
            if (attribution != null) {
                marks.add(attribution);
                skipUntil = attribution.end;
            }
        }
        marks.sort((a, b) -> a.start != b.start ? Integer.compare(a.start, b.start) : Integer.compare(a.signal.ordinal(), b.signal.ordinal()));
        return marks;
    }

    /**
     * The attribution a mail program puts in a box of its own above the quote (Gmail's gmail_attr, Thunderbird's
     * moz-cite-prefix): one to three lines that end in a colon, whatever words they use ("Enrosed wrote:"), or that say
     * who wrote when without one (saysWho). Null when
     * the box is another kind or says something else (a Gmail forward's box holds a separator and a header block).
     */
    private static Mark boxAttribution(List<Line> lines, Box box, String type) {
        if (!type.contains("gmail_attr") && !type.contains("moz-cite-prefix")) return null;
        int first = -1;
        int last = -1;
        int count = 0;
        StringBuilder joined = new StringBuilder();
        for (int index = Math.max(0, box.start()); index < Math.min(box.end(), lines.size()); index++) {
            Line line = lines.get(index);
            if (line.blank()) continue;
            if (++count > 3 || line.text.length() > ATTRIBUTION_CHARS) return null;
            if (first < 0) first = index;
            last = index;
            if (!joined.isEmpty()) joined.append(' ');
            joined.append(line.text.strip());
        }
        String text = joined.toString();
        if (first < 0 || text.length() > ATTRIBUTION_CHARS || !(colon(text) || saysWho(text))) return null;
        Mark mark = new Mark(Signal.ATTRIBUTION, first, last);
        attributionParts(mark, text);
        return mark;
    }

    private static boolean colon(String text) {
        return text.endsWith(":") || text.endsWith("：");
    }

    /** The sender's address in brackets at the very end; Outlook writes its link target behind it once more. */
    private static final Pattern ADDRESS_LAST = Pattern.compile("<\\s*(?:mailto:)?[^\\s<>@]+@[^\\s<>]+(?:\\s*<mailto:[^\\s<>]+>)?\\s*>$");

    /**
     * A whole attribution line without a colon, as Gmail writes it in Dutch: "Op ma 30 nov 2026 om 12:32 schreef Anna
     * Peeters <anna@x.example>". A verb, a day with its clock time and the address as the last thing on it: no sentence of
     * the writer's.
     */
    private static boolean saysWho(String text) {
        return ADDRESS_LAST.matcher(text).find() && MailWords.hasWrote(text.toLowerCase(Locale.ROOT))
                && MailWords.TIME.matcher(text).find() && (MailWords.YEAR.matcher(text).find() || MailWords.NUMERIC_DATE.matcher(text).find());
    }

    /** The first line with text from index on, looking at most max lines with text ahead; -1 when none. */
    private static int nextText(List<Line> lines, int from, int max) {
        int seen = 0;
        for (int index = from; index < lines.size() && seen < max; index++) {
            if (lines.get(index).blank()) continue;
            return index;
        }
        return -1;
    }

    /** Whether the line with text right before index is the separator at separatorIndex. */
    private static boolean previousTextIs(List<Line> lines, int index, int separatorIndex) {
        for (int at = index - 1; at >= 0 && at >= separatorIndex; at--) {
            if (lines.get(at).blank()) continue;
            return at == separatorIndex;
        }
        return false;
    }

    /**
     * A header block starting at index (be-threading 8.2 rule 2): at least three "Label: value" lines of the label
     * table in a row (one blank line between them allowed), From among the first three (anywhere when introduced by a
     * separator or a program's container), a value for From, and a Sent/Date line with a clock time, or a Subject when
     * From holds an address or the block was introduced. "From: Brussels / To: Xiamen" is no header block.
     */
    static Mark header(List<Line> lines, int index, boolean introduced) {
        Line first = lines.get(index);
        if (MailWords.label(first.text) == null) return null;
        List<MailWords.Label> found = new ArrayList<>();
        int end = index;
        int blanks = 0;
        for (int at = index; at < lines.size() && found.size() < 12; at++) {
            Line line = lines.get(at);
            if (line.depth != first.depth) break;
            if (line.blank()) {
                if (++blanks > 1) break;
                continue;
            }
            MailWords.Label label = MailWords.label(line.text);
            if (label == null) break;
            blanks = 0;
            found.add(label);
            end = at;
        }
        if (found.size() < 3) return null;
        int fromAt = -1;
        String sent = null;
        String subject = null;
        for (int at = 0; at < found.size(); at++) {
            MailWords.Label label = found.get(at);
            if (label.role() == MailWords.Role.FROM && fromAt < 0 && !label.value().isEmpty()) fromAt = at;
            if (label.role() == MailWords.Role.SENT && sent == null && !label.value().isEmpty()) sent = label.value();
            if (label.role() == MailWords.Role.SUBJECT && subject == null) subject = label.value();
        }
        if (fromAt < 0 || (fromAt > 2 && !introduced)) return null;
        String from = found.get(fromAt).value();
        boolean timed = sent != null && MailWords.TIME.matcher(sent).find();
        boolean subjectful = subject != null && !subject.isEmpty();
        if (!timed && !(subjectful && (from.contains("@") || introduced))) return null;
        Mark mark = new Mark(Signal.HEADER, index, end);
        String[] person = person(from);
        mark.fromName = person[0];
        mark.fromEmail = person[1];
        mark.sentText = sent;
        mark.sentAt = sentAt(sent);
        mark.subject = subject == null || subject.isEmpty() ? null : subject;
        return mark;
    }

    /**
     * An attribution line at index (be-threading 8.2 rule 4), wrapped over up to three lines: it ends in a colon (or says
     * who wrote when without one, saysWho) and has
     * a known verb ("wrote", "schreef", "a écrit", …) with an address or a date; or it sits right above a quote and
     * holds an address. A wrapped one starts with a line that holds a date or an address, so own words above it are
     * never taken in.
     */
    static Mark attribution(List<Line> lines, int index) {
        Line first = lines.get(index);
        if (first.text.length() > ATTRIBUTION_CHARS) return null;
        StringBuilder joined = new StringBuilder(first.text.strip());
        int end = index;
        boolean firstDated = MailWords.YEAR.matcher(first.text).find() || MailWords.TIME.matcher(first.text).find()
                || MailWords.NUMERIC_DATE.matcher(first.text).find() || first.text.contains("@") || first.text.contains("<");
        for (int extra = 0; extra < 3; extra++) {
            String text = joined.toString();
            if (colon(text) || saysWho(text)) break;
            if (extra == 2 || !firstDated) return null;
            int next = end + 1;
            if (next >= lines.size()) return null;
            Line line = lines.get(next);
            if (line.blank() || line.depth != first.depth || line.text.length() > ATTRIBUTION_CHARS) return null;
            joined.append(' ').append(line.text.strip());
            end = next;
            if (joined.length() > ATTRIBUTION_CHARS) return null;
        }
        String text = joined.toString();
        if (!(colon(text) || saysWho(text))) return null;
        String lower = text.toLowerCase(Locale.ROOT);
        boolean verb = MailWords.hasWrote(lower);
        Matcher email = MailWords.EMAIL.matcher(text);
        boolean address = email.find();
        boolean dated = MailWords.YEAR.matcher(text).find() || MailWords.TIME.matcher(text).find()
                || MailWords.NUMERIC_DATE.matcher(text).find();
        int below = nextText(lines, end + 1, 1);
        boolean quoteBelow = below >= 0 && lines.get(below).depth > first.depth;
        /* A verb alone is not enough: "Op 12 december schreef ik je over de prijs:" is the writer's own sentence. Right
           above a quote, a name and the verb with nothing after it is ("Enrosed Verkoop schreef:", "Jan wrote:"). */
        boolean named = quoteBelow && end == index && nameThenVerb(text);
        if (!((verb && (address || dated)) || (quoteBelow && address && end - index <= 1) || named)) return null;
        Mark mark = new Mark(Signal.ATTRIBUTION, index, end);
        attributionParts(mark, text);
        return mark;
    }

    /**
     * "Enrosed Verkoop schreef:", "Jan wrote:", "Anna a écrit :", "Enrosed 写道：": one to five name words and then a verb
     * of the table at the very end (Thunderbird's and some web mails' attribution without date or address).
     */
    static boolean nameThenVerb(String text) {
        String line = text.replaceAll("[\\s:：]+$", "").strip();
        if (line.isEmpty() || line.length() > 120) return false;
        String lower = line.toLowerCase(Locale.ROOT);
        for (String verb : MailWords.WROTE) {
            if (!lower.endsWith(verb)) continue;
            String before = line.substring(0, line.length() - verb.length());
            if (!before.isEmpty() && Character.isLetterOrDigit(before.charAt(before.length() - 1))
                    && Character.UnicodeScript.of(verb.codePointAt(0)) != Character.UnicodeScript.HAN) continue;
            before = before.strip();
            if ("het volgende geschreven".equals(verb) && before.toLowerCase(Locale.ROOT).endsWith(" heeft")) {
                before = before.substring(0, before.length() - " heeft".length()).strip();
            }
            if (before.isEmpty()) continue;
            String[] tokens = before.split("\\s+");
            if (tokens.length <= 5 && allName(tokens) && capitalised(tokens)) return true;
        }
        return false;
    }

    /** Name particles that are written in lower case inside a name ("Jan van den Berg", "Hélène de la Tour"). */
    private static final Set<String> PARTICLES = Set.copyOf(List.of("van", "de", "der", "den", "het", "ter", "ten", "te", "la",
            "le", "du", "des", "da", "di", "dos", "das", "del", "von", "zu", "y", "e", "bin", "al", "el"));

    /** Every word starts with a capital (or a letter without case, as in Chinese), apart from name particles. */
    private static boolean capitalised(String[] tokens) {
        for (String token : tokens) {
            String bare = token.replaceAll("^[\"'(<\\[]+", "");
            if (bare.isEmpty()) return false;
            if (Character.isLowerCase(bare.codePointAt(0)) && !PARTICLES.contains(bare.toLowerCase(Locale.ROOT))) return false;
        }
        return true;
    }

    /** Who wrote it and when, as an attribution line says it. Display only: the name may stay empty. */
    private static void attributionParts(Mark mark, String text) {
        String line = text.replaceAll("[:：]\\s*$", "").strip();
        String lower = line.toLowerCase(Locale.ROOT);
        Matcher email = MailWords.EMAIL.matcher(line);
        int nameStart = -1;
        int nameEnd = -1;
        if (email.find()) {
            mark.fromEmail = email.group().toLowerCase(Locale.ROOT);
            String before = line.substring(0, email.start()).replaceAll("[\\s<(\\[\"]*(?:mailto:)?[\\s<(\\[\"]*$", "");
            String[] tokens = before.split("\\s+");
            int take = 0;
            for (int at = tokens.length - 1; at >= 0 && take < 5; at--) {
                String token = tokens[at];
                if (!nameToken(token)) break;
                take++;
                if (token.endsWith(",")) break;
            }
            if (take > 0) {
                String name = String.join(" ", java.util.Arrays.copyOfRange(tokens, tokens.length - take, tokens.length));
                mark.fromName = trimName(name);
                nameStart = before.lastIndexOf(name);
            } else {
                nameStart = email.start();
            }
            nameEnd = email.end();
        } else {
            int verbAt = -1;
            int verbLength = 0;
            for (String verb : MailWords.WROTE) {
                int at = lower.indexOf(verb);
                if (at >= 0 && (verbAt < 0 || at < verbAt)) {
                    verbAt = at;
                    verbLength = verb.length();
                }
            }
            if (verbAt >= 0) {
                String after = trimName(line.substring(verbAt + verbLength));
                if (after == null) after = "";
                String[] afterTokens = after.isEmpty() ? new String[0] : after.split("\\s+");
                if (afterTokens.length > 0 && afterTokens.length <= 5 && allName(afterTokens)) {
                    mark.fromName = after;
                    nameStart = verbAt;
                } else {
                    String before = line.substring(0, verbAt).strip();
                    /* Apple Mail's Dutch "Enrosed Verkoop heeft het volgende geschreven:": the name stands before "heeft". */
                    if (before.toLowerCase(Locale.ROOT).endsWith(" heeft")) before = before.substring(0, before.length() - 6).strip();
                    String[] tokens = before.isEmpty() ? new String[0] : before.split("\\s+");
                    int take = 0;
                    for (int at = tokens.length - 1; at >= 0 && take < 5; at--) {
                        String token = tokens[at];
                        if (token.endsWith(",") || !nameToken(token)) break;
                        take++;
                    }
                    if (take > 0) {
                        String name = String.join(" ", java.util.Arrays.copyOfRange(tokens, tokens.length - take, tokens.length));
                        mark.fromName = trimName(name);
                        nameStart = before.lastIndexOf(name);
                    }
                }
            }
        }
        mark.sentText = dateText(line, nameStart, nameEnd);
        mark.sentAt = sentAt(mark.sentText);
    }

    private static boolean nameToken(String token) {
        String bare = token.replaceAll("^[\"'(<\\[]+|[\"')>\\],]+$", "");
        if (bare.isEmpty() || bare.matches(".*\\d.*")) return false;
        if (NOT_NAME.contains(bare.toLowerCase(Locale.ROOT))) return false;
        return Character.isLetter(bare.codePointAt(0));
    }

    private static boolean allName(String[] tokens) {
        for (String token : tokens) if (!nameToken(token)) return false;
        return true;
    }

    private static String trimName(String name) {
        String value = name.replaceAll("^[\\s,\"'<(\\[]+|[\\s,\"'>)\\]:：]+$", "").strip();
        return value.isEmpty() ? null : value;
    }

    /** The date of an attribution line: what stands before the name (most languages) or between address and verb. */
    private static String dateText(String line, int nameStart, int nameEnd) {
        String left = nameStart > 0 ? line.substring(0, nameStart) : "";
        String candidate = left;
        if (!left.matches(".*\\d.*") && nameEnd > 0 && nameEnd < line.length()) candidate = line.substring(nameEnd);
        if (!candidate.matches(".*\\d.*")) {
            Matcher year = MailWords.YEAR.matcher(line);
            if (!year.find()) return null;
            candidate = line;
        }
        String value = candidate.replaceAll("^[\\s>),;\\]]+", "");
        /* "14:32写道": the verb sticks to the time in Chinese. */
        value = value.replace("写道", " 写道").replace("寫道", " 寫道");
        String[] tokens = value.split("\\s+");
        int from = 0;
        while (from < tokens.length && DATE_LEAD.contains(tokens[from].toLowerCase(Locale.ROOT))) from++;
        int to = tokens.length;
        while (to > from) {
            String token = tokens[to - 1].toLowerCase(Locale.ROOT).replaceAll("[,]$", "");
            if (token.isEmpty() || AFTER_DATE.contains(token) || MailWords.hasWrote(token)) {
                to--;
                continue;
            }
            break;
        }
        String result = String.join(" ", java.util.Arrays.copyOfRange(tokens, from, to)).replaceAll("[\\s,]+$", "")
                .replaceAll("tarihinde$", "").strip();
        if (result.startsWith("于") || result.startsWith("於")) result = result.substring(1).strip();
        if (result.endsWith("写道") || result.endsWith("寫道")) result = result.substring(0, result.length() - 2).strip();
        return result.isEmpty() || !result.matches(".*\\d.*") || result.length() > 120 ? null : result;
    }

    /** "Name <address>", "\"Name\"<address>;", "Name [mailto:address]", "address", "Name": {name, address}. */
    static String[] person(String value) {
        if (value == null) return new String[] {null, null};
        String text = value.strip();
        String email = null;
        Matcher matcher = MailWords.EMAIL.matcher(text);
        if (matcher.find()) {
            email = matcher.group().toLowerCase(Locale.ROOT);
            text = text.substring(0, matcher.start()) + " " + text.substring(matcher.end());
        }
        String name = text.replace("mailto:", " ").replaceAll("[<>\\[\\]\"“”„;]", " ").replaceAll("\\(\\s*\\)", " ")
                .replaceAll("\\s+", " ").strip().replaceAll("[,]+$", "").strip();
        return new String[] {name.isEmpty() ? null : name, email};
    }

    /** A date that names a time with a zone ("Thu, 3 Dec 2026 17:30:00 +0100"); null otherwise (be-contract.md 3.1). */
    static Instant sentAt(String text) {
        if (text == null || text.length() > 200) return null;
        Matcher matcher = RFC_DATE.matcher(text);
        if (!matcher.find()) return null;
        try {
            String found = matcher.group();
            String rfc = found.contains(", ") ? found : found;
            DateTimeFormatter format = found.matches("^[A-Z][a-z]{2}, .*")
                    ? DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm[:ss] Z", Locale.ENGLISH)
                    : DateTimeFormatter.ofPattern("d MMM yyyy HH:mm[:ss] Z", Locale.ENGLISH);
            return ZonedDateTime.parse(rfc, format).toInstant();
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /* ================================================================== the splitter */

    /** One earlier mail while the rest is read. */
    private static final class Draft {
        final int start;
        boolean forward;
        boolean fromBox;
        Box box;
        String fromName;
        String fromEmail;
        String sentText;
        Instant sentAt;
        String subject;
        final List<Line> lines = new ArrayList<>();
        boolean hasText;

        Draft(int start) {
            this.start = start;
        }

        void absorb(Mark mark) {
            forward |= mark.forward;
            if (mark.signal == Signal.BOX && box == null) {
                box = mark.box;
                fromBox = true;
            }
            /* A header block says more than an attribution line: it wins where both are there. */
            boolean better = mark.signal == Signal.HEADER || fromName == null && fromEmail == null;
            if (better && (mark.fromName != null || mark.fromEmail != null)) {
                fromName = mark.fromName;
                fromEmail = mark.fromEmail;
            }
            if (mark.sentText != null && (sentText == null || mark.signal == Signal.HEADER)) {
                sentText = mark.sentText;
                sentAt = mark.sentAt;
            }
            if (mark.subject != null && (subject == null || mark.signal == Signal.HEADER)) subject = mark.subject;
        }
    }

    private static final class Splitter {
        private final String html;
        private final String plain;
        private final boolean automated;
        private final String subject;
        private final boolean hasFiles;
        private final String sender;

        private Html model;
        private List<Line> lines;
        private List<Line> plainLines;
        private boolean fromHtml;
        /** Where the own part ends in lines (-1: no boundary). */
        private int cut = -1;
        /** The line the last failed check could not place: where it stood and its shape (Result.missed). */
        private String missed;

        Splitter(String html, String plain, boolean automated, String subject, boolean hasFiles, String sender) {
            this.html = html == null || html.isBlank() ? null : html;
            this.plain = plain == null || plain.isBlank() ? null : plain;
            this.automated = automated;
            this.subject = subject;
            this.hasFiles = hasFiles;
            this.sender = sender;
        }

        Result run() {
            if (html != null) model = read(html);
            if (plain != null) plainLines = plainLines(plain);
            fromHtml = model != null && model.hasText();
            if (!fromHtml && plainLines == null) {
                /* No text at all (a mail of only pictures or files). */
                return new Result(State.NONE, html, null, null, false, "", null, null,
                        model != null && rich(0, Integer.MAX_VALUE, null), List.of(), null);
            }
            lines = fromHtml ? model.lines : plainLines;
            List<Mark> marks = marks(lines, fromHtml ? model.quotes : null, automated);
            if (fromHtml && marks.isEmpty() && plainLines != null && !automated) marks = borrowFromPlain();
            int cut = marks.isEmpty() ? -1 : marks.get(0).start;
            this.cut = cut;
            if (cut < 0) return none();

            /* Where text marks of the rest stand (header, attribution, separator lines are no one's words). */
            boolean[] marked = new boolean[lines.size()];
            for (Mark mark : marks) {
                if (mark.start < cut || !mark.text()) continue;
                for (int at = mark.start; at <= mark.end && at < lines.size(); at++) marked[at] = true;
            }
            int trailing = interleave(cut, marked);
            if (trailing == -2) return whole(html, plain, State.INTERLEAVED, null);
            /* A block of ">" lines that nothing names (no attribution, header, separator or container) is only an earlier
               mail when nothing but a signature follows it: "> 5 dozen rood" with "Groeten, Anna" under it is the
               writer's own way of writing. */
            boolean named = false;
            for (Mark mark : marks) if (mark.start == cut && mark.signal != Signal.QUOTE) named = true;
            if (!named && underKind == MailSignature.Under.SIGNOFF) return whole(html, plain, State.INTERLEAVED, null);
            List<Draft> drafts = drafts(marks, cut, trailing < 0 ? lines.size() : trailing);
            if (drafts.isEmpty()) return none();
            List<Kind> kinds = kinds(drafts);
            boolean forward = kinds.get(0) == Kind.FORWARD;

            List<Line> own = lines.subList(0, cut);
            /* A mail that carries a file or passes a mail on may have no own words at all (be-contract.md 3.1): its
               signature comes off also when nothing stands above it (round 9 fix, EE-6). */
            boolean emptyAllowed = hasFiles || forward;
            MailSignature.Found found = automated ? MailSignature.Found.NONE
                    : MailSignature.find(own, fromHtml ? model.signatures : List.of(), emptyAllowed, sender);
            List<Line> under = trailing < 0 ? List.of() : lines.subList(trailing, lines.size());
            String ownText = render(own, found, false);
            if (ownText.isEmpty() && found.any() && !emptyAllowed) {
                /* Never a signature or footer when nothing of the own words would remain. */
                found = MailSignature.Found.NONE;
                ownText = render(own, found, false);
            }
            /* A sign-off under the quote ("Groeten, Kristof") is the writer's own words; a signature there is the signature. */
            if (underKind == MailSignature.Under.SIGNOFF) ownText = joinTexts(ownText, renderLines(under));
            boolean words = hasWords(ownText);
            if (!words && !hasFiles && !forward) return whole(html, plain, State.WHOLE, null);
            if (!forward && words && MailWords.pointsDown(ownText)) return whole(html, plain, State.INTERLEAVED, null);

            String signature = found.signature(own);
            if (underKind == MailSignature.Under.SIGNATURE) signature = joinTexts(signature, renderLines(under));
            String footer = found.footer(own);
            List<Part> parts = parts(drafts, kinds);

            String markedHtml = html;
            boolean rich = false;
            boolean foldable = true;
            if (model != null) {
                Node anchor = fromHtml ? cutAnchor(marks, cut) : null;
                rich = rich(0, cut, found);
                if (anchor != null) {
                    markSignature(own, found);
                    markRest(anchor, !forward);
                    markParts(drafts);
                    markedHtml = model.document.body().html();
                } else if (fromHtml) {
                    /* The cut could not be found in the HTML: nothing in it is marked or folded. */
                    foldable = false;
                }
            }
            /* The old fields (be-contract.md 3.5): a reply folds the rest, a forward is content. They come from the
               plain part where it is found (D5). */
            Result result = split(markedHtml, forward ? new String[] {wholeText(true), null} : oldTexts(cut, true),
                    foldable, ownText, signature, footer, rich, parts);
            String misplaced = placed(result, own, under, drafts);
            if (misplaced != null) return whole(html, plain, State.WHOLE, "lost (" + misplaced + ")", missed);
            if (lossless(result)) return result;
            if (fromHtml && plainLines != null) {
                /* The plain part says less than the HTML in a place no earlier mail's part covers (a header block
                   written otherwise, an earlier mail past the cap of the parts): the old texts come from the HTML, as for
                   a mail without a plain part (D5's fallback), but only when that leaves no word of the plain part out. */
                String[] htmlTexts = forward ? new String[] {wholeText(false), null} : oldTexts(cut, false);
                Result fromTheHtml = split(markedHtml, htmlTexts, foldable, ownText, signature, footer, rich, parts);
                if (lossless(fromTheHtml) && keepsPlain(fromTheHtml)) return fromTheHtml;
            }
            return whole(html, plain, State.WHOLE, "lost (check)", missed);
        }

        /** A SPLIT result with the old texts {bodyText, quotedText}; foldable: the HTML's rest could be marked. */
        private static Result split(String markedHtml, String[] texts, boolean foldable, String ownText,
                                    String signature, String footer, boolean rich, List<Part> parts) {
            String quotedText = texts[1] == null || texts[1].isBlank() ? null : texts[1];
            return new Result(State.SPLIT, markedHtml, texts[0], quotedText, foldable && quotedText != null, ownText,
                    blankToNull(signature), blankToNull(footer), rich, parts, null);
        }

        /* ---------------------------------------------------------- no boundary */

        private Result none() {
            List<Line> own = lines;
            if (automated) return whole(html, plain, State.WHOLE, null);
            /* A mail of only files: its signature is no words of its own (round 9 fix, EE-6). */
            MailSignature.Found found = MailSignature.find(own, fromHtml ? model.signatures : List.of(), hasFiles, sender);
            String ownText = render(own, found, false);
            if (ownText.isEmpty() && found.any() && !hasFiles) {
                found = MailSignature.Found.NONE;
                ownText = render(own, found, false);
            }
            String markedHtml = html;
            boolean rich = model != null && rich(0, Integer.MAX_VALUE, found);
            if (model != null && fromHtml && found.any()) {
                markSignature(own, found);
                markedHtml = model.document.body().html();
            }
            String bodyText = plainLines != null ? MailHtml.trimBlank(plain) : render(lines, MailSignature.Found.NONE, false);
            Result result = new Result(State.NONE, markedHtml, bodyText, null, false, ownText,
                    blankToNull(found.signature(own)), blankToNull(found.footer(own)), rich, List.of(), null);
            String misplaced = placed(result, own, List.of(), List.of());
            if (misplaced != null) return whole(html, plain, State.WHOLE, "lost (" + misplaced + ")", missed);
            return lossless(result) ? result : whole(html, plain, State.WHOLE, "lost (check)", missed);
        }

        /* ---------------------------------------------------------- the plain part tells where the HTML's boundary is */

        /**
         * The HTML shows no boundary but the plain part does (a program whose HTML has no container we know): the
         * plain part's first boundary line is looked up in the HTML's lines and taken as a boundary there.
         */
        private List<Mark> borrowFromPlain() {
            List<Mark> plainMarks = marks(plainLines, null, false);
            if (plainMarks.isEmpty()) return List.of();
            int start = plainMarks.get(0).start;
            String needle = needle(plainLines, start);
            if (needle == null) return List.of();
            for (int index = 0; index < lines.size(); index++) {
                if (lines.get(index).blank()) continue;
                if (startsWithAt(lines, index, needle)) {
                    Mark mark = new Mark(Signal.QUOTE, index, index - 1);
                    Mark copy = plainMarks.get(0);
                    mark.fromName = copy.fromName;
                    mark.fromEmail = copy.fromEmail;
                    mark.sentText = copy.sentText;
                    mark.sentAt = copy.sentAt;
                    mark.subject = copy.subject;
                    mark.forward = copy.forward;
                    /* The HTML had no other boundary either (marks() found none): the rest is one earlier mail. */
                    return List.of(mark);
                }
            }
            return List.of();
        }

        /* ---------------------------------------------------------- answers between the quoted lines */

        /** What the writer's lines under the quote are (set by interleave when it answers a line). */
        private MailSignature.Under underKind = MailSignature.Under.NEITHER;

        /**
         * -1: not interleaved. -2: INTERLEAVED (the writer's own words stand after a quote, at the writer's own level).
         * Otherwise the line where the writer's signature or sign-off starts under the quote (underKind says which).
         * Only for quotes that are deeper than the writer's text (blockquotes, ">" lines): an Outlook header block quotes
         * at the same level and cannot tell.
         */
        private int interleave(int cut, boolean[] marked) {
            int base = 0;
            for (int at = cut - 1; at >= 0; at--) {
                if (!lines.get(at).blank()) {
                    base = lines.get(at).depth;
                    break;
                }
            }
            int first = -1;
            for (int at = cut; at < lines.size(); at++) {
                if (!lines.get(at).blank() && !marked[at]) {
                    first = at;
                    break;
                }
            }
            if (first < 0 || lines.get(first).depth <= base) return -1;
            int from = -1;
            for (int at = first + 1; at < lines.size(); at++) {
                Line line = lines.get(at);
                if (line.blank() || marked[at]) continue;
                if (line.depth <= base) {
                    from = at;
                    break;
                }
            }
            if (from < 0) return -1;
            List<Line> rest = new ArrayList<>();
            for (int at = from; at < lines.size(); at++) {
                Line line = lines.get(at);
                if (line.blank()) continue;
                if (line.depth > base) return -2;
                rest.add(line);
            }
            /* The quoted line right above asks something: what stands under it answers it. */
            boolean underQuestion = false;
            for (int at = from - 1; at >= cut; at--) {
                if (lines.get(at).blank()) continue;
                String above = lines.get(at).text.strip();
                underQuestion = above.endsWith("?") || above.endsWith("？");
                break;
            }
            MailSignature.Under kind = MailSignature.under(rest, underQuestion);
            if (kind == MailSignature.Under.NEITHER) return -2;
            /* Automatic mail never has a signature taken off (be-contract.md 3.3): what stands under its quote shows. */
            if (automated && kind == MailSignature.Under.SIGNATURE) return -2;
            underKind = kind;
            return from;
        }

        /* ---------------------------------------------------------- the earlier mails */

        private List<Draft> drafts(List<Mark> marks, int cut, int end) {
            List<Draft> drafts = new ArrayList<>();
            Draft current = null;
            int markAt = 0;
            int skipUntil = -1;
            int deepest = -1;
            while (markAt < marks.size() && marks.get(markAt).start < cut) markAt++;
            for (int index = cut; index < end; index++) {
                List<Mark> here = new ArrayList<>();
                while (markAt < marks.size() && marks.get(markAt).start <= index) {
                    Mark mark = marks.get(markAt++);
                    if (mark.start == index && index > skipUntil) here.add(mark);
                }
                if (!here.isEmpty()) {
                    boolean opens = current == null || current.hasText;
                    if (opens && current != null && here.stream().allMatch(m -> m.signal == Signal.QUOTE)) {
                        /* A deeper quote without anything that names it: a new earlier mail only at a new depth. */
                        opens = lines.get(index).depth > deepest;
                    }
                    if (opens) {
                        current = new Draft(index);
                        drafts.add(current);
                    }
                    for (Mark mark : here) {
                        current.absorb(mark);
                        if (mark.text()) skipUntil = Math.max(skipUntil, mark.end);
                    }
                }
                Line line = lines.get(index);
                if (!line.blank()) deepest = Math.max(deepest, line.depth);
                if (index <= skipUntil) continue;
                if (current == null) {
                    current = new Draft(index);
                    drafts.add(current);
                }
                current.lines.add(line);
                if (!line.blank()) current.hasText = true;
            }
            return drafts;
        }

        private List<Kind> kinds(List<Draft> drafts) {
            List<Kind> kinds = new ArrayList<>(drafts.size());
            for (int index = 0; index < drafts.size(); index++) {
                Draft draft = drafts.get(index);
                String carrier = index == 0 ? subject : drafts.get(index - 1).subject;
                boolean forward = draft.forward || MailWords.firstMark(carrier) == MailWords.Mark.FORWARD;
                kinds.add(forward ? Kind.FORWARD : Kind.REPLY);
            }
            return kinds;
        }

        private List<Part> parts(List<Draft> drafts, List<Kind> kinds) {
            List<Part> parts = new ArrayList<>();
            int total = 0;
            for (int index = 0; index < drafts.size() && index < MAX_PARTS; index++) {
                Draft draft = drafts.get(index);
                String text = render(draft.lines, MailSignature.Found.NONE, false);
                boolean truncated = false;
                int room = Math.min(PART_CHARS, CHAIN_CHARS - total);
                if (text.length() > room) {
                    text = cutText(text, Math.max(0, room));
                    truncated = true;
                }
                if (index == MAX_PARTS - 1 && drafts.size() > MAX_PARTS) truncated = true;
                total += text.length();
                parts.add(new Part(kinds.get(index), draft.fromName, draft.fromEmail, draft.sentText, draft.sentAt,
                        draft.subject, text, truncated));
                if (total >= CHAIN_CHARS) {
                    if (index + 1 < drafts.size()) parts.set(index, new Part(kinds.get(index), draft.fromName,
                            draft.fromEmail, draft.sentText, draft.sentAt, draft.subject, text, true));
                    break;
                }
            }
            return parts;
        }

        /* ---------------------------------------------------------- the old fields */

        /** The whole mail as text: the plain part when there is one (and plainAllowed), else the HTML's text. */
        private String wholeText(boolean plainAllowed) {
            if (plainLines != null && (plainAllowed || !fromHtml)) return MailHtml.trimBlank(plain);
            return render(lines, MailSignature.Found.NONE, false);
        }

        /**
         * bodyText and quotedText of a reply (be-build.md D5): the plain part cut at the place of the HTML's boundary when
         * that place is found in it (and plainAllowed), else the HTML's text cut at its boundary.
         */
        private String[] oldTexts(int cut, boolean plainAllowed) {
            if (!fromHtml) {
                List<String> raw = rawPlain();
                return new String[] {MailHtml.trimBlank(String.join("\n", raw.subList(0, cut))),
                        String.join("\n", raw.subList(cut, raw.size())).strip()};
            }
            if (plainLines != null && plainAllowed) {
                int plainCut = plainCut(cut);
                if (plainCut >= 0) {
                    List<String> raw = rawPlain();
                    String before = MailHtml.trimBlank(String.join("\n", raw.subList(0, plainCut)));
                    if (!before.isEmpty() || render(lines.subList(0, cut), MailSignature.Found.NONE, false).isEmpty()) {
                        return new String[] {before, String.join("\n", raw.subList(plainCut, raw.size())).strip()};
                    }
                }
            }
            int base = 0;
            for (int at = cut - 1; at >= 0; at--) if (!lines.get(at).blank()) {
                base = lines.get(at).depth;
                break;
            }
            return new String[] {render(lines.subList(0, cut), MailSignature.Found.NONE, false),
                    renderQuoted(lines.subList(cut, lines.size()), base)};
        }

        private List<String> rawPlain() {
            String text = plain.replace("\r\n", "\n").replace('\r', '\n');
            List<String> raw = new ArrayList<>(List.of(text.split("\n", -1)));
            return raw;
        }

        /** Where the HTML's boundary starts in the plain part (the line of underscores above it included); -1 when not found. */
        private int plainCut(int cut) {
            String needle = needle(lines, cut);
            if (needle == null) return -1;
            for (int index = 0; index < plainLines.size(); index++) {
                if (plainLines.get(index).blank()) continue;
                if (!startsWithAt(plainLines, index, needle)) continue;
                int start = index;
                for (int at = index - 1; at >= 0; at--) {
                    Line line = plainLines.get(at);
                    if (line.blank()) continue;
                    if (MailWords.separator(line.text) != null || MailWords.forwardLine(line.text)) {
                        start = at;
                        continue;
                    }
                    break;
                }
                return start;
            }
            return -1;
        }

        /* ---------------------------------------------------------- the HTML */

        /** The node where the rest starts: the earliest container that starts at the cut, else the cut line's first node. */
        private Node cutAnchor(List<Mark> marks, int cut) {
            Node anchor = null;
            int best = Integer.MAX_VALUE;
            for (Mark mark : marks) {
                if (mark.start != cut || mark.signal != Signal.BOX) continue;
                if (mark.box.order() < best) {
                    best = mark.box.order();
                    anchor = mark.box.element();
                }
            }
            if (anchor == null) {
                for (int at = cut; at < lines.size(); at++) {
                    if (lines.get(at).node != null) {
                        anchor = lines.get(at).node;
                        break;
                    }
                }
            }
            if (anchor == null) return null;
            Element body = model.document.body();
            Node raised = raise(anchor, body);
            /* An <hr> right before the boundary belongs to it (Outlook on the web and mobile). */
            while (true) {
                Node previous = previousNonBlank(raised);
                if (previous instanceof Element element && ruleOnly(element)) {
                    raised = element;
                    continue;
                }
                break;
            }
            return raised;
        }

        /** Everything from anchor on, in document order, into data-inbox-rest wrappers: one per ancestor level (D2). */
        private void markRest(Node anchor, boolean reply) {
            Element body = model.document.body();
            Node start = anchor;
            Element level = parentOf(anchor);
            Element innermost = null;
            boolean firstLevel = true;
            while (level != null) {
                List<Node> moving = new ArrayList<>();
                for (Node node = start; node != null; node = node.nextSibling()) moving.add(node);
                if (!moving.isEmpty() && (firstLevel || content(moving))) {
                    if (TABLE_LIKE.contains(level.tagName())) {
                        for (Node node : moving) if (node instanceof Element element) mark(element, reply);
                    } else {
                        Element wrapper = new Element(INLINE.contains(level.tagName()) ? "span" : "div");
                        mark(wrapper, reply);
                        moving.get(0).before(wrapper);
                        for (Node node : moving) wrapper.appendChild(node);
                        if (innermost == null) innermost = wrapper;
                    }
                }
                firstLevel = false;
                if (level == body) break;
                start = level.nextSibling();
                level = level.parent();
            }
            if (innermost != null) trimBefore(innermost);
        }

        private void mark(Element element, boolean reply) {
            element.attr(MailHtml.REST_ATTRIBUTE, "");
            if (reply) element.attr(MailHtml.QUOTE_ATTRIBUTE, "");
        }

        /** data-inbox-part="<index>" on the root of each earlier mail, where one element holds its start. */
        private void markParts(List<Draft> drafts) {
            for (int index = 0; index < drafts.size() && index < MAX_PARTS; index++) {
                Draft draft = drafts.get(index);
                Node anchor = draft.box != null ? draft.box.element() : null;
                if (anchor == null) {
                    for (int at = draft.start; at < lines.size(); at++) {
                        if (lines.get(at).node != null) {
                            anchor = lines.get(at).node;
                            break;
                        }
                    }
                }
                if (anchor == null) continue;
                Node raised = anchor;
                while (true) {
                    Element parent = parentOf(raised);
                    if (parent == null || parent == model.document.body() || parent.hasAttr(MailHtml.REST_ATTRIBUTE)
                            || parent.hasAttr(MailHtml.PART_ATTRIBUTE) || contentBefore(raised)) break;
                    raised = parent;
                }
                if (raised instanceof Element element && !element.hasAttr(MailHtml.PART_ATTRIBUTE)
                        && !element.hasAttr(MailHtml.REST_ATTRIBUTE)) {
                    element.attr(MailHtml.PART_ATTRIBUTE, String.valueOf(index));
                }
            }
        }

        /** data-inbox-signature and data-inbox-footer on the blocks that hold only signature or footer lines. */
        private void markSignature(List<Line> own, MailSignature.Found found) {
            if (model == null || !fromHtml) return;
            if (found.box() != null) found.box().element().attr(MailHtml.SIGNATURE_ATTRIBUTE, "");
            markRange(own, found.signatureStart(), found.signatureEnd(), MailHtml.SIGNATURE_ATTRIBUTE, found.signature(own));
            markRange(own, found.footerStart(), own.size(), MailHtml.FOOTER_ATTRIBUTE, found.footer(own));
        }

        private void markRange(List<Line> own, int start, int end, String attribute, String text) {
            if (start < 0 || start >= end || text == null) return;
            String all = flat(text);
            for (int at = start; at < end && at < own.size(); at++) {
                Node node = own.get(at).node;
                if (node == null) continue;
                Element block = node instanceof Element element ? element : parentOf(node);
                while (block != null && !BLOCKS.contains(block.tagName()) && block != model.document.body()) block = block.parent();
                if (block == null || block == model.document.body()) continue;
                String inside = flat(block.text());
                if (!inside.isEmpty() && all.contains(inside)) block.attr(attribute, "");
            }
        }

        private boolean rich(int from, int limit, MailSignature.Found found) {
            return MailChain.rich(model, from, limit, found);
        }

        /* ---------------------------------------------------------- the check */

        /**
         * D10 per place, what the round-9 clients draw (be-contract.md 3.3): every line of the own part, and the writer's
         * lines under the quote, stands in ownText, signatureText or footerText; every line of an earlier mail stands in
         * its part's text, up to the first part cut at the cap. Null when every line has its place; else the place that
         * misses one (for the log line, never a word of the mail): the mail is answered WHOLE.
         */
        private String placed(Result result, List<Line> own, List<Line> under, List<Draft> drafts) {
            if (!within("own", own, result.ownText(), result.signatureText(), result.footerText())) return "own part";
            if (!within("rest", under, result.ownText(), result.signatureText(), result.footerText())) return "under the quote";
            List<Part> parts = result.parts();
            for (int index = 0; index < drafts.size() && index < parts.size(); index++) {
                if (parts.get(index).truncated()) break;
                if (!within("part", drafts.get(index).lines, parts.get(index).text())) return "part " + index;
            }
            return null;
        }

        /** Every line with words of lines stands in one of texts (as the D10 check compares them); else the first is missed. */
        private boolean within(String where, List<Line> lines, String... texts) {
            Line line = notWithin(lines, texts);
            if (line == null) return true;
            missed = where + " \"" + shape(line.text) + "\"";
            return false;
        }

        /** The first line with words of lines that stands in none of texts, or null. */
        private static Line notWithin(List<Line> lines, String... texts) {
            if (lines.isEmpty()) return null;
            Set<String> have = new HashSet<>();
            StringBuilder corpus = new StringBuilder();
            for (String text : texts) {
                if (text == null) continue;
                for (Line line : plainLines(text)) {
                    String flat = checkFlat(line.text);
                    if (!flat.isEmpty()) have.add(flat);
                }
                corpus.append(checkFlat(text)).append(' ');
            }
            String all = corpus.toString();
            for (Line line : lines) {
                if (line.blank()) continue;
                String flat = checkFlat(line.text);
                if (flat.isEmpty() || flat.matches("[-_=*~.·•]+") || have.contains(flat) || all.contains(flat)) continue;
                return line;
            }
            return null;
        }

        /**
         * D10: every non-blank line of the input (spaces collapsed, ">" marks off) stands in ownText, signatureText,
         * footerText, quotedText, bodyText or (round 9 fix, be-contract.md 3.3: "or in one of the earlier mails") the
         * text of an earlier mail's part. When it does not, the caller answers the mail WHOLE.
         *
         * The parts count since the fix of EE-2: the old texts are the plain part's (D5), and a mail program writes
         * its own rendering of the earlier mails there (Outlook leaves the quoted signatures and lists out, a link
         * becomes "text<address>", a forwarded mail can be worded otherwise). The HTML's lines of those mails stand in
         * their parts, which the round-9 clients draw (and the reader shows the HTML whole), but they stood in no old
         * text, so every such mail fell back to WHOLE: the whole chain in one bubble, the complaint "mails onder elkaar".
         */
        private boolean lossless(Result result) {
            String[] texts = texts(result);
            List<Line> input = fromHtml ? lines : plainLines;
            int at = uncovered(input, texts, false);
            if (at < 0) return true;
            missed = (cut >= 0 && at >= cut ? "rest" : "own") + " \"" + shape(input.get(at).text) + "\"";
            return false;
        }

        /**
         * Whether every line of the plain part stands in one of the result's texts (its parts included): the old
         * texts may then come from the HTML without a word of the plain part going missing from what is stored. A
         * link's target (<https://…>, <mailto:…>, [mailto:…]) and a picture's place ([cid:…]) that a plain part writes
         * are no words of the mail. Version 5: nor is the rest of what a plain part writes for the HTML's markup
         * (Rendered), looked at only for a line the comparison cannot place.
         */
        private boolean keepsPlain(Result result) {
            if (plainLines == null) return true;
            String[] texts = texts(result);
            int at = uncovered(plainLines, texts, true, model == null ? null : new Rendered(model, texts));
            if (at < 0) return true;
            missed = "plain-only \"" + shape(plainLines.get(at).text) + "\"";
            return false;
        }

        private static String[] texts(Result result) {
            List<String> texts = new ArrayList<>(List.of(nullToEmpty(result.ownText()),
                    nullToEmpty(result.signatureText()), nullToEmpty(result.footerText()), nullToEmpty(result.bodyText()),
                    nullToEmpty(result.quotedText())));
            for (Part part : result.parts()) texts.add(part.text());
            return texts.toArray(new String[0]);
        }

        /** The index of the first line with words of lines that stands in none of texts (as D10 compares them), or -1. */
        private static int uncovered(List<Line> lines, String[] texts, boolean withoutTargets) {
            return uncovered(lines, texts, withoutTargets, null);
        }

        /** As above; rendered (keepsPlain, version 5): a line the comparison cannot place may still be markup's rendering. */
        private static int uncovered(List<Line> lines, String[] texts, boolean withoutTargets, Rendered rendered) {
            Set<String> have = new HashSet<>();
            StringBuilder corpus = new StringBuilder();
            for (String text : texts) {
                if (text == null || text.isEmpty()) continue;
                for (Line line : plainLines(text)) {
                    String flat = checkFlat(line.text);
                    if (!flat.isEmpty()) have.add(flat);
                }
                corpus.append(checkFlat(text)).append(' ');
            }
            String all = corpus.toString();
            for (int index = 0; index < lines.size(); index++) {
                Line line = lines.get(index);
                String flat = checkFlat(withoutTargets ? TARGETS.matcher(line.text).replaceAll("") : line.text);
                if (flat.isEmpty() || flat.matches("[-_=*~.·•]+") || have.contains(flat)) continue;
                if (all.contains(flat)) continue;
                if (rendered != null && rendered.covers(lines, index)) continue;
                return index;
            }
            return -1;
        }
    }

    /** What a plain part writes for a link's target or a picture, which the HTML has as markup, not as words. */
    private static final Pattern TARGETS = Pattern.compile(
            "<(?:https?://|mailto:)[^>\\s]{0,500}>|\\[(?:mailto:|cid:|https?://)[^\\]\\s]{0,500}]|\\bmailto:",
            Pattern.CASE_INSENSITIVE);

    /* ================================================================== version 5: the plain part's markup */

    /**
     * Version 5 (2026-12-10; production kept 62 mails whole "plain-only"): what a plain part writes for the HTML's
     * markup, which is no word of the mail. Only for keepsPlain (the old texts from the HTML), and only for a plain line
     * the comparison of D10 could not place: that line still has its place when, with these taken out, every piece of
     * it that holds a letter or digit stands in the result's texts.
     *
     * - A link's target "<…>" or "[…]" (http, mailto, also tel: now; Outlook writes "+32 9 555 44 10<tel:+3295554410>").
     * - A picture's place "[name]" (Outlook writes a picture as its alt text or name in brackets, Gmail "[image: name]")
     *   whose name is the alt, the title or the file name (with or without its extension) of a picture of the HTML;
     *   also a name of one word with a letter in it when the HTML has a picture without alt text (the sanitiser drops a
     *   cid picture's file name), at most one such name per such picture. "[Spoed]" in a mail whose pictures all have
     *   another alt text, or that has none, stays a word.
     * - An e-mail address, a web address or a phone number of at least 7 digits that the HTML holds in a link (mailto:,
     *   tel:, http) or in its text with other spacing or punctuation: compared by letters and digits only, from the start
     *   of a word of the HTML to the end of one (so a number never matches inside a longer number).
     * - "*", "_" and "~" at the edge of a word (bold, underline, strike-through in a plain part), on both sides.
     * - White space: a piece also stands when it stands with all white space taken out of it and of the texts (a line
     *   a wrap cut out of a longer line, other spacing); and a line is also tried joined with the line before or after
     *   it at the same depth (a link target or an address that a wrap broke over two lines).
     *
     * Everything else stays strict: a real word that stands only in the plain part still keeps the mail WHOLE. Pure,
     * built once per check and only when a line needs it.
     *
     * Version 6 (2026-12-10; version 5 still kept 6 of 394 mails whole "plain-only"), only for a line version 5 could not
     * place: also a target that is a phone number written without "tel:" ("Tel + 32 (0) 47 1234567 <+32%2047%20123%2045%2067>",
     * Outlook quoting a Gmail signature) when its digits are a number of the line or of a link, and callto:, sip:, skype:
     * targets; Outlook's placeholder for a picture it did not send or blocked ("[Afbeelding verwijderd door afzender.]");
     * and a line with a phone number, e-mail or web address is placed word by word and number by number (every number one
     * of the HTML by its digits, also "+32 (0) 47" as "+32 47"; every word of 2+ letters one of the HTML's text, alt or
     * title). A line without such a number or address keeps the strict rule.
     */
    private static final class Rendered {
        private final Html model;
        private final String[] texts;
        private boolean ready;
        /** The pictures' names (alt, title, file name with and without extension), lower case, spaces collapsed. */
        private final Set<String> pictures = new HashSet<>();
        /** Pictures without alt text, and how many of them a one-word "[name]" has used. */
        private int altless;
        private int altlessUsed;
        /** The letter-and-digit runs of every link's target (without its scheme). */
        private final List<String[]> links = new ArrayList<>();
        /** The letter-and-digit runs of the HTML's text. */
        private String[] words;
        private final Set<String> have = new HashSet<>();
        private String corpus;
        private String corpusBare;
        /* Version 6 (prepareV6, built only when a line needs it). */
        private boolean readyV6;
        /** The letter-and-digit runs of the HTML's text and of every alt and title, lower case. */
        private final Set<String> htmlWords = new HashSet<>();
        /** The numbers of the HTML's text and of its links' targets; and of the links' targets alone. */
        private final Numbers htmlNumbers = new Numbers();
        private final Numbers hrefNumbers = new Numbers();

        Rendered(Html model, String[] texts) {
            this.model = model;
            this.texts = texts;
        }

        /**
         * Whether line index of lines is only markup's rendering plus words that stand in the texts. A line longer than
         * LINE_CHARS stays as the comparison left it (the splitter stays linear in the size of the mail).
         */
        boolean covers(List<Line> lines, int index) {
            Line line = lines.get(index);
            if (line.text.length() > LINE_CHARS) return false;
            if (!ready) prepare();
            if (coversText(line.text)) return true;
            int before = joinable(lines, index, -1);
            int after = joinable(lines, index, 1);
            if (before >= 0 && coversText(lines.get(before).text + line.text)) return true;
            if (after >= 0 && coversText(line.text + lines.get(after).text)) return true;
            if (before >= 0 && after >= 0 && coversText(lines.get(before).text + line.text + lines.get(after).text)) return true;
            /* Version 6, only for what version 5 could not place: the same line, alone and joined the same way; word by
               word only when the line itself writes a phone number or an address (never through its neighbour's). At
               most LINES_V6 lines a check: a plain part of thousands of them stays whole, as before, and the check stays
               as cheap as version 5's. */
            if (placedV6 >= LINES_V6) return false;
            if (!readyV6) prepareV6();
            boolean loose = holdsContact(line.text);
            boolean placed = coversV6(line.text, loose)
                    || (before >= 0 && coversV6(lines.get(before).text + line.text, loose))
                    || (after >= 0 && coversV6(line.text + lines.get(after).text, loose))
                    || (before >= 0 && after >= 0 && coversV6(lines.get(before).text + line.text + lines.get(after).text, loose));
            if (placed) placedV6++;
            return placed;
        }

        /** The most plain lines one check places by version 6's rules. */
        private static final int LINES_V6 = 200;
        private int placedV6;

        /** The line next to index (step -1 or 1) when it has text and stands at the same depth, else -1. */
        private static int joinable(List<Line> lines, int index, int step) {
            int at = index + step;
            if (at < 0 || at >= lines.size()) return -1;
            Line other = lines.get(at);
            return other.blank() || other.depth != lines.get(index).depth || other.text.length() > LINE_CHARS ? -1 : at;
        }

        /** The longest plain line Rendered looks at (its patterns stay cheap). */
        private static final int LINE_CHARS = 2_000;

        private boolean coversText(String raw) {
            int used = altlessUsed;
            if (piecesStand(raw)) return true;
            altlessUsed = used;
            return false;
        }

        private boolean piecesStand(String raw) {
            String text = TARGETS_V5.matcher(raw).replaceAll("");
            boolean taken = false;
            List<String> pieces = new ArrayList<>();
            int from = 0;
            Matcher place = PLACE.matcher(text);
            while (place.find()) {
                if (!picture(place.group(1))) continue;
                pieces.add(text.substring(from, place.start()));
                from = place.end();
                taken = true;
            }
            pieces.add(text.substring(from));
            List<String> rest = new ArrayList<>();
            for (String piece : pieces) {
                int start = 0;
                Matcher contact = CONTACT.matcher(piece);
                while (contact.find()) {
                    if (!held(contact.group())) continue;
                    rest.add(piece.substring(start, contact.start()));
                    start = contact.end();
                    taken = true;
                }
                rest.add(piece.substring(start));
            }
            for (String piece : rest) {
                String flat = loose(piece);
                if (flat.isEmpty() || flat.matches("[-_=*~.·•]+")) continue;
                /* What stood around a picture or address taken out ("(", ":", "|") is no word. */
                if (taken && !hasWords(flat)) continue;
                if (have.contains(flat) || corpus.contains(flat)) continue;
                String bare = flat.replace(" ", "");
                if (corpusBare.contains(bare)) continue;
                return false;
            }
            return true;
        }

        /** Whether "[inside]" is a picture's place: a name of a picture of the HTML, or one word for one without alt. */
        private boolean picture(String inside) {
            String name = inside.strip();
            Matcher word = IMAGE_WORD.matcher(name);
            if (word.lookingAt()) name = name.substring(word.end()).strip();
            if (name.isEmpty()) return false;
            if (pictures.contains(key(name)) || pictures.contains(key(withoutExtension(name)))) return true;
            boolean oneWord = name.codePoints().noneMatch(Character::isWhitespace) && name.codePoints().anyMatch(Character::isLetter);
            if (!oneWord || altlessUsed >= altless) return false;
            altlessUsed++;
            return true;
        }

        /** Whether the HTML holds an address, link or number in a link's target or in its text (letters and digits). */
        private boolean held(String token) {
            String compact = compact(withoutScheme(token));
            boolean number = !compact.isEmpty() && compact.chars().allMatch(Character::isDigit);
            if (compact.length() < (number ? 7 : 6)) return false;
            for (String[] link : links) if (consecutive(link, compact)) return true;
            return consecutive(words, compact);
        }

        private void prepare() {
            ready = true;
            for (Element image : model.document.select("img")) {
                String alt = image.attr("alt").strip();
                if (alt.isEmpty()) altless++;
                else pictures.add(key(alt));
                String title = image.attr("title").strip();
                if (!title.isEmpty()) pictures.add(key(title));
                String file = fileName(image.attr("src"));
                if (!file.isEmpty()) {
                    pictures.add(key(file));
                    pictures.add(key(withoutExtension(file)));
                }
            }
            for (Element link : model.document.select("a[href]")) {
                String[] runs = runs(withoutScheme(link.attr("href").strip()));
                if (runs.length > 0) links.add(runs);
            }
            StringBuilder visible = new StringBuilder();
            for (Line line : model.lines) visible.append(line.text).append('\n');
            words = runs(visible.toString());
            StringBuilder all = new StringBuilder();
            for (String text : texts) {
                if (text == null || text.isEmpty()) continue;
                for (Line line : plainLines(text)) {
                    String flat = loose(line.text);
                    if (!flat.isEmpty()) have.add(flat);
                }
                all.append(loose(text)).append(' ');
            }
            corpus = all.toString();
            corpusBare = corpus.replace(" ", "");
        }

        /** Whether some runs in a row, from one run's start to another's end, spell compact. */
        private static boolean consecutive(String[] runs, String compact) {
            for (int start = 0; start < runs.length; start++) {
                if (!compact.startsWith(runs[start])) continue;
                int length = 0;
                for (int at = start; at < runs.length && length < compact.length(); at++) {
                    if (!compact.startsWith(runs[at], length)) break;
                    length += runs[at].length();
                }
                if (length == compact.length()) return true;
            }
            return false;
        }

        /** The runs of letters and digits of text, lower case (as compact). */
        private static String[] runs(String text) {
            List<String> out = new ArrayList<>();
            StringBuilder run = new StringBuilder();
            for (int index = 0; index < text.length(); ) {
                int point = text.codePointAt(index);
                index += Character.charCount(point);
                if (Character.isLetterOrDigit(point)) {
                    run.appendCodePoint(Character.toLowerCase(point));
                } else if (!run.isEmpty()) {
                    out.add(run.toString());
                    run.setLength(0);
                }
            }
            if (!run.isEmpty()) out.add(run.toString());
            return out.toArray(new String[0]);
        }

        private static String key(String name) {
            return flat(name).toLowerCase(Locale.ROOT);
        }

        private static String withoutExtension(String name) {
            return name.replaceFirst("\\.[A-Za-z0-9]{1,5}$", "");
        }

        private static String withoutScheme(String target) {
            return SCHEME.matcher(target).replaceFirst("");
        }

        /** A picture's file name from its src (a cid's name up to "@"), without query or fragment; "" when none. */
        private static String fileName(String src) {
            String value = src == null ? "" : src.strip();
            if (value.isEmpty()) return "";
            if (value.regionMatches(true, 0, "cid:", 0, 4)) {
                value = value.substring(4);
                int at = value.indexOf('@');
                return at < 0 ? value : value.substring(0, at);
            }
            int end = value.length();
            for (char stop : new char[] {'?', '#'}) {
                int at = value.indexOf(stop);
                if (at >= 0 && at < end) end = at;
            }
            value = value.substring(0, end);
            value = value.substring(value.lastIndexOf('/') + 1);
            return value.replace("%20", " ").strip();
        }

        /* -------------------------------------------------------------- version 6 */

        private boolean coversV6(String raw, boolean loose) {
            int used = altlessUsed;
            if (standsV6(raw, loose)) return true;
            altlessUsed = used;
            return false;
        }

        /**
         * Version 6: the line with also taken out a link target with callto:, sip: or skype:; a target that is a phone
         * number written without "tel:" ("<+32%2047%20123%2045%2067>": Outlook so writes a link whose address is a bare
         * number) whose digits are a number of the line or of a link of the HTML; and Outlook's place of a picture it did
         * not send or blocked (PLACEHOLDERS). What is left stands as version 5 compares, or (loose: the line writes a phone
         * number, an e-mail address or a web address) word by word and number by number (wordsAndNumbers).
         */
        private boolean standsV6(String raw, boolean loose) {
            String text = TARGETS_V5.matcher(raw).replaceAll(" ");
            text = TARGETS_V6.matcher(text).replaceAll(" ");
            text = withoutPhoneTargets(text);
            text = withoutPlaceholders(text);
            if (!hasWords(text)) return true;
            int used = altlessUsed;
            if (piecesStand(text)) return true;
            altlessUsed = used;
            return loose && wordsAndNumbers(text);
        }

        /** Whether a line itself writes a phone number (7 digits or more), an e-mail address or a web address. */
        private static boolean holdsContact(String text) {
            String value = TARGETS_V6.matcher(TARGETS_V5.matcher(text).replaceAll(" ")).replaceAll(" ");
            if (ADDRESS.matcher(value).find()) return true;
            for (Num number : numbers(value)) if (number.digits() >= 7) return true;
            return false;
        }

        /** text without every target "<…>"/"[…]" that is a phone number whose digits are a number of the line or of a link. */
        private String withoutPhoneTargets(String text) {
            if (text.indexOf('<') < 0 && text.indexOf('[') < 0) return text;
            List<int[]> spans = new ArrayList<>();
            List<Num> targets = new ArrayList<>();
            Matcher target = BRACKETED.matcher(text);
            while (target.find()) {
                Num number = phoneTarget(target.group(1) != null ? target.group(1) : target.group(2));
                if (number == null) continue;
                spans.add(new int[] {target.start(), target.end()});
                targets.add(number);
            }
            if (spans.isEmpty()) return text;
            Numbers own = new Numbers();
            for (Num number : numbers(blanked(text, spans))) own.add(number);
            List<int[]> drop = new ArrayList<>();
            for (int index = 0; index < spans.size(); index++) {
                if (own.holds(targets.get(index)) || hrefNumbers.holds(targets.get(index))) drop.add(spans.get(index));
            }
            return drop.isEmpty() ? text : blanked(text, drop);
        }

        /**
         * A line with a phone number (7 digits or more), an e-mail address or a web address, word by word: every address
         * one the HTML holds (held, as version 5 compares), every number one of the HTML's text or links' targets (stands:
         * other grouping, "+32 (0) 47" as "+32 47"), and every other word of two letters or more, or with a digit, a word
         * of the HTML's text or of an alt or title. "*", "_", "~" at a word's edge and a picture's place (version 5) are no
         * words; a word of one letter ("T", "M") passes. A line without such a number or address: no (the strict rule).
         */
        private boolean wordsAndNumbers(String text) {
            String value = EDGE_MARKS.matcher(text).replaceAll(" ");
            List<int[]> spans = new ArrayList<>();
            Matcher place = PLACE.matcher(value);
            while (place.find()) if (picture(place.group(1))) spans.add(new int[] {place.start(), place.end()});
            if (!spans.isEmpty()) value = blanked(value, spans);
            boolean contact = false;
            spans = new ArrayList<>();
            Matcher address = ADDRESS.matcher(value);
            while (address.find()) {
                if (!held(address.group())) return false;
                spans.add(new int[] {address.start(), address.end()});
                contact = true;
            }
            if (!spans.isEmpty()) value = blanked(value, spans);
            spans = new ArrayList<>();
            Matcher number = NUMBER.matcher(value);
            while (number.find()) {
                for (Num part : Num.of(number.group(1) != null, number.group(2))) {
                    if (!htmlNumbers.holds(part)) return false;
                    if (part.digits() >= 7) contact = true;
                }
                spans.add(new int[] {number.start(), number.end()});
            }
            if (!contact) return false;
            if (!spans.isEmpty()) value = blanked(value, spans);
            for (String run : runs(value)) {
                int letters = 0;
                boolean digit = false;
                for (int index = 0; index < run.length(); ) {
                    int point = run.codePointAt(index);
                    index += Character.charCount(point);
                    if (Character.isLetter(point)) letters++;
                    else digit = true;
                }
                if (letters == 0) return false;
                if ((letters >= 2 || digit) && !htmlWords.contains(run)) return false;
            }
            return true;
        }

        private void prepareV6() {
            readyV6 = true;
            htmlWords.addAll(List.of(words));
            for (Element element : model.document.getAllElements()) {
                for (String attribute : new String[] {"alt", "title"}) {
                    String value = element.attr(attribute);
                    if (!value.isBlank()) htmlWords.addAll(List.of(runs(value)));
                }
            }
            StringBuilder visible = new StringBuilder();
            for (Line line : model.lines) visible.append(line.text).append('\n');
            for (Num number : numbers(visible.toString())) htmlNumbers.add(number);
            for (Element link : model.document.select("a[href]")) {
                String href = link.attr("href").strip();
                String decoded = percentDecoded(href);
                List<Num> found = numbers(withoutScheme(decoded == null ? href : decoded));
                for (Num number : found) {
                    hrefNumbers.add(number);
                    htmlNumbers.add(number);
                }
            }
        }

        /** The numbers text writes (NUMBER; "/" or "-" with spaces around parts two numbers). */
        private static List<Num> numbers(String text) {
            List<Num> out = new ArrayList<>();
            Matcher number = NUMBER.matcher(text);
            while (number.find()) out.addAll(Num.of(number.group(1) != null, number.group(2)));
            return out;
        }

        /** The number a link target's inside writes ("+32%2047%20123%2045%2067", "tel:+32 47 ..."), decoded, or null. */
        private static Num phoneTarget(String inside) {
            String value = percentDecoded(inside.strip());
            if (value == null) return null;
            value = PHONE_SCHEME.matcher(value).replaceFirst("").strip();
            if (!PHONE_ONLY.matcher(value).matches()) return null;
            int plus = value.indexOf('+');
            if (plus >= 0 && (plus != value.lastIndexOf('+') || value.substring(0, plus).chars().anyMatch(Character::isDigit))) return null;
            List<Num> found = numbers(value);
            return found.size() == 1 && found.get(0).digits() >= 7 ? found.get(0) : null;
        }
    }

    /** A number as a text writes it: its groups of digits, and (after "+" and a country code) without the trunk 0. */
    private record Num(String[] groups, String[] trunkless) {
        /** The numbers of one NUMBER match; plus: a "+" stood in front of it. */
        static List<Num> of(boolean plus, String span) {
            List<Num> out = new ArrayList<>();
            boolean first = true;
            for (String piece : BETWEEN_NUMBERS.split(span)) {
                List<String> groups = new ArrayList<>();
                Matcher digits = DIGITS.matcher(piece);
                while (digits.find()) groups.add(digits.group());
                if (groups.isEmpty()) continue;
                String[] trunkless = null;
                /* "+32 (0) 47 …", "+32 0476 …": the 0 a number takes inside its country, not after its code. */
                if (first && plus && groups.size() >= 2 && groups.get(0).length() <= 3 && groups.get(1).startsWith("0")) {
                    List<String> without = new ArrayList<>(groups);
                    String second = groups.get(1).substring(1);
                    if (second.isEmpty()) without.remove(1);
                    else without.set(1, second);
                    trunkless = without.toArray(new String[0]);
                }
                out.add(new Num(groups.toArray(new String[0]), trunkless));
                first = false;
            }
            return out;
        }

        int digits() {
            int count = 0;
            for (String group : groups) count += group.length();
            return count;
        }

        List<String> spellings() {
            return trunkless == null ? List.of(String.join("", groups)) : List.of(String.join("", groups), String.join("", trunkless));
        }

        List<String[]> groupings() {
            List<String[]> out = new ArrayList<>(2);
            out.add(groups);
            if (trunkless != null) out.add(trunkless);
            return out;
        }
    }

    /**
     * Numbers to look a number up in, by its digits, with or without the trunk 0 after a country code: as the whole of
     * one, or, at 7 digits or more, as groups of one in a row from a group's start to a group's end ("+32 470 12 34 56"
     * in "+32 4701 23456"; never inside a longer number: "0032 470 ..." does not hold "+32 470 ..."). Hashed, so a
     * look-up costs the same however many numbers the HTML has.
     */
    private static final class Numbers {
        /** The longest run of groups kept for the look-up of a part (a phone number has at most 15 digits). */
        private static final int RUN_DIGITS = 24;
        private final Set<String> wholes = new HashSet<>();
        private final Set<String> runs = new HashSet<>();

        void add(Num number) {
            for (String[] groups : number.groupings()) {
                wholes.add(String.join("", groups));
                for (int start = 0; start < groups.length; start++) {
                    StringBuilder run = new StringBuilder();
                    for (int at = start; at < groups.length && run.length() + groups[at].length() <= RUN_DIGITS; at++) {
                        run.append(groups[at]);
                        if (run.length() >= 7) runs.add(run.toString());
                    }
                }
            }
        }

        boolean holds(Num number) {
            for (String digits : number.spellings()) {
                if (wholes.contains(digits) || (digits.length() >= 7 && runs.contains(digits))) return true;
            }
            return false;
        }
    }

    /** text with every span [start, end) (in order, not overlapping) replaced by one space. */
    private static String blanked(String text, List<int[]> spans) {
        StringBuilder out = new StringBuilder(text.length());
        int from = 0;
        for (int[] span : spans) {
            out.append(text, from, span[0]).append(' ');
            from = span[1];
        }
        return out.append(text, from, text.length()).toString();
    }

    /**
     * text without Outlook's places of a picture it did not send or blocked (PLACEHOLDERS), each "[…]" or "<…>" whole;
     * version 7: also with Gmail's picture word in front ("[image: Afbeelding verwijderd door afzender.]").
     */
    private static String withoutPlaceholders(String text) {
        if (text.indexOf('[') < 0 && text.indexOf('<') < 0) return text;
        List<int[]> spans = new ArrayList<>();
        Matcher bracket = BRACKETED.matcher(text);
        while (bracket.find()) {
            String inside = bracket.group(1) != null ? bracket.group(1) : bracket.group(2);
            if (placeholder(inside)) spans.add(new int[] {bracket.start(), bracket.end()});
        }
        return spans.isEmpty() ? text : blanked(text, spans);
    }

    /** Whether inside is one of PLACEHOLDERS, also after a leading IMAGE_WORD ("image:", any case, spaces around the colon). */
    private static boolean placeholder(String inside) {
        if (PLACEHOLDERS.contains(phraseKey(inside))) return true;
        String name = inside.strip();
        Matcher word = IMAGE_WORD.matcher(name);
        return word.lookingAt() && PLACEHOLDERS.contains(phraseKey(name.substring(word.end())));
    }

    /** How a placeholder is compared: lower case, without accents, every run of other characters one space, trimmed. */
    static String phraseKey(String text) {
        String value = Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD);
        StringBuilder out = new StringBuilder(value.length());
        boolean gap = false;
        for (int index = 0; index < value.length(); ) {
            int point = value.codePointAt(index);
            index += Character.charCount(point);
            if (Character.getType(point) == Character.NON_SPACING_MARK) continue;
            if (Character.isLetterOrDigit(point)) {
                if (gap && !out.isEmpty()) out.append(' ');
                gap = false;
                out.appendCodePoint(point);
            } else {
                gap = true;
            }
        }
        return out.toString();
    }

    /** text with its %XX escapes decoded as UTF-8 (a "+" stays a plus); null when an escape is broken. */
    private static String percentDecoded(String text) {
        if (text.indexOf('%') < 0) return text;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(text.length());
        for (int index = 0; index < text.length(); ) {
            char letter = text.charAt(index);
            if (letter == '%') {
                if (index + 2 >= text.length()) return null;
                int high = Character.digit(text.charAt(index + 1), 16);
                int low = Character.digit(text.charAt(index + 2), 16);
                if (high < 0 || low < 0) return null;
                bytes.write(high * 16 + low);
                index += 3;
            } else {
                int point = text.codePointAt(index);
                bytes.writeBytes(new String(Character.toChars(point)).getBytes(StandardCharsets.UTF_8));
                index += Character.charCount(point);
            }
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /** A link's target in a plain part, as TARGETS, and also a phone number's ("<tel:+3295554410>"). */
    private static final Pattern TARGETS_V5 = Pattern.compile(
            "<(?:https?://|mailto:|tel:)[^>\\s]{0,500}>|\\[(?:mailto:|cid:|tel:|https?://)[^\\]\\s]{0,500}]|\\bmailto:",
            Pattern.CASE_INSENSITIVE);
    /** A bracketed name, a possible picture's place. */
    private static final Pattern PLACE = Pattern.compile("\\[([^\\[\\]\\r\\n]{1,300})]");
    /** Gmail's word in front of a picture's name in its plain part ("[image: logo.png]"). */
    private static final Pattern IMAGE_WORD = Pattern.compile("image\\s*:\\s*", Pattern.CASE_INSENSITIVE);
    /**
     * An e-mail address, a web address, or a phone number (its digits counted by Rendered.held). An address starts
     * where its characters start (the look-behind keeps a long word from being tried at each of its letters).
     */
    private static final Pattern CONTACT = Pattern.compile(
            "(?<![\\p{L}\\p{N}._%+'-])[\\p{L}\\p{N}][\\p{L}\\p{N}._%+'-]*@[\\p{L}\\p{N}-]+(?:\\.[\\p{L}\\p{N}-]+)+"
                    + "|(?:https?://|www\\.)[^\\s<>\\[\\]\"]+"
                    + "|(?<![\\p{L}\\p{N}])\\+?\\(?\\d[\\d ().\\-/]{4,}\\d(?![\\p{L}\\p{N}])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SCHEME = Pattern.compile("^(?:mailto:|tel:|callto:|https?://|//)", Pattern.CASE_INSENSITIVE);
    /** "*", "_" or "~" at the edge of a word: a plain part's bold, underline or strike-through. */
    private static final Pattern EDGE_MARKS = Pattern.compile("(?<![\\p{L}\\p{N}])[*_~]+|[*_~]+(?![\\p{L}\\p{N}])");

    /* Version 6. */
    /** A link's target to a call program: Outlook writes "Bel ons<callto:+32…>", "<sip:…>", "<skype:naam?call>". */
    private static final Pattern TARGETS_V6 = Pattern.compile(
            "<(?:callto:|sip:|skype:)[^>\\s]{0,500}>|\\[(?:callto:|sip:|skype:)[^\\]\\s]{0,500}]", Pattern.CASE_INSENSITIVE);
    /** Something in brackets, "[…]" or "<…>", on one line: a possible link target or placeholder. */
    private static final Pattern BRACKETED = Pattern.compile("\\[([^\\[\\]\\r\\n]{1,300})]|<([^<>\\r\\n]{1,300})>");
    /** An e-mail address or a web address (CONTACT without the phone number). */
    private static final Pattern ADDRESS = Pattern.compile(
            "(?<![\\p{L}\\p{N}._%+'-])[\\p{L}\\p{N}][\\p{L}\\p{N}._%+'-]*@[\\p{L}\\p{N}-]+(?:\\.[\\p{L}\\p{N}-]+)+"
                    + "|(?:https?://|www\\.)[^\\s<>\\[\\]\"]+",
            Pattern.CASE_INSENSITIVE);
    /**
     * A number: digits with spaces, brackets, dots, dashes or slashes between them, a "+" (and a space) in front, never
     * part of a word. Possessive, so linear.
     */
    private static final Pattern NUMBER = Pattern.compile("(?<![\\p{L}\\p{N}])(\\+ ?)?(\\d(?:[ ().\\-/]*+\\d)*+)(?![\\p{L}\\p{N}])");
    /** Between two numbers inside one NUMBER match: "/" or "-" with spaces around ("09 555 44 10 / 0476 12 34 56"). */
    private static final Pattern BETWEEN_NUMBERS = Pattern.compile(" +/ *| */ +| +- +");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    /** A call program's scheme in front of a number in a link target. */
    private static final Pattern PHONE_SCHEME = Pattern.compile("^(?:tel|callto|sip):", Pattern.CASE_INSENSITIVE);
    /** A phone number as a link target writes it: "+", digits, spaces, brackets, dots and dashes only. */
    private static final Pattern PHONE_ONLY = Pattern.compile("[+\\d ().\\-]+");
    /**
     * Outlook's place of a picture it did not send ("Image removed by sender.") or blocked, as its localised builds
     * write it, compared as phraseKey does (no case, no accents, no punctuation). In the nine languages of the mail app
     * for the picture taken out; the blocked picture's wording in English only (the other languages' wording is not
     * known here: such a line keeps the mail whole, as before).
     */
    private static final Set<String> PLACEHOLDERS = placeholders(
            "Afbeelding verwijderd door afzender.",
            "Image removed by sender.",
            "Image supprimée par l'expéditeur.",
            "Bild wurde vom Absender entfernt.",
            "Resim gönderen tarafından kaldırıldı.",
            "Imagen quitada por el remitente.",
            "Imagen eliminada por el remitente.",
            "Immagine rimossa dal mittente.",
            "Imagem removida pelo remetente.",
            "Η εικόνα καταργήθηκε από τον αποστολέα.",
            "Η εικόνα αφαιρέθηκε από τον αποστολέα.",
            "To help protect your privacy, Microsoft Office prevented automatic download of this picture from the Internet.",
            "To help protect your privacy, Outlook prevented automatic download of this picture from the Internet.",
            "Right-click here to download pictures. To help protect your privacy, Outlook prevented automatic download of"
                    + " this picture from the Internet.",
            "Right-click or tap and hold here to download pictures. To help protect your privacy, Outlook prevented"
                    + " automatic download of this picture from the Internet.");

    private static Set<String> placeholders(String... phrases) {
        Set<String> out = new HashSet<>();
        for (String phrase : phrases) out.add(phraseKey(phrase));
        return Collections.unmodifiableSet(out);
    }

    /** How Rendered compares: angle brackets as spaces, the edge marks and soft hyphens out, spaces collapsed, no list mark. */
    private static String loose(String text) {
        String value = text.replace('>', ' ').replace('<', ' ').replace("­", "");
        if (value.indexOf('*') >= 0 || value.indexOf('_') >= 0 || value.indexOf('~') >= 0) {
            value = EDGE_MARKS.matcher(value).replaceAll("");
        }
        return LIST_MARK.matcher(flat(value)).replaceFirst("");
    }

    private static String nullToEmpty(String text) {
        return text == null ? "" : text;
    }

    /* ================================================================== the whole mail */

    /**
     * INTERLEAVED or WHOLE: nothing is taken off. bodyText is the plain part when there is one (as before round 9);
     * ownText the HTML's text (with "> " in front of quoted lines when the writer answered between them), else the plain
     * part. The HTML stays as it came.
     */
    static Result whole(String html, String plain, State state, String problem) {
        return whole(html, plain, state, problem, null);
    }

    /** As above; missed: the line the check could not place, for the log (Result.missed). */
    static Result whole(String html, String plain, State state, String problem, String missed) {
        String cleanPlain = plain == null || plain.isBlank() ? null : MailHtml.trimBlank(plain);
        String ownText = null;
        boolean rich = false;
        if (html != null && !html.isBlank()) {
            Html model = read(html);
            if (model.hasText()) {
                ownText = state == State.INTERLEAVED ? renderQuoted(model.lines, 0) : render(model.lines, MailSignature.Found.NONE, false);
            }
            rich = rich(model, 0, Integer.MAX_VALUE, null);
        }
        if (ownText == null || ownText.isEmpty()) ownText = cleanPlain == null ? "" : cleanPlain;
        String bodyText = cleanPlain != null ? cleanPlain : ownText;
        return new Result(state, html, bodyText.isEmpty() ? null : bodyText, null, false, ownText, null, null, rich, List.of(),
                problem, problem == null ? null : missed);
    }

    /* ================================================================== for the log: shapes, never words */

    /** The marks a line's shape keeps as they are; every other character that is no letter, digit or space is "?". */
    private static final String SHAPE_MARKS = ".,:;!?()[]<>/@-_'\"&|=+*#%";

    /**
     * A line's shape for a log line (version 4): every letter "a" (upper case "A"), every digit "9", white space one
     * space, the marks of SHAPE_MARKS as they are, anything else "?"; at most 40 characters. No letter or digit of the
     * mail survives it.
     */
    static String shape(String text) {
        StringBuilder out = new StringBuilder(40);
        String value = text == null ? "" : text.strip();
        int index = 0;
        while (index < value.length() && out.length() < 40) {
            int point = value.codePointAt(index);
            index += Character.charCount(point);
            char mark;
            if (Character.isLetter(point)) mark = Character.isUpperCase(point) || Character.isTitleCase(point) ? 'A' : 'a';
            else if (Character.isDigit(point)) mark = '9';
            else if (Character.isWhitespace(point) || Character.isSpaceChar(point)) mark = ' ';
            else if (point < 0x80 && SHAPE_MARKS.indexOf(point) >= 0) mark = (char) point;
            else mark = '?';
            if (mark == ' ' && (out.isEmpty() || out.charAt(out.length() - 1) == ' ')) continue;
            out.append(mark);
        }
        return out.toString().strip();
    }

    /** The mail programs whose marks an HTML body carries (names of this list only, for the log). */
    private static final List<String> CLIENT_MARKS = List.of("MsoNormal", "WordSection1", "divRplyFwdMsg", "appendonsend",
            "OutlookMessageHeader", "OLK_SRC_BODY_SECTION", "ms-outlook-mobile", "elementToProof", "divtagdefaultwrapper",
            "gmail_quote", "gmail_attr", "gmail_signature", "Apple-interchange-newline", "AppleOriginalContents",
            "AppleMailSignature", "moz-cite-prefix", "moz-signature", "moz-forward-container", "yahoo_quoted",
            "protonmail_quote", "zmail_extra", "isReplyContent", "divNeteaseMailCard");

    /** The client marks of CLIENT_MARKS an HTML body holds, separated by spaces; "no html" or "none". */
    static String clients(String html) {
        if (html == null || html.isBlank()) return "no html";
        StringBuilder out = new StringBuilder();
        for (String mark : CLIENT_MARKS) {
            if (!html.contains(mark)) continue;
            if (!out.isEmpty()) out.append(' ');
            out.append(mark);
        }
        return out.isEmpty() ? "none" : out.toString();
    }

    /**
     * D8: the own part (lines [from, limit)), outside its signature, holds a table with two rows of two cells with text,
     * a picture that is not a small one, or two links drawn as buttons: the bubble cannot show it as text.
     */
    static boolean rich(Html model, int from, int limit, MailSignature.Found found) {
        if (model == null) return false;
        Set<Element> signature = Collections.newSetFromMap(new IdentityHashMap<>());
        if (found != null && found.box() != null) signature.addAll(found.box().element().getAllElements());
        int signatureStart = found == null || found.signatureStart() < 0 ? Integer.MAX_VALUE : found.signatureStart();
        int buttons = 0;
        for (Element element : model.document.body().getAllElements()) {
            Integer line = model.lineOf.get(element);
            if (line == null || line < from || line >= limit || signature.contains(element) || line >= signatureStart) continue;
            switch (element.tagName()) {
                case "table" -> {
                    int rows = 0;
                    for (Element row : element.select("tr")) {
                        if (row.closest("table") != element) continue;
                        int cells = 0;
                        for (Element cell : row.children()) {
                            if (("td".equals(cell.tagName()) || "th".equals(cell.tagName())) && !cell.text().isBlank()) cells++;
                        }
                        if (cells >= 2) rows++;
                    }
                    if (rows >= 2) return true;
                }
                case "img" -> {
                    if (!small(element)) return true;
                }
                case "a" -> {
                    if (button(element) && ++buttons >= 2) return true;
                }
                default -> { }
            }
        }
        return false;
    }

    /* ================================================================== text helpers */

    /** The lines as text: the signature and footer of found left out, blank lines in a row one, no blank at either end. */
    static String render(List<Line> lines, MailSignature.Found found, boolean marks) {
        StringBuilder out = new StringBuilder();
        int blanks = 0;
        boolean started = false;
        for (int index = 0; index < lines.size(); index++) {
            if (found.drops(index)) continue;
            Line line = lines.get(index);
            if (line.text.isBlank()) {
                if (started) blanks++;
                continue;
            }
            if (started) out.append(blanks > 0 ? "\n\n" : "\n");
            out.append(line.text);
            started = true;
            blanks = 0;
        }
        return out.toString();
    }

    private static String renderLines(List<Line> lines) {
        return lines.isEmpty() ? null : render(lines, MailSignature.Found.NONE, false);
    }

    /** Quoted lines with "> " in front for each level deeper than base (the text of an HTML quote, for quotedText). */
    static String renderQuoted(List<Line> lines, int base) {
        StringBuilder out = new StringBuilder();
        int blanks = 0;
        boolean started = false;
        for (Line line : lines) {
            if (line.text.isBlank()) {
                if (started) blanks++;
                continue;
            }
            if (started) out.append(blanks > 0 ? "\n\n" : "\n");
            out.append("> ".repeat(Math.max(0, line.depth - base))).append(line.text);
            started = true;
            blanks = 0;
        }
        return out.toString();
    }

    private static String joinTexts(String first, String second) {
        if (first == null || first.isBlank()) return second;
        if (second == null || second.isBlank()) return first;
        return first + "\n\n" + second;
    }

    private static String blankToNull(String text) {
        return text == null || text.isBlank() ? null : text;
    }

    /** At most max characters, ending on a whole line or word where that loses little. */
    private static String cutText(String text, int max) {
        if (text.length() <= max) return text;
        int end = max;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        int line = text.lastIndexOf('\n', end);
        if (line > max * 3 / 4) end = line;
        return text.substring(0, end).stripTrailing();
    }

    /** Words in it (letters or digits), not only punctuation. */
    static boolean hasWords(String text) {
        if (text == null) return false;
        for (int index = 0; index < text.length(); ) {
            int point = text.codePointAt(index);
            if (Character.isLetterOrDigit(point)) return true;
            index += Character.charCount(point);
        }
        return false;
    }

    /**
     * How the "nothing lost" check compares lines: quote marks and angle brackets as spaces, spaces collapsed, a list
     * mark in front left out (the HTML's "• " is the plain part's "- ").
     */
    private static String checkFlat(String text) {
        String value = text.replace('>', ' ').replace('<', ' ');
        if (value.indexOf('*') >= 0 || value.indexOf('_') >= 0) value = EMPHASIS.matcher(value).replaceAll("");
        return LIST_MARK.matcher(flat(value)).replaceFirst("");
    }

    /**
     * A star or underscore that wraps a word: how Gmail and Thunderbird write bold or underlined text in their plain
     * part ("> *Van:* Enrosed Verkoop", "Van: *Jan Janssens* <jan@…>", "_morgen_"). Markup, no word: the D10 checks
     * compare the HTML's "Van: Enrosed Verkoop" and the plain part's "*Van:* Enrosed Verkoop" as one line (review F2).
     * A star between two words or numbers ("5*3", "jan_janssens@…") stays.
     */
    private static final Pattern EMPHASIS = Pattern.compile(
            "(?<![\\p{L}\\p{N}*_])[*_](?=[^\\s*_])|(?<=[^\\s*_])[*_](?![\\p{L}\\p{N}*_])");

    private static final Pattern LIST_MARK = Pattern.compile("^(?:[•\\-*·◦▪]|\\d{1,4}[.)])\\s+");

    /** Spaces (also no-break and zero-width ones) collapsed, stripped. */
    static String flat(String text) {
        if (text == null) return "";
        return ZERO_WIDTH.matcher(text).replaceAll("").replace('\u00a0', ' ').replace('\u202f', ' ').replaceAll("\\s+", " ").strip();
    }

    /** Lower case, letters and digits only: how a line is compared between the HTML and the plain part. */
    static String compact(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); ) {
            int point = text.codePointAt(index);
            if (Character.isLetterOrDigit(point)) out.appendCodePoint(Character.toLowerCase(point));
            index += Character.charCount(point);
        }
        return out.toString();
    }

    /** What to look for in the other part: the compact text of the first line at or after index with six characters or more. */
    private static String needle(List<Line> lines, int index) {
        for (int at = index; at < lines.size() && at < index + 8; at++) {
            String compact = compact(lines.get(at).text);
            if (compact.length() >= 6) return compact.length() > 60 ? compact.substring(0, 60) : compact;
        }
        return null;
    }

    /** Whether the text from line index on (up to three lines, a wrapped line joined) starts with needle. */
    private static boolean startsWithAt(List<Line> lines, int index, String needle) {
        String first = compact(lines.get(index).text);
        if (first.isEmpty() || !(needle.startsWith(first) || first.startsWith(needle))) return false;
        StringBuilder joined = new StringBuilder(first);
        for (int at = index + 1; at < lines.size() && at < index + 4 && joined.length() < needle.length(); at++) {
            if (lines.get(at).blank()) break;
            joined.append(compact(lines.get(at).text));
        }
        return joined.toString().startsWith(needle);
    }

    /* ================================================================== DOM helpers */

    /** The element a node stands in, or null. */
    private static Element parentOf(Node node) {
        return node.parentNode() instanceof Element element ? element : null;
    }

    /** Up to the outermost ancestor that starts where node starts (nothing with content before it inside). */
    private static Node raise(Node node, Element body) {
        Node current = node;
        while (true) {
            Element parent = parentOf(current);
            if (parent == null || parent == body || contentBefore(current)) return current;
            current = parent;
        }
    }

    /** Whether a sibling before node holds text or a picture (an hr or a blank does not count). */
    private static boolean contentBefore(Node node) {
        for (Node sibling = node.previousSibling(); sibling != null; sibling = sibling.previousSibling()) {
            if (content(sibling)) return true;
        }
        return false;
    }

    private static boolean content(List<Node> nodes) {
        for (Node node : nodes) {
            if (node instanceof Element) return true;
            if (node instanceof TextNode text && !blankText(text.getWholeText())) return true;
        }
        return false;
    }

    private static boolean content(Node node) {
        if (node instanceof TextNode text) return !blankText(text.getWholeText());
        if (node instanceof Element element) {
            if ("img".equals(element.tagName())) return true;
            if (!blankText(element.text())) return true;
            return !element.select("img, table, iframe").isEmpty();
        }
        return false;
    }

    private static boolean blankText(String text) {
        return ZERO_WIDTH.matcher(text).replaceAll("").replace('\u00a0', ' ').isBlank();
    }

    private static Node previousNonBlank(Node node) {
        for (Node sibling = node.previousSibling(); sibling != null; sibling = sibling.previousSibling()) {
            if (sibling instanceof TextNode text && blankText(text.getWholeText())) continue;
            return sibling;
        }
        return null;
    }

    /** An hr, or a block that holds nothing but an hr. */
    private static boolean ruleOnly(Element element) {
        if ("hr".equals(element.tagName())) return true;
        return blankText(element.text()) && !element.select("hr").isEmpty() && element.select("img, table").isEmpty();
    }

    /**
     * Blank nodes right before the wrapper go (they would stand as an empty block above the folded part), as before.
     * When the writer's last line is text in the same element (the rest starts after a line break inside one paragraph
     * or one div), one line break stays (review F4): without it the rest's first line runs on from the writer's last
     * line once the wrapper is taken off again (MailChain.unmarked, the clean pass of a later version: "Griet-----Original
     * Message-----", "GrietVan: …", "GrietOp … schreef …:"), and that split no longer sees where the rest starts. A line
     * break at the end of a line, before a folded or a block wrapper, adds no empty line.
     */
    private static void trimBefore(Element wrapper) {
        boolean broke = false;
        Node previous = wrapper.previousSibling();
        while (previous != null) {
            if (blankNode(previous)) {
                broke |= breaks(previous);
                Node earlier = previous.previousSibling();
                previous.remove();
                previous = earlier;
                continue;
            }
            if (previous instanceof Element element) broke |= trimTrailing(element, 0);
            break;
        }
        if (broke && previous != null && endsInline(previous, 0)) wrapper.before(new Element("br"));
    }

    /** True when a line break was among what went. */
    private static boolean trimTrailing(Element element, int depth) {
        if (depth > 20) return false;
        boolean broke = false;
        Node last = element.childNodeSize() == 0 ? null : element.childNode(element.childNodeSize() - 1);
        while (last != null) {
            if (blankNode(last)) {
                broke |= breaks(last);
                last.remove();
                last = element.childNodeSize() == 0 ? null : element.childNode(element.childNodeSize() - 1);
                continue;
            }
            if (last instanceof Element child && !"table".equals(child.tagName())) broke |= trimTrailing(child, depth + 1);
            break;
        }
        return broke;
    }

    /** A br, or a blank element that holds one. */
    private static boolean breaks(Node node) {
        if (!(node instanceof Element element)) return false;
        return "br".equals(element.tagName()) || !element.select("br").isEmpty();
    }

    /**
     * Whether a node ends without ending its line: text, or an element that is no block (BLOCKS) and whose last content
     * does not end in a block either ("<span><div>Griet</div></span>" ends its line by itself).
     */
    private static boolean endsInline(Node node, int depth) {
        if (node instanceof TextNode) return true;
        if (!(node instanceof Element element) || BLOCKS.contains(element.tagName())) return false;
        if (depth > 20) return true;
        for (int index = element.childNodeSize() - 1; index >= 0; index--) {
            Node child = element.childNode(index);
            if (child instanceof TextNode text && blankText(text.getWholeText())) continue;
            return endsInline(child, depth + 1);
        }
        return true;
    }

    private static boolean blankNode(Node node) {
        if (node instanceof TextNode text) return blankText(text.getWholeText());
        if (!(node instanceof Element element)) return false;
        String tag = element.tagName();
        if ("br".equals(tag)) return true;
        if (!Set.of("div", "p", "span", "font", "b", "i", "u", "strong", "em").contains(tag)) return false;
        if (element.hasAttr(MailHtml.SIGNATURE_ATTRIBUTE) || element.hasAttr(MailHtml.FOOTER_ATTRIBUTE)) return false;
        return blankText(element.text()) && element.select("img, hr, table, iframe").isEmpty();
    }

    /** A picture of at most 64 by 64 pixels by its attributes or style (an icon, a tracking pixel). */
    private static boolean small(Element image) {
        int width = pixels(image.attr("width"), image.attr("style"), "width");
        int height = pixels(image.attr("height"), image.attr("style"), "height");
        return width > 0 && height > 0 && width <= 64 && height <= 64;
    }

    private static int pixels(String attribute, String style, String name) {
        String value = attribute == null ? "" : attribute.strip();
        if (value.isEmpty() && style != null) {
            Matcher matcher = Pattern.compile("(?<![-\\w])" + name + "\\s*:\\s*(\\d{1,5})\\s*px", Pattern.CASE_INSENSITIVE)
                    .matcher(style.length() > 2_000 ? style.substring(0, 2_000) : style);
            if (matcher.find()) value = matcher.group(1);
        }
        value = value.replace("px", "").strip();
        if (!value.matches("\\d{1,5}")) return -1;
        return Integer.parseInt(value);
    }

    /** A link drawn as a button: a background or a border on it, or a coloured cell around it. */
    private static boolean button(Element link) {
        String style = link.attr("style").toLowerCase(Locale.ROOT);
        if (style.contains("background") || (style.contains("border") && !style.contains("border:none")
                && !style.contains("border: none")) || style.contains("padding")) return true;
        Element parent = link.parent();
        for (int up = 0; up < 2 && parent != null; up++, parent = parent.parent()) {
            if (("td".equals(parent.tagName()) || "th".equals(parent.tagName()))
                    && (parent.hasAttr("bgcolor") || parent.attr("style").toLowerCase(Locale.ROOT).contains("background"))) return true;
        }
        return false;
    }
}
