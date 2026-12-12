package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Round 9 (be-contract.md 2, 4.2): the word "forward", forwardOfMessageId on an outbox item. A forward goes through the
 * outbox, so the word follows the outbox's switch.
 */
@ApplicationScoped
public class ForwardCapability implements Capability {
    @Inject InboxConfig config;

    @Override
    public String word() {
        return "forward";
    }

    @Override
    public boolean on() {
        return config.outboxEnabled();
    }
}
