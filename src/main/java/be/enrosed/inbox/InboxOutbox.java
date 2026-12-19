package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.security.ActorRef;
import be.enrosed.shared.security.AdminIdentityProvider;
import be.enrosed.shared.security.CurrentActor;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.security.identity.CurrentIdentityAssociation;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static be.enrosed.inbox.InboxDtos.Upload;
import static be.enrosed.inbox.InboxOutboxEntity.*;

/**
 * Round 9 (package be-send; be-contract.md section 4, be-build.md 7): sending with a hold. POST /outbox stores the mail
 * (text, files, and every choice: mailbox, sender, To, Cc, Bcc, subject, the mail answered) and answers at once; when
 * the hold is over this class sends it, whether or not the client still exists. Until then one call takes it back.
 *
 * Mail safety, in this order:
 * - Never twice. An item is claimed by one atomic update (HELD to SENDING where the hold is over); only the claimer
 *   calls Gmail, once (postOnce: no second try anywhere below). The outcome is recorded first, in a transaction of its
 *   own, before anything is stored. Nothing retries by itself: a retry is the sender's own call, and only after Gmail
 *   said no. The client id is unique per user in the database and its row is never deleted (a closed item older than
 *   30 days keeps its id and state, only its words go), and any request of a client id that is stored by then answers
 *   that first item, whatever else the request would have been refused for.
 * - Never lost. Text and files are in the database from the answer on. FAILED and MAYBE_SENT items stay until their
 *   sender acts, and the sender always reaches his own items (also when their mailbox is no longer his to see); the
 *   summary counts them.
 * - Never to someone unseen. Recipients, sender, subject and the mail answered are fixed at acceptance and in the
 *   answer; mail that arrives during the hold changes nothing about where it goes.
 * - When unsure, say so. Every outcome that is not a clear "no" from Gmail is MAYBE_SENT (a timeout, a 5xx, a server
 *   that died mid-call: recovery turns SENDING into MAYBE_SENT after stale-seconds, never while this process still
 *   waits for that very call); only a found mail makes it SENT.
 *
 * The worker is a ScheduledExecutorService of two daemon threads owned here, not the Quarkus scheduler: it must also
 * run where that one is off. Recovery runs at start and every 15 s from the same executor.
 */
@ApplicationScoped
public class InboxOutbox {
    private static final Logger LOG = Logger.getLogger(InboxOutbox.class);
    private static final Pattern CLIENT_ID = Pattern.compile("^[A-Za-z0-9._:-]{8,64}$");
    static final int DEFAULT_HOLD_SECONDS = 10;
    static final int MAX_HOLD_SECONDS = 30;
    private static final int MAX_OPEN_PER_USER = 20;
    private static final int MAX_BCC = 50;
    private static final int MAX_TEXT_CHARS = 100_000;
    private static final Duration DUPLICATE_WINDOW = Duration.ofSeconds(60);
    private static final Duration RECOVERY_EVERY = Duration.ofSeconds(15);
    /** After this a closed item (SENT, CANCELLED, DISMISSED) keeps only its client id and state: a tombstone. */
    static final Duration KEEP_CLOSED = Duration.ofDays(30);
    /** How often the closed items older than KEEP_CLOSED are emptied (and once at start). */
    private static final Duration PRUNE_EVERY = Duration.ofMinutes(10);
    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(25);
    /** How long a request waits for the sender's lock around the duplicate guard, the limit and the insert. */
    private static final Duration LOCK_WAIT = Duration.ofSeconds(30);
    /** A timer runs a few milliseconds after its time; this much is never "late" (max-late-minutes may be 0 locally). */
    private static final Duration LATE_GRACE = Duration.ofSeconds(5);
    /**
     * A send of this process is never called MAYBE_SENT while it still runs, but not for ever: a Gmail call gives up
     * well within this (token 20 s, the gate 15 s, 120 s a try, a second try only after a 401, a thread read).
     */
    private static final Duration IN_FLIGHT_CAP = Duration.ofMinutes(10);
    private static final List<String> CLOSED = List.of(SENT, CANCELLED, DISMISSED);
    /** The states in which a found mail turns an item into SENT; DISMISSED stays (and is linked), SENT is SENT. */
    static final List<String> FOUND_BECOMES_SENT = List.of(HELD, SENDING, FAILED, MAYBE_SENT, CANCELLED);

    @Inject InboxService inbox;
    @Inject InboxChats chats;
    @Inject InboxProviders providers;
    @Inject InboxDirectory directory;
    @Inject ThreadStore store;
    @Inject InboxConfig config;
    @Inject OutboxView view;
    @Inject CurrentActor actor;
    @Inject AdminIdentityProvider names;
    @Inject ObjectMapper json;

    private ScheduledThreadPoolExecutor worker;
    /**
     * The timers of this process, by item: each timer has a token of its own and removes only its own entry, so a
     * timer armed again (an early fire, a retry) is never taken out by the one before it. Recovery leaves these items
     * to their timer.
     */
    private final ConcurrentHashMap<Long, Object> timers = new ConcurrentHashMap<>();
    /**
     * The items whose one Gmail call this process makes right now (from the claim to the end of the send), each with
     * a token of its call: a retried item's next call is never unmarked by the end of the one before.
     */
    private final ConcurrentHashMap<Long, Object> inFlight = new ConcurrentHashMap<>();
    /** One lock per sender: the duplicate guard, the limit and the insert of one person never run side by side here. */
    private final ConcurrentHashMap<String, ReentrantLock> senders = new ConcurrentHashMap<>();
    private volatile Instant lastPrune;
    private volatile boolean stopping;

