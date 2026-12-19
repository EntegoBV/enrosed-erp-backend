package be.enrosed.inbox;

import be.enrosed.inbox.gmail.MimeComposer;
import be.enrosed.shared.DocumentText;
import be.enrosed.shared.Language;
import io.quarkus.qute.Engine;
import io.quarkus.qute.HtmlEscaper;
import io.quarkus.qute.Variant;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Offline. Parse the actual outgoing MIME bytes, without a provider, database or AI. Optional sample directory. */
public final class OutgoingSignatureCheck {
    private static final String FROM = "emre@enrosed.com";
    private static final String ID = "<outgoing@example.invalid>";
    private static final String LEGACY = "Other company & partners";
    private static final String ORIGINAL = "Bonjour, avez-vous reçu notre demande ?";
    private static final Map<String, String> MESSAGES = Map.of(
            "nl", "Goedemorgen Camille, wij hebben uw aanvraag ontvangen.",
            "fr", "Bonjour Camille, nous avons bien reçu votre demande.",
            "en", "Hello Camille, we have received your request.",
            "de", "Guten Tag Camille, wir haben Ihre Anfrage erhalten.",
            "es", "Hola Camille, hemos recibido su pedido.",
            "pt", "Olá Camille, recebemos a sua encomenda.",
            "it", "Buongiorno Camille, abbiamo ricevuto il vostro ordine.",
            "pl", "Dzień dobry, dziękujemy za przesłane zamówienie.",
            "tr", "Merhaba Camille, siparişinizi aldık.",
            "el", "Καλημέρα, λάβαμε την παραγγελία σας.");

    public static void main(String[] args) throws Exception {
        Path samples = args.length == 0 ? null : Files.createDirectories(Path.of(args[0]));
        var service = new InboxService();
        service.signatures = new OutgoingSignature();
        service.signatures.websiteBaseUrl = "https://enrosed.com/";
        var engine = Engine.builder().addDefaults().strictRendering(true)
                .addResultMapper(new HtmlEscaper(List.of("text/html"))).build();
        try (var source = OutgoingSignatureCheck.class.getResourceAsStream("/templates/mail-signature.html")) {
            service.signatures.template = engine.parse(new String(source.readAllBytes(), StandardCharsets.UTF_8),
                    Variant.forContentType("text/html"), "mail-signature.html");
        }
        var box = new InboxMailboxEntity();
        box.email = FROM;
        box.signatureText = LEGACY;
        var thread = new InboxThreadEntity();
        thread.id = 42L;
        thread.remoteId = "test-thread";
        thread.language = "de";
        var incoming = new InboxMessageEntity();
        incoming.id = 43L;
        incoming.rfcMessageId = "<question@example.invalid>";
        incoming.direction = InboxMessageEntity.IN;
        incoming.fromEmail = "camille@example.invalid";
        incoming.sentAt = Instant.parse("2026-12-19T13:00:00Z");
        incoming.ownText = incoming.bodyText = ORIGINAL;

        for (var entry : MESSAGES.entrySet()) {
            String code = entry.getKey();
            String body = entry.getValue();
            // The installed phone client omits the signature mode and language. The reply uses an explicit choice.
            var fresh = plan(FROM, null, body);
            var reply = plan("berat@enrosed.be", SendPlan.FULL, body)
                    .withMailLanguage(code).answering(thread.id, incoming.id);
            var first = service.composeResolved(fresh, box, List.of(), ID, null, null, null);
            var second = service.composeResolved(reply, box, List.of(), ID, thread, incoming, null);
            verify(first, code, body, false, samples);
            verify(second, code, body, true, samples);
            check(incoming.rfcMessageId.equals(second.inReplyTo()) && thread.remoteId.equals(second.threadRemoteId()),
                    code + " reply headers");
            String closing = words(code).get("mailClosing");
            String manual = body + "\n\n" + closing + ",\nCamille";
            var signed = service.composeResolved(plan(FROM, SendPlan.FULL, manual).withMailLanguage(code),
                    box, List.of(), ID, null, null, null);
            check(signed.text().startsWith(manual) && once(signed.text(), closing)
                    && once(Jsoup.parse(signed.html()).text(), closing)
                    && once(signed.text(), "ENROSED"), code + " manual sign-off");
        }

        var shortReply = plan(FROM, null, "OK").answering(thread.id, incoming.id);
        check("fr".equals(service.signatures.language(shortReply, thread, incoming)), "short reply to French mail");
        check("de".equals(service.signatures.language(shortReply, thread, null)), "thread fallback");
        check("it".equals(service.signatures.language(shortReply.withMailLanguage("it"), thread, incoming)), "override");
        check("en".equals(service.signatures.language(plan(FROM, null, "Confirmed."), thread, incoming)), "own words");
        check("nl".equals(service.signatures.language(shortReply, null, null)), "unknown language");

        String typed = "Hello <Camille> & Alex";
        for (String mode : List.of(SendPlan.NAME, SendPlan.NONE)) {
            var mail = service.composeResolved(plan(FROM, mode, typed), box, List.of(), ID, null, null, null);
            String expected = mode.equals(SendPlan.NAME) ? typed + "\n\nEmre" : typed;
            check(mail.text().equals(expected) && Jsoup.parse(mail.html()).text().equals(expected.replace("\n\n", " ")),
                    mode + " signature and input escaping");
        }
        var named = service.composeResolved(plan(FROM, SendPlan.NAME, typed + "\nEmre"), box, List.of(), ID, null, null, null);
        check(once(named.text(), "Emre") && once(named.html(), "Emre"), "duplicate name");
        var alias = service.composeResolved(plan("team@enrosed.com.example.invalid", null, typed),
                box, List.of(), ID, null, null, null);
        check(alias.text().equals(typed + "\n\n" + LEGACY) && alias.html().contains("Other company &amp; partners")
                && !alias.html().contains("ENROSED"), "foreign alias");
        check(LEGACY.equals(box.signatureText), "saved mailbox signature was changed");
        System.out.println("Outgoing signatures OK, ten languages, new mail and replies, MIME, aliases and modes.");
    }

