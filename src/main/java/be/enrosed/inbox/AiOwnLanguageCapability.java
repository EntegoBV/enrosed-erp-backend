package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Claude panel round (2026-12-18): /threads/{id}/ai/draft takes language TEXT (keep the language of the colleague's own
 * text) and writes on the writing route. A client sends TEXT only when this word is there: an older server reads it as
 * MAIL and would translate Verbeteren into the mail's language. On with the key.
 */
@ApplicationScoped
public class AiOwnLanguageCapability implements Capability {
    @Inject InboxAi ai;

    @Override
    public String word() {
        return "ai-own-language";
    }

    @Override
    public boolean on() {
        return ai.available();
    }
}
