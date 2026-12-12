package be.enrosed.inbox;

import be.enrosed.shared.security.ActorRef;
import be.enrosed.shared.security.CurrentActor;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Round 9 seam of package be-send (be-build.md 4.1 B2, 7.2 S7): what InboxChats and InboxService.summary ask about the
 * outbox while they build a page, a row, a chat or the summary. A part for every mail, row and summary asked about, so
 * clientId, bcc, pending and outbox are present on every shape.
 *
 * The callers run these inside their own read transaction: reads only, by key or by a list of ids (a failed statement
 * ends the whole answer). Open items are a handful at most, so each of them is placed (OutboxView.place) one by one.
 */
@ApplicationScoped
public class ChatSend {
    private static final OutboxDtos.RowSend NOTHING_WAITS = new OutboxDtos.RowSend(null);

    @Inject OutboxView view;
    @Inject CurrentActor actor;
    @Inject ObjectMapper json;
    @Inject EntityManager em;

    /** clientId and bcc of stored mails, by mail id: a part for every id asked (null and [] for mail of elsewhere). */
    Map<Long, OutboxDtos.MessageSend> messages(Collection<Long> mailIds) {
        Map<Long, OutboxDtos.MessageSend> parts = new HashMap<>();
        if (mailIds == null || mailIds.isEmpty()) return parts;
        List<Long> ids = mailIds.stream().distinct().toList();
        Map<Long, String> clientIds = new HashMap<>();
        for (Object[] row : em.createQuery("select o.sentMessageId, o.clientId from InboxOutboxEntity o"
                + " where o.sentMessageId in :ids", Object[].class).setParameter("ids", ids).getResultList()) {
            clientIds.put((Long) row[0], (String) row[1]);
        }
        Map<Long, List<InboxDtos.Address>> blind = new HashMap<>();
        for (Object[] row : em.createQuery("select m.id, m.bccJson from InboxMessageEntity m where m.id in :ids"
                + " and m.bccJson is not null", Object[].class).setParameter("ids", ids).getResultList()) {
            blind.put((Long) row[0], view.addresses((String) row[1]));
        }
        for (Long id : ids) parts.put(id, new OutboxDtos.MessageSend(clientIds.get(id), blind.getOrDefault(id, List.of())));
        return parts;
    }

    /**
     * pending of the rows asked for, by chat key: the newest open item of each chat (where it stands now), null where
     * nothing waits. A part for every key asked.
     */
    Map<String, OutboxDtos.RowSend> rows(List<Long> boxes, Collection<String> keys) {
        Map<String, OutboxDtos.RowSend> parts = new HashMap<>();
        if (keys == null || keys.isEmpty()) return parts;
        for (String key : keys) parts.put(key, NOTHING_WAITS);
        List<InboxOutboxEntity> open = view.open(boxes);
        if (open.isEmpty()) return parts;
        Set<String> asked = new HashSet<>(keys);
        String me = actor.current().username();
        Map<Long, List<OutboxView.FileRow>> files = null;
        /* Oldest first: a later item of the same chat takes the row's place. */
        for (InboxOutboxEntity item : open) {
            String key = view.place(item).chatKey();
            if (!asked.contains(key)) continue;
            if (files == null) files = view.files(open.stream().map(found -> found.id).toList());
            parts.put(key, new OutboxDtos.RowSend(view.pending(item, files.get(item.id), me)));
        }
        return parts;
    }

    /** The open items of one chat, oldest first, each with "now" null (ChatDetail.outbox; asked on the first page only). */
    List<OutboxDtos.OutboxItem> outbox(InboxChats.Key chat, List<Long> boxes, String me) {
        List<InboxOutboxEntity> open = view.open(boxes);
        if (open.isEmpty()) return List.of();
        String key = chat.text();
        List<InboxOutboxEntity> here = new ArrayList<>();
        for (InboxOutboxEntity item : open) if (key.equals(view.place(item).chatKey())) here.add(item);
        if (here.isEmpty()) return List.of();
        Map<Long, List<OutboxView.FileRow>> files = view.files(here.stream().map(item -> item.id).toList());
        return here.stream().map(item -> view.item(item, files.get(item.id), me, null)).toList();
    }

    /** The caller's own open items by state (Summary.outbox). Never null. */
    OutboxDtos.SummarySend summary(String me) {
        long held = 0;
        long sending = 0;
        long failed = 0;
        long maybeSent = 0;
        if (me != null) {
            for (Object[] row : em.createQuery("select o.state, count(o) from InboxOutboxEntity o where o.username = :me"
                    + " and o.state in :open group by o.state", Object[].class)
                    .setParameter("me", me).setParameter("open", OutboxView.OPEN).getResultList()) {
                long count = ((Number) row[1]).longValue();
                switch ((String) row[0]) {
                    case InboxOutboxEntity.HELD -> held = count;
                    case InboxOutboxEntity.SENDING -> sending = count;
                    case InboxOutboxEntity.FAILED -> failed = count;
                    case InboxOutboxEntity.MAYBE_SENT -> maybeSent = count;
                    default -> { }
                }
            }
        }
        return new OutboxDtos.SummarySend(new OutboxDtos.OutboxCounts(held, sending, failed, maybeSent));
    }

    /**
     * A part of the summary's change token: how many items these mailboxes have, and the caller's own items wherever
     * they are (his summary counts those), and the newest change to any of them, so every new item, every state it goes
     * through and every item that goes moves the token. "" (nothing added) while there never was one, so the token
     * keeps the value it had before round 9.
     */
    String mark(List<Long> boxes) {
        String me = actor.current().username();
        boolean person = me != null && !me.isBlank() && !ActorRef.SYSTEM.username().equals(me);
        boolean anyBox = boxes != null && !boxes.isEmpty();
        if (!anyBox && !person) return "";
        String where = anyBox && person ? "o.mailboxId in :boxes or o.username = :me" : anyBox ? "o.mailboxId in :boxes" : "o.username = :me";
        var query = em.createQuery("select count(o), max(o.updatedAt) from InboxOutboxEntity o where " + where, Object[].class);
        if (anyBox) query.setParameter("boxes", boxes);
        if (person) query.setParameter("me", me);
        Object[] row = query.getSingleResult();
        long count = row[0] == null ? 0 : ((Number) row[0]).longValue();
        Instant newest = (Instant) row[1];
        return count == 0 && newest == null ? "" : "outbox:" + count + ":" + newest;
    }
}