    @PostConstruct
    void createWorker() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(2, task -> {
            Thread thread = new Thread(task, "inbox-outbox");
            thread.setDaemon(true);
            return thread;
        });
        /* On shutdown nothing new starts: timers that did not fire are dropped (the items stay HELD in the database
           and the next start sends them), a send in flight is waited for (onStop). */
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        executor.setRemoveOnCancelPolicy(true);
        worker = executor;
    }

    /** At start: recovery once (a held mail whose time came while the server was away leaves now), then every 15 s. */
    void onStart(@Observes StartupEvent start) {
        try {
            worker.execute(this::recoverSafely);
            worker.scheduleWithFixedDelay(this::recoverSafely, RECOVERY_EVERY.toSeconds(), RECOVERY_EVERY.toSeconds(),
                    TimeUnit.SECONDS);
        } catch (RejectedExecutionException stopping) {
            /* The server is going down already. */
        }
    }

    /** On shutdown: no new timer, and up to 25 s for a send in flight to record its outcome. */
    void onStop(@Observes ShutdownEvent stop) {
        stopping = true;
        worker.shutdown();
        try {
            if (!worker.awaitTermination(SHUTDOWN_WAIT.toSeconds(), TimeUnit.SECONDS)) {
                LOG.warn("Inbox: the outbox worker did not finish within 25 s; a send in flight becomes MAYBE_SENT at the next start");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /* ================================================================== accept (POST /outbox) */

    /** What a plan made of the input, with the chat it was written in. */
    private record Planned(SendPlan plan, String chatKey) {}

    /** The item a POST came to: the one it stored, or the first one of its client id (repeated). */
    private record Stored(long id, Instant sendAt, boolean repeated) {}

    /**
     * Accepts a mail for sending after its hold (be-build.md 7.2 S3). The order keeps mail safe: a repeat of a client
     * id answers its first item before anything else (also when the outbox was switched off since, so a client never
     * falls back to a second, synchronous send of the same mail); then the refusals of contract 4.9, all before
     * anything is stored; then the item and its files in one transaction; then its answer; then its timer.
     *
     * A repeat can also arrive while the first request is still on its way (a forward reads its files from Gmail
     * first, which takes seconds: just when a client times out and repeats). Whatever then refuses the repeat (the
     * duplicate guard, the limit, a forwarded file, the mailbox), the client id is looked up once more: when the first
     * request stored it by now, the repeat answers that item. A 409 never stands for a client id that has an item.
     */
    public OutboxDtos.OutboxAnswer accept(OutboxDtos.OutboxInput input, List<Upload> uploads) {
        if (input == null) throw new BadRequestException("Er ontbreekt een bericht.");
        String me = inbox.me();
        ActorRef who = actor.current();
        String clientId = input.clientId() == null ? "" : input.clientId().strip();
        if (!CLIENT_ID.matcher(clientId).matches()) {
            throw invalid("De clientId moet 8 tot 64 tekens zijn uit A-Z, a-z, 0-9 en . _ : -.");
        }
        Long first = firstOf(me, clientId);
        if (first != null) return answerOf(first, true, me);
        Stored stored;
        try {
            stored = acceptNew(input, uploads, clientId, who, me);
        } catch (RuntimeException refused) {
            Long meanwhile = firstQuietly(me, clientId);
            if (meanwhile == null) throw refused;
            LOG.infof("Inbox: a repeat of outbox item %d came in while the first was stored (%s); answered as a repeat",
                    meanwhile, refused.getClass().getSimpleName());
            return answerOf(meanwhile, true, me);
        }
        /* The answer before the timer, so it shows the item as stored (HELD, also with a hold of 0); the timer in any
           case (a failed answer leaves a stored item, which must still leave: the client repeats and is answered). */
        try {
            return answerOf(stored.id(), stored.repeated(), me);
        } finally {
            if (!stored.repeated()) arm(stored.id(), stored.sendAt());
        }
    }

    /** Everything a new item needs, refused before anything is stored: the input, the plan, then the item itself. */
    private Stored acceptNew(OutboxDtos.OutboxInput input, List<Upload> uploads, String clientId, ActorRef who, String me) {
        if (!config.outboxEnabled()) throw InboxService.refused(InboxCodes.OUTBOX_OFF, "Versturen met wachttijd staat uit.");
        Long forward = input.forwardOfMessageId();
        if (forward != null && (input.threadId() != null || input.replyToMessageId() != null)) {
            throw invalid("Doorsturen begint een nieuw gesprek: geef geen threadId of replyToMessageId mee.");
        }
        int hold = input.holdSeconds() == null ? DEFAULT_HOLD_SECONDS : input.holdSeconds();
        if (hold < 0 || hold > MAX_HOLD_SECONDS) throw invalid("holdSeconds moet tussen 0 en 30 liggen.");
        String signature = InboxService.code(input.signature(), SendPlan.FULL);
        if (!Set.of(SendPlan.FULL, SendPlan.NAME, SendPlan.NONE, SendPlan.AUTO).contains(signature)) {
            throw invalid("signature moet FULL, NAME, NONE of AUTO zijn.");
        }
        boolean quote = input.quote() == null || input.quote();
        String dutch = input.dutch() == null || input.dutch().isBlank() ? null : input.dutch().replace("\r\n", "\n").strip();
        if (dutch != null && dutch.length() > MAX_TEXT_CHARS) throw InboxService.refused(InboxCodes.BODY_TOO_LONG, "Het bericht is te lang.");
        InboxChats.Key key = InboxChats.Key.parse(input.key());
        boolean answer = input.threadId() != null || input.replyToMessageId() != null;
        /* Who it goes to, as typed (checked here, before anything is read). */
        boolean usualTo = answer && (input.to() == null || input.to().isEmpty());
        List<RemoteMail.Address> to = usualTo ? null : answer ? InboxService.recipients(input.to(), true) : null;
        List<RemoteMail.Address> cc = usualTo && (input.cc() == null || input.cc().isEmpty()) ? null
                : InboxService.recipients(input.cc(), false);
        if (input.bcc() != null && input.bcc().stream().filter(value -> value != null && !value.isBlank()).count() > MAX_BCC) {
            throw InboxService.refused(InboxCodes.TOO_MANY_RECIPIENTS, "Te veel adressen voor één mail (hoogstens 50).");
        }
        List<RemoteMail.Address> bcc = InboxService.recipients(input.bcc(), false);
        List<RemoteMail.File> files = new ArrayList<>(InboxService.files(uploads));
        String body;
        String forwardSubject = null;
        if (forward != null) {
            /* A forward may go without a note; the mail passed on is its content. Its files come along (25 MB in all
               with the uploads), read from the mailbox now, before anything is stored. */
            Passed passed = passed(forward, me);
            if (input.forwardFiles() == null || input.forwardFiles()) files.addAll(passedFiles(passed, files));
            body = input.body() == null ? "" : input.body().replace("\r\n", "\n").strip();
            if (body.length() > MAX_TEXT_CHARS) throw InboxService.refused(InboxCodes.BODY_TOO_LONG, "Het bericht is te lang.");
            forwardSubject = InboxService.forwardSubject(passed.subject());
        } else {
            body = InboxService.body(input.body(), files);
        }
        String typedSubject = input.subject() != null && !input.subject().isBlank() ? input.subject() : forwardSubject;
        SendPlan plan = QuarkusTransaction.requiringNew().call(() -> answer
                ? planAnswer(input, to, cc, bcc, body, quote, signature, who, me)
                : planStart(input, typedSubject, key, cc, bcc, body, signature, who, me).forwarding(forward));
        Planned planned = new Planned(plan.withMailLanguage(input.mailLanguage()), key.text());
        return store(clientId, planned, files, hold, dutch, input.allowDuplicate() != null && input.allowDuplicate(), who, me);
    }

    /** The mail a forward passes on, as the caller may see it: its mailbox, its Gmail id, its subject, its files. */
    private record Passed(InboxMailboxEntity mailbox, String remoteId, String subject, List<InboxAttachmentEntity> files) {}

    /** be-contract.md 4.2 forwardOfMessageId: a mail of a mailbox the caller sees, whose body is stored. */
    private Passed passed(long messageId, String me) {
        return QuarkusTransaction.requiringNew().call(() -> {
            InboxMessageEntity mail = InboxMessageEntity.findById(messageId);
            InboxMailboxEntity mailbox = mail == null ? null : InboxMailboxEntity.findById(mail.mailboxId);
            if (mailbox == null || !InboxService.visibleTo(mailbox, me)) {
                throw new InboxRefusal(404, InboxCodes.REPLY_TARGET_GONE, "Het bericht dat je doorstuurt bestaat niet meer.");
            }
            if (mail.bodyFetchedAt == null) {
                /* Without its stored body neither its words nor its files are known here: nothing would be passed on. */
                throw InboxService.refused(InboxCodes.FORWARD_FILE, "Een bijlage van het doorgestuurde bericht kon niet gelezen "
                        + "worden. Probeer het zo opnieuw.");
            }
            List<InboxAttachmentEntity> files = InboxAttachmentEntity.list("messageId = ?1 and inlinePart = false order by id", mail.id);
            return new Passed(mailbox, mail.remoteId, mail.subject, files);
        });
    }

    /** The forwarded mail's files, read from its mailbox now (never in a transaction); any failure refuses the forward. */
    private List<RemoteMail.File> passedFiles(Passed passed, List<RemoteMail.File> uploads) {
        long total = uploads.stream().mapToLong(file -> file.bytes().length).sum();
        List<RemoteMail.File> files = new ArrayList<>();
        for (InboxAttachmentEntity attachment : passed.files()) {
            byte[] bytes;
            try {
                bytes = providers.of(passed.mailbox()).attachment(passed.mailbox(), passed.remoteId(), attachment);
            } catch (RuntimeException unreadable) {
                if (unreadable instanceof GmailException failure) {
                    try {
                        providers.failed(passed.mailbox().id, failure);
                    } catch (RuntimeException unrecorded) {
                        LOG.warnf("Inbox: the mailbox of a forward did not take its failure (%s)", unrecorded.getClass().getSimpleName());
                    }
                }
                throw InboxService.refused(InboxCodes.FORWARD_FILE, "Een bijlage van het doorgestuurde bericht kon niet gelezen "
                        + "worden. Probeer het zo opnieuw.");
            }
            if (bytes == null) {
                throw InboxService.refused(InboxCodes.FORWARD_FILE, "Een bijlage van het doorgestuurde bericht kon niet gelezen "
                        + "worden. Probeer het zo opnieuw.");
            }
            total += bytes.length;
            if (total > 25L * 1024 * 1024) {
                throw InboxService.refused(InboxCodes.FILES_TOO_LARGE, "Bijlagen mogen samen hoogstens 25 MB zijn.");
            }
            files.add(new RemoteMail.File(InboxService.fileName(attachment.fileName), InboxService.mimeType(attachment.mimeType), bytes));
        }
        return files;
    }

    /** An answer: the conversation and the mail answered checked first, with the contract's own sentences. */
    private SendPlan planAnswer(OutboxDtos.OutboxInput input, List<RemoteMail.Address> to, List<RemoteMail.Address> cc,
                                List<RemoteMail.Address> bcc, String body, boolean quote, String signature, ActorRef who,
                                String me) {
        Set<Long> boxes = Set.copyOf(inbox.visibleMailboxes(me).stream().map(box -> box.id).toList());
        long threadId;
        if (input.replyToMessageId() != null) {
            List<Object[]> mail = InboxMessageEntity.getEntityManager().createQuery(
                            "select m.threadId, m.mailboxId from InboxMessageEntity m where m.id = :id", Object[].class)
                    .setParameter("id", input.replyToMessageId()).getResultList();
            if (mail.isEmpty() || !boxes.contains((Long) mail.get(0)[1])) {
                throw new InboxRefusal(404, InboxCodes.REPLY_TARGET_GONE, "Het bericht waarop je antwoordt bestaat niet meer.");
            }
            threadId = (Long) mail.get(0)[0];
            if (input.threadId() != null && input.threadId() != threadId) {
                throw invalid("Het gesprek en het bericht waarop je antwoordt horen niet bij elkaar.");
            }
        } else {
            threadId = input.threadId();
        }
        InboxThreadEntity thread = InboxThreadEntity.findById(threadId);
        if (thread == null || !boxes.contains(thread.mailboxId)) {
            throw new InboxRefusal(404, InboxCodes.THREAD_GONE, "Dit gesprek bestaat niet meer.");
        }
        return inbox.planAnswer(threadId, input.replyToMessageId(), to, cc, bcc, new InboxService.SenderChoice(input.from()),
                who, me, body, quote, signature);
    }

    /**
     * A new conversation in the chat written in, planned exactly as the old send plans one (InboxChats.start). subject:
     * as typed (a forward's "Fwd: ..." when none was typed); blank: the first line of the text, as always.
     */
    private SendPlan planStart(OutboxDtos.OutboxInput input, String subject, InboxChats.Key key, List<RemoteMail.Address> cc,
                               List<RemoteMail.Address> bcc, String body, String signature, ActorRef who, String me) {
        ChatDtos.ChatSendInput asked = new ChatDtos.ChatSendInput(key.text(), body, null, subject, input.to(),
                input.cc(), input.from(), input.mailboxId());
        InboxService.ChatStart start;
        try {
            start = chats.outboxStart(key.text(), asked, me);
        } catch (NotFoundException gone) {
            throw new InboxRefusal(404, InboxCodes.CHAT_GONE, "Deze relatie bestaat niet (meer).");
        }
        List<RemoteMail.Address> to = inbox.startRecipients(start);
        return inbox.planStart(start, to, cc, bcc, InboxService.subject(start.subject()), body, who, me, signature);
    }

    /**
     * The item and its files in one transaction (be-build.md 7.2 S3), under the sender's lock: the client id looked up
     * again (a request of the same id that was stored meanwhile is this one's first item), the duplicate guard, the
     * limit of open items, the insert. The lock makes two requests of one person in this process run the three one
     * after the other, so two sends of the same text under two client ids cannot both pass the guard; between two
     * server instances the unique key still decides for one client id (the loser answers the first item).
     */
    private Stored store(String clientId, Planned planned, List<RemoteMail.File> files, int hold, String dutch,
                         boolean allowDuplicate, ActorRef who, String me) {
        SendPlan plan = planned.plan();
        ReentrantLock lock = senders.computeIfAbsent(me, ignored -> new ReentrantLock());
        boolean locked = false;
        try {
            locked = lock.tryLock(LOCK_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (!locked) LOG.warn("Inbox: an outbox item is stored without its sender's lock (it was held too long)");
        try {
            return QuarkusTransaction.requiringNew().call(() -> {
                InboxOutboxEntity earlier = InboxOutboxEntity.<InboxOutboxEntity>find("username = ?1 and clientId = ?2", me, clientId)
                        .firstResult();
                if (earlier != null) return new Stored(earlier.id, earlier.sendAt, true);
                Instant now = Instant.now();
                if (!allowDuplicate) duplicateGuard(me, planned.chatKey(), plan, files.size(), now);
                if (InboxOutboxEntity.count("username = ?1 and state in ?2", me, OutboxView.OPEN) >= MAX_OPEN_PER_USER) {
                    throw InboxService.refused(InboxCodes.TOO_MANY_PENDING, "Er staan al te veel mails klaar. Wacht tot ze vertrokken zijn.");
                }
                InboxOutboxEntity item = new InboxOutboxEntity();
                item.clientId = clientId;
                item.username = me;
                item.displayName = OutboxView.fit(who.displayName(), 200);
                item.chatKey = planned.chatKey();
                item.mailboxId = plan.mailboxId();
                item.threadId = plan.threadId();
                item.replyToMessageId = plan.replyToMessageId();
                item.forwardOfMessageId = plan.forwardOfMessageId();
                item.fromEmail = plan.fromEmail();
                item.fromName = OutboxView.fit(plan.fromName(), 200);
                item.toJson = MailAddresses.toJson(json, plan.to());
                item.ccJson = MailAddresses.toJson(json, plan.cc());
                item.bccJson = MailAddresses.toJson(json, plan.bcc());
                item.subject = OutboxView.fit(plan.subject(), 500);
                item.body = ThreadStore.safe(plan.body());
                item.dutchText = ThreadStore.safe(dutch);
                item.quote = plan.quote();
                item.signature = plan.storedSignature();
                item.partyType = plan.partyType();
                item.partyId = plan.partyId();
                item.state = HELD;
                item.sendAt = now.plusSeconds(hold);
                item.attempts = 0;
                item.rfcMessageId = messageId(plan.fromEmail());
                item.createdAt = now;
                item.updatedAt = now;
                item.persist();
                int position = 0;
                for (RemoteMail.File file : files) {
                    InboxOutboxFileEntity row = new InboxOutboxFileEntity();
                    row.outboxId = item.id;
                    row.position = position++;
                    row.fileName = OutboxView.fit(file.fileName(), 300);
                    row.mimeType = OutboxView.fit(file.mimeType(), 150);
                    row.sizeBytes = file.bytes().length;
                    row.bytes = file.bytes();
                    row.persist();
                }
                InboxOutboxEntity.flush();
                return new Stored(item.id, item.sendAt, false);
            });
        } catch (RuntimeException failed) {
            if (!ThreadStore.uniqueViolation(failed)) throw failed;
            /* The same client id came in twice at the same moment (two instances): the first one stored is the item. */
            Long first = firstOf(me, clientId);
            if (first == null) throw failed;
            return new Stored(first, null, true);
        } finally {
            if (locked) lock.unlock();
        }
    }

    /**
     * The same sender, chat, recipients (by address, any case, any order), text and number of files within a minute
     * under another client id. sendAt is never before createdAt, so its bound only lets the state index do the work.
     */
    private void duplicateGuard(String me, String chatKey, SendPlan plan, int files, Instant now) {
        Instant since = now.minus(DUPLICATE_WINDOW);
        List<InboxOutboxEntity> recent = InboxOutboxEntity.list(
                "username = ?1 and chatKey = ?2 and createdAt > ?3 and sendAt > ?3 and state in ?4",
                me, chatKey, since, List.of(HELD, SENDING, SENT, MAYBE_SENT));
        String body = ThreadStore.safe(plan.body());
        for (InboxOutboxEntity item : recent) {
            if (Objects.equals(item.body, body) && emails(item.toJson).equals(emails(plan.to()))
                    && emails(item.ccJson).equals(emails(plan.cc())) && emails(item.bccJson).equals(emails(plan.bcc()))
                    && InboxOutboxFileEntity.count("outboxId", item.id) == files) {
                throw InboxService.refused(InboxCodes.DUPLICATE, "Dezelfde mail staat al klaar of is net vertrokken.");
            }
        }
    }

    private Set<String> emails(String stored) {
        return emails(MailAddresses.fromJson(json, stored));
    }

    private static Set<String> emails(List<RemoteMail.Address> addresses) {
        Set<String> found = new TreeSet<>();
        for (RemoteMail.Address address : addresses) {
            if (address.email() != null) found.add(address.email().strip().toLowerCase(Locale.ROOT));
        }
        return found;
    }

    /** The Message-ID a mail of the outbox leaves with: found again in a sync whatever happened to the call. */
    static String messageId(String fromEmail) {
        String domain = InboxDirectory.domainOf(fromEmail);
        return "<r9." + UUID.randomUUID() + "@" + (domain == null || domain.isBlank() ? "enrosed.be" : domain) + ">";
    }

    /** The caller's item of this client id (in any state), or null. */
    private Long firstOf(String me, String clientId) {
        return QuarkusTransaction.requiringNew().call(() -> {
            InboxOutboxEntity found = InboxOutboxEntity.<InboxOutboxEntity>find("username = ?1 and clientId = ?2", me, clientId)
                    .firstResult();
            return found == null ? null : found.id;
        });
    }

    /** firstOf when something else already went wrong: a failure here keeps the first failure (null). */
    private Long firstQuietly(String me, String clientId) {
        try {
            return firstOf(me, clientId);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * POST /outbox's answer: the item (with now), its chat's row (null when the chat has none, or when that row cannot
     * be made: the item is what the client needs to undo), repeated.
     */
    private OutboxDtos.OutboxAnswer answerOf(long id, boolean repeated, String me) {
        OutboxDtos.OutboxItem shown = shown(id, me);
        return new OutboxDtos.OutboxAnswer(shown, rowOf(shown.chatKey(), me), repeated);
    }

    /** A chat's row for the caller in a transaction of its own; null when there is none or it cannot be made (logged). */
    private ChatDtos.ChatRow rowOf(String key, String me) {
        try {
            return QuarkusTransaction.requiringNew().call(() -> chats.outboxRow(key, me));
        } catch (RuntimeException failed) {
            LOG.warnf("Inbox: the chat row of an outbox answer could not be made (%s); answered without it",
                    failed.getClass().getSimpleName());
            return null;
        }
    }

    private static InboxRefusal invalid(String sentence) {
        return InboxService.refused(InboxCodes.INVALID, sentence);
    }

    private static InboxRefusal gone() {
        return new InboxRefusal(404, InboxCodes.OUTBOX_GONE, "Deze mail bestaat niet (meer).");
    }

    /* ================================================================== the other calls */

    /**
     * GET /outbox/{id}: the item, its stored mail once it left and is stored, its chat's row. The mail and the row are
     * extras, each made on its own (null when they cannot be: the item is the answer).
     */
    public OutboxDtos.OutboxStatus status(long id) {
        String me = inbox.me();
        OutboxDtos.OutboxItem shown = QuarkusTransaction.requiringNew().call(() -> {
            InboxOutboxEntity item = visible(id, me);
            return view.item(item, view.files(List.of(id)).get(id), me, Instant.now());
        });
        ChatDtos.ChatMessage message = null;
        if (SENT.equals(shown.state()) && shown.messageId() != null) {
            try {
                message = QuarkusTransaction.requiringNew().call(() -> chats.outboxMessage(shown.messageId(), me));
            } catch (RuntimeException failed) {
                LOG.warnf("Inbox: the stored mail of outbox item %d could not be read (%s); answered without it", id,
                        failed.getClass().getSimpleName());
            }
        }
        return new OutboxDtos.OutboxStatus(shown, message, rowOf(shown.chatKey(), me));
    }

    /**
     * GET /outbox: the open items of the mailboxes the caller sees, and the caller's own open items wherever they are
     * (a mailbox that is no longer his to see keeps his failed mail reachable: he must be able to read and dismiss
     * it); mine: only the caller's. With clientId the caller's item of that id in any state (0 or 1), for a client
     * that crashed between sending the call and reading its answer.
     */
    public OutboxDtos.OutboxList list(boolean mine, String clientId) {
        String me = inbox.me();
        return QuarkusTransaction.requiringNew().call(() -> {
            Instant now = Instant.now();
            List<InboxOutboxEntity> items;
            if (clientId != null && !clientId.isBlank()) {
                items = InboxOutboxEntity.list("username = ?1 and clientId = ?2", me, clientId.strip());
            } else {
                Map<Long, InboxOutboxEntity> found = new LinkedHashMap<>();
                for (InboxOutboxEntity item : view.open(inbox.visibleMailboxes(me).stream().map(box -> box.id).toList())) {
                    found.put(item.id, item);
                }
                for (InboxOutboxEntity item : view.openOf(me)) found.putIfAbsent(item.id, item);
                items = new ArrayList<>(found.values());
                if (mine) items.removeIf(item -> !item.username.equals(me));
                items.sort(Comparator.comparing((InboxOutboxEntity item) -> item.createdAt).thenComparing(item -> item.id));
            }
            Map<Long, List<OutboxView.FileRow>> files = view.files(items.stream().map(item -> item.id).toList());
            return new OutboxDtos.OutboxList(items.stream().map(item -> view.item(item, files.get(item.id), me, now)).toList(), now);
        });
    }

    /**
     * POST /outbox/{id}/cancel: the mirror of the claim, one atomic update from HELD. A repeat on an item that is
     * CANCELLED answers it again; any other state is too late (409 TOO_LATE with the item as it stands).
     */
    public OutboxDtos.OutboxItem cancel(long id) {
        String me = inbox.me();
        ownItem(id, me);
        int done = QuarkusTransaction.requiringNew().call(() -> InboxOutboxEntity.update(
                "state = ?1, updatedAt = ?2 where id = ?3 and state = ?4", CANCELLED, Instant.now(), id, HELD));
        OutboxDtos.OutboxItem item = shown(id, me);
        if (done == 1 || CANCELLED.equals(item.state())) return item;
        throw new InboxRefusal(409, InboxCodes.TOO_LATE, "Deze mail is al onderweg.", Map.of("item", item));
    }

    /**
     * POST /outbox/{id}/retry: only a FAILED item Gmail clearly did not send (retryable) goes back to HELD, to leave
     * now; the same item and client id, so no second mail can come of it. Never in MAYBE_SENT. The answer is read
     * before the timer is set, so it shows HELD with sendAt now (the contract's answer), not the worker's next state.
     */
    public OutboxDtos.OutboxItem retry(long id) {
        String me = inbox.me();
        ownItem(id, me);
        Instant now = Instant.now();
        int done = QuarkusTransaction.requiringNew().call(() -> InboxOutboxEntity.update(
                "state = ?1, sendAt = ?2, updatedAt = ?2, errorCode = null, errorMessage = null, retryable = null"
                        + " where id = ?3 and state = ?4 and retryable = true", HELD, now, id, FAILED));
        if (done == 0) throw InboxService.refused(InboxCodes.NOT_RETRYABLE, "Deze mail kan niet opnieuw verstuurd worden.");
        try {
            return shown(id, me);
        } finally {
            arm(id, now);
        }
    }

    /** DELETE /outbox/{id}: a FAILED or MAYBE_SENT item off the screen (DISMISSED); the answer still carries the text. */
    public OutboxDtos.OutboxItem dismiss(long id) {
        String me = inbox.me();
        InboxOutboxEntity item = ownItem(id, me);
        if (HELD.equals(item.state) || SENDING.equals(item.state)) {
            throw InboxService.refused(InboxCodes.ACTIVE, "Deze mail staat nog klaar. Maak het versturen eerst ongedaan.");
        }
        QuarkusTransaction.requiringNew().call(() -> InboxOutboxEntity.update(
                "state = ?1, updatedAt = ?2 where id = ?3 and state in ?4", DISMISSED, Instant.now(), id, List.of(FAILED, MAYBE_SENT)));
        OutboxDtos.OutboxItem now = shown(id, me);
        if (HELD.equals(now.state()) || SENDING.equals(now.state())) {
            /* Retried by its sender in the same moment. */
            throw InboxService.refused(InboxCodes.ACTIVE, "Deze mail staat nog klaar. Maak het versturen eerst ongedaan.");
        }
        return now;
    }

    /**
     * GET /mails/{id}/reply-defaults (be-contract.md 4.8): what an answer to that mail starts with: its subject with a
     * reply mark, its sender (or Reply-To) with everyone else of it in copy, our address it was written to, a quote.
     */
    public OutboxDtos.ReplyDefaults replyDefaults(long messageId) {
        String me = inbox.me();
        return QuarkusTransaction.requiringNew().call(() -> {
            InboxMessageEntity mail = InboxMessageEntity.findById(messageId);
            InboxMailboxEntity mailbox = mail == null ? null : InboxMailboxEntity.findById(mail.mailboxId);
            InboxThreadEntity thread = mail == null ? null : InboxThreadEntity.findById(mail.threadId);
            if (mailbox == null || thread == null || !InboxService.visibleTo(mailbox, me)) throw new NotFoundException("Bericht", messageId);
            InboxService.Recipients usual = inbox.replyRecipients(thread, InboxService.MailHead.of(mail), store.own());
            String subject = ThreadStore.replySubject(mail.subject == null || mail.subject.isBlank() ? thread.subject : mail.subject.strip());
            String from = InboxMessageEntity.IN.equals(mail.direction) ? inbox.wroteTo(mailbox, mail.toJson, mail.ccJson) : null;
            String words = mail.ownText != null ? mail.ownText : mail.bodyText != null ? mail.bodyText : MailHtml.unescape(mail.snippet);
            return new OutboxDtos.ReplyDefaults(mail.id, mail.threadId, mail.mailboxId, subject, usual.to(), usual.cc(), from,
                    new OutboxDtos.ReplyQuote(new InboxDtos.Address(mail.fromName, mail.fromEmail), mail.sentAt, excerpt(words)));
        });
    }

    /**
     * The first words of a text on one line, at most about 140 characters, cut at a word; never between the two
     * halves of one character (a lone half makes the JSON unreadable for a strict decoder such as Swift's).
     */
    static String excerpt(String text) {
        String line = ThreadStore.oneLine(text);
        if (line.length() <= 140) return line;
        int space = line.lastIndexOf(' ', 140);
        int end = space > 70 ? space : 140;
        if (Character.isHighSurrogate(line.charAt(end - 1))) end--;
        return line.substring(0, end) + "…";
    }

    /**
     * The item when the caller sent it (his own items are always his to see and act on, also when their mailbox is
     * no longer visible to him), or when the caller may see its mailbox; else 404 OUTBOX_GONE.
     */
    private InboxOutboxEntity visible(long id, String me) {
        InboxOutboxEntity item = InboxOutboxEntity.findById(id);
        if (item == null) throw gone();
        if (item.username.equals(me)) return item;
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(item.mailboxId);
        if (mailbox == null || !InboxService.visibleTo(mailbox, me)) throw gone();
        return item;
    }

    /** The caller's own item (cancel, retry and dismiss are the sender's own: 409 NOT_YOURS for a colleague). */
    private InboxOutboxEntity ownItem(long id, String me) {
        InboxOutboxEntity item = QuarkusTransaction.requiringNew().call(() -> visible(id, me));
        if (!item.username.equals(me)) throw InboxService.refused(InboxCodes.NOT_YOURS, "Alleen wie de mail verstuurde kan dit.");
        return item;
    }

    private OutboxDtos.OutboxItem shown(long id, String me) {
        return QuarkusTransaction.requiringNew().call(() -> {
            InboxOutboxEntity item = InboxOutboxEntity.findById(id);
            if (item == null) throw gone();
            return view.item(item, view.files(List.of(id)).get(id), me, Instant.now());
        });
    }

    /* ================================================================== the worker */

    /** A timer for this item at its sendAt (at once when that has come); one per item in this process. */
    void arm(long id, Instant sendAt) {
        if (stopping) return;
        Object timer = new Object();
        if (timers.putIfAbsent(id, timer) != null) return;
        long delay = sendAt == null ? 0 : Math.max(0, Duration.between(Instant.now(), sendAt).toMillis());
        try {
            worker.schedule(() -> fire(id, timer), delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException goingDown) {
            timers.remove(id, timer);
        }
    }

    private void fire(long id, Object timer) {
        try {
            if (!stopping) deliver(id, timer);
        } catch (Throwable failure) {
            /* Whatever happened, nothing is tried again here: recovery looks at the item's state. */
            LOG.warnf("Inbox: outbox item %d: the worker stopped (%s)", id, failure.getClass().getSimpleName());
        } finally {
            timers.remove(id, timer);
        }
    }

    /** What the worker needs to send an item and to store it afterwards. */
    private record Prepared(InboxMailboxEntity mailbox, RemoteMail.Outgoing mail, Long threadId, String username,
                            String displayName, String subject, String partyType, Long partyId, String bccJson,
                            String dutch) {}

    /**
     * One item at its time (be-build.md 7.2 S4): claim, compose, the one Gmail call, the outcome recorded first, then
     * the mail stored as the sender. The claim also holds the rule of max-late-minutes: a timer that runs that much
     * late (two slow sends before it, a long pause of the machine) sends nothing; the item becomes FAILED EXPIRED, as
     * after a server that was away (after a long gap the user decides).
     */
    private void deliver(long id, Object timer) {
        Instant now = Instant.now();
        Instant oldest = now.minus(config.outboxMaxLate()).minus(LATE_GRACE);
        /* 1. The claim: one statement, its own transaction. Zero rows: cancelled, taken by another instance, early or
              too late. */
        int claimed = QuarkusTransaction.requiringNew().call(() -> InboxOutboxEntity.update(
                "state = ?1, attemptAt = ?2, attempts = attempts + 1, updatedAt = ?2 where id = ?3 and state = ?4"
                        + " and sendAt <= ?2 and sendAt >= ?5",
                SENDING, now, id, HELD, oldest));
        if (claimed == 0) {
            unclaimed(id, timer, oldest);
            return;
        }
        /* The item is this process's call now: the timer's work is done (a retry later arms a new one), and recovery
           leaves it SENDING while the call runs. */
        timers.remove(id, timer);
        Object call = new Object();
        inFlight.put(id, call);
        try {
            send(id);
        } finally {
            inFlight.remove(id, call);
        }
    }

    /**
     * A timer that found nothing to claim. Too late: FAILED EXPIRED (still only from HELD). Early (a clock that
     * moved): armed again for its time. Anything else (cancelled, taken by another instance) is left alone; an item
     * still HELD and due without a timer is armed by recovery within 15 s.
     */
    private void unclaimed(long id, Object timer, Instant oldest) {
        try {
            InboxOutboxEntity item = QuarkusTransaction.requiringNew().call(() -> InboxOutboxEntity.findById(id));
            if (item == null || !HELD.equals(item.state)) return;
            if (item.sendAt.isBefore(oldest)) {
                int expired = QuarkusTransaction.requiringNew().call(() -> InboxOutboxEntity.update(
                        "state = ?1, errorCode = ?2, errorMessage = ?3, retryable = true, updatedAt = ?4 where id = ?5"
                                + " and state = ?6 and sendAt < ?7",
                        FAILED, InboxCodes.EXPIRED, message(InboxCodes.EXPIRED), Instant.now(), id, HELD, oldest));
                if (expired > 0) LOG.warnf("Inbox: outbox item %d came to its turn too late: EXPIRED", id);
            } else if (item.sendAt.isAfter(Instant.now())) {
                timers.remove(id, timer);
                arm(id, item.sendAt);
            }
        } catch (RuntimeException unreadable) {
            /* Recovery looks at it. */
        }
    }

    /** Steps 2 to 6 of a claimed item: compose, the one Gmail call, the outcome first, then the mail stored. */
    private void send(long id) {
        /* 2. Compose in a transaction, after checking the mailbox, the sender and the conversation again. */
        Prepared prepared;
        try {
            prepared = QuarkusTransaction.requiringNew().call(() -> prepare(id));
        } catch (InboxRefusal refused) {
            recordOutcome(id, refused.code());
            return;
        } catch (RuntimeException failed) {
            LOG.warnf("Inbox: outbox item %d could not be composed (%s); it did not leave", id, failed.getClass().getSimpleName());
            recordOutcome(id, InboxCodes.NOT_SENT);
            return;
        }
        /* 3. The one Gmail call, outside every transaction. */
        RemoteMail.Sent sent;
        try {
            sent = providers.of(prepared.mailbox()).send(prepared.mailbox(), prepared.mail());
        } catch (GmailException failure) {
            /* 4. What the failure says about the mailbox (a lost grant) first, so whoever sees the outcome sees the
                  mailbox's state with it; then the outcome, recorded whatever became of that. */
            try {
                providers.failed(prepared.mailbox().id, failure);
            } catch (RuntimeException unrecorded) {
                LOG.warnf("Inbox: the mailbox of outbox item %d did not take its failure (%s)", id, unrecorded.getClass().getSimpleName());
            }
            recordOutcome(id, InboxService.sendFailure(failure));
            return;
        } catch (RuntimeException unknown) {
            /* Not a refusal from Google: it may have failed after the request went out. Never a second try. */
            LOG.warnf("Inbox: outbox item %d: the send ended in %s; it may have left", id, unknown.getClass().getSimpleName());
            recordOutcome(id, InboxCodes.MAYBE_SENT);
            return;
        }
        /* 4. The outcome first, alone. */
        recordSent(id, sent);
        /* 5. and 6. The mail stored as the sender would have stored it, then the reads it made echoed. */
        stored(id, prepared, sent);
    }

    /**
     * Step 2: the item as it was accepted, composed now. The mailbox must still be connected and the sender's, the
     * From one of its identities; the conversation is the one the mail answered stands in now (else the stored one)
     * and must exist. When the mail answered is gone but its conversation is not, the conversation's newest mail
     * gives the reply headers and the quote; the recipients stay the fixed ones.
     */
    private Prepared prepare(long id) {
        InboxOutboxEntity item = InboxOutboxEntity.findById(id);
        if (item == null) throw new IllegalStateException("outbox item gone");
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(item.mailboxId);
        if (mailbox == null || !InboxService.visibleTo(mailbox, item.username)
                || InboxSenders.find(mailbox, json, item.fromEmail) == null) {
            throw InboxService.refused(InboxCodes.MAILBOX_GONE, "mailbox");
        }
        if (!InboxMailboxEntity.CONNECTED.equals(mailbox.status)) throw InboxService.refused(InboxCodes.RECONNECT, "reconnect");
        SendPlan plan = view.plan(item);
        Long threadId = null;
        if (item.threadId != null) {
            InboxMessageEntity answered = item.replyToMessageId == null ? null : InboxMessageEntity.findById(item.replyToMessageId);
            threadId = answered != null && answered.mailboxId.equals(item.mailboxId) ? answered.threadId : item.threadId;
            InboxThreadEntity thread = InboxThreadEntity.findById(threadId);
            if (thread == null || !thread.mailboxId.equals(item.mailboxId)) throw InboxService.refused(InboxCodes.THREAD_GONE, "thread");
            if (answered == null || !answered.threadId.equals(thread.id)) {
                InboxMessageEntity newest = InboxService.newestOf(thread.id);
                answered = newest;
            }
            plan = plan.answering(thread.id, answered == null ? null : answered.id);
        }
        List<RemoteMail.File> files = new ArrayList<>();
        for (InboxOutboxFileEntity file : InboxOutboxFileEntity.<InboxOutboxFileEntity>list("outboxId = ?1 order by position, id", id)) {
            if (file.bytes == null) throw new IllegalStateException("outbox file without bytes");
            files.add(new RemoteMail.File(file.fileName, file.mimeType, file.bytes));
        }
        RemoteMail.Outgoing mail = inbox.compose(plan, mailbox, files, item.rfcMessageId);
        return new Prepared(mailbox, mail, threadId, item.username, view.sentBy(item), plan.subject(), item.partyType,
                item.partyId, item.bccJson, item.dutchText);
    }

    /** What an outcome code means for the sender (be-contract.md 4.9): its sentence and whether a retry may follow. */
    static String message(String code) {
        return switch (code) {
            case InboxCodes.RATE_LIMITED -> "Gmail vroeg om even te wachten; de mail is niet vertrokken. Probeer het zo opnieuw.";
            case InboxCodes.RECONNECT -> "De koppeling met Google is verlopen; de mail is niet vertrokken. Koppel de mailbox "
                    + "opnieuw en verstuur dan.";
            case InboxCodes.MAILBOX_GONE -> "Deze mailbox bestaat niet (meer) of je mag er niet uit versturen.";
            case InboxCodes.THREAD_GONE -> "Dit gesprek bestaat niet meer in de mailbox. Verstuur het als nieuw onderwerp.";
            case InboxCodes.EXPIRED -> "De server was even weg; deze mail is niet vertrokken. Verstuur opnieuw.";
            case InboxCodes.MAYBE_SENT -> "De mail is mogelijk toch vertrokken. Kijk in Verzonden voor je opnieuw verstuurt.";
            default -> "Versturen is mislukt; de mail is niet vertrokken.";
        };
    }

    static boolean retryable(String code) {
        return !InboxCodes.MAILBOX_GONE.equals(code) && !InboxCodes.THREAD_GONE.equals(code)
                && !InboxCodes.MAYBE_SENT.equals(code);
    }

    /**
     * An outcome that is not "sent", recorded alone: FAILED with its code, or MAYBE_SENT. From SENDING, or over a
     * MAYBE_SENT that recovery wrote after the call ran past the in-flight cap (a clear "no" from Gmail is the better
     * knowledge).
     */
    private void recordOutcome(long id, String code) {
        String state = InboxCodes.MAYBE_SENT.equals(code) ? MAYBE_SENT : FAILED;
        String known = InboxCodes.ALL.contains(code) ? code : InboxCodes.NOT_SENT;
        try {
            QuarkusTransaction.requiringNew().call(() -> InboxOutboxEntity.update(
                    "state = ?1, errorCode = ?2, errorMessage = ?3, retryable = ?4, updatedAt = ?5 where id = ?6 and state in ?7",
                    state, known, message(known), retryable(known), Instant.now(), id, List.of(SENDING, MAYBE_SENT)));
            LOG.infof("Inbox: outbox item %d ended in %s (%s)", id, state, known);
        } catch (RuntimeException failed) {
            /* The item stays SENDING; recovery makes it MAYBE_SENT, the safe reading. */
            LOG.warnf("Inbox: the outcome of outbox item %d was not recorded (%s)", id, failed.getClass().getSimpleName());
        }
    }

    /**
     * Gmail took it: SENT with Gmail's id, before anything else (from SENDING, or over a MAYBE_SENT of recovery). An
     * item that is neither (dismissed by its sender meanwhile, or made SENT by a mail the sync found) keeps its state
     * and the Gmail id it already knows; only an empty one is filled.
     */
    private void recordSent(long id, RemoteMail.Sent sent) {
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                Instant now = Instant.now();
                String remote = ThreadStore.cut(sent.messageRemoteId(), 64);
                int done = InboxOutboxEntity.update("state = ?1, sentRemoteId = ?2, sentAt = ?3, updatedAt = ?3, errorCode = null,"
                        + " errorMessage = null, retryable = null where id = ?4 and state in ?5", SENT, remote, now, id,
                        List.of(SENDING, MAYBE_SENT));
                if (done == 0) {
                    InboxOutboxEntity.update("sentRemoteId = coalesce(sentRemoteId, ?1), sentAt = coalesce(sentAt, ?2),"
                            + " updatedAt = ?2 where id = ?3", remote, now, id);
                }
            });
            LOG.infof("Inbox: outbox item %d left", id);
        } catch (RuntimeException failed) {
            /* It left. Recovery reads SENDING as MAYBE_SENT, and the store below (or the next sync) finds the mail. */
            LOG.warnf("Inbox: outbox item %d left but its outcome was not recorded (%s)", id, failed.getClass().getSimpleName());
        }
    }

    /**
     * Step 5: the mail stored in its conversation as the old send stores it (state, assignee, read, the Logboek line in
     * the sender's name), the item linked to it, the mail's blind copies and Dutch text written, the file bytes
     * cleared. When this fails the item stays SENT without its mail; the next sync links it (SendStore).
     */
    private void stored(long id, Prepared prepared, RemoteMail.Sent sent) {
        InboxService.Outcome outcome = null;
        try {
            InboxDirectory.Party party = prepared.partyType() == null || prepared.partyId() == null ? null
                    : directory.party(prepared.partyType(), prepared.partyId());
            outcome = asSender(prepared.username(), prepared.displayName(), () -> InboxService.retryOnUniqueViolation(() -> {
                InboxService.Outcome done = inbox.afterSend(prepared.mailbox(), sent, prepared.threadId(),
                        InboxThreadEntity.WAITING, null, party, prepared.username(), prepared.subject());
                link(id, prepared, sent);
                return done;
            }));
        } catch (RuntimeException failed) {
            LOG.warnf("Inbox: outbox item %d left but is not stored here yet (%s); the next sync brings it",
                    id, failed.getClass().getSimpleName());
        }
        if (outcome != null && outcome.read() != null) inbox.echoRead(List.of(outcome.read()));
    }

    /**
     * In afterSend's transaction: the item knows its mail (unless it already knows another mail of Gmail's, which only a
     * mail that left twice can cause), the mail its blind copies, its Dutch text and its sender. The mail is stored
     * by Gmail's own answer, so an item whose outcome could not be written (still SENDING, or MAYBE_SENT by now)
     * becomes SENT here, with that Gmail id.
     */
    private void link(long id, Prepared prepared, RemoteMail.Sent sent) {
        InboxMessageEntity mail = InboxMessageEntity.<InboxMessageEntity>find("mailboxId = ?1 and remoteId = ?2",
                prepared.mailbox().id, sent.messageRemoteId()).firstResult();
        if (mail == null) return;
        Instant now = Instant.now();
        String remote = ThreadStore.cut(sent.messageRemoteId(), 64);
        if (mail.sentBy == null) mail.sentBy = prepared.username();
        if (prepared.bccJson() != null && !"[]".equals(prepared.bccJson()) && mail.bccJson == null) mail.bccJson = prepared.bccJson();
        if (prepared.dutch() != null && mail.translationNl == null) {
            mail.translationNl = prepared.dutch();
            mail.translationAt = now;
        }
        InboxOutboxEntity.update("sentMessageId = ?1, sentThreadId = ?2, updatedAt = ?3 where id = ?4"
                + " and (sentRemoteId is null or sentRemoteId = ?5)", mail.id, mail.threadId, now, id, remote);
        InboxOutboxEntity.update("state = ?1, sentRemoteId = coalesce(sentRemoteId, ?2), sentAt = coalesce(sentAt, ?3),"
                + " errorCode = null, errorMessage = null, retryable = null, updatedAt = ?3 where id = ?4 and state in ?5",
                SENT, remote, now, id, List.of(SENDING, MAYBE_SENT));
        InboxOutboxFileEntity.update("bytes = null where outboxId = ?1", id);
    }

    /**
     * Runs work as the item's sender (be-build.md 7.2 S4 step 5): a request context of its own whose identity is the
     * staff member, as AdminIdentityProvider builds one, so the Logboek names the person and not "Systeem". When the
     * identity cannot be set the work runs all the same (storing the mail matters more than the name in the Logboek).
     */
    private <T> T asSender(String username, String displayName, Supplier<T> work) {
        ManagedContext request = Arc.container().requestContext();
        boolean own = !request.isActive();
        if (own) request.activate();
        try {
            try {
                String name = displayName == null || displayName.isBlank() ? names.displayNameFor(username) : displayName;
                CurrentIdentityAssociation association = Arc.container().instance(CurrentIdentityAssociation.class).get();
                association.setIdentity(QuarkusSecurityIdentity.builder()
                        .setPrincipal(() -> username)
                        .addAttribute(AdminIdentityProvider.DISPLAY_NAME_ATTRIBUTE, name == null ? username : name)
                        .addRole(AdminIdentityProvider.ADMIN_ROLE)
                        .build());
            } catch (RuntimeException unset) {
                LOG.warnf("Inbox: the outbox could not act as its sender (%s); the Logboek names the system",
                        unset.getClass().getSimpleName());
            }
            return work.get();
        } finally {
            if (own) request.terminate();
        }
    }

    /* ================================================================== recovery */

    /**
     * Recovery's periodic run must never end: a ScheduledThreadPoolExecutor drops every later run of a task that
     * threw once, so everything is caught here, an Error too (logged by its class).
     */
    private void recoverSafely() {
        try {
            recover();
        } catch (Throwable failed) {
            LOG.warnf("Inbox: outbox recovery failed (%s); it runs again in 15 s", failed.getClass().getSimpleName());
        }
    }

    /**
     * At start and every 15 s (be-build.md 7.2 S5):
     * - SENDING whose Gmail call began more than stale-seconds ago: MAYBE_SENT. Never a second call. A call this
     *   process is still making is left SENDING (up to IN_FLIGHT_CAP): its own outcome follows.
     * - HELD whose time came and that no timer of this process holds: more than max-late-minutes late, FAILED EXPIRED
     *   (after a long gap the user decides); else it leaves now. HELD still in its hold: a timer at its time.
     * - The file bytes of SENT, CANCELLED and DISMISSED items go. After 30 days such an item keeps only what answers a
     *   repeat of its client id (id, client id, state, the mail it became); its words, addresses and files go. FAILED
     *   and MAYBE_SENT items are never touched here.
     */
    void recover() {
        if (stopping) return;
        Instant now = Instant.now();
        Instant stale = now.minus(config.outboxStale());
        Instant cap = stale.minus(IN_FLIGHT_CAP);
        List<Long> busy = List.copyOf(inFlight.keySet());
        int maybe = QuarkusTransaction.requiringNew().call(() -> busy.isEmpty()
                ? InboxOutboxEntity.update("state = ?1, errorCode = ?2, errorMessage = ?3, retryable = false, updatedAt = ?4"
                        + " where state = ?5 and attemptAt < ?6",
                        MAYBE_SENT, InboxCodes.MAYBE_SENT, message(InboxCodes.MAYBE_SENT), now, SENDING, stale)
                : InboxOutboxEntity.update("state = ?1, errorCode = ?2, errorMessage = ?3, retryable = false, updatedAt = ?4"
                        + " where state = ?5 and attemptAt < ?6 and (id not in ?7 or attemptAt < ?8)",
                        MAYBE_SENT, InboxCodes.MAYBE_SENT, message(InboxCodes.MAYBE_SENT), now, SENDING, stale, busy, cap));
        if (maybe > 0) LOG.warnf("Inbox: %d outbox item(s) got no outcome in time: MAYBE_SENT", maybe);
        List<Object[]> held = QuarkusTransaction.requiringNew().call(() -> InboxOutboxEntity.getEntityManager()
                .createQuery("select o.id, o.sendAt from InboxOutboxEntity o where o.state = :held", Object[].class)
                .setParameter("held", HELD).getResultList());
        Instant late = now.minus(config.outboxMaxLate());
        for (Object[] row : held) {
            long id = (Long) row[0];
            Instant sendAt = (Instant) row[1];
            if (timers.containsKey(id)) continue;
            if (sendAt.isBefore(late)) {
                int expired = QuarkusTransaction.requiringNew().call(() -> InboxOutboxEntity.update(
                        "state = ?1, errorCode = ?2, errorMessage = ?3, retryable = true, updatedAt = ?4 where id = ?5 and state = ?6",
                        FAILED, InboxCodes.EXPIRED, message(InboxCodes.EXPIRED), Instant.now(), id, HELD));
                if (expired > 0) LOG.warnf("Inbox: outbox item %d was held past its time while the server was away: EXPIRED", id);
            } else {
                arm(id, sendAt);
            }
        }
        QuarkusTransaction.requiringNew().run(() -> InboxOutboxFileEntity.update("bytes = null where bytes is not null and outboxId in"
                + " (select o.id from InboxOutboxEntity o where o.state in ?1)", CLOSED));
        Instant pruned = lastPrune;
        if (pruned == null || !now.isBefore(pruned.plus(PRUNE_EVERY))) {
            lastPrune = now;
            Instant old = now.minus(KEEP_CLOSED);
            int emptied = QuarkusTransaction.requiringNew().call(() -> {
                InboxOutboxFileEntity.delete("outboxId in (select o.id from InboxOutboxEntity o where o.state in ?1 and o.updatedAt < ?2)",
                        CLOSED, old);
                /* The row stays: a repeat of its client id (a phone that was away for weeks) answers it and sends nothing. */
                return InboxOutboxEntity.update("body = '', dutchText = null, subject = null, toJson = '[]', ccJson = '[]',"
                        + " bccJson = '[]' where state in ?1 and updatedAt < ?2 and (body <> '' or dutchText is not null"
                        + " or subject is not null or toJson <> '[]' or ccJson <> '[]' or bccJson <> '[]')", CLOSED, old);
            });
            if (emptied > 0) LOG.infof("Inbox: %d closed outbox item(s) older than 30 days kept only their client id", emptied);
        }
    }
}
