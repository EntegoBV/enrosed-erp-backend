package be.enrosed.inbox;

import be.enrosed.shared.DocumentText;
import be.enrosed.shared.Language;
import io.quarkus.qute.Location;
import io.quarkus.qute.Template;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** The HTML and plain alternatives of one signature. Only the server's own Qute template supplies HTML. */
@ApplicationScoped
class OutgoingSignature {
    private static final Map<String, String> ITALIAN = Map.of(
            "mailClosing", "Cordiali saluti", "mailSignatureRole", "Consulenza, vendite e assistenza clienti");
    private static final Pattern END_PUNCTUATION = Pattern.compile("[\\s,.!;:]+$");
    private static final Pattern URL_OR_EMAIL = Pattern.compile("(?i)(?:https?://|www\\.)\\S+|(?<!\\S)\\S+@\\S+");

    @Inject @Location("mail-signature.html") Template template;
    @Inject InboxDirectory directory;
    @ConfigProperty(name = "enrosed.website.base-url", defaultValue = "https://enrosed.com")
    String websiteBaseUrl;

    record Parts(String text, String html) {
        static final Parts EMPTY = new Parts("", "");

        static Parts plain(String text) {
            if (text == null || text.isBlank()) return EMPTY;
            return new Parts(text.strip(), "<div class=\"signature\">" + MailHtml.paragraphs(text) + "</div>");
        }
    }

    /** Use the chosen, validated sender. An unrelated alias in the same mailbox keeps its own signature. */
    static boolean branded(String email) {
        String domain = InboxDirectory.domainOf(email);
        return "enrosed.com".equals(domain) || "enrosed.be".equals(domain);
    }

    /** The writer only needs to know whether a closing will already follow the body. */
    static String promptFor(InboxMailboxEntity mailbox) {
        if (mailbox == null) return "";
        if (branded(mailbox.email)) return "A closing in the reply language and the ENROSED contact details are added automatically.";
        return mailbox.signatureText == null ? "" : mailbox.signatureText.strip();
    }

    Parts forMail(SendPlan plan, InboxMailboxEntity mailbox, InboxThreadEntity thread, InboxMessageEntity answered) {
        if (!SendPlan.FULL.equals(plan.signature()) || !branded(plan.fromEmail()) || plan.forwardOfMessageId() != null) {
            return Parts.plain(InboxService.signatureText(plan, mailbox));
        }
        String code = language(plan, thread, answered);
        Map<String, String> words = words(code);
        boolean hasClosing = signedOff(plan.body(), words.get("mailClosing"), plan.fromName());
        String html = template.data("t", words).data("languageCode", code)
                .data("websiteUrl", websiteHome(websiteBaseUrl, code))
                .data("omitClosing", hasClosing).render();
        // Keep phone numbers and links readable in text-only clients, without HTML table whitespace.
        String text = MailHtml.plainTextOf(html).lines().map(String::strip).filter(line -> !line.isEmpty())
                .collect(Collectors.joining("\n"));
        return new Parts(text, html);
    }

    /** Italian is available in Mail but has no storefront or document locale. */
    static String websiteHome(String base, String code) {
        return base.replaceAll("/+$", "") + ("en".equals(code) || "it".equals(code) ? "/" : "/" + code + "/");
    }

    private static Map<String, String> words(String code) {
        return "it".equals(code) ? ITALIAN : DocumentText.of(Language.requireSupported(code, Language.NL));
    }

    /** Never translate a signature through an external service. No incoming quote or Dutch reference in the draft. */
    String language(SendPlan plan, InboxThreadEntity thread, InboxMessageEntity answered) {
        if (plan.mailLanguage() != null) return plan.mailLanguage();
        String written = detect(plan.body());
        if (written != null) return written;
        if (answered != null && InboxMessageEntity.IN.equals(answered.direction)) {
            String reply = detect(answered.ownText != null ? answered.ownText : answered.bodyText);
            if (reply != null) return reply;
        }
        if (thread != null) {
            String known = SendPlan.supportedMailLanguage(thread.aiLanguage);
            if (known == null) known = SendPlan.supportedMailLanguage(thread.language);
            if (known != null) return known;
        }
        String subject = detect(plan.subject());
        if (subject != null) return subject;
        String type = thread == null ? plan.partyType() : thread.partyType;
        Long id = thread == null ? plan.partyId() : thread.partyId;
        if (type != null && id != null) {
            InboxDirectory.Extra party = directory.extra(new InboxDirectory.PartyKey(type, id));
            String known = party == null ? null : SendPlan.supportedMailLanguage(party.language());
            if (known != null) return known;
        }
        return "nl";
    }

