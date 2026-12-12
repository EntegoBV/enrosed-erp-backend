package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailException;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.BadRequestException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static be.enrosed.inbox.ChatBulkDtos.*;

/**
 * UX round 3 (2026-12-11, be-contract.md 14, capability "bulk"). Emre: "Maak ook mogelijk om chats te selecteren, te
 * verwijderen, als spam markeren". Chats chosen in the list go to Gmail's Trash (TRASH) or Spam (SPAM), and
 * "Ongedaan maken" brings back exactly what one call moved.
 *
 * What moves: every Gmail conversation of those chats, whole (with filing per correspondent on, the other chats'
 * share of such a conversation goes along, as in Gmail), and of it exactly the mails this server holds, which are the
 * mails the person saw: users.messages.batchModify, a thousand mails a call, through the existing Gmail write path
 * (its gate, its limits, its errors). TRASH adds the label TRASH (Gmail empties its Trash after 30 days; never a
 * permanent delete here); SPAM adds SPAM and takes INBOX off, as Gmail's "Spam melden". A mail that came in after the
 * last sync is not moved, and brings its chat back (see ThreadStore). Our own mail in those conversations goes along.
 *
 * What stays: the rows and their mails, marked (InboxThreadEntity.removedAs), so every list, count and search leaves
 * them out and an undo restores them as they were (notes, links, readings, read marks). The sync keeps a marked
 * conversation while Gmail shows none of its mails; once one of its mails is in the inbox again (restored in Gmail, a
 * new mail) it is shown again (ThreadStore.store). Thirty-one days on, a row still marked is removed here too: Gmail
 * has emptied it by then (purge()).
 *
 * Refused per chat (failed[], the rest goes on): OUTBOX, a mail of it waits in the outbox (HELD or SENDING); GONE, no
 * conversation of it the caller sees; RECONNECT, its mailbox needs a new connection; GMAIL, Gmail refused or could not
 * be reached now. When Google refuses the grant itself (the connection lacks gmail.modify) and nothing moved, the
 * answer is a 409 RECONNECT that names the mailbox to connect again.
 *
 * The undo token lives here, in memory, ten minutes, for the person who made it; a backend restart forgets it (410).
 */
@ApplicationScoped
public class ChatBulk {
    private static final Logger LOG = Logger.getLogger(ChatBulk.class);

    public static final String TRASH = "TRASH";
    public static final String SPAM = "SPAM";
    static final String OUTBOX = "OUTBOX";
    static final String GONE = "GONE";
    static final String RECONNECT = "RECONNECT";
    static final String GMAIL = "GMAIL";

    static final int MAX_CHATS = 200;
    /** The shortest time an undo token holds (the contract: "at least 60 s"); INBOX_BULK_UNDO_SECONDS, 600 by default. */
    static final int MIN_UNDO_SECONDS = 60;
    private static final int MAX_UNDOS = 500;
    /** Mails per users.messages.batchModify (Gmail's limit; GmailProvider splits a longer list the same way). */
    private static final int PER_CALL = 1_000;
    /** A row still marked after this long is removed (Gmail empties Trash and Spam after 30 days). */
    static final Duration KEEP_REMOVED = Duration.ofDays(31);
    private static final int PURGE_BATCH = 200;
    private static final int IN_LIST = 500;
    private static final List<String> WAITING = List.of(InboxOutboxEntity.HELD, InboxOutboxEntity.SENDING);
    private static final String INBOX = "INBOX";

    @Inject InboxService inbox;
    @Inject InboxProviders providers;
    @Inject OutboxView outbox;
    @Inject InboxChats chats;
    @Inject EntityManager em;
    @ConfigProperty(name = "enrosed.inbox.bulk.undo-seconds", defaultValue = "600") int undoSeconds;

    private final Map<String, Undo> undos = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    /**
     * One mailbox's share of a chat: its conversations (rows) and their Gmail conversation ids (remotes), the mails of
     * them this server holds (Gmail's ids), and which of those were in the inbox (for the undo of SPAM).
     */
    record Part(long mailboxId, List<Long> rows, List<String> remotes, List<String> mails, List<String> inbox) {}

