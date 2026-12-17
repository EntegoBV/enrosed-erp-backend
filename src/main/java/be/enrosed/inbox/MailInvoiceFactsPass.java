package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailClient;
import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.inbox.gmail.GmailProvider;
import be.enrosed.sourcing.tracking.bill.BillText;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Factuur zoeken in je mail (2026-12-17): the PDFs of incoming mail read once on this server, without AI, so a payment
 * finds its invoice by its amount, number or IBAN (MailInvoiceFacts; table inbox_invoice_fact). Every minute at most
 * 15 files, newest first, one after the other (the bytes of one file at a time, dropped after reading): PDFs of at most
 * 8 MB of a mail of the last 200 days that MailSort calls a bill or whose subject or file name holds an invoice word.
 * Gmail is asked with the sync's patience; a mailbox that waits out a failed sync, or that Google asks to wait, is
 * left for a later minute. A file without text (a scan) or that cannot be read gets its status and is not tried again.
 * Review fixes (2026-12-17): one odd file never stops the pass. A file whose reading throws, or that Google refuses on
 * its own (a 403 about one attachment, another 4xx), is stored FAILED and the next one is read; only failures of the
 * whole mailbox (the grant, a limit) rest it for the minute at once. A 5xx or an exception while fetching (STUCK)
 * tries the next file of that mailbox: when that one reads, the first file was the trouble and is stored FAILED; when
 * it is stuck too, Google is down, the mailbox rests and nothing is stored.
 * The search reads a few more on the spot (readNow). The log holds counts and milliseconds only.
 * Off with enrosed.inbox.invoice-facts.enabled=false.
 */
@ApplicationScoped
public class MailInvoiceFactsPass {
    private static final Logger LOG = Logger.getLogger(MailInvoiceFactsPass.class);
    static final int PER_MINUTE = 15;
    static final long MAX_BYTES = 8L * 1024 * 1024;
    static final int DAYS = 200;
    static final String INVOICE_SQL = invoiceSql();

    private final EntityManager em;
    private final InboxProviders providers;
    private final GmailProvider gmail;

    @ConfigProperty(name = "enrosed.inbox.invoice-facts.enabled", defaultValue = "true") boolean enabled;

    public MailInvoiceFactsPass(EntityManager em, InboxProviders providers, GmailProvider gmail) {
        this.em = em;
        this.providers = providers;
        this.gmail = gmail;
    }

    /** One stored PDF to read. */
    record Need(long attachmentId, long mailboxId, String remoteId) {}

    @Scheduled(identity = "inbox-invoice-facts", every = "60s", delayed = "120s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (!enabled) return;
        long started = System.nanoTime();
        int read = 0;
        int other = 0;
        int waiting = 0;
        try {
            List<Need> needs = QuarkusTransaction.requiringNew().call(this::needs);
            Set<Long> resting = new HashSet<>();
            java.util.Map<Long, Long> stuck = new java.util.HashMap<>();
            for (Need need : needs) {
                if (resting.contains(need.mailboxId())) continue;
                Outcome outcome;
                try {
                    outcome = read(need, GmailClient.Caller.TICK).outcome();
                } catch (RuntimeException | StackOverflowError failure) {
                    /* Not this file's bytes (they are caught in read()): the database, most likely. The next file. */
                    LOG.warnf("Mail invoices: a file not read (%s)", failure.getClass().getSimpleName());
                    other++;
                    continue;
                }
                /* One file that fails while the next one reads is the file's own trouble; two in a row are Google's. */
                if (outcome == Outcome.STUCK) {
                    if (stuck.putIfAbsent(need.mailboxId(), need.attachmentId()) != null) {
                        waiting++;
                        resting.add(need.mailboxId());
                    }
                    continue;
                }
                Long alone = outcome == Outcome.WAIT ? null : stuck.remove(need.mailboxId());
                if (alone != null) {
                    store(alone, InboxInvoiceFactEntity.FAILED, null);
                    other++;
                }
                switch (outcome) {
                    case READ -> read++;
                    case WAIT -> {
                        waiting++;
                        resting.add(need.mailboxId());
                    }
                    default -> other++;
                }
            }
        } catch (RuntimeException failure) {
            LOG.warnf("Mail invoices: facts not read for now (%s)", failure.getClass().getSimpleName());
        }
        if (read + other + waiting > 0) {
            LOG.infof("Mail invoices: %d file(s) read, %d without facts, %d mailbox(es) waiting, in %d ms", read, other,
                    waiting, Duration.ofNanos(System.nanoTime() - started).toMillis());
        }
    }

