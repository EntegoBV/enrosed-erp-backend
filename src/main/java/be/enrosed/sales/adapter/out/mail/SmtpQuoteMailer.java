package be.enrosed.sales.adapter.out.mail;

import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.application.SalesUnitText;
import be.enrosed.sales.application.port.out.QuoteDocumentRenderer;
import be.enrosed.sales.application.port.out.QuoteMailer;
import be.enrosed.sales.domain.Customer;
import be.enrosed.sales.domain.SalesOrder;

import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.DocumentFormat;
import be.enrosed.shared.DocumentText;
import be.enrosed.shared.Language;
import be.enrosed.shared.UnitNames;
import be.enrosed.shared.mail.CustomerAccountMailer;
import be.enrosed.shared.mail.CustomerOrderMailer;
import be.enrosed.shared.mail.InternalMessageSender;
import be.enrosed.shared.mail.InternalMessageSender.TeamNotice;
import be.enrosed.shared.mail.MailboxRoute;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.mailer.Mail;
import io.quarkus.mailer.Mailer;
import io.quarkus.qute.Location;
import io.quarkus.qute.Template;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Sends the quote by mail, with the PDF attached and the portal link in the
 * body.
 *
 * Two routes out:
 *  - with a Brevo key (BREVO_API_KEY) the mail goes through their HTTPS
 *    API. That is plain web traffic, and therefore the only route that works
 *    on hosting that blocks outbound SMTP - Railway does below the Pro plan;
 *  - otherwise classic SMTP through the Quarkus mailer.
 *
 * In development quarkus.mailer.mock is on: nothing leaves, the mail lands
 * in the log. That lets the flow be tested without accidental post to a
 * real customer.
 */
@ApplicationScoped
public class SmtpQuoteMailer implements QuoteMailer, InternalMessageSender, CustomerAccountMailer, CustomerOrderMailer {

    private static final Logger LOG = Logger.getLogger(SmtpQuoteMailer.class);
    private static final URI BREVO_ENDPOINT = URI.create("https://api.brevo.com/v3/smtp/email");
    private static final String BRAND_LOGO_URL = "https://enrosed.com/photos/logo-gold.png";

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Mailer mailer;
    private final Template quoteMailTemplate;
    private final Template cancellationMailTemplate;
    private final Template quoteSentInternalTemplate;
    private final Template teamNoticeTemplate;

    /** A field, not a constructor argument: tests build this mailer by hand with its five templates. */
    @jakarta.inject.Inject
    @Location("account-invite-mail.html")
    Template accountInviteTemplate;

    /** The two mails about a website order; a field for the same reason. */
    @jakarta.inject.Inject
    @Location("order-mail.html")
    Template orderMailTemplate;

    @ConfigProperty(name = "enrosed.website.base-url", defaultValue = "https://enrosed.com")
    String websiteBaseUrl = "https://enrosed.com";

    /** The documents, to name the invoice a credit note corrects; optional so direct construction in tests keeps working. */
    @jakarta.inject.Inject
    jakarta.enterprise.inject.Instance<be.enrosed.sales.application.port.out.SalesRepositories.Orders> orders;
    /** Advance invoices and slotfacturen of regular quotes, for their own mail subject; optional like the documents. */
    @jakarta.inject.Inject
    jakarta.enterprise.inject.Instance<be.enrosed.sales.application.SalesAdvanceBilling> advanceBilling;

    /** Website orders, for their own wording and for the login that ordered; optional like the documents. */
    @jakarta.inject.Inject
    jakarta.enterprise.inject.Instance<be.enrosed.sales.application.WebOrders> webOrders;
    @jakarta.inject.Inject
    jakarta.enterprise.inject.Instance<be.enrosed.sales.application.WebOrderRecipients> webOrderRecipients;

    /**
     * The mailbox chosen in the mail app for the ERP's customer mail (MailboxRoute); optional so direct construction in
     * tests keeps working and a backend without the inbox sends as before.
     */
    @jakarta.inject.Inject
    jakarta.enterprise.inject.Instance<MailboxRoute> mailboxRoute;

    @ConfigProperty(name = "enrosed.mail.internal-recipient", defaultValue = "verkoop@enrosed.be")
    String internalRecipient;

    /** Every emailed sales document is announced here with its PDF, as a readable summary for the team. */
    @ConfigProperty(name = "enrosed.mail.sales-copy", defaultValue = "hello@enrosed.com")
    Optional<String> salesCopy;

    /** Base of the ERP, for the link back to the sales order in the team copy. */
    @ConfigProperty(name = "enrosed.portal.base-url", defaultValue = "http://localhost:4321")
    String portalBaseUrl;

    /** Is the mailer in mock mode? Then nothing is sent. */
    @ConfigProperty(name = "quarkus.mailer.mock", defaultValue = "false")
    boolean mock;

    @ConfigProperty(name = "quarkus.mailer.host", defaultValue = "")
    String host;

    /* Optional, not String: an empty ${BREVO_API_KEY:} is read as null by
       SmallRye, and a bare String injection then stops the app from even
       starting. Empty simply means: send through SMTP. */
    @ConfigProperty(name = "enrosed.mail.brevo-api-key")
    Optional<String> brevoApiKey;

    /** Afzender, als "Naam <adres>" of kaal adres; gedeeld door beide routes. */
    @ConfigProperty(name = "quarkus.mailer.from", defaultValue = "offertes@enrosed.be")
    String from;

    public SmtpQuoteMailer(Mailer mailer, @Location("quote-mail.html") Template quoteMailTemplate,
                           @Location("cancellation-mail.html") Template cancellationMailTemplate,
                           @Location("quote-sent-internal.html") Template quoteSentInternalTemplate,
                           @Location("team-notice.html") Template teamNoticeTemplate) {
        this.cancellationMailTemplate = cancellationMailTemplate;
        this.mailer = mailer;
        this.quoteMailTemplate = quoteMailTemplate;
        this.quoteSentInternalTemplate = quoteSentInternalTemplate;
        this.teamNoticeTemplate = teamNoticeTemplate;
    }

