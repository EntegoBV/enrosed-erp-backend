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
 * Inside the store's transaction (StoreListener): one read by Gmail id or Message-ID in this mailbox, then changes to
 * the loaded rows only (no statement that can fail). A found item that was HELD or FAILED (a mail that left after
 * all) becomes SENT too, so nothing can send it a second time.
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
        StringBuilder where = new StringBuilder("select o from InboxOutboxEntity o where o.mailboxId = :mailbox and (o.sentRemoteId in :remote");
        if (!byRfc.isEmpty()) where.append(" or o.rfcMessageId in :rfc");
        where.append(")");
        var query = em.createQuery(where.toString(), InboxOutboxEntity.class)
                .setParameter("mailbox", mailbox.id).setParameter("remote", new ArrayList<>(byRemote.keySet()));
        if (!byRfc.isEmpty()) query.setParameter("rfc", new ArrayList<>(byRfc.keySet()));
        Instant now = Instant.now();
        for (InboxOutboxEntity item : query.getResultList()) {
            InboxMessageEntity mail = item.sentRemoteId != null ? byRemote.get(item.sentRemoteId) : null;
            if (mail == null && item.rfcMessageId != null) mail = byRfc.get(item.rfcMessageId);
            if (mail == null) continue;
            String before = item.state;
            item.sentMessageId = mail.id;
            item.sentThreadId = mail.threadId;
            if (item.sentRemoteId == null) item.sentRemoteId = mail.remoteId;
            if (item.sentAt == null) item.sentAt = mail.sentAt;
            if (!InboxOutboxEntity.SENT.equals(item.state) && !InboxOutboxEntity.DISMISSED.equals(item.state)) {
                item.state = InboxOutboxEntity.SENT;
                item.errorCode = null;
                item.errorMessage = null;
                item.retryable = null;
            }
            item.updatedAt = now;
            if (mail.sentBy == null) mail.sentBy = item.username;
            if (mail.bccJson == null && item.bccJson != null && !"[]".equals(item.bccJson)) mail.bccJson = item.bccJson;
            if (item.dutchText != null && mail.translationNl == null) {
                mail.translationNl = item.dutchText;
                mail.translationAt = now;
            }
            if (!InboxOutboxEntity.SENT.equals(before)) {
                LOG.infof("Inbox: outbox item %d found as mail %d (was %s)", item.id, mail.id, before);
            }
        }
    }
}
