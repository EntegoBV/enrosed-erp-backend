package be.enrosed.inbox;

/**
 * Round 9 (be-build.md 4.1 B4, be-contract.md 2): one thing this server can do for a round-9 client. Summary's
 * capabilities are the sorted words of the beans that are on, read on every summary, so a word follows its switch.
 * Packages add an @ApplicationScoped bean each: clean, outbox and forward (be-send), fast, thumbs, legs.
 */
public interface Capability {
    /** The word as the contract spells it ("clean", "outbox", ...). */
    String word();

    /** Whether the server offers it now (its switch, where it has one). */
    boolean on();
}
