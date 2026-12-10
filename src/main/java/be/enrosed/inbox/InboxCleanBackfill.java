package be.enrosed.inbox;

import be.enrosed.shared.BusinessRuleException;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Round 9 (be-build.md 12.1): the clean pass. Splits stored bodies again with MailChain, newest first, from the stored
 * columns only (no Gmail call): the HTML without our marks, the text as body_text and quoted_text joined. On by default
 * since the release (INBOX_CLEAN_BACKFILL, 2026-12-10: the mail stored before a deploy, and what the old instance
 * stores during the switch, gets the split as well; the variable false stops it where it is), at most
 * INBOX_CLEAN_BACKFILL_BATCH rows a minute and 20 MB of HTML a batch, each batch its own transaction. A look that finds
 * nothing waiting makes the next look wait IDLE_PAUSE instead of a minute; a look that finds work brings it back to
 * every minute. Bodies never read from Gmail are not touched (the new code splits them when someone opens them).
 *
 * A row the "nothing lost" check refuses keeps its old columns and becomes WHOLE (own text = the whole mail). A batch
 * that fails is done row by row: a row whose split itself throws (SplitFailed: the split, its new columns, the
 * matching of its conversation, the row's words) is kept whole as it was, for good; a row the database or the
 * transaction did not take (a lock, a lost connection, a time-out, the application stopping) is left exactly as it was
 * and waits for the next run. A kept Dutch translation goes only when the new own words differ from the words it was
 * made from by more than the signature and footer the split took off (CleanStore.translationStays): then it was made
 * from the chain too, or misses words; a mail that went out keeps it (the writer's own Dutch). Per conversation
 * touched: the parts are matched again and the row's words recomputed; its updated_at moves once. In a batch of the
 * pass each conversation is written as soon as it is done and leaves memory (be-final): a batch holds the mails of
 * one conversation at a time, however long its chains.
 *
 * Version 4 (2026-12-10, broken letters): before a row is split again, its stored text columns are repaired where they
 * hold UTF-8 read as a single-byte charset (CleanStore.repair, MailCharset), and a repaired row keeps the repaired
 * columns also when it is kept whole. The log says per batch "N split again, M kept whole, R repaired, K waiting"; a
 * mail kept whole is logged per mail at DEBUG only, and per batch at most five of them as the shape of the line the
 * check could not place and their mail programs' marks (MailChain.shape, MailChain.clients: never a letter or digit of
 * a mail).
 */
@ApplicationScoped
public class InboxCleanBackfill {
    private static final Logger LOG = Logger.getLogger(InboxCleanBackfill.class);
    /** The HTML a batch takes at most, together, in bytes as stored. */
    private static final long MAX_HTML_BYTES = 20L * 1024 * 1024;
    private static final int DRY_MAX = 200;
    private static final int START_SAMPLE = 50;
    /**
     * After a look that found nothing waiting the next look comes this much later instead of a minute later (the
     * scheduler still ticks every minute; the idle ticks cost nothing). Short enough that a mail the old instance stores
     * during a deploy's switch is still split the same half hour.
     */
    static final Duration IDLE_PAUSE = Duration.ofMinutes(30);
    /** Row by row, a run ends after this many rows in a row that the database did not take: it is away or going. */
    private static final int WAITS_IN_A_ROW = 3;
    private static final String WAITING = " from inbox_message where body_fetched_at is not null and (chain_v is null or chain_v < "
            + MailChain.VERSION + ")";

    private final InboxConfig config;
    private final EntityManager em;
    private final ThreadStore store;
    private final CleanStore clean;

    /** When the pass looks again (null: at the next tick); set by a look that found nothing waiting. */
    private volatile Instant nextLook;
    /** The last look found nothing waiting (the pause is logged once, when it begins). */
    private volatile boolean idle;
    /**
     * UX round (2026-12-10, be-contract.md 13.6): the row words of the conversations whose newest mail is ours are made
     * again once, so they keep their greeting (MailChain.preview keep). Off unless ENROSED_INBOX_CLEAN_OUT_PREVIEWS=true,
     * and only while the clean pass itself runs (INBOX_CLEAN_BACKFILL); production only on Emre's go. New stores write
     * the new words without it.
     */
    @ConfigProperty(name = "enrosed.inbox.clean.out-previews", defaultValue = "false") boolean outPreviews;
    /** This process went through every such conversation (the pass runs once per start while the switch is on). */
    private volatile boolean outPreviewsDone;
    /** The conversation id the pass of our own rows goes on after. */
    private volatile long outPreviewsAfter;

    /** The first look of this process says that the pass is on and how many bodies wait. */
    private final AtomicBoolean announced = new AtomicBoolean();
    /** The application is stopping: the pass takes no further row; what it did not take waits for the next start. */
    private volatile boolean stopping;

    public InboxCleanBackfill(InboxConfig config, EntityManager em, ThreadStore store, CleanStore clean) {
        this.config = config;
        this.em = em;
        this.store = store;
        this.clean = clean;
    }

    /** What a pass did: rows split again, rows still waiting. */
    public record Done(int done, long left) {}

    /** At most this many kept-whole mails per batch are logged with the shape of their first line not placed. */
    private static final int SHAPES_PER_BATCH = 5;

    /** What one batch did, for its log line (version 4): rows split, rows kept whole, rows repaired, up to 5 shapes. */
    static final class Tally {
        int split;
        int whole;
        int repaired;
        final List<String> shapes = new ArrayList<>();

        void add(Tally other) {
            split += other.split;
            whole += other.whole;
            repaired += other.repaired;
            for (String shape : other.shapes) if (shapes.size() < SHAPES_PER_BATCH) shapes.add(shape);
        }
    }

    /** One row of a dry run: numbers only, never text. */
    public record DryRow(long id, String stateBefore, String stateAfter, int ownCharsBefore, int ownCharsAfter,
                         int quotedChars, int parts, int matched, int signatureChars, int footerChars, boolean lossless) {}

    /** A dry run: the newest rows that wait, as the pass would split them, and the totals. */
    public record DryRun(int rows, long waiting, Map<String, Integer> states, int lossless, int parts, int matched,
                         int signatures, int footers, List<DryRow> items) {}

    /* ================================================================== the pass */

    @Scheduled(identity = "inbox-clean-backfill", every = "60s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (stopping || !config.cleanEnabled() || !config.cleanBackfill()) return;
        if (outPreviews && !outPreviewsDone) outPreviews();
        if (announced.compareAndSet(false, true)) announce();
        Instant next = nextLook;
        if (next != null && Instant.now().isBefore(next)) return;
        try {
            /* run() logs one line per batch. */
            run(config.cleanBackfillBatch());
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox clean pass stopped for now (%s)", reason(failure));
        }
    }

    /** The first look's line: the pass is on, and how many stored bodies wait for this version of the splitter. */
    private void announce() {
        try {
            long waiting = QuarkusTransaction.requiringNew().call(this::left);
            LOG.infof("Inbox clean pass on (INBOX_CLEAN_BACKFILL): %d stored bodies wait to be split again by version %d,"
                    + " up to %d a minute, newest first", waiting, MailChain.VERSION, config.cleanBackfillBatch());
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox clean pass on (INBOX_CLEAN_BACKFILL); the bodies that wait could not be counted (%s)",
                    reason(failure));
        }
    }

    /**
     * The row words of the conversations whose newest mail is ours, a batch per transaction in the order of their ids,
     * written only where they change (and then updated_at moves, so open lists read the row again). Never stops the
     * clean pass: a batch that fails is logged and tried again at the next tick.
     */
    void outPreviews() {
        int batch = config.cleanBackfillBatch();
        int changed = 0;
        int seen = 0;
        try {
            while (!stopping) {
                long after = outPreviewsAfter;
                int[] step = QuarkusTransaction.requiringNew().call(() -> outPreviewBatch(after, batch));
                seen += step[0];
                changed += step[1];
                if (step[0] < batch) {
                    outPreviewsDone = true;
                    break;
                }
            }
            LOG.infof("Inbox clean pass, our own rows (ENROSED_INBOX_CLEAN_OUT_PREVIEWS): %d conversations whose newest mail"
                    + " is ours read, %d rows got their greeting back%s", seen, changed, outPreviewsDone ? "; done" : "");
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox clean pass, our own rows: stopped for now after %d (%s)", seen, reason(failure));
        }
    }

    /** One batch: {conversations read, rows changed}; moves outPreviewsAfter past what it read. */
    private int[] outPreviewBatch(long after, int size) {
        List<InboxThreadEntity> threads = InboxThreadEntity.<InboxThreadEntity>find(
                "lastDirection = ?1 and id > ?2 order by id", InboxMessageEntity.OUT, after).page(0, size).list();
        int changed = 0;
        Instant now = Instant.now();
        for (InboxThreadEntity thread : threads) {
            List<InboxMessageEntity> newest = InboxMessageEntity.<InboxMessageEntity>find("threadId = ?1 order by sentAt desc, id desc",
                    thread.id).page(0, 1).list();
            if (newest.isEmpty() || !InboxMessageEntity.OUT.equals(newest.get(0).direction)) continue;
            InboxMessageEntity mail = newest.get(0);
            ChatClean.Words words = ChatClean.words(mail, thread.subject, () -> ChatClean.fileNames(mail.id));
            if (words.text().equals(thread.preview) && words.kind().equals(thread.previewKind)) continue;
            thread.preview = words.text();
            thread.previewKind = words.kind();
            thread.updatedAt = now;
            changed++;
        }
        if (!threads.isEmpty()) outPreviewsAfter = threads.get(threads.size() - 1).id;
        return new int[] {threads.size(), changed};
    }

    void onStop(@Observes ShutdownEvent event) {
        stopping = true;
    }

    /** Splits up to limit stored bodies again, newest first, a batch per transaction. By hand: InboxMaintenanceResource. */
    public Done run(int limit) {
        if (!config.cleanEnabled()) throw new BusinessRuleException("De opschoning van mails staat uit (INBOX_CLEAN_ENABLED).");
        int done = 0;
        int batch = config.cleanBackfillBatch();
        boolean found = false;
        while (done < limit && !stopping) {
            int size = Math.min(batch, limit - done);
            List<Long> ids = QuarkusTransaction.requiringNew().call(() -> waiting(size));
            if (ids.isEmpty()) break;
            found = true;
            Tally tally = new Tally();
            Step step = batch(ids, tally);
            done += step.done();
            log(tally);
            if (step.done() == 0 || step.halted()) break;
        }
        long left = QuarkusTransaction.requiringNew().call(this::left);
        /* A run by hand paces the scheduled pass as well (work found by hand brings it back to every minute). */
        if (config.cleanBackfill()) pace(found);
        return new Done(done, left);
    }

    /**
     * The pace of the scheduled pass after a look: nothing waiting, the next look after IDLE_PAUSE (logged when the
     * pause begins); work found, every minute again (logged when a pause ends).
     */
    private void pace(boolean found) {
        if (found) {
            nextLook = null;
            if (idle) {
                LOG.infof("Inbox clean pass: stored bodies wait again for version %d; it looks every minute",
                        MailChain.VERSION);
            }
            idle = false;
            return;
        }
        nextLook = Instant.now().plus(IDLE_PAUSE);
        if (!idle) {
            LOG.infof("Inbox clean pass: nothing waits for version %d; the next look in %d minutes", MailChain.VERSION,
                    IDLE_PAUSE.toMinutes());
        }
        idle = true;
    }

    /** What one batch did: the rows written (split again or kept whole), and whether the run stops after it. */
    private record Step(int done, boolean halted) {}

    /** A batch's lines (version 4): its numbers, and the shapes of up to five mails it kept whole. */
    private void log(Tally tally) {
        String waiting;
        try {
            waiting = String.valueOf(QuarkusTransaction.requiringNew().call(this::left));
        } catch (RuntimeException failure) {
            waiting = "?";
        }
        LOG.infof("Inbox clean pass: %d split again, %d kept whole, %d repaired, %s waiting", tally.split, tally.whole,
                tally.repaired, waiting);
        if (!tally.shapes.isEmpty()) {
            LOG.infof("Inbox clean pass: kept whole, the first line the check could not place (shape only): %s",
                    String.join("; ", tally.shapes));
        }
    }

    /**
     * One batch in one transaction. When that fails, row by row, each row in its own transaction: a row whose split
     * throws is kept whole, for good (it would throw every time); a row that the database or the transaction did not
     * take keeps every column as it was and waits for the next run, and after WAITS_IN_A_ROW of those in a row the
     * run ends (the database is away, or the application is stopping).
     */
    private Step batch(List<Long> ids, Tally tally) {
        try {
            Tally all = new Tally();
            Step step = new Step(QuarkusTransaction.requiringNew().call(() -> splitAgain(ids, true, all)), false);
            tally.add(all);
            return step;
        } catch (RuntimeException failure) {
            /* One row can hold a batch up (its split throws, a lock on it, a value refused): row by row. */
            LOG.warnf("Inbox clean pass: a batch failed (%s); row by row", reason(failure));
        }
        int done = 0;
        int waits = 0;
        for (Long id : ids) {
            if (stopping) return new Step(done, true);
            RuntimeException failure;
            try {
                Tally row = new Tally();
                done += QuarkusTransaction.requiringNew().call(() -> splitAgain(List.of(id), true, row));
                tally.add(row);
                waits = 0;
                continue;
            } catch (RuntimeException rowFailure) {
                failure = rowFailure;
            }
            SplitFailed split = splitFailure(failure);
            if (split != null && !stopping) {
                LOG.warnf("Inbox clean pass: mail %d kept as it was (its split failed: %s)", id, reason(split.getCause()));
                try {
                    int kept = QuarkusTransaction.requiringNew().call(() -> keepWhole(id));
                    done += kept;
                    tally.whole += kept;
                    waits = 0;
                    continue;
                } catch (RuntimeException notKept) {
                    failure = notKept;
                }
            }
            /* Nothing of this row was written: it waits for the next run. */
            LOG.warnf("Inbox clean pass: mail %d waits for the next run (%s)", id, reason(failure));
            if (++waits >= WAITS_IN_A_ROW) return new Step(done, true);
        }
        return new Step(done, false);
    }

    /**
     * The ids of the newest rows that wait, at most max and at most 20 MB of HTML together. The size is octet_length
     * (be-final, review WAITING-DETOAST): PostgreSQL reads it from the stored value's header, where length() of a text
     * in a UTF8 database unpacks every waiting body before the sort.
     */
    @SuppressWarnings("unchecked")
    private List<Long> waiting(int max) {
        List<Long> ids = new ArrayList<>();
        long bytes = 0;
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select id, coalesce(octet_length(body_html), 0)" + WAITING
                + " order by sent_at desc, id desc").setMaxResults(max).getResultList()) {
            long size = ((Number) row[1]).longValue();
            if (!ids.isEmpty() && bytes + size > MAX_HTML_BYTES) break;
            ids.add(((Number) row[0]).longValue());
            bytes += size;
        }
        return ids;
    }

    /**
     * A row whose split throws: its old columns stay, it reads WHOLE (its body text and quoted text as its own words)
     * and no pass of this version takes it up again. Only a row that still waits (a row split meanwhile by another
     * writer keeps that split). One statement both databases know.
     */
    private int keepWhole(long id) {
        return em.createNativeQuery("update inbox_message set chain_state = 'WHOLE', chain_v = :version, chain_at = :now,"
                        + " chain_json = '[]', chain_loose = false, signature_text = null, footer_text = null,"
                        + " own_text = case when quoted_text is null then body_text else body_text || :gap || quoted_text end"
                        + " where id = :id and (chain_v is null or chain_v < :version)")
                .setParameter("version", MailChain.VERSION).setParameter("now", Instant.now()).setParameter("gap", "\n\n")
                .setParameter("id", id).executeUpdate();
    }

    private long left() {
        return ((Number) em.createNativeQuery("select count(*)" + WAITING).getSingleResult()).longValue();
    }

    /**
     * Round 9 fix (EE-2): these stored mails split again now, inside the caller's transaction, with the parts matched
     * and the rows' words of their conversations made again (POST /chat/scope: a sender's mail that is a person's mail
     * again after a rule was taken away). Nothing is called outside the database.
     */
    int splitAgainNow(List<Long> ids) {
        if (ids == null || ids.isEmpty() || !config.cleanEnabled()) return 0;
        return splitAgain(ids, false, new Tally());
    }

    /**
     * The rows split again in the current transaction. The database's part (reading the rows, writing them, the
     * look-ups of the matching) and the pass's own part (the split, the new columns, the matching, the row's words:
     * work on stored values only) are kept apart, so a failure says whose it is: the own part throws SplitFailed, the
     * database's part its own exception (a lock, a lost connection, a refused value, the transaction).
     *
     * passOwn (be-final, review BATCH-MEMORY-UNBOUNDED): the transaction is the pass's own (a batch, or one row of it).
     * Each conversation is then written as soon as its matching is done, and the persistence context is emptied: the
     * next one is read from the database, so a batch holds the mails of one conversation at a time (the matching loads
     * them whole, and an Outlook conversation grows with every answer). splitAgainNow runs inside a request's
     * transaction, whose entities stay as they are.
     */
    private int splitAgain(List<Long> ids, boolean passOwn, Tally tally) {
        Instant now = Instant.now();
        Set<Long> threads = new LinkedHashSet<>();
        Set<Long> fresh = new LinkedHashSet<>();
        int done = 0;
        for (Long id : ids) {
            InboxMessageEntity row = em.find(InboxMessageEntity.class, id);
            if (row == null || row.bodyFetchedAt == null) continue;
            computing(() -> resplit(row, now, tally));
            threads.add(row.threadId);
            fresh.add(row.id);
            done++;
        }
        if (threads.isEmpty()) return done;
        /* The new columns go to the database here, before the matching reads: whatever the database says about them
           is the database's failure, never the split's. */
        em.flush();
        ThreadStore.Own own = store.own();
        for (Long threadId : threads) {
            InboxThreadEntity thread = em.find(InboxThreadEntity.class, threadId);
            if (thread == null) continue;
            List<InboxMessageEntity> all = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", threadId);
            if (all.isEmpty()) continue;
            computing(() -> matchAgain(thread, all, own, fresh, now));
            if (passOwn) {
                /* The database's part: this conversation's changes go now, and its mails leave memory. */
                em.flush();
                em.clear();
            }
        }
        return done;
    }

    /** One row split again from its stored columns, its new columns set on it (in memory: no database call here). */
    private static void resplit(InboxMessageEntity row, Instant now, Tally tally) {
        /* What a kept translation was made of: the own words of a row an earlier splitter wrote (since round 9 Claude
           reads and translates ownText), else the body text (a row stored before round 9: round 7 translated it whole,
           signature included). CleanStore.translationStays decides; a mail sent with "Vertaal" keeps the writer's
           Dutch. Version 4: those words are compared repaired as well, so a repair alone (the same words, read right)
           takes no translation away. */
        String before = MailCharset.repair(row.chainV != null && row.ownText != null ? row.ownText : row.bodyText);
        /* Version 4: broken letters repaired first; a repaired row keeps the repaired columns, also when kept whole. */
        if (CleanStore.repair(row)) tally.repaired++;
        MailChain.Result result = split(row.bodyHtml, row.bodyText, row.quotedText, row.hasQuote, row.automated,
                row.subject, row.hasAttachments, row.fromName);
        if (result.problem() != null) {
            /* The check refused: the old columns stay, the mail is shown whole. */
            LOG.debugf("Inbox clean pass: mail %d kept whole (%s)", row.id, result.problem());
            tally.whole++;
            if (tally.shapes.size() < SHAPES_PER_BATCH) {
                tally.shapes.add("mail " + row.id + " " + result.problem() + " " + (result.missed() == null ? "-" : result.missed())
                        + " [" + MailChain.clients(row.bodyHtml) + "]");
            }
            row.ownText = ThreadStore.cut(result.ownText() == null ? "" : result.ownText(), ThreadStore.MAX_TEXT_CHARS);
            row.signatureText = null;
            row.footerText = null;
            row.chainJson = "[]";
            row.chainState = MailChain.State.WHOLE.name();
            row.chainV = MailChain.VERSION;
            row.chainAt = now;
            row.chainLoose = false;
            row.ownRich = result.rich();
        } else {
            CleanStore.write(row, result, now);
            tally.split++;
        }
        if (row.translationNl != null && !CleanStore.translationStays(row, before)) {
            row.translationNl = null;
            row.translationAt = null;
        }
        if (row.inReplyTo == null) {
            List<String> references = CleanStore.allIds(row.referencesHeader);
            if (!references.isEmpty()) row.inReplyTo = MailChain.fit(ThreadStore.cut(references.get(references.size() - 1), 998), 998);
        }
    }

    /** The parts of one conversation matched again and its row's words made again; the look-ups are the database's. */
    private void matchAgain(InboxThreadEntity thread, List<InboxMessageEntity> all, ThreadStore.Own own, Set<Long> fresh,
                            Instant now) {
        Map<Long, InboxMessageEntity> byId = new LinkedHashMap<>();
        List<CleanStore.Mail> mails = new ArrayList<>(all.size());
        for (InboxMessageEntity row : all) {
            byId.put(row.id, row);
            mails.add(CleanStore.Mail.of(row));
        }
        List<CleanStore.Outcome> outcomes = CleanStore.match(mails, ids -> database(() -> clean.byMessageId(ids)), own, fresh);
        for (CleanStore.Outcome outcome : outcomes) {
            InboxMessageEntity row = byId.get(outcome.id());
            if (row == null) continue;
            if (outcome.interleaved()) {
                CleanStore.interleave(row, now);
                continue;
            }
            row.chainJson = outcome.chainJson();
            row.chainLoose = outcome.loose();
        }
        InboxMessageEntity newest = all.get(all.size() - 1);
        ChatClean.Words words = ChatClean.words(newest, thread.subject,
                () -> database(() -> ChatClean.fileNames(newest.id)));
        thread.preview = words.text();
        thread.previewKind = words.kind();
        /* Version 4: Gmail's first words of the newest mail, as the row keeps them, repaired too. */
        String snippet = MailCharset.repair(thread.snippet);
        if (snippet != null && !snippet.equals(thread.snippet)) thread.snippet = snippet;
        /* Open screens read the conversation again. */
        thread.updatedAt = now;
    }

    /**
     * The pass's own work on stored values: whatever it throws is the split's failure (SplitFailed), and that row is
     * kept whole; a failure of a database call made inside it (marked by database()) stays the database's, as thrown.
     */
    private static void computing(Runnable work) {
        try {
            work.run();
        } catch (Database failure) {
            throw failure.thrown;
        } catch (RuntimeException | StackOverflowError failure) {
            throw new SplitFailed(failure);
        }
    }

    /** A database call made inside the pass's own work: its failure is marked as the database's. */
    private static <T> T database(Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException failure) {
            throw new Database(failure);
        }
    }

    /** The split of a row (or the matching of its conversation) threw: in a row of its own, the row is kept whole. */
    static final class SplitFailed extends RuntimeException {
        SplitFailed(Throwable cause) {
            super(cause.getClass().getSimpleName(), cause, false, false);
        }
    }

    /** A database call inside the pass's own work failed; carries the failure as it was thrown. */
    private static final class Database extends RuntimeException {
        private final RuntimeException thrown;

        Database(RuntimeException thrown) {
            super(thrown.getClass().getSimpleName(), thrown, false, false);
            this.thrown = thrown;
        }
    }

    /** The split's own failure among a failure's causes; null: the failure is the database's or the transaction's. */
    private static SplitFailed splitFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof SplitFailed split) return split;
        }
        return null;
    }

    /**
     * A failure for the log: its kind, the deepest cause's kind and a database's SQL state ("lock_not_available" is
     * 55P03); never its message, which may quote stored values.
     */
    static String reason(Throwable failure) {
        if (failure == null) return "unknown";
        Throwable deepest = failure;
        String state = null;
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            deepest = cause;
            if (state == null && cause instanceof SQLException sql && sql.getSQLState() != null) state = sql.getSQLState();
        }
        String kind = failure.getClass().getSimpleName();
        if (deepest != failure) kind += " (" + deepest.getClass().getSimpleName() + ")";
        return state == null ? kind : kind + ", SQL state " + state;
    }

    /**
     * One stored body split again (be-build.md 12.1 "Source"): the HTML with our marks taken off; the text as body_text
     * and quoted_text joined. A body whose old split folded only the HTML (has_quote without quoted_text) kept in
     * body_text either the whole plain part (round 7 did not see its quote: Outlook's header block, a newsletter's box)
     * or, for a mail without a plain part, the HTML's text without the fold. The first is the plain part, recognised by
     * holding the start of what the HTML folds; the second is no plain part, and the text is left to the HTML.
     */
    static MailChain.Result split(String bodyHtml, String bodyText, String quotedText, boolean hasQuote, boolean automated,
                                  String subject, boolean files) {
        return split(bodyHtml, bodyText, quotedText, hasQuote, automated, subject, files, null);
    }

    /** As above; sender: the display name of the mail's From (MailChain.split: an unmarked signature under no words). */
    static MailChain.Result split(String bodyHtml, String bodyText, String quotedText, boolean hasQuote, boolean automated,
                                  String subject, boolean files, String sender) {
        String html = MailChain.unmarked(bodyHtml);
        String plain = quotedText == null && hasQuote
                ? (MailChain.holdsFolded(bodyHtml, bodyText) ? bodyText : null)
                : CleanStore.join(bodyText, quotedText);
        return MailChain.split(html, plain, automated, subject, files, sender);
    }

    /* ================================================================== the dry run */

    /** The newest n rows that wait (at most 200), split as the pass would, without writing: numbers only. */
    public DryRun dry(int n) {
        int size = Math.max(1, Math.min(n, DRY_MAX));
        return QuarkusTransaction.requiringNew().call(() -> dryIn(size));
    }

    @SuppressWarnings("unchecked")
    private DryRun dryIn(int size) {
        List<Long> ids = new ArrayList<>();
        for (Object id : em.createNativeQuery("select id" + WAITING + " order by sent_at desc, id desc").setMaxResults(size)
                .getResultList()) ids.add(((Number) (id instanceof Object[] array ? array[0] : id)).longValue());
        long waiting = left();
        ThreadStore.Own own = ids.isEmpty() ? null : store.own();
        List<DryRow> items = new ArrayList<>();
        Map<String, Integer> states = new LinkedHashMap<>();
        int lossless = 0, parts = 0, matched = 0, signatures = 0, footers = 0;
        for (Long id : ids) {
            List<Object[]> found = em.createQuery("select m.id, m.threadId, m.bodyHtml, m.bodyText, m.quotedText, m.hasQuote,"
                    + " m.automated, m.subject, m.hasAttachments, m.chainState, m.ownText, m.fromName from InboxMessageEntity m"
                    + " where m.id = :id", Object[].class).setParameter("id", id).getResultList();
            if (found.isEmpty()) continue;
            Object[] row = found.get(0);
            /* Version 4: split as the pass would, after the repair of broken letters. */
            String bodyText = MailCharset.repair((String) row[3]);
            String ownBefore = row[10] != null ? (String) row[10] : bodyText;
            MailChain.Result result = split(MailCharset.repairHtml((String) row[2]), bodyText, MailCharset.repair((String) row[4]),
                    Boolean.TRUE.equals(row[5]), Boolean.TRUE.equals(row[6]), (String) row[7], Boolean.TRUE.equals(row[8]),
                    (String) row[11]);
            int hits = result.parts().isEmpty() ? 0 : matchedCount(id, (Long) row[1], result, own);
            boolean fine = result.problem() == null;
            String after = fine ? result.state().name() : MailChain.State.WHOLE.name();
            items.add(new DryRow(id, (String) row[9], after, length(ownBefore), length(result.ownText()),
                    length(result.quotedText()), result.parts().size(), hits, length(result.signatureText()),
                    length(result.footerText()), fine));
            states.merge(after, 1, Integer::sum);
            if (fine) lossless++;
            parts += result.parts().size();
            matched += hits;
            if (result.signatureText() != null) signatures++;
            if (result.footerText() != null) footers++;
        }
        return new DryRun(items.size(), waiting, states, lossless, parts, matched, signatures, footers, items);
    }

    /** How many parts of a planned split would be matched to stored mails (read only). */
    private int matchedCount(long id, long threadId, MailChain.Result result, ThreadStore.Own own) {
        List<CleanStore.Mail> mails = new ArrayList<>();
        CleanStore.Mail carrier = null;
        for (Object[] row : em.createQuery("select m.id, m.threadId, m.mailboxId, m.rfcMessageId, m.inReplyTo,"
                        + " m.referencesHeader, m.fromEmail, m.fromName, m.direction, m.sentAt, m.ownText, m.bodyText,"
                        + " m.quotedText, m.signatureText, m.footerText, m.snippet, m.bodyFetchedAt"
                        + " from InboxMessageEntity m where m.threadId = :thread", Object[].class)
                .setParameter("thread", threadId).getResultList()) {
            CleanStore.Mail mail = CleanStore.Mail.of(row);
            if (mail.id() == id) {
                String inReplyTo = mail.inReplyTo();
                if (inReplyTo == null) {
                    List<String> references = CleanStore.allIds(mail.references());
                    inReplyTo = references.isEmpty() ? null : references.get(references.size() - 1);
                }
                carrier = new CleanStore.Mail(mail.id(), mail.threadId(), mail.mailboxId(), mail.rfcMessageId(), inReplyTo,
                        mail.references(), mail.fromEmail(), mail.fromName(), mail.direction(), mail.sentAt(), mail.text(),
                        mail.full(), mail.own(), mail.bodied(), CleanStore.partsJson(result));
                mails.add(carrier);
            } else {
                mails.add(mail);
            }
        }
        if (carrier == null) return 0;
        int hits = 0;
        for (CleanStore.Outcome outcome : CleanStore.match(mails, clean::byMessageId, own, Set.of())) {
            if (outcome.id() != id) continue;
            for (CleanStore.StoredPart part : CleanStore.parts(outcome.chainJson())) if (part.lm() != null) hits++;
        }
        return hits;
    }

    private static int length(String text) {
        return text == null ? 0 : text.length();
    }

    /* ================================================================== the first look, in the log */

    /**
     * At every start one line says whether the pass is on and how many stored bodies wait. On: the pass's first look
     * writes it (tick), right before its first batch. Off: written here, and while rows wait the dry run of the newest
     * 50 follows as one log line of totals (no text, no ids of people), so the first evidence from real mail is in the
     * deploy log without anyone calling anything.
     */
    void onStart(@Observes StartupEvent event) {
        if (!config.cleanEnabled()) {
            LOG.info("Inbox clean pass off: INBOX_CLEAN_ENABLED=false (new mail is stored as before round 9, nothing is"
                    + " split again)");
            return;
        }
        if (config.cleanBackfill()) return;
        CompletableFuture.runAsync(() -> {
            try {
                DryRun run = dry(START_SAMPLE);
                LOG.infof("Inbox clean pass off (INBOX_CLEAN_BACKFILL=false): %d stored bodies wait to be split again by"
                        + " version %d", run.waiting(), MailChain.VERSION);
                if (run.waiting() == 0) return;
                LOG.infof("Inbox clean dry run on the newest %d of %d stored bodies the pass would split again: states %s,"
                                + " lossless %d, parts %d (matched %d), signatures %d, footers %d. Switch INBOX_CLEAN_BACKFILL"
                                + " on after a look at GET /api/inbox/maintenance/clean?dry=20.", run.rows(), run.waiting(),
                        run.states(), run.lossless(), run.parts(), run.matched(), run.signatures(), run.footers());
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox clean dry run at start failed (%s)", failure.getClass().getSimpleName());
            }
        });
    }
}
