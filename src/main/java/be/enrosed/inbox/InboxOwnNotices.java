package be.enrosed.inbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Notices 2026-12-18 (Emre: "waarom zie ik deze mail niet op de mail app?"): the one-time re-judge of what was stored
 * before the fix. The ERP's own notices (hello@ to hello@, Gmail labels SENT and INBOX) were stored as mail we sent
 * (OUT) and, through a test customer whose address is at our own domain (emre@enrosed.com), linked to that customer by
 * the domain enrosed.com: they never came in, never stood in Meldingen and never counted.
 *
 * Per mailbox, first a look without holding anything (projections only, our own addresses read once):
 * (b) every stored mail that is an own notice by ThreadStore.ownNotice (From ours, every To, Cc and Reply-To ours, at
 *     least one To or Cc, label INBOX) and was stored as ours (OUT), except a mail the outbox sent;
 * (a) every row linked through our own addresses only (ThreadStore.linkedThroughOwn: by ADDRESS or DOMAIN to a party
 *     one of our own addresses stood on, InboxDirectory.reachedByOwn, and no address of the row outside us gives that
 *     party). Every other link stays exactly as it is, also one the directory no longer backs for another reason.
 * Then, in batches of BATCH rows, each in a short transaction that holds the mailbox the way a removal does (a store of
 * the sync waits for it, seconds at most, and it waits for a running store): the mails of (b) become incoming and
 * automatic, with their unread flag as it was (it mirrors Gmail: old read notices do not come back as new ones), and
 * (c) the rows of (a) and (b) are judged again from their stored mails as the store judges them (ThreadStore.rejudge:
 * aggregates, party only where the fix changes it, kind, insights; the work state stays). A row that is a part of a
 * conversation filed per correspondent is filed again as a whole (ThreadStore.refile), as is, with that filing on, a
 * row of two or more people after its judgement.
 * Nothing is deleted and no Gmail call is made. A marker in inbox_setting makes it run once; it is safe to run again
 * (what it changed is then already so, and the look finds nothing). Because the instance a deploy replaces may still
 * store a notice the old way in the minutes both run, the instance that ran it runs it once more ten minutes later.
 * Logged with counts only.
 */
@ApplicationScoped
public class InboxOwnNotices {
    private static final Logger LOG = Logger.getLogger(InboxOwnNotices.class);
    static final String MARKER = "own_notices_rejudged_v1";
    private static final long AGAIN_MINUTES = 10;
    /** Rows per transaction that holds the mailbox: a sync waits for one batch at most. */
    static final int BATCH = 50;

    @Inject ThreadStore store;
    @Inject InboxDirectory directory;
    @Inject ObjectMapper json;
    @Inject EntityManager em;

    /** What one run did, in numbers. */
    public record Result(int mailboxes, int mailsIn, int rowsUnlinked, int rowsRelinked, int rowsJudged, int rowsChanged,
                         int conversationsRefiled) {
        static final Result NONE = new Result(0, 0, 0, 0, 0, 0, 0);

        Result plus(Result other) {
            return new Result(mailboxes + other.mailboxes, mailsIn + other.mailsIn, rowsUnlinked + other.rowsUnlinked,
                    rowsRelinked + other.rowsRelinked, rowsJudged + other.rowsJudged, rowsChanged + other.rowsChanged,
                    conversationsRefiled + other.conversationsRefiled);
        }
    }

    /** What the look found in one mailbox: mails to turn per row, rows to judge, our own addresses. */
    private record Look(Map<Long, List<Long>> mailsOf, List<Long> rows, ThreadStore.Own own) {}

