package be.enrosed.inbox;

import java.util.List;

/** One implementation per inbox_mailbox.provider value. Every method may do network I/O: never call it in a transaction. */
public interface MailProvider {

    String code();

    /** One sync tick for this mailbox: read what changed and store it. */
    void syncTick(long mailboxId);

    /** The thread with bodies and attachment lists; null when there is nothing to load (the example mailbox). */
    RemoteMail.Thread loadThread(InboxMailboxEntity mailbox, String threadRemoteId);

    byte[] attachment(InboxMailboxEntity mailbox, String messageRemoteId, InboxAttachmentEntity attachment);

    RemoteMail.Sent send(InboxMailboxEntity mailbox, RemoteMail.Outgoing mail);

    void modifyLabels(InboxMailboxEntity mailbox, String threadRemoteId, List<String> add, List<String> remove);

    /** Best effort: give the access back. Never throws. */
    void disconnect(InboxMailboxEntity mailbox);
}
