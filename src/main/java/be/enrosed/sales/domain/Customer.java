package be.enrosed.sales.domain;

import be.enrosed.shared.Language;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public record Customer(
        Long id,
        String company,
        String contact,
        String email,
        String phone,
        String vatNumber,
        String countryCode,
        /**
         * Language this customer receives their quote and mail in.
         *
         * Hangs on the customer, not the country: a Belgian customer may
         * want French or Dutch, and a buyer at a German company sometimes
         * prefers working in English.
         */
        Language language,
        String address,
        String postalCode,
        String city,
        String incoterm,
        String paymentTerms,
        String notes,
        LocalDate createdAt,
        /** A partner who co-orders containers at our landed cost and sells the goods at auction. */
        boolean partner,
        /** Our default share of that partner's auction profit, in percent; null means half. */
        BigDecimal partnerSharePct,
        /** The part of the landed cost the partner pays up front, in percent; null means all of it. */
        BigDecimal partnerCostPct,
        /**
         * Goods for this customer are cleared in the Netherlands through our limited fiscal
         * representative: the VAT on the supply shifts to the customer (art. 12.3 Wet OB) and
         * the documents name the representative.
         */
        boolean fiscalRepresentative,
        /** A sentence of our own that goes on every quote and invoice for this customer. */
        String invoiceNote,
        /** A CustomerCrmStatus code; null is a customer written before statuses existed, or "keep" from a client. */
        String crmStatus,
        /**
         * The kinds of contact we had with this customer, one per kind. Null means unknown
         * (a client that did not send them, a caller that does not care); an empty list
         * means none.
         */
        List<CustomerTouchpoint> touchpoints
) {
    /** Compatibility for callers written before partner customers existed. */
    public Customer(Long id, String company, String contact, String email, String phone,
                    String vatNumber, String countryCode, Language language, String address,
                    String postalCode, String city, String incoterm, String paymentTerms,
                    String notes, LocalDate createdAt) {
        this(id, company, contact, email, phone, vatNumber, countryCode, language, address,
                postalCode, city, incoterm, paymentTerms, notes, createdAt, false, null, null, false, null);
    }

    /** Compatibility for callers written before the fiscal representative existed. */
    public Customer(Long id, String company, String contact, String email, String phone,
                    String vatNumber, String countryCode, Language language, String address,
                    String postalCode, String city, String incoterm, String paymentTerms,
                    String notes, LocalDate createdAt, boolean partner, BigDecimal partnerSharePct,
                    BigDecimal partnerCostPct) {
        this(id, company, contact, email, phone, vatNumber, countryCode, language, address,
                postalCode, city, incoterm, paymentTerms, notes, createdAt, partner, partnerSharePct,
                partnerCostPct, false, null);
    }

    /** Compatibility for callers written before the CRM status and contact moments existed. */
    public Customer(Long id, String company, String contact, String email, String phone,
                    String vatNumber, String countryCode, Language language, String address,
                    String postalCode, String city, String incoterm, String paymentTerms,
                    String notes, LocalDate createdAt, boolean partner, BigDecimal partnerSharePct,
                    BigDecimal partnerCostPct, boolean fiscalRepresentative, String invoiceNote) {
        this(id, company, contact, email, phone, vatNumber, countryCode, language, address,
                postalCode, city, incoterm, paymentTerms, notes, createdAt, partner, partnerSharePct,
                partnerCostPct, fiscalRepresentative, invoiceNote, null, null);
    }

    /** What a partner customer shares by default: half the profit unless agreed otherwise. */
    public BigDecimal partnerSharePctOrDefault() {
        return partnerSharePct != null ? partnerSharePct : new BigDecimal("50");
    }

    /** What a partner pays up front by default: the whole landed cost. */
    public BigDecimal partnerCostPctOrDefault() {
        return partnerCostPct != null ? partnerCostPct : new BigDecimal("100");
    }

    public Language language() {
        return language == null ? Language.NL : language;
    }

    /** A view for a single mail. The customer's saved preference remains the default. */
    public Customer withMailLanguage(Language mailLanguage) {
        if (mailLanguage == null || mailLanguage == language()) return this;
        return new Customer(id, company, contact, email, phone, vatNumber, countryCode, mailLanguage, address,
                postalCode, city, incoterm, paymentTerms, notes, createdAt, partner, partnerSharePct,
                partnerCostPct, fiscalRepresentative, invoiceNote, crmStatus, touchpoints);
    }

    /** The same customer delivered at another address: what a website order's freight is priced on. */
    public Customer withDeliveryAddress(String address, String postalCode, String city) {
        return new Customer(id, company, contact, email, phone, vatNumber, countryCode, language, address,
                postalCode, city, incoterm, paymentTerms, notes, createdAt, partner, partnerSharePct,
                partnerCostPct, fiscalRepresentative, invoiceNote, crmStatus, touchpoints);
    }

    /** The same customer with these contact moments: how the service hands them out with the person's name. */
    public Customer withTouchpoints(List<CustomerTouchpoint> touchpoints) {
        return new Customer(id, company, contact, email, phone, vatNumber, countryCode, language, address,
                postalCode, city, incoterm, paymentTerms, notes, createdAt, partner, partnerSharePct,
                partnerCostPct, fiscalRepresentative, invoiceNote, crmStatus, touchpoints);
    }

    /** The delivery block of a packing slip for one order; a blank contact keeps the record's. */
    public Customer withDelivery(String contact, String address, String postalCode, String city, String countryCode) {
        return new Customer(id, company, contact == null || contact.isBlank() ? this.contact : contact, email, phone,
                vatNumber, countryCode, language, address, postalCode, city, incoterm, paymentTerms, notes,
                createdAt, partner, partnerSharePct, partnerCostPct, fiscalRepresentative, invoiceNote,
                crmStatus, touchpoints);
    }
}
