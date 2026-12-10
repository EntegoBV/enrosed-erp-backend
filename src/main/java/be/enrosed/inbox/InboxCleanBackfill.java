package be.enrosed.inbox;

import be.enrosed.shared.BusinessRuleException;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Round 9 (be-build.md 12.1): the clean pass. Splits stored bodies again with MailChain, newest first, from the stored
 * columns only (no Gmail call): the HTML without our marks, the text as body_text and quoted_text joined. Behind
 * INBOX_CLEAN_BACKFILL (off by default: it rewrites stored rows of every mailbox, a step someone takes after looking at
 * the dry run), at most INBOX_CLEAN_BACKFILL_BATCH rows a minute and 20 MB of HTML a batch, each batch its own
 * transaction. Bodies never read from Gmail are not touched (the new code splits them when someone opens them).
 *
 * A row the "nothing lost" check refuses keeps its old columns and becomes WHOLE (own text = the whole mail). A kept
 * Dutch translation goes only when the new own words differ from the old body text: it was made from the chain too.
 * Per conversation touched: the parts are matched again and the row's words recomputed; its updated_at moves once.
 */
@ApplicationScoped
public class InboxCleanBackfill {
    private static final Logger LOG = Logger.getLogger(InboxCleanBackfill.class);
    private static final long MAX_HTML_CHARS = 20L * 1024 * 1024;
    private static final int DRY_MAX = 200;
    private static final int START_SAMPLE = 50;
    private static final String WAITING = " from inbox_message where body_fetched_at is not null and (chain_v is null or chain_v < "
            + MailChain.VERSION + ")";

    private final InboxConfig config;
    private final EntityManager em;
    private final ThreadStore store;
    private final CleanStore clean;

    public InboxCleanBackfill(InboxConfig config, EntityManager em, ThreadStore store, CleanStore clean) {
        this.config = config;
        this.em = em;
        this.store = store;
        this.clean = clean;
    }

    /** What a pass did: rows split again, rows still waiting. */
    public record Done(int done, long left) {}

    /** One row of a dry run: numbers only, never text. */
    public record DryRow(long id, String stateBefore, String stateAfter, int ownCharsBefore, int ownCharsAfter,
                         int quotedChars, int parts, int matched, int signatureChars, int footerChars, boolean lossless) {}

    /** A dry run: the newest rows that wait, as the pass would split them, and the totals. */
    public record DryRun(int rows, long waiting, Map<String, Integer> states, int lossless, int parts, int matched,
                         int signatures, int footers, List<DryRow> items) {}

    /* ================================================================== the pass */

    @Scheduled(identity = "inbox-clean-backfill", every = "60s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (!config.cleanEnabled() || !config.cleanBackfill()) return;
        try {
            Done done = run(config.cleanBackfillBatch());
            if (done.done() > 0) LOG.infof("Inbox clean pass: %d mails split again, %d waiting", done.done(), done.left());
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox clean pass stopped for now (%s)", failure.getClass().getSimpleName());
        }
    }

    /** Splits up to limit stored bodies again, newest first, a batch per transaction. By hand: InboxMaintenanceResource. */
    public Done run(int limit) {
        if (!config.cleanEnabled()) throw new BusinessRuleException("De opschoning van mails staat uit (INBOX_CLEAN_ENABLED).");
        int done = 0;
        int batch = config.cleanBackfillBatch();
        while (done < limit) {
            int size = Math.min(batch, limit - done);
            List<Long> ids = QuarkusTransaction.requiringNew().call(() -> waiting(size));
            if (ids.isEmpty()) break;
            int split;
            try {
                split = QuarkusTransaction.requiringNew().call(() -> splitAgain(ids));
            } catch (RuntimeException failure) {
                /* A batch that cannot be written (a row removed meanwhile, a value the database refuses) is done row by
                   row, so one row never holds the pass up; a row that still fails is kept whole as it was. */
                LOG.warnf("Inbox clean pass: a batch failed (%s); row by row", failure.getClass().getSimpleName());
                split = 0;
                for (Long id : ids) {
                    try {
                        split += QuarkusTransaction.requiringNew().call(() -> splitAgain(List.of(id)));
                    } catch (RuntimeException rowFailure) {
                        LOG.warnf("Inbox clean pass: mail %d kept as it was (%s)", id, rowFailure.getClass().getSimpleName());
                        split += QuarkusTransaction.requiringNew().call(() -> keepWhole(id));
                    }
                }
            }
            done += split;
            if (split == 0) break;
        }
        long left = QuarkusTransaction.requiringNew().call(this::left);
        return new Done(done, left);
    }

