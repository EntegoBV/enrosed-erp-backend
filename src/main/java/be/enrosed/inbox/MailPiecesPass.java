package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.inbox.gmail.GmailProvider;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Mail stored before GmailProvider.BodyWalk joined the text parts around a photo or a PDF misses the words below it, and
 * nothing in its row says so. Each stored mail of the last year with a file, or without any words, is therefore read from
 * its mailbox once more: at most 20 a minute, newest first. A mail that says more than its row gets the whole text and is
 * split again as the clean pass does it; every other row stays as it is.
 *
 * Where the pass is stands per mailbox in inbox_setting: a restart goes on there, and a mailbox that is through is never
 * read again for this. It starts ten minutes after the application (enrosed.inbox.pieces.delay), when the instance of the
 * release before is gone.
 * Marks nothing read. The log holds counts only.
 */
@ApplicationScoped
public class MailPiecesPass {
    private static final Logger LOG = Logger.getLogger(MailPiecesPass.class);
    private static final int PER_MINUTE = 20;
    private static final Duration WINDOW = Duration.ofDays(365);
    /** Every mail read later than this was read whole at once (the release of December 2026, with room to spare). */
    private static final Instant READ_BEFORE = Instant.parse("2027-01-15T00:00:00Z");
    /** inbox_setting, with the mailbox's id behind it: the mails from this id on are done; 0: all of them. */
    private static final String MARKER = "mail_pieces_below_";

    private final EntityManager em;
    private final GmailProvider gmail;
    private final InboxProviders providers;
    private final ThreadStore store;
    private final InboxCleanBackfill split;
    private final InboxConfig config;
    private final Set<Long> through = new HashSet<>();

    @ConfigProperty(name = "enrosed.inbox.pieces.enabled", defaultValue = "true") boolean enabled;

    public MailPiecesPass(EntityManager em, GmailProvider gmail, InboxProviders providers, ThreadStore store,
                          InboxCleanBackfill split, InboxConfig config) {
        this.em = em;
        this.gmail = gmail;
        this.providers = providers;
        this.store = store;
        this.split = split;
        this.config = config;
    }

    private record Mail(long id, String remoteId) {}

    @Scheduled(identity = "inbox-mail-pieces", every = "60s", delayed = "{enrosed.inbox.pieces.delay}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (!enabled || !config.cleanEnabled()) return;
        try {
            List<InboxMailboxEntity> mailboxes = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.<InboxMailboxEntity>list(
                    "provider = ?1 and status = ?2 order by id", gmail.code(), InboxMailboxEntity.CONNECTED));
            for (InboxMailboxEntity mailbox : mailboxes) {
                if (through.contains(mailbox.id) || SyncBackoff.waiting(mailbox.syncRetryAt, Instant.now())) continue;
                /* One mailbox a minute. */
                if (read(mailbox)) return;
            }
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: stored mails not read again for now (%s)", InboxCleanBackfill.reason(failure));
        }
    }

    /** The next mails of this mailbox; false when none is left. */
    private boolean read(InboxMailboxEntity mailbox) {
        List<Mail> mails = QuarkusTransaction.requiringNew().call(() -> next(mailbox.id));
        if (mails.isEmpty()) {
            through.add(mailbox.id);
            return false;
        }
        long below = 0;
        int gained = 0;
        int failed = 0;
        for (Mail mail : mails) {
            try {
                RemoteMail.Body body = SalesMailArchive.local(mail.remoteId()) ? null : gmail.pieces(mailbox, mail.remoteId());
                if (body != null && QuarkusTransaction.requiringNew().call(() -> add(mail.id(), body))) gained++;
            } catch (GmailException failure) {
                if (failure.stopsTick()) {
                    /* The mailbox itself cannot be read now: this mail is the first of the next try. */
                    providers.failed(mailbox.id, failure);
                    break;
                }
                failed++;
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: mail %d keeps what it had (%s)", mail.id(), InboxCleanBackfill.reason(failure));
                failed++;
            }
            below = mail.id();
        }
        if (below == 0) return true;
        long reached = mails.size() < PER_MINUTE && below == mails.get(mails.size() - 1).id() ? 0 : below;
        QuarkusTransaction.requiringNew().run(() -> marker(mailbox.id).value = String.valueOf(reached));
        if (gained + failed > 0 || reached == 0) {
            LOG.infof("Inbox: mailbox %d, stored mails read again: %d got the words below a file, %d not read%s", mailbox.id,
                    gained, failed, reached == 0 ? "; done" : "");
        }
        return true;
    }

    private boolean add(long id, RemoteMail.Body body) {
        InboxMessageEntity row = em.find(InboxMessageEntity.class, id);
        if (row == null || row.bodyFetchedAt == null || !store.addPieces(row, body)) return false;
        /* The new words or file may ask, bill or name a topic: MailSortPass sorts the mail again. Not the mail of a bill that
           was ticked: a number below the file would give the bill another key, and it would be open again. */
        if (InboxMessageEntity.IN.equals(row.direction) && !ticked(row.billKey)) row.sortV = null;
        InboxThreadEntity thread = em.find(InboxThreadEntity.class, row.threadId);
        if (thread != null && row.hasAttachments) thread.hasAttachments = true;
        em.flush();
        split.splitAgainNow(List.of(id));
        return true;
    }

    private static boolean ticked(String billKey) {
        InboxBillEntity bill = billKey == null ? null : InboxBillEntity.findById(billKey);
        return bill != null && bill.doneAt != null;
    }

    private InboxSettingEntity marker(long mailboxId) {
        InboxSettingEntity row = InboxSettingEntity.findById(MARKER + mailboxId);
        if (row == null) {
            row = new InboxSettingEntity();
            row.name = MARKER + mailboxId;
            row.value = String.valueOf(Long.MAX_VALUE);
            row.persist();
        }
        return row;
    }

    @SuppressWarnings("unchecked")
    private List<Mail> next(long mailboxId) {
        long below = Long.parseLong(marker(mailboxId).value);
        if (below == 0) return List.of();
        List<Object[]> rows = em.createNativeQuery("select m.id, m.remote_id from inbox_message m"
                        + " where m.mailbox_id = :mailbox and m.id < :below and m.body_fetched_at < :before and m.sent_at >= :since"
                        + " and (exists (select 1 from inbox_attachment a where a.message_id = m.id)"
                        + " or (m.body_html is null and (m.body_text is null or m.body_text = '')))"
                        + " order by m.id desc")
                .setParameter("mailbox", mailboxId).setParameter("below", below).setParameter("before", READ_BEFORE)
                .setParameter("since", Instant.now().minus(WINDOW)).setMaxResults(PER_MINUTE).getResultList();
        List<Mail> mails = new ArrayList<>();
        for (Object[] row : rows) {
            mails.add(new Mail(((Number) row[0]).longValue(), (String) row[1]));
        }
        return mails;
    }
}