    // InboxInsights deliberately requires several matches. A short reply can also be just "Merci!" or "Danke".
    private static final Map<String, Set<String>> HINTS = Map.of(
            "nl", Set.of("bedankt", "goedemorgen", "goedemiddag", "vriendelijke", "groeten", "groetjes", "akkoord", "bijlage", "offerte", "hoi", "mvg", "dankjewel", "dankuwel", "geleverd", "bestelling"),
            "fr", Set.of("merci", "bonjour", "bonsoir", "cordialement", "salut", "parfait", "devis", "livraison"),
            "en", Set.of("thanks", "thank", "regards", "hello", "dear", "confirmed", "attached", "invoice", "delivery", "please", "quotation", "received", "order"),
            "de", Set.of("danke", "dankeschön", "grüßen", "grüsse", "grüße", "freundlichen", "angebot", "bestätigt", "anbei", "mfg"),
            "es", Set.of("gracias", "hola", "saludos", "buenos", "presupuesto", "adjunto"),
            "pl", Set.of("dziękuję", "dziękujemy", "dzień", "dobry", "pozdrawiam", "proszę"),
            "pt", Set.of("obrigado", "obrigada", "cumprimentos", "olá", "orçamento"),
            "tr", Set.of("merhaba", "teşekkürler", "teşekkür", "saygılarımızla", "saygılarımla", "selam", "tamam"),
            "it", Set.of("grazie", "buongiorno", "buonasera", "ciao", "cordiali", "saluti", "allegato", "preventivo",
                    "buona", "nostro", "vostro", "vostra", "abbiamo", "confermo", "ordine", "consegna", "fattura", "siamo", "gentile"),
            "el", Set.of("ευχαριστώ", "ευχαριστούμε", "καλημέρα", "καλησπέρα", "γεια", "εκτίμηση"));

    static String detect(String value) {
        if (value == null || value.isBlank()) return null;
        String own = MailHtml.splitPlain(value.substring(0, Math.min(6000, value.length()))).text();
        String sample = URL_OR_EMAIL.matcher(own)
                .replaceAll(" ").toLowerCase(Locale.ROOT);
        if (sample.matches("(?s).*\\bdank (je|u)( wel)?\\b.*")) return "nl";
        String detected = InboxInsights.language(sample);
        String hint = null;
        for (String word : sample.split("[^\\p{L}]+")) {
            for (var entry : HINTS.entrySet()) {
                if (!entry.getValue().contains(word)) continue;
                if (hint != null && !hint.equals(entry.getKey())) return detected;
                hint = entry.getKey();
            }
        }
        return detected == null || "it".equals(hint) ? hint : detected;
    }

    /** The user's closing, including an optional name below it, stays as written. */
    static boolean signedOff(String body, String closing, String fromName) {
        if (body == null || body.isBlank()) return false;
        List<String> lines = body.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
        if (lines.isEmpty()) return false;
        String last = lines.getLast();
        if (isClosing(last, closing) || last.equalsIgnoreCase(fromName)
                || last.equalsIgnoreCase("Emre") || last.equalsIgnoreCase("Berat")) return true;
        return lines.size() > 1 && MailWords.nameLine(last) && isClosing(lines.get(lines.size() - 2), closing);
    }

    private static boolean isClosing(String line, String closing) {
        if (line.length() > 100) return false;
        return MailWords.closing(line) || closing.equalsIgnoreCase(END_PUNCTUATION.matcher(line).replaceFirst(""));
    }
}
