package be.enrosed.inbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Turns what a provider read into rows, for both providers: messages added or updated, bodies sanitised, the thread's
 * aggregates recomputed, the party looked up and the work state moved by the rules of the Inbox. Runs inside the
 * caller's (short) transaction.
 */
@ApplicationScoped
public class ThreadStore {
    /** SEED: the example mailbox's starting conversations, stored as mail that just came in but without ringing a phone. */
    public enum Origin { BACKFILL, INCREMENTAL, OPEN, SEND, SEED }

    public record Stored(Long threadId, List<InboxMessageEntity> added, boolean removed) {}

    private static final Set<String> HIDDEN_LABELS = Set.of("SPAM", "TRASH", "DRAFT", "CHAT");
    private static final Set<String> BULK_CATEGORIES = Set.of("CATEGORY_PROMOTIONS", "CATEGORY_SOCIAL",
            "CATEGORY_FORUMS", "CATEGORY_UPDATES");
    private static final Pattern AUTOMATED_LOCAL = Pattern.compile(
            "^(no[-_.]?reply|do[-_.]?not[-_.]?reply|mailer[-_.]?daemon|postmaster|notifications?|newsletters?|bounces?"
                    + "|noreply[-_.].*|no-reply[-_.].*|bounce[-_.+].*|notification[-_.].*|newsletter[-_.].*|news|info-noreply)$");
    private static final Duration BACKFILL_OPEN_WINDOW = Duration.ofDays(14);
    public static final String NO_SUBJECT = "(geen onderwerp)";
    static final int MAX_TEXT_CHARS = 200_000;

    /** Only mail that came in within this window rings a phone: a mailbox read in after days stays silent. */
    private static final Duration PUSH_WINDOW = Duration.ofMinutes(15);

    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(ThreadStore.class);

    private final InboxDirectory directory;
    private final InboxConfig config;
    private final ObjectMapper json;
    private final jakarta.persistence.EntityManager em;
    private final jakarta.enterprise.event.Event<InboxPush.NewMail> newMail;
    /* Round 9 (be-build.md 4.1 B2, B3): what the packages hear of a store, and the rule per sender of be-fast. */
    private final jakarta.enterprise.inject.Instance<StoreListener> listenerBeans;
    private final SenderRules senderRules;
    /** The listeners, resolved once (application scoped), in the order of their class names: every store alike. */
    private volatile List<StoreListener> listeners;

    public ThreadStore(InboxDirectory directory, InboxConfig config, ObjectMapper json, jakarta.persistence.EntityManager em,
                       jakarta.enterprise.event.Event<InboxPush.NewMail> newMail,
                       jakarta.enterprise.inject.Instance<StoreListener> listenerBeans, SenderRules senderRules) {
        this.directory = directory;
        this.config = config;
        this.json = json;
        this.em = em;
        this.newMail = newMail;
        this.listenerBeans = listenerBeans;
        this.senderRules = senderRules;
    }

    /** Our own addresses: every mailbox, their aliases and anything at the own domains. */
    public record Own(Set<String> addresses, List<String> domains) {
        public boolean contains(String email) {
            if (email == null) return false;
            String value = email.toLowerCase(Locale.ROOT);
            if (addresses.contains(value)) return true;
            String domain = InboxDirectory.domainOf(value);
            return domain != null && domains.contains(domain);
        }
    }

    /**
     * Notices 2026-12-18 (Emre: "waarom zie ik deze mail niet op de mail app?"): a mail of ours to ourselves only that
     * sits in the inbox is one of the ERP's own notices ("Offerte ENR-2026-0047 afgewezen", "Nieuwe websitebestelling
     * ..."): the ERP sends them as hello@ to hello@ through the mailbox itself, so Gmail gives them SENT and INBOX. Such a
     * mail comes in: direction IN, automatic, unread as Gmail says, in Meldingen. The rule: its From is ours, every To,
     * Cc and Reply-To is ours, it has at least one To or Cc, and it carries Gmail's INBOX label (with or without SENT).
     * A copy of a mail we sent to someone outside (a customer among the recipients) is no notice: it stays ours (OUT).
     */
    static boolean ownNotice(String fromEmail, List<RemoteMail.Address> to, List<RemoteMail.Address> cc,
                             List<RemoteMail.Address> replyTo, boolean inInbox, Own own) {
        if (!inInbox || fromEmail == null || fromEmail.isBlank() || !own.contains(fromEmail.strip())) return false;
        boolean anyRecipient = false;
        for (List<RemoteMail.Address> list : List.of(to, cc)) {
            for (RemoteMail.Address address : list) {
                if (address.email() == null || address.email().isBlank()) continue;
                if (!own.contains(address.email().strip())) return false;
                anyRecipient = true;
            }
        }
        for (RemoteMail.Address address : replyTo) {
            if (address.email() != null && !address.email().isBlank() && !own.contains(address.email().strip())) return false;
        }
        return anyRecipient;
    }

    /**
     * A mail the Mail app's outbox sent (its Message-ID "<r9.…>", or an outbox item that knows its Gmail id): what we
     * wrote ourselves, also to a colleague, stays ours (OUT), so SendStore finds it again and no item is ever sent twice.
     */
    static boolean outboxMail(long mailboxId, String remoteId, String rfcMessageId) {
        if (rfcMessageId != null && rfcMessageId.strip().startsWith("<r9.")) return true;
        if (remoteId == null) return false;
        return InboxOutboxEntity.count("mailboxId = ?1 and sentRemoteId = ?2", mailboxId, remoteId) > 0;
    }

    public Own own() {
        Set<String> addresses = new HashSet<>();
        for (InboxMailboxEntity mailbox : InboxMailboxEntity.<InboxMailboxEntity>listAll()) {
            addresses.add(mailbox.email);
            for (String alias : MailAddresses.stringList(json, mailbox.aliases)) addresses.add(alias.toLowerCase(Locale.ROOT));
        }
        return new Own(addresses, config.ownDomains());
    }

    /**
     * store() in a transaction of its own. Two writers can meet on the same new message (the sync and a send in the
     * same moment): the loser hits the unique key, and one retry in a fresh transaction reads what the winner stored.
     * So does a store that lost a lock conflict (be-final): the database ends a deadlock by refusing one of the two
     * transactions, and a store that fails is skipped by the sync until the Gmail conversation changes again.
     */
    public Stored storeInNewTransaction(InboxMailboxEntity mailbox, RemoteMail.Thread remote, Origin origin) {
        try {
            return QuarkusTransaction.requiringNew().call(() -> store(mailbox, remote, origin));
        } catch (RuntimeException first) {
            RuntimeException failure = first;
            boolean legs = config.legsEnabled();
            /* Round 9 (be-legs, review F2): with filing per correspondent on, every failure gets the second try with
               filing (a click or another store may have changed a part of this conversation in the same moment); with it
               off only the unique-key race does, as before round 9, and a lock conflict (be-final): a deadlock with the
               clean pass or another writer of the same rows. */
            String conflict = lockState(first);
            if (legs || uniqueViolation(first) || conflict != null) {
                if (conflict != null) {
                    LOG.infof("Inbox: conversation %s of mailbox %d met a lock conflict (SQL state %s); a second try in a"
                            + " new transaction", remote.remoteId(), mailbox.id, conflict);
                }
                try {
                    return QuarkusTransaction.requiringNew().call(() -> store(mailbox, remote, origin));
                } catch (RuntimeException second) {
                    failure = second;
                }
            }
            /* Round 9 (be-legs, be-build.md 9.3): filing per correspondent never keeps a conversation out. The last try
               stores the mails without filing them: a conversation of one row as before round 9; one that has parts keeps
               them, never merged because something failed (review F2). The conversation's next store files it again. */
            if (!legs) throw failure;
            LOG.warnf("Inbox: conversation %s of mailbox %d was not filed per correspondent (%s); stored without filing",
                    remote.remoteId(), mailbox.id, failure.getClass().getSimpleName());
            return QuarkusTransaction.requiringNew().call(() -> store(mailbox, remote, origin, true));
        }
    }

    /**
     * Round 9 (be-legs): a conversation the refile pass could not file per correspondent stays as it is: its mails get
     * the peer "" (none known) where they have none, so the pass does not take it up again and again (its next store
     * tries again). Best effort, in a transaction of its own.
     */
    public void markUnfiled(long mailboxId, String remoteId) {
        try {
            QuarkusTransaction.requiringNew().run(() -> InboxMessageEntity.update("peerEmail = '' where peerEmail is null and threadId in"
                    + " (select t.id from InboxThreadEntity t where t.mailboxId = ?1 and t.remoteId = ?2)", mailboxId, remoteId));
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: conversation %s of mailbox %d not marked (%s)", remoteId, mailboxId, failure.getClass().getSimpleName());
        }
    }

