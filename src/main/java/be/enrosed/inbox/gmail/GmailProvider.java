package be.enrosed.inbox.gmail;

import be.enrosed.inbox.InboxAttachmentEntity;
import be.enrosed.inbox.InboxConfig;
import be.enrosed.inbox.InboxMailboxEntity;
import be.enrosed.inbox.InboxThreadEntity;
import be.enrosed.inbox.MailAddresses;
import be.enrosed.inbox.MailCharset;
import be.enrosed.inbox.MailHtml;
import be.enrosed.inbox.MailProvider;
import be.enrosed.inbox.RemoteMail;
import be.enrosed.inbox.SalesMailArchive;
import be.enrosed.inbox.SyncBackoff;
import be.enrosed.inbox.ThreadStore;
import com.fasterxml.jackson.databind.JsonNode;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Gmail over its REST API. A sync tick reads the history since the last one (or, for a new mailbox, one page of the
 * backfill at a time) and stores each changed thread in its own short transaction; HTTP never runs inside one, and
 * neither does any waiting: the gate, a new try and the pause between two reads all happen between transactions.
 *
 * Google's limits (round 7; the sync logged RATE_LIMITED twice in ten minutes of real use and threw a half-read page
 * away each time): calls pass GmailClient's gate and are tried again there; a tick breathes between two conversation
 * reads; what a stopped tick had read is remembered, so the tick that repeats it starts where it stopped; a failed
 * tick makes the mailbox wait (SyncBackoff); and a message's file list is remembered for a minute, so its pictures
 * cost one read of the message together instead of one each.
 */
@ApplicationScoped
public class GmailProvider implements MailProvider {
    private static final Logger LOG = Logger.getLogger(GmailProvider.class);
    private static final ZoneId ZONE = ZoneId.of("Europe/Brussels");
    private static final int MAX_THREADS_PER_TICK = 300;
    /** How many mails one users.messages.batchModify takes. */
    private static final int BATCH_MODIFY = 1_000;
    private static final int RAW_LIMIT = 4 * 1024 * 1024;
    private static final List<String> HISTORY_CHANGES = List.of("messagesAdded", "messagesDeleted", "labelsAdded",
            "labelsRemoved");
    private static final String METADATA = "format=metadata"
            + "&metadataHeaders=From&metadataHeaders=To&metadataHeaders=Cc&metadataHeaders=Reply-To"
            + "&metadataHeaders=Subject&metadataHeaders=Date&metadataHeaders=Message-ID&metadataHeaders=References"
            + "&metadataHeaders=In-Reply-To&metadataHeaders=List-Unsubscribe&metadataHeaders=List-Id"
            + "&metadataHeaders=Precedence&metadataHeaders=Auto-Submitted";

    private final GmailClient client;
    private final ThreadStore store;
    private final InboxConfig config;
    /** What the ticks of a mailbox read of work that is not finished yet. In memory: after a restart it is read once more. */
    private final Map<Long, Progress> progress = new ConcurrentHashMap<>();
    private final GmailMessageCache messages = new GmailMessageCache();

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

    /**
     * What the ticks of one mailbox have read of work that is not finished (round 7). A history page and a backfill
     * page only count once every conversation in them is stored. A tick that Google stopped at conversation 40 used
     * to begin at conversation 1 again a minute later, and met the same limit at the same place.
     */
    private static final class Progress {
        /** A conversation's stored copy is complete up to this history id; full = that read had the bodies. */
        private record Read(String upTo, boolean full) {}

        private final Map<String, Read> read = new HashMap<>();
        /** The backfill page being read (its page token, "" for the first) and the conversations of it that are in. */
        private String page;
        private final Set<String> pageRead = new HashSet<>();

        /** Nothing about this conversation is newer than what the last read of it stored. */
        synchronized boolean covers(String threadId, String newestRecord, boolean needsBodies) {
            Read before = read.get(threadId);
            return before != null && (before.full() || !needsBodies) && notAfter(newestRecord, before.upTo());
        }

        synchronized void stored(String threadId, String upTo, boolean full) {
            if (upTo == null) return;
            /* Never reached in practice; a guard against growing without end while Google keeps refusing. */
            if (read.size() >= 20_000) read.clear();
            read.put(threadId, new Read(upTo, full));
        }

        /** The history position moved here: reads that reach no further say nothing about what comes. */
        synchronized void forgetUpTo(String historyId) {
            read.values().removeIf(entry -> notAfter(entry.upTo(), historyId));
        }

        synchronized void startPage(String token) {
            if (token.equals(page)) return;
            page = token;
            pageRead.clear();
        }

        synchronized boolean inPage(String threadId) {
            return pageRead.contains(threadId);
        }

        synchronized void storedInPage(String threadId) {
            pageRead.add(threadId);
        }