    /** Up to 15 PDFs never read, newest mail first, of mailboxes that can be read now. */
    @SuppressWarnings("unchecked")
    List<Need> needs() {
        List<Object[]> rows = em.createNativeQuery("select a.id, m.mailbox_id, m.remote_id from inbox_attachment a"
                        + " join inbox_message m on m.id = a.message_id join inbox_mailbox x on x.id = m.mailbox_id"
                        + " left join inbox_invoice_fact f on f.attachment_id = a.id"
                        + " where f.attachment_id is null and m.direction = 'IN' and m.sent_at >= :since"
                        + " and a.size_bytes > 0 and a.size_bytes <= :most and " + PDF_SQL
                        + " and (" + INVOICE_SQL + ")"
                        + " and x.status = 'CONNECTED' and (x.sync_retry_at is null or x.sync_retry_at <= :now)"
                        + " order by m.sent_at desc, a.id")
                .setParameter("since", Instant.now().minus(Duration.ofDays(DAYS)))
                .setParameter("most", MAX_BYTES)
                .setParameter("now", Instant.now())
                .setMaxResults(PER_MINUTE).getResultList();
        List<Need> needs = new ArrayList<>();
        for (Object[] row : rows) needs.add(new Need(MailBills.number(row[0]), MailBills.number(row[1]), (String) row[2]));
        return needs;
    }

    static final String PDF_SQL = "(lower(a.mime_type) in ('application/pdf', 'application/x-pdf', 'application/acrobat')"
            + " or (lower(a.file_name) like '%.pdf' and lower(a.mime_type) in ('application/octet-stream', 'application/x-download',"
            + " 'application/force-download', 'binary/octet-stream')))";

    /** A bill by MailSort, or an invoice word in the subject or the file name (the words of MailInvoiceSearch). */
    private static String invoiceSql() {
        List<String> words = List.of("factuur", "invoice", "facture", "rechnung", "receipt", "kwitantie", "ontvangstbewijs",
                "rekening", "bestelling", "order", "nota", "quittung", "betaalbewijs", "credit", "abrechnung");
        StringBuilder sql = new StringBuilder("coalesce(m.bill, 0) > 0");
        for (String word : words) {
            sql.append(" or lower(coalesce(m.subject, '')) like '%").append(word).append("%'")
                    .append(" or lower(a.file_name) like '%").append(word).append("%'");
        }
        return sql.toString();
    }

    /** STUCK: a 5xx or an exception while fetching; the file or Google, the next file tells (tick). */
    enum Outcome { READ, EMPTY, FAILED, GONE, WAIT, STUCK }

    /** What reading one file came to; facts only for READ. */
    record Read(Outcome outcome, MailInvoiceFacts.Facts facts) {}

