package be.enrosed.sales.domain;

import be.enrosed.shared.DocumentFormat;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Collection;
import java.util.Comparator;
import java.util.Set;

/**
 * When a quote, invoice or credit note left concept, and so which rule it reads by. Before the release
 * of the two decimals (DocumentFormat.LEGACY_UNTIL) a price that follows the catalogue was cost + markup
 * rounded half up, and the PDF printed piece prices with three decimals; from then on that price rounds
 * up to the cent and every amount reads two decimals, rounded up (the owner's rule of 2026-12-17).
 *
 * One rule for the price of a line without its own price (SalesPricingCalculator) and for the look
 * of the PDF (PdfQuoteRenderer), so the two never disagree on a document.
 */
public final class LeftConcept {

    private LeftConcept() {}

    private static final ZoneId BRUSSELS = ZoneId.of("Europe/Brussels");

    /** The steps by which a document leaves concept. */
    private static final Set<QuoteEvent.Type> LEAVING = Set.of(QuoteEvent.Type.VERSTUURD, QuoteEvent.Type.UITGEREIKT);

    /** The steps that put a document back on concept: a reopening, or a customer proposal we adopted. */
    private static final Set<QuoteEvent.Type> BACK_TO_CONCEPT =
            Set.of(QuoteEvent.Type.HEROPEND, QuoteEvent.Type.VOORSTEL_OVERGENOMEN);

    /** The event types {@link #moment} reads; a page loads only these. */
    public static final Set<QuoteEvent.Type> TYPES = Set.of(QuoteEvent.Type.VERSTUURD, QuoteEvent.Type.UITGEREIKT,
            QuoteEvent.Type.GETEKEND, QuoteEvent.Type.HEROPEND, QuoteEvent.Type.VOORSTEL_OVERGENOMEN);

    /**
     * The moment this document left concept: the first sending or issuing since it was last put back
     * on concept. Mailing an issued invoice later never moves it. Without such a step in its history
     * (older data, a document made already issued) its sentAt; for a quote that never was sent and was
     * agreed outside the link, the moment staff noted the agreement; else its document date. Null for
     * a concept: it has not left, and reads by the rule of now.
     *
     * @param events the document's history, in any order; other types are ignored
     */
    public static Instant moment(SalesOrder order, Collection<QuoteEvent> events) {
        if (order == null || order.status() == null || order.status() == QuoteStatus.CONCEPT) return null;
        Instant left = null;
        Instant agreed = null;
        if (events != null) {
            var ordered = events.stream().filter(event -> event.at() != null)
                    .sorted(Comparator.comparing(QuoteEvent::at)
                            .thenComparing(event -> event.id() == null ? Long.MAX_VALUE : event.id()))
                    .toList();
            for (QuoteEvent event : ordered) {
                if (BACK_TO_CONCEPT.contains(event.type())) left = agreed = null;
                else if (left == null && LEAVING.contains(event.type())) left = event.at();
                else if (agreed == null && event.type() == QuoteEvent.Type.GETEKEND) agreed = event.at();
            }
        }
        if (left != null) return left;
        if (order.sentAt() != null) return order.sentAt();
        if (agreed != null) return agreed;
        return order.orderDate() == null ? null : order.orderDate().atStartOfDay(BRUSSELS).toInstant();
    }

    /**
     * Whether a document that left concept at this moment reads by the rule from before LEGACY_UNTIL.
     * Null (a concept) is judged by now, so a concept reads the same before and after it is issued.
     */
    public static boolean beforeTwoDecimals(Instant left) {
        return (left == null ? Instant.now() : left).isBefore(DocumentFormat.LEGACY_UNTIL);
    }
}