    record ChatPlan(String key, List<Part> parts) {
        int mails() {
            return parts.stream().mapToInt(part -> part.mails().size()).sum();
        }

        int threads() {
            return parts.stream().mapToInt(part -> part.rows().size()).sum();
        }
    }

    private record Plan(List<ChatPlan> chats, List<BulkFailure> failed) {}

    private record Pin(Instant at, String by) {}

    private record Undo(String username, String action, String batch, Instant at, List<ChatPlan> chats, Map<String, Pin> pins) {}

    /** A chat's share in one mailbox, as a call takes it. */
    private record Item(ChatPlan chat, Part part) {}

    /** What one run (the move or its undo) did: the parts done per chat, the first failure per chat, the calls. */
    private static final class Outcome {
        final Map<String, List<Part>> done = new LinkedHashMap<>();
        final Map<String, String> failed = new LinkedHashMap<>();
        final Map<String, List<Part>> left = new LinkedHashMap<>();
        int calls;
        String refusedGrant;

        void done(Item item) {
            done.computeIfAbsent(item.chat().key(), ignored -> new ArrayList<>()).add(item.part());
        }

        void failed(Item item, String reason, Part rest) {
            failed.putIfAbsent(item.chat().key(), reason);
            if (rest != null) left.computeIfAbsent(item.chat().key(), ignored -> new ArrayList<>()).add(rest);
        }
    }

    /* ---------------------------------------------------------------- POST /chats/bulk */

    public BulkResult bulk(BulkInput input) {
        long started = System.nanoTime();
        if (input == null) throw new BadRequestException("Kies een of meer chats.");
        String action = action(input.action());
        List<String> keys = keys(input.chatKeys());
        boolean dry = Boolean.TRUE.equals(input.dryRun());
        String me = inbox.me();
        Plan plan = QuarkusTransaction.requiringNew().call(() -> plan(keys, me));
        if (dry) {
            BulkResult answer = new BulkResult(plan.chats().size(), mails(plan.chats()), threads(plan.chats()), 0,
                    List.copyOf(plan.failed()), null);
            log(action, "dry run", keys.size(), answer, 0, started);
            return answer;
        }
        String batch = randomText(12);
        Instant now = Instant.now();
        Outcome outcome = new Outcome();
        for (Map.Entry<Long, List<Item>> box : byMailbox(plan.chats()).entrySet()) {
            move(box.getKey(), box.getValue(), action, me, batch, now, outcome);
        }
        List<ChatPlan> moved = new ArrayList<>();
        for (ChatPlan chat : plan.chats()) {
            List<Part> parts = outcome.done.get(chat.key());
            /* A chat whose conversations an earlier chat of this call took along (filing per correspondent) is done. */
            if (parts == null && chat.parts().isEmpty() && !outcome.failed.containsKey(chat.key())) parts = List.of();
            if (parts != null) moved.add(new ChatPlan(chat.key(), List.copyOf(parts)));
        }
        if (moved.stream().allMatch(chat -> chat.parts().isEmpty()) && outcome.refusedGrant != null) {
            log(action, "refused", keys.size(), new BulkResult(0, 0, 0, 0, failures(plan.failed(), outcome.failed), null),
                    outcome.calls, started);
            throw new InboxRefusal(409, InboxCodes.RECONNECT, "Google laat deze koppeling geen mails verplaatsen in "
                    + outcome.refusedGrant + ". Koppel die mailbox opnieuw (Mail, Instellingen) en sta de toegang tot Gmail toe.",
                    Map.of("mailbox", outcome.refusedGrant));
        }
        Map<String, Pin> pins = moved.isEmpty() ? Map.of() : unpin(moved.stream().map(ChatPlan::key).toList(), now);
        String token = null;
        if (moved.stream().anyMatch(chat -> !chat.parts().isEmpty())) {
            token = randomText(18);
            remember(token, new Undo(me, action, batch, now, List.copyOf(moved), pins));
        }
        chats.forgetFound();
        int done = (int) moved.stream().filter(chat -> !outcome.failed.containsKey(chat.key())).count();
        BulkResult answer = new BulkResult(moved.size(), mails(moved), threads(moved), done,
                failures(plan.failed(), outcome.failed), token);
        log(action, "moved", keys.size(), answer, outcome.calls, started);
        return answer;
    }

