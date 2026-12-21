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

import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

import static be.enrosed.research.CompanyResearch.Kind;

/** The caller supplies only a request ID. Never accept a search query, VAT number or website from a client. */
@ApplicationScoped
public class ResearchRequests {
    record Keys(String direct, String confirmed) {}
    record Subject(CompanyInput input, boolean open, Long buyerId) {
        Subject(CompanyInput input, boolean open) { this(input, open, null); }
        String key() { return buyerId == null ? input.fingerprint() : input.customerKey(buyerId); }
    }
    private final EntityManager em;

    public ResearchRequests(EntityManager em) { this.em = em; }

    Subject lookup(Kind kind, long id) {
        if (id <= 0) throw new NotFoundException();
        return switch (kind) {
            case LOGIN -> login(id);
            case CONTACT -> contact(id);
            case SALE -> sale(id);
            case CUSTOMER -> customer(id);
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

    /** Existing customers can request their own check, even without an application, sale or VAT number. */
    Subject customer(long id) {
        var row = em.find(SalesEntities.CustomerEntity.class, id);
        if (row == null) throw new NotFoundException();
        return new Subject(CompanyInput.create(row.company, row.countryCode, row.vatNumber, row.contact, false), true, id);
    }

    /** Read identifiers only. No orders, addresses or attachments. */
    Map<Long, Keys> customerIdentities() {
        Map<Long, Keys> keys = new HashMap<>();
        String entity = em.getMetamodel().entity(SalesEntities.CustomerEntity.class).getName();
        for (Object[] row : em.createQuery("select c.company,c.countryCode,c.vatNumber,c.contact,c.id from " + entity
                + " c", Object[].class).getResultList()) {
            CompanyInput input = CompanyInput.create((String) row[0], (String) row[1], (String) row[2], (String) row[3], false);
            Long id = (Long) row[4];
            keys.put(id, new Keys(input.customerKey(id), input.confirmedKey()));
        }
        return keys;
    }

    /** Other sources retain a single snapshot while their original request is linked. */
    Set<String> retainedIdentities() {
        Set<String> keys = new HashSet<>();
        for (Object[] row : em.createQuery("select r.companyName,r.companyCountryCode,r.vatNumber,r.contactName"
                + " from CustomerLoginRequestEntity r where r.source <> 'NEW_LINK' and r.status <> 'REJECTED'",
                Object[].class).getResultList()) {
            keys.add(CompanyInput.create((String) row[0], (String) row[1], (String) row[2], (String) row[3], false).fingerprint());
        }
        for (Object[] row : em.createQuery("select c.companyName,c.contactName,c.message from ContactInquiryEntity c"
                + " where c.status <> :spam", Object[].class).setParameter("spam", ContactInquiryStatus.SPAM).getResultList()) {
            String vat = CompanyInput.labelledVat((String) row[2]);
            keys.add(CompanyInput.create((String) row[0], null, vat, (String) row[1], vat != null).fingerprint());
        }
        return keys;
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
                order.status == QuoteStatus.CONCEPT && order.archivedAt == null, order.customerId);
    }
}
