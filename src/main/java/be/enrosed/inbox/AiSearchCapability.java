package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * UX round (2026-12-10, be-contract.md 13.5): POST /ai/search, a question in plain words read as search filters. On only
 * when the server has a key for Claude.
 */
@ApplicationScoped
public class AiSearchCapability implements Capability {
    @Inject InboxAi ai;

    @Override
    public String word() {
        return "ai-search";
    }

    @Override
    public boolean on() {
        return ai.available();
    }
}