    static boolean uniqueViolation(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.hibernate.exception.ConstraintViolationException) return true;
            if (cause instanceof java.sql.SQLException sql && "23505".equals(sql.getSQLState())) return true;
        }
        return false;
    }

    /** A lock conflict a fresh transaction can win: a deadlock (40P01), a serialization failure (40001), a lock not available (55P03). */
    static boolean lockConflict(Throwable failure) {
        return lockState(failure) != null;
    }

    /**
     * The SQL state of the lock conflict a failure carries, null: none. It is looked for in the causes, the suppressed
     * exceptions (the transaction manager adds a commit's failures to its RollbackException both ways) and a JDBC
     * exception's next ones (a batch update), at most 64 exceptions.
     */
    static String lockState(Throwable failure) {
        java.util.ArrayDeque<Throwable> waiting = new java.util.ArrayDeque<>();
        Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        if (failure != null) waiting.add(failure);
        while (!waiting.isEmpty() && seen.size() < 64) {
            Throwable each = waiting.poll();
            if (!seen.add(each)) continue;
            if (each instanceof java.sql.SQLException sql) {
                String state = sql.getSQLState();
                if ("40P01".equals(state) || "40001".equals(state) || "55P03".equals(state)) return state;
                if (sql.getNextException() != null) waiting.add(sql.getNextException());
            }
            if (each.getCause() != null) waiting.add(each.getCause());
            for (Throwable suppressed : each.getSuppressed()) waiting.add(suppressed);
        }
        return null;
    }

    public Stored store(InboxMailboxEntity mailbox, RemoteMail.Thread remote, Origin origin) {
        return store(mailbox, remote, origin, false);
    }

    /**
     * unfiled: the mails are stored without filing them (storeInNewTransaction's last try): a conversation of one row as
     * before round 9, one that has parts in its parts (storeParts), whatever INBOX_LEGS_ENABLED says.
     * Round 9 (be-legs): a Gmail conversation can have several rows, one per correspondent (be-build.md 9). With the
     * switch off, or when its mails have one correspondent, it is one row and everything below runs as before round 9
     * (several rows are first merged into the oldest one). Else file() stores it per correspondent.
     */
    Stored store(InboxMailboxEntity mailbox, RemoteMail.Thread remote, Origin origin, boolean unfiled) {
        /* The mailbox may have been removed while this tick read Gmail: then the work is dropped. The shared lock
           makes a removal wait for this store (and a store wait for a running removal), so no rows are orphaned. */
        if (InboxMailboxEntity.findById(mailbox.id, jakarta.persistence.LockModeType.PESSIMISTIC_READ) == null) {
            return new Stored(null, List.of(), true);
        }
        Own own = own();
        Instant now = Instant.now();
        List<RemoteMail.Message> kept = remote.messages().stream()
                .filter(message -> message.labels() == null || message.labels().stream().noneMatch(HIDDEN_LABELS::contains))
                .toList();
        /* Every row of this Gmail conversation, the oldest first; the oldest is the one an unfiled conversation uses. */
        List<InboxThreadEntity> rows = new ArrayList<>(InboxThreadEntity.<InboxThreadEntity>list(
                "mailboxId = ?1 and remoteId = ?2 order by id", mailbox.id, remote.remoteId()));
        InboxThreadEntity thread = rows.isEmpty() ? null : rows.get(0);
        /* UX round 3 (ChatBulk): a conversation moved to Gmail's Trash or Spam from the chats keeps its rows while
           Gmail shows none of its mails (and while a bulk call is moving it right now: parked). As soon as one of its
           mails is in Gmail's inbox again (restored in Gmail, or a new mail came in), it is shown again and stored as
           any conversation: what still sits in Trash or Spam then goes here, as Gmail shows it. */
        boolean held = rows.stream().anyMatch(row -> row.removedAs != null);
        if (kept.isEmpty() && (held || parked(mailbox.id, remote.remoteId()))) {
            boolean gone = held && remote.complete() && pruneHeld(rows, remote);
            return new Stored(thread == null ? null : thread.id, List.of(), gone);
        }
        if (held) bringBack(rows, now);
        if (kept.isEmpty()) {
            if (remote.complete() && thread != null) {
                for (InboxThreadEntity row : rows) deleteThread(row.id);
                return new Stored(thread.id, List.of(), true);
            }
            return new Stored(thread == null ? null : thread.id, List.of(), false);
        }
        boolean isNew = thread == null;
        String before = isNew ? null : fingerprint(thread);
        Map<Long, String> befores = new HashMap<>();
        for (InboxThreadEntity row : rows) befores.put(row.id, fingerprint(row));
        if (isNew) {
            thread = new InboxThreadEntity();
            thread.mailboxId = mailbox.id;
            thread.remoteId = remote.remoteId();
            thread.subject = NO_SUBJECT;
            thread.snippet = "";
            thread.lastMessageAt = now;
            thread.lastDirection = InboxMessageEntity.IN;
            thread.kind = InboxThreadEntity.CONVERSATION;
            thread.state = InboxThreadEntity.DONE;
            thread.counterpartName = "";
            thread.counterpartEmail = "";
            thread.participants = " ";
            thread.createdAt = now;
            thread.updatedAt = now;
            thread.persist();
            rows.add(thread);
        }
        Set<Long> rowIds = new HashSet<>();
        for (InboxThreadEntity row : rows) rowIds.add(row.id);

        List<String> remoteIds = kept.stream().map(RemoteMail.Message::remoteId).toList();
        Map<String, InboxMessageEntity> existing = new HashMap<>();
        for (InboxMessageEntity row : InboxMessageEntity.<InboxMessageEntity>list(
                "mailboxId = ?1 and remoteId in ?2", mailbox.id, remoteIds)) existing.put(row.remoteId, row);
        List<InboxMessageEntity> added = new ArrayList<>();
        boolean bodiesChanged = false;
        for (RemoteMail.Message message : kept) {
            InboxMessageEntity row = existing.get(message.remoteId());
            if (row == null) {
                row = newMessage(mailbox, thread.id, message, own, now, origin);
                row.persist();
                added.add(row);
            } else {
                String labels = labels(message.labels());
                if (!labels.equals(row.labels)) {
                    row.labels = labels;
                    row.unread = has(message.labels(), "UNREAD");
                }
                /* A mail Gmail now lists in this conversation comes here; within it, its row is the filing's choice. */
                if (!rowIds.contains(row.threadId)) row.threadId = thread.id;
            }
            if (InboxMessageEntity.IN.equals(row.direction) && message.header("List-Unsubscribe") != null) {
                row.unsubscribeUrl = MailUnsubscribe.fromHeader(message.header("List-Unsubscribe"));
            }
            if (message.body() != null && row.bodyFetchedAt == null) {
                applyBody(row, message.body(), now);
                bodiesChanged = true;
            }
        }
        if (remote.complete()) {
            List<Long> gone = InboxMessageEntity.<InboxMessageEntity>list("threadId in ?1", List.copyOf(rowIds)).stream()
                    .filter(row -> !remoteIds.contains(row.remoteId)).map(row -> row.id).toList();
            if (!gone.isEmpty()) {
                InboxAttachmentEntity.delete("messageId in ?1", gone);
                InboxMessageEntity.delete("id in ?1", gone);
            }
        }
        InboxMessageEntity.flush();

        /* Round 9 (be-legs, review F2): the last try never merges the parts of a conversation: they stay, and its new
           mails go into them without filing. */
        if (unfiled && rows.size() > 1) return storeParts(mailbox, rows, added, befores, origin, own, now, bodiesChanged);
        /* Round 9 (be-legs): filed per correspondent with the switch on; a conversation of several rows is filed too
           (with the switch off that merges them into the oldest row, which the code below then stores as always). */
        boolean merged = false;
        if ((!unfiled && config.legsEnabled()) || rows.size() > 1) {
            Stored filed = file(mailbox, remote.remoteId(), rows, added, isNew, befores, origin, own, now, bodiesChanged,
                    !unfiled && config.legsEnabled());
            if (filed != null) return filed;
            merged = rows.size() > 1;
        }

        List<InboxMessageEntity> all = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", thread.id);
        if (all.isEmpty()) {
            deleteThread(thread.id);
            return new Stored(thread.id, List.of(), true);
        }
        aggregate(thread, all, own);
        applyParty(thread, thread.leg == null ? null : peersOf(thread.id), own, all);
        thread.kind = kind(thread, all);
        applyState(thread, all, added, isNew, origin, now);
        applyInsights(thread, all, now);
        /* Round 9 (be-legs, review F4): the mails of other parts came into this row: its chat is no longer Afgehandeld
           when they are still to do or unread. */
        if (merged) bringBack(thread, now);
        InboxThreadEntity storedThread = thread;
        List<InboxMessageEntity> allRows = java.util.Collections.unmodifiableList(all);
        List<InboxMessageEntity> addedRows = java.util.Collections.unmodifiableList(added);
        tell("stored", thread.id, listener -> listener.stored(mailbox, storedThread, allRows, addedRows, origin));
        if (origin == Origin.INCREMENTAL && InboxThreadEntity.CONVERSATION.equals(thread.kind)) {
            /* New mail from outside: the phones hear of it once this transaction is in (InboxPush). */
            InboxMessageEntity fresh = null;
            for (InboxMessageEntity row : added) {
                if (InboxMessageEntity.IN.equals(row.direction) && (!row.automated || thread.partyId != null)
                        && row.sentAt.isAfter(now.minus(PUSH_WINDOW)) && (fresh == null || row.sentAt.isAfter(fresh.sentAt))) {
                    fresh = row;
                }
            }
            if (fresh != null) newMail.fire(new InboxPush.NewMail(thread.id, fresh.id));
        }
        if (isNew || bodiesChanged || !added.isEmpty() || !Objects.equals(before, fingerprint(thread))) {
            thread.updatedAt = now;
        }
        return new Stored(thread.id, added, false);
    }

    /* ================================================================ round 9: filing per correspondent (be-legs) */

    /** Whether INBOX_LEGS_ENABLED is on (filing per correspondent for what is stored from now on). */
    public boolean legsOn() {
        return config.legsEnabled();
    }

    /**
     * Whether a party change of this row must file its whole Gmail conversation again (refile) instead of looking its
     * party up on its own (applyParty). With the switch on: when the conversation has legs, or was filed per
     * correspondent before as one row of two or more people (its mails have two or more distinct peers): a new party
     * may part it, or join two parts. A conversation of one person can never be parted, so it is looked up as always
     * (review F1). Never otherwise, so a switch moves no stored mail by itself (be-build.md 11, 12.2): a conversation
     * never filed keeps today's look-up with the switch on, and with the switch off the legs a party change meets look
     * up their own party each (as a leg does) and merge at their conversation's next store or in the refile pass, the
     * step someone takes after its dry run. One marked as not fileable (every peer "", markUnfiled) is looked up as
     * always too, and filed at its next store.
     */
    public boolean refiles(InboxThreadEntity row) {
        if (!config.legsEnabled()) return false;
        if (row.leg != null) return true;
        return em.createQuery("select count(distinct m.peerEmail) from InboxMessageEntity m where m.threadId = :id"
                + " and m.peerEmail is not null and m.peerEmail <> ''", Long.class).setParameter("id", row.id).getSingleResult() >= 2;
    }

    /**
     * Files one stored Gmail conversation (its mails stored and flushed) per correspondent. Answers null when it is one
     * row after all (everything merged into its oldest row, leg null; the caller stores that row as it always did), else
     * the answer of the store. legs: the switch is on for this store (off: only the merge).
     */
    private Stored file(InboxMailboxEntity mailbox, String remoteId, List<InboxThreadEntity> rows, List<InboxMessageEntity> added,
                        boolean isNew, Map<Long, String> befores, Origin origin, Own own, Instant now, boolean bodiesChanged,
                        boolean legs) {
        List<Long> rowIds = rows.stream().map(row -> row.id).toList();
        List<InboxMessageEntity> all = InboxMessageEntity.list("threadId in ?1 order by sentAt, id", rowIds);
        if (all.isEmpty()) {
            for (InboxThreadEntity row : rows) deleteThread(row.id);
            return new Stored(rows.get(0).id, List.of(), true);
        }
        LegFiling.Plan plan = legs ? planSafely(rows, all, own) : null;
        if (legs && plan == null && rows.size() > 1) {
            /* Review F2: a filing that could not be made never merges the parts made before: they stay, and the new
               mails go into them without filing (the next store tries again). */
            return storeParts(mailbox, rows, added, befores, origin, own, now, bodiesChanged);
        }
        if (plan == null || plan.oneGroup()) {
            /* Switch off: the peers go (switching on again files the conversation anew); a plan that failed for a
               conversation of one row: "" (filed as one row, so the refile pass does not take it up again and again; its
               next store tries again). */
            merge(rows, all, legs ? (plan == null ? Map.of() : plan.peers()) : null, now);
            return null;
        }
        return settle(mailbox, remoteId, rows, plan, added, isNew, befores, origin, own, now, bodiesChanged);
    }

    /**
     * Review F2: stores a conversation that has parts without filing it (storeInNewTransaction's last try, or a filing
     * that could not be made). Nothing is merged and no stored mail changes part. A mail this store added goes to the
     * part that already holds mail with its writer (incoming), else to the part of the mail it answers, else to the
     * oldest part; its peer stays null, so the conversation's next store (or the refile pass) files it. A part left
     * without mails (Gmail deleted them) hands its notes, tasks and outbox items to the oldest part that has mails and
     * goes. Then every part is stored as store() stores its one row.
     */
    private Stored storeParts(InboxMailboxEntity mailbox, List<InboxThreadEntity> rows, List<InboxMessageEntity> added,
                              Map<Long, String> befores, Origin origin, Own own, Instant now, boolean bodiesChanged) {
        List<Long> rowIds = rows.stream().map(row -> row.id).toList();
        List<InboxMessageEntity> all = InboxMessageEntity.list("threadId in ?1 order by sentAt, id", rowIds);
        Set<Long> addedIds = new HashSet<>();
        for (InboxMessageEntity mail : added) addedIds.add(mail.id);
        Map<String, Long> partOfPeer = new HashMap<>();
        Map<String, InboxMessageEntity> byMessageId = new HashMap<>();
        for (InboxMessageEntity mail : all) {
            String id = LegFiling.messageId(mail.rfcMessageId);
            if (id != null) byMessageId.putIfAbsent(id, mail);
            if (!addedIds.contains(mail.id) && mail.peerEmail != null && !mail.peerEmail.isEmpty()) {
                partOfPeer.putIfAbsent(mail.peerEmail, mail.threadId);
            }
        }
        /* Oldest first, so an answer follows the mail it answers when both are new. */
        for (InboxMessageEntity mail : all) {
            if (!addedIds.contains(mail.id)) continue;
            Long part = null;
            if (InboxMessageEntity.IN.equals(mail.direction) && mail.fromEmail != null) {
                part = partOfPeer.get(mail.fromEmail.strip().toLowerCase(Locale.ROOT));
            }
            if (part == null) {
                InboxMessageEntity answered = byMessageId.get(LegFiling.answeredId(mail));
                if (answered != null && answered != mail) part = answered.threadId;
            }
            if (part == null || !rowIds.contains(part)) part = rows.get(0).id;
            if (!part.equals(mail.threadId)) mail.threadId = part;
        }
        InboxMessageEntity.flush();
        Map<Long, List<InboxMessageEntity>> mailsOf = new LinkedHashMap<>();
        for (InboxMessageEntity mail : all) mailsOf.computeIfAbsent(mail.threadId, ignored -> new ArrayList<>()).add(mail);
        InboxThreadEntity heir = rows.stream().filter(row -> mailsOf.containsKey(row.id)).findFirst().orElseThrow();
        Long answer = null;
        Instant answerAt = null;
        for (InboxThreadEntity row : rows) {
            List<InboxMessageEntity> mails = mailsOf.get(row.id);
            if (mails == null) {
                moveAway(row, heir, now);
                continue;
            }
            List<InboxMessageEntity> here = mails.stream().filter(mail -> addedIds.contains(mail.id)).toList();
            aggregate(row, mails, own);
            applyParty(row, row.leg == null ? null : peersOf(row.id), own, mails);
            row.kind = kind(row, mails);
            applyState(row, mails, here, false, origin, now);
            applyInsights(row, mails, now);
            List<InboxMessageEntity> rowAll = java.util.Collections.unmodifiableList(mails);
            tell("stored", row.id, listener -> listener.stored(mailbox, row, rowAll, here, origin));
            pushNew(row, here, origin, now);
            if (bodiesChanged || !here.isEmpty() || !Objects.equals(befores.get(row.id), fingerprint(row))) row.updatedAt = now;
            if (!here.isEmpty()) {
                InboxMessageEntity newest = here.get(here.size() - 1);
                if (answerAt == null || newest.sentAt.isAfter(answerAt)) {
                    answer = row.id;
                    answerAt = newest.sentAt;
                }
            }
        }
        InboxMessageEntity.flush();
        return new Stored(answer != null ? answer : heir.id, added, false);
    }

    /** The filing of one conversation; null (logged by id) when it cannot be made: the conversation is then one row. */
    private LegFiling.Plan planSafely(List<InboxThreadEntity> rows, List<InboxMessageEntity> all, Own own) {
        try {
            return new LegFiling(directory, json, own, this::applyParty).plan(rows, all);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: conversation %d was not filed per correspondent (%s); kept as one row", rows.get(0).id,
                    failure.getClass().getSimpleName());
            return null;
        }
    }

    /** OPEN before WAITING before DONE. */
    private static int openness(String state) {
        if (InboxThreadEntity.OPEN.equals(state)) return 0;
        if (InboxThreadEntity.WAITING.equals(state)) return 1;
        return 2;
    }

    /**
     * A part whose mails changed in a filing (settle): the most open work state of the rows its mails stood in before
     * (of two that wait, the earlier reminder), as merge keeps it; an assignee when it has none. from: those rows' ids
     * (the part's own row among them when it keeps mails of its own); nothing when they are none (only new mails).
     */
    private static void inherit(InboxThreadEntity row, Set<Long> from, Map<Long, Was> was) {
        Was best = null;
        for (Long id : from) {
            Was source = was.get(id);
            if (source == null) continue;
            if (best == null || openness(source.state()) < openness(best.state())
                    || (InboxThreadEntity.WAITING.equals(source.state()) && InboxThreadEntity.WAITING.equals(best.state())
                        && source.followUpOn() != null && (best.followUpOn() == null || source.followUpOn().isBefore(best.followUpOn())))) {
                best = source;
            }
            if (row.assignee == null && source.assignee() != null) row.assignee = source.assignee();
        }
        if (best == null) return;
        if (!Objects.equals(best.state(), row.state) || !Objects.equals(best.followUpOn(), row.followUpOn)) {
            row.state = best.state();
            row.followUpOn = best.followUpOn();
            row.stateChangedAt = best.changedAt();
            row.stateChangedBy = best.changedBy();
        }
    }

    /**
     * Round 9 (be-legs, review F4): a row that received mails of another part of its conversation (a split, a join, a
     * merge) stands in a chat someone may have marked Afgehandeld before those mails came there; the mark compares only
     * the times of incoming mail, so older mail would hide under Afgehandeld. When the row is still to do (not DONE) or
     * holds unread mail, the mark goes (as InboxChats.back takes it off).
     */
    private static void bringBack(InboxThreadEntity row, Instant now) {
        if (InboxThreadEntity.DONE.equals(row.state) && !row.unread) return;
        InboxChatEntity chat = InboxChatEntity.findById(InboxChats.Key.of(row).text());
        if (chat == null || chat.archivedAt == null) return;
        chat.archivedAt = null;
        chat.archivedBy = null;
        chat.updatedAt = now;
        LOG.infof("Inbox: conversation %d received mail of another part; its chat is no longer Afgehandeld", row.id);
    }

    /**
     * Every row of one Gmail conversation becomes its oldest row (be-build.md 9.1 L2): the mails, notes, tasks and outbox
     * items of the others go there; it keeps the more open state with its reminder (of two that wait, the earlier day)
     * and an assignee (a star is a label of a mail: it comes along with the mails); the others go; leg null. peers: what
     * the mails' peer_email become (null: cleared; an id that is not in it: "").
     */
    private void merge(List<InboxThreadEntity> rows, List<InboxMessageEntity> all, Map<Long, String> peers, Instant now) {
        InboxThreadEntity keep = rows.get(0);
        for (InboxMessageEntity mail : all) {
            if (!keep.id.equals(mail.threadId)) mail.threadId = keep.id;
            String peer = peers == null ? null : peers.getOrDefault(mail.id, "");
            if (!Objects.equals(peer, mail.peerEmail)) mail.peerEmail = peer;
        }
        List<InboxThreadEntity> going = rows.subList(1, rows.size());
        for (InboxThreadEntity row : going) {
            if (openness(row.state) < openness(keep.state)) {
                keep.state = row.state;
                keep.followUpOn = row.followUpOn;
                keep.stateChangedAt = row.stateChangedAt;
                keep.stateChangedBy = row.stateChangedBy;
            } else if (InboxThreadEntity.WAITING.equals(keep.state) && InboxThreadEntity.WAITING.equals(row.state)
                    && row.followUpOn != null && (keep.followUpOn == null || row.followUpOn.isBefore(keep.followUpOn))) {
                keep.followUpOn = row.followUpOn;
            }
            if (keep.assignee == null && row.assignee != null) keep.assignee = row.assignee;
        }
        if (keep.leg != null) keep.leg = null;
        InboxMessageEntity.flush();
        for (InboxThreadEntity row : going) moveAway(row, keep, now);
        if (!going.isEmpty()) keep.updatedAt = now;
        InboxMessageEntity.flush();
    }

    /**
     * A row of a Gmail conversation that no part keeps: its notes, tasks and outbox items go to `to`, any mail still in it
     * too, and its chat's own row (when it has one) hears of the change; then it goes. Inside the caller's transaction,
     * after the mails' moves were flushed.
     */
    private void moveAway(InboxThreadEntity row, InboxThreadEntity to, Instant now) {
        InboxNoteEntity.update("threadId = ?1 where threadId = ?2", to.id, row.id);
        InboxTaskEntity.update("threadId = ?1 where threadId = ?2", to.id, row.id);
        InboxOutboxEntity.update("threadId = ?1 where threadId = ?2", to.id, row.id);
        InboxOutboxEntity.update("sentThreadId = ?1 where sentThreadId = ?2", to.id, row.id);
        InboxMessageEntity.update("threadId = ?1 where threadId = ?2", to.id, row.id);
        InboxChatEntity.update("updatedAt = ?1 where chatKey = ?2", now, InboxChats.Key.of(row).text());
        row.delete();
    }

    /** What a row's work state was before a filing changed anything (settle reads the rows' states from it). */
    private record Was(String state, java.time.LocalDate followUpOn, Instant changedAt, String changedBy, String assignee) {
        static Was of(InboxThreadEntity row) {
            return new Was(row.state, row.followUpOn, row.stateChangedAt, row.stateChangedBy, row.assignee);
        }
    }

    /**
     * Stores a conversation filed in several parts: rows for the parts, legs, mails to their rows, peers; then per row
     * what store() does for its one row (aggregate, party, kind, state, insights), then the listeners per row, then the
     * push and updated_at per row. A new row of an existing conversation starts with the state, reminder and assignee
     * of the row most of its mails come from; one of a new conversation starts as store() starts one.
     * Round 9 (be-legs, review F4 and F5): a part whose mails changed in this filing (a new part, or one that gained or
     * lost mails) takes the most open state of the rows its mails stood in (as merge does: of two that wait the earlier
     * reminder; an assignee when it has none), so a "Te beantwoorden" that moves along never closes; but it is OPEN only
     * when its newest mail is not ours (a part that holds our answer last waits), unless no part would stay open. A part
     * that received mails of another part brings its chat back from Afgehandeld when it is still to do or unread.
     */
    private Stored settle(InboxMailboxEntity mailbox, String remoteId, List<InboxThreadEntity> rows, LegFiling.Plan plan,
                          List<InboxMessageEntity> added, boolean isNew, Map<Long, String> befores, Origin origin, Own own,
                          Instant now, boolean bodiesChanged) {
        List<LegFiling.Group> groups = plan.groups();
        Set<Long> addedIds = new HashSet<>();
        for (InboxMessageEntity mail : added) addedIds.add(mail.id);
        /* Before anything moves: the mails each row held (not the ones this store added: they stood nowhere yet), the
           rows each part's mails come from, and each row's work state. */
        Map<Long, Set<Long>> heldBefore = new HashMap<>();
        Map<LegFiling.Group, Set<Long>> cameFrom = new java.util.IdentityHashMap<>();
        for (LegFiling.Group group : groups) {
            Set<Long> from = new LinkedHashSet<>();
            for (InboxMessageEntity mail : group.mails) {
                if (addedIds.contains(mail.id)) continue;
                heldBefore.computeIfAbsent(mail.threadId, ignored -> new HashSet<>()).add(mail.id);
                from.add(mail.threadId);
            }
            cameFrom.put(group, from);
        }
        Map<Long, Was> was = new HashMap<>();
        for (InboxThreadEntity row : rows) was.put(row.id, Was.of(row));
        /* Rows whose leg changes, and rows that go, first take a value no chat key has: the unique index (mailbox, Gmail
           conversation, leg) never sees two rows on one key, whatever order the statements come in. */
        Map<Long, String> legOf = new HashMap<>();
        for (LegFiling.Group group : groups) if (group.row != null) legOf.put(group.row.id, group.key);
        boolean parked = false;
        for (InboxThreadEntity row : rows) {
            String target = legOf.get(row.id);
            if (!Objects.equals(target, row.leg)) {
                row.leg = "~" + row.id;
                parked = true;
            }
        }
        if (parked) InboxThreadEntity.flush();
        Set<Long> fresh = new HashSet<>();
        for (LegFiling.Group group : groups) {
            if (group.row != null) continue;
            group.row = newLeg(mailbox, remoteId, group, isNew, now);
            fresh.add(group.row.id);
        }
        Map<Long, List<InboxMessageEntity>> movedInto = new HashMap<>();
        for (LegFiling.Group group : groups) {
            if (!group.key.equals(group.row.leg)) group.row.leg = group.key;
            for (InboxMessageEntity mail : group.mails) {
                if (!group.row.id.equals(mail.threadId)) {
                    mail.threadId = group.row.id;
                    movedInto.computeIfAbsent(group.row.id, ignored -> new ArrayList<>()).add(mail);
                }
                String peer = plan.peers().getOrDefault(mail.id, "");
                if (!peer.equals(mail.peerEmail)) mail.peerEmail = peer;
            }
        }
        InboxMessageEntity.flush();
        InboxThreadEntity first = groups.stream().map(group -> group.row).min(Comparator.comparing(row -> row.id)).orElseThrow();
        for (InboxThreadEntity row : plan.removed()) moveAway(row, first, now);
        InboxMessageEntity.flush();

        /* The parts whose mails changed in this filing: a new row, or a row that now holds other mails than before. */
        Set<LegFiling.Group> changed = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (LegFiling.Group group : groups) {
            Set<Long> holds = new HashSet<>();
            for (InboxMessageEntity mail : group.mails) if (!addedIds.contains(mail.id)) holds.add(mail.id);
            if (fresh.contains(group.row.id) || !holds.equals(heldBefore.getOrDefault(group.row.id, Set.of()))) changed.add(group);
        }
        Map<LegFiling.Group, List<InboxMessageEntity>> addedOf = new LinkedHashMap<>();
        for (LegFiling.Group group : groups) {
            List<InboxMessageEntity> here = new ArrayList<>();
            for (InboxMessageEntity mail : group.mails) if (addedIds.contains(mail.id)) here.add(mail);
            addedOf.put(group, here);
            InboxThreadEntity row = group.row;
            aggregate(row, group.mails, own);
            applyParty(row, LegFiling.peersOf(group.mails, plan.peers()));
            row.kind = kind(row, group.mails);
            if (changed.contains(group)) inherit(row, cameFrom.get(group), was);
            applyState(row, group.mails, here, isNew, origin, now);
            applyInsights(row, group.mails, now);
            String landed = InboxChats.Key.of(row).text();
            if (!landed.equals(group.key)) {
                LOG.infof("Inbox: part %d of conversation %d landed in another chat than planned; filed again at its next store",
                        row.id, first.id);
            }
        }
        /* Review F5: a part whose mails changed and whose newest mail is ours waits instead of being "Te beantwoorden",
           as long as another part of the conversation stays open (a conversation someone set open by hand stays open). */
        List<InboxThreadEntity> ours = new ArrayList<>();
        boolean stillOpen = false;
        for (LegFiling.Group group : groups) {
            InboxThreadEntity row = group.row;
            if (!InboxThreadEntity.OPEN.equals(row.state)) continue;
            if (changed.contains(group) && InboxMessageEntity.OUT.equals(row.lastDirection)) ours.add(row);
            else stillOpen = true;
        }
        if (stillOpen) {
            for (InboxThreadEntity row : ours) {
                row.state = InboxThreadEntity.WAITING;
                row.followUpOn = null;
            }
        }
        /* Review F4: mail that came here from another part never hides under Afgehandeld. */
        for (LegFiling.Group group : groups) {
            InboxThreadEntity row = group.row;
            if (cameFrom.get(group).stream().anyMatch(id -> !id.equals(row.id))) bringBack(row, now);
        }
        for (LegFiling.Group group : groups) {
            InboxThreadEntity row = group.row;
            List<InboxMessageEntity> rowAll = java.util.Collections.unmodifiableList(group.mails);
            /* The listeners hear of the mails this store added here and of the ones that came here from another part
               (the cleaner matches their earlier mails again in this part; the outbox follows its sent mail). */
            List<InboxMessageEntity> told = new ArrayList<>(addedOf.get(group));
            for (InboxMessageEntity mail : movedInto.getOrDefault(row.id, List.of())) if (!told.contains(mail)) told.add(mail);
            List<InboxMessageEntity> toldRows = java.util.Collections.unmodifiableList(told);
            tell("stored", row.id, listener -> listener.stored(mailbox, row, rowAll, toldRows, origin));
        }
        Long answer = null;
        Instant answerAt = null;
        for (LegFiling.Group group : groups) {
            InboxThreadEntity row = group.row;
            List<InboxMessageEntity> here = addedOf.get(group);
            pushNew(row, here, origin, now);
            String before = befores.get(row.id);
            if (isNew || fresh.contains(row.id) || bodiesChanged || !here.isEmpty() || movedInto.containsKey(row.id)
                    || !Objects.equals(before, fingerprint(row))) {
                row.updatedAt = now;
            }
            /* The answer names the part of the newest mail this store added, else of the newest mail. */
            List<InboxMessageEntity> named = here.isEmpty() && added.isEmpty() ? group.mails : here;
            if (!named.isEmpty()) {
                InboxMessageEntity newest = named.get(named.size() - 1);
                if (answerAt == null || newest.sentAt.isAfter(answerAt)) {
                    answer = row.id;
                    answerAt = newest.sentAt;
                }
            }
        }
        return new Stored(answer != null ? answer : first.id, added, false);
    }

    /** A new row for one part of a conversation (the store's own defaults; see settle for its state). */
    private InboxThreadEntity newLeg(InboxMailboxEntity mailbox, String remoteId, LegFiling.Group group, boolean isNew, Instant now) {
        InboxThreadEntity row = new InboxThreadEntity();
        row.mailboxId = mailbox.id;
        row.remoteId = remoteId;
        row.leg = group.key;
        row.subject = NO_SUBJECT;
        row.snippet = "";
        row.lastMessageAt = now;
        row.lastDirection = InboxMessageEntity.IN;
        row.kind = InboxThreadEntity.CONVERSATION;
        row.state = InboxThreadEntity.DONE;
        row.counterpartName = "";
        row.counterpartEmail = "";
        row.participants = " ";
        row.createdAt = now;
        row.updatedAt = now;
        InboxThreadEntity source = group.source;
        if (!isNew && source != null) {
            row.state = source.state;
            row.followUpOn = source.followUpOn;
            row.stateChangedAt = source.stateChangedAt;
            row.stateChangedBy = source.stateChangedBy;
            row.assignee = source.assignee;
        }
        row.persist();
        return row;
    }

    /** New mail from outside rings the phones of a conversation with people (as store() does for its one row). */
    private void pushNew(InboxThreadEntity thread, List<InboxMessageEntity> added, Origin origin, Instant now) {
        if (origin != Origin.INCREMENTAL || !InboxThreadEntity.CONVERSATION.equals(thread.kind)) return;
        InboxMessageEntity fresh = null;
        for (InboxMessageEntity row : added) {
            if (InboxMessageEntity.IN.equals(row.direction) && (!row.automated || thread.partyId != null)
                    && row.sentAt.isAfter(now.minus(PUSH_WINDOW)) && (fresh == null || row.sentAt.isAfter(fresh.sentAt))) {
                fresh = row;
            }
        }
        if (fresh != null) newMail.fire(new InboxPush.NewMail(thread.id, fresh.id));
    }

    /** What refile did: whether anything moved, the rows before and after, the mails that changed row. */
    public record Refiled(boolean changed, int rowsBefore, int rowsAfter, int moved) {}

    /** What refile would do, for a dry run: the conversation's oldest row, its mails, rows now and after, mails moving. */
    public record RefilePlan(long id, int mails, int legsNow, int legsAfter, int mailsThatMove) {}

    /**
     * Files one stored Gmail conversation again as INBOX_LEGS_ENABLED says, from its stored mails only (no Gmail call):
     * with the switch on per correspondent, with it off as one row (its legs merged). In the caller's transaction. Used
     * by the refile pass and by every change of a party that could move mail between chats (be-build.md 9.1 L3).
     */
    public Refiled refile(long mailboxId, String remoteId) {
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(mailboxId, jakarta.persistence.LockModeType.PESSIMISTIC_READ);
        if (mailbox == null) return new Refiled(false, 0, 0, 0);
        List<InboxThreadEntity> rows = new ArrayList<>(InboxThreadEntity.<InboxThreadEntity>list(
                "mailboxId = ?1 and remoteId = ?2 order by id", mailboxId, remoteId));
        if (rows.isEmpty()) return new Refiled(false, 0, 0, 0);
        List<Long> rowIds = rows.stream().map(row -> row.id).toList();
        List<InboxMessageEntity> all = InboxMessageEntity.list("threadId in ?1 order by sentAt, id", rowIds);
        /* A conversation without mail is left to its next store, which removes it as it always did. */
        if (all.isEmpty()) return new Refiled(false, rows.size(), rows.size(), 0);
        Own own = own();
        Instant now = Instant.now();
        boolean legs = config.legsEnabled();
        LegFiling.Plan plan = legs ? planSafely(rows, all, own) : null;
        if (legs && plan == null && rows.size() > 1) {
            /* Review F2: a filing that could not be made never merges the parts: they stay as they are. Mails not filed
               yet get "" so the pass does not take the conversation up every minute (its next store tries again). */
            for (InboxMessageEntity mail : all) if (mail.peerEmail == null) mail.peerEmail = "";
            return new Refiled(false, rows.size(), rows.size(), 0);
        }
        if (plan == null || plan.oneGroup()) {
            InboxThreadEntity keep = rows.get(0);
            List<InboxMessageEntity> moved = all.stream().filter(mail -> !keep.id.equals(mail.threadId)).toList();
            if (rows.size() == 1 && keep.leg == null) {
                /* Nothing moves: the peers are written (with the switch on, so the pass knows it was here). */
                Map<Long, String> peers = legs ? (plan == null ? Map.of() : plan.peers()) : null;
                for (InboxMessageEntity mail : all) {
                    String peer = peers == null ? null : peers.getOrDefault(mail.id, "");
                    if (!Objects.equals(peer, mail.peerEmail)) mail.peerEmail = peer;
                }
                /* Review F1: and the party is looked up again, as the callers of a party change look up a conversation
                   they do not refile (applyParty; linked, a notification becomes a conversation), or the change would
                   never reach a conversation filed as one row. */
                String party = keep.partyType + ":" + keep.partyId + ":" + keep.linkSource;
                applyParty(keep, null, own, all);
                if (keep.partyId != null && InboxThreadEntity.NOTIFICATION.equals(keep.kind)) keep.kind = InboxThreadEntity.CONVERSATION;
                boolean relinked = !party.equals(keep.partyType + ":" + keep.partyId + ":" + keep.linkSource);
                if (relinked) keep.updatedAt = now;
                return new Refiled(relinked, 1, 1, 0);
            }
            String before = fingerprint(keep);
            merge(rows, all, legs ? (plan == null ? Map.of() : plan.peers()) : null, now);
            List<InboxMessageEntity> mails = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", keep.id);
            aggregate(keep, mails, own);
            applyParty(keep, null, own, mails);
            keep.kind = kind(keep, mails);
            applyInsights(keep, mails, now);
            /* Review F4: the other parts' mails came here; its chat is no longer Afgehandeld when they are to do. */
            if (!moved.isEmpty()) bringBack(keep, now);
            List<InboxMessageEntity> mailRows = java.util.Collections.unmodifiableList(mails);
            List<InboxMessageEntity> movedRows = java.util.Collections.unmodifiableList(moved);
            tell("stored", keep.id, listener -> listener.stored(mailbox, keep, mailRows, movedRows, null));
            if (!moved.isEmpty() || !Objects.equals(before, fingerprint(keep))) keep.updatedAt = now;
            return new Refiled(true, rows.size(), 1, moved.size());
        }
        Map<Long, String> befores = new HashMap<>();
        for (InboxThreadEntity row : rows) befores.put(row.id, fingerprint(row));
        int moving = plan.moving();
        boolean changed = moving > 0 || !plan.removed().isEmpty();
        for (LegFiling.Group group : plan.groups()) changed |= group.row == null || !group.key.equals(group.row.leg);
        settle(mailbox, remoteId, rows, plan, List.of(), false, befores, null, own, now, false);
        return new Refiled(changed, rows.size(), plan.groups().size(), moving);
    }

    /** refile() for the conversations of these rows, each once; how many changed. In the caller's transaction. */
    public int refileAll(java.util.Collection<InboxThreadEntity> rows) {
        Set<String> seen = new HashSet<>();
        List<Object[]> conversations = new ArrayList<>();
        for (InboxThreadEntity row : rows) {
            if (seen.add(row.mailboxId + "\n" + row.remoteId)) conversations.add(new Object[] {row.mailboxId, row.remoteId});
        }
        int changed = 0;
        for (Object[] conversation : conversations) {
            if (refile((Long) conversation[0], (String) conversation[1]).changed()) changed++;
        }
        return changed;
    }

    /** What refile would make of one conversation, written nowhere (the dry run of the refile pass). */
    public RefilePlan refilePlan(long mailboxId, String remoteId) {
        List<InboxThreadEntity> rows = InboxThreadEntity.list("mailboxId = ?1 and remoteId = ?2 order by id", mailboxId, remoteId);
        if (rows.isEmpty()) return null;
        List<InboxMessageEntity> all = InboxMessageEntity.list("threadId in ?1 order by sentAt, id",
                rows.stream().map(row -> row.id).toList());
        if (all.isEmpty()) return new RefilePlan(rows.get(0).id, 0, rows.size(), rows.size(), 0);
        LegFiling.Plan plan = config.legsEnabled() ? planSafely(rows, all, own()) : null;
        /* Review F2: refile leaves the parts of a conversation it cannot file as they are. */
        if (config.legsEnabled() && plan == null && rows.size() > 1) {
            return new RefilePlan(rows.get(0).id, all.size(), rows.size(), rows.size(), 0);
        }
        if (plan == null || plan.oneGroup()) {
            long moving = all.stream().filter(mail -> !rows.get(0).id.equals(mail.threadId)).count();
            return new RefilePlan(rows.get(0).id, all.size(), rows.size(), 1, (int) moving);
        }
        return new RefilePlan(rows.get(0).id, all.size(), rows.size(), plan.groups().size(), plan.moving());
    }

    private InboxMessageEntity newMessage(InboxMailboxEntity mailbox, Long threadId, RemoteMail.Message message,
                                          Own own, Instant now, Origin origin) {
        InboxMessageEntity row = new InboxMessageEntity();
        row.threadId = threadId;
        row.mailboxId = mailbox.id;
        row.remoteId = message.remoteId();
        row.rfcMessageId = cut(headerValue(message.header("Message-ID")), 998);
        row.referencesHeader = cut(headerValue(message.header("References")), 20_000);
        RemoteMail.Address from = MailAddresses.first(message.header("From"));
        row.fromEmail = from == null ? "" : cut(from.email(), 254);
        row.fromName = from == null ? null : cut(from.name(), 200);
        List<RemoteMail.Address> to = MailAddresses.parse(message.header("To"));
        List<RemoteMail.Address> cc = MailAddresses.parse(message.header("Cc"));
        row.toJson = MailAddresses.toJson(json, to);
        row.ccJson = MailAddresses.toJson(json, cc);
        List<RemoteMail.Address> replyTo = MailAddresses.parse(message.header("Reply-To"));
        row.replyToJson = replyTo.isEmpty() ? null : MailAddresses.toJson(json, replyTo);
        row.subject = cut(MailAddresses.decode(message.header("Subject")), 500);
        row.sentAt = message.sentAt() == null ? now : message.sentAt();
        row.labels = labels(message.labels());
        row.unread = has(message.labels(), "UNREAD");
        /* Notices 2026-12-18: our own notice to ourselves comes in (ownNotice), unless the Mail app's outbox sent it. */
        boolean notice = origin != Origin.SEND && ownNotice(row.fromEmail, to, cc, replyTo, has(message.labels(), "INBOX"), own)
                && !outboxMail(mailbox.id, row.remoteId, row.rfcMessageId);
        boolean out = !notice && (has(message.labels(), "SENT") || own.contains(row.fromEmail));
        row.direction = out ? InboxMessageEntity.OUT : InboxMessageEntity.IN;
        /* A rule someone set for this sender ("Naar Meldingen", "Dit is een persoon") goes before our own judgement. */
        Boolean rule = out || notice ? null : senderRule(row.fromEmail);
        row.automated = notice || (!out && (rule != null ? rule : automated(message, row.fromEmail)));
        /* Version 4: Gmail makes its first words from the part as the part declares it, broken letters included. */
        row.snippet = cut(oneLine(MailCharset.repair(MailHtml.unescape(message.snippet()))), 400);
        row.hasAttachments = message.likelyAttachments();
        row.createdAt = now;
        tell("created", threadId, listener -> listener.created(row, message));
        return row;
    }

    /** The rule of SenderRules for an incoming mail's sender, or null; a rule that throws counts as no rule. */
    private Boolean senderRule(String fromEmail) {
        try {
            return senderRules.automated(fromEmail);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the sender rules failed (%s); the store judged by itself", failure.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Every StoreListener in turn. One that throws is logged by class names only and the store goes on, except after a
     * lock conflict (be-final): the database has then aborted the store's transaction already, so the store fails here
     * with that failure, and storeInNewTransaction sees it and tries once more in a new transaction.
     */
    private void tell(String what, Long threadId, java.util.function.Consumer<StoreListener> call) {
        for (StoreListener listener : listeners()) {
            try {
                call.accept(listener);
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: store listener %s failed in %s, conversation %s (%s)%s",
                        listener.getClass().getSimpleName().replace("_ClientProxy", ""), what, threadId,
                        failure.getClass().getSimpleName(),
                        rollbackOnly() ? "; its statement aborted the store's transaction" : "");
                if (lockState(failure) != null) throw failure;
            }
        }
    }

    private List<StoreListener> listeners() {
        List<StoreListener> found = listeners;
        if (found == null) {
            List<StoreListener> resolved = new ArrayList<>();
            for (StoreListener listener : listenerBeans) resolved.add(listener);
            resolved.sort(Comparator.comparing(listener -> listener.getClass().getName()));
            found = List.copyOf(resolved);
            listeners = found;
        }
        return found;
    }

    /** Whether the running transaction can no longer commit (for the log line only). */
    private static boolean rollbackOnly() {
        try {
            return QuarkusTransaction.isRollbackOnly();
        } catch (RuntimeException unknown) {
            return false;
        }
    }

    private void applyBody(InboxMessageEntity row, RemoteMail.Body body, Instant now) {
        InboxAttachmentEntity.delete("messageId", row.id);
        Map<String, Long> byCid = new HashMap<>();
        boolean files = false;
        if (body.attachments() != null) {
            for (RemoteMail.Part part : body.attachments()) {
                InboxAttachmentEntity attachment = new InboxAttachmentEntity();
                attachment.messageId = row.id;
                attachment.partId = cut(part.partId(), 40);
                attachment.fileName = cut(part.fileName() == null || part.fileName().isBlank() ? "bijlage" : part.fileName(), 300);
                attachment.mimeType = cut(part.mimeType() == null || part.mimeType().isBlank()
                        ? "application/octet-stream" : part.mimeType().toLowerCase(Locale.ROOT), 150);
                attachment.sizeBytes = Math.max(0, part.sizeBytes());
                attachment.contentId = cut(part.contentId(), 300);
                attachment.inlinePart = part.inline();
                attachment.persist();
                if (part.contentId() != null) byCid.put(part.contentId().toLowerCase(Locale.ROOT), attachment.id);
                if (!part.inline()) files = true;
            }
        }
        /* Round 9 (be-clean C4): with the cleaner on, the HTML is sanitised without the old quote mark; MailChain marks
           the whole rest itself. */
        boolean cleaner = config.cleanEnabled();
        MailHtml.Clean clean = MailHtml.sanitise(body.html(), byCid::get, !cleaner);
        if (byCid.size() > 0) {
            /* An inline part the HTML never shows is a file after all (some clients mark every part inline; plain text shows none). */
            Set<String> shown = new HashSet<>();
            if (clean != null) org.jsoup.Jsoup.parseBodyFragment(clean.html()).select("img[" + MailHtml.CID_ATTRIBUTE + "]")
                    .forEach(image -> shown.add(image.attr(MailHtml.CID_ATTRIBUTE)));
            for (InboxAttachmentEntity attachment : InboxAttachmentEntity.<InboxAttachmentEntity>list("messageId", row.id)) {
                if (attachment.inlinePart && !shown.contains(String.valueOf(attachment.id))) {
                    attachment.inlinePart = false;
                    files = true;
                }
            }
        }
        if (cleaner && clean(row, clean, body.text(), files, now)) {
            row.hasAttachments = files;
            row.bodyFetchedAt = now;
            if ((row.snippet == null || row.snippet.isBlank()) && row.bodyText != null) {
                row.snippet = cut(oneLine(row.bodyText), 200);
            }
            return;
        }
        if (cleaner) clean = MailHtml.sanitise(body.html(), byCid::get, true);
        row.bodyHtml = clean == null ? null : safe(clean.html());
        if (body.text() != null && !body.text().isBlank()) {
            /* Capped before any pattern runs over it; the stored text is the cut one. */
            String plain = safe(body.text());
            if (plain.length() > MAX_TEXT_CHARS) plain = plain.substring(0, MAX_TEXT_CHARS);
            MailHtml.Split split = MailHtml.splitPlain(plain);
            row.bodyText = split.text();
            row.quotedText = split.quote();
            row.hasQuote = split.quote() != null || (clean != null && clean.hasQuote());
        } else if (clean != null) {
            row.bodyText = cut(clean.text(), MAX_TEXT_CHARS);
            row.quotedText = null;
            row.hasQuote = clean.hasQuote();
        } else {
            row.bodyText = null;
            row.quotedText = null;
            row.hasQuote = false;
        }
        row.hasAttachments = files;
        row.bodyFetchedAt = now;
        if ((row.snippet == null || row.snippet.isBlank()) && row.bodyText != null) {
            row.snippet = cut(oneLine(row.bodyText), 200);
        }
    }

    /**
     * MailPiecesPass: a stored mail gets everything it says, when that is more than its row holds; the caller splits it
     * again. Its files stay as they are: costs, thumbnails and read invoices name them by id. True when the row changed.
     */
    boolean addPieces(InboxMessageEntity row, RemoteMail.Body body) {
        List<InboxAttachmentEntity> files = InboxAttachmentEntity.list("messageId", row.id);
        if (files.isEmpty() && !body.attachments().isEmpty()) {
            applyBody(row, body, Instant.now());
            return true;
        }
        Map<String, Long> byCid = new HashMap<>();
        for (InboxAttachmentEntity file : files) {
            if (file.contentId != null) byCid.put(file.contentId.toLowerCase(Locale.ROOT), file.id);
        }
        MailHtml.Clean clean = MailHtml.sanitise(body.html(), byCid::get, false);
        String html = clean == null ? null : safe(clean.html());
        String text = cut(body.text() != null && !body.text().isBlank() ? body.text() : clean == null ? null : clean.text(), MAX_TEXT_CHARS);
        if (length(text) <= length(CleanStore.join(row.bodyText, row.quotedText))
                && length(MailHtml.plainTextOf(html)) <= length(MailHtml.plainTextOf(row.bodyHtml))) return false;
        row.bodyHtml = html;
        row.bodyText = text;
        row.quotedText = null;
        row.hasQuote = false;
        return true;
    }

    /** How many letters and digits a text has. */
    private static int length(String text) {
        return text == null ? 0 : MailChain.compact(text).length();
    }

    /**
     * Round 9 (be-build.md 6.3 C4): one MailChain.split fills every body column (body_html with our marks, body_text,
     * quoted_text, has_quote, own_text, signature_text, footer_text, chain_json, chain_state, chain_v, chain_at,
     * own_rich). False when the cleaner could not be used (then the caller stores the mail as before round 9).
     */
    private boolean clean(InboxMessageEntity row, MailHtml.Clean clean, String text, boolean files, Instant now) {
        try {
            String plain = text == null || text.isBlank() ? null : safe(text);
            if (plain != null && plain.length() > MAX_TEXT_CHARS) plain = plain.substring(0, MAX_TEXT_CHARS);
            MailChain.Result split = MailChain.split(clean == null ? null : clean.html(), plain, row.automated, row.subject, files,
                    row.fromName);
            if (split.problem() != null) LOG.infof("Inbox: mail %s is kept whole by the cleaner (%s)", row.id, split.problem());
            CleanStore.write(row, split, now);
            return true;
        } catch (RuntimeException | LinkageError failure) {
            LOG.warnf("Inbox: the cleaner failed on mail %s (%s); stored as before round 9", row.id,
                    failure.getClass().getSimpleName());
            /* Nothing half-written stays: the clean pass takes the row up again (chain_v is null). */
            row.ownText = null;
            row.signatureText = null;
            row.footerText = null;
            row.chainJson = null;
            row.chainState = null;
            row.chainV = null;
            row.chainAt = null;
            row.chainLoose = null;
            row.ownRich = null;
            return false;
        }
    }

    private void aggregate(InboxThreadEntity thread, List<InboxMessageEntity> all, Own own) {
        InboxMessageEntity first = all.get(0);
        InboxMessageEntity newest = all.get(all.size() - 1);
        thread.subject = cut(first.subject == null || first.subject.isBlank() ? NO_SUBJECT : first.subject.strip(), 500);
        thread.snippet = newest.snippet == null ? "" : newest.snippet;
        /* Round 9 (be-clean C6): the row's words of the newest mail and their kind (be-contract.md 3.7). They can
           never stop a store: on a failure they stay empty and the row computes them when it is read. */
        try {
            ChatClean.Words words = ChatClean.words(newest, thread.subject, () -> ChatClean.fileNames(newest.id));
            thread.preview = words.text();
            thread.previewKind = words.kind();
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the row's words of conversation %s failed (%s)", thread.id, failure.getClass().getSimpleName());
            thread.preview = null;
            thread.previewKind = null;
        }
        thread.lastMessageAt = newest.sentAt;
        thread.lastDirection = newest.direction;
        thread.messageCount = all.size();
        thread.unread = all.stream().anyMatch(row -> row.unread);
        thread.starred = all.stream().anyMatch(row -> hasLabel(row.labels, "STARRED"));
        thread.hasAttachments = all.stream().anyMatch(row -> row.hasAttachments);
        thread.lastInboundAt = null;
        thread.lastOutboundAt = null;
        InboxMessageEntity newestIn = null;
        for (InboxMessageEntity row : all) {
            if (InboxMessageEntity.IN.equals(row.direction)) {
                thread.lastInboundAt = row.sentAt;
                newestIn = row;
            } else {
                thread.lastOutboundAt = row.sentAt;
            }
        }
        LinkedHashSet<String> participants = new LinkedHashSet<>();
        for (RemoteMail.Address address : participantsOf(all, own)) participants.add(address.email());
        thread.participants = participants.isEmpty() ? " " : " " + String.join(" ", participants) + " ";
        if (thread.leg != null) {
            /* Round 9 (be-legs, 9.1 L2): a part of a conversation filed per correspondent is with its own person: the
               newest incoming mail's sender, else the peer of its newest outgoing mail (not the first To of a mail to
               several people). */
            LegFiling.Counterpart counterpart = LegFiling.counterpart(all, mail -> mail.peerEmail, json, own);
            thread.counterpartEmail = counterpart.email();
            thread.counterpartName = counterpart.name();
        } else if (newestIn != null) {
            thread.counterpartEmail = cut(newestIn.fromEmail, 254);
            thread.counterpartName = cut(newestIn.fromName == null || newestIn.fromName.isBlank()
                    ? newestIn.fromEmail : newestIn.fromName, 200);
        } else {
            List<RemoteMail.Address> to = MailAddresses.fromJson(json, newest.toJson);
            RemoteMail.Address target = to.stream().filter(address -> !own.contains(address.email())).findFirst()
                    .orElse(to.isEmpty() ? null : to.get(0));
            thread.counterpartEmail = target == null ? "" : cut(target.email(), 254);
            thread.counterpartName = target == null ? "" : cut(target.name() == null ? target.email() : target.name(), 200);
        }
        if (thread.counterpartName == null || thread.counterpartName.isBlank()) {
            thread.counterpartName = thread.counterpartEmail.isBlank() ? "(onbekend)" : thread.counterpartEmail;
        }
    }

    /** Everyone outside our own addresses, with the first name seen for each, in order of appearance. */
    public List<RemoteMail.Address> participantsOf(List<InboxMessageEntity> all, Own own) {
        Map<String, String> names = new LinkedHashMap<>();
        for (InboxMessageEntity row : all) {
            List<RemoteMail.Address> addresses = new ArrayList<>();
            addresses.add(new RemoteMail.Address(row.fromName, row.fromEmail));
            addresses.addAll(MailAddresses.fromJson(json, row.replyToJson));
            addresses.addAll(MailAddresses.fromJson(json, row.toJson));
            addresses.addAll(MailAddresses.fromJson(json, row.ccJson));
            for (RemoteMail.Address address : addresses) {
                if (address.email() == null || address.email().isBlank() || own.contains(address.email())) continue;
                String email = address.email().toLowerCase(Locale.ROOT);
                if (!names.containsKey(email) || (names.get(email) == null && address.name() != null)) {
                    names.put(email, address.name());
                }
            }
        }
        List<RemoteMail.Address> result = new ArrayList<>();
        names.forEach((email, name) -> result.add(new RemoteMail.Address(name, email)));
        return result;
    }

    /** Looks the party up again unless someone linked or unlinked it by hand. */
    public void applyParty(InboxThreadEntity thread) {
        applyParty(thread, thread.leg == null ? null : peersOf(thread.id));
    }

    /**
     * Round 9 (be-legs, 9.1 L2): peers, for a row filed per correspondent (leg set): the peers of its mails. Such a row
     * looks up its counterpart and those only, never an address that only stood in To or Cc. null (a row that is a whole
     * Gmail conversation): the counterpart and participants, excluding people who only received outgoing copies.
     */
    void applyParty(InboxThreadEntity thread, List<String> peers) {
        applyParty(thread, peers, null);
    }

    /** own: our own addresses when the caller has them (InboxOwnNotices), else read when needed. */
    void applyParty(InboxThreadEntity thread, List<String> peers, Own own) {
        applyParty(thread, peers, own, null);
    }

    private void applyParty(InboxThreadEntity thread, List<String> peers, Own own, List<InboxMessageEntity> mails) {
        if (InboxThreadEntity.LINK_MANUAL.equals(thread.linkSource)) return;
        /* A link the automatic reading made stays for as long as that party exists; a person changes it by hand. */
        if (InboxThreadEntity.LINK_AI.equals(thread.linkSource) && thread.partyId != null
                && directory.party(thread.partyType, thread.partyId) != null) return;
        List<String> order = new ArrayList<>();
        if (thread.counterpartEmail != null && !thread.counterpartEmail.isBlank()) order.add(thread.counterpartEmail);
        if (thread.leg != null && peers != null) {
            for (String peer : peers) {
                if (peer != null && !peer.isBlank() && !order.contains(peer)) order.add(peer);
            }
        } else {
            for (String participant : thread.participants.strip().split(" ")) {
                if (!participant.isBlank() && !order.contains(participant)) order.add(participant);
            }
            // An unknown To with a known Cc must never move the original into the Cc recipient's dossier.
            // Keep the full set of participants for search. Only the automatic party match is narrowed.
            if (order.size() > 1 && thread.lastOutboundAt != null) {
                var copies = onlyCopied(thread, mails);
                order.removeIf(email -> !email.equalsIgnoreCase(thread.counterpartEmail) && copies.contains(email));
            }
        }
        InboxDirectory.Match match = null;
        for (String address : order) {
            match = directory.lookup(address);
            if (match != null) break;
        }
        if (match == null) {
            for (String address : order) {
                match = directory.lookupDomain(address);
                if (match != null) break;
            }
        }
        /* Notices 2026-12-18: the directory never answers for one of our own addresses or domains (InboxDirectory). A
           conversation whose every address is ours and that has come in (an own notice, ownNotice: the ERP's notice to
           ourselves) is with nobody: no relation, not even by a document number in its subject; it stands in Meldingen as
           our own. One of ours that never came in (only sent, from one of us to another) is looked up as before: by a
           document its subject names. */
        if (match == null && !order.isEmpty() && thread.lastInboundAt != null && onlyOwn(order, own == null ? own() : own)) {
            thread.partyType = null;
            thread.partyId = null;
            thread.linkSource = null;
            return;
        }
        if (match == null) {
            /* Nobody we know by address: a sales document named in the subject still says whose mail it is. */
            Long customer = documentCustomer(thread.subject);
            if (customer != null && directory.party(InboxDirectory.CUSTOMER, customer) != null) {
                thread.partyType = InboxDirectory.CUSTOMER;
                thread.partyId = customer;
                thread.linkSource = InboxThreadEntity.LINK_DOCUMENT;
                return;
            }
            thread.partyType = null;
            thread.partyId = null;
            thread.linkSource = null;
        } else {
            thread.partyType = match.party().type();
            thread.partyId = match.party().id();
            thread.linkSource = match.source();
        }
    }

    private Set<String> onlyCopied(InboxThreadEntity thread, List<InboxMessageEntity> mails) {
        Set<String> copies = new HashSet<>();
        Set<String> direct = new HashSet<>();
        if (mails != null) {
            for (var mail : mails) classify(mail.direction, mail.fromEmail, mail.replyToJson, mail.toJson, mail.ccJson, copies, direct);
        } else if (thread.id != null) {
            // A re-match outside of store() does not already have the headers. Do not fetch bodies for it.
            var rows = em.createQuery("select m.direction, m.fromEmail, m.replyToJson, m.toJson, m.ccJson"
                    + " from InboxMessageEntity m where m.threadId = :thread", Object[].class)
                    .setParameter("thread", thread.id).getResultList();
            for (var row : rows) classify((String) row[0], (String) row[1], (String) row[2],
                    (String) row[3], (String) row[4], copies, direct);
        }
        copies.removeAll(direct);
        return copies;
    }

    private void classify(String direction, String from, String reply, String to, String cc, Set<String> copies, Set<String> direct) {
        if (from != null) direct.add(from.toLowerCase(Locale.ROOT));
        for (var address : MailAddresses.fromJson(json, reply)) direct.add(address.email().toLowerCase(Locale.ROOT));
        for (var address : MailAddresses.fromJson(json, to)) direct.add(address.email().toLowerCase(Locale.ROOT));
        var target = InboxMessageEntity.OUT.equals(direction) ? copies : direct;
        for (var address : MailAddresses.fromJson(json, cc)) target.add(address.email().toLowerCase(Locale.ROOT));
    }

    private static boolean onlyOwn(List<String> addresses, Own own) {
        for (String address : addresses) if (!own.contains(address.strip())) return false;
        return true;
    }

    /**
     * Notices 2026-12-18: whether a link to a relation holds by an address outside us: one of its addresses
     * (counterpart, and its participants, or for a part of a conversation its peers) that is not ours gives that same
     * relation by the directory, by address or by company domain. A link made by an address or domain that no longer
     * leads anywhere (our own, which the directory no longer answers for) does not hold.
     */
    boolean linkHolds(String partyType, long partyId, List<String> addresses, Own own) {
        InboxDirectory.PartyKey party = new InboxDirectory.PartyKey(partyType, partyId);
        for (String address : addresses) {
            if (own.contains(address.strip())) continue;
            InboxDirectory.Match byAddress = directory.lookup(address);
            if (byAddress != null && byAddress.party().equals(party)) return true;
            InboxDirectory.Match byDomain = directory.lookupDomain(address);
            if (byDomain != null && byDomain.party().equals(party)) return true;
        }
        return false;
    }

    /** What applyParty looks a row up by: its counterpart, then its participants (a part of a conversation: its peers). */
    List<String> addressesOf(long threadId, boolean leg, String counterpart, String participants) {
        List<String> order = new ArrayList<>();
        if (counterpart != null && !counterpart.isBlank()) order.add(counterpart);
        if (leg) order.addAll(peersOf(threadId));
        else if (participants != null) for (String participant : participants.strip().split(" ")) if (!participant.isBlank()) order.add(participant);
        return order;
    }

    /**
     * Notices 2026-12-18 (InboxOwnNotices): whether a row was linked through one of our own addresses or domains only, the
     * one link the fix takes away: linked by ADDRESS or DOMAIN to a party one of our own addresses stood on
     * (InboxDirectory.reachedByOwn: the test customer with emre@enrosed.com), and no address of the row outside us gives
     * that party (linkHolds). Every other link (a real customer's address, a company domain, a document, by hand, by the
     * automatic reading; also one the directory no longer backs for another reason) is not this fix's to change.
     */
    boolean linkedThroughOwn(String partyType, Long partyId, String linkSource, List<String> addresses, Own own) {
        if (partyId == null || partyType == null) return false;
        if (!InboxThreadEntity.LINK_ADDRESS.equals(linkSource) && !InboxThreadEntity.LINK_DOMAIN.equals(linkSource)) return false;
        if (!directory.reachedByOwn(new InboxDirectory.PartyKey(partyType, partyId))) return false;
        return !linkHolds(partyType, partyId, addresses, own);
    }

    /** What rejudge did to one row. */
    public record Rejudged(boolean changed, boolean relinked) {}

    /**
     * Notices 2026-12-18 (InboxOwnNotices): one stored row judged again from its stored mails, as store() judges a row
     * (aggregate, kind, insights; the work state stays). Its party is looked up again (applyParty, which keeps a link made
     * by hand or by the automatic reading) only where the fix changes it: a row whose every address is ours and that came
     * in (an own notice: with nobody), or a row linked through our own addresses only (linkedThroughOwn). Every other
     * link stays exactly as it is. A part of a conversation (leg) is not judged here (the caller files its conversation
     * again). In the caller's transaction; updated_at moves when the row changed.
     */
    public Rejudged rejudge(InboxThreadEntity thread, Instant now, Own own) {
        List<InboxMessageEntity> all = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", thread.id);
        if (all.isEmpty()) return new Rejudged(false, false);
        String before = fingerprint(thread);
        String party = thread.partyType + ":" + thread.partyId + ":" + thread.linkSource;
        aggregate(thread, all, own);
        List<String> addresses = addressesOf(thread.id, thread.leg != null, thread.counterpartEmail, thread.participants);
        boolean ownNotices = !addresses.isEmpty() && thread.lastInboundAt != null && onlyOwn(addresses, own);
        if (ownNotices || linkedThroughOwn(thread.partyType, thread.partyId, thread.linkSource, addresses, own)) {
            applyParty(thread, thread.leg == null ? null : peersOf(thread.id), own, all);
        }
        thread.kind = kind(thread, all);
        applyInsights(thread, all, now);
        boolean relinked = !party.equals(thread.partyType + ":" + thread.partyId + ":" + thread.linkSource);
        boolean changed = !Objects.equals(before, fingerprint(thread));
        if (changed) thread.updatedAt = now;
        return new Rejudged(changed, relinked);
    }

    /** The customer of the first sales document a subject names ("Re: Offerte ENR-2026-0002 van Enrosed"), or null. */
    private Long documentCustomer(String subject) {
        if (subject == null || subject.isBlank()) return null;
        java.util.regex.Matcher matcher = InboxMoments.NUMBER.matcher(subject);
        int tried = 0;
        while (matcher.find() && tried++ < 3) {
            List<?> found = em.createNativeQuery("select customerid from sales_order where number = :number and deleted_at is null")
                    .setParameter("number", matcher.group()).setMaxResults(1).getResultList();
            if (!found.isEmpty() && found.get(0) instanceof Number id) return id.longValue();
        }
        return null;
    }

    /**
     * What the newest mail from outside (our own newest when nothing came in) says about itself: language, topic,
     * haste (InboxInsights). Automatic mail says nothing. These are the rules' own columns, rewritten on every store;
     * what the automatic reading found (the ai_ columns, InboxAnalysis) is never written here or anywhere else in
     * this class, so it survives every later store of the conversation.
     */
    void applyInsights(InboxThreadEntity thread, List<InboxMessageEntity> all, Instant now) {
        thread.insightAt = now;
        if (!InboxThreadEntity.CONVERSATION.equals(thread.kind) || all.isEmpty()) {
            thread.language = null;
            thread.topic = null;
            thread.urgent = false;
            return;
        }
        InboxMessageEntity source = null;
        for (InboxMessageEntity row : all) if (InboxMessageEntity.IN.equals(row.direction) && !row.automated) source = row;
        if (source == null) source = all.get(all.size() - 1);
        String text = source.bodyText != null && !source.bodyText.isBlank() ? source.bodyText : source.snippet;
        InboxInsights.Reading reading = InboxInsights.read(thread.subject, text);
        thread.language = reading.language();
        thread.topic = reading.topic();
        thread.urgent = InboxMessageEntity.IN.equals(source.direction) && reading.urgent();
    }

    /**
     * INTERNAL without anyone outside; NOTIFICATION for automatic mail nobody linked and we never wrote in; else a
     * CONVERSATION. Round 9 (be-fast, "Naar Meldingen"): a conversation without a relation whose every incoming mail
     * (at least one) comes from a sender someone sent to Meldingen is NOTIFICATION also when we wrote in it. A relation's
     * conversation is never moved by a sender rule, and its new mails keep the store's own judgement of whether they
     * are automatic (a rule flagged them in newMessage before the relation was known; SenderRules kept that judgement):
     * a rule never touches a chat of a relation. That happens here, after applyParty and before anything of the store
     * reads the flag (state, insights, the push, the listeners). Package-visible: POST /chat/scope judges the
     * conversations again.
     */
    String kind(InboxThreadEntity thread, List<InboxMessageEntity> all) {
        if (thread.partyId != null && thread.partyType != null) {
            try {
                senderRules.keepOwnJudgement(all);
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: the store's own judgement was not given back (%s)", failure.getClass().getSimpleName());
            }
        }
        if (thread.participants.isBlank()) return InboxThreadEntity.INTERNAL;
        boolean anyOut = all.stream().anyMatch(row -> InboxMessageEntity.OUT.equals(row.direction));
        boolean allInAutomated = all.stream().filter(row -> InboxMessageEntity.IN.equals(row.direction))
                .allMatch(row -> row.automated);
        if (thread.partyId == null && !anyOut && allInAutomated) return InboxThreadEntity.NOTIFICATION;
        if (thread.partyId == null || thread.partyType == null) {
            boolean anyIn = false;
            boolean allNotice = true;
            try {
                for (InboxMessageEntity row : all) {
                    if (!InboxMessageEntity.IN.equals(row.direction)) continue;
                    anyIn = true;
                    if (!senderRules.notice(row.fromEmail)) {
                        allNotice = false;
                        break;
                    }
                }
            } catch (RuntimeException failure) {
                /* Answered from memory; one that throws counts as no rule. */
                LOG.warnf("Inbox: the sender rules failed (%s); the store judged by itself", failure.getClass().getSimpleName());
                allNotice = false;
            }
            if (anyIn && allNotice) return InboxThreadEntity.NOTIFICATION;
        }
        return InboxThreadEntity.CONVERSATION;
    }

    private void applyState(InboxThreadEntity thread, List<InboxMessageEntity> all, List<InboxMessageEntity> added,
                            boolean isNew, Origin origin, Instant now) {
        boolean conversation = InboxThreadEntity.CONVERSATION.equals(thread.kind);
        if (isNew && origin == Origin.BACKFILL) {
            InboxMessageEntity newest = all.get(all.size() - 1);
            boolean open = conversation && InboxMessageEntity.IN.equals(newest.direction) && newest.unread
                    && hasLabel(newest.labels, "INBOX") && newest.sentAt.isAfter(now.minus(BACKFILL_OPEN_WINDOW));
            thread.state = open ? InboxThreadEntity.OPEN : InboxThreadEntity.DONE;
            return;
        }
        if (!conversation) {
            if (isNew) thread.state = InboxThreadEntity.DONE;
            return;
        }
        String state = isNew ? InboxThreadEntity.DONE : thread.state;
        List<InboxMessageEntity> ordered = new ArrayList<>(added);
        ordered.sort(Comparator.comparing((InboxMessageEntity row) -> row.sentAt).thenComparing(row -> row.id));
        for (InboxMessageEntity row : ordered) {
            if (InboxMessageEntity.IN.equals(row.direction)) {
                if (!row.automated || thread.partyId != null) {
                    state = InboxThreadEntity.OPEN;
                    thread.followUpOn = null;
                }
            } else if (InboxThreadEntity.OPEN.equals(state)) {
                state = InboxThreadEntity.WAITING;
            }
        }
        thread.state = state;
    }

    private static final Pattern REPLY_PREFIX = Pattern.compile("^\\s*(re|aw|antw|sv|r|ref|réf|wg)\\s*(\\[\\d+])?\\s*:",
            Pattern.CASE_INSENSITIVE);

    /** The subject of a reply: "Re: " in front unless it already starts with a reply prefix in any language. */
    public static String replySubject(String subject) {
        if (subject == null || subject.isBlank() || NO_SUBJECT.equals(subject)) return "Re:";
        String trimmed = subject.strip();
        return REPLY_PREFIX.matcher(trimmed).find() ? trimmed : "Re: " + trimmed;
    }

    /* ================================================================ UX round 3: moved to Trash or Spam (ChatBulk) */

    /**
     * The Gmail conversations a bulk call is moving right now ("mailboxId/remoteId", with how many calls hold each).
     * Between Gmail's answer and the mark on the rows a sync tick may read the conversation with every mail in Trash:
     * without this it would remove the rows the mark is about to keep. In memory: one backend runs the sync and the
     * calls (Railway runs one instance).
     */
    private static final Map<String, Integer> PARKED = new java.util.concurrent.ConcurrentHashMap<>();

    private static String parkKey(long mailboxId, String remoteId) {
        return mailboxId + "/" + remoteId;
    }

    /** ChatBulk: these conversations are being moved (or moved back); park() and unpark() always come in pairs. */
    static void park(long mailboxId, Collection<String> remoteIds) {
        for (String remoteId : remoteIds) PARKED.merge(parkKey(mailboxId, remoteId), 1, Integer::sum);
    }

    static void unpark(long mailboxId, Collection<String> remoteIds) {
        for (String remoteId : remoteIds) PARKED.computeIfPresent(parkKey(mailboxId, remoteId), (key, n) -> n <= 1 ? null : n - 1);
    }

    static boolean parked(long mailboxId, String remoteId) {
        return PARKED.containsKey(parkKey(mailboxId, remoteId));
    }

    /**
     * A conversation moved from the chats, read while Gmail shows none of its mails: its rows stay as they are. Only
     * mails Gmail no longer has at all (emptied from Trash or Spam, 30 days on) go; a row without mails goes with them.
     * True when no row is left.
     */
    private static boolean pruneHeld(List<InboxThreadEntity> rows, RemoteMail.Thread remote) {
        Set<String> there = new HashSet<>();
        for (RemoteMail.Message message : remote.messages()) there.add(message.remoteId());
        boolean left = false;
        for (InboxThreadEntity row : rows) {
            List<Long> gone = InboxMessageEntity.<InboxMessageEntity>list("threadId", row.id).stream()
                    .filter(message -> !there.contains(message.remoteId)).map(message -> message.id).toList();
            if (!gone.isEmpty()) {
                InboxAttachmentEntity.delete("messageId in ?1", gone);
                InboxMessageEntity.delete("id in ?1", gone);
            }
            if (InboxMessageEntity.count("threadId", row.id) == 0) deleteThread(row.id);
            else left = true;
        }
        return !left;
    }

    /** A mail of a conversation moved from the chats is in Gmail's inbox again: the conversation is shown again. */
    private static void bringBack(List<InboxThreadEntity> rows, Instant now) {
        for (InboxThreadEntity row : rows) {
            if (row.removedAs == null) continue;
            LOG.infof("Inbox: conversation %d (moved to %s from the chats) is back: Gmail shows a mail of it again", row.id,
                    row.removedAs);
            clearRemoved(row, now);
        }
    }

    /** The mark of ChatBulk taken off a row (a store that brings it back, or "Ongedaan maken"). */
    static void clearRemoved(InboxThreadEntity row, Instant now) {
        row.removedAs = null;
        row.removedAt = null;
        row.removedBy = null;
        row.removedBatch = null;
        row.updatedAt = now;
    }

    public static void deleteThread(Long threadId) {
        InboxAttachmentEntity.delete("messageId in (select m.id from InboxMessageEntity m where m.threadId = ?1)", threadId);
        InboxMessageEntity.delete("threadId", threadId);
        InboxNoteEntity.delete("partyId is null and threadId = ?1", threadId);
        InboxNoteEntity.update("threadId = null where threadId = ?1", threadId);
        InboxTaskEntity.update("threadId = null where threadId = ?1", threadId);
        InboxThreadEntity.delete("id", threadId);
    }

    /**
     * Round 9 (be-legs, 9.1 L3): a Gmail conversation the mailbox no longer has goes here with every row it has (one per
     * correspondent when it was filed so), each as deleteThread removes one.
     */
    public static void deleteConversation(long mailboxId, String remoteId) {
        List<Long> ids = InboxThreadEntity.<InboxThreadEntity>list("mailboxId = ?1 and remoteId = ?2", mailboxId, remoteId)
                .stream().map(row -> row.id).toList();
        for (Long id : ids) deleteThread(id);
    }

    /** deleteConversation for the Gmail conversation this row belongs to (nothing when the row is gone already). */
    public static void deleteConversationOf(long threadId) {
        InboxThreadEntity row = InboxThreadEntity.findById(threadId);
        if (row == null) return;
        deleteConversation(row.mailboxId, row.remoteId);
    }

    /** The peers of a row's mails, each once (be-legs: what a row filed per correspondent looks its party up by). */
    List<String> peersOf(long threadId) {
        return em.createQuery("select distinct m.peerEmail from InboxMessageEntity m where m.threadId = :id"
                + " and m.peerEmail is not null and m.peerEmail <> ''", String.class).setParameter("id", threadId).getResultList();
    }

    private static boolean automated(RemoteMail.Message message, String fromEmail) {
        if (message.labels() != null && message.labels().stream().anyMatch(BULK_CATEGORIES::contains)) return true;
        if (present(message.header("List-Unsubscribe")) || present(message.header("List-Id"))) return true;
        String precedence = message.header("Precedence");
        if (precedence != null && Set.of("bulk", "junk", "list").contains(precedence.strip().toLowerCase(Locale.ROOT))) return true;
        String autoSubmitted = message.header("Auto-Submitted");
        if (autoSubmitted != null && !autoSubmitted.isBlank() && !"no".equalsIgnoreCase(autoSubmitted.strip())) return true;
        int at = fromEmail == null ? -1 : fromEmail.indexOf('@');
        if (at > 0) {
            String local = fromEmail.substring(0, at).toLowerCase(Locale.ROOT);
            return AUTOMATED_LOCAL.matcher(local).matches();
        }
        return false;
    }

    private static String fingerprint(InboxThreadEntity thread) {
        return String.join("|", thread.subject, thread.snippet, String.valueOf(thread.lastMessageAt), thread.lastDirection,
                String.valueOf(thread.messageCount), String.valueOf(thread.unread), String.valueOf(thread.starred),
                String.valueOf(thread.hasAttachments), thread.kind, thread.state, String.valueOf(thread.followUpOn),
                String.valueOf(thread.partyType), String.valueOf(thread.partyId), String.valueOf(thread.linkSource),
                thread.counterpartName, thread.counterpartEmail, thread.participants, String.valueOf(thread.language),
                String.valueOf(thread.topic), String.valueOf(thread.urgent), String.valueOf(thread.preview),
                String.valueOf(thread.previewKind));
    }

    static String labels(List<String> labels) {
        if (labels == null || labels.isEmpty()) return "";
        String joined = String.join(",", labels);
        return joined.length() > 1000 ? joined.substring(0, 1000) : joined;
    }

    static boolean has(List<String> labels, String label) {
        return labels != null && labels.contains(label);
    }

    static boolean hasLabel(String labels, String label) {
        if (labels == null || labels.isEmpty()) return false;
        for (String value : labels.split(",")) if (value.equals(label)) return true;
        return false;
    }

    static String withLabel(String labels, String label, boolean on) {
        List<String> values = new ArrayList<>();
        if (labels != null && !labels.isEmpty()) for (String value : labels.split(",")) if (!value.equals(label)) values.add(value);
        if (on) values.add(label);
        return labels(values);
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static String strip(String value) {
        return value == null ? null : value.strip();
    }

    static String oneLine(String value) {
        if (value == null) return "";
        return value.replaceAll("\\s+", " ").strip();
    }

    static String cut(String value, int max) {
        if (value == null) return null;
        String safe = safe(value);
        return safe.length() <= max ? safe : safe.substring(0, max);
    }

    /**
     * The one cleaning every stored string passes: PostgreSQL text refuses U+0000, and a lone surrogate half would be
     * written as '?' or refused by the driver. Both go; nothing else is touched.
     */
    public static String safe(String value) {
        if (value == null) return null;
        StringBuilder out = null;
        for (int index = 0; index < value.length(); index++) {
            char c = value.charAt(index);
            boolean bad = c == '\u0000'
                    || (Character.isHighSurrogate(c) && (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))))
                    || (Character.isLowSurrogate(c) && (index == 0 || !Character.isHighSurrogate(value.charAt(index - 1))));
            if (bad && out == null) out = new StringBuilder(value.length()).append(value, 0, index);
            if (!bad && out != null) out.append(c);
        }
        return out == null ? value : out.toString();
    }

    /** Message-ID, References, In-Reply-To: as received, but never with a line break (they go back into headers). */
    static String headerValue(String value) {
        if (value == null) return null;
        String flat = safe(value).replaceAll("[\\r\\n]+", " ").strip();
        return flat.isEmpty() ? null : flat;
    }
}
