package be.enrosed.sales.application.port.out;

import java.time.Instant;
import java.util.Optional;

/**
 * Where the laadindeling of a sales document is kept (table sales_load_record): what was really
 * loaded on which pallet or kar, apart from the order. Nothing here touches the order, its version,
 * lines, hand pallets, freight or pricing.
 */
public interface SalesLoadRecordStore {

    /** One stored laadindeling: the JSON payload as SalesLoadRecords writes it. */
    record Stored(long orderId, String payload, Instant savedAt, String savedBy) {}

    Optional<Stored> find(long orderId);

    /**
     * Takes a row lock on the live sales order (select ... for update, no write), so two saves of the
     * same laadindeling run one after the other. False when the order does not exist or was deleted.
     */
    boolean lockOrder(long orderId);

    /** Inserts or replaces the record of this order. */
    void save(Stored record);

    /** Removes the record; false when there was none. */
    boolean delete(long orderId);
}
