package be.enrosed.sales.application.port.out;

import be.enrosed.sales.domain.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The sales side's outbound ports, kept together. */
public interface SalesRepositories {

    interface Customers {
        List<Customer> findAll();
        Optional<Customer> findById(long id);
        /** The customers with these ids, each as {@link #findById} reads it, by id; an unknown id is left out. */
        default Map<Long, Customer> findAllById(java.util.Collection<Long> ids) {
            Map<Long, Customer> found = new java.util.HashMap<>();
            for (Long id : ids) if (id != null) findById(id).ifPresent(customer -> found.put(id, customer));
            return found;
        }
        default Map<Long, String> companyNames(java.util.Collection<Long> ids) {
            Map<Long, String> names = new java.util.HashMap<>();
            findAllById(ids).forEach((id, customer) -> names.put(id, customer.company()));
            return names;
        }
        Customer save(Customer customer);
        void deleteById(long id);
    }

    interface Countries {
        List<Country> findAll();
        Optional<Country> findByCode(String code);
        /** The countries with these codes, each as {@link #findByCode} reads it, by code; an unknown code is left out. */
        default Map<String, Country> findAllByCode(java.util.Collection<String> codes) {
            Map<String, Country> found = new java.util.HashMap<>();
            for (String code : codes) if (code != null) findByCode(code).ifPresent(country -> found.put(code, country));
            return found;
        }
        Country save(Country country);
        void deleteByCode(String code);
    }

    interface Tiers {
        List<DiscountTier> findByScope(TierScope scope);
        List<DiscountTier> findByScopeAndProduct(TierScope scope, long productId);
        void replaceScope(TierScope scope, List<DiscountTier> tiers);
        void replaceProduct(TierScope scope, long productId, List<DiscountTier> tiers);
    }

    interface Orders {
        List<SalesOrder> findAll();
        /** A single customer, including archived documents but never the trash. */
        List<SalesOrder> forCustomer(long customerId);
        /** Serialises number selection and manual renumbering until the surrounding transaction completes. */
        default void lockNumbers() {}
        /** A number a document holds, deleted rows included; the type says which series it belongs to. */
        record ReservedNumber(long id, String number, DocumentType docType) {
            public boolean invoice() { return docType == DocumentType.FACTUUR; }
        }
        default List<ReservedNumber> numbersIncludingDeleted() {
            return findAll().stream().map(o -> new ReservedNumber(o.id(), o.number(), o.docType())).toList();
        }
        Optional<SalesOrder> findById(long id);
        /**
         * The documents with these ids, each as {@link #findById} reads it, in no particular order; an id without a
         * document (deleted, or never made) is left out. One read for all of them instead of one per id (2026-12-18).
         */
        default List<SalesOrder> findAllById(java.util.Collection<Long> ids) {
            return ids.stream().distinct().map(this::findById).flatMap(Optional::stream).toList();
        }
        /** Serialises workflows that may create a derived invoice or delete its source quote. */
        default void lockById(long id) {}
        Optional<SalesOrder> findByPortalToken(String token);
        long countByCustomer(long customerId);
        /** How many documents carry the sales channel or fair code, regardless of case; deleted ones do not count. */
        long countBySalesChannel(String code);
        boolean existsBySourceQuoteId(long sourceQuoteId);
        /** Saves a document that exists; a new one is made with {@link #create}. */
        SalesOrder save(SalesOrder order);
        /**
         * Makes a new document with the rule its automatic pallets are counted by, for good: no
         * later save changes it (sales_order.palletcountrule).
         */
        SalesOrder create(SalesOrder order, PalletCountRule palletRule);
        /** The rule a document was made with, deleted ones included; a row without one counts strict. */
        PalletCountRule palletCountRule(long id);
        /** {@link #palletCountRule} of every document in one read, for pricing a page of them. */
        java.util.Map<Long, PalletCountRule> palletCountRules();
        void deleteById(long id);
        /**
         * Puts a document in the archive (a moment) or back on the working
         * list (null). Kept apart from {@link #save} so no ordinary edit can
         * archive or unarchive by accident.
         */
        default void setArchivedAt(long id, java.time.Instant at) {
            throw new UnsupportedOperationException("archive not supported by this adapter");
        }
        /**
         * Writes the stock cost of the pieces that left at shipment on every available line of this product. Kept
         * apart from {@link #save}, which never writes it, so no client input can change it.
         */
        default void setLineStockCost(long orderId, long productId, java.math.BigDecimal unitCostEur) {}
    }

    interface Revisions {
        List<QuoteRevision> findByOrder(long salesOrderId);
        List<QuoteRevision> findPending();
        List<QuoteRevision> findApproved();
        Optional<QuoteRevision> findById(long id);
        QuoteRevision save(QuoteRevision revision);
        void deleteByOrder(long salesOrderId);
    }

    /** The history of a quote. Append and read only. */
    interface Events {
        List<QuoteEvent> findByOrder(long salesOrderId);
        /** The events of these types of several documents in one read, by document id; a document without any is absent. */
        Map<Long, List<QuoteEvent>> findByOrders(java.util.Collection<Long> salesOrderIds, java.util.Set<QuoteEvent.Type> types);
        QuoteEvent add(QuoteEvent event);
        void deleteByOrder(long salesOrderId);
    }
}
