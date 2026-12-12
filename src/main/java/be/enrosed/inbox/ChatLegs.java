package be.enrosed.inbox;

import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Round 9, legs (be-build.md 9.1 L6, be-contract.md 7): what a page of mails says about filing per correspondent.
 * ChatMessage.spansChats: some mail of the same Gmail conversation stands in another chat. One read for the page's rows
 * that have a leg (none: done, nothing more is read), one for the other rows of their Gmail conversations.
 */
final class ChatLegs {
    private static final Logger LOG = Logger.getLogger(ChatLegs.class);
    private static final int CHUNK = 500;

    private ChatLegs() {}

    /** Per conversation row of the page: whether its Gmail conversation also stands in another chat. Missing: false. */
    static Map<Long, Boolean> spans(EntityManager em, Collection<Long> threadIds) {
        if (threadIds == null || threadIds.isEmpty()) return Map.of();
        try {
            List<Long> ids = List.copyOf(new HashSet<>(threadIds));
            List<Object[]> legged = new ArrayList<>();
            for (int start = 0; start < ids.size(); start += CHUNK) {
                legged.addAll(em.createQuery("select t.id, t.mailboxId, t.remoteId, t.partyType, t.partyId, t.counterpartEmail"
                                + " from InboxThreadEntity t where t.id in :ids and t.leg is not null", Object[].class)
                        .setParameter("ids", ids.subList(start, Math.min(ids.size(), start + CHUNK))).getResultList());
            }
            if (legged.isEmpty()) return Map.of();
            Set<String> remotes = new HashSet<>();
            for (Object[] row : legged) remotes.add((String) row[2]);
            /* Every chat each Gmail conversation stands in (mailbox and Gmail id: a Gmail id alone is not unique). */
            Map<String, Set<String>> chatsOf = new HashMap<>();
            for (Object[] row : em.createQuery("select t.id, t.mailboxId, t.remoteId, t.partyType, t.partyId, t.counterpartEmail"
                    + " from InboxThreadEntity t where t.remoteId in :remotes", Object[].class)
                    .setParameter("remotes", List.copyOf(remotes)).getResultList()) {
                chatsOf.computeIfAbsent(conversation(row), ignored -> new HashSet<>()).add(chat(row));
            }
            Map<Long, Boolean> spans = new HashMap<>();
            for (Object[] row : legged) {
                Set<String> chats = chatsOf.getOrDefault(conversation(row), Set.of());
                String own = chat(row);
                boolean elsewhere = false;
                for (String chat : chats) {
                    if (!chat.equals(own)) {
                        elsewhere = true;
                        break;
                    }
                }
                spans.put((Long) row[0], elsewhere);
            }
            return spans;
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: whether mails span chats was not read (%s); left false", failure.getClass().getSimpleName());
            return Map.of();
        }
    }

    private static String conversation(Object[] row) {
        return row[1] + "\n" + row[2];
    }

    private static String chat(Object[] row) {
        return InboxChats.Key.of((String) row[3], (Long) row[4], (String) row[5]).text();
    }
}
