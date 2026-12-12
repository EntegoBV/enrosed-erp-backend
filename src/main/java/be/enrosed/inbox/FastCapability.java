package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;

/**
 * Round 9 (be-fast; be-contract.md 2): the flags of GET /chat (bodies, html, files, thread, stamp), counts, changedAt,
 * pin, search in a chat, files of a chat, "Naar Meldingen", reopen on a reminder and the attachment flags. Always on.
 */
@ApplicationScoped
public class FastCapability implements Capability {
    @Override
    public String word() {
        return "fast";
    }

    @Override
    public boolean on() {
        return true;
    }
}