    @Override
    public void sendInvoice(SalesOrder order, Customer customer,
                            QuoteDocumentRenderer.Document document, String personalMessage,
                            String paymentSentence, Summary summary) {
        Language language = customer.language();
        Map<String, String> text = DocumentText.of(language);

        String body = quoteMailTemplate
                .data("languageCode", language.code())
                .data("websiteUrl", websiteHome(language))
                .data("logoUrl", BRAND_LOGO_URL)
                .data("order", order)
                .data("customer", customer)
                .data("portalUrl", null)
                .data("personalMessage", personalMessage)
                .data("deliveryLines", List.<DeliveryLine>of())
                .data("allDeliveryKnown", true)
                .data("termsJustAdded", false)
                .data("freightPending", false)
                .data("freightAdded", false)
                .data("t", text)
                .data("intro", order.isCreditNote()
                        ? text.get("mailIntroCreditNote").formatted(order.number(), creditedNumber(order))
                        : text.get("mailIntroInvoice").formatted(order.number()))
                .data("paymentSentence", paymentSentence)
                .data("validUntilSentence", "")
                .render();

        String subject = text.get(order.isCreditNote() ? "mailSubjectCreditNote" : invoiceSubjectKey(order)).formatted(order.number());
        sendDocument(customer.email(), null, subject, body, document, order, order.number(), false,
                () -> deliver(customer, subject, body, document, order.number()));
        sendSalesCopy(order, customer, null, document, personalMessage, List.of(), summary);
    }

    /**
     * One send only. The connected mailbox stores its own message. For Brevo and SMTP, archive the same
     * customer-facing payload after acceptance and before the separate team copy. An archive error must
     * never suggest the customer mail failed or invite a second send.
     */
    private void sendDocument(String to, String cc, String subject, String body, QuoteDocumentRenderer.Document document,
                              SalesOrder order, String number, boolean awaitAnswer, Supplier<String> external) {
        MailboxRoute route = mailboxRoute != null && mailboxRoute.isResolvable() ? mailboxRoute.get() : null;
        List<MailboxRoute.Attachment> files = document == null ? List.of()
                : List.of(new MailboxRoute.Attachment(document.filename(), document.content(), document.contentType()));
        var mail = new MailboxRoute.Outgoing(to, cc, null, subject, body, files, order == null ? null : order.id(),
                order == null ? null : order.customerId(), number, awaitAnswer);
        if (route != null && route.send(mail, mock)) {
            LOG.infof("Klantmail voor %s via de gekozen mailbox van de mail-app verstuurd", number);
            return;
        }
        String messageId = external.get();
        if (!mock && route != null) {
            try {
                route.recordSent(mail, from, messageId);
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: customer mail for %s sent, archive unavailable (%s)", number, failure.getClass().getSimpleName());
            }
        }
    }

    /** An advance invoice or slotfactuur of a regular quote says so in the subject. */
    private String invoiceSubjectKey(SalesOrder order) {
        if (order.id() == null || advanceBilling == null || !advanceBilling.isResolvable()) return "mailSubjectInvoice";
        var row = advanceBilling.get().find(order.id());
        if (row == null) return "mailSubjectInvoice";
        return row.stage() == be.enrosed.sales.application.SalesAdvanceBilling.Stage.ADVANCE
                ? "mailSubjectAdvanceInvoice" : "mailSubjectSettlementInvoice";
    }

    /** The number of the invoice a credit note corrects, for the mail intro. */
    private String creditedNumber(SalesOrder order) {
        if (order.creditedInvoiceId() == null || orders == null || !orders.isResolvable()) return "-";
        return orders.get().findById(order.creditedInvoiceId()).map(SalesOrder::number).orElse("-");
    }

    /** One door out for both document sorts: mock, Brevo or plain SMTP. */
    private String deliver(Customer customer, String subject, String body,
                         QuoteDocumentRenderer.Document document, String number) {
        if (mock) {
            mailer.send(Mail.withHtml(customer.email(), subject, body)
                    .addAttachment(document.filename(), document.content(), document.contentType()));
            LOG.warnf("MAILER STAAT IN TESTMODUS - er vertrok GEEN klantmail voor %s.", number);
            return null;
        }
        String brevoKey = brevoApiKey.orElse("").trim();
        if (!brevoKey.isEmpty()) {
            try {
                String id = sendViaBrevo(customer.email(), subject, body, null, document);
                LOG.infof("Klantmail voor %s via Brevo verstuurd", number);
                return id;
            } catch (Exception e) {
                LOG.errorf(e, "Klantmail voor %s via Brevo mislukt", number);
                throw new BusinessRuleException(
                        "De mail kon niet verzonden worden via de maildienst: " + e.getMessage()
                        + " Het document staat nog klaar en is niet als verzonden gemarkeerd.");
            }
        }
        if (host.isBlank() || host.endsWith("example.com")) {
            throw new BusinessRuleException(
                    "Er is geen mailserver ingesteld; de mail kan niet vertrekken.");
        }
        mailer.send(Mail.withHtml(customer.email(), subject, body)
                .addAttachment(document.filename(), document.content(), document.contentType()));
        return null;
    }

    @Override
    public void sendQuote(SalesOrder order, Customer customer, String portalUrl,
                          QuoteDocumentRenderer.Document document, String personalMessage,
                          List<DeliveryLine> deliveryLines, Notice notice, Summary summary) {
        sendQuote(order, customer, portalUrl, document, personalMessage, deliveryLines, notice, summary, null);
    }

