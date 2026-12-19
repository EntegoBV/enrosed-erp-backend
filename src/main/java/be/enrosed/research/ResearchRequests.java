package be.enrosed.research;

import be.enrosed.account.CustomerLoginRequestEntity;
import be.enrosed.contact.ContactInquiryEntity;
import be.enrosed.contact.ContactInquiryStatus;
import be.enrosed.sales.adapter.out.persistence.SalesEntities;
import be.enrosed.sales.domain.DocumentType;
import be.enrosed.sales.domain.QuoteStatus;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.NotFoundException;

import static be.enrosed.research.CompanyResearch.Kind;

/** The caller supplies only a request ID. Never accept a search query, VAT number or website from a client. */
@ApplicationScoped
public class ResearchRequests {
    record Subject(CompanyInput input, boolean open) {}
    private final EntityManager em;

    public ResearchRequests(EntityManager em) { this.em = em; }

    Subject lookup(Kind kind, long id) {
        if (id <= 0) throw new NotFoundException();
        return switch (kind) {
            case LOGIN -> login(id);
            case CONTACT -> contact(id);
            case SALE -> sale(id);
        };
    }

    private Subject login(long id) {
        CustomerLoginRequestEntity row = CustomerLoginRequestEntity.findById(id);
        if (row == null) throw new NotFoundException();
        return loginSubject(row);
    }

    static Subject loginSubject(CustomerLoginRequestEntity row) {
        if ("NEW_LINK".equals(row.source)) return null;
        return new Subject(CompanyInput.create(row.companyName, row.companyCountryCode, row.vatNumber,
                row.contactName, false), "PENDING".equals(row.status));
    }

    private Subject contact(long id) {
        ContactInquiryEntity row = ContactInquiryEntity.findById(id);
        if (row == null) throw new NotFoundException();
        return contactSubject(row);
    }

    static Subject contactSubject(ContactInquiryEntity row) {
        if (row.status == ContactInquiryStatus.SPAM) return null;
        String vat = CompanyInput.labelledVat(row.message);
        return new Subject(CompanyInput.create(row.companyName, null, vat, row.contactName, vat != null),
                row.status == ContactInquiryStatus.NEW || row.status == ContactInquiryStatus.READ);
    }

    private Subject sale(long id) {
        var order = em.find(SalesEntities.SalesOrderEntity.class, id);
        if (order == null) throw new NotFoundException();
        if (order.customerId == null || order.docType != DocumentType.OFFERTE
                || !("WEBSITE".equals(order.salesChannel)
                || order.internalNotes != null && order.internalNotes.stripLeading().startsWith("[WEBSITE_AANVRAAG]"))) {
            return null;
        }
        var buyer = em.find(SalesEntities.CustomerEntity.class, order.customerId);
        if (buyer == null) return null;
        // A delivery can be in a different country. Only the buyer's own country belongs in this check.
        return new Subject(CompanyInput.create(buyer.company, buyer.countryCode, buyer.vatNumber, buyer.contact, false),
                order.status == QuoteStatus.CONCEPT && order.archivedAt == null);
    }
}
