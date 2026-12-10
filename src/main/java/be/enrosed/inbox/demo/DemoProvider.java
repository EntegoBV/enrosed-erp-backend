package be.enrosed.inbox.demo;

import be.enrosed.inbox.InboxAttachmentEntity;
import be.enrosed.inbox.InboxMailboxEntity;
import be.enrosed.inbox.InboxMessageEntity;
import be.enrosed.inbox.InboxSenders;
import be.enrosed.inbox.InboxThreadEntity;
import be.enrosed.inbox.MailHtml;
import be.enrosed.inbox.MailProvider;
import be.enrosed.inbox.RemoteMail;
import be.enrosed.inbox.SyncBackoff;
import be.enrosed.inbox.ThreadStore;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The example mailbox. It works on its own rows only: no network call of any kind, and nothing it is given ever
 * leaves the server, so a demo mailbox cannot send real mail. Its "correspondents" answer once, 20 to 40 seconds after
 * someone replied from the ERP, so the screens can be judged with mail moving.
 */
@ApplicationScoped
public class DemoProvider implements MailProvider {
    /** How many sent files the example mailbox keeps in memory. */
    private static final int KEPT_FILES = 50;

    private final ThreadStore store;
    /**
     * The files sent through the example mailbox (an ERP quote's PDF), kept in memory while the server runs, so the
     * conversation hands out the real file; after a restart, or for its own example mail, it makes one up as before.
     */
    private final Map<String, byte[]> sentFiles = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                    return size() > KEPT_FILES;
                }
            });

    public DemoProvider(ThreadStore store) {
        this.store = store;
    }

    @Override
    public String code() {
        return InboxMailboxEntity.DEMO;
    }

    @Override
    public boolean syncTick(long mailboxId, Instant round) {
        Instant now = Instant.now();
        return QuarkusTransaction.requiringNew().call(() -> {
            InboxMailboxEntity mailbox = InboxMailboxEntity.findById(mailboxId);
            if (mailbox == null || !mailbox.isDemo()) return false;
            List<InboxThreadEntity> waiting = InboxThreadEntity.list(
                    "mailboxId = ?1 and lastDirection = ?2 and lastMessageAt > ?3", mailboxId, InboxMessageEntity.OUT,
                    now.minusSeconds(3600));
            for (InboxThreadEntity thread : waiting) {
                InboxMessageEntity newest = InboxMessageEntity.<InboxMessageEntity>find(
                        "threadId = ?1 order by sentAt desc, id desc", thread.id).firstResult();
                if (newest == null || newest.sentBy == null || thread.counterpartEmail.isBlank()) continue;
                long delay = 20 + Math.floorMod(thread.id * 7 + newest.id * 13, 21);
                if (newest.sentAt.plusSeconds(delay).isAfter(now)) continue;
                store.store(mailbox, answer(thread, newest, now), ThreadStore.Origin.INCREMENTAL);
            }
            mailbox.lastSyncAt = now;
            /* A tick that failed on the database earlier was counted on the row; this one worked. */
            mailbox.lastSyncError = null;
            SyncBackoff.succeeded(mailbox);
            return true;
        });
    }

    private RemoteMail.Thread answer(InboxThreadEntity thread, InboxMessageEntity ours, Instant now) {
        /* The customer's own words tell the language; a conversation the ERP started (a quote) has only ours. */
        String language = DemoContent.languageOf(InboxMessageEntity.<InboxMessageEntity>find(
                "threadId = ?1 and direction = ?2 order by sentAt", thread.id, InboxMessageEntity.IN).firstResultOptional()
                .map(row -> (row.bodyText == null ? "" : row.bodyText) + " " + (row.subject == null ? "" : row.subject))
                .orElse((ours.bodyText == null ? "" : ours.bodyText) + " " + thread.subject));
        String name = thread.counterpartName == null || thread.counterpartName.equals(thread.counterpartEmail)
                ? null : thread.counterpartName;
        String text = DemoContent.cannedAnswer(language, name);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("from", (name == null ? "" : "\"" + name + "\" ") + "<" + thread.counterpartEmail + ">");
        headers.put("to", ours.fromEmail);
        headers.put("subject", DemoContent.reSubject(thread.subject));
        headers.put("message-id", "<" + UUID.randomUUID() + "@demo.enrosed.test>");
        if (ours.rfcMessageId != null) headers.put("in-reply-to", ours.rfcMessageId);
        RemoteMail.Message message = new RemoteMail.Message("demo-" + UUID.randomUUID(), List.of("INBOX", "UNREAD"),
                text.lines().findFirst().orElse(""), now, headers, new RemoteMail.Body(text, null, List.of()), false);
        return new RemoteMail.Thread(thread.remoteId, List.of(message), false);
    }

    @Override
    public RemoteMail.Thread loadThread(InboxMailboxEntity mailbox, String threadRemoteId) {
        /* Every body of the example mailbox is stored when it is made. */
        return null;
    }

    @Override
    public byte[] attachment(InboxMailboxEntity mailbox, String messageRemoteId, InboxAttachmentEntity attachment) {
        byte[] sent = sentFiles.get(messageRemoteId + "/" + attachment.partId);
        return sent != null ? sent : DemoFiles.bytesFor(attachment.fileName, attachment.mimeType);
    }

    @Override
    public RemoteMail.Sent send(InboxMailboxEntity mailbox, RemoteMail.Outgoing mail) {
        String messageId = "demo-" + UUID.randomUUID();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("from", "\"" + mail.fromName().replace("\"", "") + "\" <" + mail.fromEmail() + ">");
        headers.put("to", join(mail.to()));
        if (!mail.cc().isEmpty()) headers.put("cc", join(mail.cc()));
        headers.put("subject", mail.subject());
        /* Round 9: an outbox mail keeps the Message-ID the server gave it, as Gmail would. */
        headers.put("message-id", mail.messageId() != null && !mail.messageId().isBlank() ? mail.messageId()
                : "<" + UUID.randomUUID() + "@demo.enrosed.test>");
        if (mail.inReplyTo() != null) headers.put("in-reply-to", mail.inReplyTo());
        if (mail.references() != null) headers.put("references", mail.references());
        List<RemoteMail.Part> parts = new ArrayList<>();
        int index = 1;
        for (RemoteMail.File file : mail.files()) {
            String partId = "demo-" + index++;
            parts.add(new RemoteMail.Part(partId, file.fileName(), file.mimeType(), file.bytes().length, null, false));
            sentFiles.put(messageId + "/" + partId, file.bytes());
        }
        String snippet = mail.text() == null ? "" : mail.text().strip().lines().findFirst().orElse("");
        RemoteMail.Message message = new RemoteMail.Message(messageId, List.of("SENT"), MailHtml.escape(snippet),
                Instant.now(), headers, new RemoteMail.Body(mail.text(), mail.html(), parts), !parts.isEmpty());
        String threadId = mail.threadRemoteId() == null ? "demo-" + UUID.randomUUID() : mail.threadRemoteId();
        return new RemoteMail.Sent(new RemoteMail.Thread(threadId, List.of(message), false), messageId);
    }

    private static String join(List<RemoteMail.Address> addresses) {
        return addresses.stream().map(address -> address.name() == null ? address.email()
                        : "\"" + address.name().replace("\"", "") + "\" <" + address.email() + ">")
                .collect(Collectors.joining(", "));
    }

    @Override
    public void modifyLabels(InboxMailboxEntity mailbox, String threadRemoteId, List<String> add, List<String> remove) {
        /* The rows were already changed; there is no mailbox behind them. */
    }

    @Override
    public void modifyMessageLabels(InboxMailboxEntity mailbox, List<String> messageRemoteIds, List<String> add, List<String> remove) {
        /* The rows were already changed; there is no mailbox behind them. */
    }

    /** The example mailbox writes from its own address only. No name of its own: the mailbox name or the staff member's stands. */
    @Override
    public RemoteMail.SendAs sendAs(InboxMailboxEntity mailbox) {
        return new RemoteMail.SendAs(List.of(new InboxSenders.Sender(mailbox.email, null, true, true)), List.of());
    }

    @Override
    public void disconnect(InboxMailboxEntity mailbox) {
        /* Nothing to give back. */
    }
}
