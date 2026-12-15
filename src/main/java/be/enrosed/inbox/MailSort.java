package be.enrosed.inbox;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which category ONE incoming mail belongs to, by plain rules on what is stored (no service, no database): the one place
 * the web app and the native app both read (before: list/mail-priority.ts and MailPriority.swift, each on the last mail
 * of a chat). Hints for a person, never an authorisation to pay. A change of a rule raises VERSION: MailSortPass then
 * sorts the stored mail again.
 */
public final class MailSort {
    private MailSort() {}

    public static final int VERSION = 2;

    public static final String TICA = "tica";
    public static final String ESTA = "esta";
    public static final String CONTAINERS = "containers";

    /** bill: 0 none, 1 it asks for money in words, 2 it carries the invoice itself. ask: 0 none, 1 words of a buyer, 2 asks to buy. */
    public static final int ASKS = 1;
    public static final int DOCUMENT = 2;

    /**
     * text: the writer's own words (ChatClean.readable), else Gmail's first words. files: names of the real attachments
     * (empty while the body was not read; hasFiles then says whether there are any). ours: a sales document of our own is
     * named in the subject.
     */
    public record Mail(String fromName, String fromEmail, String subject, String text, List<String> files, boolean hasFiles,
                       boolean automated, boolean ours) {}

    /** topics: tica, esta, containers. reference: the invoice's number when exactly one is named. amount: as written, when exactly one is. */
    public record Sorted(Set<String> topics, int bill, int ask, boolean reminder, String reference, String amount) {
        /** The column: each word between spaces, "" for none, so LIKE '% esta %' finds one. */
        public String words() {
            return topics.isEmpty() ? "" : " " + String.join(" ", topics) + " ";
        }
    }

    private static final int MAX_CHARS = 6_000;

