package be.enrosed.inbox;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * What the mail app does when the ERP changes someone it knows by address: today a contact (be.enrosed.contact; Emre,
 * 2026-12-07: "Email boekhouder enzo moet ik ook kunnen toevoegen"). The address book reads again at once and the
 * mail that is already there follows: conversations with an address that came or went are looked up again, and the
 * conversations of someone who was removed stand on their own again. A link someone made by hand is never touched,
 * nor one the automatic reading made while its party exists.
 *
 * Both methods run inside the caller's transaction, after the caller flushed its own change. The sync's rematch
 * (InboxRematcher) does the same a minute later, but only for the newest conversations without a party: in a mailbox
 * of years an accountant added today would get this month's mail and not the rest.
 *
 * Round 9 (be-legs, review F3): a Gmail conversation filed per correspondent is filed again as a whole (refile), which
 * moves mail between rows and removes rows. That never runs inside the ERP's transaction: a sync that changes the same
 * conversation in the same moment would make the ERP's own save fail. It runs once the ERP's change is in, each
 * conversation in a transaction of its own, off the request's thread; one that fails is logged by id and left to its
 * next store (which files it with the new address book) or the next party change.
 */
@ApplicationScoped
public class InboxPartyChanges {
    private static final Logger LOG = Logger.getLogger(InboxPartyChanges.class);

    @Inject InboxDirectory directory;
    @Inject ThreadStore store;
    @Inject EntityManager em;
    @Inject Event<Refile> refiles;

    /** Round 9 (be-legs, review F3): the Gmail conversations a party change files again once the change is in. */
    public record Refile(String type, long id, List<Conversation> conversations) {}

    /** One Gmail conversation: its mailbox and Gmail's id of it. */
    public record Conversation(long mailboxId, String remoteId) {}

    /**
     * A party was added or changed. addresses: when its addresses changed, every one it had before or has now (else
     * none); the conversations with one of them, or with anyone at their company domain, are looked up again.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public void saved(String type, long id, Collection<String> addresses) {
        Instant now = Instant.now();
        /* Its name, person and language stand on the screens of its conversations: open screens read them again. */
        em.createQuery("update InboxThreadEntity t set t.updatedAt = :now where t.partyType = :type and t.partyId = :id")
                .setParameter("now", now).setParameter("type", type).setParameter("id", id).executeUpdate();
        directory.refresh();
        Set<String> keys = new LinkedHashSet<>();
        for (String typed : addresses == null ? Set.<String>of() : addresses) {
            String address = InboxDirectory.address(typed);
            if (address == null) continue;
            keys.add(address);
            /* One owner of a company domain gets all its mail (InboxDirectory.lookupDomain): that can change too. */
            String domain = InboxDirectory.domainOf(address);
            if (domain != null && !InboxDirectory.isPublicDomain(domain)) keys.add("@" + domain);
        }
        Set<Long> looked = new HashSet<>();
        int moved = 0;
        /* Round 9 (be-legs, 9.1 L3): a Gmail conversation filed per correspondent is filed again as a whole: the
           address may move mail between its parts (ThreadStore.refiles says which); after the commit (review F3). */
        List<InboxThreadEntity> refile = new ArrayList<>();
        for (String key : keys) {
            String pattern = key.startsWith("@") ? "%" + likeEscape(key) + " %" : "% " + likeEscape(key) + " %";
            for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>list(
                    "participants like ?1 escape '!' and (linkSource is null or linkSource not in (?2, ?3))", pattern,
                    InboxThreadEntity.LINK_MANUAL, InboxThreadEntity.LINK_AI)) {
                if (!looked.add(thread.id)) continue;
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
                    moved++;
                }
            }
        }
        refileAfterCommit(type, id, refile);
        if (moved > 0) LOG.infof("Inbox: %d gesprek(ken) opnieuw gekoppeld na een wijziging van %s %d", moved, type.toLowerCase(Locale.ROOT), id);
    }

    /**
     * A party was removed. Its conversations lose it, however they were linked, and are looked up afresh (someone
     * else may own the address); the addresses staff asked to remember for it go. Its notes, tasks and labels stay,
     * as they do for a removed customer.
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public void removed(String type, long id) {
        InboxContactEntity.delete("partyType = ?1 and partyId = ?2", type, id);
        directory.refresh();
        Instant now = Instant.now();
        int released = 0;
        /* Round 9 (be-legs, 9.1 L3): as saved(): a conversation filed per correspondent is filed again as a whole, after
           the commit (review F3); until then it stands without the party, in its address chat. */
        List<InboxThreadEntity> refile = new ArrayList<>();
        for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>list("partyType = ?1 and partyId = ?2", type, id)) {
            thread.partyType = null;
            thread.partyId = null;
            thread.linkSource = null;
            if (store.refiles(thread)) refile.add(thread);
            else store.applyParty(thread);
            thread.updatedAt = now;
            released++;
        }
        refileAfterCommit(type, id, refile);
        if (released > 0) LOG.infof("Inbox: %d gesprek(ken) losgemaakt van %s %d (verwijderd)", released, type.toLowerCase(Locale.ROOT), id);
    }

    /** The Gmail conversations of these rows, each once, filed again when the caller's transaction is in. */
    private void refileAfterCommit(String type, long id, List<InboxThreadEntity> rows) {
        if (rows.isEmpty()) return;
        LinkedHashSet<Conversation> conversations = new LinkedHashSet<>();
        for (InboxThreadEntity row : rows) conversations.add(new Conversation(row.mailboxId, row.remoteId));
        refiles.fire(new Refile(type, id, List.copyOf(conversations)));
    }

    /** Only once the ERP's change is in (a rolled back change files nothing), off the committing thread. */
    void afterCommit(@Observes(during = TransactionPhase.AFTER_SUCCESS) Refile event) {
        try {
            CompletableFuture.runAsync(() -> refileNow(event));
        } catch (RuntimeException refused) {
            LOG.warnf("Inbox: %d gesprek(ken) niet opnieuw ingedeeld na een wijziging van %s %d (%s)",
                    event.conversations().size(), event.type().toLowerCase(Locale.ROOT), event.id(), refused.getClass().getSimpleName());
        }
    }

    private void refileNow(Refile event) {
        int moved = 0;
        for (Conversation conversation : event.conversations()) {
            /* A sync may change the same conversation in the same moment: one more try in a fresh transaction. */
            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    if (QuarkusTransaction.requiringNew().call(() -> store.refile(conversation.mailboxId(), conversation.remoteId())).changed()) moved++;
                    break;
                } catch (RuntimeException failure) {
                    if (attempt == 2) {
                        LOG.warnf("Inbox: conversation %s of mailbox %d not filed again after a change of %s %d (%s);"
                                        + " its next store does it", conversation.remoteId(), conversation.mailboxId(),
                                event.type().toLowerCase(Locale.ROOT), event.id(), failure.getClass().getSimpleName());
                    }
                }
            }
        }
        if (moved > 0) {
            LOG.infof("Inbox: %d gesprek(ken) opnieuw ingedeeld na een wijziging van %s %d", moved,
                    event.type().toLowerCase(Locale.ROOT), event.id());
        }
    }

    private static String likeEscape(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }
}
