package be.enrosed.inbox.gmail;

import be.enrosed.inbox.InboxAttachmentEntity;
import be.enrosed.inbox.InboxConfig;
import be.enrosed.inbox.InboxMailboxEntity;
import be.enrosed.inbox.InboxThreadEntity;
import be.enrosed.inbox.MailAddresses;
import be.enrosed.inbox.MailProvider;
import be.enrosed.inbox.RemoteMail;
import be.enrosed.inbox.ThreadStore;
import com.fasterxml.jackson.databind.JsonNode;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gmail over its REST API. A sync tick reads the history since the last one (or, for a new mailbox, one page of the
 * backfill at a time) and stores each changed thread in its own short transaction; HTTP never runs inside one.
 */
@ApplicationScoped
public class GmailProvider implements MailProvider {
    private static final Logger LOG = Logger.getLogger(GmailProvider.class);
    private static final ZoneId ZONE = ZoneId.of("Europe/Brussels");
    private static final int MAX_THREADS_PER_TICK = 300;
    private static final int RAW_LIMIT = 4 * 1024 * 1024;
    private static final String METADATA = "format=metadata"
            + "&metadataHeaders=From&metadataHeaders=To&metadataHeaders=Cc&metadataHeaders=Reply-To"
            + "&metadataHeaders=Subject&metadataHeaders=Date&metadataHeaders=Message-ID&metadataHeaders=References"
            + "&metadataHeaders=In-Reply-To&metadataHeaders=List-Unsubscribe&metadataHeaders=List-Id"
            + "&metadataHeaders=Precedence&metadataHeaders=Auto-Submitted";
    private static final Pattern CHARSET = Pattern.compile("charset\\s*=\\s*\"?([^\";\\s]+)", Pattern.CASE_INSENSITIVE);

    private final GmailClient client;
    private final ThreadStore store;
    private final InboxConfig config;

    public GmailProvider(GmailClient client, ThreadStore store, InboxConfig config) {
        this.client = client;
        this.store = store;
        this.config = config;
    }

    @Override
    public String code() {
        return InboxMailboxEntity.GMAIL;
    }

    /* ------------------------------------------------------------------ sync */

    /** What one tick met that did not stop it: threads that could not be read. */
    private static final class Tick {
        int failedThreads;
    }

    static final String THREAD_FAILURE = "Een of meer gesprekken konden niet gelezen worden; ze komen terug zodra er iets "
            + "in verandert.";

