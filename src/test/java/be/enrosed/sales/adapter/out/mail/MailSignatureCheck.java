package be.enrosed.sales.adapter.out.mail;

import be.enrosed.sales.application.port.out.QuoteDocumentRenderer;
import be.enrosed.sales.application.port.out.QuoteMailer;
import be.enrosed.sales.domain.Customer;
import be.enrosed.sales.domain.DocumentType;
import be.enrosed.sales.domain.QuoteStatus;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.shared.DocumentText;
import be.enrosed.shared.Language;
import be.enrosed.shared.mail.CustomerAccountMailer;
import be.enrosed.shared.mail.CustomerOrderMailer;
import io.quarkus.mailer.Mail;
import io.quarkus.qute.Engine;
import io.quarkus.qute.HtmlEscaper;
import io.quarkus.qute.ReflectionValueResolver;
import io.quarkus.qute.Variant;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

/** Offline Qute check with an in-memory mailer. Optional argument: directory for rendered samples. */
public final class MailSignatureCheck {
    private static final String SITE = "https://enrosed.com";
    private static final String CONTACT = "Camille & Alex";
    private static final String EXTRA = "12 × Rose <Ruby> & 6 × Rose <Ivory>";
    private static final String PORTAL = "https://example.invalid/quote/42";
    private static final LocalDate DATE = LocalDate.of(2026, 12, 19);

    public static void main(String[] args) throws IOException {
        Path samples = args.length == 0 ? null : Files.createDirectories(Path.of(args[0]));
        var sent = new ArrayList<Mail>();
        var mailer = offlineMailer(sent);
        var roles = new HashSet<String>();
        var quote = order(DocumentType.OFFERTE);
        var pdf = new QuoteDocumentRenderer.Document("sample.pdf", new byte[]{1}, "application/pdf");
        var summary = QuoteMailer.Summary.none();
        var notice = QuoteMailer.Notice.none();
        var saved = new Customer(1L, "Maison Rose", CONTACT, "client@example.invalid", null, null,
                "BE", Language.FR, null, null, null, null, null, null, DATE);
        for (Language language : Language.values()) {
            var customer = saved.withMailLanguage(language);
            check(saved.withMailLanguage(null).language() == Language.FR, "Customer preference changed");
            var preview = mailer.previewQuote(quote, customer, PORTAL, null, EXTRA, List.of(), notice, summary);
            check(sent.isEmpty(), "Preview produced mail");
            check(DocumentText.of(language).get("mailSubject").formatted(quote.number()).equals(preview.subject()),
                    "Quote subject does not follow " + language);
            mailer.sendQuote(quote, customer, PORTAL, pdf, null, List.of(), notice, summary, EXTRA);
            check(sent.size() == 1, "Expected exactly one quote");
            var mail = sent.removeFirst();
            check(List.of(preview.to()).equals(mail.getTo()) && preview.subject().equals(mail.getSubject())
                    && preview.html().equals(mail.getHtml()), "Quote preview differs from sent mail");
            check(Jsoup.parse(preview.html()).text().contains(EXTRA), "Extra message was not escaped correctly");
            verify("quote", language, preview.html(), samples);

            mailer.sendInvoice(order(DocumentType.FACTUUR), customer, pdf, null, null, summary);
            verify("invoice", language, sent.removeFirst().getHtml(), samples);
            mailer.sendCancellation(quote, customer, PORTAL, null);
            verify("cancellation", language, sent.removeFirst().getHtml(), samples);

            var order = new CustomerOrderMailer.OrderMail(customer.email(), language, CONTACT, customer.company(),
                    "WEB-42", List.of(), null, null, false, false, null, null, null, null);
            verify("order", language, mailer.orderMailHtml(order, true), samples);
            var invite = new CustomerAccountMailer.Invitation(customer.email(), language, CONTACT, customer.company(),
                    "sample-token", 7, CustomerAccountMailer.Kind.FIRST);
            verify("account-invite", language, mailer.accountInviteHtml(invite), samples);
            check(sent.isEmpty(), "Unexpected additional mail");
            roles.add(DocumentText.of(language).get("mailSignatureRole"));
        }
        check(roles.size() == Language.values().length, "A signature role was reused across languages");
        System.out.println("Mail signatures OK in " + roles.size() + " languages, five messages per language.");
    }