    /** The ids of the newest rows that wait, at most max and at most 20 MB of HTML together. */
    @SuppressWarnings("unchecked")
    private List<Long> waiting(int max) {
        List<Long> ids = new ArrayList<>();
        long chars = 0;
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select id, coalesce(length(body_html), 0)" + WAITING
                + " order by sent_at desc, id desc").setMaxResults(max).getResultList()) {
            long size = ((Number) row[1]).longValue();
            if (!ids.isEmpty() && chars + size > MAX_HTML_CHARS) break;
            ids.add(((Number) row[0]).longValue());
            chars += size;
        }
        return ids;
    }

    /**
     * A row the pass cannot write: its old columns stay, it reads WHOLE (its body text and quoted text as its own words)
     * and no pass takes it up again. One statement both databases know.
     */
    private int keepWhole(long id) {
        return em.createNativeQuery("update inbox_message set chain_state = 'WHOLE', chain_v = :version, chain_at = :now,"
                        + " chain_json = '[]', chain_loose = false, signature_text = null, footer_text = null,"
                        + " own_text = case when quoted_text is null then body_text else body_text || :gap || quoted_text end"
                        + " where id = :id")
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
        return splitAgain(ids);
    }

    private int splitAgain(List<Long> ids) {
        Instant now = Instant.now();
        Set<Long> threads = new LinkedHashSet<>();
        Set<Long> fresh = new LinkedHashSet<>();
        int done = 0;
        for (Long id : ids) {
            InboxMessageEntity row = em.find(InboxMessageEntity.class, id);
            if (row == null || row.bodyFetchedAt == null) continue;
            /* What a kept translation was made of: the own words of a row an earlier splitter wrote (since round 9
               Claude reads and translates ownText, and a mail sent with "Vertaal" keeps the writer's Dutch for its own
               words), else the body text (a row stored before round 9). Unchanged words keep their translation. */
            String before = row.chainV != null && row.ownText != null ? row.ownText : row.bodyText;
            MailChain.Result result = split(row.bodyHtml, row.bodyText, row.quotedText, row.hasQuote, row.automated,
                    row.subject, row.hasAttachments, row.fromName);
            if (result.problem() != null) {
                /* The check refused: the old columns stay, the mail is shown whole. */
                LOG.infof("Inbox clean pass: mail %d kept whole (%s)", row.id, result.problem());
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
            }
            if (row.translationNl != null && !flat(row.ownText).equals(flat(before))) {
                row.translationNl = null;
                row.translationAt = null;
            }
            if (row.inReplyTo == null) {
                List<String> references = CleanStore.allIds(row.referencesHeader);
                if (!references.isEmpty()) row.inReplyTo = MailChain.fit(ThreadStore.cut(references.get(references.size() - 1), 998), 998);
            }
            threads.add(row.threadId);
            fresh.add(row.id);
            done++;
        }
        if (threads.isEmpty()) return done;
        ThreadStore.Own own = store.own();
        for (Long threadId : threads) {
            InboxThreadEntity thread = em.find(InboxThreadEntity.class, threadId);
            if (thread == null) continue;
            List<InboxMessageEntity> all = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", threadId);
            if (all.isEmpty()) continue;
            Map<Long, InboxMessageEntity> byId = new LinkedHashMap<>();
            List<CleanStore.Mail> mails = new ArrayList<>(all.size());
            for (InboxMessageEntity row : all) {
                byId.put(row.id, row);
                mails.add(CleanStore.Mail.of(row));
            }
            for (CleanStore.Outcome outcome : CleanStore.match(mails, clean::byMessageId, own, fresh)) {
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
            ChatClean.Words words = ChatClean.words(newest, thread.subject, () -> ChatClean.fileNames(newest.id));
            thread.preview = words.text();
            thread.previewKind = words.kind();
            /* Open screens read the conversation again. */
            thread.updatedAt = now;
        }
        return done;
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

    /** Only the letters and digits: a list mark or a blank line more does not make other words. */
    private static String flat(String text) {
        return text == null ? "" : MailChain.compact(text);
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
            String bodyText = (String) row[3];
            String ownBefore = row[10] != null ? (String) row[10] : bodyText;
            MailChain.Result result = split((String) row[2], bodyText, (String) row[4], Boolean.TRUE.equals(row[5]),
                    Boolean.TRUE.equals(row[6]), (String) row[7], Boolean.TRUE.equals(row[8]), (String) row[11]);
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
     * At every start, while the pass is off and rows wait: the dry run of the newest 50 as one log line of totals (no
     * text, no ids of people), so the first evidence from real mail is in the deploy log without anyone calling anything.
     */
    void onStart(@Observes StartupEvent event) {
        if (!config.cleanEnabled() || config.cleanBackfill()) return;
        CompletableFuture.runAsync(() -> {
            try {
                DryRun run = dry(START_SAMPLE);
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