    /** One mailbox's share of a move, a thousand mails a call at most; a chat is never split over two calls. */
    private void move(long mailboxId, List<Item> items, String action, String me, String batch, Instant now, Outcome outcome) {
        InboxMailboxEntity mailbox = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.findById(mailboxId));
        if (mailbox == null || !InboxMailboxEntity.CONNECTED.equals(mailbox.status)) {
            for (Item item : items) outcome.failed(item, RECONNECT, null);
            return;
        }
        MailProvider provider = providers.of(mailbox);
        boolean gmail = !mailbox.isDemo();
        String stop = null;
        for (List<Item> pack : packs(items)) {
            if (stop != null) {
                for (Item item : pack) outcome.failed(item, stop, null);
                continue;
            }
            List<String> mails = collect(pack, Part::mails);
            List<String> remotes = collect(pack, Part::remotes);
            boolean sent = false;
            ThreadStore.park(mailboxId, remotes);
            try {
                if (!mails.isEmpty()) {
                    if (gmail) outcome.calls += calls(mails.size());
                    sent = true;
                    provider.modifyMessageLabels(mailbox, mails, added(action), taken(action));
                }
                Set<String> movedMails = new HashSet<>(mails);
                txRetry(() -> mark(pack, movedMails, action, me, batch, now));
                for (Item item : pack) outcome.done(item);
            } catch (GmailException failure) {
                LOG.warnf("Inbox: bulk %s in mailbox %d: Gmail refused a call (%s); %d chat(s) not moved", action, mailboxId,
                        failure.describe(), pack.size());
                /* A list longer than one call may be half done, and a call without an answer may have arrived. */
                if (failure.maybeDelivered() || mails.size() > PER_CALL) revert(provider, mailbox, pack, action, outcome);
                String reason = failure.needsReconnect() ? RECONNECT : GMAIL;
                if (failure.needsReconnect()) {
                    providers.failed(mailboxId, failure);
                    if (failure.code() == GmailException.Code.FORBIDDEN) outcome.refusedGrant = mailbox.email;
                    stop = RECONNECT;
                } else if (failure.stopsTick()) {
                    /* Google asked to wait or is down: no more calls to this mailbox in this request. */
                    stop = GMAIL;
                }
                for (Item item : pack) outcome.failed(item, reason, null);
            } catch (RuntimeException failure) {
                /* The mark could not be written: what Gmail moved goes back, or the sync would remove the rows. */
                LOG.warnf("Inbox: bulk %s in mailbox %d: %s; %d chat(s) not moved", action, mailboxId,
                        failure.getClass().getSimpleName(), pack.size());
                if (sent) revert(provider, mailbox, pack, action, outcome);
                for (Item item : pack) outcome.failed(item, GMAIL, null);
            } finally {
                ThreadStore.unpark(mailboxId, remotes);
            }
        }
    }

    /**
     * The rows of a pack marked as moved. A row that holds a mail this call did not move (it came in meanwhile) stays
     * shown: that mail is in the inbox, so the chat is back (the rule of ThreadStore); its moved mails go at the next sync.
     */
    private Void mark(List<Item> pack, Set<String> moved, String action, String me, String batch, Instant now) {
        for (Item item : pack) {
            for (Long id : item.part().rows()) {
                InboxThreadEntity row = InboxThreadEntity.findById(id);
                if (row == null || row.removedAs != null) continue;
                List<String> stored = em.createQuery("select m.remoteId from InboxMessageEntity m where m.threadId = :id", String.class)
                        .setParameter("id", id).getResultList();
                if (!moved.containsAll(stored)) continue;
                row.removedAs = action;
                row.removedAt = now;
                row.removedBy = me;
                row.removedBatch = batch;
                row.updatedAt = now;
            }
        }
        return null;
    }

    /** Best effort: Gmail's labels of a pack as they were before the move (a failure is logged; the sync settles the rest). */
    private void revert(MailProvider provider, InboxMailboxEntity mailbox, List<Item> pack, String action, Outcome outcome) {
        List<String> mails = collect(pack, Part::mails);
        boolean gmail = !mailbox.isDemo();
        try {
            if (!mails.isEmpty()) {
                if (gmail) outcome.calls += calls(mails.size());
                provider.modifyMessageLabels(mailbox, mails, List.of(), List.of(action));
            }
            List<String> inboxed = collect(pack, Part::inbox);
            if (SPAM.equals(action) && !inboxed.isEmpty()) {
                if (gmail) outcome.calls += calls(inboxed.size());
                provider.modifyMessageLabels(mailbox, inboxed, List.of(INBOX), List.of());
            }
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: bulk %s in mailbox %d: the labels could not be put back (%s)", action, mailbox.id,
                    failure instanceof GmailException refused ? refused.describe() : failure.getClass().getSimpleName());
        }
    }

    /* ---------------------------------------------------------------- POST /chats/bulk/undo */

    public BulkResult undo(BulkUndoInput input) {
        long started = System.nanoTime();
        String token = input == null || input.undoToken() == null ? "" : input.undoToken().strip();
        if (token.isEmpty() || token.length() > 64) throw new BadRequestException("Geef het undoToken mee.");
        String me = inbox.me();
        Undo undo = undos.remove(token);
        if (undo == null || expired(undo, Instant.now()) || !undo.username().equals(me)) {
            /* Someone else's token stays for its owner. */
            if (undo != null && !expired(undo, Instant.now()) && !undo.username().equals(me)) undos.putIfAbsent(token, undo);
            throw new InboxRefusal(410, InboxCodes.UNDO_EXPIRED, "Ongedaan maken kan niet meer: die tijd is voorbij.");
        }
        Instant now = Instant.now();
        Outcome outcome = new Outcome();
        for (Map.Entry<Long, List<Item>> box : byMailbox(undo.chats()).entrySet()) {
            restore(box.getKey(), box.getValue(), undo, now, outcome);
        }
        List<ChatPlan> back = new ArrayList<>();
        for (ChatPlan chat : undo.chats()) {
            List<Part> parts = outcome.done.get(chat.key());
            if (parts == null && chat.parts().isEmpty()) parts = List.of();
            if (parts != null) back.add(new ChatPlan(chat.key(), List.copyOf(parts)));
        }
        repin(back.stream().filter(chat -> !outcome.failed.containsKey(chat.key())).map(ChatPlan::key).toList(), undo.pins(), now);
        if (!outcome.left.isEmpty()) {
            /* What could not be put back can be tried again with the same token, until its time is over. */
            List<ChatPlan> rest = new ArrayList<>();
            outcome.left.forEach((key, parts) -> rest.add(new ChatPlan(key, List.copyOf(parts))));
            Map<String, Pin> pins = new HashMap<>();
            undo.pins().forEach((key, pin) -> {
                if (outcome.left.containsKey(key)) pins.put(key, pin);
            });
            remember(token, new Undo(undo.username(), undo.action(), undo.batch(), undo.at(), rest, pins));
        }
        chats.forgetFound();
        int done = (int) back.stream().filter(chat -> !outcome.failed.containsKey(chat.key())).count();
        List<BulkFailure> failed = failures(List.of(), outcome.failed);
        BulkResult answer = new BulkResult(back.size(), mails(back), threads(back), done, failed, null);
        log(undo.action(), "undone", undo.chats().size(), answer, outcome.calls, started);
        return answer;
    }

    /** One mailbox's share of an undo: the labels back in Gmail first, then the rows of this call shown again. */
    private void restore(long mailboxId, List<Item> items, Undo undo, Instant now, Outcome outcome) {
        InboxMailboxEntity mailbox = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.findById(mailboxId));
        if (mailbox == null || !InboxMailboxEntity.CONNECTED.equals(mailbox.status)) {
            for (Item item : items) outcome.failed(item, RECONNECT, item.part());
            return;
        }
        MailProvider provider = providers.of(mailbox);
        boolean gmail = !mailbox.isDemo();
        String stop = null;
        for (List<Item> pack : packs(items)) {
            if (stop != null) {
                for (Item item : pack) outcome.failed(item, stop, item.part());
                continue;
            }
            List<String> mails = collect(pack, Part::mails);
            List<String> remotes = collect(pack, Part::remotes);
            ThreadStore.park(mailboxId, remotes);
            try {
                boolean labelsBack = false;
                try {
                    if (!mails.isEmpty()) {
                        if (gmail) outcome.calls += calls(mails.size());
                        provider.modifyMessageLabels(mailbox, mails, List.of(), List.of(undo.action()));
                    }
                    labelsBack = true;
                    txRetry(() -> show(pack, undo.batch(), now));
                    List<String> inboxed = collect(pack, Part::inbox);
                    if (SPAM.equals(undo.action()) && !inboxed.isEmpty()) {
                        if (gmail) outcome.calls += calls(inboxed.size());
                        provider.modifyMessageLabels(mailbox, inboxed, List.of(INBOX), List.of());
                    }
                    for (Item item : pack) outcome.done(item);
                } catch (GmailException failure) {
                    LOG.warnf("Inbox: undo of a bulk %s in mailbox %d: Gmail refused a call (%s); %d chat(s) not back",
                            undo.action(), mailboxId, failure.describe(), pack.size());
                    String reason = failure.needsReconnect() ? RECONNECT : GMAIL;
                    if (failure.needsReconnect()) {
                        providers.failed(mailboxId, failure);
                        stop = RECONNECT;
                    } else if (failure.stopsTick()) {
                        stop = GMAIL;
                    }
                    for (Item item : pack) {
                        /* Out of Trash or Spam already, only the inbox label is left to put back. */
                        Part rest = labelsBack ? new Part(mailboxId, item.part().rows(), item.part().remotes(), List.of(),
                                item.part().inbox()) : item.part();
                        if (labelsBack) outcome.done(item);
                        outcome.failed(item, reason, rest);
                    }
                }
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: undo of a bulk %s in mailbox %d: %s; %d chat(s) not back", undo.action(), mailboxId,
                        failure.getClass().getSimpleName(), pack.size());
                for (Item item : pack) outcome.failed(item, GMAIL, item.part());
            } finally {
                ThreadStore.unpark(mailboxId, remotes);
            }
        }
    }

    /** The rows this call marked, shown again; a row marked by a later call, or back already, is left as it is. */
    private Void show(List<Item> pack, String batch, Instant now) {
        for (Item item : pack) {
            for (Long id : item.part().rows()) {
                InboxThreadEntity row = InboxThreadEntity.findById(id);
                if (row != null && batch.equals(row.removedBatch)) ThreadStore.clearRemoved(row, now);
            }
        }
        return null;
    }

    /* ---------------------------------------------------------------- the plan */

    /**
     * Per chat what goes, in the order asked: its conversations the caller sees, each with every row of its Gmail
     * conversation (whole), their mails, and the mailboxes they are in; or why it cannot go now.
     */
    private Plan plan(List<String> keys, String me) {
        Map<Long, InboxMailboxEntity> boxById = new LinkedHashMap<>();
        for (InboxMailboxEntity box : inbox.visibleMailboxes(me)) boxById.put(box.id, box);
        List<Long> boxes = List.copyOf(boxById.keySet());
        List<ChatPlan> planned = new ArrayList<>();
        List<BulkFailure> failed = new ArrayList<>();
        if (boxes.isEmpty()) {
            for (String key : keys) failed.add(new BulkFailure(key, GONE));
            return new Plan(planned, failed);
        }
        /* What waits in the outbox (HELD, SENDING): by the chat it stands in now and by its conversation. */
        Set<String> waitingKeys = new HashSet<>();
        Set<Long> waitingRows = new HashSet<>();
        for (InboxOutboxEntity item : em.createQuery("select o from InboxOutboxEntity o where o.mailboxId in :boxes"
                        + " and o.state in :waiting", InboxOutboxEntity.class)
                .setParameter("boxes", boxes).setParameter("waiting", WAITING).getResultList()) {
            OutboxView.Place place = outbox.place(item);
            if (place.chatKey() != null) waitingKeys.add(place.chatKey());
            if (item.chatKey != null) waitingKeys.add(item.chatKey);
            if (place.threadId() != null) waitingRows.add(place.threadId());
            if (item.threadId != null) waitingRows.add(item.threadId);
        }
        Set<Long> taken = new HashSet<>();
        for (String text : keys) {
            InboxChats.Key key = InboxChats.Key.parse(text);
            List<InboxThreadEntity> own = ChatSearch.bindChat(em.createQuery("select t from InboxThreadEntity t where "
                    + ChatSearch.chatHql(key) + " order by t.id", InboxThreadEntity.class), key, boxes).getResultList();
            if (own.isEmpty()) {
                failed.add(new BulkFailure(text, GONE));
                continue;
            }
            List<InboxThreadEntity> rows = whole(own);
            if (waitingKeys.contains(text) || rows.stream().anyMatch(row -> waitingRows.contains(row.id))) {
                failed.add(new BulkFailure(text, OUTBOX));
                continue;
            }
            if (rows.stream().anyMatch(row -> !connected(boxById.get(row.mailboxId)))) {
                failed.add(new BulkFailure(text, RECONNECT));
                continue;
            }
            Map<Long, List<InboxThreadEntity>> byBox = new TreeMap<>();
            for (InboxThreadEntity row : rows) {
                if (taken.add(row.id)) byBox.computeIfAbsent(row.mailboxId, ignored -> new ArrayList<>()).add(row);
            }
            List<Part> parts = new ArrayList<>();
            byBox.forEach((box, list) -> parts.add(part(box, list)));
            planned.add(new ChatPlan(text, List.copyOf(parts)));
        }
        return new Plan(planned, failed);
    }

    /** These rows with every other shown row of their Gmail conversations (filing per correspondent), by id. */
    private List<InboxThreadEntity> whole(List<InboxThreadEntity> own) {
        Map<Long, Set<String>> remotes = new TreeMap<>();
        for (InboxThreadEntity row : own) remotes.computeIfAbsent(row.mailboxId, ignored -> new LinkedHashSet<>()).add(row.remoteId);
        Map<Long, InboxThreadEntity> all = new TreeMap<>();
        for (InboxThreadEntity row : own) all.put(row.id, row);
        for (Map.Entry<Long, Set<String>> box : remotes.entrySet()) {
            for (List<String> some : chunks(List.copyOf(box.getValue()))) {
                for (InboxThreadEntity row : em.createQuery("select t from InboxThreadEntity t where t.mailboxId = :box"
                                + " and t.remoteId in :remotes and " + InboxThreadEntity.SHOWN, InboxThreadEntity.class)
                        .setParameter("box", box.getKey()).setParameter("remotes", some).getResultList()) {
                    all.putIfAbsent(row.id, row);
                }
            }
        }
        return List.copyOf(all.values());
    }

    private Part part(long box, List<InboxThreadEntity> rows) {
        List<Long> ids = rows.stream().map(row -> row.id).toList();
        List<String> remotes = rows.stream().map(row -> row.remoteId).distinct().toList();
        List<String> mails = new ArrayList<>();
        List<String> inboxed = new ArrayList<>();
        for (List<Long> some : chunks(ids)) {
            for (Object[] mail : em.createQuery("select m.remoteId, m.labels from InboxMessageEntity m where m.threadId in :ids"
                            + " order by m.id", Object[].class).setParameter("ids", some).getResultList()) {
                String remoteId = (String) mail[0];
                if (remoteId == null || remoteId.isBlank()) continue;
                mails.add(remoteId);
                if (ThreadStore.hasLabel((String) mail[1], INBOX)) inboxed.add(remoteId);
            }
        }
        return new Part(box, ids, remotes, List.copyOf(mails), List.copyOf(inboxed));
    }

    private static boolean connected(InboxMailboxEntity box) {
        return box != null && InboxMailboxEntity.CONNECTED.equals(box.status);
    }

    /* ---------------------------------------------------------------- pins */

    /**
     * Vastmaken is for the whole team: a chat that has no shown conversation left in any mailbox gives its pin up (it
     * would take one of the three places unseen). The pins taken off, for the undo.
     */
    private Map<String, Pin> unpin(List<String> keys, Instant now) {
        try {
            return QuarkusTransaction.requiringNew().call(() -> {
                Map<String, Pin> pins = new HashMap<>();
                List<Long> everywhere = em.createQuery("select b.id from InboxMailboxEntity b", Long.class).getResultList();
                for (String text : keys) {
                    InboxChatEntity chat = InboxChatEntity.findById(text);
                    if (chat == null || chat.pinnedAt == null) continue;
                    InboxChats.Key key = InboxChats.Key.parse(text);
                    long shown = everywhere.isEmpty() ? 0 : ChatSearch.bindChat(em.createQuery("select count(t) from InboxThreadEntity t"
                            + " where " + ChatSearch.chatHql(key), Long.class), key, everywhere).getSingleResult();
                    if (shown > 0) continue;
                    pins.put(text, new Pin(chat.pinnedAt, chat.pinnedBy));
                    chat.pinnedAt = null;
                    chat.pinnedBy = null;
                    chat.updatedAt = now;
                }
                return pins;
            });
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: bulk: the pins of the chats moved were not taken off (%s)", failure.getClass().getSimpleName());
            return Map.of();
        }
    }

    /** The pins an undo gives back, where the chat has none now and fewer than three are taken. */
    private void repin(List<String> keys, Map<String, Pin> pins, Instant now) {
        if (pins.isEmpty() || keys.isEmpty()) return;
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                long taken = InboxChatEntity.count("pinnedAt is not null");
                for (String key : keys) {
                    Pin pin = pins.get(key);
                    if (pin == null || taken >= 3) continue;
                    InboxChatEntity chat = InboxChatEntity.findById(key);
                    if (chat == null || chat.pinnedAt != null) continue;
                    chat.pinnedAt = pin.at();
                    chat.pinnedBy = pin.by();
                    chat.updatedAt = now;
                    taken++;
                }
            });
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: undo of a bulk: the pins were not given back (%s)", failure.getClass().getSimpleName());
        }
    }

    /* ---------------------------------------------------------------- the 31-day purge */

    /**
     * A conversation still moved 31 days on is gone from Gmail too (it empties Trash and Spam after 30 days); its row
     * goes here, as the sync removes a conversation Gmail no longer has. Only marked rows, two hundred a round.
     */
    @Scheduled(identity = "inbox-bulk-purge", every = "{enrosed.inbox.bulk.purge-every}", delayed = "{enrosed.inbox.bulk.purge-delay}",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void purge() {
        try {
            Instant before = Instant.now().minus(KEEP_REMOVED);
            int removed = QuarkusTransaction.requiringNew().call(() -> {
                List<Long> ids = em.createQuery("select t.id from InboxThreadEntity t where t.removedAs is not null"
                        + " and t.removedAt < :before order by t.id", Long.class)
                        .setParameter("before", before).setMaxResults(PURGE_BATCH).getResultList();
                for (Long id : ids) ThreadStore.deleteThread(id);
                return ids.size();
            });
            if (removed > 0) LOG.infof("Inbox: %d conversation(s) moved to Trash or Spam more than 31 days ago removed", removed);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the purge of conversations moved to Trash or Spam failed (%s)", failure.getClass().getSimpleName());
        }
    }

    /* ---------------------------------------------------------------- helpers */

    private static String action(String value) {
        String action = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
        if (!TRASH.equals(action) && !SPAM.equals(action)) throw new BadRequestException("Kies TRASH of SPAM.");
        return action;
    }

    /** The keys asked, each once, as the lists spell them; 1..200, an unknown key is a 400. */
    private static List<String> keys(List<String> asked) {
        if (asked == null || asked.isEmpty()) throw new BadRequestException("Kies een of meer chats.");
        if (asked.size() > MAX_CHATS * 2) throw new BadRequestException("Kies hoogstens 200 chats.");
        Set<String> keys = new LinkedHashSet<>();
        for (String raw : asked) keys.add(InboxChats.Key.parse(raw).text());
        if (keys.size() > MAX_CHATS) throw new BadRequestException("Kies hoogstens 200 chats.");
        return List.copyOf(keys);
    }

    private static List<String> added(String action) {
        return List.of(action);
    }

    /** SPAM takes the mails out of the inbox, as Gmail's "Spam melden"; TRASH takes nothing off. */
    private static List<String> taken(String action) {
        return SPAM.equals(action) ? List.of(INBOX) : List.of();
    }

    private static Map<Long, List<Item>> byMailbox(List<ChatPlan> planned) {
        Map<Long, List<Item>> byBox = new TreeMap<>();
        for (ChatPlan chat : planned) {
            for (Part part : chat.parts()) byBox.computeIfAbsent(part.mailboxId(), ignored -> new ArrayList<>()).add(new Item(chat, part));
        }
        return byBox;
    }

    /** Items in calls of at most a thousand mails; an item larger than that is a call of its own (split by the provider). */
    private static List<List<Item>> packs(List<Item> items) {
        List<List<Item>> packs = new ArrayList<>();
        List<Item> current = new ArrayList<>();
        int size = 0;
        for (Item item : items) {
            int mails = item.part().mails().size();
            if (!current.isEmpty() && size + mails > PER_CALL) {
                packs.add(current);
                current = new ArrayList<>();
                size = 0;
            }
            current.add(item);
            size += mails;
        }
        if (!current.isEmpty()) packs.add(current);
        return packs;
    }

    private static List<String> collect(List<Item> pack, java.util.function.Function<Part, List<String>> what) {
        Set<String> all = new LinkedHashSet<>();
        for (Item item : pack) all.addAll(what.apply(item.part()));
        return List.copyOf(all);
    }

    private static int calls(int mails) {
        return (mails + PER_CALL - 1) / PER_CALL;
    }

    private static <T> List<List<T>> chunks(List<T> all) {
        List<List<T>> chunks = new ArrayList<>();
        for (int start = 0; start < all.size(); start += IN_LIST) chunks.add(all.subList(start, Math.min(all.size(), start + IN_LIST)));
        return chunks;
    }

    private static int mails(List<ChatPlan> planned) {
        return planned.stream().mapToInt(ChatPlan::mails).sum();
    }

    private static int threads(List<ChatPlan> planned) {
        return planned.stream().mapToInt(ChatPlan::threads).sum();
    }

    /** The plan's refusals first, then what failed on the way (a chat once). */
    private static List<BulkFailure> failures(List<BulkFailure> planned, Map<String, String> onTheWay) {
        List<BulkFailure> all = new ArrayList<>(planned);
        onTheWay.forEach((key, reason) -> all.add(new BulkFailure(key, reason)));
        return List.copyOf(all);
    }

    /** A write that met a lock conflict (a sync tick on the same rows) is tried once more in a fresh transaction. */
    private static <T> T txRetry(Supplier<T> work) {
        try {
            return QuarkusTransaction.requiringNew().call(work::get);
        } catch (RuntimeException first) {
            if (!ThreadStore.lockConflict(first)) throw first;
            return QuarkusTransaction.requiringNew().call(work::get);
        }
    }

    private String randomText(int bytes) {
        byte[] value = new byte[bytes];
        random.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    private boolean expired(Undo undo, Instant now) {
        return undo.at().plusSeconds(Math.max(MIN_UNDO_SECONDS, undoSeconds)).isBefore(now);
    }

    /** Kept as long as the undo holds (ten minutes); the oldest go first when there are too many. */
    private void remember(String token, Undo undo) {
        Instant now = Instant.now();
        undos.values().removeIf(old -> expired(old, now));
        while (undos.size() >= MAX_UNDOS) {
            undos.entrySet().stream().min(java.util.Comparator.comparing(entry -> entry.getValue().at()))
                    .ifPresent(oldest -> undos.remove(oldest.getKey()));
        }
        undos.put(token, undo);
    }

    /** One INFO line per call: the action, the counts and the time. Never a key, a subject or an address. */
    private static void log(String action, String what, int asked, BulkResult answer, int calls, long started) {
        Map<String, Integer> reasons = new TreeMap<>();
        for (BulkFailure failure : answer.failed()) reasons.merge(failure.reason(), 1, Integer::sum);
        LOG.infof("Inbox: bulk %s (%s): %d chat(s) asked, %d chat(s), %d done, %d failed%s, %d conversation(s), %d mail(s),"
                        + " %d Gmail call(s), %d ms", action, what, asked, answer.chats(), answer.done(), answer.failed().size(),
                reasons.isEmpty() ? "" : " " + reasons, answer.threads(), answer.mails(), calls,
                (System.nanoTime() - started) / 1_000_000);
    }
}
