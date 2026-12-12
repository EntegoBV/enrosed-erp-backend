package be.enrosed.inbox;

import java.util.List;

/**
 * Round 9 (be-build.md 4.1 B3): what a package hears from ThreadStore without editing it. Every bean of this type is
 * called; make it @ApplicationScoped. ThreadStore calls each listener in a try/catch that logs the class names only,
 * so a listener that throws never stops a store (the mail is stored as before).
 *
 * Both calls run inside the store's database transaction. A statement that fails there aborts that transaction (the
 * database refuses everything after it, and the JPA layer marks it for rollback), and no catch can undo that: the
 * conversation would then not be stored until the next round. So here only statements that cannot fail (reads and
 * updates by id); work that may fail goes into a transaction of its own after the store, with
 * QuarkusTransaction.requiringNew(), and outside it any provider call (never inside a store).
 */
public interface StoreListener {
    /**
     * A new mail row was filled from its headers and is about to be stored (it has no id yet). message: what the
     * provider read, for headers ThreadStore does not keep itself.
     */
    default void created(InboxMessageEntity row, RemoteMail.Message message) {}

    /**
     * A conversation was stored: all its rows as they stand now (oldest first) and the ones this store added. Called
     * after the aggregates, the party, the kind, the state and the insights were written, before the push.
     */
    default void stored(InboxMailboxEntity mailbox, InboxThreadEntity thread, List<InboxMessageEntity> all,
                        List<InboxMessageEntity> added, ThreadStore.Origin origin) {}
}
