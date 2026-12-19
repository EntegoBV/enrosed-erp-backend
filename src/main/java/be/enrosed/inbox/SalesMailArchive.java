package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.shared.mail.MailboxRoute;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The local Sent folder for document mail accepted outside Gmail. One immutable copy per send in the team's
 * mailbox, filed by the sales document's customer. No delivery calls here. The ordinary store handles sanitising,
 * search, previews, attachments, chat changes and the native clients. ERP ids never go to Google.
 */
@ApplicationScoped
public class SalesMailArchive {
    private static final Logger LOG = Logger.getLogger(SalesMailArchive.class);
    private static final String PREFIX = "erp-";

    @Inject InboxService inbox;
    @Inject ThreadStore store;
    @Inject ObjectMapper json;
    @ConfigProperty(name = "enrosed.mail.sales-copy") Optional<String> salesCopy;

    public static boolean local(String remoteId) {
        return remoteId != null && remoteId.startsWith(PREFIX);
    }

    /** Fetch the bytes only on download, thumbnail or forward, after the caller checked mailbox visibility. */
    public static byte[] file(long mailbox, String remoteId, long attachmentId) {
        return QuarkusTransaction.requiringNew().call(() -> InboxAttachmentEntity.getEntityManager().createQuery(
                "select a.erpContent from InboxAttachmentEntity a, InboxMessageEntity m where a.messageId = m.id"
                + " and a.id = :id and m.mailboxId = :box and m.remoteId = :remote and a.erpContent is not null", byte[].class)
                .setParameter("id", attachmentId).setParameter("box", mailbox).setParameter("remote", remoteId)
                .getResultStream().findFirst().orElseThrow(() -> new GmailException(GmailException.Code.NOT_FOUND)));
    }

    /** A failure to file an accepted mail must never roll back the ERP's own transaction. */
    void sent(MailboxRoute.Outgoing mail, String from, String messageId, String actor) {
        Instant at = Instant.now();
        String id = key(messageId);
        for (int attempt = 0; ; attempt++) {
            try {
                Long saved = QuarkusTransaction.requiringNew().call(() -> {
                    InboxMailboxEntity box = teamBox(from);
                    if (box == null) return null;
                    return keep(box.id, mail, from, messageId, id, at, actor, false);
                });
                if (saved == null) LOG.warnf("Inbox: no matching team mailbox or customer for sent document %s", mail.documentNumber());
                return;
            } catch (RuntimeException failure) {
                if (attempt > 0 || !(ThreadStore.uniqueViolation(failure) || ThreadStore.lockConflict(failure))) throw failure;
            }
        }
    }

    /** Preserve distinct resends. A repeated receipt of one provider acceptance has the same local id. */
    static String key(String messageId) {
        return PREFIX + (messageId == null || messageId.isBlank() ? UUID.randomUUID()
                : UUID.nameUUIDFromBytes(messageId.strip().getBytes(StandardCharsets.UTF_8)));
    }

    private InboxMailboxEntity teamBox(String from) {
        List<InboxMailboxEntity> boxes = InboxMailboxEntity.list("visibility = ?1 and provider = ?2",
                InboxMailboxEntity.TEAM, InboxMailboxEntity.GMAIL);
        if (boxes.size() == 1) return boxes.get(0);
        RemoteMail.Address sender = MailAddresses.first(from);
        for (String email : List.of(salesCopy.orElse(""), sender == null ? "" : sender.email())) {
            List<InboxMailboxEntity> matching = boxes.stream().filter(box -> InboxSenders.find(box, json, email) != null).toList();
            if (matching.size() == 1) return matching.get(0);
        }
        return null;
    }

    /** Within a short transaction. A restored copy uses the same mailbox as its verified team receipt. */
    Long keep(long mailboxId, MailboxRoute.Outgoing mail, String from, String messageId, String id, Instant at,
              String actor, boolean historical) {
        InboxMailboxEntity box = InboxMailboxEntity.findById(mailboxId, LockModeType.PESSIMISTIC_READ);
        if (box == null || !InboxMailboxEntity.TEAM.equals(box.visibility) || !InboxMailboxEntity.GMAIL.equals(box.provider)) return null;
        Long documentId = mail.documentId();
        Long customerId = mail.customerId();
        if (documentId == null) {
            Object[] document = inbox.documentByNumber(mail.documentNumber());
            if (document == null || document[1] == null) return null;
            documentId = ((Number) document[0]).longValue();
            customerId = ((Number) document[1]).longValue();
        }
        if (customerId == null || mail.to() == null || mail.html() == null || mail.html().isBlank()) return null;
        ThreadStore.Own own = store.own();
        String to = mail.to().replace(';', ',');
        if (MailAddresses.parse(to).stream().noneMatch(recipient -> !own.contains(recipient.email()))) return null;
        InboxMessageEntity existing = InboxMessageEntity.find("mailboxId = ?1 and remoteId = ?2", box.id, id).firstResult();
        if (existing != null) {
            if (!documentId.equals(existing.erpDocumentId)) throw new IllegalStateException("Conflicting sent receipt");
            return existing.id;
        }

        var headers = new HashMap<String, String>();
        headers.put("from", from);
        headers.put("to", to);
        if (mail.cc() != null) headers.put("cc", mail.cc().replace(';', ','));
        headers.put("subject", mail.subject());
        if (messageId != null && messageId.matches("<[^\\s<>]+@[^\\s<>]+>")) headers.put("message-id", messageId);
        List<RemoteMail.Part> parts = new ArrayList<>();
        for (MailboxRoute.Attachment file : mail.attachments()) {
            parts.add(new RemoteMail.Part(String.valueOf(parts.size()), file.fileName(), file.contentType(),
                    file.content().length, null, false));
        }
        String text = MailHtml.plainTextOf(mail.html());
        var message = new RemoteMail.Message(id, List.of("SENT"), text, at, headers,
                new RemoteMail.Body(text, mail.html(), parts), !parts.isEmpty());
        ThreadStore.Stored stored = store.store(box, new RemoteMail.Thread(id, List.of(message), true), ThreadStore.Origin.SEND);
        if (stored.added().size() != 1) throw new IllegalStateException("Missing sent copy");
        InboxMessageEntity row = stored.added().getFirst();
        row.sentBy = actor;
        row.erpDocumentId = documentId;
        if (!parts.isEmpty()) {
            for (InboxAttachmentEntity file : InboxAttachmentEntity.<InboxAttachmentEntity>list("messageId", row.id)) {
                file.erpContent = mail.attachments().get(Integer.parseInt(file.partId)).content();
            }
        }
        InboxThreadEntity thread = InboxThreadEntity.findById(row.threadId);
        thread.partyType = InboxDirectory.CUSTOMER;
        thread.partyId = customerId;
        thread.linkSource = InboxThreadEntity.LINK_MANUAL;
        thread.kind = InboxThreadEntity.CONVERSATION;
        thread.assignee = actor;
        InboxService.applyState(thread, mail.awaitAnswer() ? InboxThreadEntity.WAITING : InboxThreadEntity.DONE, null, actor, at);
        if (!historical) showCustomerChat(customerId, at);
        return row.id;
    }

    /** Sending a new sales document brings the chat back. Recovering an old one respects Afgehandeld. */
    static void showCustomerChat(long customerId, Instant at) {
        InboxChatEntity.update("archivedAt = null, archivedBy = null, updatedAt = ?1 where chatKey = ?2 and archivedAt is not null and updatedAt <= ?1",
                at, "customer-" + customerId);
    }
}
