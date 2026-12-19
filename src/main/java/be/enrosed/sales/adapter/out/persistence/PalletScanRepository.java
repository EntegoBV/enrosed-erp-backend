package be.enrosed.sales.adapter.out.persistence;

import be.enrosed.sales.application.port.out.PalletScanStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class PalletScanRepository implements PalletScanStore {
    @Inject EntityManager em;

    @Override public Optional<Event> latest(long orderId) {
        return em.createQuery("from PalletScanEntity s where s.order.id = :id order by s.id desc", PalletScanEntity.class)
                .setParameter("id", orderId).setMaxResults(1).getResultList().stream().findFirst().map(row -> event(row, orderId));
    }

    @Override public Optional<Event> request(long orderId, String requestId) {
        return em.createQuery("from PalletScanEntity s where s.order.id = :id and s.requestId = :request", PalletScanEntity.class)
                .setParameter("id", orderId).setParameter("request", requestId)
                .getResultList().stream().findFirst().map(row -> event(row, orderId));
    }

    @Override public Optional<Event> setup(long orderId, long round, long through) {
        return em.createQuery("""
                from PalletScanEntity s where s.order.id = :id and s.round = :round
                and s.delta = 0 and s.id <= :through order by s.id desc
                """, PalletScanEntity.class).setParameter("id", orderId).setParameter("round", round)
                .setParameter("through", through).setMaxResults(1).getResultList().stream()
                .findFirst().map(row -> event(row, orderId));
    }

    @Override public List<Count> counts(long orderId, long round, long through) {
        return em.createQuery("""
                select s.position, s.productId, s.pieces, sum(s.delta), max(s.id)
                from PalletScanEntity s where s.order.id = :id and s.round = :round and s.id <= :through and s.delta <> 0
                group by s.position, s.productId, s.pieces
                order by s.position, s.productId, max(s.id)
                """, Object[].class).setParameter("id", orderId).setParameter("round", round).setParameter("through", through)
                .getResultList().stream().map(r -> new Count((Integer) r[0], (Long) r[1],
                        (Integer) r[2], Math.toIntExact((Long) r[3]), (Long) r[4])).toList();
    }

    @Override public Event append(Event event) {
        PalletScanEntity row = new PalletScanEntity();
        row.order = em.getReference(SalesEntities.SalesOrderEntity.class, event.orderId());
        row.requestId = event.requestId();
        row.plan = event.plan();
        row.round = event.round();
        row.action = event.action();
        row.position = event.position();
        row.productId = event.productId();
        row.pieces = event.pieces();
        row.delta = event.delta();
        row.username = event.username();
        row.displayName = event.displayName();
        row.at = event.at();
        em.persist(row);
        em.flush();
        return event(row, event.orderId());
    }

    private Event event(PalletScanEntity row, long orderId) {
        return new Event(row.id, orderId, row.requestId, row.plan, row.round, row.action, row.position,
                row.productId, row.pieces, row.delta, row.username, row.displayName, row.at);
    }
}