        synchronized void pageDone() {
            page = null;
            pageRead.clear();
        }
    }

    /** History ids are whole numbers that only grow. True when both are numbers and id is not past limit. */
    static boolean notAfter(String id, String limit) {
        return number(id) && number(limit) && new BigInteger(id).compareTo(new BigInteger(limit)) <= 0;
    }

    /** The larger of two history ids; one that is no number never wins. */
    static String later(String one, String other) {
        if (!number(one)) return number(other) ? other : null;
        if (!number(other)) return one;
        return new BigInteger(one).compareTo(new BigInteger(other)) >= 0 ? one : other;
    }

    private static boolean number(String value) {
        return value != null && value.matches("\\d{1,30}");
    }

    @Override
    public boolean syncTick(long mailboxId, Instant round) {
        InboxMailboxEntity mailbox = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.findById(mailboxId));
        if (mailbox == null || !InboxMailboxEntity.CONNECTED.equals(mailbox.status)) return false;
        Tick tick = new Tick();
        try {
            if (mailbox.historyId == null) {
                /* A new or reconnected mailbox starts over: what an earlier tick read of a page says nothing now. */
                progress.remove(mailboxId);
                JsonNode profile = mailboxCall(() -> client.get(mailbox, "/gmail/v1/users/me/profile", GmailClient.Caller.TICK));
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
                SyncBackoff.succeeded(row);
                row.updatedAt = Instant.now();
            });
            return true;
        } catch (GmailException failure) {
            recordFailure(mailboxId, failure, round);
            return false;
        }
    }

    /** A call about the whole mailbox (profile, history, list): a refusal there is a refusal of the grant. */
    private static JsonNode mailboxCall(Supplier<JsonNode> call) {
        try {
            return call.get();
        } catch (GmailException failure) {
            if (failure.code() != GmailException.Code.DENIED) throw failure;
            throw new GmailException(GmailException.Code.FORBIDDEN, false, failure.status(), failure.reason(), null);
        }
    }

    /**
     * Counts the failed tick on the mailbox, which then waits before its next one (SyncBackoff); the Dutch sentence
     * is kept from the third failure in a row. A lost grant asks for a new connection and stops the sync. The log
     * line says which limit it was: the code, the status, Google's reason word and the wait it asked for.
     */
    private void recordFailure(long mailboxId, GmailException failure, Instant round) {
        if (failure.needsReconnect()) client.forget(mailboxId);
        SyncBackoff.Outcome outcome = null;
        try {
            outcome = QuarkusTransaction.requiringNew().call(() -> {
                InboxMailboxEntity row = InboxMailboxEntity.findById(mailboxId);
                if (row == null) return null;
                if (failure.needsReconnect()) {
                    row.status = InboxMailboxEntity.NEEDS_RECONNECT;
                    row.statusDetail = failure.dutch();
                }
                return SyncBackoff.failed(row, failure.dutch(), failure.retryAfter(), round, Instant.now());
            });
        } finally {
            if (outcome == null) {
                LOG.warnf("Inbox: synchroniseren van mailbox %d mislukt (%s)", mailboxId, failure.describe());
            } else {
                LOG.warnf("Inbox: synchroniseren van mailbox %d mislukt (%s); %d keer op rij, de volgende poging na %s",
                        mailboxId, failure.describe(), outcome.failures(), outcome.retryAt());
            }
        }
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
        Progress kept = progress.computeIfAbsent(mailbox.id, id -> new Progress());
        while (true) {
            JsonNode page;
            try {
                String token = pageToken;
                page = mailboxCall(() -> client.get(mailbox, "/gmail/v1/users/me/history?startHistoryId="
                        + GmailClient.enc(start) + "&maxResults=500"
                        + (token == null ? "" : "&pageToken=" + GmailClient.enc(token)), GmailClient.Caller.TICK));
            } catch (GmailException failure) {
                if (failure.code() != GmailException.Code.NOT_FOUND) throw failure;
                /* The history is too old (a week or more without a sync): start over from today's position. The
                   restarted backfill also refreshes conversations we already have, so replies that came in during
                   the gap arrive. */
                JsonNode profile = mailboxCall(() -> client.get(mailbox, "/gmail/v1/users/me/profile", GmailClient.Caller.TICK));
                String historyId = profile.path("historyId").asText(null);
                long id = mailbox.id;
                QuarkusTransaction.requiringNew().run(() -> restartBackfill(id, historyId));
                progress.remove(id);
                return;
            }
            /* Per conversation the newest history record of this page that names it, in the order of first appearance. */
            Map<String, String> newest = new LinkedHashMap<>();
            Set<String> withNewMail = new HashSet<>();
            String lastRecord = null;
            for (JsonNode record : page.path("history")) {
                String recordId = record.path("id").asText("");
                if (!recordId.isEmpty()) lastRecord = recordId;
                for (String field : HISTORY_CHANGES) {
                    for (JsonNode change : record.path(field)) {
                        String threadId = change.path("message").path("threadId").asText(null);
                        if (threadId == null) continue;
                        if ("messagesAdded".equals(field)) withNewMail.add(threadId);
                        /* A record without a number makes the conversation count as changed, whatever else names it. */
                        newest.merge(threadId, recordId,
                                (earlier, other) -> number(earlier) && number(other) ? later(earlier, other) : "");
                    }
                }
            }
            /* Where the mailbox stood when this page was listed: a read made after it is complete at least up to there. */
            String listedAt = page.path("historyId").asText(null);
            for (Map.Entry<String, String> change : newest.entrySet()) {
                String threadId = change.getKey();
                /* Read earlier in this tick, or in the tick this one repeats, and nothing in it is newer: not again. */
                if (kept.covers(threadId, change.getValue(), withNewMail.contains(threadId))) continue;
                /* New mail comes with its body at once, so opening it is instant; label changes need headers only. */
                boolean full = withNewMail.contains(threadId) || !known(mailbox.id, threadId);
                if (refreshSafely(mailbox, threadId, ThreadStore.Origin.INCREMENTAL, full, tick)) {
                    kept.stored(threadId, later(listedAt, change.getValue()), full);
                }
                done++;
                pause();
            }
            String next = page.path("nextPageToken").asText(null);
            String advanceTo = next == null ? page.path("historyId").asText(lastRecord) : lastRecord;
            if (advanceTo != null) {
                long id = mailbox.id;
                QuarkusTransaction.requiringNew().run(() -> {
                    InboxMailboxEntity row = InboxMailboxEntity.findById(id);
                    if (row != null) row.historyId = advanceTo;
                });
                kept.forgetUpTo(advanceTo);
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
                + (mailbox.backfillPageToken == null ? "" : "&pageToken=" + GmailClient.enc(mailbox.backfillPageToken)),
                GmailClient.Caller.TICK));
        Progress kept = progress.computeIfAbsent(mailbox.id, id -> new Progress());
        kept.startPage(mailbox.backfillPageToken == null ? "" : mailbox.backfillPageToken);
        for (JsonNode thread : page.path("threads")) {
            String threadId = thread.path("id").asText(null);
            if (threadId == null) continue;
            /* Stored by the tick this one repeats. What changed in it since comes through the history, which was
               placed before the backfill began and is read first in every tick. */
            if (kept.inPage(threadId)) continue;
            if (refreshSafely(mailbox, threadId, ThreadStore.Origin.BACKFILL, false, tick)) kept.storedInPage(threadId);
            pause();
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
        kept.pageDone();
    }

    /** The breath between two conversation reads of a tick: no burst towards Google, and a screen's call gets in between. */
    private void pause() {
        long millis = config.gmailTickPauseMs();
        if (millis <= 0) return;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            /* The server is stopping: the next call sees the flag and ends the tick. */
            Thread.currentThread().interrupt();
        }
    }

    /**
     * One thread that cannot be read or stored (a damaged mail, a refused part) never stops the mailbox: it is logged
     * by ids and class only, the tick goes on, and it comes back when it changes again. Problems of the whole mailbox
     * (connection, quota, Google down) still stop the tick. True when the thread is stored as Gmail has it now.
     */
    private boolean refreshSafely(InboxMailboxEntity mailbox, String threadId, ThreadStore.Origin origin, boolean full, Tick tick) {
        try {
            refreshThread(mailbox, threadId, origin, full);
            return true;
        } catch (GmailException failure) {
            if (failure.stopsTick()) throw failure;
            tick.failedThreads++;
            LOG.warnf("Inbox: gesprek %s van mailbox %d overgeslagen (%s)", threadId, mailbox.id, failure.describe());
        } catch (RuntimeException failure) {
            tick.failedThreads++;
            LOG.warnf("Inbox: gesprek %s van mailbox %d overgeslagen (%s)", threadId, mailbox.id,
                    failure.getClass().getSimpleName());
        }
        return false;
    }

    private static boolean known(long mailboxId, String threadId) {
        return QuarkusTransaction.requiringNew().call(() ->
                InboxThreadEntity.count("mailboxId = ?1 and remoteId = ?2", mailboxId, threadId) > 0);
    }

    /** Reads one thread for a sync tick and stores it; a thread Gmail no longer has is removed here too. */
    private void refreshThread(InboxMailboxEntity mailbox, String threadId, ThreadStore.Origin origin, boolean full) {
        RemoteMail.Thread remote;
        try {
            remote = fetchThread(mailbox, threadId, full, GmailClient.Caller.TICK);
        } catch (GmailException failure) {
            if (failure.code() != GmailException.Code.NOT_FOUND) throw failure;
            /* Round 9 (be-legs): with every row it has here (one per correspondent when it was filed so). */
            QuarkusTransaction.requiringNew().run(() -> ThreadStore.deleteConversation(mailbox.id, threadId));
            return;
        }
        store.storeInNewTransaction(mailbox, remote, origin);
    }

    private RemoteMail.Thread fetchThread(InboxMailboxEntity mailbox, String threadId, boolean full, GmailClient.Caller caller) {
        JsonNode answer = client.get(mailbox, "/gmail/v1/users/me/threads/" + GmailClient.enc(threadId) + "?"
                + (full ? "format=full" : METADATA), caller);
        List<RemoteMail.Message> found = new ArrayList<>();
        for (JsonNode message : answer.path("messages")) {
            found.add(message(message, full));
            if (!full) continue;
            /* The answer lists where each file of the message is: whoever asks for its pictures in the next minute
               needs no read of the message any more. */
            GmailMessageCache.Parts parts = partsOf(message);
            String messageId = message.path("id").asText("");
            if (!parts.isEmpty() && !messageId.isEmpty()) messages.keep(mailbox.id, messageId, parts);
        }
        return new RemoteMail.Thread(threadId, found, true);
    }

    /** Someone opened a conversation whose bodies were never read: one read, with a person's short patience. */
    @Override
    public RemoteMail.Thread loadThread(InboxMailboxEntity mailbox, String threadRemoteId) {
        if (SalesMailArchive.local(threadRemoteId)) return null;
        return fetchThread(mailbox, threadRemoteId, true, GmailClient.Caller.PERSON);
    }

    /* --------------------------------------------------------------- parsing */

    private RemoteMail.Message message(JsonNode node, boolean full) {
        List<String> labels = new ArrayList<>();
        for (JsonNode label : node.path("labelIds")) labels.add(label.asText());
        JsonNode payload = node.path("payload");
        Map<String, String> headers = headers(payload);
        Instant sentAt = internalDate(node);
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

    /** When Gmail received the message (internalDate, epoch milliseconds), or null. */
    private static Instant internalDate(JsonNode message) {
        String internal = message.path("internalDate").asText(null);
        if (internal == null) return null;
        try {
            return Instant.ofEpochMilli(Long.parseLong(internal));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Map<String, String> headers(JsonNode part) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (JsonNode header : part.path("headers")) {
            String name = header.path("name").asText("").toLowerCase(Locale.ROOT);
            if (name.isEmpty()) continue;
            if (headers.containsKey(name)) {
                // Still a bulk sender, but duplicate fields cannot identify a unique action.
                if ("list-unsubscribe".equals(name)) headers.put(name, "ambiguous");
                continue;
            }
            /* Only the subject is decoded here. Address headers are parsed first and their names decoded after
               (an encoded name cannot add an address); Message-ID, References and In-Reply-To stay as received. */
            String value = header.path("value").asText("");
            headers.put(name, "subject".equals(name) ? MailAddresses.decode(value) : value);
        }
        return headers;
    }

    /**
     * Walks the MIME tree: the plain text and the HTML, every named or inline part as attachment. The parts of an
     * alternative say the same and the rest of a related belongs to its first, so there the first text of each kind
     * counts. In any other multipart the parts follow each other: an iPhone and Apple Mail send one text part before a
     * photo or PDF and another below it, and all of them are the mail.
     */
    private static final class BodyWalk {
        String text;
        String html;
        /** The words stand in several parts, or the mail is itself a file: mail stored before this walk knew that misses some. */
        boolean pieces;
        final List<RemoteMail.Part> parts = new ArrayList<>();
        /** Only the files are wanted (a cached file list, a search): the text parts are not decoded. */
        private final boolean filesOnly;

        BodyWalk() {
            this(false);
        }

        BodyWalk(boolean filesOnly) {
            this.filesOnly = filesOnly;
        }

        void visit(JsonNode part, boolean top) {
            Words words = read(part, top);
            text = words.text();
            html = words.html();
        }

        private Words read(JsonNode part, boolean top) {
            String mime = part.path("mimeType").asText("").toLowerCase(Locale.ROOT);
            if (mime.startsWith("multipart/")) {
                boolean choice = "multipart/alternative".equals(mime) || "multipart/related".equals(mime);
                Words all = Words.NONE;
                int filesBefore = parts.size();
                for (JsonNode child : part.path("parts")) {
                    int files = parts.size();
                    Words next = read(child, false);
                    if (next.isNone()) continue;
                    /* One plain and one HTML part straight after each other are two versions as well, whatever the level is called. */
                    boolean versions = files == filesBefore && all.versionOf(next);
                    if (!choice && !versions && !all.isNone()) pieces = true;
                    all = choice || versions ? all.or(next) : all.then(next);
                    filesBefore = parts.size();
                }
                return all;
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
            /* A scanner sends a mail that is the PDF itself: a file without words around it. */
            if (attachment && (!top || !mime.startsWith("text/"))) {
                if (top) pieces = true;
                parts.add(new RemoteMail.Part(part.path("partId").asText(""), fileName.isBlank() ? null : fileName, mime,
                        part.path("body").path("size").asLong(0), contentId,
                        contentId != null && !disposition.startsWith("attachment")));
                return Words.NONE;
            }
            if (filesOnly) return Words.NONE;
            String data = part.path("body").path("data").asText(null);
            if (data == null) return Words.NONE;
            if ("text/plain".equals(mime)) return new Words(decode(data, headers.get("content-type"), false), null);
            if ("text/html".equals(mime)) return new Words(null, decode(data, headers.get("content-type"), true));
            return Words.NONE;
        }
    }

    /** What a part of a mail says: its plain text and its HTML, null for the one it does not have. */
    private record Words(String text, String html) {
        static final Words NONE = new Words(null, null);

        boolean isNone() {
            return text == null && html == null;
        }

        /** One of the two is only plain and the other only HTML. */
        boolean versionOf(Words other) {
            return (text == null) != (html == null) && (other.text == null) != (other.html == null) && (text == null) != (other.text == null);
        }

        /** The other says the same: each kind from the first that has it. */
        Words or(Words other) {
            return new Words(text != null ? text : other.text, html != null ? html : other.html);
        }

        /** The other stands below this one: a kind that one of them has is made for both, or its words would be missing there. */
        Words then(Words other) {
            if (isNone()) return other;
            if (other.isNone()) return this;
            return new Words(text == null && other.text == null ? null : below(plain(), other.plain()),
                    html == null && other.html == null ? null : rich() + other.rich());
        }

        private String plain() {
            if (text != null) return text;
            String words = MailHtml.plainTextOf(html);
            return words == null ? "" : words;
        }

        private String rich() {
            return html != null ? html : MailHtml.paragraphs(text);
        }

        private static String below(String first, String second) {
            if (first.isBlank()) return second;
            return second.isBlank() ? first : first.stripTrailing() + "\n\n" + second.strip();
        }
    }

    /**
     * A text part's words (version 4, 2026-12-10): MailCharset reads bytes that are UTF-8 as UTF-8 also where the part
     * declares an old single-byte charset (Outlook with a Gmail account, Turkish Windows), and repairs text that was
     * double-encoded before it was sent. html: the part is text/html.
     */
    static String decode(String base64url, String contentType, boolean html) {
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(base64url.strip());
        } catch (IllegalArgumentException damaged) {
            return null;
        }
        return MailCharset.decode(bytes, contentType, html);
    }

    /* ------------------------------------------------------- other operations */

    /**
     * The bytes of one file of a message. Gmail's attachment ids are not stored (it hands out new ones with every
     * read), so the message's part list is read first: once a minute per message, shared by everyone who asks for one
     * of its files meanwhile (GmailMessageCache). All the pictures of a mail so cost one read of the message together.
     */
    @Override
    public byte[] attachment(InboxMailboxEntity mailbox, String messageRemoteId, InboxAttachmentEntity attachment) {
        if (SalesMailArchive.local(messageRemoteId)) return SalesMailArchive.file(mailbox.id, messageRemoteId, attachment.id);
        return partBytes(mailbox, messageRemoteId, attachment.partId, null, GmailClient.Caller.PERSON);
    }

    /**
     * Mail invoices (2026-12-17): a stored file read by a background pass (MailInvoiceFactsPass), with the sync's
     * patience instead of a person's; the same minute's memory of the part list.
     */
    public byte[] attachmentInBackground(InboxMailboxEntity mailbox, String messageRemoteId, InboxAttachmentEntity attachment) {
        if (SalesMailArchive.local(messageRemoteId)) return SalesMailArchive.file(mailbox.id, messageRemoteId, attachment.id);
        return partBytes(mailbox, messageRemoteId, attachment.partId, null, GmailClient.Caller.TICK);
    }

    /**
     * Mail invoices (2026-12-10): one file of a message that is not stored here, by Gmail's part id, when the message
     * lists it (now, or in a read of up to a minute ago) as a file that `allowed` accepts; NOT_FOUND otherwise. A file
     * that searchAttachments just listed costs one call: the read of the search is still in the minute's memory.
     */
    public FoundFile foundFile(InboxMailboxEntity mailbox, String messageRemoteId, String partId,
                               Predicate<RemoteMail.Part> allowed) {
        RemoteMail.Part[] file = new RemoteMail.Part[1];
        byte[] bytes = partBytes(mailbox, messageRemoteId, partId, parts -> {
            file[0] = parts.file(partId);
            if (file[0] == null || !allowed.test(file[0])) throw new GmailException(GmailException.Code.NOT_FOUND);
        }, GmailClient.Caller.PERSON);
        return new FoundFile(file[0], bytes);
    }

    /** A file a search found: how the message lists it, and its bytes. */
    public record FoundFile(RemoteMail.Part part, byte[] bytes) {}

    /** check: looks at the message's file list before any byte is read, and throws to refuse; null for none. */
    private byte[] partBytes(InboxMailboxEntity mailbox, String messageRemoteId, String partId,
                             Consumer<GmailMessageCache.Parts> check, GmailClient.Caller caller) {
        /* The message as this very call read it, when it did: null while the minute's memory answered. */
        JsonNode[] readNow = new JsonNode[1];
        Supplier<GmailMessageCache.Parts> read = () -> {
            readNow[0] = fullMessage(mailbox, messageRemoteId, caller);
            return partsOf(readNow[0]);
        };
        GmailMessageCache.Parts parts = messages.get(mailbox.id, messageRemoteId, read);
        if (check != null) check.accept(parts);
        GmailMessageCache.Part part = parts.part(partId);
        if (part == null) return unkept(mailbox, messageRemoteId, partId, readNow[0], caller);
        if (part.data() != null) return decoded(part.data());
        try {
            return decoded(attachmentData(mailbox, messageRemoteId, part.attachmentId(), caller));
        } catch (GmailException failure) {
            /* An id from a read of up to a minute ago that Gmail no longer honours: read the message again, once.
               A limit, Google being down or a lost grant are not about the id, and neither is an id just handed out. */
            if (readNow[0] != null || failure.stopsTick()) throw failure;
            GmailMessageCache.Parts fresh = messages.again(mailbox.id, messageRemoteId, parts, read);
            if (check != null) check.accept(fresh);
            GmailMessageCache.Part again = fresh.part(partId);
            if (again == null) return unkept(mailbox, messageRemoteId, partId, readNow[0], caller);
            return decoded(again.data() != null ? again.data() : attachmentData(mailbox, messageRemoteId, again.attachmentId(), caller));
        }
    }

    /**
     * One mail a search found: Gmail's id, when it came, From and subject as the mail has them, its Message-ID, its
     * files; text: its plain text (or its HTML as text), only from foundMail, else null.
     */
    public record FoundMail(String messageId, Instant sentAt, String from, String subject, String rfcMessageId,
                            List<RemoteMail.Part> files, String snippet, boolean newsletter, String text) {}

    /**
     * Mail invoices (2026-12-10): the mails of this mailbox that match a Gmail search (users.messages.list, at most max,
     * in Gmail's order), each read whole with a person's patience for its headers and its file list (BodyWalk's rules,
     * no text decoded). What each read lists is kept for a minute (GmailMessageCache), so fetching a found file right
     * after costs one call. A mail that is gone, or that Google refuses on its own, between the list and its read is
     * left out; any other failure (the grant, a limit, Google down) ends the search of this mailbox (GmailException).
     */
    public List<FoundMail> searchAttachments(InboxMailboxEntity mailbox, String query, int max) {
        JsonNode list = client.get(mailbox, "/gmail/v1/users/me/messages?q=" + GmailClient.enc(query) + "&maxResults="
                + Math.max(1, Math.min(max, 50)), GmailClient.Caller.PERSON);
        List<FoundMail> found = new ArrayList<>();
        for (JsonNode listed : list.path("messages")) {
            String messageId = listed.path("id").asText("");
            if (messageId.isEmpty()) continue;
            JsonNode message;
            try {
                message = fullMessage(mailbox, messageId, GmailClient.Caller.PERSON);
            } catch (GmailException failure) {
                if (failure.code() == GmailException.Code.NOT_FOUND || failure.code() == GmailException.Code.DENIED) continue;
                throw failure;
            }
            GmailMessageCache.Parts parts = partsOf(message);
            if (!parts.isEmpty()) messages.keep(mailbox.id, messageId, parts);
            Map<String, String> headers = headers(message.path("payload"));
            found.add(new FoundMail(messageId, internalDate(message), headers.get("from"), headers.get("subject"),
                    headers.get("message-id"), parts.files(), message.path("snippet").asText(""),
                    headers.get("list-unsubscribe") != null, null));
        }
        return found;
    }

    /**
     * Mail invoices (2026-12-17): the ids of the mails that match a Gmail search (users.messages.list, at most max, in
     * Gmail's order), nothing read yet; a person's patience.
     */
    public List<String> listIds(InboxMailboxEntity mailbox, String query, int max) {
        JsonNode list = client.get(mailbox, "/gmail/v1/users/me/messages?q=" + GmailClient.enc(query) + "&maxResults="
                + Math.max(1, Math.min(max, 50)), GmailClient.Caller.PERSON);
        List<String> ids = new ArrayList<>();
        for (JsonNode listed : list.path("messages")) {
            String messageId = listed.path("id").asText("");
            if (!messageId.isEmpty()) ids.add(messageId);
        }
        return ids;
    }

    /**
     * Mail invoices (2026-12-17): one mail read whole for its headers, its snippet, its text (a receipt without a file
     * is found by its total, review fix 5) and its file list, kept for a minute so a file fetched right after costs
     * one call; null when it is gone or refused on its own.
     */
    public FoundMail foundMail(InboxMailboxEntity mailbox, String messageId) {
        JsonNode message;
        try {
            message = fullMessage(mailbox, messageId, GmailClient.Caller.PERSON);
        } catch (GmailException failure) {
            if (failure.code() == GmailException.Code.NOT_FOUND || failure.code() == GmailException.Code.DENIED) return null;
            throw failure;
        }
        GmailMessageCache.Parts parts = partsOf(message);
        if (!parts.isEmpty()) messages.keep(mailbox.id, messageId, parts);
        Map<String, String> headers = headers(message.path("payload"));
        BodyWalk walk = new BodyWalk();
        walk.visit(message.path("payload"), true);
        String text = walk.text != null && !walk.text.isBlank() ? walk.text
                : walk.html == null ? null : MailHtml.plainTextOf(walk.html);
        return new FoundMail(messageId, internalDate(message), headers.get("from"), headers.get("subject"),
                headers.get("message-id"), parts.files(), message.path("snippet").asText(""),
                headers.get("list-unsubscribe") != null, text);
    }

    /** A stored mail read once more (MailPiecesPass): what it says when its words stand in several parts, else null. */
    public RemoteMail.Body pieces(InboxMailboxEntity mailbox, String messageRemoteId) {
        BodyWalk walk = new BodyWalk();
        walk.visit(fullMessage(mailbox, messageRemoteId, GmailClient.Caller.TICK).path("payload"), true);
        return walk.pieces ? new RemoteMail.Body(walk.text, walk.html, walk.parts) : null;
    }

    private JsonNode fullMessage(InboxMailboxEntity mailbox, String messageRemoteId, GmailClient.Caller caller) {
        return client.get(mailbox, "/gmail/v1/users/me/messages/" + GmailClient.enc(messageRemoteId) + "?format=full", caller);
    }

    private String attachmentData(InboxMailboxEntity mailbox, String messageRemoteId, String attachmentId, GmailClient.Caller caller) {
        return client.get(mailbox, "/gmail/v1/users/me/messages/" + GmailClient.enc(messageRemoteId)
                + "/attachments/" + GmailClient.enc(attachmentId), caller).path("data").asText(null);
    }

    /**
     * A part the minute's memory does not hold (larger than it keeps, or no file as Gmail's answer shows it): the
     * message itself answers for this one part, as before. message: what this call read already, else null.
     */
    private byte[] unkept(InboxMailboxEntity mailbox, String messageRemoteId, String partId, JsonNode message,
                          GmailClient.Caller caller) {
        JsonNode part = findPart((message == null ? fullMessage(mailbox, messageRemoteId, caller) : message).path("payload"), partId);
        if (part == null) throw new GmailException(GmailException.Code.NOT_FOUND);
        String data = part.path("body").path("data").asText(null);
        if (data == null) {
            String attachmentId = part.path("body").path("attachmentId").asText(null);
            if (attachmentId == null) throw new GmailException(GmailException.Code.NOT_FOUND);
            data = attachmentData(mailbox, messageRemoteId, attachmentId, caller);
        }
        return decoded(data);
    }

    private static byte[] decoded(String data) {
        if (data == null) throw new GmailException(GmailException.Code.NOT_FOUND);
        try {
            return Base64.getUrlDecoder().decode(data.strip());
        } catch (IllegalArgumentException damaged) {
            throw new GmailException(GmailException.Code.FAILED);
        }
    }

    /** Where each file of a message is: its bytes when the answer carries them and they are small, else its attachment id. */
    private static GmailMessageCache.Parts partsOf(JsonNode message) {
        Map<String, GmailMessageCache.Part> parts = new HashMap<>();
        collectParts(message.path("payload"), parts);
        return new GmailMessageCache.Parts(parts, filesOf(message));
    }

    /** The message's files by BodyWalk's rules (named, attachment or inline non-text parts), without decoding any text. */
    private static List<RemoteMail.Part> filesOf(JsonNode message) {
        BodyWalk walk = new BodyWalk(true);
        walk.visit(message.path("payload"), true);
        return walk.parts;
    }

    private static void collectParts(JsonNode part, Map<String, GmailMessageCache.Part> into) {
        for (JsonNode child : part.path("parts")) collectParts(child, into);
        String partId = part.path("partId").asText(null);
        if (partId == null) return;
        String data = part.path("body").path("data").asText(null);
        String attachmentId = part.path("body").path("attachmentId").asText(null);
        if (data != null) {
            /* The text of the mail itself is not a file and is never kept here. */
            boolean file = !part.path("filename").asText("").isBlank()
                    || !part.path("mimeType").asText("").toLowerCase(Locale.ROOT).startsWith("text/");
            if (file && data.length() <= GmailMessageCache.LARGEST_KEPT_DATA) {
                into.put(partId, new GmailMessageCache.Part(data, null));
            }
        } else if (attachmentId != null) {
            into.put(partId, new GmailMessageCache.Part(null, attachmentId));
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

    /** One try, ever: a send that Google refused, or that got no answer, is never sent again by itself (postOnce). */
    @Override
    public RemoteMail.Sent send(InboxMailboxEntity mailbox, RemoteMail.Outgoing mail) {
        byte[] raw = MimeComposer.build(mail);
        JsonNode answer;
        if (raw.length < RAW_LIMIT) {
            Map<String, Object> body = new HashMap<>();
            body.put("raw", Base64.getUrlEncoder().withoutPadding().encodeToString(raw));
            if (mail.threadRemoteId() != null) body.put("threadId", mail.threadRemoteId());
            answer = client.postOnce(mailbox, "/gmail/v1/users/me/messages/send", body);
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
            answer = client.postOnce(mailbox, "/upload/gmail/v1/users/me/messages/send?uploadType=multipart",
                    "multipart/related; boundary=" + boundary, out.toByteArray());
        }
        String messageId = answer.path("id").asText(null);
        String threadId = answer.path("threadId").asText(null);
        /* Google said yes without saying which mail: it may well have left. */
        if (messageId == null || threadId == null) throw new GmailException(GmailException.Code.FAILED, true);
        RemoteMail.Thread thread;
        try {
            thread = fetchThread(mailbox, threadId, true, GmailClient.Caller.PERSON);
        } catch (GmailException afterSend) {
            /* The mail left; the thread arrives with the next sync. */
            thread = null;
        }
        return new RemoteMail.Sent(thread, messageId);
    }

    /** The same labels twice change nothing, so this call may be tried again when Google asks to wait. */
    @Override
    public void modifyLabels(InboxMailboxEntity mailbox, String threadRemoteId, List<String> add, List<String> remove) {
        if (SalesMailArchive.local(threadRemoteId)) return;
        Map<String, Object> body = new HashMap<>();
        body.put("addLabelIds", add);
        body.put("removeLabelIds", remove);
        client.postRepeatable(mailbox, "/gmail/v1/users/me/threads/" + GmailClient.enc(threadRemoteId) + "/modify", body,
                GmailClient.Caller.PERSON);
    }

    /** users.messages.batchModify, a thousand mails a call (Gmail's limit); like the labels of a thread, safe to repeat. */
    @Override
    public void modifyMessageLabels(InboxMailboxEntity mailbox, List<String> messageRemoteIds, List<String> add, List<String> remove) {
        // A bulk operation can include both Gmail messages and local ERP copies.
        messageRemoteIds = messageRemoteIds.stream().filter(id -> !SalesMailArchive.local(id)).toList();
        for (int start = 0; start < messageRemoteIds.size(); start += BATCH_MODIFY) {
            Map<String, Object> body = new HashMap<>();
            body.put("ids", messageRemoteIds.subList(start, Math.min(messageRemoteIds.size(), start + BATCH_MODIFY)));
            body.put("addLabelIds", add);
            body.put("removeLabelIds", remove);
            client.postRepeatable(mailbox, "/gmail/v1/users/me/messages/batchModify", body, GmailClient.Caller.PERSON);
        }
    }

    /**
     * Gmail's "send mail as" list of this mailbox, as it is now. A failure here is only ever the caller's to log: this
     * read never passes mailboxCall or recordFailure, so a refusal of it cannot ask for a new connection.
     */
    @Override
    public RemoteMail.SendAs sendAs(InboxMailboxEntity mailbox) {
        return GmailSendAs.of(client.get(mailbox, "/gmail/v1/users/me/settings/sendAs", GmailClient.Caller.PERSON)).list();
    }

    @Override
    public void disconnect(InboxMailboxEntity mailbox) {
        client.revoke(mailbox.refreshTokenEnc);
        client.forget(mailbox.id);
        progress.remove(mailbox.id);
        messages.forget(mailbox.id);
    }
}