    private static Pattern words(String alternatives) {
        return Pattern.compile("(?<![\\p{L}\\p{N}])(?:" + alternatives + ")(?![\\p{L}\\p{N}])", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    private static final String INVOICE = "(?:e-?|pro[ -]?forma ?|\\p{L}{2,14})?factu(?:ur|ren)"
            + "|(?:pro[ -]?forma )?invoices?|factures?|(?:ab)?rechnung(?:en)?|fattura|factura|fatura|pro[ -]?forma";
    private static final Pattern REPLY = Pattern.compile("^\\s*(?:re|aw|antw|sv|r|r[ée]f)\\s*(?:\\[\\d+])?\\s*:", Pattern.CASE_INSENSITIVE);
    private static final Pattern MARKS = Pattern.compile("^(?:\\s*(?:re|aw|antw|sv|r|r[ée]f|fw|fwd|wg|tr|rv|doorst\\.?)\\s*(?:\\[\\d+])?\\s*:)+\\s*", Pattern.CASE_INSENSITIVE);

    /* ---- whose mail it is, and containers (mail-priority.ts) ---- */
    private static final Pattern TICA_WHO = words("tica(?:trendstrade)?");
    private static final Pattern ESTA_WHO = words("esta(?:trans(?:port)?|logistics|shipping)?");
    private static final Pattern ESTA_NAMED = Pattern.compile("(?<![\\p{L}\\p{N}])ESTA(?![\\p{L}\\p{N}])|(?i:\\besta[\\s-]+(?:logistics|transport|ref))");
    private static final Pattern CONTAINER = words("containers?|b/l|bill of lading|fcl|lcl|packing list|paklijst|telex release|arrival notice|[a-z]{3}[ujz][ -]?\\d{6}[ -]?\\d");

    /* ---- payments ---- */
    private static final Pattern NAMES_INVOICE = words(INVOICE);
    /** "Invoice 26600123", "Factuur nr. F-2026/118", "uw factuur", "your invoice". */
    private static final Pattern INVOICE_LINE = words("(?:" + INVOICE + ")[^\\d\\n]{0,24}[\\p{L}]{0,6}[-/ ]?\\d[\\d./-]{2,}|(?:uw|je|jouw|jullie|your|votre|ihre) (?:\\p{L}+ ){0,2}(?:" + INVOICE + ")");
    private static final Pattern ANNOUNCED = words("(?:attached|enclosed|herewith|bijgevoegd|bijgesloten|bijlage|hierbij|hiermee|ci-joint|en annexe|anbei|im anhang|find)[^.!?\\n]{0,60}(?:" + INVOICE + ")"
            + "|(?:" + INVOICE + ")[^.!?\\n]{0,40}(?:attached|enclosed|bijgevoegd|in (?:de )?bijlage|ci-jointe?|im anhang)");
    private static final Pattern REMINDER = words("betal(?:ings|)herinnering|betaalherinnering|aanmaning|ingebrekestelling|(?:herinnering|reminder|rappel)[^.!?\\n]{0,30}(?:" + INVOICE + "|payment|betaling|paiement)"
            + "|(?:nog geen|geen) betaling [^.!?\\n]{0,60}(?:ontvangen|ontvangst|binnen)|nog (?:niet|steeds niet) (?:betaald|voldaan)|wanneer [^.!?\\n]{0,40}(?:betaald|voldaan|betaling)"
            + "|(?:not|n't) (?:yet )?received [^.!?\\n]{0,40}payment|(?:still|remains?) (?:unpaid|outstanding)|noch (?:nicht|keine[nr]?) [^.!?\\n]{0,50}(?:bezahlt|beglichen|zahlung|eingegangen)|pas encore re[çc]u [^.!?\\n]{0,40}(?:paiement|r[èe]glement)"
            + "|payment reminder|overdue|achterstallig\\p{L}*|rappel de paiement|zahlungserinnerung|mahnung");
    private static final Pattern PAY_US = words("betaalverzoek|betaalbericht|aanslagbiljet|premienota|te betalen ?:|(?:u|jullie) (?:moet|moeten|dient|dienen) [^!?\\n]{0,50}(?:te )?betalen"
            + "|you (?:must|need to|have to) pay|vous devez (?:r[ée]gler|payer)|sie m[üu]ssen [^!?\\n]{0,50}(?:be)?zahlen|openstaande? (?:saldo|bedrag|post(?:en)?|factu(?:ur|ren))|te betalen (?:v[oó]+r|binnen|bedrag|uiterlijk|op)"
            + "|(?:gelieve|graag|verzoek\\p{L}*|vragen)[^.!?\\n]{0,70}(?:te betalen|te voldoen|over te (?:maken|schrijven)|overmaken|betaling (?:van|binnen|uit))"
            + "|due (?:for payment|within|on|by)|payment (?:request|is due|due)|(?:amount|balance|total) due|please (?:pay|arrange|make|transfer|proceed with|settle)[^.!?\\n]{0,40}(?:payment|deposit|balance|invoice|amount)"
            + "|pay (?:the|your) (?:deposit|balance|invoice)|(?:deposit|balance|30%|70%) (?:payment|invoice)[^.!?\\n]{0,40}(?:due|needed|required|before|so (?:that )?we)"
            + "|(?:aanbetaling|voorschot)[^.!?\\n]{0,50}(?:overmaken|betalen|voldoen|ontvangen we graag|nodig)|merci de (?:r[ée]gler|payer|proc[ée]der au paiement)|[àa] r[ée]gler|demande de paiement"
            + "|zahlbar|f[äa]llig|zahlungsaufforderung|bitte [^.!?\\n]{0,40}(?:[üu]berweisen|begleichen)");
    private static final Pattern CREDIT = words("credit[ -]*(?:nota|note|memo|factuur)\\p{L}*|kredietnota\\p{L}*|note de cr[ée]dit|avoir n[°ºo]|gutschrift");
    /** Money that already moved: a receipt, a confirmation, a direct debit. Not something to pay. */
    private static final Pattern PAID = words("(?:payment|order|your) receipt|receipt (?:from|for)|kwitantie|ontvangstbewijs|betaal(?:bevestiging|bewijs)|(?:we hebben |wij hebben )?(?:je|uw|jouw) betaling (?:is |goed |hebben )?(?:ontvangen|gelukt|geslaagd|verwerkt)"
            + "|betaling (?:is )?(?:ontvangen|gelukt|geslaagd)|(?<!(?:once|after|upon|when|until|zodra|nadat|na|send us the|stuur ons de|send the) )payment (?:received|confirmation|successful|was successful|has been received)|thank(?:s| you) for your payment|bedankt voor (?:je|uw) betaling|invoice (?:is |was |has been )?paid|factuur (?:is|werd) (?:al |reeds |intussen )?(?:betaald|voldaan)|factuur reeds (?:betaald|voldaan)"
            + "|(?:is|werd|wordt) (?:al )?automatisch (?:betaald|afgeschreven|ge[ïi]nd|ge[ïi]ncasseerd)|automatische incasso|via domicili[ëe]ring|direct debit|(?:will be|was|has been) (?:automatically )?charged|nothing (?:to pay|is due)|geen betaling nodig|payout|uitbetaling|re[çc]u de paiement|zahlungsbest[äa]tigung|zahlungseingang");
    /** The sender takes the money himself. Said as a fact: an offer to set it up ("betaal via automatische incasso", "als u ...") is no such word. */
    private static final Pattern COLLECTED = words("(?:wordt|worden|zal|zullen|is|werd) [^.!?\\n]{0,60}automatisch [^.!?\\n]{0,50}(?:afgeschreven|ge[ïi]ncasseerd|ge[ïi]nd)"
            + "|(?:will be|is|was|has been) (?:automatically (?:charged|collected|debited)|(?:charged|collected|debited) automatically)|sera (?:automatiquement )?pr[ée]lev[ée]e? (?:automatiquement )?|wird [^.!?\\n]{0,40}automatisch [^.!?\\n]{0,40}(?:abgebucht|eingezogen)");
    private static final Pattern CONDITION = words("als|indien|wanneer|tenzij|if|unless|when|si|wenn|falls");
    /** Reading matter about invoices, no invoice. */
    private static final Pattern READING = words("tips?|webinar|nieuwsbrief|newsletter|blog|whitepaper|e-?facturatie|e-?invoicing");
    /** They ask us for an invoice, or customs asks for our resale invoices. */
    private static final Pattern WANTS_OURS = words("factuur(?:aanvraag|verzoek)|doorlever(?:ings)?[ -]?factu(?:ur|ren)|doorverkoop[ -]?factu(?:ur|ren)"
            + "|(?:kun|kunt|kunnen|kan|zou|zouden|willen|mogen|stuur|vraag|ontvang\\p{L}*|bezorg)[^.!?\\n]{0,50}factu(?:ur|ren)[^.!?\\n]{0,20}(?:ontvangen|opsturen|sturen|bezorgen|mailen|krijgen)"
            + "|(?:send|provide|issue)(?: us| me)? (?:a|an|the|your) (?:\\p{L}+ )?invoice|need (?:a|an|the|your) (?:\\p{L}+ )?invoice");
    /** A supplier's set of shipping papers: for customs and the forwarder, no request to pay by itself. */
    private static final Pattern SHIP_PAPERS = words("commercial invoice|packing list|paklijst|bill of lading|sea waybill|telex release|arrival notice|certificate of origin");
    /** Sent for information only, or a carrier's invoice passed on for customs: nothing to pay by itself. */
    private static final String INFO = "ter info(?:rmatie)?|for (?:your )?info(?:rmation)?|fyi|pour info(?:rmation)?|zur (?:info(?:rmation)?|kenntnis)";
    private static final Pattern FOR_INFO = words(INFO + "|doorlever(?:ings)?[ -]?factu(?:ur|ren)");
    /** In the text only in the sentence that names the invoice ("FYI: our office is closed" is no such word). */
    private static final Pattern FOR_INFO_TEXT = words("(?:" + INFO + ")[^.!?\\n]{0,60}(?:" + INVOICE + ")|(?:" + INVOICE + ")[^.!?\\n]{0,60}(?:" + INFO + ")"
            + "|doorlever(?:ings)?[ -]?factu(?:ur|ren)");
    private static final Pattern INVOICE_FILE = Pattern.compile("(?:factu(?:ur|ren|re)|facture|invoice|rechnung|fattura|fatura|pro[ _-]?forma|(?<![a-z])inv[ _-]?\\d)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAPER = Pattern.compile("\\.(?:pdf|xml|docx?|xlsx?|jpe?g|png|heic|zip)$", Pattern.CASE_INSENSITIVE);

    /* ---- sales chances (mail-priority.ts), plus: who offers us something is no buyer ---- */
    private static final Pattern BUYING = words("offerteaanvraag|prijsaanvraag|request for (?:a )?(?:quote|quotation)|rfq|(?:please|could you|can you|kindly) (?:\\p{L}+ )?(?:send|provide|quote|share)[^.!?\\n]{0,50}(?:quote|quotation|catalogue|catalog|price ?list|prices|offer)"
            + "|(?:wij|we|ik) (?:willen|wil|zouden|zou) (?:graag )?[^.!?\\n]{0,60}(?:bestellen|inkopen|afnemen|verkopen)|(?:graag|kunt u|kan je|kunnen jullie)[^.!?\\n]{0,60}(?:offerte|prijsopgave|prijslijst|prijzen|catalogus)|interested in (?:buying|ordering|your products|becoming)|demande de devis|devis pour");
    private static final Pattern BUYER_WORDS = words("offerte|prijs(?:lijst|opgave|info)?|interesse|reseller|wholesale|quote|quotation|catalog(?:ue|us)?|verdeler|revendeur|devis|wederverkoper|inkoopprijzen|dealer|tarifs?");
    private static final Pattern PROMOTION = words("new arrivals?|our latest collection|we (?:are (?:a |an )?(?:\\p{L}+ ){0,2}|specialize in (?:\\p{L}+ ){0,2})(?:manufacturer|factory|supplier)|nieuwsbrief|unsubscribe|uitschrijven|onze nieuwe collectie");
    private static final Pattern OFFERS_US = words("(?:hierbij|bijgevoegd|in (?:de )?bijlage|attached|find|anbei|ci-joint)[^.!?\\n]{0,40}(?:onze|our|unser\\p{L}*|notre) (?:\\p{L}+ )?(?:offerte|quotation|quote|offer|prijsopgave|angebot|devis|rates?|tarieven)|(?:in (?:de )?bijlage|bijgaand|hierbij|attached)[^.!?\\n]{0,30}(?:uw|je|jullie|your) (?:offerte|prijsopgave|quote|quotation)|(?:interesse|interest) in (?:onze|ons|our)|our (?:best )?(?:rates?|offer|quotation|quote) (?:is|for|to)|wij bieden u|leverancier .{0,55}(?:meldt|presenteert|biedt|introduceert|promoot)");

    public static Sorted sort(Mail mail) {
        String subject = clean(mail.subject(), 500);
        boolean reply = REPLY.matcher(subject).find();
        String head = MARKS.matcher(subject).replaceFirst("");
        String text = clean(mail.text(), MAX_CHARS);
        List<String> files = new ArrayList<>();
        for (String name : mail.files() == null ? List.<String>of() : mail.files()) {
            if (name != null && PAPER.matcher(name.strip()).find()) files.add(name.strip().replace('_', ' '));
        }
        boolean withFiles = mail.hasFiles() || !files.isEmpty();
        String names = String.join("\n", files);
        String domain = mail.fromEmail() == null ? "" : mail.fromEmail().substring(mail.fromEmail().indexOf('@') + 1);
        String who = (mail.fromName() == null ? "" : mail.fromName()) + " " + domain;

        Set<String> topics = new LinkedHashSet<>();
        if (found(TICA_WHO, who + " " + head)) topics.add(TICA);
        if (found(ESTA_WHO, who) || ESTA_NAMED.matcher(head).find()) topics.add(ESTA);
        boolean sender = !topics.isEmpty();
        if (found(CONTAINER, head + "\n" + names + "\n" + text)) topics.add(CONTAINERS);

        boolean reminder = (!reply && found(REMINDER, head)) || found(REMINDER, text);
        boolean asksUs = found(PAY_US, text) || (!reply && found(PAY_US, head));
        boolean invoiceFile = files.stream().anyMatch(name -> INVOICE_FILE.matcher(name).find() && !found(CREDIT, name) && !found(SHIP_PAPERS, name));
        boolean line = !reply && found(INVOICE_LINE, head);
        boolean headed = !reply && withFiles && found(NAMES_INVOICE, head) && !found(SHIP_PAPERS, head);
        boolean announced = withFiles && found(ANNOUNCED, text) && !found(SHIP_PAPERS, text);
        int bill = 0;
        if (invoiceFile || headed || (line && withFiles) || announced) bill = DOCUMENT;
        else if (line || reminder || asksUs) bill = ASKS;
        String reference = bill == 0 ? null : reference(head, names, text);
        if (bill > 0) {
            /* Words in the text never beat an invoice file or a request to pay; our own number only drops a mail about it. */
            boolean out = ((found(CREDIT, head) || files.stream().anyMatch(name -> found(CREDIT, name))) && !invoiceFile)
                    || (mail.ours() && (reference == null || OUR_NUMBER.matcher(reference).matches()))
                    || (!reminder && (found(PAID, head) || (!invoiceFile && !asksUs && found(PAID, text))))
                    || (!invoiceFile && !reminder && !asksUs && (found(WANTS_OURS, head) || found(WANTS_OURS, text)))
                    || (bill == ASKS && found(CREDIT, text) && !reminder)
                    || (!reminder && !asksUs && collected(text))
                    || (bill == ASKS && reference == null && !reminder && !asksUs && found(READING, head))
                    || (!reminder && !asksUs && !invoiceFile && found(SHIP_PAPERS, head + "\n" + names))
                    || (!reminder && !asksUs && (found(FOR_INFO, head + "\n" + names) || found(FOR_INFO_TEXT, text)));
            if (out) bill = 0;
        }

        int ask = 0;
        if (bill == 0 && !sender && !mail.automated()) {
            /* The subject of an answer is the first writer's: often our own "Offerteaanvraag" to a carrier. */
            String all = (reply ? "" : head + "\n") + text;
            boolean buying = found(BUYING, all);
            if (buying) ask = 2;
            else if (!topics.contains(CONTAINERS) && !found(OFFERS_US, all) && !found(PROMOTION, all) && !found(NAMES_INVOICE, all) && found(BUYER_WORDS, all)) ask = 1;
            if (ask > 0 && found(OFFERS_US, all) && (reply || !found(BUYING, head))) ask = 0;
        }
        return new Sorted(topics, bill, ask, bill > 0 && reminder, bill == 0 ? null : reference, bill == 0 ? null : amount(text));
    }

    /** A sentence says the money is taken automatically, without a condition in it. */
    private static boolean collected(String text) {
        Matcher matcher = COLLECTED.matcher(text);
        while (matcher.find()) {
            int from = matcher.start();
            while (from > 0 && ".!?\n".indexOf(text.charAt(from - 1)) < 0) from--;
            int to = matcher.end();
            while (to < text.length() && ".!?\n".indexOf(text.charAt(to)) < 0) to++;
            if (!found(CONDITION, text.substring(from, to))) return true;
        }
        return false;
    }

    private static boolean found(Pattern pattern, String text) {
        return !text.isEmpty() && pattern.matcher(text).find();
    }

    /** At most max characters, every kind of space one space, line ends kept. */
    private static String clean(String value, int max) {
        if (value == null) return "";
        String text = value.length() > max ? value.substring(0, max) : value;
        StringBuilder out = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char c = text.charAt(index);
            out.append(c == '\n' ? '\n' : Character.isWhitespace(c) || Character.isSpaceChar(c) ? ' ' : c == '’' ? '\'' : c);
        }
        return out.toString().strip();
    }

    /* ------------------------------------------------------------------ the number and the amount (mail-suggestion.ts) */

    private static final Pattern LIST = Pattern.compile("\\d{3,16} *(?:, |[;&+]| en | and | / ) *\\d{3}", Pattern.CASE_INSENSITIVE);
    private static final Pattern LABELLED = Pattern.compile("(?<![\\p{L}\\p{N}])(?:(?:\\p{L}{2,14})?factuur|invoice|rechnung|facture|factura|fattura|pro[ -]?forma(?: ?factuur| invoice)?)"
            + "(?:[ -]*(?:nr|no|num[mb]er|nummer|n[°ºo]|#)\\.?)?[ :#._-]{0,4}((?:[a-z]{1,5}[-/ ]?)?\\d{3,16}(?:[-/.]\\d{1,10}){0,2})(?![\\d\\p{L}]|[.,]\\d| *(?:eur|usd|gbp|€|£|\\$))", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern CODED = Pattern.compile("(?<![\\p{L}\\p{N}])((?:inv|fa|fac|ft|f)[-/ _]?\\d{2,12}(?:[-/.]\\d{1,10}){0,2})(?![\\d\\p{L}])", Pattern.CASE_INSENSITIVE);

    /** Our own sales document numbers (InboxMoments.NUMBER). */
    private static final Pattern OUR_NUMBER = Pattern.compile("[A-Z]{1,5}-20\\d{2}-\\d{3,6}");
    /** "mei 2026", "June 2026", "USD 12500", "PO-2026-021": a month, an amount or our purchase order, no invoice number. */
    private static final Pattern NOT_A_NUMBER = Pattern.compile("(?:jan|janv|januari|january|feb|febr|fev|févr|februari|february|mrt|maart|mar|march|mars|"
            + "apr|april|avr|avril|mei|may|mai|jun|juni|june|juin|jul|juli|july|juil|aug|augustus|august|aout|août|sep|sept|september|"
            + "okt|oktober|oct|october|octobre|nov|november|novembre|dec|december|déc|décembre|dez|dezember|eur|usd|gbp|us|po)[-/ ]?\\d",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** The invoice's number: from the subject, else the files, else the text; null when there is none or more than one. */
    static String reference(String head, String names, String text) {
        for (String source : List.of(head, names.replace(".pdf", " "), text)) {
            if (source.isEmpty()) continue;
            if (LIST.matcher(source).find() && source == head) return null;
            Set<String> blind = new LinkedHashSet<>();
            String first = null;
            for (Pattern pattern : List.of(LABELLED, CODED)) {
                Matcher matcher = pattern.matcher(source);
                while (matcher.find()) {
                    String value = matcher.group(1).strip();
                    if (value.matches("(?:19|20)\\d{2}") || NOT_A_NUMBER.matcher(value).lookingAt()) continue;
                    if (blind.add(blind(value)) && first == null) first = value;
                }
                if (first != null) break;
            }
            if (blind.size() == 1) return first.length() > 40 ? first.substring(0, 40) : first;
            if (blind.size() > 1) return null;
        }
        return null;
    }

    /** InvoiceSearchText.blind for a number: lower case, letters and digits only. */
    static String blind(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static final String CURRENCY = "(?:eur|usd|gbp|us\\$|€|£)";
    private static final String NUMBER = "(?:\\d{1,3}(?:\\.\\d{3})+(?:,\\d{2})?|\\d{1,3}(?:,\\d{3})+(?:\\.\\d{2})?|(?:\\d{1,3}(?: \\d{3})+|\\d{1,10})(?:[,.]\\d{2})?)";

    /** An amount said to be the invoice's or the one to pay: "invoice 123 for EUR 9", "Totaal: € 9", "amount due USD 9". */
    private static final Pattern LABELLED_MONEY = Pattern.compile("(?<![\\p{L}\\p{N}])(?:\\p{L}*(?:" + INVOICE + ")(?: (?:nr|no|nummer|number)\\.?)?(?: #?[\\p{L}]{0,5}[-/ ]?\\d[\\d./-]{2,})?"
            + "(?: (?:for|of|van|voor|over|de|von|über|ten bedrage van|in the amount of|amounting to|totaling|totalling)| ?\\()"
            + "|(?:voorschot|aanbetaling|deposit|acompte|anzahlung|advance payment)(?: (?:payment|betaling))? (?:van|of|de|von|du)"
            + "|totaal(?:bedrag)?|total(?: amount)?|grand total|invoice amount|factuurbedrag|bedrag|amount|te betalen(?: bedrag)?|to pay|balance|saldo|montant|betrag|summe|gesamtbetrag)"
            + "(?: (?:due|incl\\.? (?:btw|vat)|excl\\.? (?:btw|vat)|te betalen|to pay|[àa] payer))?(?: (?:binnen|within|innerhalb|sous) \\d{1,3} (?:dagen|days|tagen|jours))?"
            + "[ :=]*(?:van |of |is |de |von )?"
            + "(" + CURRENCY + " *" + NUMBER + "|" + NUMBER + " *" + CURRENCY + ")(?!\\w|[.,]\\d| +\\d)", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** The one amount the text names as the invoice's, as it is written; null without one or with several (BESLUITEN-MAIL 3). */
    static String amount(String text) {
        Set<String> found = new LinkedHashSet<>();
        Matcher matcher = LABELLED_MONEY.matcher(text);
        while (matcher.find()) found.add(matcher.group(1).strip().replaceAll(" +", " "));
        return found.size() == 1 ? found.iterator().next() : null;
    }
}
