package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.inbox.gmail.GmailProvider;
import be.enrosed.media.MediaUploadPolicy;
import be.enrosed.shared.BusinessRuleException;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/**
 * Factuur zoeken in je mail (2026-12-10): for an open outgoing bank line, or a cost without a document, the connected
 * Gmail mailboxes the caller can see (TEAM and his own) are searched for mails with a PDF or a photo from that merchant
 * around that day. A Gmail search and a ranking by rules, no AI: nothing is stored here and nothing goes to Claude (the
 * browser sends one found file to the invoice reading, on his act). Every read checks the mailbox's visibility first.
 * The log holds counts, times, mailbox ids and Google's status words only: never the words searched for, addresses,
 * subjects, file names or anything else of a mail.
 */
@ApplicationScoped
public class MailInvoiceSearch {
    private static final Logger LOG = Logger.getLogger(MailInvoiceSearch.class);
    static final int MAX_WORDS = 4;
    static final int MAX_WORD_CHARS = 40;
    static final int DEFAULT_BEFORE = 60;
    static final int MAX_BEFORE = 120;
    static final int DEFAULT_AFTER = 15;
    static final int MAX_AFTER = 60;
    /** Mails listed per mailbox (users.messages.list maxResults); each costs one read of the mail. */
    static final int PER_MAILBOX = 10;
    static final int MAX_HITS = 8;
    static final int MAX_FILES_PER_HIT = 10;
    /** Outlook's and Apple Mail's pictures of a signature or a logo: image001.png, Outlook-abc.png, Image.png. */
    private static final Pattern SIGNATURE_IMAGE = Pattern.compile("(?i)(image\\d{3,4}|outlook-[\\w-]+|image|logo[\\w-]*)\\.(png|jpe?g|gif|bmp|webp)");
    /** Logos and signature pictures are smaller than this; a photo of a receipt is not. */
    static final long MIN_IMAGE_BYTES = 15L * 1024;
    /** What the invoice reading takes. */
    static final long MAX_FILE_BYTES = 20L * 1024 * 1024;
    private static final DateTimeFormatter GMAIL_DAY = DateTimeFormatter.ofPattern("yyyy/MM/dd");
    private static final Set<String> PICTURES = Set.of("image/jpeg", "image/png", "image/webp", "image/gif", "image/heic",
            "image/heif");
    /** The types a download is served as when its first bytes show them; anything else goes by the mail's word. */
    private static final Set<String> SNIFFED = Set.of("application/pdf", "image/jpeg", "image/png", "image/gif", "image/webp");
    private static final Map<String, String> BY_EXTENSION = Map.of("pdf", "application/pdf", "jpg", "image/jpeg",
            "jpeg", "image/jpeg", "png", "image/png", "webp", "image/webp", "gif", "image/gif", "heic", "image/heic",
            "heif", "image/heif");
    /** Words found anywhere in a word of a file name or subject ("verkoopfactuur", "Abrechnung"). */
    private static final List<String> INVOICE_WORDS = List.of("factuur", "invoice", "facture", "rechnung", "receipt",
            "kwitantie", "ontvangstbewijs", "rekening", "bestelling");
    /** Short ones only as a whole word, or with the endings that keep their meaning ("bonnetje", "orders", not "bonjour"). */
    private static final Pattern SHORT_INVOICE_WORD = Pattern.compile(
            "bon(netje|netjes|nen|s)?|notas?|order(s|nummer|nr|bevestiging|confirmation)?");
    private static final Pattern NOT_A_WORD_CHAR = Pattern.compile("[^\\p{L}\\p{N} .&'-]");
    private static final Pattern GMAIL_ID = Pattern.compile("[A-Za-z0-9]{1,64}");
    private static final Pattern PART_ID = Pattern.compile("\\d{1,4}(\\.\\d{1,4}){0,15}");

    static final String WAIT = "Gmail vraagt even te wachten.";
    static final String FAILED = "De mail kon niet doorzocht worden.";
    static final String FILE_FAILED = "Het bestand kon niet uit de mail gelezen worden. Probeer het zo opnieuw.";
    static final String FILE_GONE = "Dit bestand staat niet (meer) in de mail.";

    /** available: the caller sees at least one connected Gmail mailbox (and Google is configured on this server). */
    public record Status(boolean available) {}

    /** skipped: mailboxes that could not be searched this time (Gmail asked to wait, or another failure). */
    public record Result(boolean available, List<Hit> hits, int skipped) {}

