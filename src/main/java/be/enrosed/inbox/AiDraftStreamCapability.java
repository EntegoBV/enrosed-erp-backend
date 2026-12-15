package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** B2 (2026-12-15, CONTRACT-MAIL "Claude" C5): POST /threads/{id}/ai/draft/stream. On with the key. */
@ApplicationScoped
public class AiDraftStreamCapability implements Capability {
    @Inject InboxAi ai;

    @Override
    public String word() {
        return "ai-draft-stream";
    }

    @Override
    public boolean on() {
        return ai.available();
    }
}
