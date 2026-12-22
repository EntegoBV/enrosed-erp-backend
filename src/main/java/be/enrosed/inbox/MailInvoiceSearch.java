package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailClient;
import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.inbox.gmail.GmailProvider;
import be.enrosed.media.MediaUploadPolicy;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.company.CompanyProfile;
import be.enrosed.shared.company.CompanyProfileService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Factuur zoeken in je mail (2026-12-10, second round 2026-12-17): for an open outgoing bank line, or a cost without a
 * document, the mail the caller can see (TEAM mailboxes and his own, the example mailbox too) is searched for the
 * invoice. First the mail stored here (no Google call): every incoming mail in the window, scored by rules
 * (MailInvoiceRank) on the sender, the name, the amount (in the file's facts, MailInvoiceFactsPass, or in the mail),
 * the numbers and IBAN of the bank text and the day. Then, only when asked (deep) and nothing is certain yet, Gmail
 * itself with a few list queries. No AI here and nothing goes to Claude (the browser sends one found file to the
 * invoice reading, on his act); a read file's facts are stored. Every read checks the mailbox's visibility first. The
 * log holds counts, times, mailbox ids and Google's status words only: never the names, amounts or numbers searched
 * for, addresses, subjects, file names or anything else of a mail.
 */
@ApplicationScoped
public class MailInvoiceSearch {
    private static final Logger LOG = Logger.getLogger(MailInvoiceSearch.class);
    static final int MAX_WORDS = 4;
    static final int MAX_WORD_CHARS = 40;
    static final int DEFAULT_BEFORE = 120;
    static final int MAX_BEFORE = 200;
    static final int DEFAULT_AFTER = 45;
    static final int MAX_AFTER = 60;
    /** Mails listed per Gmail query and read at most per mailbox. */
    static final int PER_QUERY = 15;
    static final int READ_PER_MAILBOX = 15;
    static final int MAX_HITS = 8;
    static final int MAX_FILES_PER_HIT = 10;
    /** Stored mails of the window looked at (newest first); the candidates whose text is read. */
    static final int STORED_MAX = 6000;
    static final int MATCH_STORED_MAX = 8000;
    static final int CANDIDATES = 80;
    static final int MATCH_BODIES = 400;
    /** Ids of stored mails whose text, subject or snippet holds the amount or a number, looked at. */
    static final int TEXT_HITS = 300;
    /** Conversations stored as headers only (mail of before the connection) read from the mailbox per search. */
    static final int CONVERSATIONS = 3;
    static final int CONVERSATIONS_DEEP = 6;
    static final int MAX_LINES = 150;
    static final int BODY_CHARS = 20_000;
    static final int HTML_CHARS = 100_000;
    /** PDFs read on the spot for the best candidates without facts. */
    static final int READ_NOW = 3;
    static final int READ_NOW_DEEP = 6;
    /** No new Gmail call after this many milliseconds of a search. */
    static final long GMAIL_BUDGET_MS = 15_000;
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
            "kwitantie", "ontvangstbewijs", "rekening", "bestelling", "betaalbewijs", "quittung");
    /** Short ones only as a whole word, or with the endings that keep their meaning ("bonnetje", "orders", not "bonjour"). */
    private static final Pattern SHORT_INVOICE_WORD = Pattern.compile(
            "bon(netje|netjes|nen|s)?|notas?|order(s|nummer|nr|bevestiging|confirmation)?");
    private static final Pattern NOT_A_WORD_CHAR = Pattern.compile("[^\\p{L}\\p{N} .&'-]");
    private static final Pattern GMAIL_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern PART_ID = Pattern.compile("\\d{1,4}(\\.\\d{1,4}){0,15}");
    private static final Pattern GMAIL_TERM = Pattern.compile("[a-z0-9.-]{2,60}");
    private static final Pattern AMOUNT = Pattern.compile("-?\\d{1,9}(\\.\\d{1,2})?");
    private static final String WINDOW_SQL = "m.mailbox_id in (:boxes) and m.direction = 'IN' and m.sent_at >= :from"
            + " and m.sent_at < :to and (t.removed_as is null or t.removed_as <> 'SPAM')";

    static final String WAIT = "Gmail vraagt even te wachten.";
    static final String FAILED = "De mail kon niet doorzocht worden.";
    static final String FILE_FAILED = "Het bestand kon niet uit de mail gelezen worden. Probeer het zo opnieuw.";
    static final String FILE_GONE = "Dit bestand staat niet (meer) in de mail.";
    static final String NOTHING = "Geef een naam, een nummer of een bedrag.";

    /** available: the caller sees at least one connected mailbox (Gmail or the example mailbox). */
    public record Status(boolean available) {}

    /**
     * skipped: Gmail mailboxes that could not be searched this time; searchedFor: what was looked for, to show
     * ("eancode.nl", "€ 244,00"); deep: Gmail itself was asked too.
     */
    public record Result(boolean available, List<Hit> hits, int skipped, List<String> searchedFor, boolean deep) {}

    /**
     * mailId and chatKey: the same mail in the ERP's mail app (/mail?chat=…&m=…) when it is stored there, else null;
     * gmailUrl: the mail in Gmail itself (Gmail mailboxes only). kind FILE (with its document), TEXT (the mail itself is
     * the receipt: one file, partId "mail"), LINK (the invoice is behind a link, no file). reasons: at most 3, in Dutch.
     * total (2026-12-17): the total to pay its file (or a text mail) prints, euro, null when not read or not labelled;
     * number: the one number in that file's name, else null. The web adds up invoices of one sender that are one payment.
     */
    public record Hit(long mailboxId, String messageId, String fromName, String fromEmail, String subject, Instant sentAt,
                      List<FileHit> files, Long mailId, String chatKey, String gmailUrl, String kind, List<String> reasons,
                      boolean certain, BigDecimal total, String number) {
        Hit withPlace(Long mail, String chat, String gmail) {
            return new Hit(mailboxId, messageId, fromName, fromEmail, subject, sentAt, files, mail, chat, gmail, kind,
                    reasons, certain, total, number);
        }
    }

    /** attachmentId: a stored mail's file, fetched by that id; null for a file only Gmail listed, and for "mail". */
    public record FileHit(String partId, Long attachmentId, String fileName, String mimeType, long sizeBytes, boolean likelyInvoice) {}

    /** The search's parameters as they come (all strings, checked here). */
    public record Query(List<String> words, List<String> names, List<String> refs, String amount, String day,
                        String before, String after, String deep) {}

    /** One transaction to find a mailed invoice for. */
    public record MatchLine(Long id, String day, BigDecimal amount, List<String> names, List<String> refs) {}

    public record MatchRequest(List<MatchLine> lines) {}

    public record Match(long lineId, Hit hit) {}

    public record Matches(boolean available, List<Match> matches) {}

    /** typed: the old `words` (what he typed in the card's field). */
    private record Parsed(List<String> names, List<String> refs, Long cents, LocalDate day, int before, int after,
                          boolean deep, boolean legacy, List<String> typed) {}

    @Inject InboxService inbox;
    @Inject InboxProviders providers;
    @Inject InboxConfig config;
    @Inject GmailProvider gmail;
    @Inject MailInvoiceFactsPass facts;
    @Inject EntityManager em;
    @Inject ObjectMapper json;
    @Inject InboxChats chats;
    @Inject CompanyProfileService company;

    public Status status() {
        String me = inbox.me();
        return new Status(QuarkusTransaction.requiringNew().call(() -> inbox.visibleMailboxes(me).stream()
                .anyMatch(box -> InboxMailboxEntity.CONNECTED.equals(box.status)
                        && (box.isDemo() || (InboxMailboxEntity.GMAIL.equals(box.provider) && config.googleConfigured())))));
    }

    /* ---------------------------------------------------------------- search */

    public Result search(Query query) {
        Parsed parsed = parsed(query);
        long started = System.nanoTime();
        String me = inbox.me();
        List<InboxMailboxEntity> boxes = QuarkusTransaction.requiringNew().call(() -> inbox.visibleMailboxes(me));
        MailNames.Names names = MailNames.withTyped(MailNames.of(parsed.names(), parsed.refs(), ownNumbers()), parsed.typed());
        List<String> shown = shown(names, parsed.cents());
        if (boxes.isEmpty()) return new Result(false, List.of(), 0, shown, parsed.deep());
        MailInvoiceRank.Target target = new MailInvoiceRank.Target(names, parsed.cents(), parsed.day(), parsed.legacy());
        Instant from = parsed.day().minusDays(parsed.before()).atStartOfDay(InboxService.ZONE).toInstant();
        Instant to = parsed.day().plusDays(parsed.after() + 1L).atStartOfDay(InboxService.ZONE).toInstant();
        List<Long> boxIds = boxes.stream().map(box -> box.id).toList();
        Map<Long, InboxMailboxEntity> byId = new HashMap<>();
        for (InboxMailboxEntity box : boxes) byId.put(box.id, box);

        /* 1. The stored mail. */
        Map<Long, MailInvoiceRank.Mail> rows = QuarkusTransaction.requiringNew().call(() -> stored(boxIds, from, to, STORED_MAX, null));
        Set<Long> inText = QuarkusTransaction.requiringNew().call(() -> textHits(boxIds, from, to, parsed.cents(), names));
        /* The mails only the text search found are read first: "50,00" inside 250,00 or 50.000 makes no candidate. */
        List<MailInvoiceRank.Mail> textOnly = new ArrayList<>();
        for (MailInvoiceRank.Mail mail : rows.values()) if (inText.contains(mail.id) && !byEvidence(mail, names, parsed.cents())) textOnly.add(mail);
        QuarkusTransaction.requiringNew().run(() -> texts(textOnly));
        /* Name, number, IBAN or the amount in a file first, then the amount in a mail's text; the day within each. */
        List<MailInvoiceRank.Mail> candidates = new ArrayList<>();
        Map<Long, Integer> tier = new HashMap<>();
        for (MailInvoiceRank.Mail mail : rows.values()) {
            if (byEvidence(mail, names, parsed.cents())) tier.put(mail.id, 0);
            else if (likely(mail, names, parsed.cents())) tier.put(mail.id, 1);
            else continue;
            candidates.add(mail);
        }
        candidates.sort(Comparator.comparingInt((MailInvoiceRank.Mail mail) -> tier.get(mail.id))
                .thenComparingLong(mail -> MailInvoiceRank.distance(mail, parsed.day())));
        if (candidates.size() > CANDIDATES) candidates = new ArrayList<>(candidates.subList(0, CANDIDATES));
        /* Mail of before the connection was stored as headers only: the conversations of the named ones are read now. */
        candidates = withConversations(candidates, names, byId, boxIds, from, to, parsed.deep() ? CONVERSATIONS_DEEP : CONVERSATIONS);
        List<MailInvoiceRank.Mail> withText = candidates;
        QuarkusTransaction.requiringNew().run(() -> texts(withText));
        Map<String, MailInvoiceRank.Scored> scored = new LinkedHashMap<>();
        for (MailInvoiceRank.Mail mail : candidates) keep(scored, MailInvoiceRank.score(mail, target));

        /* 2. The best candidates' PDFs that were never read. A failure leaves what was found. */
        int[] budget = {parsed.deep() ? READ_NOW_DEEP : READ_NOW};
        try {
            readNow(scored, target, byId, budget);
            readNear(rows, scored, target, byId, budget);
        } catch (RuntimeException | StackOverflowError failure) {
            LOG.warnf("Mail invoices: files not read on the spot (%s)", failure.getClass().getSimpleName());
        }

        /* 3. Gmail itself, when asked and nothing is certain yet. */
        int skipped = 0;
        boolean asked = false;
        if (parsed.deep() && scored.values().stream().noneMatch(MailInvoiceRank.Scored::certain) && config.googleConfigured()) {
            List<InboxMailboxEntity> gmailBoxes = boxes.stream().filter(box -> InboxMailboxEntity.GMAIL.equals(box.provider)
                    && InboxMailboxEntity.CONNECTED.equals(box.status)).toList();
            List<String> queries = queries(names, parsed);
            if (!gmailBoxes.isEmpty() && !queries.isEmpty()) {
                asked = true;
                try {
                    Map<String, MailInvoiceRank.Mail> storedByRemote = new HashMap<>();
                    for (MailInvoiceRank.Mail mail : rows.values()) storedByRemote.put(mail.mailboxId + "/" + mail.remoteId, mail);
                    long deadline = started + GMAIL_BUDGET_MS * 1_000_000L;
                    List<MailInvoiceRank.Mail> found = new ArrayList<>();
                    List<MailInvoiceRank.Mail> unread = new ArrayList<>();
                    skipped = gmailPass(gmailBoxes, queries, storedByRemote, scored.keySet(), found, unread, deadline);
                    /* Stored mails Gmail listed: their conversation read when it never was, then their text. */
                    found.addAll(reloaded(unread, boxIds, from, to));
                    List<MailInvoiceRank.Mail> stored = found.stream().filter(mail -> mail.id != null).toList();
                    QuarkusTransaction.requiringNew().run(() -> texts(stored));
                    for (MailInvoiceRank.Mail mail : found) keep(scored, MailInvoiceRank.score(mail, target));
                    readNow(scored, target, byId, budget);
                } catch (RuntimeException | StackOverflowError failure) {
                    LOG.warnf("Mail invoices: the Gmail pass stopped (%s)", failure.getClass().getSimpleName());
                }
            }
        }

        boolean numberSomewhere = scored.values().stream().anyMatch(MailInvoiceRank.Scored::numberStrong);
        List<MailInvoiceRank.Scored> ranked = MailInvoiceRank.settled(new ArrayList<>(scored.values()), numberSomewhere);
        List<Hit> hits = new ArrayList<>();
        for (MailInvoiceRank.Scored one : ranked) {
            hits.add(hit(one));
            if (hits.size() >= MAX_HITS) break;
        }
        hits = placed(hits, boxes);
        LOG.infof("Mail invoices: %d stored mail(s) looked at, %d candidate(s), gmail %s, %d skipped, %d hit(s) in %d ms",
                rows.size(), candidates.size(), asked ? "asked" : "not asked", skipped, hits.size(),
                Duration.ofNanos(System.nanoTime() - started).toMillis());
        return new Result(true, hits, skipped, shown, parsed.deep());
    }

    private static final Comparator<MailInvoiceRank.Scored> ORDER = MailInvoiceRank.ORDER;

    /** The same mail in two mailboxes (sent to the team address and to his own): only its best place. */
    private static void keep(Map<String, MailInvoiceRank.Scored> scored, MailInvoiceRank.Scored one) {
        if (one == null) return;
        String key = one.mail().key();
        MailInvoiceRank.Scored before = scored.get(key);
        if (before == null || ORDER.compare(one, before) < 0
                || (ORDER.compare(one, before) == 0 && before.mail().id == null && one.mail().id != null)) {
            scored.put(key, one);
        }
    }

    /** Worth reading the text of: the name, a number or an IBAN of the bank text, or the amount in a file or the mail. */
    private static boolean likely(MailInvoiceRank.Mail mail, MailNames.Names names, Long cents) {
        if (byEvidence(mail, names, cents)) return true;
        return cents != null && mail.textAmounts().contains(cents);
    }

    /** The name, a number or an IBAN of the bank text, or the amount in one of its read files. */
    private static boolean byEvidence(MailInvoiceRank.Mail mail, MailNames.Names names, Long cents) {
        if (MailInvoiceRank.named(mail, names) != MailInvoiceRank.Named.NONE) return true;
        List<MailInvoiceRank.File> offered = mail.offered();
        if (MailInvoiceRank.number(mail, offered, names) || MailInvoiceRank.iban(mail, offered, names)) return true;
        if (cents == null) return false;
        for (MailInvoiceRank.File file : offered) if (file.facts != null && file.facts.amounts().contains(cents)) return true;
        return false;
    }

    /**
     * Candidates stored as headers only (mail of before the connection: no text, files not known) that name the
     * merchant or a number of the bank text: their conversation is read from the mailbox now, as opening it in the mail
     * app does (InboxChats.readConversation, stored there), nearest first, at most `most`; then they are taken again
     * from the database. Any failure leaves the candidate as it was.
     */
    private List<MailInvoiceRank.Mail> withConversations(List<MailInvoiceRank.Mail> candidates, MailNames.Names names,
                                                         Map<Long, InboxMailboxEntity> boxes, List<Long> boxIds,
                                                         Instant from, Instant to, int most) {
        List<MailInvoiceRank.Mail> unread = new ArrayList<>();
        for (MailInvoiceRank.Mail mail : candidates) {
            if (unread.size() >= most) break;
            if (mail.bodyFetched || mail.id == null || mail.threadId == null || mail.threadRemoteId == null) continue;
            MailInvoiceRank.Named named = MailInvoiceRank.named(mail, names);
            if (named.compareTo(MailInvoiceRank.Named.SUBJECT) > 0 || MailInvoiceRank.number(mail, mail.offered(), names)) unread.add(mail);
        }
        if (unread.isEmpty()) return candidates;
        List<MailInvoiceRank.Mail> read = new ArrayList<>();
        for (MailInvoiceRank.Mail mail : unread) {
            InboxMailboxEntity box = boxes.get(mail.mailboxId);
            if (box == null || !InboxMailboxEntity.CONNECTED.equals(box.status)) continue;
            try {
                if (chats.readConversation(box, mail.threadId, mail.threadRemoteId)) read.add(mail);
            } catch (RuntimeException failure) {
                LOG.warnf("Mail invoices: a conversation of mailbox %d not read (%s)", box.id, failure.getClass().getSimpleName());
            }
        }
        if (read.isEmpty()) return candidates;
        Map<Long, MailInvoiceRank.Mail> fresh = new HashMap<>();
        for (MailInvoiceRank.Mail mail : reloaded(read, boxIds, from, to)) fresh.put(mail.id, mail);
        List<MailInvoiceRank.Mail> out = new ArrayList<>(candidates.size());
        for (MailInvoiceRank.Mail mail : candidates) out.add(fresh.getOrDefault(mail.id, mail));
        return out;
    }

    /** These stored mails taken again from the database (after their conversation was read); a failure gives none. */
    private List<MailInvoiceRank.Mail> reloaded(List<MailInvoiceRank.Mail> mails, List<Long> boxIds, Instant from, Instant to) {
        List<Long> ids = new ArrayList<>();
        for (MailInvoiceRank.Mail mail : mails) if (mail.id != null) ids.add(mail.id);
        if (ids.isEmpty()) return List.of();
        try {
            return new ArrayList<>(QuarkusTransaction.requiringNew().call(() -> stored(boxIds, from, to, ids.size(), ids)).values());
        } catch (RuntimeException failure) {
            LOG.warnf("Mail invoices: read conversations not taken again (%s)", failure.getClass().getSimpleName());
            return List.of();
        }
    }

    /** Our own VAT number, company number and IBAN (compact, upper case): never a number of an invoice to us. */
    private Set<String> ownNumbers() {
        try {
            CompanyProfile profile = QuarkusTransaction.requiringNew().call(company::get);
            Set<String> own = new HashSet<>();
            for (String value : new String[] {profile.vatNumber(), profile.registrationNumber(), profile.iban()}) {
                if (value == null || value.isBlank()) continue;
                String compact = MailNames.compact(value).toUpperCase(Locale.ROOT);
                if (compact.length() < 6) continue;
                own.add(compact);
                String digits = compact.replaceAll("\\D", "");
                if (digits.length() >= 6 && compact.matches("[A-Z]{2}\\d+")) own.add(digits);
                /* A Belgian number written without its leading zero, or with it. */
                if (digits.length() == 9) own.add("0" + digits);
                if (digits.length() == 10 && digits.startsWith("0")) own.add(digits.substring(1));
            }
            return own;
        } catch (RuntimeException failure) {
            return Set.of();
        }
    }

    /** What the screen shows as searched for: the names, the strong numbers and the amount. */
    private static List<String> shown(MailNames.Names names, Long cents) {
        List<String> out = new ArrayList<>(names.shown());
        if (cents != null) {
            String euros = String.format(Locale.ROOT, "%,d", cents / 100).replace(',', '.');
            out.add("€ " + euros + "," + String.format(Locale.ROOT, "%02d", cents % 100));
        }
        return List.copyOf(out);
    }

    /* ----------------------------------------------------------------- match */

    /**
     * For each transaction (at most 150) the one certain invoice in the stored mail, if any; no Gmail call, no file
     * read. Each payment gets its own invoice (rule 5): first the lines whose long number stands in a mail, then the
     * rest, each group with the oldest payment first. What one line uses up is the file (or the mail itself as a
     * receipt), not the whole mail: a mail with two invoices serves two payments. A line whose number names a mail
     * that is used up gets no other mail.
     */
    public Matches match(MatchRequest request) {
        if (request == null || request.lines() == null) throw refusal(400, "Geef de transacties.");
        if (request.lines().size() > MAX_LINES) throw refusal(400, "Hoogstens 150 transacties tegelijk.");
        record Line(long id, LocalDate day, long cents, MailInvoiceRank.Target target) {}
        record Raw(long id, LocalDate day, long cents, List<String> names, List<String> refs) {}
        List<Raw> raws = new ArrayList<>();
        for (MatchLine raw : request.lines()) {
            if (raw == null || raw.id() == null || raw.amount() == null) throw refusal(400, "Elke transactie heeft een id en een bedrag.");
            LocalDate day = day(raw.day());
            long cents = cents(raw.amount());
            if (cents == 0) continue;
            raws.add(new Raw(raw.id(), day, cents, raw.names(), raw.refs()));
        }
        long started = System.nanoTime();
        String me = inbox.me();
        List<InboxMailboxEntity> boxes = QuarkusTransaction.requiringNew().call(() -> inbox.visibleMailboxes(me));
        if (boxes.isEmpty()) return new Matches(false, List.of());
        Set<String> own = raws.isEmpty() ? Set.of() : ownNumbers();
        List<Line> lines = new ArrayList<>();
        for (Raw raw : raws) {
            MailNames.Names names = MailNames.of(raw.names(), raw.refs(), own);
            if (names.isEmpty()) continue;
            lines.add(new Line(raw.id(), raw.day(), raw.cents(), new MailInvoiceRank.Target(names, raw.cents(), raw.day(), false)));
        }
        if (lines.isEmpty()) return new Matches(true, List.of());
        LocalDate first = lines.stream().map(Line::day).min(Comparator.naturalOrder()).orElseThrow();
        LocalDate last = lines.stream().map(Line::day).max(Comparator.naturalOrder()).orElseThrow();
        Instant from = first.minusDays(DEFAULT_BEFORE).atStartOfDay(InboxService.ZONE).toInstant();
        Instant to = last.plusDays(DEFAULT_AFTER + 1L).atStartOfDay(InboxService.ZONE).toInstant();
        List<Long> boxIds = boxes.stream().map(box -> box.id).toList();
        Map<Long, MailInvoiceRank.Mail> rows = QuarkusTransaction.requiringNew().call(() -> stored(boxIds, from, to, MATCH_STORED_MAX, null));
        /* Mails worth a closer look per line: the name, a number or an IBAN of the bank text, within the line's own window. */
        Map<Long, List<MailInvoiceRank.Mail>> near = new HashMap<>();
        Map<Long, MailInvoiceRank.Mail> needText = new LinkedHashMap<>();
        for (Line line : lines) {
            Instant lineFrom = line.day().minusDays(DEFAULT_BEFORE).atStartOfDay(InboxService.ZONE).toInstant();
            Instant lineTo = line.day().plusDays(DEFAULT_AFTER + 1L).atStartOfDay(InboxService.ZONE).toInstant();
            List<MailInvoiceRank.Mail> mails = new ArrayList<>();
            MailNames.Names names = line.target().names();
            for (MailInvoiceRank.Mail mail : rows.values()) {
                if (mail.sentAt == null || mail.sentAt.isBefore(lineFrom) || !mail.sentAt.isBefore(lineTo)) continue;
                List<MailInvoiceRank.File> offered = mail.offered();
                if (MailInvoiceRank.named(mail, names).compareTo(MailInvoiceRank.Named.SUBJECT) > 0
                        || MailInvoiceRank.numberStrength(mail, offered, names) == 2 || MailInvoiceRank.iban(mail, offered, names)) mails.add(mail);
            }
            mails.sort(Comparator.comparingLong(mail -> MailInvoiceRank.distance(mail, line.day())));
            if (mails.size() > 40) mails = new ArrayList<>(mails.subList(0, 40));
            near.put(line.id(), mails);
            for (MailInvoiceRank.Mail mail : mails) if (needText.size() < MATCH_BODIES) needText.putIfAbsent(mail.id, mail);
        }
        List<MailInvoiceRank.Mail> texts = new ArrayList<>(needText.values());
        QuarkusTransaction.requiringNew().run(() -> texts(texts));
        /* Lines whose long number stands in one of their mails go first; within each group the oldest payment first. */
        Map<Long, Boolean> numbered = new HashMap<>();
        for (Line line : lines) {
            boolean any = false;
            for (MailInvoiceRank.Mail mail : near.get(line.id())) {
                MailInvoiceRank.Scored one = scoredSafely(mail, line.target());
                if (one != null && one.numberStrong()) any = true;
            }
            numbered.put(line.id(), any);
        }
        List<Line> order = new ArrayList<>(lines);
        order.sort(Comparator.comparing((Line line) -> !numbered.get(line.id())).thenComparing(Line::day).thenComparingLong(Line::id));
        Map<String, Set<String>> used = new HashMap<>();
        List<Long> lineIds = new ArrayList<>();
        List<Hit> hits = new ArrayList<>();
        for (Line line : order) {
            Map<String, MailInvoiceRank.Scored> scored = new LinkedHashMap<>();
            for (MailInvoiceRank.Mail mail : near.get(line.id())) {
                if (!mail.bodyLoaded && mail.hasAttachments && !mail.filesKnown) continue;
                MailInvoiceRank.Mail left = mail.without(used.getOrDefault(mail.key(), Set.of()));
                if (left == null) continue;
                keep(scored, scoredSafely(left, line.target()));
            }
            List<MailInvoiceRank.Scored> ranked = MailInvoiceRank.settled(new ArrayList<>(scored.values()), numbered.get(line.id()));
            if (ranked.isEmpty() || !ranked.get(0).certain()) continue;
            Hit hit = hit(ranked.get(0));
            used.computeIfAbsent(ranked.get(0).mail().key(), key -> new HashSet<>()).add(usedUp(ranked.get(0), hit));
            lineIds.add(line.id());
            hits.add(hit);
        }
        hits = placed(hits, boxes);
        List<Match> matches = new ArrayList<>();
        for (int index = 0; index < hits.size(); index++) matches.add(new Match(lineIds.get(index), hits.get(index)));
        LOG.infof("Mail invoices: %d line(s) matched against %d stored mail(s), %d match(es) in %d ms", lines.size(),
                rows.size(), matches.size(), Duration.ofNanos(System.nanoTime() - started).toMillis());
        return new Matches(true, matches);
    }

    /** One mail scored; a failure on one odd mail is no hit (nothing of the mail is logged). */
    private static MailInvoiceRank.Scored scoredSafely(MailInvoiceRank.Mail mail, MailInvoiceRank.Target target) {
        try {
            return MailInvoiceRank.score(mail, target);
        } catch (RuntimeException | StackOverflowError failure) {
            LOG.warnf("Mail invoices: a mail not scored (%s)", failure.getClass().getSimpleName());
            return null;
        }
    }

    /** What a payment uses up of a hit: the file "Gebruiken" takes (the first one), or the mail itself. */
    private static String usedUp(MailInvoiceRank.Scored scored, Hit hit) {
        if (!MailInvoiceRank.FILE.equals(scored.kind()) || hit.files().isEmpty()) return "mail";
        FileHit first = hit.files().get(0);
        for (MailInvoiceRank.File file : scored.mail().offered()) {
            if (first.attachmentId() != null ? first.attachmentId().equals(file.attachmentId) : first.partId().equals(file.partId)) return file.key();
        }
        return "mail";
    }

    /* ---------------------------------------------------------------- stored */

    /**
     * The incoming stored mail of the window (newest first, at most `most`), with its files and their facts; ids: only
     * these mails (null: all of the window).
     */
    @SuppressWarnings("unchecked")
    private Map<Long, MailInvoiceRank.Mail> stored(List<Long> boxes, Instant from, Instant to, int most, List<Long> ids) {
        String only = ids == null ? "" : " and m.id in (:ids)";
        var query = em.createNativeQuery("select m.id, m.mailbox_id, m.remote_id, m.thread_id, m.from_name,"
                        + " m.from_email, m.subject, m.sent_at, m.bill, m.bill_ref, m.bill_amount,"
                        + " case when m.unsubscribe_url is null then 0 else 1 end, m.has_attachments, m.rfc_message_id,"
                        + " case when m.body_fetched_at is null then 0 else 1 end, m.bill_reminder, t.remote_id"
                        + " from inbox_message m join inbox_thread t on t.id = m.thread_id where " + WINDOW_SQL + only
                        + " order by m.sent_at desc")
                .setParameter("boxes", boxes).setParameter("from", from).setParameter("to", to);
        if (ids != null) query.setParameter("ids", ids);
        List<Object[]> rows = query.setMaxResults(most).getResultList();
        Map<Long, MailInvoiceRank.Mail> mails = new LinkedHashMap<>();
        Instant oldest = null;
        for (Object[] row : rows) {
            MailInvoiceRank.Mail mail = new MailInvoiceRank.Mail();
            mail.id = MailBills.number(row[0]);
            mail.mailboxId = MailBills.number(row[1]);
            mail.remoteId = (String) row[2];
            mail.threadId = MailBills.number(row[3]);
            mail.fromName = (String) row[4];
            mail.fromEmail = (String) row[5];
            mail.subject = (String) row[6];
            mail.sentAt = MailBills.instant(row[7]);
            mail.bill = row[8] == null ? null : ((Number) row[8]).intValue();
            mail.billRef = (String) row[9];
            mail.billAmount = (String) row[10];
            mail.newsletter = ((Number) row[11]).intValue() == 1;
            mail.hasAttachments = Boolean.TRUE.equals(row[12]);
            mail.rfc = (String) row[13];
            boolean bodyRead = ((Number) row[14]).intValue() == 1;
            mail.filesKnown = bodyRead || !mail.hasAttachments;
            mail.bodyFetched = bodyRead;
            mail.billReminder = Boolean.TRUE.equals(row[15]);
            mail.threadRemoteId = (String) row[16];
            mails.put(mail.id, mail);
            oldest = mail.sentAt;
        }
        if (mails.isEmpty()) return mails;
        /* The window's files at once; the window's end is the oldest mail kept when the cap cut it. */
        Instant filesFrom = ids == null && rows.size() >= most && oldest != null ? oldest : from;
        var fileQuery = em.createNativeQuery("select a.message_id, a.id, a.part_id, a.file_name, a.mime_type,"
                        + " a.size_bytes, a.inline_part, f.status, f.amounts, f.numbers, f.ibans, f.total_amount"
                        + " from inbox_attachment a join inbox_message m on m.id = a.message_id"
                        + " join inbox_thread t on t.id = m.thread_id"
                        + " left join inbox_invoice_fact f on f.attachment_id = a.id where " + WINDOW_SQL + only
                        + " and (lower(a.mime_type) like 'application/%' or lower(a.mime_type) like 'image/%'"
                        + " or lower(a.mime_type) like 'binary/%') order by a.message_id, a.id")
                .setParameter("boxes", boxes).setParameter("from", filesFrom).setParameter("to", to);
        if (ids != null) fileQuery.setParameter("ids", ids);
        List<Object[]> files = fileQuery.getResultList();
        for (Object[] row : files) {
            MailInvoiceRank.Mail mail = mails.get(MailBills.number(row[0]));
            if (mail == null) continue;
            MailInvoiceRank.File file = new MailInvoiceRank.File();
            file.attachmentId = MailBills.number(row[1]);
            file.partId = (String) row[2];
            file.fileName = (String) row[3];
            file.mimeType = (String) row[4];
            file.sizeBytes = MailBills.number(row[5]);
            file.inline = Boolean.TRUE.equals(row[6]);
            file.factStatus = (String) row[7];
            file.facts = MailInvoiceFactsPass.stored(file.factStatus, (String) row[8], (String) row[9], (String) row[10], row[11]);
            mail.files.add(file);
            mail.filesKnown = true;
        }
        return mails;
    }

    /** Ids of stored mails whose text, subject or snippet writes the amount or a strong number of the bank text. */
    @SuppressWarnings("unchecked")
    private Set<Long> textHits(List<Long> boxes, Instant from, Instant to, Long cents, MailNames.Names names) {
        List<String> needles = new ArrayList<>();
        if (cents != null) needles.addAll(MailInvoiceFacts.written(cents));
        for (String number : names.numbers()) {
            if (needles.size() >= 12) break;
            if (names.strong().contains(number) && number.matches("\\d{5,}")) needles.add(number);
        }
        if (needles.isEmpty()) return Set.of();
        StringBuilder where = new StringBuilder();
        for (int index = 0; index < needles.size(); index++) {
            if (index > 0) where.append(" or ");
            where.append("m.body_text like :n").append(index).append(" or m.subject like :n").append(index)
                    .append(" or m.snippet like :n").append(index);
        }
        var query = em.createNativeQuery("select m.id from inbox_message m join inbox_thread t on t.id = m.thread_id where "
                + WINDOW_SQL + " and (" + where + ") order by m.sent_at desc")
                .setParameter("boxes", boxes).setParameter("from", from).setParameter("to", to);
        for (int index = 0; index < needles.size(); index++) query.setParameter("n" + index, "%" + needles.get(index) + "%");
        Set<Long> ids = new HashSet<>();
        for (Object id : (List<Object>) query.setMaxResults(TEXT_HITS).getResultList()) ids.add(MailBills.number(id));
        return ids;
    }

    /** The text of these stored mails (the first 20,000 characters), the snippet, and the HTML of those without files. */
    @SuppressWarnings("unchecked")
    private void texts(List<MailInvoiceRank.Mail> mails) {
        Map<Long, MailInvoiceRank.Mail> byId = new HashMap<>();
        for (MailInvoiceRank.Mail mail : mails) if (mail.id != null && !mail.bodyLoaded) byId.put(mail.id, mail);
        List<Long> ids = new ArrayList<>(byId.keySet());
        for (int start = 0; start < ids.size(); start += 200) {
            List<Long> chunk = ids.subList(start, Math.min(ids.size(), start + 200));
            List<Object[]> rows = em.createNativeQuery("select m.id, substring(m.body_text, 1, " + BODY_CHARS + "), m.snippet"
                    + " from inbox_message m where m.id in (:ids)").setParameter("ids", chunk).getResultList();
            for (Object[] row : rows) {
                MailInvoiceRank.Mail mail = byId.get(MailBills.number(row[0]));
                if (mail == null) continue;
                mail.body = (String) row[1];
                mail.snippet = (String) row[2];
                mail.bodyLoaded = true;
                mail.resetText();
            }
        }
        List<Long> plain = new ArrayList<>();
        for (MailInvoiceRank.Mail mail : byId.values()) if (mail.offered().isEmpty() && mail.filesKnown && plain.size() < 30) plain.add(mail.id);
        if (plain.isEmpty()) return;
        List<Object[]> rows = em.createNativeQuery("select m.id, substring(m.body_html, 1, " + HTML_CHARS + ")"
                + " from inbox_message m where m.id in (:ids)").setParameter("ids", plain).getResultList();
        for (Object[] row : rows) {
            MailInvoiceRank.Mail mail = byId.get(MailBills.number(row[0]));
            if (mail != null) mail.html = (String) row[1];
        }
    }

    /* ------------------------------------------------------------- read now */

    /**
     * The PDFs of the best candidates that were never read, read now (at most the budget, for this whole search) and
     * scored again; a stored file's facts are stored. A failure leaves the candidate as it was.
     */
    private void readNow(Map<String, MailInvoiceRank.Scored> scored, MailInvoiceRank.Target target,
                         Map<Long, InboxMailboxEntity> boxes, int[] budget) {
        if (budget[0] <= 0) return;
        List<MailInvoiceRank.Scored> ranked = new ArrayList<>(scored.values());
        ranked.sort(ORDER);
        List<MailInvoiceRank.Mail> mails = new ArrayList<>();
        for (MailInvoiceRank.Scored one : ranked) if (!one.amountInFile()) mails.add(one.mail());
        for (MailInvoiceRank.Mail mail : readFiles(mails, boxes, budget)) {
            MailInvoiceRank.Scored again = MailInvoiceRank.score(mail, target);
            if (again != null) scored.put(mail.key(), again);
        }
    }

    /**
     * Without a name the amount decides ("Stichting Mollie Payments"): invoice mails with a PDF never read, closest to
     * the day (at most 15 days off), have their PDF read now with what is left of the budget, then are scored.
     */
    private void readNear(Map<Long, MailInvoiceRank.Mail> rows, Map<String, MailInvoiceRank.Scored> scored,
                          MailInvoiceRank.Target target, Map<Long, InboxMailboxEntity> boxes, int[] budget) {
        if (budget[0] <= 0 || target.cents() == null) return;
        List<MailInvoiceRank.Mail> near = new ArrayList<>();
        for (MailInvoiceRank.Mail mail : rows.values()) {
            if (scored.containsKey(mail.key())) continue;
            if (MailInvoiceRank.distance(mail, target.day()) > MailInvoiceRank.AMOUNT_ONLY_DAYS * 86_400L) continue;
            boolean invoice = (mail.bill != null && mail.bill > 0) || invoiceWord(mail.subject);
            boolean unread = false;
            for (MailInvoiceRank.File file : mail.offered()) {
                if (file.pdf() && file.facts == null && file.factStatus == null) unread = true;
                if (invoiceWord(file.fileName)) invoice = true;
            }
            if (invoice && unread) near.add(mail);
        }
        if (near.isEmpty()) return;
        near.sort(Comparator.comparingLong(mail -> MailInvoiceRank.distance(mail, target.day())));
        List<MailInvoiceRank.Mail> read = readFiles(near, boxes, budget);
        QuarkusTransaction.requiringNew().run(() -> texts(read));
        for (MailInvoiceRank.Mail mail : read) keep(scored, MailInvoiceRank.score(mail, target));
    }

    /** Reads the unread PDFs of these mails in order, within the budget; the mails whose facts changed. */
    private List<MailInvoiceRank.Mail> readFiles(List<MailInvoiceRank.Mail> mails, Map<Long, InboxMailboxEntity> boxes, int[] budget) {
        List<MailInvoiceRank.Mail> changedMails = new ArrayList<>();
        Set<Long> resting = new HashSet<>();
        for (MailInvoiceRank.Mail mail : mails) {
            if (budget[0] <= 0) break;
            if (resting.contains(mail.mailboxId)) continue;
            boolean changed = false;
            for (MailInvoiceRank.File file : mail.offered()) {
                if (budget[0] <= 0) break;
                if (!file.pdf() || file.facts != null || file.factStatus != null || file.sizeBytes > MailInvoiceFactsPass.MAX_BYTES) continue;
                budget[0]--;
                if (file.attachmentId != null) {
                    MailInvoiceFactsPass.Read read;
                    try {
                        read = facts.read(new MailInvoiceFactsPass.Need(file.attachmentId, mail.mailboxId, mail.remoteId),
                                GmailClient.Caller.PERSON);
                    } catch (RuntimeException failure) {
                        LOG.warnf("Mail invoices: a file of mailbox %d not read (%s)", mail.mailboxId, failure.getClass().getSimpleName());
                        continue;
                    }
                    if (read.outcome() == MailInvoiceFactsPass.Outcome.WAIT || read.outcome() == MailInvoiceFactsPass.Outcome.STUCK) {
                        resting.add(mail.mailboxId);
                        break;
                    }
                    file.factStatus = read.outcome().name();
                    file.facts = read.facts();
                } else {
                    InboxMailboxEntity box = boxes.get(mail.mailboxId);
                    if (box == null) continue;
                    try {
                        GmailProvider.FoundFile found = gmail.foundFile(box, mail.remoteId, file.partId, part -> offeredType(part) != null);
                        file.facts = found.bytes().length > MailInvoiceFactsPass.MAX_BYTES ? null : MailInvoiceFactsPass.safeFactsOf(found.bytes());
                        file.factStatus = file.facts == null ? InboxInvoiceFactEntity.FAILED : InboxInvoiceFactEntity.READ;
                    } catch (GmailException failure) {
                        providers.failed(box.id, failure);
                        resting.add(mail.mailboxId);
                        break;
                    } catch (RuntimeException failure) {
                        file.factStatus = InboxInvoiceFactEntity.FAILED;
                    }
                }
                changed = true;
            }
            if (changed) changedMails.add(mail);
        }
        return changedMails;
    }

    /* ----------------------------------------------------------------- gmail */

    /**
     * A few Gmail list queries (ids only) per mailbox, their union in order, and at most 15 of those mails read: a mail
     * not stored here whole (headers, text and file list); a stored mail that was never read from the mailbox (headers
     * only) by reading its conversation as the mail app does (put in `unread`, to be taken from the database again); a
     * stored mail already scored is not read again, one not scored yet goes to `out` as it is. Returns the mailboxes
     * that could not be searched.
     */
    private int gmailPass(List<InboxMailboxEntity> boxes, List<String> queries, Map<String, MailInvoiceRank.Mail> stored,
                          Set<String> scoredKeys, List<MailInvoiceRank.Mail> out, List<MailInvoiceRank.Mail> unread, long deadline) {
        int skipped = 0;
        for (InboxMailboxEntity box : boxes) {
            try {
                Set<String> ids = new LinkedHashSet<>();
                for (String query : queries) {
                    if (System.nanoTime() > deadline) break;
                    ids.addAll(gmail.listIds(box, query, PER_QUERY));
                }
                int read = 0;
                for (String id : ids) {
                    if (read >= READ_PER_MAILBOX || System.nanoTime() > deadline) break;
                    if (!GMAIL_ID.matcher(id).matches()) continue;
                    MailInvoiceRank.Mail known = stored.get(box.id + "/" + id);
                    if (known != null && known.bodyFetched && known.filesKnown) {
                        if (!scoredKeys.contains(known.key())) out.add(known);
                        continue;
                    }
                    read++;
                    if (known != null && known.id != null && known.threadId != null && known.threadRemoteId != null) {
                        if (chats.readConversation(box, known.threadId, known.threadRemoteId)) unread.add(known);
                        continue;
                    }
                    GmailProvider.FoundMail found = gmail.foundMail(box, id);
                    if (found == null) continue;
                    MailInvoiceRank.Mail mail = known != null ? known : new MailInvoiceRank.Mail();
                    if (known == null) {
                        RemoteMail.Address from = MailAddresses.first(found.from());
                        mail.mailboxId = box.id;
                        mail.remoteId = id;
                        mail.fromName = from == null ? null : from.name();
                        mail.fromEmail = from == null ? null : from.email();
                        mail.subject = found.subject() == null || found.subject().isBlank() ? null : clip(found.subject().strip(), 300);
                        mail.sentAt = found.sentAt();
                        mail.snippet = found.snippet();
                        mail.newsletter = found.newsletter();
                        mail.rfc = found.rfcMessageId();
                        mail.hasAttachments = !found.files().isEmpty();
                    }
                    if (found.text() != null && (mail.body == null || mail.body.isBlank())) {
                        mail.body = clip(found.text(), BODY_CHARS);
                        mail.bodyLoaded = true;
                    }
                    mail.files.clear();
                    for (RemoteMail.Part part : found.files()) {
                        MailInvoiceRank.File file = new MailInvoiceRank.File();
                        file.partId = part.partId();
                        file.fileName = part.fileName();
                        file.mimeType = part.mimeType();
                        file.sizeBytes = part.sizeBytes();
                        file.inline = part.inline();
                        mail.files.add(file);
                    }
                    mail.filesKnown = true;
                    mail.resetText();
                    out.add(mail);
                }
            } catch (GmailException failure) {
                providers.failed(box.id, failure);
                skipped++;
                LOG.warnf("Mail invoices: mailbox %d not searched (%s)", box.id, failure.describe());
            } catch (RuntimeException failure) {
                skipped++;
                LOG.warnf("Mail invoices: mailbox %d not searched (%s)", box.id, failure.getClass().getSimpleName());
            }
        }
        return skipped;
    }

    /**
     * The Gmail queries, without has:attachment: the merchant (from:domain, the domain, the glued label, the name as a
     * phrase), the strong numbers of the bank text, the amount written both ways. Built only from cleaned terms
     * (domains and labels of [a-z0-9.-], phrases in quotes of letters, digits, space and .&'-), so no term can add an
     * operator.
     */
    static List<String> queries(MailNames.Names names, Parsed parsed) {
        String window = " after:" + parsed.day().minusDays(parsed.before()).format(GMAIL_DAY) + " before:"
                + parsed.day().plusDays(parsed.after() + 1L).format(GMAIL_DAY) + " -in:chats -in:sent";
        List<String> queries = new ArrayList<>();
        List<String> nameTerms = new ArrayList<>();
        for (String domain : names.domains()) {
            if (!GMAIL_TERM.matcher(domain).matches()) continue;
            nameTerms.add("from:" + domain);
            nameTerms.add("\"" + domain + "\"");
        }
        for (String label : names.labels()) {
            if (nameTerms.size() >= 10) break;
            if (!GMAIL_TERM.matcher(label).matches() || label.length() < 3) continue;
            if (names.domains().stream().anyMatch(domain -> MailNames.compact(domain).equals(label))) continue;
            nameTerms.add(label);
        }
        for (String phrase : names.phrases()) {
            if (nameTerms.size() >= 12) break;
            String clean = NOT_A_WORD_CHAR.matcher(phrase).replaceAll("").replaceAll(" {2,}", " ").strip();
            if (clean.length() < 2 || clean.length() > MAX_WORD_CHARS || !clean.contains(" ")) continue;
            nameTerms.add("\"" + clean + "\"");
        }
        if (!nameTerms.isEmpty()) queries.add("{" + String.join(" ", nameTerms) + "}" + window);
        List<String> numberTerms = new ArrayList<>();
        /* A number typed on its own (no name, no amount): a short one goes to Gmail too. */
        boolean typedNumber = parsed.cents() == null && names.domains().isEmpty() && names.labels().isEmpty() && names.phrases().isEmpty();
        for (String number : names.numbers()) {
            if (numberTerms.size() >= 4) break;
            if (!(names.strong().contains(number) || typedNumber) || !number.matches("[A-Z0-9]{4,30}")) continue;
            /* As written: Gmail cuts "RE-88123" into the words re and 88123, which the quoted phrase keeps together. */
            String written = names.written().getOrDefault(number, number).replaceAll("[^A-Za-z0-9/.-]", " ").replaceAll(" {2,}", " ").strip();
            numberTerms.add("\"" + (written.isEmpty() ? number : written) + "\"");
        }
        if (!numberTerms.isEmpty()) queries.add(0, "{" + String.join(" ", numberTerms) + "}" + window);
        if (parsed.cents() != null) {
            List<String> amountTerms = new ArrayList<>();
            for (String written : MailInvoiceFacts.written(parsed.cents())) amountTerms.add("\"" + written + "\"");
            queries.add("{" + String.join(" ", amountTerms) + "}" + window);
        }
        return queries;
    }

    /* ------------------------------------------------------------------ hits */

    private static Hit hit(MailInvoiceRank.Scored scored) {
        MailInvoiceRank.Mail mail = scored.mail();
        String subject = mail.subject == null || mail.subject.isBlank() ? null : clip(mail.subject.strip(), 300);
        List<FileHit> files = new ArrayList<>();
        if (MailInvoiceRank.TEXT.equals(scored.kind())) {
            files.add(new FileHit("mail", null, mailFileName(subject), "application/pdf",
                    mail.body == null ? 0 : Math.min(mail.body.length(), BODY_CHARS), true));
        } else if (MailInvoiceRank.FILE.equals(scored.kind())) {
            boolean invoiceSubject = invoiceWord(subject) || (mail.bill != null && mail.bill > 1);
            List<MailInvoiceRank.File> offered = mail.offered();
            boolean anyPdf = offered.stream().anyMatch(MailInvoiceRank.File::pdf);
            /* The file that holds the number or the amount first (rule 5): "Gebruiken" takes the first one. */
            FileHit best = null;
            for (MailInvoiceRank.File file : offered) {
                String type = file.offeredType();
                boolean likely = scored.file() != null ? file == scored.file() : ("application/pdf".equals(type) ? invoiceSubject || invoiceWord(file.fileName)
                        || (file.facts != null && !file.facts.isEmpty() && scored.amountInFile())
                        : invoiceWord(file.fileName) || (invoiceSubject && !anyPdf));
                FileHit one = new FileHit(file.partId, file.attachmentId, fileName(file.fileName, type), type, file.sizeBytes, likely);
                if (file == scored.file()) best = one;
                files.add(one);
            }
            FileHit first = best;
            files.sort(Comparator.comparing((FileHit file) -> file != first)
                    .thenComparing(file -> !file.likelyInvoice())
                    .thenComparing(file -> MailInvoiceRank.notAnInvoiceWord(file.fileName()))
                    .thenComparing(file -> !"application/pdf".equals(file.mimeType())));
            if (files.size() > MAX_FILES_PER_HIT) files = new ArrayList<>(files.subList(0, MAX_FILES_PER_HIT));
        }
        /* The file it offers first, else the first offered one that was read: its labelled total and the number in its name. */
        MailInvoiceRank.File source = scored.file();
        if (source == null && MailInvoiceRank.FILE.equals(scored.kind())) {
            for (MailInvoiceRank.File file : mail.offered()) if (file.facts != null && file.facts.total() != null) { source = file; break; }
        }
        Long totalCents = source != null && source.facts != null ? source.facts.total()
                : MailInvoiceRank.TEXT.equals(scored.kind()) ? MailInvoiceFacts.total((subject == null ? "" : subject + "\n") + (mail.body == null ? "" : mail.body)) : null;
        /* "Invoice_26603990.pdf" names INVOICE26603990 and 26603990: the one plain number. */
        List<String> named = source == null ? List.of() : source.nameNumbers().stream().filter(one -> one.chars().allMatch(Character::isDigit)).toList();
        return new Hit(mail.mailboxId, mail.remoteId, mail.fromName, mail.fromEmail, subject, mail.sentAt, List.copyOf(files),
                mail.id, null, null, scored.kind(), scored.reasons(), scored.certain(),
                totalCents == null || totalCents <= 0 ? null : BigDecimal.valueOf(totalCents, 2), named.size() == 1 ? named.get(0) : null);
    }

    private static String mailFileName(String subject) {
        String base = subject == null ? "Mail" : "Mail " + subject.replaceAll("[\\\\/:*?\"<>|]+", " ").replaceAll("\\s+", " ").strip();
        return InboxService.fileName(clip(base, 80).strip() + ".pdf");
    }

    /**
     * Where each found mail can be opened (2026-12-10, his "bij die mail kunnen gaan"): the stored mail and its chat in
     * the ERP's mail app when the sync has it, and for a Gmail mailbox the mail in Gmail. A failed read leaves only the
     * Gmail link.
     */
    private List<Hit> placed(List<Hit> hits, List<InboxMailboxEntity> boxes) {
        if (hits.isEmpty()) return hits;
        Map<Long, InboxMailboxEntity> byId = new HashMap<>();
        for (InboxMailboxEntity box : boxes) byId.put(box.id, box);
        Map<String, Object[]> local = new HashMap<>();
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                for (Hit hit : hits) {
                    InboxMessageEntity message = hit.mailId() != null ? InboxMessageEntity.findById(hit.mailId())
                            : InboxMessageEntity.<InboxMessageEntity>find("mailboxId = ?1 and remoteId = ?2",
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
            InboxMailboxEntity box = byId.get(hit.mailboxId());
            String gmailUrl = null;
            if (box != null && InboxMailboxEntity.GMAIL.equals(box.provider)) {
                String email = box.email;
                gmailUrl = "https://mail.google.com/mail/"
                        + (email == null || email.isBlank() ? "u/0/" : "?authuser=" + URLEncoder.encode(email.strip(), StandardCharsets.UTF_8))
                        + "#all/" + hit.messageId();
            }
            out.add(hit.withPlace(at == null ? hit.mailId() : (Long) at[0], at == null ? null : (String) at[1], gmailUrl));
        }
        return out;
    }

    /* ----------------------------------------------------------------- input */

    private Parsed parsed(Query query) {
        List<String> words = query.words() == null || query.words().isEmpty() ? List.of() : words(query.words());
        List<String> names = new ArrayList<>();
        if (query.names() != null) {
            for (String name : query.names()) {
                if (name == null || name.isBlank()) continue;
                if (names.size() >= MailNames.MAX_NAMES) break;
                names.add(clip(Normalizer.normalize(name, Normalizer.Form.NFC).strip(), MailNames.MAX_RAW));
            }
        }
        for (String word : words) if (names.size() < MailNames.MAX_NAMES * 2) names.add(word);
        List<String> refs = new ArrayList<>();
        if (query.refs() != null) {
            for (String ref : query.refs()) {
                if (ref == null || ref.isBlank()) continue;
                if (refs.size() >= MailNames.MAX_NAMES) break;
                refs.add(clip(Normalizer.normalize(ref, Normalizer.Form.NFC).strip(), MailNames.MAX_RAW));
            }
        }
        Long cents = null;
        if (query.amount() != null && !query.amount().isBlank()) {
            String text = query.amount().strip();
            if (!AMOUNT.matcher(text).matches()) throw refusal(400, "Het bedrag moet een getal zijn (punt als komma).");
            cents = cents(new BigDecimal(text));
            if (cents == 0) cents = null;
        }
        boolean legacy = (query.names() == null || query.names().isEmpty()) && refs.isEmpty() && cents == null;
        if (names.isEmpty() && refs.isEmpty() && cents == null) throw refusal(400, NOTHING);
        LocalDate day = day(query.day());
        int before = days(query.before(), DEFAULT_BEFORE, MAX_BEFORE);
        int after = days(query.after(), DEFAULT_AFTER, MAX_AFTER);
        boolean deep = query.deep() == null || query.deep().isBlank() || !"false".equalsIgnoreCase(query.deep().strip());
        return new Parsed(List.copyOf(names), List.copyOf(refs), cents, day, before, after, deep, legacy, words);
    }

    /** Euro to cents, sign dropped; more than two decimals or too large is refused. */
    static long cents(BigDecimal amount) {
        try {
            BigDecimal abs = amount.abs();
            if (abs.scale() > 2 && abs.stripTrailingZeros().scale() > 2) throw refusal(400, "Een bedrag heeft hoogstens twee decimalen.");
            if (abs.compareTo(new BigDecimal("1000000000")) >= 0) throw refusal(400, "Dat bedrag is te groot.");
            return abs.movePointRight(2).setScale(0, java.math.RoundingMode.UNNECESSARY).longValueExact();
        } catch (ArithmeticException invalid) {
            throw refusal(400, "Een bedrag heeft hoogstens twee decimalen.");
        }
    }

    /* ---------------------------------------------------------------- shared */

    static boolean signatureImage(String fileName) {
        return SIGNATURE_IMAGE.matcher(fileName == null ? "" : fileName.strip()).matches();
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
        return fileName(part.fileName(), type);
    }

    private static String fileName(String name, String type) {
        if (name != null && !name.isBlank()) return InboxService.fileName(name);
        String extension = switch (type == null ? "" : type) {
            case "application/pdf" -> ".pdf";
            case "image/jpeg" -> ".jpg";
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            case "image/gif" -> ".gif";
            case "image/heif" -> ".heif";
            case "image/heic" -> ".heic";
            default -> "";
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

    /* ------------------------------------------------------------------ file */

    /**
     * The bytes of one file a search could have listed (PDF or picture, at most 20 MB) of a mail in a connected Gmail
     * mailbox the caller may see; 404 otherwise. The type is the one the bytes show, else the mail's word as the inbox
     * download serves it.
     */
    public InboxService.Download file(String mailboxText, String messageId, String partId, String attachmentText) {
        if (attachmentText != null && !attachmentText.isBlank()) return storedFile(attachmentText);
        if ("mail".equals(partId)) return mailAsPdf(mailboxText, messageId);
        long mailboxId;
        try {
            mailboxId = Long.parseLong(mailboxText == null ? "" : mailboxText.strip());
        } catch (NumberFormatException invalid) {
            throw refusal(400, "Onbekend bestand.");
        }
        /* An empty part id is the mail itself: a scanner sends the PDF as the whole message. */
        if (messageId == null || !GMAIL_ID.matcher(messageId).matches()
                || partId == null || !(partId.isEmpty() || PART_ID.matcher(partId).matches())) {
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

    /** A stored mail's file by its id, as the inbox download serves it (visibility checked there); a PDF or a picture. */
    private InboxService.Download storedFile(String attachmentText) {
        long id;
        try {
            id = Long.parseLong(attachmentText.strip());
        } catch (NumberFormatException invalid) {
            throw refusal(400, "Onbekend bestand.");
        }
        InboxService.Download file;
        try {
            file = inbox.attachment(id);
        } catch (be.enrosed.shared.NotFoundException gone) {
            throw refusal(404, FILE_GONE);
        } catch (InboxRefusal busy) {
            throw refusal(502, FILE_FAILED);
        }
        byte[] bytes = file.bytes();
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_FILE_BYTES) throw refusal(404, FILE_GONE);
        return new InboxService.Download(bytes, file.fileName(), servedType(bytes, file.mimeType()));
    }

    /**
     * A mail that is its own receipt, as a plain PDF made here from its text (MailAsPdf): from, to, date, subject, body;
     * no HTML, no pictures, nothing fetched but the mail. Only a mail of a mailbox the caller may see. A stored mail
     * whose text was never read (headers only, mail of before the connection) has its conversation read first, as
     * opening it does; a mail only Gmail has (found by "Verder zoeken in Gmail") is read from Gmail.
     */
    private InboxService.Download mailAsPdf(String mailboxText, String messageId) {
        long mailboxId;
        try {
            mailboxId = Long.parseLong(mailboxText == null ? "" : mailboxText.strip());
        } catch (NumberFormatException invalid) {
            throw refusal(400, "Onbekend bestand.");
        }
        if (messageId == null || messageId.isBlank() || messageId.length() > 64) throw refusal(400, "Onbekend bestand.");
        String me = inbox.me();
        String remote = messageId.strip();
        InboxMailboxEntity box = QuarkusTransaction.requiringNew().call(() -> {
            InboxMailboxEntity found = InboxMailboxEntity.findById(mailboxId);
            return found == null || !InboxService.visibleTo(found, me) ? null : found;
        });
        if (box == null) throw refusal(404, FILE_GONE);
        MailText text = storedText(mailboxId, remote);
        if (text != null && !text.bodyRead() && text.threadId() != null && text.threadRemoteId() != null
                && InboxMailboxEntity.CONNECTED.equals(box.status)) {
            try {
                if (chats.readConversation(box, text.threadId(), text.threadRemoteId())) {
                    MailText again = storedText(mailboxId, remote);
                    if (again != null) text = again;
                }
            } catch (RuntimeException failure) {
                LOG.warnf("Mail invoices: a conversation of mailbox %d not read (%s)", box.id, failure.getClass().getSimpleName());
            }
        }
        if (text == null && InboxMailboxEntity.GMAIL.equals(box.provider) && InboxMailboxEntity.CONNECTED.equals(box.status)
                && config.googleConfigured() && GMAIL_ID.matcher(remote).matches()) {
            try {
                GmailProvider.FoundMail found = gmail.foundMail(box, remote);
                if (found != null) {
                    String body = found.text() != null && !found.text().isBlank() ? found.text() : found.snippet();
                    text = new MailText(found.from(), "", found.sentAt(), found.subject(), body == null ? null : clip(body, BODY_CHARS),
                            true, null, null);
                }
            } catch (GmailException failure) {
                providers.failed(box.id, failure);
                if (failure.code() == GmailException.Code.RATE_LIMITED) throw refusal(429, WAIT);
                if (failure.code() != GmailException.Code.NOT_FOUND && failure.status() != 400) {
                    LOG.warnf("Mail invoices: a mail of mailbox %d not read (%s)", box.id, failure.describe());
                    throw refusal(502, FILE_FAILED);
                }
            }
        }
        if (text == null) throw refusal(404, FILE_GONE);
        byte[] pdf = MailAsPdf.of(text.from(), text.to(), text.sentAt(), text.subject(), text.body());
        return new InboxService.Download(pdf, mailFileName(text.subject()), "application/pdf");
    }

    /** A mail's text for its PDF; bodyRead: its text was read from the mailbox once. */
    private record MailText(String from, String to, Instant sentAt, String subject, String body, boolean bodyRead,
                            Long threadId, String threadRemoteId) {}

    private MailText storedText(long mailboxId, String remoteId) {
        return QuarkusTransaction.requiringNew().call(() -> {
            InboxMessageEntity message = InboxMessageEntity.<InboxMessageEntity>find("mailboxId = ?1 and remoteId = ?2",
                    mailboxId, remoteId).firstResult();
            if (message == null) return null;
            String from = message.fromName == null || message.fromName.isBlank() ? message.fromEmail
                    : message.fromName + " <" + message.fromEmail + ">";
            List<String> to = new ArrayList<>();
            for (RemoteMail.Address address : MailAddresses.fromJson(json, message.toJson)) {
                to.add(address.name() == null || address.name().isBlank() ? address.email() : address.name() + " <" + address.email() + ">");
            }
            String body = message.bodyText != null && !message.bodyText.isBlank() ? message.bodyText : message.snippet;
            InboxThreadEntity thread = message.threadId == null ? null : InboxThreadEntity.findById(message.threadId);
            return new MailText(from, String.join(", ", to), message.sentAt, message.subject, body, message.bodyFetchedAt != null,
                    message.threadId, thread == null ? null : thread.remoteId);
        });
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