    /**
     * mailId and chatKey: the same mail in the ERP's mail app (/mail?chat=…&m=…) when it is stored there, else null;
     * gmailUrl: the mail in Gmail itself, in the mailbox it was found in.
     */
    public record Hit(long mailboxId, String messageId, String fromName, String fromEmail, String subject, Instant sentAt,
                      List<FileHit> files, Long mailId, String chatKey, String gmailUrl) {
        Hit withPlace(Long mail, String chat, String gmail) {
            return new Hit(mailboxId, messageId, fromName, fromEmail, subject, sentAt, files, mail, chat, gmail);
        }
    }

    public record FileHit(String partId, String fileName, String mimeType, long sizeBytes, boolean likelyInvoice) {}

    private record Ranked(Hit hit, int score, long distanceSeconds, String key) {}

    @Inject InboxService inbox;
    @Inject InboxProviders providers;
    @Inject InboxConfig config;
    @Inject GmailProvider gmail;

    public Status status() {
        return new Status(!searchable(inbox.me()).isEmpty());
    }

    /* ---------------------------------------------------------------- search */

    public Result search(List<String> rawWords, String dayText, String beforeText, String afterText) {
        List<String> words = words(rawWords);
        LocalDate day = day(dayText);
        int before = days(beforeText, DEFAULT_BEFORE, MAX_BEFORE);
        int after = days(afterText, DEFAULT_AFTER, MAX_AFTER);
        List<InboxMailboxEntity> boxes = searchable(inbox.me());
        if (boxes.isEmpty()) return new Result(false, List.of(), 0);
        String query = query(words, day, before, after);
        long started = System.nanoTime();
        List<Ranked> ranked = new ArrayList<>();
        int searched = 0;
        int limited = 0;
        int failed = 0;
        /* One mailbox after the other: each read waits at that mailbox's gate, with a person's patience. */
        for (InboxMailboxEntity box : boxes) {
            List<GmailProvider.FoundMail> found;
            try {
                found = gmail.searchAttachments(box, query, PER_MAILBOX);
            } catch (GmailException failure) {
                providers.failed(box.id, failure);
                if (failure.code() == GmailException.Code.RATE_LIMITED) limited++;
                else failed++;
                LOG.warnf("Mail invoices: mailbox %d not searched (%s)", box.id, failure.describe());
                continue;
            } catch (RuntimeException failure) {
                failed++;
                LOG.warnf("Mail invoices: mailbox %d not searched (%s)", box.id, failure.getClass().getSimpleName());
                continue;
            }
            searched++;
            for (GmailProvider.FoundMail mail : found) {
                Ranked one = rank(box.id, mail, words, day);
                if (one != null) ranked.add(one);
            }
        }
        if (searched == 0) throw refusal(failed == 0 ? 429 : 502, failed == 0 ? WAIT : FAILED);
        ranked.sort(Comparator.comparingInt(Ranked::score).reversed().thenComparingLong(Ranked::distanceSeconds));
        List<Hit> hits = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Ranked one : ranked) {
            /* The same mail in two mailboxes (sent to the team address and to his own): only its best place. */
            if (!seen.add(one.key())) continue;
            hits.add(one.hit());
            if (hits.size() >= MAX_HITS) break;
        }
        hits = placed(hits, boxes);
        LOG.infof("Mail invoices: %d mailbox(es) searched, %d skipped, %d hit(s) in %d ms", searched, limited + failed,
                hits.size(), Duration.ofNanos(System.nanoTime() - started).toMillis());
        return new Result(true, hits, limited + failed);
    }

    /**
     * Where each found mail can be opened (2026-12-10, his "bij die mail kunnen gaan"): the stored mail and its chat in
     * the ERP's mail app when the sync has it, and always the mail in Gmail. A failed read leaves only the Gmail link.
     */
    private List<Hit> placed(List<Hit> hits, List<InboxMailboxEntity> boxes) {
        if (hits.isEmpty()) return hits;
        Map<Long, String> emails = new java.util.HashMap<>();
        for (InboxMailboxEntity box : boxes) emails.put(box.id, box.email);
        Map<String, Object[]> local = new java.util.HashMap<>();
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                for (Hit hit : hits) {
                    InboxMessageEntity message = InboxMessageEntity.<InboxMessageEntity>find("mailboxId = ?1 and remoteId = ?2",
                            hit.mailboxId(), hit.messageId()).firstResult();
                    if (message == null) continue;
                    InboxThreadEntity thread = InboxThreadEntity.findById(message.threadId);
                    if (thread == null) continue;
                    local.put(hit.mailboxId() + "/" + hit.messageId(), new Object[] {message.id, InboxChats.Key.of(thread).text()});
                }
            });
        } catch (RuntimeException failure) {
            LOG.warnf("Mail invoices: stored mails not looked up (%s)", failure.getClass().getSimpleName());
        }
        List<Hit> out = new ArrayList<>(hits.size());
        for (Hit hit : hits) {
            Object[] at = local.get(hit.mailboxId() + "/" + hit.messageId());
            String email = emails.get(hit.mailboxId());
            String gmail = "https://mail.google.com/mail/"
                    + (email == null || email.isBlank() ? "u/0/" : "?authuser=" + java.net.URLEncoder.encode(email.strip(), java.nio.charset.StandardCharsets.UTF_8))
                    + "#all/" + hit.messageId();
            out.add(hit.withPlace(at == null ? null : (Long) at[0], at == null ? null : (String) at[1], gmail));
        }
        return out;
    }

    /** Connected Gmail mailboxes the caller may see; none when Google is not configured here. No call to Google. */
    private List<InboxMailboxEntity> searchable(String me) {
        if (!config.googleConfigured()) return List.of();
        return QuarkusTransaction.requiringNew().call(() -> inbox.visibleMailboxes(me).stream()
                .filter(box -> InboxMailboxEntity.GMAIL.equals(box.provider)
                        && InboxMailboxEntity.CONNECTED.equals(box.status))
                .toList());
    }

    /** One found mail with the files worth offering, scored; null when it has none. */
    private static Ranked rank(long mailboxId, GmailProvider.FoundMail mail, List<String> words, LocalDate day) {
        RemoteMail.Address from = MailAddresses.first(mail.from());
        String fromName = from == null ? null : from.name();
        String fromEmail = from == null ? null : from.email();
        String subject = mail.subject() == null || mail.subject().isBlank() ? null : clip(mail.subject().strip(), 300);
        boolean invoiceSubject = invoiceWord(subject);
        List<FileHit> files = new ArrayList<>();
        boolean anyPdf = false;
        for (RemoteMail.Part part : mail.files()) {
            String type = offeredType(part);
            if (type == null) continue;
            /* A picture in the mail's body (a logo, a signature: image001.png) is no invoice (2026-12-10). */
            if (!"application/pdf".equals(type) && (part.inline() || SIGNATURE_IMAGE.matcher(part.fileName() == null ? "" : part.fileName().strip()).matches())) continue;
            if ("application/pdf".equals(type)) anyPdf = true;
            files.add(new FileHit(part.partId(), fileName(part, type), type, part.sizeBytes(), false));
        }
        if (files.isEmpty()) return null;
        /* Likely the invoice: a PDF in a mail about an invoice or named so; a photo only by its own name, or when the mail
           about an invoice has no PDF at all. */
        final boolean pdfInMail = anyPdf;
        files = new ArrayList<>(files.stream().map(file -> new FileHit(file.partId(), file.fileName(), file.mimeType(), file.sizeBytes(),
                "application/pdf".equals(file.mimeType()) ? invoiceSubject || invoiceWord(file.fileName())
                        : invoiceWord(file.fileName()) || (invoiceSubject && !pdfInMail))).toList());
        /* The likely invoice first, a PDF before a photo; otherwise in the mail's order. */
        files.sort(Comparator.comparing((FileHit file) -> !file.likelyInvoice())
                .thenComparing(file -> !"application/pdf".equals(file.mimeType())));
        if (files.size() > MAX_FILES_PER_HIT) files = new ArrayList<>(files.subList(0, MAX_FILES_PER_HIT));
        boolean invoice = files.stream().anyMatch(FileHit::likelyInvoice);
        boolean invoicePdf = files.stream().anyMatch(file -> file.likelyInvoice() && "application/pdf".equals(file.mimeType()));
        int score = (invoice ? 3 : 0) + (invoicePdf ? 1 : 0) + (senderWord(words, fromName, fromEmail) ? 2 : 0);
        Instant noon = day.atTime(LocalTime.NOON).atZone(InboxService.ZONE).toInstant();
        long distance = mail.sentAt() == null ? Long.MAX_VALUE : Math.abs(Duration.between(noon, mail.sentAt()).toSeconds());
        String rfc = mail.rfcMessageId() == null ? "" : mail.rfcMessageId().strip().toLowerCase(Locale.ROOT);
        String key = rfc.isEmpty() ? mailboxId + "/" + mail.messageId() : rfc;
        return new Ranked(new Hit(mailboxId, mail.messageId(), fromName, fromEmail, subject, mail.sentAt(), List.copyOf(files), null, null, null),
                score, distance, key);
    }

    /**
     * The type a file is offered as: a PDF, or a picture (jpeg, png, webp, gif, heic) of at least 15 KB; at most 20 MB.
     * A part that calls itself application/octet-stream counts by its file name's extension. Null: not offered.
     */
    static String offeredType(RemoteMail.Part part) {
        String type = InboxService.mimeType(part.mimeType());
        type = switch (type) {
            case "application/octet-stream", "application/x-download", "application/force-download", "binary/octet-stream" ->
                    byExtension(part.fileName());
            case "application/x-pdf", "application/acrobat" -> "application/pdf";
            case "image/jpg", "image/pjpeg" -> "image/jpeg";
            default -> type;
        };
        if (type == null) return null;
        long size = part.sizeBytes();
        if (size <= 0 || size > MAX_FILE_BYTES) return null;
        if ("application/pdf".equals(type)) return type;
        return PICTURES.contains(type) && size >= MIN_IMAGE_BYTES ? type : null;
    }

    private static String byExtension(String fileName) {
        if (fileName == null) return null;
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? null : BY_EXTENSION.get(fileName.substring(dot + 1).strip().toLowerCase(Locale.ROOT));
    }

    /** The name a found file goes by: the mail's, made safe; an unnamed part gets "bijlage" with its type's extension. */
    private static String fileName(RemoteMail.Part part, String type) {
        if (part.fileName() != null && !part.fileName().isBlank()) return InboxService.fileName(part.fileName());
        String extension = switch (type) {
            case "application/pdf" -> ".pdf";
            case "image/jpeg" -> ".jpg";
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            case "image/gif" -> ".gif";
            case "image/heif" -> ".heif";
            default -> ".heic";
        };
        return "bijlage" + extension;
    }

    /** An invoice word in a file name or subject (factuur, invoice, facture, rechnung, receipt, bon, nota, order, ...). */
    static boolean invoiceWord(String text) {
        if (text == null || text.isBlank()) return false;
        for (String token : text.toLowerCase(Locale.ROOT).split("[^\\p{L}]+")) {
            if (token.isEmpty()) continue;
            if (SHORT_INVOICE_WORD.matcher(token).matches()) return true;
            for (String word : INVOICE_WORDS) {
                if (token.contains(word)) return true;
            }
        }
        return false;
    }

    /** One of the searched words in the sender's name or address, compared without spaces and punctuation ("qpark" ~ "q-park.nl"). */
    static boolean senderWord(List<String> words, String name, String email) {
        String sender = compact((name == null ? "" : name) + " " + (email == null ? "" : email));
        if (sender.isEmpty()) return false;
        for (String word : words) {
            String whole = compact(word);
            if (whole.length() >= 2 && sender.contains(whole)) return true;
            for (String piece : word.split(" ")) {
                String part = compact(piece);
                if (part.length() >= 4 && sender.contains(part)) return true;
            }
        }
        return false;
    }

    private static String compact(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /* ----------------------------------------------------------------- input */

    /** 1 to 4 words; each keeps letters, digits, space and . & ' - only, at most 40 characters; empty ones drop out. */
    static List<String> words(List<String> raw) {
        if (raw == null || raw.isEmpty() || raw.size() > MAX_WORDS) throw refusal(400, "Geef één tot vier zoekwoorden.");
        Set<String> kept = new LinkedHashSet<>();
        Set<String> lower = new HashSet<>();
        for (String word : raw) {
            if (word == null) continue;
            String clean = NOT_A_WORD_CHAR.matcher(Normalizer.normalize(word, Normalizer.Form.NFC)).replaceAll("");
            clean = clip(clean.replaceAll(" {2,}", " ").strip(), MAX_WORD_CHARS).strip();
            if (!clean.isEmpty() && lower.add(clean.toLowerCase(Locale.ROOT))) kept.add(clean);
        }
        if (kept.isEmpty()) throw refusal(400, "Geef één tot vier zoekwoorden.");
        return List.copyOf(kept);
    }

    static LocalDate day(String text) {
        try {
            LocalDate day = LocalDate.parse(text == null ? "" : text.strip());
            if (day.getYear() < 2000 || day.getYear() > 2100) throw refusal(400, "Geef een geldige dag (jjjj-mm-dd).");
            return day;
        } catch (DateTimeParseException invalid) {
            throw refusal(400, "Geef een geldige dag (jjjj-mm-dd).");
        }
    }

    static int days(String text, int fallback, int most) {
        if (text == null || text.isBlank()) return fallback;
        try {
            return Math.max(0, Math.min(Integer.parseInt(text.strip()), most));
        } catch (NumberFormatException invalid) {
            throw refusal(400, "Het aantal dagen moet een getal zijn.");
        }
    }

    /**
     * has:attachment after:&lt;day - before&gt; before:&lt;day + after + 1&gt; {"w1" "w2"} -in:chats. Built only from the
     * cleaned words, each in quotes (a quote cannot be among them), so no word can add an operator.
     */
    static String query(List<String> words, LocalDate day, int before, int after) {
        StringJoiner any = new StringJoiner(" ", "{", "}");
        for (String word : words) any.add("\"" + word + "\"");
        return "has:attachment after:" + day.minusDays(before).format(GMAIL_DAY) + " before:"
                + day.plusDays(after + 1L).format(GMAIL_DAY) + " " + any + " -in:chats";
    }

    /* ------------------------------------------------------------------ file */

    /**
     * The bytes of one file a search could have listed (PDF or picture, at most 20 MB) of a mail in a connected Gmail
     * mailbox the caller may see; 404 otherwise. The type is the one the bytes show, else the mail's word as the inbox
     * download serves it.
     */
    public InboxService.Download file(String mailboxText, String messageId, String partId) {
        long mailboxId;
        try {
            mailboxId = Long.parseLong(mailboxText == null ? "" : mailboxText.strip());
        } catch (NumberFormatException invalid) {
            throw refusal(400, "Onbekend bestand.");
        }
        if (messageId == null || !GMAIL_ID.matcher(messageId).matches() || partId == null || !PART_ID.matcher(partId).matches()) {
            throw refusal(400, "Onbekend bestand.");
        }
        String me = inbox.me();
        InboxMailboxEntity box = config.googleConfigured() ? QuarkusTransaction.requiringNew().call(() -> {
            InboxMailboxEntity found = InboxMailboxEntity.findById(mailboxId);
            boolean usable = found != null && InboxService.visibleTo(found, me)
                    && InboxMailboxEntity.GMAIL.equals(found.provider) && InboxMailboxEntity.CONNECTED.equals(found.status);
            return usable ? found : null;
        }) : null;
        if (box == null) throw refusal(404, FILE_GONE);
        GmailProvider.FoundFile file;
        try {
            file = gmail.foundFile(box, messageId, partId, part -> offeredType(part) != null);
        } catch (GmailException failure) {
            providers.failed(box.id, failure);
            /* Gmail answers 400 "Invalid id value" for an id it never handed out. */
            if (failure.code() == GmailException.Code.NOT_FOUND || failure.status() == 400) throw refusal(404, FILE_GONE);
            LOG.warnf("Mail invoices: a file of mailbox %d not read (%s)", box.id, failure.describe());
            if (failure.code() == GmailException.Code.RATE_LIMITED) throw refusal(429, WAIT);
            throw refusal(502, FILE_FAILED);
        }
        byte[] bytes = file.bytes();
        if (bytes.length == 0 || bytes.length > MAX_FILE_BYTES) throw refusal(404, FILE_GONE);
        String type = offeredType(file.part());
        return new InboxService.Download(bytes, fileName(file.part(), type), servedType(bytes, type));
    }

    /** What the first bytes show (MediaUploadPolicy's signatures), when it is a PDF or a picture; else as the inbox serves the stated type. */
    private static String servedType(byte[] bytes, String stated) {
        try {
            String sniffed = MediaUploadPolicy.validate("bestand", null,
                    new ByteArrayInputStream(bytes, 0, Math.min(bytes.length, 64))).contentType();
            if (SNIFFED.contains(sniffed)) return sniffed;
        } catch (BusinessRuleException unknown) {
            /* No signature it knows: the mail's own word decides, as for the inbox download. */
        }
        return InboxService.downloadType(stated);
    }

    /* ---------------------------------------------------------------- shared */

    private static String clip(String text, int most) {
        if (text.length() <= most) return text;
        int end = most;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end);
    }

    /** The usual JSON body of a refusal, with a status of its own. */
    static WebApplicationException refusal(int status, String message) {
        return new WebApplicationException(message, Response.status(status)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .header("Cache-Control", "no-store")
                .entity(Map.of("status", status, "message", message, "timestamp", Instant.now().toString()))
                .build());
    }
}