    @Override
    public void sendQuote(SalesOrder order, Customer customer, String portalUrl,
                          QuoteDocumentRenderer.Document document, String personalMessage,
                          List<DeliveryLine> deliveryLines, Notice notice, Summary summary, String extraMessage) {
        sendCustomerQuote(order, customer, portalUrl, document, personalMessage, extraMessage, deliveryLines, notice,
                summary == null ? null : summary.advanceAgreement());
        sendSalesCopy(order, customer, portalUrl, document, personalMessage, extraMessage, deliveryLines, summary);
    }

    /** "Versturen met AI": the customer mail exactly as sendQuote would build it, without sending anything. */
    @Override
    public Preview previewQuote(SalesOrder order, Customer customer, String portalUrl, String personalMessage,
                                String extraMessage, List<DeliveryLine> deliveryLines, Notice notice, Summary summary) {
        QuoteMail mail = customerQuoteMail(order, customer, portalUrl, personalMessage, extraMessage, deliveryLines, notice,
                summary == null ? null : summary.advanceAgreement());
        return new Preview(mail.addressee().to(), mail.addressee().cc(), mail.subject(), mail.body());
    }

    /** The customer mail of a quote: whom it reaches, its subject and its body. */
    private record QuoteMail(Addressee addressee, String subject, String body) {}

    /**
     * Staff's extra words as the mail prints them: paragraphs (split at an empty line), each a list of lines. Empty when
     * there are none, so the template prints exactly what it printed before.
     */
    static List<List<String>> extraParagraphs(String extraMessage) {
        if (extraMessage == null || extraMessage.isBlank()) return List.of();
        List<List<String>> paragraphs = new java.util.ArrayList<>();
        for (String paragraph : extraMessage.replace("\r\n", "\n").replace('\r', '\n').strip().split("\n\\s*\n")) {
            List<String> lines = java.util.Arrays.stream(paragraph.split("\n")).map(String::strip)
                    .filter(line -> !line.isEmpty()).toList();
            if (!lines.isEmpty()) paragraphs.add(lines);
        }
        return List.copyOf(paragraphs);
    }

    private QuoteMail customerQuoteMail(SalesOrder order, Customer customer, String portalUrl, String personalMessage,
                                        String extraMessage, List<DeliveryLine> deliveryLines, Notice notice,
                                        AdvanceAgreement advanceAgreement) {
        boolean allKnown = deliveryLines.stream().allMatch(DeliveryLine::known);

        /* The customer view carries any language chosen for this mail only. */
        Language language = customer.language();
        Map<String, String> text = DocumentText.of(language);
        /* A website order went out as an order: the customer is told this is its adjusted
           version, and the login that ordered receives the approval link. */
        Addressee addressee = addressee(order, customer);

        String body = quoteMailTemplate
                .data("languageCode", language.code())
                .data("websiteUrl", websiteHome(language))
                .data("logoUrl", BRAND_LOGO_URL)
                .data("order", order)
                .data("customer", customer)
                .data("portalUrl", portalUrl)
                .data("personalMessage", personalMessage)
                .data("extraParagraphs", extraParagraphs(extraMessage))
                .data("deliveryLines", deliveryRows(deliveryLines, language))
                .data("allDeliveryKnown", allKnown)
                .data("termsJustAdded", notice.deliveryTermsAdded())
                .data("freightPending", notice.freightPending())
                .data("freightAdded", notice.freightAdded())
                .data("t", text)
                .data("advanceSchedule", advanceRows(advanceAgreement, language))
                .data("advanceSettlementNotice", advanceSettlementNotice(advanceAgreement, language))
                .data("intro", (advanceAgreement != null ? text.get("advanceAgreementMailIntro")
                        : addressee.webOrder() ? text.get("mailOrderApprovalIntro")
                        : notice.deliveryTermsAdded() || notice.freightAdded()
                        ? text.get("mailIntroUpdated") : text.get("mailIntro"))
                        .formatted(order.number()))
                .data("validUntilSentence", text.get("validUntilSentence")
                        .formatted(DocumentText.date(order.validUntil(), language)))
                .render();

        /* The subject says right away why this mail exists. On a second
           sending with the delivery term filled in, that is the news - not
           the quote itself - or it reads like a duplicate mail. */
        String subject = (addressee.webOrder() ? text.get("mailSubjectOrderApproval")
                : notice.deliveryTermsAdded()
                ? text.get("mailSubjectTermsAdded") : text.get("mailSubject"))
                .formatted(order.number());
        return new QuoteMail(addressee, subject, body);
    }

    private void sendCustomerQuote(SalesOrder order, Customer customer, String portalUrl,
                                   QuoteDocumentRenderer.Document document, String personalMessage, String extraMessage,
                                   List<DeliveryLine> deliveryLines, Notice notice, AdvanceAgreement advanceAgreement) {
        QuoteMail mail = customerQuoteMail(order, customer, portalUrl, personalMessage, extraMessage, deliveryLines, notice,
                advanceAgreement);
        Addressee addressee = mail.addressee();
        String subject = mail.subject();
        String body = mail.body();

        /* A quote waits for the customer's answer: its conversation in the mail app stands on Wacht. */
        sendDocument(addressee.to(), addressee.cc(), subject, body, document, order, order.number(), true,
                () -> deliverQuote(order, addressee, subject, body, document));
    }

