package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Round 9 (be-fast; be-contract.md 2, 6.3): GET /attachments/{id}/thumb, while INBOX_THUMBS_ENABLED is on. */
@ApplicationScoped
public class ThumbsCapability implements Capability {
    @Inject InboxConfig config;

    @Override
    public String word() {
        return "thumbs";
    }

    @Override
    public boolean on() {
        return config.thumbsEnabled();
    }
}
