package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailException;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/** The provider behind a mailbox, chosen by its provider column; and what a lost connection does to the mailbox. */
@ApplicationScoped
public class InboxProviders {
    private static final Logger LOG = Logger.getLogger(InboxProviders.class);
    private final Map<String, MailProvider> byCode = new HashMap<>();

    public InboxProviders(Instance<MailProvider> providers) {
        for (MailProvider provider : providers) byCode.put(provider.code(), provider);
    }

    public MailProvider of(InboxMailboxEntity mailbox) {
        MailProvider provider = byCode.get(mailbox.provider);
        if (provider == null) throw new IllegalStateException("Unknown inbox provider");
        return provider;
    }

    public MailProvider of(String code) {
        return byCode.get(code);
    }

    /** A call outside the sync found the grant gone: the mailbox asks for a new connection, like the sync would. */
    public void failed(long mailboxId, GmailException failure) {
        if (!failure.needsReconnect()) return;
        LOG.warnf("Inbox: mailbox %d moet opnieuw gekoppeld worden (%s)", mailboxId, failure.code());
        QuarkusTransaction.requiringNew().run(() -> {
            InboxMailboxEntity row = InboxMailboxEntity.findById(mailboxId);
            if (row == null || InboxMailboxEntity.NEEDS_RECONNECT.equals(row.status)) return;
            row.status = InboxMailboxEntity.NEEDS_RECONNECT;
            row.statusDetail = failure.dutch();
            row.updatedAt = Instant.now();
        });
    }
}
