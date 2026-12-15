package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * B4 (2026-12-15, BESLUITEN-AI 7, CONTRACT-MAIL "Claude" C3): POST /ai/search sends Claude the question only and matches
 * the person on the server afterwards. The clients show "Zoek met Claude" only with this word. On with the key.
 */
@ApplicationScoped
public class AiSearchQueryOnlyCapability implements Capability {
    @Inject InboxAi ai;

    @Override
    public String word() {
        return "ai-search-query-only";
    }

    @Override
    public boolean on() {
        return ai.available();
    }
}
