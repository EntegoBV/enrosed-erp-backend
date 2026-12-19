package be.enrosed.sales.application.port.out;

import be.enrosed.sales.application.PalletScans;
import be.enrosed.sales.application.PickSessions;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Persistent, order-independent warehouse sessions. The current contents and journal commit together. */
public interface PickSessionStore {
    record Contents(List<PalletScans.Unit> units, PalletScans.Last last) {}
    record Session(PickSessions.Info info, Contents contents) {}
    record Change(String requestId, String sessionId, String action, long revision, int position, long productId,
                  int pieces, String code, String actor, Instant at) {}
    List<PickSessions.Info> list();
    Optional<Session> read(String id, boolean lock);
    Optional<Change> request(String requestId);
    void save(Session session, Change change);
}
