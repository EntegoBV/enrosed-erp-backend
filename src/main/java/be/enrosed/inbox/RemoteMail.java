package be.enrosed.inbox;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** What a provider hands to the thread store: provider-neutral, never stored as such. */
public final class RemoteMail {
    private RemoteMail() {}

    /**
     * One conversation as the provider sees it. complete = every message of the thread is listed, so a local message
     * that is missing was deleted; false for an answer that only adds messages (the example mailbox).
     */
    public record Thread(String remoteId, List<Message> messages, boolean complete) {}

    /** headers: lower-case name to the first value, already decoded. body: null when only metadata was read. */
    public record Message(String remoteId, List<String> labels, String snippet, Instant sentAt,
                          Map<String, String> headers, Body body, boolean likelyAttachments) {
        public String header(String name) {
            return headers == null ? null : headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    /** html is the raw mail HTML; the store sanitises it. */
    public record Body(String text, String html, List<Part> attachments) {}

    public record Part(String partId, String fileName, String mimeType, long sizeBytes, String contentId, boolean inline) {}

    /** The address and the thread a send produced. */
    public record Sent(Thread thread, String messageRemoteId) {}

    /**
     * A mail to send, provider-neutral. The Gmail provider turns it into MIME; the example mailbox stores it. bcc: the
     * office copy of an ERP customer mail (MailboxRoute); empty for mail written in the mail app.
     */
    public record Outgoing(String fromName, String fromEmail, List<Address> to, List<Address> cc, List<Address> bcc,
                           String subject, String text, String html, List<File> files, String inReplyTo,
                           String references, String threadRemoteId) {
        public Outgoing {
            bcc = bcc == null ? List.of() : List.copyOf(bcc);
        }

        /** Mail written in the mail app: no blind copy. */
        public Outgoing(String fromName, String fromEmail, List<Address> to, List<Address> cc, String subject,
                        String text, String html, List<File> files, String inReplyTo, String references,
                        String threadRemoteId) {
            this(fromName, fromEmail, to, cc, List.of(), subject, text, html, files, inReplyTo, references, threadRemoteId);
        }
    }

    public record Address(String name, String email) {}

    public record File(String fileName, String mimeType, byte[] bytes) {}
}
