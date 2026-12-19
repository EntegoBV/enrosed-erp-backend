package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Round 9 (package be-send; be-build.md 7.2 S6): finding a sent mail again. Every outbox mail leaves with a
 * Message-ID the server gave it (InboxOutbox.messageId) and, once Gmail answered, the item keeps Gmail's id. When a
 * store adds a mail of ours (the send itself, or a sync, also after the server died mid-call), the item it came from
 * is linked to it: SENDING or MAYBE_SENT becomes SENT, the mail gets its sender, its blind copies and its Dutch text.
 * Only a found mail changes a state; a mail that is not found changes nothing.
 *
 * Inside the store's transaction (StoreListener): one read by Gmail id or Message-ID in this mailbox, then for each
 * item found two conditional updates of its own row, never a write of a row read earlier: the worker's claim, its
 * outcome or the sender's dismiss may have changed the item since this read, and a write by id alone would put the
 * state read back over theirs. The link (the mail it became) is written whatever the state, and never over another
 * Gmail id the item already knows; the state becomes SENT only from HELD, SENDING, FAILED, MAYBE_SENT or CANCELLED
 * (a mail that left after all must never be sent by a retry), never over DISMISSED.
 */
@ApplicationScoped
public class SendStore implements StoreListener {
    private static final Logger LOG = Logger.getLogger(SendStore.class);

    @Inject EntityManager em;

    @Override
    public void stored(InboxMailboxEntity mailbox, InboxThreadEntity thread, List<InboxMessageEntity> all,
                       List<InboxMessageEntity> added, ThreadStore.Origin origin) {
        if (added == null || added.isEmpty()) return;
        Map<String, InboxMessageEntity> byRemote = new HashMap<>();
        Map<String, InboxMessageEntity> byRfc = new HashMap<>();
        for (InboxMessageEntity row : added) {
            if (!InboxMessageEntity.OUT.equals(row.direction) || row.id == null) continue;
            if (row.remoteId != null) byRemote.put(row.remoteId, row);
            /* Ours are short ("<r9.uuid@domain>"); a longer one is no mail of the outbox. */
            if (row.rfcMessageId != null && row.rfcMessageId.length() <= 200) byRfc.put(row.rfcMessageId, row);
        }
        if (byRemote.isEmpty()) return;
        StringBuilder where = new StringBuilder("select o.id, o.sentRemoteId, o.rfcMessageId, o.state, o.username, o.bccJson,"
                + " o.dutchText, o.forwardOfMessageId, o.chatKey from InboxOutboxEntity o"
                + " where o.mailboxId = :mailbox and (o.sentRemoteId in :remote");
        if (!byRfc.isEmpty()) where.append(" or o.rfcMessageId in :rfc");
        where.append(")");
        var query = em.createQuery(where.toString(), Object[].class)
                .setParameter("mailbox", mailbox.id).setParameter("remote", new ArrayList<>(byRemote.keySet()));
        if (!byRfc.isEmpty()) query.setParameter("rfc", new ArrayList<>(byRfc.keySet()));
        Instant now = Instant.now();
        for (Object[] found : query.getResultList()) {
            long id = (Long) found[0];
            String sentRemoteId = (String) found[1];
            String rfcMessageId = (String) found[2];
            String before = (String) found[3];
            String username = (String) found[4];
            String bccJson = (String) found[5];
            String dutchText = (String) found[6];
            InboxMessageEntity mail = sentRemoteId != null ? byRemote.get(sentRemoteId) : null;
            if (mail == null && rfcMessageId != null) mail = byRfc.get(rfcMessageId);
            if (mail == null) continue;
            // A forward to a different address still has the original sales number in its subject. That number
            // must not turn the new recipient into the customer's default reply address on this or a later sync.
            if (found[7] != null && thread.id.equals(mail.threadId) && thread.messageCount == 1
                    && InboxThreadEntity.LINK_DOCUMENT.equals(thread.linkSource)
                    && ("e-" + thread.counterpartEmail).equals(found[8])) {
                thread.partyType = null;
                thread.partyId = null;
                thread.linkSource = InboxThreadEntity.LINK_MANUAL;
            }
            em.createQuery("update InboxOutboxEntity o set o.sentMessageId = :mail, o.sentThreadId = :thread,"
                            + " o.sentRemoteId = coalesce(o.sentRemoteId, :remote), o.sentAt = coalesce(o.sentAt, :at),"
                            + " o.updatedAt = :now where o.id = :id and (o.sentRemoteId is null or o.sentRemoteId = :remote)")
                    .setParameter("mail", mail.id).setParameter("thread", mail.threadId)
                    .setParameter("remote", ThreadStore.cut(mail.remoteId, 64)).setParameter("at", mail.sentAt)
                    .setParameter("now", now).setParameter("id", id).executeUpdate();
            int became = em.createQuery("update InboxOutboxEntity o set o.state = :sent, o.errorCode = null,"
                            + " o.errorMessage = null, o.retryable = null, o.updatedAt = :now where o.id = :id and o.state in :states")
                    .setParameter("sent", InboxOutboxEntity.SENT).setParameter("now", now).setParameter("id", id)
                    .setParameter("states", InboxOutbox.FOUND_BECOMES_SENT).executeUpdate();
            if (mail.sentBy == null) mail.sentBy = username;
            if (mail.bccJson == null && bccJson != null && !"[]".equals(bccJson)) mail.bccJson = bccJson;
            if (dutchText != null && mail.translationNl == null) {
                mail.translationNl = dutchText;
                mail.translationAt = now;
            }
            if (became > 0) LOG.infof("Inbox: outbox item %d found as mail %d (was %s)", id, mail.id, before);
        }
    }
}
