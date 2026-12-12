package be.enrosed.inbox.gmail;

import be.enrosed.inbox.RemoteMail;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Where the files of a message are, remembered for a minute (round 7). Attachment ids are not stored: Gmail hands
 * out new ones with every read of a message. So each picture used to cost a read of the whole message (format=full)
 * and then the read of its own bytes, and a screen asks for all pictures of a mail at once: a conversation with
 * signature logos became dozens of calls at the same moment. Now the first asker reads the message; whoever asks
 * meanwhile waits for that one read, and everyone in the next minute uses it. A conversation that was just read whole
 * (someone opened it, or new mail came in) brings the list of each of its messages along, so then nobody reads at all.
 *
 * Only ids and small inline parts are kept, never a mail's text; since the mail invoices (2026-12-10) also each file's
 * name, type and size as the read listed them, so a file a search found can be checked and fetched with one call. In
 * memory, for this server alone.
 */
final class GmailMessageCache {
    private static final long KEEP_NANOS = TimeUnit.SECONDS.toNanos(60);
    /** A read that failed is shared for a moment as well: thirty pictures do not each wait out the same refusal. */
    private static final long KEEP_FAILURE_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final int MOST = 100;
    /** Inline bytes (base64url characters) up to this size are kept; a larger part is read from the mailbox each time. */
    static final int LARGEST_KEPT_DATA = 64 * 1024;

    /** One part's bytes: in the answer itself (base64url), or behind an attachment id. */
    record Part(String data, String attachmentId) {}

    /**
     * The parts of one message by Gmail's part id, as one format=full answer listed them; files: the message's files as
     * the provider's walk of the MIME tree lists them (name, type, size; no bytes).
     */
    static final class Parts {
        private final Map<String, Part> byPartId;
        private final List<RemoteMail.Part> files;

        Parts(Map<String, Part> byPartId, List<RemoteMail.Part> files) {
            this.byPartId = Map.copyOf(byPartId);
            this.files = List.copyOf(files);
        }

        /** Null for a part that was not kept (not a file, or too large): the caller reads the message itself. */
        Part part(String partId) {
            return partId == null ? null : byPartId.get(partId);
        }

        List<RemoteMail.Part> files() {
            return files;
        }

        /** The file with this part id as the read listed it, or null. */
        RemoteMail.Part file(String partId) {
            if (partId == null) return null;
            for (RemoteMail.Part file : files) {
                if (partId.equals(file.partId())) return file;
            }
            return null;
        }

        boolean isEmpty() {
            return byPartId.isEmpty();
        }
    }

    private static final class Kept {
        Parts parts;
        GmailException failure;
        /** System.nanoTime() of the last read, whatever its outcome. */
        volatile long at = System.nanoTime();
    }

    private final Map<String, Kept> entries = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Kept> eldest) {
            return size() > MOST;
        }
    };

    /** The parts of a message: from a read of the last minute, else read now. Whoever asks during that read waits for it. */
    Parts get(long mailboxId, String messageId, Supplier<Parts> read) {
        Kept entry = entry(mailboxId, messageId);
        synchronized (entry) {
            long age = System.nanoTime() - entry.at;
            if (entry.parts != null && age < KEEP_NANOS) return entry.parts;
            if (entry.failure != null && age < KEEP_FAILURE_NANOS) throw entry.failure;
            return read(entry, read);
        }
    }

    /** The ids in `used` stopped working: read the message again, unless someone else did so in the meantime. */
    Parts again(long mailboxId, String messageId, Parts used, Supplier<Parts> read) {
        Kept entry = entry(mailboxId, messageId);
        synchronized (entry) {
            long age = System.nanoTime() - entry.at;
            if (entry.parts != null && entry.parts != used && age < KEEP_NANOS) return entry.parts;
            if (entry.failure != null && age < KEEP_FAILURE_NANOS) throw entry.failure;
            return read(entry, read);
        }
    }

    /**
     * A read made for another reason (a whole conversation) listed this message's parts: they are the newest there
     * are. Never waits: whoever is reading the same message at this moment finishes on their own.
     */
    void keep(long mailboxId, String messageId, Parts parts) {
        Kept fresh = new Kept();
        fresh.parts = parts;
        synchronized (entries) {
            entries.put(mailboxId + "/" + messageId, fresh);
        }
    }

    void forget(long mailboxId) {
        String prefix = mailboxId + "/";
        synchronized (entries) {
            entries.keySet().removeIf(key -> key.startsWith(prefix));
        }
    }

    /** Runs with the entry's lock held: one read per message at a time. */
    private static Parts read(Kept entry, Supplier<Parts> read) {
        /* Whatever was kept is too old or no longer true: it must not come back when this read fails. */
        entry.parts = null;
        entry.failure = null;
        try {
            entry.parts = read.get();
            return entry.parts;
        } catch (GmailException failure) {
            entry.failure = failure;
            throw failure;
        } finally {
            entry.at = System.nanoTime();
        }
    }

    private Kept entry(long mailboxId, String messageId) {
        String key = mailboxId + "/" + messageId;
        synchronized (entries) {
            long now = System.nanoTime();
            for (Iterator<Kept> all = entries.values().iterator(); all.hasNext();) {
                if (now - all.next().at > KEEP_NANOS) all.remove();
            }
            return entries.computeIfAbsent(key, ignored -> new Kept());
        }
    }
}
