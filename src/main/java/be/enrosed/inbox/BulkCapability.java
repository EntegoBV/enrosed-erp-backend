package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;

/**
 * UX round 3 (2026-12-11, be-contract.md 14): POST /chats/bulk and /chats/bulk/undo, chats selected and moved to
 * Gmail's Trash or Spam (ChatBulk). Always on; an older server lacks the word and the web hides the selection.
 */
@ApplicationScoped
public class BulkCapability implements Capability {
    @Override
    public String word() {
        return "bulk";
    }

    @Override
    public boolean on() {
        return true;
    }
}