    @Override
    public void syncTick(long mailboxId) {
        InboxMailboxEntity mailbox = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.findById(mailboxId));
        if (mailbox == null || !InboxMailboxEntity.CONNECTED.equals(mailbox.status)) return;
        Tick tick = new Tick();
        try {
            if (mailbox.historyId == null) {
                JsonNode profile = mailboxCall(() -> client.get(mailbox, "/gmail/v1/users/me/profile"));
                String historyId = profile.path("historyId").asText(null);
                QuarkusTransaction.requiringNew().run(() -> restartBackfill(mailboxId, historyId));
            } else {
                incremental(mailbox, tick);
            }
            InboxMailboxEntity current = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.findById(mailboxId));
            if (current != null && !current.backfillDone) backfillPage(current, tick);
            QuarkusTransaction.requiringNew().run(() -> {
                InboxMailboxEntity row = InboxMailboxEntity.findById(mailboxId);
                if (row == null) return;
                row.lastSyncAt = Instant.now();
                row.lastSyncError = tick.failedThreads > 0 ? THREAD_FAILURE : null;
                row.updatedAt = Instant.now();
            });
        } catch (GmailException failure) {
            recordFailure(mailboxId, failure);
        }
    }

    /** A call about the whole mailbox (profile, history, list): a refusal there is a refusal of the grant. */
    private static JsonNode mailboxCall(java.util.function.Supplier<JsonNode> call) {
        try {
            return call.get();
        } catch (GmailException failure) {
            if (failure.code() == GmailException.Code.DENIED) throw new GmailException(GmailException.Code.FORBIDDEN);
            throw failure;
        }
    }

    /** Keeps the failure on the mailbox in Dutch; a lost grant asks for a new connection and stops the sync. */
    public void recordFailure(long mailboxId, GmailException failure) {
        LOG.warnf("Inbox: synchroniseren van mailbox %d mislukt (%s)", mailboxId, failure.code());
        if (failure.needsReconnect()) client.forget(mailboxId);
        QuarkusTransaction.requiringNew().run(() -> {
            InboxMailboxEntity row = InboxMailboxEntity.findById(mailboxId);
            if (row == null) return;
            if (failure.needsReconnect()) {
                row.status = InboxMailboxEntity.NEEDS_RECONNECT;
                row.statusDetail = failure.dutch();
            }
            row.lastSyncError = failure.dutch();
            row.updatedAt = Instant.now();
        });
    }

    /** history_id first, then the backfill over the configured number of days from today. */
    private void restartBackfill(long mailboxId, String historyId) {
        InboxMailboxEntity row = InboxMailboxEntity.findById(mailboxId);
        if (row == null) return;
        row.historyId = historyId;
        row.backfillPageToken = null;
        row.backfillDone = false;
        row.backfillAfter = LocalDate.now(ZONE).minusDays(config.backfillDays());
        row.updatedAt = Instant.now();
    }

    private void incremental(InboxMailboxEntity mailbox, Tick tick) {
        String start = mailbox.historyId;
        String pageToken = null;
        int done = 0;
        Set<String> seen = new LinkedHashSet<>();
        while (true) {
            JsonNode page;
            try {
                String token = pageToken;
                page = mailboxCall(() -> client.get(mailbox, "/gmail/v1/users/me/history?startHistoryId="
                        + GmailClient.enc(start) + "&maxResults=500"
                        + (token == null ? "" : "&pageToken=" + GmailClient.enc(token))));
            } catch (GmailException failure) {
                if (failure.code() != GmailException.Code.NOT_FOUND) throw failure;
                /* The history is too old (a week or more without a sync): start over from today's position. The
                   restarted backfill also refreshes conversations we already have, so replies that came in during
                   the gap arrive. */
                JsonNode profile = mailboxCall(() -> client.get(mailbox, "/gmail/v1/users/me/profile"));
                String historyId = profile.path("historyId").asText(null);
                long id = mailbox.id;
                QuarkusTransaction.requiringNew().run(() -> restartBackfill(id, historyId));
                return;
            }
            List<String> threadIds = new ArrayList<>();
            Set<String> withNewMail = new java.util.HashSet<>();
            String lastRecord = null;
            for (JsonNode record : page.path("history")) {
                lastRecord = record.path("id").asText(lastRecord);
                for (String field : List.of("messagesAdded", "messagesDeleted", "labelsAdded", "labelsRemoved")) {
                    for (JsonNode change : record.path(field)) {
                        String threadId = change.path("message").path("threadId").asText(null);
                        if (threadId == null) continue;
                        if ("messagesAdded".equals(field)) withNewMail.add(threadId);
                        if (seen.add(threadId)) threadIds.add(threadId);
                    }
                }
            }
            for (String threadId : threadIds) {
                /* New mail comes with its body at once, so opening it is instant; label changes need headers only. */
                boolean full = withNewMail.contains(threadId) || !known(mailbox.id, threadId);
                refreshSafely(mailbox, threadId, ThreadStore.Origin.INCREMENTAL, full, tick);
                done++;
            }
            String next = page.path("nextPageToken").asText(null);
            String advanceTo = next == null ? page.path("historyId").asText(lastRecord) : lastRecord;
            if (advanceTo != null) {
                long id = mailbox.id;
                QuarkusTransaction.requiringNew().run(() -> {
                    InboxMailboxEntity row = InboxMailboxEntity.findById(id);
                    if (row != null) row.historyId = advanceTo;
                });
            }
            /* A page is always finished (history ids only move per page); new pages stop at the cap. */
            if (next == null || done >= MAX_THREADS_PER_TICK) return;
            pageToken = next;
        }
    }

    /**
     * One list page per tick. Every listed thread is read again (headers only), also the ones we have: after a
     * history gap or a reconnect that is how replies in known conversations still arrive.
     */
    private void backfillPage(InboxMailboxEntity mailbox, Tick tick) {
        LocalDate after = mailbox.backfillAfter == null
                ? LocalDate.now(ZONE).minusDays(config.backfillDays()) : mailbox.backfillAfter;
        String query = "after:" + after.format(DateTimeFormatter.ofPattern("yyyy/MM/dd")) + " -in:chats";
        JsonNode page = mailboxCall(() -> client.get(mailbox, "/gmail/v1/users/me/threads?q=" + GmailClient.enc(query)
                + "&maxResults=50"
                + (mailbox.backfillPageToken == null ? "" : "&pageToken=" + GmailClient.enc(mailbox.backfillPageToken))));
        for (JsonNode thread : page.path("threads")) {
            String threadId = thread.path("id").asText(null);
            if (threadId == null) continue;
            refreshSafely(mailbox, threadId, ThreadStore.Origin.BACKFILL, false, tick);
        }
        String next = page.path("nextPageToken").asText(null);
        long id = mailbox.id;
        QuarkusTransaction.requiringNew().run(() -> {
            InboxMailboxEntity row = InboxMailboxEntity.findById(id);
            if (row == null) return;
            row.backfillPageToken = next;
            if (next == null) row.backfillDone = true;
            row.updatedAt = Instant.now();
        });
    }

    /**
     * One thread that cannot be read or stored (a damaged mail, a refused part) never stops the mailbox: it is logged
     * by ids and class only, the tick goes on, and it comes back when it changes again. Problems of the whole mailbox
     * (connection, quota, Google down) still stop the tick.
     */
    private void refreshSafely(InboxMailboxEntity mailbox, String threadId, ThreadStore.Origin origin, boolean full, Tick tick) {
        try {
            refreshThread(mailbox, threadId, origin, full);
        } catch (GmailException failure) {
            if (failure.stopsTick()) throw failure;
            tick.failedThreads++;
            LOG.warnf("Inbox: gesprek %s van mailbox %d overgeslagen (%s)", threadId, mailbox.id, failure.code());
        } catch (RuntimeException failure) {
            tick.failedThreads++;
            LOG.warnf("Inbox: gesprek %s van mailbox %d overgeslagen (%s)", threadId, mailbox.id,
                    failure.getClass().getSimpleName());
        }
    }

    private static boolean known(long mailboxId, String threadId) {
        return QuarkusTransaction.requiringNew().call(() ->
                InboxThreadEntity.count("mailboxId = ?1 and remoteId = ?2", mailboxId, threadId) > 0);
    }

    /** Reads one thread and stores it; a thread Gmail no longer has is removed here too. */
    public void refreshThread(InboxMailboxEntity mailbox, String threadId, ThreadStore.Origin origin, boolean full) {
        RemoteMail.Thread remote;
        try {
            remote = fetchThread(mailbox, threadId, full);
        } catch (GmailException failure) {
            if (failure.code() != GmailException.Code.NOT_FOUND) throw failure;
            QuarkusTransaction.requiringNew().run(() -> {
                InboxThreadEntity local = InboxThreadEntity.find("mailboxId = ?1 and remoteId = ?2", mailbox.id, threadId)
                        .firstResult();
                if (local != null) ThreadStore.deleteThread(local.id);
            });
            return;
        }
        store.storeInNewTransaction(mailbox, remote, origin);
    }

    private RemoteMail.Thread fetchThread(InboxMailboxEntity mailbox, String threadId, boolean full) {
        JsonNode answer = client.get(mailbox, "/gmail/v1/users/me/threads/" + GmailClient.enc(threadId) + "?"
                + (full ? "format=full" : METADATA));
        List<RemoteMail.Message> messages = new ArrayList<>();
        for (JsonNode message : answer.path("messages")) messages.add(message(message, full));
        return new RemoteMail.Thread(threadId, messages, true);
    }

    @Override
    public RemoteMail.Thread loadThread(InboxMailboxEntity mailbox, String threadRemoteId) {
        return fetchThread(mailbox, threadRemoteId, true);
    }

    /* --------------------------------------------------------------- parsing */

    private RemoteMail.Message message(JsonNode node, boolean full) {
        List<String> labels = new ArrayList<>();
        for (JsonNode label : node.path("labelIds")) labels.add(label.asText());
        JsonNode payload = node.path("payload");
        Map<String, String> headers = headers(payload);
        Instant sentAt = null;
        String internal = node.path("internalDate").asText(null);
        if (internal != null) {
            try {
                sentAt = Instant.ofEpochMilli(Long.parseLong(internal));
            } catch (NumberFormatException ignored) {
                sentAt = null;
            }
        }
        RemoteMail.Body body = null;
        if (full) {
            BodyWalk walk = new BodyWalk();
            walk.visit(payload, true);
            body = new RemoteMail.Body(walk.text, walk.html, walk.parts);
        }
        boolean likely = "multipart/mixed".equalsIgnoreCase(payload.path("mimeType").asText(""));
        return new RemoteMail.Message(node.path("id").asText(), labels, node.path("snippet").asText(""), sentAt,
                headers, body, likely);
    }

    private static Map<String, String> headers(JsonNode part) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (JsonNode header : part.path("headers")) {
            String name = header.path("name").asText("").toLowerCase(Locale.ROOT);
            if (name.isEmpty() || headers.containsKey(name)) continue;
            /* Only the subject is decoded here. Address headers are parsed first and their names decoded after
               (an encoded name cannot add an address); Message-ID, References and In-Reply-To stay as received. */
            String value = header.path("value").asText("");
            headers.put(name, "subject".equals(name) ? MailAddresses.decode(value) : value);
        }
        return headers;
    }

    /** Walks the MIME tree: the first text/plain and text/html bodies, every named or inline part as attachment. */
    private static final class BodyWalk {
        String text;
        String html;
        final List<RemoteMail.Part> parts = new ArrayList<>();

        void visit(JsonNode part, boolean top) {
            String mime = part.path("mimeType").asText("").toLowerCase(Locale.ROOT);
            if (mime.startsWith("multipart/")) {
                for (JsonNode child : part.path("parts")) visit(child, false);
                return;
            }
            Map<String, String> headers = headers(part);
            String fileName = part.path("filename").asText("");
            String disposition = headers.getOrDefault("content-disposition", "").toLowerCase(Locale.ROOT);
            String contentId = headers.get("content-id");
            if (contentId != null) {
                contentId = contentId.strip();
                if (contentId.startsWith("<") && contentId.endsWith(">")) contentId = contentId.substring(1, contentId.length() - 1);
                if (contentId.isBlank()) contentId = null;
            }
            boolean attachment = !fileName.isBlank() || disposition.startsWith("attachment")
                    || (contentId != null && !mime.startsWith("text/"));
            if (attachment && !top) {
                parts.add(new RemoteMail.Part(part.path("partId").asText(""), fileName.isBlank() ? null : fileName, mime,
                        part.path("body").path("size").asLong(0), contentId,
                        contentId != null && !disposition.startsWith("attachment")));
                return;
            }
            String data = part.path("body").path("data").asText(null);
            if (data == null) return;
            if ("text/plain".equals(mime) && text == null) text = decode(data, headers.get("content-type"));
            else if ("text/html".equals(mime) && html == null) html = decode(data, headers.get("content-type"));
        }
    }

    static String decode(String base64url, String contentType) {
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(base64url.strip());
        } catch (IllegalArgumentException damaged) {
            return null;
        }
        Charset charset = StandardCharsets.UTF_8;
        if (contentType != null) {
            Matcher matcher = CHARSET.matcher(contentType);
            if (matcher.find()) {
                try {
                    charset = Charset.forName(matcher.group(1).strip());
                } catch (RuntimeException unknown) {
                    charset = StandardCharsets.UTF_8;
                }
            }
        }
        return new String(bytes, charset);
    }

    /* ------------------------------------------------------- other operations */

    @Override
    public byte[] attachment(InboxMailboxEntity mailbox, String messageRemoteId, InboxAttachmentEntity attachment) {
        JsonNode message = client.get(mailbox, "/gmail/v1/users/me/messages/" + GmailClient.enc(messageRemoteId) + "?format=full");
        JsonNode part = findPart(message.path("payload"), attachment.partId);
        if (part == null) throw new GmailException(GmailException.Code.NOT_FOUND);
        String data = part.path("body").path("data").asText(null);
        if (data == null) {
            String attachmentId = part.path("body").path("attachmentId").asText(null);
            if (attachmentId == null) throw new GmailException(GmailException.Code.NOT_FOUND);
            JsonNode answer = client.get(mailbox, "/gmail/v1/users/me/messages/" + GmailClient.enc(messageRemoteId)
                    + "/attachments/" + GmailClient.enc(attachmentId));
            data = answer.path("data").asText(null);
        }
        if (data == null) throw new GmailException(GmailException.Code.NOT_FOUND);
        try {
            return Base64.getUrlDecoder().decode(data.strip());
        } catch (IllegalArgumentException damaged) {
            throw new GmailException(GmailException.Code.FAILED);
        }
    }

    private static JsonNode findPart(JsonNode part, String partId) {
        if (partId.equals(part.path("partId").asText(null))) return part;
        for (JsonNode child : part.path("parts")) {
            JsonNode found = findPart(child, partId);
            if (found != null) return found;
        }
        return null;
    }

    @Override
    public RemoteMail.Sent send(InboxMailboxEntity mailbox, RemoteMail.Outgoing mail) {
        byte[] raw = MimeComposer.build(mail);
        JsonNode answer;
        if (raw.length < RAW_LIMIT) {
            Map<String, Object> body = new HashMap<>();
            body.put("raw", Base64.getUrlEncoder().withoutPadding().encodeToString(raw));
            if (mail.threadRemoteId() != null) body.put("threadId", mail.threadRemoteId());
            answer = client.postJson(mailbox, "/gmail/v1/users/me/messages/send", body, Duration.ofSeconds(120));
        } else {
            String boundary = "inbox-" + java.util.UUID.randomUUID();
            String metadata = mail.threadRemoteId() == null ? "{}"
                    : "{\"threadId\":\"" + mail.threadRemoteId().replaceAll("[^A-Za-z0-9]", "") + "\"}";
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(raw.length + 512);
            byte[] head = ("--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n" + metadata
                    + "\r\n--" + boundary + "\r\nContent-Type: message/rfc822\r\n\r\n").getBytes(StandardCharsets.UTF_8);
            byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
            out.writeBytes(head);
            out.writeBytes(raw);
            out.writeBytes(tail);
            answer = client.postBytes(mailbox, "/upload/gmail/v1/users/me/messages/send?uploadType=multipart",
                    "multipart/related; boundary=" + boundary, out.toByteArray());
        }
        String messageId = answer.path("id").asText(null);
        String threadId = answer.path("threadId").asText(null);
        if (messageId == null || threadId == null) throw new GmailException(GmailException.Code.FAILED);
        RemoteMail.Thread thread;
        try {
            thread = fetchThread(mailbox, threadId, true);
        } catch (GmailException afterSend) {
            /* The mail left; the thread arrives with the next sync. */
            thread = null;
        }
        return new RemoteMail.Sent(thread, messageId);
    }

    @Override
    public void modifyLabels(InboxMailboxEntity mailbox, String threadRemoteId, List<String> add, List<String> remove) {
        Map<String, Object> body = new HashMap<>();
        body.put("addLabelIds", add);
        body.put("removeLabelIds", remove);
        client.postJson(mailbox, "/gmail/v1/users/me/threads/" + GmailClient.enc(threadRemoteId) + "/modify", body, null);
    }

    @Override
    public void disconnect(InboxMailboxEntity mailbox) {
        client.revoke(mailbox.refreshTokenEnc);
        client.forget(mailbox.id);
    }
}
