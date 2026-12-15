package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * 2026-12-15, categories: sorts each incoming mail once as it is stored (MailSort), and sets its conversation's topics
 * and newest ask. Hears every row of the conversation, also after a refile and when a body came in later; a row whose
 * sort_v is older than MailSort.VERSION, or that was sorted on headers only and now has its body, is sorted again.
 * Outgoing rows are skipped: our own mail never counts. Only reads and setters on managed rows (StoreListener).
 * The conversation's updated_at is not moved here; the store moves it anyway for a new mail.
 */
@ApplicationScoped
public class MailSortListener implements StoreListener {
    /** Sales order numbers, read again after this long (a quote sent a minute ago is ours too). */
    private static final Duration NUMBERS_FOR = Duration.ofSeconds(30);

    private final EntityManager em;
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "enrosed.inbox.sort.enabled", defaultValue = "true") boolean enabled;
    private volatile Set<String> numbers;
    private volatile Instant numbersAt;

    public MailSortListener(EntityManager em) {
        this.em = em;
    }

    @Override
    public void stored(InboxMailboxEntity mailbox, InboxThreadEntity thread, List<InboxMessageEntity> all,
                       List<InboxMessageEntity> added, ThreadStore.Origin origin) {
        if (!enabled || thread == null || all == null) return;
        boolean changed = false;
        for (InboxMessageEntity row : all) {
            if (!InboxMessageEntity.IN.equals(row.direction) || !waits(row)) continue;
            Columns columns = columns(row.mailboxId, row.remoteId, row.rfcMessageId, row.fromName, row.fromEmail, row.subject,
                    ChatClean.readable(row), row.id == null ? List.of() : ChatClean.fileNames(row.id), row.hasAttachments,
                    row.automated || !InboxThreadEntity.CONVERSATION.equals(thread.kind), row.bodyFetchedAt != null);
            columns.onto(row);
            changed = true;
        }
        if (changed || thread.topics == null) onto(thread, all);
    }

    /** Whether a stored row is to be sorted (again). */
    static boolean waits(InboxMessageEntity row) {
        return row.sortV == null || row.sortV < MailSort.VERSION
                || (!Boolean.TRUE.equals(row.sortBody) && row.bodyFetchedAt != null);
    }

    /** The conversation's columns from its rows: topics of the incoming ones, the newest ask. */
    static void onto(InboxThreadEntity thread, List<InboxMessageEntity> rows) {
        Set<String> topics = new LinkedHashSet<>();
        Instant askAt = null;
        Long askId = null;
        for (InboxMessageEntity row : rows) {
            if (!InboxMessageEntity.IN.equals(row.direction) || row.sortV == null) continue;
            if (row.topics != null) for (String word : row.topics.strip().split(" ")) if (!word.isEmpty()) topics.add(word);
            if (row.ask != null && row.ask > 0 && row.sentAt != null && (askAt == null || row.sentAt.isAfter(askAt))) {
                askAt = row.sentAt;
                askId = row.id;
            }
        }
        String words = topics.isEmpty() ? "" : " " + String.join(" ", topics) + " ";
        if (!words.equals(thread.topics)) thread.topics = words;
        if (!Objects.equals(askAt, thread.askAt)) thread.askAt = askAt;
        if (!Objects.equals(askId, thread.askMessageId)) thread.askMessageId = askId;
    }

    /** What one sort writes on a mail. */
    record Columns(int sortV, boolean sortBody, String topics, int ask, int bill, String billKey, String billRef,
                   String billAmount, boolean reminder) {
        static Columns nothing(boolean body) {
            return new Columns(MailSort.VERSION, body, "", 0, 0, null, null, null, false);
        }

        void onto(InboxMessageEntity row) {
            row.sortV = sortV;
            row.sortBody = sortBody;
            row.topics = topics;
            row.ask = ask;
            row.bill = bill;
            row.billKey = billKey;
            row.billRef = billRef;
            row.billAmount = billAmount;
            row.billReminder = reminder;
        }
    }

    /** Sorts one incoming mail (the listener and MailSortPass alike). */
    Columns columns(long mailboxId, String remoteId, String rfcMessageId, String fromName, String fromEmail, String subject,
                    String text, List<String> files, boolean hasFiles, boolean automated, boolean body) {
        MailSort.Sorted sorted = MailSort.sort(new MailSort.Mail(fromName, fromEmail, subject, text, files, hasFiles,
                automated, ours(subject)));
        String key = sorted.bill() == 0 ? null : key(fromEmail, fromName, sorted.reference(), rfcMessageId, mailboxId, remoteId);
        return new Columns(MailSort.VERSION, body, sorted.words(), sorted.ask(), sorted.bill(), key,
                cut(sorted.reference(), 40), cut(sorted.amount(), 32), sorted.reminder());
    }

    /** A no-reply address: an invoicing platform sends for many companies from one, so the name tells them apart. */
    private static final java.util.regex.Pattern NO_REPLY = java.util.regex.Pattern.compile(
            "^(?:no[-_.]?reply|do[-_.]?not[-_.]?reply|noreply[-_.].*|mailer|notifications?)@");

    /**
     * What makes mails one bill: "<sender domain>#<blind number>" (the whole address for a public mail domain; plus
     * "/<blind sender name>" for a no-reply address); without a number "i#" + 32 hex of the SHA-256 of the Message-ID,
     * else "m#<mailbox>/<remote id>".
     */
    static String key(String fromEmail, String fromName, String reference, String rfcMessageId, long mailboxId, String remoteId) {
        String email = fromEmail == null ? "" : fromEmail.strip().toLowerCase(Locale.ROOT);
        String domain = InboxDirectory.domainOf(email);
        String blind = MailSort.blind(reference);
        if (!blind.isEmpty()) {
            String who = domain == null || InboxDirectory.isPublicDomain(domain) ? email : domain;
            if (NO_REPLY.matcher(email).find()) who = cut(who, 80) + "/" + cut(MailSort.blind(fromName), 39);
            return cut(who, 120) + "#" + cut(blind, 38);
        }
        if (rfcMessageId != null && !rfcMessageId.isBlank()) {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(rfcMessageId.strip().getBytes(StandardCharsets.UTF_8));
                return "i#" + HexFormat.of().formatHex(digest, 0, 16);
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        return cut("m#" + mailboxId + "/" + remoteId, 160);
    }

    /** The subject names one of our own sales documents (a number of InboxMoments.NUMBER that exists here). */
    boolean ours(String subject) {
        if (subject == null || subject.isBlank()) return false;
        Matcher matcher = InboxMoments.NUMBER.matcher(subject);
        Set<String> known = null;
        while (matcher.find()) {
            if (known == null) known = numbers();
            if (known.contains(matcher.group())) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private Set<String> numbers() {
        Set<String> kept = numbers;
        Instant at = numbersAt;
        if (kept != null && at != null && at.plus(NUMBERS_FOR).isAfter(Instant.now())) return kept;
        Set<String> read = new HashSet<>();
        for (Object number : em.createNativeQuery("select number from sales_order where number is not null").getResultList()) {
            read.add(String.valueOf(number));
        }
        numbers = read;
        numbersAt = Instant.now();
        return read;
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