    private String deliverQuote(SalesOrder order, Addressee addressee, String subject, String body,
                                QuoteDocumentRenderer.Document document) {
        if (mock) {
            mailer.send(customerMail(addressee.to(), addressee.cc(), subject, body)
                    .addAttachment(document.filename(), document.content(), document.contentType()));
            LOG.warnf("MAILER STAAT IN TESTMODUS - er vertrok GEEN klantmail. De offerte %s is"
                            + " wel opgebouwd.", order.number());
            return null;
        }

        String brevoKey = brevoApiKey.orElse("").trim();
        if (!brevoKey.isEmpty()) {
            try {
                String id = sendViaBrevo(addressee.to(), addressee.cc(), subject, body, null, document);
                LOG.infof("Klantmail voor offerte %s via Brevo verstuurd", order.number());
                return id;
            } catch (Exception e) {
                LOG.errorf(e, "Klantmail voor offerte %s via Brevo mislukt", order.number());
                throw new BusinessRuleException(
                        "De mail kon niet verzonden worden via de maildienst: " + e.getMessage()
                        + " De offerte staat nog klaar en is niet als verzonden gemarkeerd.");
            }
        }

        /* Without a configured mail server every attempt is hopeless. Better
           one clear sentence on screen than a stack trace in the log - and
           the quote stays unsent, so nothing looks sent that is not. */
        if (host.isBlank() || host.endsWith("example.com")) {
            throw new BusinessRuleException(
                    "Er is nog geen mailroute ingesteld. Zet op de server BREVO_API_KEY"
                    + " (aanbevolen: SMTP-poorten zijn op deze hosting geblokkeerd) of de"
                    + " SMTP_-variabelen. Tot dan: download de PDF en verstuur hem zelf.");
        }

        try {
            mailer.send(customerMail(addressee.to(), addressee.cc(), subject, body)
                    .addAttachment(document.filename(), document.content(), document.contentType()));
        } catch (RuntimeException e) {
            LOG.errorf(e, "Klantmail via %s mislukt", host);
            throw new BusinessRuleException(
                    "De mail kon niet verzonden worden: mailserver \"" + host + "\" is"
                    + " onbereikbaar of weigert de aanmelding. Op hosting die SMTP blokkeert"
                    + " (Railway onder Pro) helpt alleen de Brevo-route (BREVO_API_KEY)."
                    + " De offerte staat nog klaar en is niet als verzonden gemarkeerd.");
        }

        LOG.infof("Offerte %s verstuurd (portaallink opgenomen)", order.number());
        return null;
    }

    private static String documentName(SalesOrder order) {
        return order.isCreditNote() ? "Creditnota" : order.isInvoice() ? "Factuur" : "Offerte";
    }

    /**
     * The team's copy of a document that just left: who got it, what is in
     * it and for how much, with the same PDF attached. Its failure is logged
     * and never reaches the user: the customer mail already went out and
     * the document must not look unsent because of a second, internal mail.
     */
    void sendSalesCopy(SalesOrder order, Customer customer, String portalUrl,
                       QuoteDocumentRenderer.Document document, String personalMessage,
                       List<DeliveryLine> deliveryLines, Summary summary) {
        sendSalesCopy(order, customer, portalUrl, document, personalMessage, null, deliveryLines, summary);
    }

    void sendSalesCopy(SalesOrder order, Customer customer, String portalUrl,
                       QuoteDocumentRenderer.Document document, String personalMessage, String extraMessage,
                       List<DeliveryLine> deliveryLines, Summary summary) {
        String recipient = salesCopy.map(String::strip).filter(value -> !value.isEmpty()).orElse(null);
        if (recipient == null) return;
        try {
            String subject = documentName(order) + " " + order.numberOrConcept() + " verzonden naar "
                    + (notBlank(customer.company()) ? customer.company() : customer.email());
            String html = salesCopyHtml(order, customer, portalUrl, personalMessage, extraMessage, deliveryLines,
                    summary == null ? Summary.none() : summary);
            if (!mock && !brevoApiKey.orElse("").isBlank()) {
                sendViaBrevo(recipient, subject, html, null, document);
            } else {
                mailer.send(Mail.withHtml(recipient, subject, html)
                        .addAttachment(document.filename(), document.content(), document.contentType()));
            }
            LOG.infof("Teamkopie van %s %s naar %s", documentName(order), order.number(), recipient);
        } catch (Exception exception) {
            LOG.errorf(exception, "Teamkopie van %s %s kon niet gemaild worden", documentName(order), order.number());
        }
    }

    String salesCopyHtml(SalesOrder order, Customer customer, String portalUrl, String personalMessage,
                         List<DeliveryLine> deliveryLines, Summary summary) {
        return salesCopyHtml(order, customer, portalUrl, personalMessage, null, deliveryLines, summary);
    }