    private static SmtpQuoteMailer offlineMailer(List<Mail> sent) throws IOException {
        Engine engine = Engine.builder().addDefaults().addValueResolver(new ReflectionValueResolver())
                .addResultMapper(new HtmlEscaper(List.of("text/html"))).strictRendering(true).build();
        for (String id : List.of("mail-signature.html", "quote-mail.html", "cancellation-mail.html",
                "account-invite-mail.html", "order-mail.html")) {
            try (var stream = MailSignatureCheck.class.getResourceAsStream("/templates/" + id)) {
                if (stream == null) throw new IOException("Missing template " + id);
                String html = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                engine.putTemplate(id, engine.parse(html, Variant.forContentType("text/html"), id));
            }
        }
        var mailer = new SmtpQuoteMailer(batch -> sent.addAll(List.of(batch)), engine.getTemplate("quote-mail.html"),
                engine.getTemplate("cancellation-mail.html"), null, null);
        mailer.mock = true;
        mailer.salesCopy = Optional.empty();
        mailer.websiteBaseUrl = SITE;
        mailer.accountInviteTemplate = engine.getTemplate("account-invite-mail.html");
        mailer.orderMailTemplate = engine.getTemplate("order-mail.html");
        return mailer;
    }

    private static SalesOrder order(DocumentType type) {
        return new SalesOrder(42L, type == DocumentType.OFFERTE ? "ENR-42" : "F-42", 1L, "BE",
                DATE, DATE.plusDays(30), QuoteStatus.VERZONDEN, null, null, null, null, null, null, null,
                null, Instant.parse("2026-12-19T12:00:00Z"), null, 0, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null,
                type, null, null, null, null, List.of(), List.of());
    }

    private static void verify(String kind, Language language, String html, Path samples) throws IOException {
        String label = kind + "-" + language.code();
        var doc = Jsoup.parse(html);
        var words = DocumentText.of(language);
        String home = SITE + (language == Language.EN ? "/" : "/" + language.code() + "/");
        check(language.code().equals(doc.selectFirst("html").attr("lang")), label + " language");
        check(doc.text().contains(CONTACT) && html.contains("Camille &amp; Alex"), label + " contact escaping");
        check(doc.select("div.signature").size() == 1, label + " signature count");
        Element signature = doc.selectFirst("div.signature");
        check(signature.select("p").stream().anyMatch(p -> "ENROSED".equals(p.text()))
                && !signature.text().contains("ENROSED BV"), label + " brand");
        var rows = signature.select("table table tr");
        check(rows.size() == 4, label + " separate contact rows");
        var icons = List.of("phone", "phone", "mail", "globe");
        var contacts = List.of("tel:+32470024207", "tel:+32456547855", "mailto:hello@enrosed.com", home);
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            check(row.select("img[src='" + SITE + "/brand/mail/" + icons.get(i) + ".png'][alt='']").size() == 1,
                    label + " icon " + icons.get(i));
            var link = row.selectFirst("a[href='" + contacts.get(i) + "']");
            check(link != null && !link.text().isBlank(), label + " readable contact " + i);
        }
        String role = words.get("mailSignatureRole");
        check(role != null && !role.isBlank() && signature.text().contains(role), label + " translated role");
        String closing = words.get("mailClosing");
        check(signature.text().startsWith(closing) && doc.text().indexOf(closing) == doc.text().lastIndexOf(closing),
                label + " closing");
        check(signature.select("img[src='" + SITE + "/brand/enrosed-mark-192.png']").size() == 1, label + " mark");
        check(rows.get(0).text().equals("Emre +32 470 02 42 07"), label + " Emre phone");
        check(rows.get(1).text().equals("Berat +32 456 54 78 55"), label + " Berat phone");
        check(signature.select("a[href='mailto:hello@enrosed.com']").size() == 1, label + " email");
        check(signature.select("a[href='" + home + "']").size() == 2, label + " signature home");
        check(home.equals(doc.selectFirst("a[href]").attr("href")), label + " header home");
        if (samples != null) Files.writeString(samples.resolve(label + ".html"), html);
    }

    private static void check(boolean ok, String failure) {
        if (!ok) throw new AssertionError(failure);
    }
}
