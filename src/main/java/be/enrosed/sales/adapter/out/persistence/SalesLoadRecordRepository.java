package be.enrosed.sales.adapter.out.persistence;

import be.enrosed.sales.application.port.out.SalesLoadRecordStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.FlushModeType;

import java.util.Optional;

/** The laadindeling rows (sales_load_record); the sales order row is only ever read or row-locked here. */
@ApplicationScoped
public class SalesLoadRecordRepository implements SalesLoadRecordStore {

    @Inject EntityManager entities;

    @Override
    public Optional<Stored> find(long orderId) {
        SalesLoadRecordEntity row = entities.find(SalesLoadRecordEntity.class, orderId);
        return row == null ? Optional.empty()
                : Optional.of(new Stored(row.orderId, row.payload, row.savedAt, row.savedBy));
    }

    @Override
    public boolean lockOrder(long orderId) {
        return !entities.createNativeQuery(
                        "select id from sales_order where id=:id and deleted_at is null for update")
                .setParameter("id", orderId).setFlushMode(FlushModeType.COMMIT).getResultList().isEmpty();
    }

    @Override
    public void save(Stored record) {
        SalesLoadRecordEntity row = entities.find(SalesLoadRecordEntity.class, record.orderId());
        boolean fresh = row == null;
        if (fresh) {
            row = new SalesLoadRecordEntity();
            row.orderId = record.orderId();
            row.order = entities.getReference(SalesEntities.SalesOrderEntity.class, record.orderId());
        }
        row.payload = record.payload();
        row.savedAt = record.savedAt();
        row.savedBy = record.savedBy();
        if (fresh) entities.persist(row);
        entities.flush();
    }

    @Override
    public boolean delete(long orderId) {
        SalesLoadRecordEntity row = entities.find(SalesLoadRecordEntity.class, orderId);
        if (row == null) return false;
        entities.remove(row);
        entities.flush();
        return true;
    }
}
