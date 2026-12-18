package be.enrosed.sales.application;

import be.enrosed.sales.adapter.out.persistence.SalesPaymentEntity;
import be.enrosed.sales.domain.SalesPayment;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;

/** Persisted receipt repository; voided entries remain available to the audit trail. */
@ApplicationScoped
public class IncomingPayments {
    @Inject EntityManager entities;
    @Inject jakarta.enterprise.inject.Instance<SalesListPreloads> preloads;

    public List<SalesPayment> forOrder(long id) {
        SalesListPreloads held = SalesListPreloads.held(preloads);
        if (held != null) return held.payments.getOrDefault(id, List.of()).stream().map(IncomingPayments::domain).toList();
        return entities.createQuery("from SalesPaymentEntity p where p.salesOrderId=:id and p.voidedAt is null order by p.receivedAt,p.id", SalesPaymentEntity.class)
                .setParameter("id", id).getResultList().stream().map(IncomingPayments::domain).toList();
    }

    /**
     * {@link #forOrder} for a page of documents in one read (2026-12-18): every document asked gets its receipts, in the
     * same order, an empty list when it has none.
     */
    public java.util.Map<Long, List<SalesPayment>> forOrders(java.util.Collection<Long> ids) {
        java.util.Map<Long, List<SalesPayment>> found = new java.util.HashMap<>();
        List<Long> wanted = ids == null ? List.of() : ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) return found;
        SalesListPreloads held = SalesListPreloads.held(preloads);
        if (held != null) {
            for (Long id : wanted) found.put(id, held.payments.getOrDefault(id, List.of()).stream().map(IncomingPayments::domain).toList());
            return found;
        }
        java.util.Map<Long, List<SalesPayment>> rows = new java.util.HashMap<>();
        for (int from = 0; from < wanted.size(); from += 500) {
            for (SalesPaymentEntity entity : entities.createQuery("from SalesPaymentEntity p where p.salesOrderId in :ids and p.voidedAt is null"
                            + " order by p.receivedAt,p.id", SalesPaymentEntity.class)
                    .setParameter("ids", wanted.subList(from, Math.min(wanted.size(), from + 500))).getResultList())
                rows.computeIfAbsent(entity.salesOrderId, id -> new java.util.ArrayList<>()).add(domain(entity));
        }
        for (Long id : wanted) found.put(id, List.copyOf(rows.getOrDefault(id, List.of())));
        return found;
    }

    public List<SalesPayment> all() {
        return entities.createQuery("from SalesPaymentEntity p where p.voidedAt is null order by p.receivedAt,p.id", SalesPaymentEntity.class)
                .getResultList().stream().map(IncomingPayments::domain).toList();
    }

    public boolean everRecorded(long id) {
        return entities.createQuery("select count(p) from SalesPaymentEntity p where p.salesOrderId=:id", Long.class)
                .setParameter("id", id).getSingleResult() > 0;
    }

    public SalesPayment save(SalesPayment payment) {
        SalesPaymentEntity entity = payment.id() == null ? new SalesPaymentEntity() : entities.find(SalesPaymentEntity.class, payment.id());
        entity.salesOrderId = payment.salesOrderId(); entity.amountEur = payment.amountEur();
        entity.receivedAt = payment.receivedAt(); entity.timeZone = payment.timeZone(); entity.reference = payment.reference();
        entity.recordedAt = payment.recordedAt(); entity.actor = payment.actor(); entity.legacy = payment.legacy();
        entity.bankAccount = payment.bankAccount();
        entity.offsetOrderId = payment.offsetOrderId(); entity.offsetPaymentId = payment.offsetPaymentId();
        if (payment.legacy()) entity.legacyKey = "paid-at:" + payment.salesOrderId();
        if (entity.id == null) entities.persist(entity);
        entities.flush();
        return domain(entity);
    }

    /** Persists both halves of an offset and cross-links them; the pair is one atomic fact. */
    public List<SalesPayment> saveOffsetPair(SalesPayment creditRow, SalesPayment invoiceRow) {
        SalesPaymentEntity credit = new SalesPaymentEntity();
        SalesPaymentEntity invoice = new SalesPaymentEntity();
        fill(credit, creditRow); fill(invoice, invoiceRow);
        credit.offsetOrderId = invoiceRow.salesOrderId(); invoice.offsetOrderId = creditRow.salesOrderId();
        entities.persist(credit); entities.persist(invoice); entities.flush();
        credit.offsetPaymentId = invoice.id; invoice.offsetPaymentId = credit.id;
        entities.flush();
        return List.of(domain(credit), domain(invoice));
    }

    private static void fill(SalesPaymentEntity entity, SalesPayment payment) {
        entity.salesOrderId = payment.salesOrderId(); entity.amountEur = payment.amountEur();
        entity.receivedAt = payment.receivedAt(); entity.timeZone = payment.timeZone(); entity.reference = payment.reference();
        entity.recordedAt = payment.recordedAt(); entity.actor = payment.actor(); entity.legacy = payment.legacy();
        entity.bankAccount = payment.bankAccount();
    }

    public void voidPayment(long id) {
        entities.find(SalesPaymentEntity.class, id).voidedAt = Instant.now();
        entities.flush();
    }

    private static SalesPayment domain(SalesPaymentEntity e) {
        return new SalesPayment(e.id, e.salesOrderId, e.amountEur, e.receivedAt, e.timeZone, e.reference, e.recordedAt, e.actor, e.legacy, e.bankAccount,
                e.offsetOrderId, e.offsetPaymentId);
    }
}
