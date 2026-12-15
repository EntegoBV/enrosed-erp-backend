package be.enrosed.shared.http;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.context.RequestScoped;
import jakarta.enterprise.inject.Instance;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What one ERP read request already asked the database (2026-12-15). A list of sixty containers asked the same HS
 * codes, families and supplier rows sixty times over; inside one GET that answer cannot differ, so it is read once.
 * On only for the staff reads {@link RequestReadsFilter} names; every other request (writes, mail, portal, website,
 * jobs) finds it off and reads each time as before. Nothing is kept between requests. Every write runs in a
 * transaction: inside one this steps aside and drops what it held, so a read never misses a change of its own request.
 */
@RequestScoped
public class RequestReads {
    private boolean on;
    private final Map<String, Object> kept = new HashMap<>();
    private final Map<String, Set<Object>> asked = new HashMap<>();

    void start() { on = true; }

    /** The answer of this read, kept for the rest of the request; just the read itself when this is off. */
    public static <T> T once(Instance<RequestReads> reads, String key, Supplier<T> read) {
        RequestReads held = held(reads);
        return held == null ? read.get() : held.keep(key, read);
    }

    /**
     * True from the moment a request asked for more than {@code few} different rows of one table: then one read of
     * the whole table is cheaper than row after row. Always false when this is off.
     */
    public static boolean many(Instance<RequestReads> reads, String table, Object id, int few) {
        RequestReads held = held(reads);
        return held != null && held.asks(table, id) > few;
    }

    /** The answer when this request already read it, else null. */
    @SuppressWarnings("unchecked")
    public static <T> T known(Instance<RequestReads> reads, String key) {
        RequestReads held = held(reads);
        return held == null ? null : (T) held.answer(key);
    }

    /** After a write: the next read asks the database again. */
    public static void forget(Instance<RequestReads> reads) {
        RequestReads held = held(reads);
        if (held != null) held.clear();
    }

    private static RequestReads held(Instance<RequestReads> reads) {
        try {
            if (reads == null || !reads.isResolvable()) return null;
            RequestReads held = reads.get().self();
            if (!held.on) return null;
            if (QuarkusTransaction.isActive()) {
                held.clear();
                return null;
            }
            return held;
        } catch (ContextNotActiveException outsideRequest) {
            return null;
        }
    }

    /** The contextual object behind the client proxy. */
    RequestReads self() { return this; }

    @SuppressWarnings("unchecked")
    private synchronized <T> T keep(String key, Supplier<T> read) {
        if (kept.containsKey(key)) return (T) kept.get(key);
        T answer = read.get();
        kept.put(key, answer);
        return answer;
    }

    private synchronized int asks(String table, Object id) {
        Set<Object> ids = asked.computeIfAbsent(table, name -> new HashSet<>());
        ids.add(id);
        return ids.size();
    }

    private synchronized Object answer(String key) { return kept.get(key); }

    private synchronized void clear() { kept.clear(); }
}