    void onStart(@Observes StartupEvent event) {
        CompletableFuture.runAsync(() -> {
            try {
                if (QuarkusTransaction.requiringNew().call(() -> InboxSettingEntity.findById(MARKER) != null)) return;
                Result result = run(true);
                log("", result);
                CompletableFuture.runAsync(() -> {
                    try {
                        log(" (second run, after the deploy)", run(false));
                    } catch (RuntimeException failure) {
                        LOG.warnf("Inbox: own notices not judged again in the second run (%s)", failure.getClass().getSimpleName());
                    }
                }, CompletableFuture.delayedExecutor(AGAIN_MINUTES, TimeUnit.MINUTES));
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: own notices not judged again (%s); tried again at the next start", failure.getClass().getSimpleName());
            }
        });
    }

    private static void log(String when, Result result) {
        LOG.infof("Inbox: own notices judged again%s: %d mailbox(es), %d mail(s) now incoming, %d conversation row(s)"
                        + " unlinked, %d linked to another relation, %d row(s) judged, %d changed, %d conversation(s) filed again",
                when, result.mailboxes(), result.mailsIn(), result.rowsUnlinked(), result.rowsRelinked(), result.rowsJudged(),
                result.rowsChanged(), result.conversationsRefiled());
    }

    /** Every mailbox: a look, then batches, each in a transaction of its own; marker: write the marker at the end. */
    public Result run(boolean marker) {
        List<Long> boxes = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.<InboxMailboxEntity>listAll()
                .stream().map(box -> box.id).sorted().toList());
        Result total = Result.NONE;
        for (Long box : boxes) {
            Look look = QuarkusTransaction.requiringNew().timeout(300).call(() -> look(box));
            Result done = new Result(1, 0, 0, 0, 0, 0, 0);
            List<Long> rows = look.rows();
            for (int from = 0; from < rows.size(); from += BATCH) {
                List<Long> part = rows.subList(from, Math.min(from + BATCH, rows.size()));
                done = done.plus(QuarkusTransaction.requiringNew().timeout(120).call(() -> batch(box, part, look)));
            }
            total = total.plus(done);
        }
        if (marker) {
            QuarkusTransaction.requiringNew().run(() -> {
                if (InboxSettingEntity.findById(MARKER) != null) return;
                InboxSettingEntity done = new InboxSettingEntity();
                done.name = MARKER;
                done.value = Instant.now().toString();
                done.persist();
            });
        }
        return total;
    }

    /** The look: projections only, nothing held, nothing written. */
    private Look look(long mailboxId) {
        directory.refresh();
        ThreadStore.Own own = store.own();
        Map<Long, List<Long>> mailsOf = new LinkedHashMap<>();
        Set<Long> rows = new LinkedHashSet<>();

        /* (b) Mails of ours to ourselves in the inbox that were stored as ours. */
        for (Object[] mail : em.createQuery("select m.id, m.threadId, m.fromEmail, m.toJson, m.ccJson, m.replyToJson,"
                        + " m.labels, m.remoteId, m.rfcMessageId from InboxMessageEntity m where m.mailboxId = :box"
                        + " and m.direction = :out and m.labels like :inbox order by m.id", Object[].class)
                .setParameter("box", mailboxId).setParameter("out", InboxMessageEntity.OUT).setParameter("inbox", "%INBOX%")
                .getResultList()) {
            if (!ownNotice(mailboxId, (Long) mail[0], (String) mail[2], (String) mail[3], (String) mail[4], (String) mail[5],
                    (String) mail[6], (String) mail[7], (String) mail[8], own)) continue;
            Long thread = (Long) mail[1];
            if (thread == null) continue;
            mailsOf.computeIfAbsent(thread, ignored -> new ArrayList<>()).add((Long) mail[0]);
            rows.add(thread);
        }

        /* (a) Rows linked through our own addresses only. */
        for (Object[] row : em.createQuery("select t.id, t.partyType, t.partyId, t.linkSource, t.counterpartEmail,"
                        + " t.participants, t.leg from InboxThreadEntity t where t.mailboxId = :box and t.partyId is not null"
                        + " and t.linkSource in (:address, :domain) order by t.id", Object[].class)
                .setParameter("box", mailboxId).setParameter("address", InboxThreadEntity.LINK_ADDRESS)
                .setParameter("domain", InboxThreadEntity.LINK_DOMAIN).getResultList()) {
            String type = (String) row[1];
            Long party = (Long) row[2];
            if (type == null || !directory.reachedByOwn(new InboxDirectory.PartyKey(type, party))) continue;
            long id = (Long) row[0];
            List<String> addresses = store.addressesOf(id, row[6] != null, (String) row[4], (String) row[5]);
            if (store.linkedThroughOwn(type, party, (String) row[3], addresses, own)) rows.add(id);
        }
        return new Look(mailsOf, new ArrayList<>(rows), own);
    }

    private boolean ownNotice(long mailboxId, long id, String from, String to, String cc, String replyTo, String labels,
                              String remoteId, String rfcMessageId, ThreadStore.Own own) {
        if (!ThreadStore.hasLabel(labels, "INBOX")) return false;
        if (!ThreadStore.ownNotice(from, MailAddresses.fromJson(json, to), MailAddresses.fromJson(json, cc),
                MailAddresses.fromJson(json, replyTo), true, own)) return false;
        return !ThreadStore.outboxMail(mailboxId, remoteId, rfcMessageId) && InboxOutboxEntity.count("sentMessageId", id) == 0;
    }

    /** One batch, holding the mailbox: its mails turned, its rows judged again. */
    private Result batch(long mailboxId, List<Long> rowIds, Look look) {
        /* Held as a removal holds it: a store of the sync (PESSIMISTIC_READ) waits until this batch is in. */
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(mailboxId, LockModeType.PESSIMISTIC_WRITE);
        if (mailbox == null) return Result.NONE;
        ThreadStore.Own own = look.own();
        Instant now = Instant.now();

        /* (b) Turned as found, once more checked now that the mailbox is held (a store may have come in between). */
        int mailsIn = 0;
        List<Long> mails = new ArrayList<>();
        for (Long row : rowIds) mails.addAll(look.mailsOf().getOrDefault(row, List.of()));
        for (Long id : mails) {
            InboxMessageEntity mail = InboxMessageEntity.findById(id);
            if (mail == null || !InboxMessageEntity.OUT.equals(mail.direction) || mail.mailboxId != mailboxId) continue;
            if (!ownNotice(mailboxId, mail.id, mail.fromEmail, mail.toJson, mail.ccJson, mail.replyToJson, mail.labels,
                    mail.remoteId, mail.rfcMessageId, own)) continue;
            mail.direction = InboxMessageEntity.IN;
            mail.automated = true;
            mailsIn++;
        }
        InboxMessageEntity.flush();

        /* (c) Judged again from their stored mails; a part of a conversation filed per correspondent: its whole conversation. */
        int unlinked = 0;
        int relinked = 0;
        int judged = 0;
        int changed = 0;
        Set<String> refile = new LinkedHashSet<>();
        List<InboxThreadEntity> loaded = rowIds.isEmpty() ? List.of() : InboxThreadEntity.list("id in ?1 order by id", rowIds);
        for (InboxThreadEntity row : loaded) {
            if (row.mailboxId != mailboxId) continue;
            if (row.leg != null) {
                refile.add(row.remoteId);
                continue;
            }
            /* With filing per correspondent on, a row of two or more people is also filed again after its judgement. */
            if (store.refiles(row)) refile.add(row.remoteId);
            boolean wasLinked = row.partyId != null;
            ThreadStore.Rejudged done = store.rejudge(row, now, own);
            judged++;
            if (done.changed()) changed++;
            if (done.relinked()) {
                if (wasLinked && row.partyId == null) unlinked++;
                else relinked++;
            }
        }
        InboxThreadEntity.flush();
        int refiled = 0;
        for (String remoteId : refile) if (store.refile(mailboxId, remoteId).changed()) refiled++;
        return new Result(0, mailsIn, unlinked, relinked, judged, changed, refiled);
    }
}
