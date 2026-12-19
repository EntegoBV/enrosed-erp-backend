package be.enrosed.inbox;

import be.enrosed.shared.mail.MailboxRoute;
import jakarta.enterprise.context.ApplicationScoped;

/** The ERP's customer mail through the mailbox chosen in Mail › Mailboxen (see InboxService.sendForErp). */
@ApplicationScoped
public class InboxErpRoute implements MailboxRoute {
    private final InboxService inbox;
    private final SalesMailArchive archive;

    public InboxErpRoute(InboxService inbox, SalesMailArchive archive) {
        this.inbox = inbox;
        this.archive = archive;
    }

    @Override
    public boolean send(Outgoing mail, boolean testMode) {
        return inbox.sendForErp(mail, testMode);
    }

    @Override
    public void recordSent(Outgoing mail, String from, String messageId) {
        archive.sent(mail, from, messageId, inbox.erpActor());
    }
}
