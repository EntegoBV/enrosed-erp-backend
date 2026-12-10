package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;

/**
 * UX round (2026-12-10, be-contract.md 13.3, 13.4): GET /files (the files of every chat the caller sees, with filters)
 * and the after / before of GET /chats. Always on.
 */
@ApplicationScoped
public class FilesCapability implements Capability {
    @Override
    public String word() {
        return "files";
    }

    @Override
    public boolean on() {
        return true;
    }
}
