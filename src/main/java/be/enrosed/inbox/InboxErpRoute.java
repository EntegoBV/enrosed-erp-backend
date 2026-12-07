package be.enrosed.inbox;

import be.enrosed.shared.mail.MailboxRoute;
import jakarta.enterprise.context.ApplicationScoped;

/** The ERP's customer mail through the mailbox chosen in Mail › Mailboxen (see InboxService.sendForErp). */
@ApplicationScoped
public class InboxErpRoute implements MailboxRoute {
    private final InboxService inbox;

    public InboxErpRoute(InboxService inbox) {
        this.inbox = inbox;
    }

    @Override
    public boolean send(Outgoing mail, boolean testMode) {
        return inbox.sendForErp(mail, testMode);
    }
}
