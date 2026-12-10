package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;

/**
 * Round 9 (be-contract.md 2): the server has the own-text fields on ChatMessage, chain and the new preview rule. Always
 * on once be-clean is in: with INBOX_CLEAN_ENABLED=false new mail is split as before round 9, but the fields are still
 * there (own text = body text, no chain), so a round-9 client draws every mail the same way.
 */
@ApplicationScoped
public class CleanCapability implements Capability {
    @Override
    public String word() {
        return "clean";
    }

    @Override
    public boolean on() {
        return true;
    }
}
