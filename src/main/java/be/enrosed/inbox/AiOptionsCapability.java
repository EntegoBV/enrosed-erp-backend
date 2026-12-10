package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * UX round (2026-12-10, be-contract.md 13): the Claude sheet's choices. GET /threads/{id}/ai/options and the optional
 * fields of POST /threads/{id}/ai/draft (task, language, languageCode, formal, useHistory, useErp, useNotes, text). On
 * only when the server has a key for Claude, as every AI call.
 */
@ApplicationScoped
public class AiOptionsCapability implements Capability {
    @Inject InboxAi ai;

    @Override
    public String word() {
        return "ai-options";
    }

    @Override
    public boolean on() {
        return ai.available();
    }
}