    String salesCopyHtml(SalesOrder order, Customer customer, String portalUrl, String personalMessage,
                         String extraMessage, List<DeliveryLine> deliveryLines, Summary summary) {
        List<Map<String, String>> lines = new ArrayList<>();
        for (var line : summary.lines()) lines.add(Map.of(
                "description", line.description() == null ? "" : line.description(),
                "quantity", line.unavailable() ? "-" : DocumentFormat.amount(java.math.BigDecimal.valueOf(line.quantity())),
                "net", line.unavailable() ? "-" : line.net() == null ? "" : DocumentFormat.money(line.net()) + " EUR",
                "unavailableText", line.unavailable() ? DocumentText.of(Language.NL).get("lineUnavailable") : "",
                "requestedQuantityText", requestedQuantityText(line.unavailable(), line.requestedQuantity(),
                        line.packaging(), Language.NL)));
        for (var extra : summary.extraLines()) lines.add(Map.of(
                "description", Objects.toString(extra.description(), ""),
                "quantity", extra.quantity() == null ? "" : extra.quantity().stripTrailingZeros().toPlainString().replace('.', ','),
                "net", DocumentFormat.money(extra.total()) + " EUR",
                "unavailableText", "", "requestedQuantityText", ""));
        return quoteSentInternalTemplate
                .data("documentName", documentName(order))
                .data("claim", order.isClaimDocument())
                .data("creditedNumber", order.isCreditNote() ? creditedNumber(order) : null)
                .data("creditReason", order.creditReason() == null ? null : order.creditReason().dutchLabel())
                .data("logoUrl", BRAND_LOGO_URL)
                .data("order", order)
                .data("customer", customer)
                .data("customerLanguage", customer.language() == null ? "" : customer.language().code().toUpperCase(Locale.ROOT))
                .data("portalUrl", portalUrl)
                .data("erpUrl", portalBaseUrl.replaceAll("/+$", "") + "/sales/" + order.id())
                .data("personalMessage", personalMessage)
                .data("extraMessage", extraMessage == null || extraMessage.isBlank() ? null : extraMessage.strip())
                .data("deliveryLines", deliveryRows(deliveryLines, Language.NL))
                .data("lines", lines)
                .data("pieces", DocumentFormat.amount(java.math.BigDecimal.valueOf(summary.pieces())))
                .data("lineCount", summary.lineCount())
                .data("goodsTotal", summary.goodsTotal() == null ? null : DocumentFormat.money(summary.goodsTotal()))
                .data("shippingTotal", summary.shippingTotal() == null ? null : DocumentFormat.money(summary.shippingTotal()))
                .data("total", summary.total() == null ? null : DocumentFormat.money(summary.total()))
                .data("advanceAgreement", summary.advanceAgreement() != null)
                .data("advanceSchedule", advanceRows(summary.advanceAgreement(), Language.NL))
                .data("advanceSettlementNotice", advanceSettlementNotice(summary.advanceAgreement(), Language.NL))
                .data("validUntil", order.isClaimDocument() || order.validUntil() == null ? null : DocumentText.date(order.validUntil(), Language.NL))
                .data("sentAgain", order.sentAt() != null)
                .render();
    }

    public record DeliveryRow(String description, String term, boolean known, boolean unavailable,
                              String requestedQuantityText) {}

    static List<DeliveryRow> deliveryRows(List<DeliveryLine> lines, Language language) {
        return lines.stream().map(line -> new DeliveryRow(line.description(),
                line.unavailable() ? null : line.term(), line.known(), line.unavailable(),
                requestedQuantityText(line.unavailable(), line.requestedQuantity(), line.packaging(), language)))
                .toList();
    }

    /** A plain piece keeps its long-standing sentence; any other unit says what was counted. */
    private static String requestedQuantityText(boolean unavailable, Integer requested,
                                                be.enrosed.catalog.domain.Packaging packaging, Language language) {
        if (!unavailable || requested == null || requested <= 0) return "";
        var text = DocumentText.of(language);
        boolean plainPiece = !SalesUnitText.displayBasis(packaging) && !SalesUnitText.unknownBasis(packaging)
                && UnitNames.DEFAULT.equals(SalesUnitText.unitKey(packaging));
        return plainPiece ? text.get("lineRequestedQuantity").formatted(requested)
                : text.get("salesRequestedUnits").formatted(SalesUnitText.quantity(packaging, requested, language));
    }

    private static List<Map<String, String>> advanceRows(AdvanceAgreement agreement, Language language) {
        if (agreement == null) return List.of();
        return agreement.rows().stream().map(row -> Map.of(
                "label", row.label(),
                "percentage", row.percentage() == null ? "-" : row.percentage().stripTrailingZeros().toPlainString() + "%",
                "amount", DocumentFormat.eur(row.amountEur()),
                "dueDate", row.dueDate() == null ? "-" : DocumentText.date(row.dueDate(), language))).toList();
    }

