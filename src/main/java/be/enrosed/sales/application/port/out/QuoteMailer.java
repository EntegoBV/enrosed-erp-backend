package be.enrosed.sales.application.port.out;

import be.enrosed.sales.domain.Customer;
import be.enrosed.sales.domain.PricedOrder;
import be.enrosed.sales.domain.SalesOrder;

import java.util.List;

/** Outbound port sending the quote to the customer. */
public interface QuoteMailer {

    /**
     * Per-line delivery term, as it will appear in the mail. The packaging
     * says what the requested quantity counts ("48 bowls"); null is a plain piece.
     */
    record DeliveryLine(String description, String term, boolean known, boolean unavailable, Integer requestedQuantity,
                        be.enrosed.catalog.domain.Packaging packaging) {
        public DeliveryLine(String description, String term, boolean known) { this(description, term, known, false, null); }
        public DeliveryLine(String description, String term, boolean known, boolean unavailable, Integer requestedQuantity) {
            this(description, term, known, unavailable, requestedQuantity, null);
        }
    }

    /**
     * Why this mail leaves, instead of a row of loose yes/no flags.
     *
     * The customer must read at the top what changed: a second sending that
     * looks identical to the first reads as a duplicate mail, and then
     * nobody checks whether anything was added.
     */
    record Notice(boolean deliveryTermsAdded, boolean freightPending, boolean freightAdded) {

        public static Notice none() {
            return new Notice(false, false, false);
        }

        /** Anything special to report, or is this a plain quote? */
        public boolean isPlain() {
            return !deliveryTermsAdded && !freightPending && !freightAdded;
        }
    }

    /** One quoted line as the office reads it back: our own description, the quantity, the net line amount. */
    record SummaryLine(String description, int quantity, java.math.BigDecimal net, boolean unavailable, Integer requestedQuantity,
                       be.enrosed.catalog.domain.Packaging packaging) {
        public SummaryLine(String description, int quantity, java.math.BigDecimal net) { this(description, quantity, net, false, null); }
        public SummaryLine(String description, int quantity, java.math.BigDecimal net, boolean unavailable, Integer requestedQuantity) {
            this(description, quantity, net, unavailable, requestedQuantity, null);
        }
    }

    /** Customer-safe frozen terms, without the container's costs or a final selling total. */
    record AdvanceTerm(String label, java.math.BigDecimal percentage, java.math.BigDecimal amountEur,
                       java.time.LocalDate dueDate) {}
    record AdvanceAgreement(java.math.BigDecimal sharePct, List<AdvanceTerm> rows) {
        public AdvanceAgreement { rows = List.copyOf(rows); }
    }

    /** The figures of the document for the team copy; never printed to the customer. */
    record Summary(int pieces, int lineCount, java.math.BigDecimal goodsTotal,
                   java.math.BigDecimal shippingTotal, java.math.BigDecimal total,
                   List<SummaryLine> lines, AdvanceAgreement advanceAgreement,
                   List<PricedOrder.ExtraLine> extraLines) {
        public Summary(int pieces, int lineCount, java.math.BigDecimal goodsTotal,
                       java.math.BigDecimal shippingTotal, java.math.BigDecimal total,
                       List<SummaryLine> lines) {
            this(pieces, lineCount, goodsTotal, shippingTotal, total, lines, null, List.of());
        }
        public static Summary none() {
            return new Summary(0, 0, null, null, null, List.of());
        }
    }

    void sendQuote(SalesOrder order, Customer customer, String portalUrl,
                   QuoteDocumentRenderer.Document document, String personalMessage,
                   List<DeliveryLine> deliveryLines, Notice notice, Summary summary);

    /**
     * The same quote mail with staff's extra words ("Versturen met AI": written with Claude, edited by hand) printed as
     * paragraphs after the opening sentence, in the customer mail and the team's copy; null or blank = the mail as before.
     */
    default void sendQuote(SalesOrder order, Customer customer, String portalUrl,
                           QuoteDocumentRenderer.Document document, String personalMessage,
                           List<DeliveryLine> deliveryLines, Notice notice, Summary summary, String extraMessage) {
        if (extraMessage != null && !extraMessage.isBlank()) {
            throw new UnsupportedOperationException("This mailer cannot add extra words to a quote mail");
        }
        sendQuote(order, customer, portalUrl, document, personalMessage, deliveryLines, notice, summary);
    }

    /** A quote mail as it would leave: to, cc (may be null), subject and the HTML body. */
    record Preview(String to, String cc, String subject, String html) {}

    /** The customer mail sendQuote would build, without sending anything; null where a mailer cannot show it. */
    default Preview previewQuote(SalesOrder order, Customer customer, String portalUrl, String personalMessage,
                                 String extraMessage, List<DeliveryLine> deliveryLines, Notice notice, Summary summary) {
        return null;
    }

    /** The invoice by mail: PDF attached, payment sentence in the body, no portal. */
    void sendInvoice(SalesOrder order, Customer customer,
                     QuoteDocumentRenderer.Document document, String personalMessage,
                     String paymentSentence, Summary summary);

    /** Tells the customer the quote is withdrawn; the portal link shows the same. */
    void sendCancellation(SalesOrder order, Customer customer, String portalUrl, String message);

    /** Message to ourselves when the customer acts on the quote. */
    void notifyInternal(String subject, String body);
}
