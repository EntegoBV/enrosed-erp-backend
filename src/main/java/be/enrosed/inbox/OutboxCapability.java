package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Round 9 (be-contract.md 2): the word "outbox", sending with a hold. It follows INBOX_OUTBOX_ENABLED: off, POST /outbox
 * answers OUTBOX_OFF and the clients use the old synchronous send (the worker still finishes what waits).
 */
@ApplicationScoped
public class OutboxCapability implements Capability {
    @Inject InboxConfig config;

    @Override
    public String word() {
        return "outbox";
    }

    @Override
    public boolean on() {
        return config.outboxEnabled();
    }
}
