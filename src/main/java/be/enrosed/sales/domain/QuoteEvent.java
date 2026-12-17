package be.enrosed.sales.domain;

import java.time.Instant;

/**
 * One step in the life of a quote.
 *
 * An order's status says where it stands NOW, not how it got there. For a
 * quote that went back and forth three times, the second is exactly what you
 * need: what did the customer propose, what did we adopt, and when. Without
 * that trail an order cannot be explained a week later - not to the customer
 * and not to ourselves.
 *
 * Events are only appended, never changed or deleted. A withdrawn proposal
 * stays too: that it was withdrawn is itself a step in the story.
 */
public record QuoteEvent(
        Long id,
        Long salesOrderId,
        Type type,
        Instant at,
        /** Who did it: our username or the name the customer typed. */
        String actor,
        /** Whether it came from the customer side; drives how it shows on screen. */
        boolean byCustomer,
        /** Korte omschrijving in gewone taal. */
        String summary,
        /** Whatever else belongs to it, for instance the changed quantities. */
        String detail
) {

    public enum Type {
        OPGEMAAKT,
        VERSTUURD,
        UITGEREIKT,
        BEKEKEN,
        VOORSTEL,
        VOORSTEL_INGETROKKEN,
        VOORSTEL_OVERGENOMEN,
        VOORSTEL_AFGEWEZEN,
        GETEKEND,
        AFGEWEZEN,
        HEROPEND,
        /** We withdrew the quote; the detail carries what we told the customer. */
        GEANNULEERD,
        LEVERTERMIJN_INGEVULD,
        VRACHT_INGEVULD,
        GEFACTUREERD,
        BESTELLING_VERZONDEN,
        /** A confirmed quantity correction on an invoice whose goods already left. */
        VOORRAAD_GECORRIGEERD,
        BETAALD,
        /** Tied to, or cut loose from, the container a partner co-finances. */
        PARTNER_GEKOPPELD,
        /** On an invoice: a credit note was made, issued, reopened or cancelled against it. */
        GECREDITEERD,
        /** A credit note's balance was offset against an invoice, on both documents. */
        VERREKEND,
        /** The credited goods came back into the warehouse. */
        GOEDEREN_RETOUR,
        /** A logged-in customer placed this document as an order on the website. */
        KLANT_BESTELD,
        /** The customer changed that order before we took it; the detail lists what changed. */
        KLANT_GEWIJZIGD,
        /** We took the website order into processing; from here the customer can no longer change it. */
        IN_VERWERKING
    }
}