    /**
     * Reads one stored PDF and stores what it holds; WAIT: Google asked to wait or the mailbox cannot be read now
     * (nothing stored, tried again later); STUCK: a 5xx or an exception while fetching (nothing stored).
     */
    Read read(Need need, GmailClient.Caller caller) {
        record Found(InboxMailboxEntity mailbox, InboxAttachmentEntity attachment) {}
        Found found = QuarkusTransaction.requiringNew().call(() -> {
            InboxAttachmentEntity attachment = InboxAttachmentEntity.findById(need.attachmentId());
            InboxMailboxEntity mailbox = InboxMailboxEntity.findById(need.mailboxId());
            return attachment == null || mailbox == null ? null : new Found(mailbox, attachment);
        });
        if (found == null) return new Read(Outcome.GONE, null);
        if (found.attachment().sizeBytes > MAX_BYTES) return store(need.attachmentId(), InboxInvoiceFactEntity.FAILED, null);
        byte[] bytes;
        try {
            bytes = found.mailbox().isDemo() || caller == GmailClient.Caller.PERSON
                    ? providers.of(found.mailbox()).attachment(found.mailbox(), need.remoteId(), found.attachment())
                    : gmail.attachmentInBackground(found.mailbox(), need.remoteId(), found.attachment());
        } catch (GmailException failure) {
            if (failure.code() == GmailException.Code.NOT_FOUND) return store(need.attachmentId(), InboxInvoiceFactEntity.GONE, null);
            /* Only a failure of the whole mailbox rests it; one refused or broken file is given up, the next is read. */
            if (!failure.stopsTick()) return store(need.attachmentId(), InboxInvoiceFactEntity.FAILED, null);
            providers.failed(found.mailbox().id, failure);
            return new Read(failure.code() == GmailException.Code.UNAVAILABLE ? Outcome.STUCK : Outcome.WAIT, null);
        } catch (RuntimeException failure) {
            return new Read(Outcome.STUCK, null);
        }
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) return store(need.attachmentId(), InboxInvoiceFactEntity.FAILED, null);
        MailInvoiceFacts.Facts facts = safeFactsOf(bytes);
        bytes = null;
        if (facts == null) return store(need.attachmentId(), InboxInvoiceFactEntity.FAILED, null);
        if (facts.isEmpty() && facts.total() == null) return store(need.attachmentId(), InboxInvoiceFactEntity.EMPTY, null);
        return store(need.attachmentId(), InboxInvoiceFactEntity.READ, facts);
    }

    /** The facts of a PDF's bytes; an empty set for a scan; null for a file that is no readable PDF. */
    static MailInvoiceFacts.Facts factsOf(byte[] bytes) {
        if (bytes == null || bytes.length < 5 || bytes[0] != '%' || bytes[1] != 'P') return null;
        List<BillText.Line> lines = BillText.read(bytes);
        if (lines.isEmpty()) return MailInvoiceFacts.Facts.NONE;
        return MailInvoiceFacts.of(BillText.flat(lines));
    }

    /** factsOf, with any failure of an odd file (a text the parsers trip on, very deep nesting) as null: FAILED. */
    static MailInvoiceFacts.Facts safeFactsOf(byte[] bytes) {
        try {
            return factsOf(bytes);
        } catch (RuntimeException | StackOverflowError | OutOfMemoryError failure) {
            LOG.warnf("Mail invoices: a file could not be read (%s)", failure.getClass().getSimpleName());
            return null;
        }
    }

    /** Stores a file's facts once (a second reader of the same file keeps the first row). */
    Read store(long attachmentId, String status, MailInvoiceFacts.Facts facts) {
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                if (InboxInvoiceFactEntity.findById(attachmentId) != null) return;
                if (InboxAttachmentEntity.findById(attachmentId) == null) return;
                InboxInvoiceFactEntity row = new InboxInvoiceFactEntity();
                row.attachmentId = attachmentId;
                row.status = status;
                row.readAt = Instant.now();
                if (facts != null) {
                    row.amounts = MailInvoiceFacts.amountsColumn(facts.amounts());
                    row.numbers = MailInvoiceFacts.column(facts.numbers(), MailInvoiceFacts.MAX_COLUMN);
                    row.ibans = MailInvoiceFacts.column(facts.ibans(), MailInvoiceFacts.MAX_IBANS);
                    row.vatNumbers = MailInvoiceFacts.column(facts.vatNumbers(), MailInvoiceFacts.MAX_VAT);
                    row.totalAmount = facts.total() == null ? null : BigDecimal.valueOf(facts.total(), 2);
                }
                row.persist();
            });
        } catch (RuntimeException raced) {
            /* Another reader stored it meanwhile, or the mail went: either way nothing to keep. */
        }
        return switch (status) {
            case InboxInvoiceFactEntity.READ -> new Read(Outcome.READ, facts);
            case InboxInvoiceFactEntity.EMPTY -> new Read(Outcome.EMPTY, null);
            case InboxInvoiceFactEntity.GONE -> new Read(Outcome.GONE, null);
            default -> new Read(Outcome.FAILED, null);
        };
    }

    /** The facts as stored, for the search (null for a row that is not READ). */
    static MailInvoiceFacts.Facts stored(String status, String amounts, String numbers, String ibans, Object total) {
        if (!InboxInvoiceFactEntity.READ.equals(status)) return null;
        Long cents = null;
        if (total instanceof BigDecimal decimal) cents = decimal.movePointRight(2).longValue();
        else if (total instanceof Number number) cents = Math.round(number.doubleValue() * 100);
        return new MailInvoiceFacts.Facts(MailInvoiceFacts.amountsOf(amounts), MailInvoiceFacts.valuesOf(numbers),
                MailInvoiceFacts.valuesOf(ibans), Set.of(), cents);
    }
}
