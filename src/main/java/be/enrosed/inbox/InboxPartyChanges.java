package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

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
 */
@ApplicationScoped
public class InboxPartyChanges {
    private static final Logger LOG = Logger.getLogger(InboxPartyChanges.class);

    @Inject InboxDirectory directory;
    @Inject ThreadStore store;
    @Inject EntityManager em;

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
           address may move mail between its parts (ThreadStore.refiles says which). */
        java.util.List<InboxThreadEntity> refile = new java.util.ArrayList<>();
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
        if (!refile.isEmpty()) moved += store.refileAll(refile);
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
        /* Round 9 (be-legs, 9.1 L3): as saved(): a conversation filed per correspondent is filed again as a whole. */
        java.util.List<InboxThreadEntity> refile = new java.util.ArrayList<>();
        for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>list("partyType = ?1 and partyId = ?2", type, id)) {
            thread.partyType = null;
            thread.partyId = null;
            thread.linkSource = null;
            if (store.refiles(thread)) refile.add(thread);
            else store.applyParty(thread);
            thread.updatedAt = now;
            released++;
        }
        if (!refile.isEmpty()) {
            InboxThreadEntity.flush();
            store.refileAll(refile);
        }
        if (released > 0) LOG.infof("Inbox: %d gesprek(ken) losgemaakt van %s %d (verwijderd)", released, type.toLowerCase(Locale.ROOT), id);
    }

    private static String likeEscape(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }
}
