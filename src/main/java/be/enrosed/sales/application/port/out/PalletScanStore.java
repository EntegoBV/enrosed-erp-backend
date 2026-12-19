package be.enrosed.sales.application.port.out;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Append-only warehouse confirmations. The sales document and 3D load record stay untouched. */
public interface PalletScanStore {
    record Event(long id, long orderId, String requestId, String plan, long round, String action,
                 int position, long productId, int pieces, int delta, String username, String displayName,
                 Instant at) {}
    record Count(int position, long productId, int pieces, int cartons, long lastId) {}
    Optional<Event> latest(long orderId);
    Optional<Event> setup(long orderId, long round, long through);
    Optional<Event> request(long orderId, String requestId);
    List<Count> counts(long orderId, long round, long through);
    Event append(Event event);
}