    private static SendPlan plan(String from, String mode, String body) {
        return new SendPlan(7, from, "Emre", List.of(new RemoteMail.Address(null, "camille@example.invalid")),
                List.of(), List.of(), "ENR-42", null, null, true, mode, body, null, null, null);
    }

    private static Map<String, String> words(String code) {
        return "it".equals(code) ? Map.of("mailClosing", "Cordiali saluti", "mailSignatureRole",
                "Consulenza, vendite e assistenza clienti") : DocumentText.of(Language.requireSupported(code, null));
    }

    private static void verify(RemoteMail.Outgoing mail, String code, String body, boolean reply, Path samples)
            throws Exception {
        String tag = (reply ? "reply-" : "new-") + code;
        var mime = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(MimeComposer.build(mail)));
        check(mime.isMimeType("multipart/alternative") && ID.equals(mime.getMessageID()), tag + " MIME envelope");
        check(reply == (mime.getHeader("In-Reply-To") != null), tag + " reply header");
        var parts = (Multipart) mime.getContent();
        check(parts.getCount() == 2 && parts.getBodyPart(0).isMimeType("text/plain")
                && parts.getBodyPart(1).isMimeType("text/html"), tag + " MIME alternatives");
        String plain = parts.getBodyPart(0).getContent().toString().replace("\r\n", "\n");
        String html = parts.getBodyPart(1).getContent().toString().replace("\r\n", "\n");
        check(plain.strip().equals(mail.text().strip()) && html.strip().equals(mail.html().strip()), tag + " MIME encoding");
        var doc = Jsoup.parseBodyFragment(html);
        var signatures = doc.select("div.signature");
        check(signatures.size() == 1 && code.equals(signatures.first().attr("lang")), tag + " signature");
        Element signature = signatures.first();
        String home = "https://enrosed.com/" + (code.equals("it") || code.equals("en") ? "" : code + "/");
        check(!signature.select("a[href='" + home + "']").isEmpty(), tag + " local site");
        check(signature.select("a[href='mailto:hello@enrosed.com']").size() == 1, tag + " email");
        check(plain.startsWith(body + "\n\n") && !plain.contains(LEGACY) && !html.contains("Other company"), tag + " own text");
        for (var word : List.of(words(code).get("mailClosing"), words(code).get("mailSignatureRole"),
                "ENROSED", "hello@enrosed.com", "Emre +32 470 02 42 07", "Berat +32 456 54 78 55")) {
            check(once(signature.text(), word) && once(plain, word), tag + " expected one " + word);
        }
        for (String contact : List.of("Emre +32 470 02 42 07", "Berat +32 456 54 78 55")) {
            String number = contact.substring(contact.indexOf('+')).replace(" ", "");
            var link = signature.select("a[href='tel:" + number + "']");
            check(link.size() == 1 && link.text().equals(contact) && link.select("img[src$='/phone.png']").size() == 1,
                    tag + " single clickable name, icon and number");
        }
        check(reply == plain.contains(ORIGINAL) && reply == doc.text().contains(ORIGINAL), tag + " original");
        if (reply) {
            check(plain.indexOf("hello@enrosed.com") < plain.indexOf(ORIGINAL)
                    && html.indexOf("hello@enrosed.com") < html.indexOf("<blockquote"), tag + " signature before quote");
        }
        if (samples != null) Files.writeString(samples.resolve(tag + ".html"),
                "<!doctype html><html lang=\"" + code + "\"><meta charset=\"utf-8\"><meta name=\"viewport\" "
                + "content=\"width=device-width, initial-scale=1\"><body>" + html + "</body></html>");
    }

    private static boolean once(String content, String needle) {
        return content.contains(needle) && content.indexOf(needle) == content.lastIndexOf(needle);
    }

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }
}
