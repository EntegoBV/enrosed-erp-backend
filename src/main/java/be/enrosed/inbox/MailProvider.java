package be.enrosed.inbox;

import java.time.Instant;
import java.util.List;

/** One implementation per inbox_mailbox.provider value. Every method may do network I/O: never call it in a transaction. */
public interface MailProvider {

    String code();

    /**
     * One sync tick for this mailbox: read what changed and store it. True when the tick ran to its end; false when
     * it stopped on a problem of the whole mailbox, which the provider then counted on the mailbox row (SyncBackoff).
     * round: when the sync round this tick belongs to began; a failed tick's wait counts from it.
     */
    boolean syncTick(long mailboxId, Instant round);

    /** The thread with bodies and attachment lists; null when there is nothing to load (the example mailbox). */
    RemoteMail.Thread loadThread(InboxMailboxEntity mailbox, String threadRemoteId);

    byte[] attachment(InboxMailboxEntity mailbox, String messageRemoteId, InboxAttachmentEntity attachment);

    RemoteMail.Sent send(InboxMailboxEntity mailbox, RemoteMail.Outgoing mail);

    void modifyLabels(InboxMailboxEntity mailbox, String threadRemoteId, List<String> add, List<String> remove);

    /**
     * The labels of these mails only, never of the rest of their conversations (a mail that came in after a person
     * read the others keeps its own). Any number of mails; the provider splits them as its API needs.
     */
    void modifyMessageLabels(InboxMailboxEntity mailbox, List<String> messageRemoteIds, List<String> add, List<String> remove);

    /** The addresses this mailbox can send from, as the provider has them at this moment (InboxSendAs keeps them). */
    RemoteMail.SendAs sendAs(InboxMailboxEntity mailbox);

    /** Best effort: give the access back. Never throws. */
    void disconnect(InboxMailboxEntity mailbox);
}
