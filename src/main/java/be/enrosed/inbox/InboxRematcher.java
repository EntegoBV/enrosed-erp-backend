package be.enrosed.inbox;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * When the directory changed (a customer was added, got a new address, or was removed), the conversations without a
 * hand-made link that have no party, or a party that is gone, are looked up again: a new customer gets its existing
 * mail without anyone touching it. Runs from the sync job, never in a request; newest first, at most 500 per pass.
 */
@ApplicationScoped
public class InboxRematcher {
    private static final Logger LOG = Logger.getLogger(InboxRematcher.class);
    private static final int MAX_PER_PASS = 500;
    private static final int PER_TRANSACTION = 100;

    private final InboxDirectory directory;
    private final ThreadStore store;
    private final AtomicBoolean busy = new AtomicBoolean();
    private volatile String lastFingerprint;

    public InboxRematcher(InboxDirectory directory, ThreadStore store) {
        this.directory = directory;
        this.store = store;
    }

    public void rematchIfChanged() {
        if (!busy.compareAndSet(false, true)) return;
        try {
            /* No mailbox, no conversations: do not read the directory every minute for nothing. */
            if (QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.count()) == 0) return;
            String fingerprint = directory.fingerprint();
            if (fingerprint.equals(lastFingerprint)) return;
            int changed = rematch();
            lastFingerprint = fingerprint;
            if (changed > 0) LOG.infof("Inbox: %d gesprek(ken) opnieuw aan een relatie gekoppeld", changed);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: opnieuw koppelen mislukt (%s)", failure.getClass().getSimpleName());
        } finally {
            busy.set(false);
        }
    }

    /** Conversations stored before the smart reading existed (language, topic, haste) are read once, a few hundred a round. */
    public void readInsights() {
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                Instant now = Instant.now();
                for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>find(
                        "insightAt is null order by lastMessageAt desc").page(0, 200).list()) {
                    String before = thread.language + "|" + thread.topic + "|" + thread.urgent;
                    store.applyInsights(thread, InboxMessageEntity.list("threadId = ?1 order by sentAt, id", thread.id), now);
                    if (!before.equals(thread.language + "|" + thread.topic + "|" + thread.urgent)) thread.updatedAt = now;
                }
            });
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: onderwerp en taal niet gelezen (%s)", failure.getClass().getSimpleName());
        }
    }

    private int rematch() {
        record Candidate(long id, Instant at) {}
        List<Candidate> candidates = QuarkusTransaction.requiringNew().call(() -> {
            List<Candidate> found = new ArrayList<>();
            /* A link the automatic reading made (AI) is left alone while its party exists, like every link that still
               points somewhere; once that party is gone it is looked up again (ThreadStore.applyParty lets go of it). */
            @SuppressWarnings("unchecked")
            List<Object[]> rows = InboxThreadEntity.getEntityManager().createQuery(
                    "select t.id, t.lastMessageAt, t.partyType, t.partyId from InboxThreadEntity t"
                            + " where (t.linkSource is null or t.linkSource <> 'MANUAL')").getResultList();
            for (Object[] row : rows) {
                String type = (String) row[2];
                Long partyId = (Long) row[3];
                if (partyId == null || directory.party(type, partyId) == null) {
                    found.add(new Candidate((Long) row[0], (Instant) row[1]));
                }
            }
            found.sort(Comparator.comparing(Candidate::at).reversed());
            return found.size() > MAX_PER_PASS ? new ArrayList<>(found.subList(0, MAX_PER_PASS)) : found;
        });
        int changed = 0;
        for (int start = 0; start < candidates.size(); start += PER_TRANSACTION) {
            List<Long> ids = candidates.subList(start, Math.min(candidates.size(), start + PER_TRANSACTION)).stream()
                    .map(Candidate::id).toList();
            changed += QuarkusTransaction.requiringNew().call(() -> {
                int count = 0;
                Instant now = Instant.now();
                /* Round 9 (be-legs, 9.1 L3): a Gmail conversation filed per correspondent is filed again as a whole:
                   a new party may move mail between its parts (ThreadStore.refiles says which). */
                List<InboxThreadEntity> refile = new ArrayList<>();
                for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>list("id in ?1", ids)) {
                    if (store.refiles(thread)) {
                        refile.add(thread);
                        continue;
                    }
                    String before = thread.partyType + ":" + thread.partyId + ":" + thread.linkSource;
                    store.applyParty(thread);
                    if (thread.partyId != null && InboxThreadEntity.NOTIFICATION.equals(thread.kind)) {
                        thread.kind = InboxThreadEntity.CONVERSATION;
                    }
                    if (!before.equals(thread.partyType + ":" + thread.partyId + ":" + thread.linkSource)) {
                        thread.updatedAt = now;
                        count++;
                    }
                }
                if (!refile.isEmpty()) count += store.refileAll(refile);
                return count;
            });
        }
        return changed;
    }
}