    private static String advanceSettlementNotice(AdvanceAgreement agreement, Language language) {
        if (agreement == null) return null;
        var text = DocumentText.of(language);
        return agreement.sharePct() == null ? text.get("advanceAgreementSettlementUnspecified")
                : text.get("advanceAgreementSettlement").formatted(agreement.sharePct().stripTrailingZeros().toPlainString());
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    @Override
    public void sendCancellation(SalesOrder order, Customer customer, String portalUrl, String message) {
        /* A website order is cancelled as an order, in the language of the page it was placed
           on, to the login that ordered and with My orders as the place to go. */
        Addressee addressee = addressee(order, customer);
        boolean webOrder = addressee.webOrder();
        Language language = addressee.language();
        Map<String, String> text = DocumentText.of(language);
        /* A website request that was never answered: the customer only ever saw
           their own request, so the mail speaks of the request, not of an offer
           they never received, and points them to a fresh request rather than to
           us. A quote we made ourselves is a quote, sent or not. */
        boolean request = !webOrder && order.sentAt() == null && SalesOrderService.isWebsiteRequest(order);
        String subject = text.get(webOrder ? "mailSubjectOrderCancelled"
                : request ? "mailSubjectRequestCancelled" : "mailSubjectCancelled").formatted(order.number());
        String body = cancellationMailTemplate
                .data("languageCode", language.code())
                .data("logoUrl", BRAND_LOGO_URL)
                .data("websiteUrl", websiteHome(language))
                .data("customer", customer)
                .data("kicker", order.number())
                .data("title", text.get(webOrder ? "mailOrderCancelledTitle"
                        : request ? "mailRequestCancelledTitle" : "mailCancelledTitle"))
                .data("intro", text.get(webOrder ? "mailOrderCancelledIntro"
                        : request ? "mailRequestCancelledIntro" : "mailCancelledIntro").formatted(order.number()))
                .data("message", message == null || message.isBlank() ? null : message.strip())
                .data("whatNowTitle", text.get("mailCancelledWhatNowTitle"))
                .data("whatNow", text.get(webOrder ? "mailOrderCancelledWhatNow"
                        : request ? "mailRequestCancelledWhatNow" : "mailCancelledWhatNow"))
                .data("buttonUrl", websitePage(language, webOrder ? "account" : request ? "quote" : "contact"))
                .data("buttonLabel", text.get(webOrder ? "mailOrderButton"
                        : request ? "mailCancelledButtonRequest" : "mailCancelledButtonContact"))
                /* The portal line speaks of a quotation page; for an order My orders is the place. */
                .data("portalUrl", webOrder || portalUrl == null || portalUrl.isBlank() ? null : portalUrl)
                .data("t", text)
                .render();
        sendDocument(addressee.to(), addressee.cc(), subject, body, null, order, order.number(), false,
                () -> deliverWithoutAttachment(addressee.to(), addressee.cc(), subject, body, order.number()));
    }

    /** Whom a customer mail about this document goes to, and whether the document is this customer's website order. */
    private record Addressee(String to, String cc, Language language, boolean webOrder) {}

    /**
     * A document without a website-order row mails the customer record, as always. A row that
     * was placed for another customer is ignored: staff re-linked the document, so it is the
     * new customer's plain quote.
     */
    private Addressee addressee(SalesOrder order, Customer customer) {
        Addressee plain = new Addressee(customer.email(), null, customer.language(), false);
        if (order.id() == null || webOrders == null || !webOrders.isResolvable()
                || webOrderRecipients == null || !webOrderRecipients.isResolvable()) return plain;
        var row = webOrders.get().find(order.id()).orElse(null);
        if (row == null || row.customerId() == null || !Objects.equals(row.customerId(), order.customerId())) return plain;
        var recipient = webOrderRecipients.get().of(order, customer);
        return new Addressee(recipient.to(), recipient.cc(), recipient.language(), true);
    }

    @Override
    public void sendOrderReceived(CustomerOrderMailer.OrderMail mail) {
        sendOrderMail(mail, true);
    }

    @Override
    public void sendOrderInProcessing(CustomerOrderMailer.OrderMail mail) {
        sendOrderMail(mail, false);
    }

    /**
     * Same route as the cancellation mail. In a deployed environment the mock
     * mailer refuses, so staff see on the order that nothing reached the customer.
     */
    private void sendOrderMail(CustomerOrderMailer.OrderMail mail, boolean received) {
        String subject = DocumentText.of(mail.language())
                .get(received ? "mailOrderReceivedSubject" : "mailOrderProcessingSubject").formatted(mail.number());
        String html = orderMailHtml(mail, received);
        /* Before the test-mode refusal: in test mode only the example mailbox takes it, and that never sends out. */
        sendDocument(mail.to(), null, subject, html, null, null, mail.number(), false, () -> {
            if (mock && io.quarkus.runtime.LaunchMode.current() == io.quarkus.runtime.LaunchMode.NORMAL) {
                throw new BusinessRuleException("De mailer staat in testmodus; de e-mail aan de klant is niet verstuurd");
            }
            return deliverWithoutAttachment(mail.to(), null, subject, html, mail.number());
        });
    }

    /** Received: what was ordered, where it goes and that it can still be changed. In processing: what happens next. */
    String orderMailHtml(CustomerOrderMailer.OrderMail mail, boolean received) {
        Language language = mail.language();
        Map<String, String> text = DocumentText.of(language);
        List<Map<String, String>> lines = new ArrayList<>();
        List<Map<String, Object>> totals = new ArrayList<>();
        if (received) {
            for (CustomerOrderMailer.Line line : mail.lines()) {
                lines.add(Map.of(
                        "description", line.description() == null ? "" : line.description(),
                        "quantity", orderQuantity(line, text),
                        "net", line.net() == null ? text.get("mailOrderShippingToConfirm") : euro(line.net(), language)));
            }
            /* Collection without a charge has no delivery costs to name. */
            if (mail.shippingToConfirm()) {
                totals.add(totalRow(text.get("mailOrderDeliveryCosts"), text.get("mailOrderShippingToConfirm"), false));
            } else if (mail.shipping() != null && !(mail.pickup() && mail.shipping().signum() == 0)) {
                totals.add(totalRow(text.get("mailOrderDeliveryCosts"), euro(mail.shipping(), language), false));
            }
            if (mail.totalExclVat() != null && mail.vatAmount() != null && mail.totalInclVat() != null) {
                totals.add(totalRow(text.get("mailOrderTotalExclVat"), euro(mail.totalExclVat(), language), false));
                totals.add(totalRow(text.get("vat"), euro(mail.vatAmount(), language), false));
                totals.add(totalRow(text.get("totalInclVat"), euro(mail.totalInclVat(), language), true));
            }
        }
        return orderMailTemplate
                .data("languageCode", language.code())
                .data("logoUrl", BRAND_LOGO_URL)
                .data("websiteUrl", websiteHome(language))
                .data("kicker", text.get("mailOrderKicker").formatted(mail.number()))
                .data("title", text.get(received ? "mailOrderReceivedTitle" : "mailOrderProcessingTitle"))
                .data("contact", notBlank(mail.contactName()) ? mail.contactName().strip() : null)
                .data("intro", text.get(received ? "mailOrderReceivedIntro" : "mailOrderProcessingIntro")
                        .formatted(mail.number()))
                .data("summaryTitle", text.get("mailOrderSummaryTitle"))
                .data("lines", lines)
                .data("totals", totals)
                .data("deliveryTitle", text.get(mail.pickup() ? "mailOrderPickup" : "delivery"))
                .data("deliveryLine", received && notBlank(mail.deliveryLine()) ? mail.deliveryLine().strip() : null)
                .data("paragraph", text.get(received ? "mailOrderReceivedChange" : "mailOrderProcessingNext"))
                .data("buttonUrl", websitePage(language, "account"))
                .data("buttonLabel", text.get("mailOrderButton"))
                .data("t", text)
                .render();
    }

    /**
     * "4 dozen × 24" when the carton content is known, the cartons alone when it is not; a line
     * not sold per carton brings its own words ("3 stolpen").
     */
    private static String orderQuantity(CustomerOrderMailer.Line line, Map<String, String> text) {
        if (line.quantityText() != null && !line.quantityText().isBlank()) return line.quantityText();
        if (line.cartons() != null && line.cartons() > 0) {
            String cartons = line.cartons() + " " + text.get("mailOrderCartons");
            return line.piecesPerCarton() != null && line.piecesPerCarton() > 0
                    ? cartons + " × " + line.piecesPerCarton() : cartons;
        }
        return line.quantity() > 0 ? String.valueOf(line.quantity()) : "";
    }

    private static Map<String, Object> totalRow(String label, String value, boolean strong) {
        return Map.of("label", label, "value", value, "strong", strong);
    }

    private static String euro(java.math.BigDecimal amount, Language language) {
        return DocumentText.money(amount, language) + " EUR";
    }

    /** The website page in the customer's language: English lives at the root, the others under their code. */
    private String websiteHome(Language language) {
        String base = websiteBaseUrl.replaceAll("/+$", "");
        return base + (language == Language.EN ? "/" : "/" + language.code() + "/");
    }

    String websitePage(Language language, String page) {
        return websiteHome(language) + page + "/";
    }

    private String deliverWithoutAttachment(String to, String cc, String subject, String body, String number) {
        if (mock) {
            mailer.send(customerMail(to, cc, subject, body));
            LOG.warnf("MAILER STAAT IN TESTMODUS - er vertrok GEEN klantmail voor %s.", number);
            return null;
        }
        String brevoKey = brevoApiKey.orElse("").trim();
        if (!brevoKey.isEmpty()) {
            try {
                String id = sendViaBrevo(to, cc, subject, body, null, null);
                LOG.infof("Klantmail voor %s via Brevo verstuurd", number);
                return id;
            } catch (Exception e) {
                LOG.errorf(e, "Klantmail voor %s via Brevo mislukt", number);
                throw new BusinessRuleException(
                        "De mail kon niet verzonden worden via de maildienst: " + e.getMessage());
            }
        }
        if (host.isBlank() || host.endsWith("example.com")) {
            throw new BusinessRuleException("Er is geen mailserver ingesteld; de mail kan niet vertrekken.");
        }
        mailer.send(customerMail(to, cc, subject, body));
        return null;
    }

    /**
     * The one-time link of a website login. It goes to the customer alone: no office copy on
     * any route, because whoever reads the copy could use the link. In a deployed environment
     * the mock mailer refuses, since it would write the link to the log.
     */
    @Override
    public void sendInvitation(CustomerAccountMailer.Invitation invitation) {
        if (mock && io.quarkus.runtime.LaunchMode.current() == io.quarkus.runtime.LaunchMode.NORMAL) {
            throw new BusinessRuleException("De mailer staat in testmodus; de link is niet verstuurd");
        }
        String subject = DocumentText.of(invitation.language()).get("mailAccountInviteSubject");
        String body = accountInviteHtml(invitation);
        if (mock) {
            mailer.send(Mail.withHtml(invitation.to(), subject, body));
            return;
        }
        String brevoKey = brevoApiKey.orElse("").trim();
        if (!brevoKey.isEmpty()) {
            try {
                sendViaBrevo(invitation.to(), subject, body, null, null);
            } catch (Exception e) {
                /* Never the provider's own words for this mail: staff read this text and it is
                   stored, and an answer that echoes the request would carry the one-time link. */
                throw new BusinessRuleException(e instanceof BrevoRefusal refusal
                        ? "De mail kon niet verzonden worden via de maildienst (status "
                                + refusal.status + ")"
                        : "De mail kon niet verzonden worden via de maildienst: de dienst is onbereikbaar");
            }
            return;
        }
        if (host.isBlank() || host.endsWith("example.com")) {
            throw new BusinessRuleException("Er is geen mailserver ingesteld; de mail kan niet vertrekken.");
        }
        try {
            mailer.send(Mail.withHtml(invitation.to(), subject, body));
        } catch (RuntimeException e) {
            throw new BusinessRuleException("De mail kon niet verzonden worden: mailserver \"" + host
                    + "\" is onbereikbaar of weigert de aanmelding.");
        }
    }

    /** Three wordings in one template, so that no mail says anything false about a password. */
    String accountInviteHtml(CustomerAccountMailer.Invitation invitation) {
        Language language = invitation.language();
        Map<String, String> text = DocumentText.of(language);
        boolean first = invitation.kind() == CustomerAccountMailer.Kind.FIRST;
        /* The token sits in the fragment: it reaches neither the website's logs nor a Referer. */
        String link = CustomerAccountMailer.activationLink(websiteBaseUrl, language, invitation.token());
        return accountInviteTemplate
                .data("languageCode", language.code())
                .data("logoUrl", BRAND_LOGO_URL)
                .data("websiteUrl", websiteHome(language))
                .data("kicker", text.get("mailAccountInviteKicker"))
                .data("title", text.get(first ? "mailAccountInviteTitle" : "mailAccountInviteTitleNewLink"))
                .data("contact", notBlank(invitation.contactName()) ? invitation.contactName().strip() : null)
                .data("intro", text.get(first ? "mailAccountInviteIntro" : "mailAccountInviteIntroNewLink")
                        .formatted(invitation.company()))
                .data("whatTitle", text.get("mailAccountInviteWhatTitle"))
                .data("what", text.get("mailAccountInviteWhat"))
                .data("buttonUrl", link)
                .data("buttonLabel", text.get("mailAccountInviteButton"))
                .data("expiry", text.get("mailAccountInviteExpiry").formatted(invitation.validDays()))
                .data("keepsPassword", invitation.kind() == CustomerAccountMailer.Kind.NEW_LINK_KEEPS_PASSWORD
                        ? text.get("mailAccountInviteKeepsPassword") : null)
                .data("fallback", text.get("mailAccountInviteFallback"))
                .data("ignore", text.get("mailAccountInviteIgnore"))
                .data("t", text)
                .render();
    }

    /** A website order can copy the customer's other address. The team gets its own separate notices. */
    private Mail customerMail(String to, String cc, String subject, String body) {
        Mail mail = Mail.withHtml(to, subject, body);
        if (cc != null) mail.addCc(cc);
        return mail;
    }

    private static String escape(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    @Override
    public void notifyInternal(String subject, String body) {
        /* Portal actions must not fail when the notification provider is down. */
        try {
            sendInternal(subject, body);
        } catch (RuntimeException exception) {
            LOG.errorf(exception, "Interne melding kon niet gemaild worden");
        }
    }

    /** The team mailbox for styled notices; the plain internal recipient when none is configured. */
    String teamRecipient() {
        return salesCopy.map(String::strip).filter(value -> !value.isEmpty()).orElse(internalRecipient);
    }

    @Override
    public void sendTeamNotice(TeamNotice notice) {
        String recipient = teamRecipient();
        try {
            String html = teamNoticeHtml(notice);
            if (!mock && !brevoApiKey.orElse("").isBlank()) {
                sendViaBrevo(recipient, notice.subject(), html, null, null);
            } else {
                mailer.send(Mail.withHtml(recipient, notice.subject(), html)
                        .setText(notice.textFallback() == null ? "" : notice.textFallback()));
            }
            LOG.infof("Teammelding naar %s: %s", recipient, notice.subject());
        } catch (Exception e) {
            throw new IllegalStateException("Teammelding kon niet gemaild worden", e);
        }
    }

    String teamNoticeHtml(TeamNotice notice) {
        return teamNoticeTemplate
                .data("logoUrl", BRAND_LOGO_URL)
                .data("notice", notice)
                .render();
    }

    @Override
    public void sendInternal(String subject, String body) {
        try {
            if (!mock && !brevoApiKey.orElse("").isBlank()) {
                sendViaBrevo(internalRecipient, subject, null, body, null);
            } else {
                mailer.send(Mail.withText(internalRecipient, subject, body));
            }
            LOG.infof("Interne melding: %s", subject);
        } catch (Exception e) {
            throw new IllegalStateException("Interne melding kon niet gemaild worden", e);
        }
    }

    /**
     * Pushes one mail through the Brevo API.
     *
     * Deliberately without a client library: it is a single POST with a JSON
     * body, and every extra dependency is one more thing that can break.
     */
    private String sendViaBrevo(String to, String subject, String html, String text,
                              QuoteDocumentRenderer.Document attachment) throws Exception {
        return sendViaBrevo(to, null, subject, html, text, attachment);
    }

    private String sendViaBrevo(String to, String cc, String subject, String html, String text,
                              QuoteDocumentRenderer.Document attachment) throws Exception {
        Map<String, Object> payload = brevoPayload(to, subject, html, text, attachment);
        /* The visible copy of a website order's mail; every other mail has none. */
        if (cc != null) payload.put("cc", List.of(Map.of("email", cc)));

        BrevoAnswer answer = postToBrevo(payload);
        if (answer.status() >= 300) {
            /* Brevo explains in the body what is wrong ("sender not valid",
               quota exhausted); exactly what the administrator needs to read. */
            String detail = answer.body() == null ? "" : answer.body();
            throw new BrevoRefusal(answer.status(),
                    "maildienst antwoordde " + answer.status()
                    + (detail.isBlank() ? "" : " - " + detail.substring(0, Math.min(300, detail.length()))));
        }
        // A missing or unreadable Message-ID cannot undo an accepted send.
        try {
            return JSON.readTree(answer.body()).path("messageId").asText(null);
        } catch (Exception unreadable) {
            return null;
        }
    }

    /** What the mail provider answered; the body is the provider's own text. */
    public record BrevoAnswer(int status, String body) {}

    /** The one call that leaves the building; tests answer in its place. */
    protected BrevoAnswer postToBrevo(Map<String, Object> payload) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(BREVO_ENDPOINT)
                .timeout(Duration.ofSeconds(25))
                .header("api-key", brevoApiKey.orElse(""))
                .header("content-type", "application/json")
                .header("accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        JSON.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        return new BrevoAnswer(response.statusCode(), response.body());
    }

    /** A refusal by the mail provider; the message holds the provider's text, the status does not. */
    private static final class BrevoRefusal extends IllegalStateException {
        private final int status;

        private BrevoRefusal(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    protected Map<String, Object> brevoPayload(String to, String subject, String html, String text,
                                               QuoteDocumentRenderer.Document attachment) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sender", Map.of("name", senderName(), "email", senderEmail()));
        payload.put("to", List.of(Map.of("email", to)));
        payload.put("subject", subject);
        if (html != null) {
            payload.put("htmlContent", html);
        } else {
            payload.put("textContent", text);
        }
        if (attachment != null) {
            payload.put("attachment", List.of(Map.of(
                    "name", attachment.filename(),
                    "content", Base64.getEncoder().encodeToString(attachment.content()))));
        }
        return payload;
    }

    private String senderName() {
        int bracket = from.indexOf('<');
        String name = bracket > 0 ? from.substring(0, bracket).trim() : "";
        return name.isBlank() ? "Enrosed BV" : name;
    }

    private String senderEmail() {
        int open = from.indexOf('<');
        int close = from.indexOf('>');
        return open >= 0 && close > open ? from.substring(open + 1, close).trim() : from.trim();
    }
}
