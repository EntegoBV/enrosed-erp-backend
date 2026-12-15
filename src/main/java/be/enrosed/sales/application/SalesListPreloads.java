package be.enrosed.sales.application;

import be.enrosed.sales.adapter.out.persistence.PartnerAdvanceContentsEntity;
import be.enrosed.sales.adapter.out.persistence.PartnerAdvanceQuoteEntity;
import be.enrosed.sales.adapter.out.persistence.PartnerAdvanceQuoteRowEntity;
import be.enrosed.sales.adapter.out.persistence.PartnerSettlementEntity;
import be.enrosed.sales.adapter.out.persistence.PartnerSettlementLineEntity;
import be.enrosed.sales.adapter.out.persistence.SalesCustomerMessageEntity;
import be.enrosed.sales.adapter.out.persistence.SalesPaymentEntity;
import be.enrosed.sales.adapter.out.persistence.SalesSplitPartEntity;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The small per-document side rows of the sales list, each table read once for a request that shows many
 * documents (erp-traag.md S2, 2026-12-15): receipts, split parts, quoted advance arrangements, website messages,
 * advance contents and settlement snapshots. Only read paths that write nothing fill it (the sales list, partner
 * financing); every other request finds it empty, and each lookup then reads its own row as before. The lookups
 * answer from the same rows in the same order, so every figure stays the same.
 */
@RequestScoped
public class SalesListPreloads {
    @Inject EntityManager entities;

    Map<Long, List<SalesPaymentEntity>> payments;
    Map<Long, SalesSplitPartEntity> splitParts;
    Map<String, List<SalesSplitPartEntity>> splitFamilies;
    Map<Long, PartnerAdvanceQuoteEntity> advanceQuotes;
    Map<Long, List<PartnerAdvanceQuoteRowEntity>> advanceQuoteRows;
    Map<Long, SalesCustomerMessageEntity> messages;
    Map<Long, PartnerAdvanceContentsEntity> advanceContents;
    Map<Long, PartnerSettlementEntity> settlements;
    Map<Long, List<PartnerSettlementLineEntity>> settlementLines;

    /** Reads every table once. Call only on a request that does not write sales data afterwards. */
    public void fill() {
        if (payments != null) return;
        payments = grouped(entities.createQuery("from SalesPaymentEntity p where p.voidedAt is null order by p.receivedAt,p.id",
                SalesPaymentEntity.class).getResultList(), p -> p.salesOrderId);
        List<SalesSplitPartEntity> parts = entities.createQuery("from SalesSplitPartEntity p join fetch p.group",
                SalesSplitPartEntity.class).getResultList();
        splitParts = byKey(parts, p -> p.salesOrderId);
        splitFamilies = grouped(parts, p -> p.group.id);
        advanceQuotes = byKey(entities.createQuery("from PartnerAdvanceQuoteEntity", PartnerAdvanceQuoteEntity.class)
                .getResultList(), q -> q.salesOrderId);
        advanceQuoteRows = grouped(entities.createQuery("from PartnerAdvanceQuoteRowEntity r order by r.position,r.id",
                PartnerAdvanceQuoteRowEntity.class).getResultList(), r -> r.salesOrderId);
        messages = byKey(entities.createQuery("from SalesCustomerMessageEntity", SalesCustomerMessageEntity.class)
                .getResultList(), m -> m.salesOrderId);
        advanceContents = byKey(entities.createQuery("from PartnerAdvanceContentsEntity", PartnerAdvanceContentsEntity.class)
                .getResultList(), c -> c.salesOrderId);
        settlements = byKey(entities.createQuery("from PartnerSettlementEntity", PartnerSettlementEntity.class)
                .getResultList(), s -> s.salesOrderId);
        settlementLines = grouped(entities.createQuery("from PartnerSettlementLineEntity l order by l.id",
                PartnerSettlementLineEntity.class).getResultList(), l -> l.salesOrderId);
    }

    /** The preloads of this request, or null when none were made (or there is no request). */
    static SalesListPreloads held(jakarta.enterprise.inject.Instance<SalesListPreloads> instance) {
        try {
            if (instance == null || !instance.isResolvable()) return null;
            // instance.get() is a client proxy whose fields stay null: read them on the contextual object.
            SalesListPreloads held = instance.get().self();
            return held.payments == null ? null : held;
        } catch (ContextNotActiveException outsideRequest) {
            return null;
        }
    }

    /** The contextual object behind the proxy, so callers can read its fields. */
    SalesListPreloads self() {
        return this;
    }

    private static <K, T> Map<K, T> byKey(List<T> rows, Function<T, K> key) {
        Map<K, T> map = new HashMap<>();
        for (T row : rows) map.put(key.apply(row), row);
        return map;
    }

    private static <K, T> Map<K, List<T>> grouped(List<T> rows, Function<T, K> key) {
        Map<K, List<T>> map = new HashMap<>();
        for (T row : rows) map.computeIfAbsent(key.apply(row), k -> new ArrayList<>()).add(row);
        return map;
    }
}
