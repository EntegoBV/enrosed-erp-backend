package be.enrosed.catalog.domain;

/**
 * Where a photo leads. The website, order app and printed catalogue can each open
 * with another photo, and quotes and invoices may print one chosen for them.
 * A photo that leads nowhere is still part of the series.
 */
public enum PhotoRole {
    WEBSITE,
    ORDER_APP,
    CATALOGUE,
    /**
     * The photo quotes and invoices print for this colour, chosen by hand. It
     * publishes nothing: no public feed reads it.
     */
    DOCUMENT
}
