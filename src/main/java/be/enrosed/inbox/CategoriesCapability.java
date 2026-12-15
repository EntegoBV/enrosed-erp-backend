package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * 2026-12-15, categories: the server sorts the mail (MailSort) and answers the category lists, the bills and their
 * figures (counts.categories, tags and hit on rows, GET /bills, category= on GET /chats). On once MailSortPass finds at
 * most MailSortPass.READY_AT incoming mails waiting, and stays on for the process. Off with INBOX_SORT_ENABLED=false.
 * The word is in the change token (capabilities), so each client hears it at its next poll.
 */
@ApplicationScoped
public class CategoriesCapability implements Capability {
    @ConfigProperty(name = "enrosed.inbox.sort.enabled", defaultValue = "true") boolean enabled;
    private volatile boolean ready;

    @Override
    public String word() {
        return "categories";
    }

    @Override
    public boolean on() {
        return enabled && ready;
    }

    void ready() {
        ready = true;
    }
}
