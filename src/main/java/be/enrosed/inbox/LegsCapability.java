package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Round 9 (be-legs; be-contract.md 2, 7): filing per correspondent, while INBOX_LEGS_ENABLED is on. With the word
 * absent a Gmail conversation sits whole in one chat (legs the switch left behind until the refile pass merged them
 * answer spansChats and GET /threads/{id}/whole all the same).
 */
@ApplicationScoped
public class LegsCapability implements Capability {
    @Inject InboxConfig config;

    @Override
    public String word() {
        return "legs";
    }

    @Override
    public boolean on() {
        return config.legsEnabled();
    }
}
