package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.audit.ActivityLogService;
import be.enrosed.shared.security.ActorRef;
import be.enrosed.shared.security.AdminIdentityProvider;
import be.enrosed.shared.security.CurrentActor;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static be.enrosed.inbox.InboxDtos.*;

/**
 * The Inbox for staff: lists, one conversation, its work state and party, replies and new mail. Every read and every
 * change first checks that the caller may see the mailbox (TEAM, or the mailbox they connected themselves). Provider
 * calls never run inside a transaction.
 */
@ApplicationScoped
public class InboxService {
    private static final Logger LOG = Logger.getLogger(InboxService.class);
    public static final ZoneId ZONE = ZoneId.of("Europe/Brussels");
    private static final int DEFAULT_LIMIT = 40;
    private static final int MAX_LIMIT = 100;
    private static final long MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024;
    private static final int MAX_RECIPIENTS = 50;
    private static final int MAX_BODY_CHARS = 100_000;
    private static final String ENTITY = "INBOX_THREAD";
    private static final Locale DUTCH = Locale.forLanguageTag("nl-BE");

    @Inject CurrentActor actor;
    @Inject AdminIdentityProvider names;
    @Inject InboxDirectory directory;
    @Inject ThreadStore store;
    @Inject InboxProviders providers;
    @Inject Instance<ActivityLogService> activity;
    @Inject ObjectMapper json;
    @Inject EntityManager em;
    @Inject InboxMoments moments;
    @Inject InboxNotes notes;
    @Inject InboxTasks tasks;
    @Inject jakarta.enterprise.event.Event<InboxPush.ThreadAssigned> assigned;
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "enrosed.inbox.ai.api-key") java.util.Optional<String> aiKey;

    /* ------------------------------------------------------------- access */

    String me() {
        ActorRef current = actor.current();
        return current.username();
    }

    static boolean visibleTo(InboxMailboxEntity mailbox, String username) {
        return InboxMailboxEntity.TEAM.equals(mailbox.visibility) || mailbox.ownerUsername.equals(username);
    }

    List<InboxMailboxEntity> visibleMailboxes(String username) {
        return InboxMailboxEntity.list("visibility = ?1 or ownerUsername = ?2 order by id", InboxMailboxEntity.TEAM, username);
    }

    InboxMailboxEntity visibleMailbox(Long id, String username) {
        InboxMailboxEntity mailbox = id == null ? null : InboxMailboxEntity.findById(id);
        if (mailbox == null || !visibleTo(mailbox, username)) throw new NotFoundException("Mailbox", id);
        return mailbox;
    }

    InboxThreadEntity visibleThread(long id, String username) {
        InboxThreadEntity thread = InboxThreadEntity.findById(id);
        if (thread == null) throw new NotFoundException("Gesprek", id);
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(thread.mailboxId);
        if (mailbox == null || !visibleTo(mailbox, username)) throw new NotFoundException("Gesprek", id);
        return thread;
    }

    /* ------------------------------------------------------------ summary */

    @Transactional
    public Summary summary() {
        String me = me();
        List<InboxMailboxEntity> boxes = visibleMailboxes(me);
        List<Staff> staff = names.staffAccounts().stream().map(account -> new Staff(account.username(), account.displayName()))
                .toList();
        LocalDate today = LocalDate.now(ZONE);
        long tasksDue = tasks.dueCount(me);
        String crm = tasks.changeMark() + "|" + InboxDismissalEntity.count();
        boolean ai = aiKey.map(String::strip).filter(key -> !key.isEmpty()).isPresent();
        if (boxes.isEmpty()) return new Summary(0, 0, 0, 0, 0, 0, false, null, token("none|" + today + "|" + crm), staff, tasksDue, ai);
        List<Long> ids = boxes.stream().map(box -> box.id).toList();
        List<Long> mine = boxes.stream().filter(box -> box.ownerUsername.equals(me)).map(box -> box.id).toList();
        long open = count(ids, null, me, mine, openCondition(), today);
        long waiting = count(ids, null, me, mine, waitingCondition(), today);
        long openMine = count(ids, mineCondition(mine), me, mine, openCondition(), today);
        long waitingMine = count(ids, mineCondition(mine), me, mine, waitingCondition(), today);
        long reconnect = boxes.stream().filter(box -> InboxMailboxEntity.NEEDS_RECONNECT.equals(box.status)).count();
        boolean demoOnly = boxes.stream().allMatch(InboxMailboxEntity::isDemo);
        Instant lastSync = boxes.stream().map(box -> box.lastSyncAt).filter(java.util.Objects::nonNull)
                .max(Instant::compareTo).orElse(null);
        Object[] threads = (Object[]) em.createQuery(
                        "select count(t), max(t.updatedAt) from InboxThreadEntity t where t.mailboxId in :ids")
                .setParameter("ids", ids).getSingleResult();
        /* What the screens show of a mailbox, not its updatedAt: every sync round moves that one, and the open mail
           app would read its lists again after each round in which nothing happened. */
        String boxesPart = boxes.stream().map(box -> box.id + ":" + box.status + ":" + box.visibility + ":" + box.backfillDone + ":"
                + java.util.Objects.hash(box.email, box.displayName, box.signatureText, box.lastSyncError)).collect(Collectors.joining(","));
        /* The ERP's moments stand among the mails too: a document sent or a contact form also changes the screens. */
        /* Notes, tasks and waved-away proposals change the CRM screens as mail does. */
        String changeToken = token(threads[0] + "|" + threads[1] + "|" + boxesPart + "|" + today + "|" + moments.changeMark()
                + "|" + crm);
        return new Summary(open, waiting, openMine, waitingMine, boxes.size(), reconnect, demoOnly, lastSync, changeToken,
                staff, tasksDue, ai);
    }

    private long count(List<Long> ids, String extra, String me, List<Long> mine, String stateCondition, LocalDate today) {
        String hql = "select count(t) from InboxThreadEntity t where t.mailboxId in :ids and t.kind = 'CONVERSATION' and "
                + stateCondition + (extra == null ? "" : " and " + extra);
        var query = em.createQuery(hql, Long.class).setParameter("ids", ids).setParameter("today", today);
        if (extra != null) {
            query.setParameter("me", me);
            if (!mine.isEmpty()) query.setParameter("mine", mine);
        }
        return query.getSingleResult();
    }

    private static String openCondition() {
        return "(t.state = 'OPEN' or (t.state = 'WAITING' and t.followUpOn <= :today))";
    }

    private static String waitingCondition() {
        return "(t.state = 'WAITING' and (t.followUpOn is null or t.followUpOn > :today))";
    }

    private static String mineCondition(List<Long> mine) {
        return mine.isEmpty() ? "t.assignee = :me" : "(t.assignee = :me or (t.assignee is null and t.mailboxId in :mine))";
    }

    private static String token(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 12);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            return Integer.toHexString(value.hashCode());
        }
    }

    /* -------------------------------------------------------------- lists */

    @Transactional
    public ThreadPage threads(String state, String owner, String filter, String partyType, Long partyId, Long mailboxId,
                              String q, String cursor, Integer limit, boolean starredOnly) {
        String me = me();
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) throw new BadRequestException("Het aantal per pagina moet tussen 1 en 100 liggen.");
        List<InboxMailboxEntity> boxes = visibleMailboxes(me);
        if (mailboxId != null) boxes = boxes.stream().filter(box -> box.id.equals(mailboxId)).toList();
        if (boxes.isEmpty()) return new ThreadPage(List.of(), null);
        Map<Long, String> addresses = boxes.stream().collect(Collectors.toMap(box -> box.id, box -> box.email));
        List<Long> mine = boxes.stream().filter(box -> box.ownerUsername.equals(me)).map(box -> box.id).toList();

        StringBuilder hql = new StringBuilder("from InboxThreadEntity t where t.mailboxId in :ids");
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("ids", List.copyOf(addresses.keySet()));
        LocalDate today = LocalDate.now(ZONE);
        switch (code(state, "ALL")) {
            case "OPEN" -> { hql.append(" and ").append(openCondition()); parameters.put("today", today); }
            case "WAITING" -> { hql.append(" and ").append(waitingCondition()); parameters.put("today", today); }
            case "DONE" -> hql.append(" and t.state = 'DONE'");
            case "ALL" -> { }
            default -> throw new BadRequestException("Onbekende status.");
        }
        switch (code(owner, "ALL")) {
            case "ME" -> {
                hql.append(" and ").append(mineCondition(mine));
                parameters.put("me", me);
                if (!mine.isEmpty()) parameters.put("mine", mine);
            }
            case "ALL" -> { }
            default -> throw new BadRequestException("Onbekende eigenaar-filter.");
        }
        switch (code(filter, "ALL")) {
            case "ALL" -> hql.append(" and t.kind = 'CONVERSATION'");
            case "CUSTOMER", "SUPPLIER", "PROSPECT" -> {
                hql.append(" and t.partyType = :filterType");
                parameters.put("filterType", code(filter, "ALL"));
            }
            case "UNLINKED" -> hql.append(" and t.kind = 'CONVERSATION' and t.partyId is null");
            case "AUTOMATED" -> hql.append(" and t.kind in ('NOTIFICATION', 'INTERNAL')");
            default -> throw new BadRequestException("Onbekende filter.");
        }
        if (starredOnly) hql.append(" and t.starred = true");
        if (partyType != null && !partyType.isBlank()) {
            String type = partyType(partyType);
            if (partyId == null) throw new BadRequestException("Geef ook de relatie op.");
            hql.append(" and t.partyType = :partyType and t.partyId = :partyId");
            parameters.put("partyType", type);
            parameters.put("partyId", partyId);
        }
        if (q != null && !q.isBlank()) {
            String term = q.strip().toLowerCase(Locale.ROOT);
            if (term.length() > 200) term = term.substring(0, 200);
            String like = "%" + likeEscape(term) + "%";
            parameters.put("q", like);
            /* lower() only folds ASCII on a database with the C locale (Greek, É): the text as typed matches too. */
            String typed = q.strip().length() > 200 ? q.strip().substring(0, 200) : q.strip();
            parameters.put("qTyped", "%" + likeEscape(typed) + "%");
            StringBuilder search = new StringBuilder("lower(t.subject) like :q escape '!' or lower(t.snippet) like :q escape '!'"
                    + " or lower(t.counterpartName) like :q escape '!' or t.counterpartEmail like :q escape '!'"
                    + " or t.participants like :q escape '!' or t.subject like :qTyped escape '!'"
                    + " or t.snippet like :qTyped escape '!' or t.counterpartName like :qTyped escape '!'");
            Map<String, List<Long>> partyIds = new LinkedHashMap<>();
            for (InboxDirectory.PartyKey key : directory.namesContaining(term)) {
                partyIds.computeIfAbsent(key.type(), ignored -> new ArrayList<>()).add(key.id());
            }
            int index = 0;
            for (Map.Entry<String, List<Long>> entry : partyIds.entrySet()) {
                search.append(" or (t.partyType = :qt").append(index).append(" and t.partyId in :qi").append(index).append(')');
                parameters.put("qt" + index, entry.getKey());
                parameters.put("qi" + index, entry.getValue());
                index++;
            }
            hql.append(" and (").append(search).append(')');
        }
        if (cursor != null && !cursor.isBlank()) {
            Cursor position = Cursor.decode(cursor);
            hql.append(" and (t.lastMessageAt < :cursorAt or (t.lastMessageAt = :cursorAt and t.id < :cursorId))");
            parameters.put("cursorAt", position.at());
            parameters.put("cursorId", position.id());
        }
        hql.append(" order by t.lastMessageAt desc, t.id desc");
        TypedQuery<InboxThreadEntity> query = em.createQuery(hql.toString(), InboxThreadEntity.class);
        parameters.forEach(query::setParameter);
        List<InboxThreadEntity> rows = query.setMaxResults(size + 1).getResultList();
        boolean more = rows.size() > size;
        if (more) rows = rows.subList(0, size);
        List<ThreadRow> items = rows.stream().map(row -> row(row, addresses.get(row.mailboxId))).toList();
        String next = more ? new Cursor(rows.get(rows.size() - 1).lastMessageAt, rows.get(rows.size() - 1).id).encode() : null;
        return new ThreadPage(items, next);
    }

    private record Cursor(Instant at, long id) {
        String encode() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString((at + "|" + id).getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String value) {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\\|");
                return new Cursor(Instant.parse(parts[0]), Long.parseLong(parts[1]));
            } catch (RuntimeException invalid) {
                throw new BadRequestException("Ongeldige cursor.");
            }
        }
    }

    private static String likeEscape(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    private static String code(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip().toUpperCase(Locale.ROOT);
    }

    static String partyType(String value) {
        String type = code(value, "");
        if (!Set.of(InboxDirectory.CUSTOMER, InboxDirectory.SUPPLIER, InboxDirectory.PROSPECT, InboxDirectory.CONTACT).contains(type)) {
            throw new BadRequestException("Onbekend soort relatie.");
        }
        return type;
    }

    ThreadRow row(InboxThreadEntity thread, String mailboxAddress) {
        Party party = null;
        if (thread.partyType != null && thread.partyId != null) {
            InboxDirectory.Party found = directory.party(thread.partyType, thread.partyId);
            if (found != null) party = new Party(found.type(), found.id(), found.name());
        }
        String state = thread.state;
        if (InboxThreadEntity.WAITING.equals(state) && thread.followUpOn != null
                && !thread.followUpOn.isAfter(LocalDate.now(ZONE))) {
            state = InboxThreadEntity.OPEN;
        }
        return new ThreadRow(thread.id, thread.mailboxId, mailboxAddress, thread.subject, thread.snippet,
                thread.lastMessageAt, thread.lastDirection, thread.messageCount, thread.unread, thread.starred,
                thread.hasAttachments, state, thread.followUpOn, thread.assignee,
                thread.assignee == null ? null : names.displayNameFor(thread.assignee), thread.kind, party,
                thread.counterpartName, thread.counterpartEmail, thread.topic, thread.urgent, thread.language);
    }

    private ThreadRow row(InboxThreadEntity thread) {
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(thread.mailboxId);
        return row(thread, mailbox == null ? "" : mailbox.email);
    }

    /* ------------------------------------------------------------- detail */

    /** Bodies not stored yet are read from the mailbox now; when that fails the answer comes anyway, without them. */
    public ThreadDetail detail(long id) {
        String me = me();
        record Need(InboxMailboxEntity mailbox, String remoteId, boolean load) {}
        Need need = QuarkusTransaction.requiringNew().call(() -> {
            InboxThreadEntity thread = visibleThread(id, me);
            InboxMailboxEntity mailbox = InboxMailboxEntity.findById(thread.mailboxId);
            boolean missing = InboxMessageEntity.count("threadId = ?1 and bodyFetchedAt is null", id) > 0;
            return new Need(mailbox, thread.remoteId,
                    missing && InboxMailboxEntity.CONNECTED.equals(mailbox.status));
        });
        if (need.load()) {
            try {
                RemoteMail.Thread remote = providers.of(need.mailbox()).loadThread(need.mailbox(), need.remoteId());
                if (remote != null) {
                    QuarkusTransaction.requiringNew().run(() -> store.store(need.mailbox(), remote, ThreadStore.Origin.OPEN));
                }
            } catch (GmailException failure) {
                if (failure.code() == GmailException.Code.NOT_FOUND) {
                    QuarkusTransaction.requiringNew().run(() -> ThreadStore.deleteThread(id));
                    throw new NotFoundException("Gesprek", id);
                }
                providers.failed(need.mailbox().id, failure);
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: berichten van gesprek %d niet geladen (%s)", id, failure.getClass().getSimpleName());
            }
        }
        return QuarkusTransaction.requiringNew().call(() -> buildDetail(id, me));
    }

    ThreadDetail buildDetail(long id, String me) {
        InboxThreadEntity thread = visibleThread(id, me);
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(thread.mailboxId);
        List<InboxMessageEntity> rows = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", id);
        Map<Long, List<Attachment>> files = new HashMap<>();
        if (!rows.isEmpty()) {
            for (InboxAttachmentEntity attachment : InboxAttachmentEntity.<InboxAttachmentEntity>list(
                    "messageId in ?1 order by id", rows.stream().map(row -> row.id).toList())) {
                files.computeIfAbsent(attachment.messageId, ignored -> new ArrayList<>()).add(new Attachment(attachment.id,
                        attachment.fileName, attachment.mimeType, attachment.sizeBytes, attachment.inlinePart));
            }
        }
        Map<Long, String> documentNumbers = documentNumbers(rows);
        List<Message> messages = new ArrayList<>();
        for (InboxMessageEntity row : rows) {
            messages.add(new Message(row.id, row.direction, new Address(row.fromName, row.fromEmail),
                    addresses(MailAddresses.fromJson(json, row.toJson)), addresses(MailAddresses.fromJson(json, row.ccJson)),
                    row.sentAt, row.snippet, row.unread, row.bodyHtml, row.bodyText, row.quotedText, row.hasQuote,
                    row.bodyFetchedAt != null, files.getOrDefault(row.id, List.of()),
                    row.sentBy == null ? null : names.displayNameFor(row.sentBy), row.erpDocumentId,
                    row.erpDocumentId == null ? null : documentNumbers.get(row.erpDocumentId)));
        }
        ThreadStore.Own own = store.own();
        List<Address> participants = addresses(store.participantsOf(rows, own));
        List<Address> replyTo = new ArrayList<>();
        List<Address> replyCc = new ArrayList<>();
        if (!rows.isEmpty()) {
            InboxMessageEntity newest = rows.get(rows.size() - 1);
            List<RemoteMail.Address> to = MailAddresses.fromJson(json, newest.toJson);
            List<RemoteMail.Address> cc = MailAddresses.fromJson(json, newest.ccJson);
            List<RemoteMail.Address> primary;
            List<RemoteMail.Address> rest = new ArrayList<>();
            if (InboxMessageEntity.IN.equals(newest.direction)) {
                List<RemoteMail.Address> declared = MailAddresses.fromJson(json, newest.replyToJson);
                primary = declared.isEmpty() ? List.of(new RemoteMail.Address(newest.fromName, newest.fromEmail)) : declared;
                rest.addAll(to);
                rest.addAll(cc);
            } else {
                primary = to;
                rest.addAll(cc);
            }
            /* Never one of our own addresses, never the same address twice (any case). */
            Set<String> seen = new HashSet<>();
            for (RemoteMail.Address address : primary) {
                String email = address.email() == null ? "" : address.email().toLowerCase(Locale.ROOT);
                if (email.isEmpty() || own.contains(email) || !seen.add(email)) continue;
                replyTo.add(new Address(address.name(), email));
            }
            if (replyTo.isEmpty() && thread.counterpartEmail != null && !thread.counterpartEmail.isBlank()
                    && !own.contains(thread.counterpartEmail) && seen.add(thread.counterpartEmail.toLowerCase(Locale.ROOT))) {
                /* An own-address Reply-To or a mail we sent to ourselves: answer the person on the other side. */
                replyTo.add(new Address(thread.counterpartName.equals(thread.counterpartEmail) ? null : thread.counterpartName,
                        thread.counterpartEmail.toLowerCase(Locale.ROOT)));
            }
            for (RemoteMail.Address address : rest) {
                String email = address.email() == null ? "" : address.email().toLowerCase(Locale.ROOT);
                if (email.isEmpty() || own.contains(email) || !seen.add(email)) continue;
                replyCc.add(new Address(address.name(), email));
            }
        }
        boolean canSend = mailbox != null && InboxMailboxEntity.CONNECTED.equals(mailbox.status);
        return ThreadDetail.of(row(thread, mailbox == null ? "" : mailbox.email), messages, participants, replyTo, replyCc,
                canSend, thread.linkSource, moments.forThread(thread, rows), insight(thread, rows, own),
                notes.ofThread(thread.id, me), tasks.ofThread(thread.id, me), partyContact(thread));
    }

    private String partyContact(InboxThreadEntity thread) {
        if (thread.partyType == null || thread.partyId == null) return null;
        InboxDirectory.Party party = directory.party(thread.partyType, thread.partyId);
        return party == null || party.contact() == null || party.contact().isBlank() ? null : party.contact().strip();
    }

    /**
     * The smart reading of a conversation, made when it is opened: what the newest sender's signature gives away
     * (telephone, website, VAT number, a name) and, for a sender nobody linked, the parties it resembles.
     */
    private Insight insight(InboxThreadEntity thread, List<InboxMessageEntity> rows, ThreadStore.Own own) {
        if (!InboxThreadEntity.CONVERSATION.equals(thread.kind)) return null;
        InboxMessageEntity source = null;
        for (InboxMessageEntity row : rows) if (InboxMessageEntity.IN.equals(row.direction) && !row.automated) source = row;
        if (source == null) return null;
        InboxInsights.Found raw = InboxInsights.found(source.bodyText, source.fromName, source.fromEmail, own.domains());
        Found found = raw.isEmpty() ? null : new Found(raw.phones(), raw.websites(), raw.vatNumber(), raw.person(), raw.company());
        List<Suggestion> suggestions = List.of();
        if (thread.partyId == null) {
            suggestions = directory.similar(source.fromName, source.fromEmail, source.bodyText, 3).stream()
                    .map(hit -> new Suggestion(hit.party().type(), hit.party().id(), hit.party().name(), hit.party().meta(), hit.reason()))
                    .toList();
        }
        return found == null && suggestions.isEmpty() ? null : new Insight(found, suggestions);
    }

    private static List<Address> addresses(List<RemoteMail.Address> list) {
        return list.stream().map(address -> new Address(address.name(), address.email())).toList();
    }

    /** The numbers of the sales documents the ERP sent with these mails (a deleted document has none). */
    @SuppressWarnings("unchecked")
    private Map<Long, String> documentNumbers(List<InboxMessageEntity> rows) {
        List<Long> ids = rows.stream().map(row -> row.erpDocumentId).filter(java.util.Objects::nonNull).distinct().toList();
        Map<Long, String> numbers = new HashMap<>();
        if (ids.isEmpty()) return numbers;
        for (Object[] row : (List<Object[]>) em.createNativeQuery(
                "select id, number from sales_order where id in (:ids) and deleted_at is null")
                .setParameter("ids", ids).getResultList()) {
            numbers.put(((Number) row[0]).longValue(), (String) row[1]);
        }
        return numbers;
    }

    /* ---------------------------------------------------- flags and state */

    public ThreadRow setRead(long id, Boolean read) {
        if (read == null) throw new BadRequestException("Geef aan of het gesprek gelezen is.");
        String me = me();
        record Change(InboxMailboxEntity mailbox, String remoteId, ThreadRow row) {}
        Change change = QuarkusTransaction.requiringNew().call(() -> {
            InboxThreadEntity thread = visibleThread(id, me);
            List<InboxMessageEntity> rows = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", id);
            if (read) {
                for (InboxMessageEntity row : rows) {
                    row.unread = false;
                    row.labels = ThreadStore.withLabel(row.labels, "UNREAD", false);
                }
            } else if (!rows.isEmpty()) {
                InboxMessageEntity newest = rows.get(rows.size() - 1);
                newest.unread = true;
                newest.labels = ThreadStore.withLabel(newest.labels, "UNREAD", true);
            }
            if (thread.unread == read) {
                thread.unread = !read;
                thread.updatedAt = Instant.now();
            }
            return new Change(InboxMailboxEntity.findById(thread.mailboxId), thread.remoteId, row(thread));
        });
        labelsBestEffort(change.mailbox(), change.remoteId(), "UNREAD", !read);
        return change.row();
    }

    public ThreadRow setStarred(long id, Boolean starred) {
        if (starred == null) throw new BadRequestException("Geef aan of het gesprek een ster krijgt.");
        String me = me();
        record Change(InboxMailboxEntity mailbox, String remoteId, ThreadRow row) {}
        Change change = QuarkusTransaction.requiringNew().call(() -> {
            InboxThreadEntity thread = visibleThread(id, me);
            List<InboxMessageEntity> rows = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", id);
            for (InboxMessageEntity row : rows) row.labels = ThreadStore.withLabel(row.labels, "STARRED", false);
            if (starred && !rows.isEmpty()) {
                InboxMessageEntity newest = rows.get(rows.size() - 1);
                newest.labels = ThreadStore.withLabel(newest.labels, "STARRED", true);
            }
            if (thread.starred != starred) {
                thread.starred = starred;
                thread.updatedAt = Instant.now();
            }
            return new Change(InboxMailboxEntity.findById(thread.mailboxId), thread.remoteId, row(thread));
        });
        labelsBestEffort(change.mailbox(), change.remoteId(), "STARRED", starred);
        return change.row();
    }

    /** The mailbox follows when it can; a failure there does not undo the change here. */
    private void labelsBestEffort(InboxMailboxEntity mailbox, String remoteId, String label, boolean on) {
        if (mailbox == null || !InboxMailboxEntity.CONNECTED.equals(mailbox.status)) return;
        try {
            providers.of(mailbox).modifyLabels(mailbox, remoteId, on ? List.of(label) : List.of(), on ? List.of() : List.of(label));
        } catch (GmailException failure) {
            if (failure.needsReconnect()) providers.failed(mailbox.id, failure);
            LOG.warnf("Inbox: label in mailbox %d niet aangepast (%s)", mailbox.id, failure.code());
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: label in mailbox %d niet aangepast (%s)", mailbox.id, failure.getClass().getSimpleName());
        }
    }

    @Transactional
    public ThreadRow setState(long id, StateInput input) {
        if (input == null || input.state() == null) throw new BadRequestException("Kies een status.");
        String state = state(input.state());
        String me = me();
        InboxThreadEntity thread = visibleThread(id, me);
        applyState(thread, state, input.followUpOn(), me);
        return row(thread);
    }

    private static String state(String value) {
        String state = code(value, "");
        if (!Set.of(InboxThreadEntity.OPEN, InboxThreadEntity.WAITING, InboxThreadEntity.DONE).contains(state)) {
            throw new BadRequestException("Onbekende status.");
        }
        return state;
    }

    private static void applyState(InboxThreadEntity thread, String state, LocalDate followUpOn, String me) {
        thread.state = state;
        thread.followUpOn = InboxThreadEntity.WAITING.equals(state) ? followUpOn : null;
        thread.stateChangedAt = Instant.now();
        thread.stateChangedBy = me;
        thread.updatedAt = Instant.now();
    }

    @Transactional
    public ThreadRow assign(long id, AssigneeInput input) {
        String username = input == null || input.username() == null || input.username().isBlank()
                ? null : ActorRef.canonicalUsername(input.username());
        if (username != null && names.staffAccounts().stream().noneMatch(account -> account.username().equals(username))) {
            throw new BadRequestException("Onbekende medewerker.");
        }
        String me = me();
        InboxThreadEntity thread = visibleThread(id, me);
        if (!java.util.Objects.equals(thread.assignee, username)) {
            thread.assignee = username;
            thread.updatedAt = Instant.now();
            /* Given to a colleague: their phone hears it once this is stored. */
            if (username != null && !username.equals(me)) assigned.fire(new InboxPush.ThreadAssigned(thread.id, username, me));
        }
        return row(thread);
    }

    /* -------------------------------------------------------------- party */

    @Transactional
    public ThreadDetail link(long id, PartyInput input) {
        if (input == null || input.type() == null || input.id() == null) throw new BadRequestException("Kies een relatie.");
        String type = partyType(input.type());
        String remember = code(input.remember(), "NONE");
        if (!Set.of("ADDRESS", "DOMAIN", "NONE").contains(remember)) throw new BadRequestException("Onbekende keuze om te onthouden.");
        String me = me();
        InboxThreadEntity thread = visibleThread(id, me);
        InboxDirectory.Party party = existingParty(type, input.id());
        thread.partyType = party.type();
        thread.partyId = party.id();
        thread.linkSource = InboxThreadEntity.LINK_MANUAL;
        if (InboxThreadEntity.NOTIFICATION.equals(thread.kind)) thread.kind = InboxThreadEntity.CONVERSATION;
        thread.updatedAt = Instant.now();
        if (!"NONE".equals(remember)) {
            String address = thread.counterpartEmail;
            if (address == null || address.isBlank()) {
                String[] participants = thread.participants.strip().split(" ");
                address = participants.length == 0 ? "" : participants[0];
            }
            if (!address.isBlank()) {
                String domain = InboxDirectory.domainOf(address);
                String key = "DOMAIN".equals(remember) && domain != null && !InboxDirectory.isPublicDomain(domain)
                        ? "@" + domain : address;
                rememberContact(key, party, me, thread.mailboxId);
                relink(key);
            }
        }
        return buildDetail(id, me);
    }

    private InboxDirectory.Party existingParty(String type, long partyId) {
        InboxDirectory.Party party = directory.party(type, partyId);
        if (party == null) {
            /* Made a moment ago and not in the cached directory yet. */
            directory.invalidate();
            party = directory.party(type, partyId);
        }
        if (party == null) throw new NotFoundException("Deze relatie bestaat niet (meer).");
        return party;
    }

    private void rememberContact(String key, InboxDirectory.Party party, String me, Long sourceMailboxId) {
        InboxContactEntity contact = InboxContactEntity.find("email", key).firstResult();
        if (contact == null) {
            contact = new InboxContactEntity();
            contact.email = key;
            contact.createdBy = me;
            contact.createdAt = Instant.now();
        }
        contact.partyType = party.type();
        contact.partyId = party.id();
        contact.sourceMailboxId = sourceMailboxId;
        contact.name = ThreadStore.cut(party.name(), 200);
        contact.persist();
        InboxContactEntity.flush();
        directory.invalidate();
    }

    /** Every conversation not linked by hand that involves the remembered address or domain gets looked up again. */
    private void relink(String key) {
        String escaped = key.startsWith("@") ? "%" + likeEscape(key) + " %" : "% " + likeEscape(key) + " %";
        List<InboxThreadEntity> threads = InboxThreadEntity.list(
                "participants like ?1 escape '!' and (linkSource is null or linkSource not in (?2, ?3))", escaped,
                InboxThreadEntity.LINK_MANUAL, InboxThreadEntity.LINK_AI);
        Instant now = Instant.now();
        for (InboxThreadEntity other : threads) {
            String before = other.partyType + ":" + other.partyId + ":" + other.linkSource;
            store.applyParty(other);
            if (other.partyId != null && InboxThreadEntity.NOTIFICATION.equals(other.kind)) {
                other.kind = InboxThreadEntity.CONVERSATION;
            }
            if (!before.equals(other.partyType + ":" + other.partyId + ":" + other.linkSource)) other.updatedAt = now;
        }
    }

    @Transactional
    public ThreadDetail unlink(long id) {
        String me = me();
        InboxThreadEntity thread = visibleThread(id, me);
        thread.partyType = null;
        thread.partyId = null;
        thread.linkSource = InboxThreadEntity.LINK_MANUAL;
        thread.updatedAt = Instant.now();
        return buildDetail(id, me);
    }

    public List<PartyMatch> parties(String q) {
        if (q == null || q.strip().length() < 2) return List.of();
        return directory.search(q, 12).stream()
                .map(party -> new PartyMatch(party.type(), party.id(), party.name(), party.email(), party.meta())).toList();
    }

    /* ---------------------------------------------------------- sending */

    public ThreadDetail reply(long id, ReplyInput input, List<Upload> uploads) {
        if (input == null) throw new BadRequestException("Er ontbreekt een bericht.");
        String me = me();
        ActorRef who = actor.current();
        List<RemoteMail.Address> to = recipients(input.to(), true);
        List<RemoteMail.Address> cc = recipients(input.cc(), false);
        List<RemoteMail.File> files = files(uploads);
        String body = body(input.body(), files);
        String requested = input.state() == null ? InboxThreadEntity.WAITING : state(input.state());
        record Prepared(InboxMailboxEntity mailbox, RemoteMail.Outgoing mail, String subject) {}
        Prepared prepared = QuarkusTransaction.requiringNew().call(() -> {
            InboxThreadEntity thread = visibleThread(id, me);
            InboxMailboxEntity mailbox = sendableMailbox(thread.mailboxId, me);
            InboxMessageEntity newest = InboxMessageEntity.<InboxMessageEntity>find(
                    "threadId = ?1 order by sentAt desc, id desc", id).firstResult();
            String subject = ThreadStore.replySubject(thread.subject);
            String signature = mailbox.signatureText;
            String text = textBody(body, signature) + (newest == null ? "" : "\n\n" + quoteText(newest));
            String html = htmlBody(body, signature) + (newest == null ? "" : quoteHtml(newest));
            String references = newest == null ? null : (nullToEmpty(newest.referencesHeader) + " "
                    + nullToEmpty(newest.rfcMessageId)).strip();
            RemoteMail.Outgoing mail = new RemoteMail.Outgoing(fromName(mailbox, who), mailbox.email, to, cc, subject,
                    text, html, files, newest == null ? null : newest.rfcMessageId,
                    references == null || references.isBlank() ? null : references, thread.remoteId);
            return new Prepared(mailbox, mail, subject);
        });
        RemoteMail.Sent sent = send(prepared.mailbox(), prepared.mail());
        long threadId = afterSendSafely(() -> retryOnUniqueViolation(() ->
                afterSend(prepared.mailbox(), sent, id, requested, input.followUpOn(), null, me, prepared.subject())));
        return QuarkusTransaction.requiringNew().call(() -> buildDetail(threadId, me));
    }

    public ThreadDetail compose(ComposeInput input, List<Upload> uploads) {
        if (input == null) throw new BadRequestException("Er ontbreekt een bericht.");
        if (input.mailboxId() == null) throw new BusinessRuleException("Kies de mailbox om uit te versturen.");
        String me = me();
        ActorRef who = actor.current();
        List<RemoteMail.Address> to = recipients(input.to(), true);
        List<RemoteMail.Address> cc = recipients(input.cc(), false);
        List<RemoteMail.File> files = files(uploads);
        String body = body(input.body(), files);
        String subject = input.subject() == null ? "" : input.subject().replaceAll("[\\r\\n]+", " ").strip();
        if (subject.isEmpty()) throw new BusinessRuleException("Vul een onderwerp in.");
        if (subject.length() > 400) throw new BusinessRuleException("Het onderwerp is te lang.");
        InboxDirectory.Party party = null;
        if (input.party() != null && input.party().type() != null && input.party().id() != null) {
            party = existingParty(partyType(input.party().type()), input.party().id());
        }
        InboxDirectory.Party linked = party;
        InboxMailboxEntity mailbox = QuarkusTransaction.requiringNew().call(() -> sendableMailbox(input.mailboxId(), me));
        RemoteMail.Outgoing mail = new RemoteMail.Outgoing(fromName(mailbox, who), mailbox.email, to, cc, subject,
                textBody(body, mailbox.signatureText), htmlBody(body, mailbox.signatureText), files, null, null, null);
        RemoteMail.Sent sent = send(mailbox, mail);
        long threadId = afterSendSafely(() -> retryOnUniqueViolation(() ->
                afterSend(mailbox, sent, null, InboxThreadEntity.WAITING, null, linked, me,
                        subject.isEmpty() ? ThreadStore.NO_SUBJECT : subject)));
        return QuarkusTransaction.requiringNew().call(() -> buildDetail(threadId, me));
    }

    /* ---------------------------------------------- the ERP's customer mail */

    /**
     * An ERP customer mail (a quote, an invoice, a cancellation, a website order mail; MailboxRoute) sent through the
     * mailbox chosen for it and kept as a conversation with the document's customer, so the customer's answer lands in
     * it. False when no mailbox is chosen, or it cannot take the mail now (not connected; test mode and not the example
     * mailbox): the ERP then sends it the way it always did. A send that was tried and failed throws, in the ERP's
     * words: the document is then not marked as sent, and nothing is sent twice. Once the mail left, keeping it never
     * fails the ERP: the next sync brings it.
     */
    public boolean sendForErp(be.enrosed.shared.mail.MailboxRoute.Outgoing erp, boolean testMode) {
        if (erp == null) return false;
        String subject = erp.subject() == null || erp.subject().isBlank() ? ThreadStore.NO_SUBJECT
                : erp.subject().replaceAll("[\\r\\n]+", " ").strip();
        /* The conversation an earlier mail of the same document started, continued when the subject is the same. */
        record Earlier(long threadId, String threadRemoteId, String inReplyTo, String references) {}
        record Chosen(InboxMailboxEntity mailbox, Long documentId, Long customerId, Earlier earlier) {}
        Chosen chosen = QuarkusTransaction.requiringNew().call(() -> {
            InboxMailboxEntity mailbox = InboxMailboxEntity.find("erpSender = true").firstResult();
            if (mailbox == null) return null;
            Long documentId = erp.documentId();
            Long customerId = erp.customerId();
            if (documentId == null) {
                /* A website order mail knows only its number (and the document is stored by then). */
                Object[] document = documentByNumber(erp.documentNumber());
                if (document != null) {
                    documentId = ((Number) document[0]).longValue();
                    if (document[1] != null) customerId = ((Number) document[1]).longValue();
                }
            }
            Earlier earlier = null;
            if (documentId != null) {
                InboxMessageEntity before = InboxMessageEntity.<InboxMessageEntity>find(
                        "mailboxId = ?1 and erpDocumentId = ?2 order by sentAt desc, id desc", mailbox.id, documentId).firstResult();
                InboxThreadEntity thread = before == null ? null : InboxThreadEntity.findById(before.threadId);
                if (thread != null && ThreadStore.replySubject(thread.subject).equalsIgnoreCase(ThreadStore.replySubject(subject))) {
                    InboxMessageEntity newest = InboxMessageEntity.<InboxMessageEntity>find(
                            "threadId = ?1 order by sentAt desc, id desc", thread.id).firstResult();
                    String references = newest == null ? null
                            : (nullToEmpty(newest.referencesHeader) + " " + nullToEmpty(newest.rfcMessageId)).strip();
                    earlier = new Earlier(thread.id, thread.remoteId, newest == null ? null : newest.rfcMessageId,
                            references == null || references.isBlank() ? null : references);
                }
            }
            return new Chosen(mailbox, documentId, customerId, earlier);
        });
        if (chosen == null) return false;
        InboxMailboxEntity mailbox = chosen.mailbox();
        if (!InboxMailboxEntity.CONNECTED.equals(mailbox.status)) {
            LOG.warnf("Inbox: klantmail voor %s niet via mailbox %d (niet gekoppeld); het ERP verstuurt ze zelf",
                    erp.documentNumber(), mailbox.id);
            return false;
        }
        if (testMode && !mailbox.isDemo()) {
            LOG.warnf("Inbox: testmodus - klantmail voor %s niet via mailbox %d; hier neemt alleen de voorbeeldmailbox ze",
                    erp.documentNumber(), mailbox.id);
            return false;
        }
        List<RemoteMail.Address> to = erpAddresses(erp.to(), Set.of());
        if (to.isEmpty()) return false;
        Set<String> taken = new HashSet<>();
        to.forEach(address -> taken.add(address.email()));
        List<RemoteMail.Address> cc = erpAddresses(erp.cc(), taken);
        cc.forEach(address -> taken.add(address.email()));
        List<RemoteMail.Address> bcc = erpAddresses(erp.bcc(), taken);
        List<RemoteMail.File> files = erp.attachments() == null ? List.of() : erp.attachments().stream()
                .map(file -> new RemoteMail.File(file.fileName(), file.contentType(), file.content())).toList();
        String fromName = mailbox.displayName != null && !mailbox.displayName.isBlank() ? mailbox.displayName.strip() : "Enrosed";
        String html = erp.html() == null ? "" : erp.html();
        Earlier earlier = chosen.earlier();
        RemoteMail.Outgoing mail = new RemoteMail.Outgoing(fromName, mailbox.email, to, cc, bcc, subject,
                MailHtml.plainTextOf(html), html, files, earlier == null ? null : earlier.inReplyTo(),
                earlier == null ? null : earlier.references(), earlier == null ? null : earlier.threadRemoteId());
        RemoteMail.Sent sent;
        try {
            /* No database transaction of the ERP stays open while Google answers. */
            sent = QuarkusTransaction.suspendingExisting().call(() -> providers.of(mailbox).send(mailbox, mail));
        } catch (GmailException failure) {
            providers.failed(mailbox.id, failure);
            if (failure.maybeDelivered()) {
                throw new BusinessRuleException("De mail via " + mailbox.email + " is mogelijk toch vertrokken. Kijk in Mail bij "
                        + "deze klant voor je opnieuw verstuurt; het document is niet als verzonden gemarkeerd.");
            }
            if (failure.needsReconnect()) {
                throw new BusinessRuleException("De koppeling van " + mailbox.email + " met Google is verlopen; de mail is niet "
                        + "vertrokken. Koppel de mailbox opnieuw in Mail › Mailboxen, of zet daar het versturen van offertes en "
                        + "facturen uit.");
            }
            throw new BusinessRuleException("Versturen via " + mailbox.email + " is mislukt; de mail is niet vertrokken. "
                    + "Probeer het zo opnieuw.");
        }
        String me = erpActor();
        try {
            InboxDirectory.Party party = null;
            if (chosen.customerId() != null) {
                party = directory.party(InboxDirectory.CUSTOMER, chosen.customerId());
                if (party == null) {
                    directory.invalidate();
                    party = directory.party(InboxDirectory.CUSTOMER, chosen.customerId());
                }
            }
            InboxDirectory.Party customer = party;
            Long knownThread = earlier == null ? null : earlier.threadId();
            retryOnUniqueViolation(() -> afterSend(mailbox, sent, knownThread,
                    erp.awaitAnswer() ? InboxThreadEntity.WAITING : InboxThreadEntity.DONE, null, customer, me, subject));
            if (chosen.documentId() != null) {
                QuarkusTransaction.requiringNew().run(() -> InboxMessageEntity.update(
                        "erpDocumentId = ?1 where mailboxId = ?2 and remoteId = ?3", chosen.documentId(), mailbox.id,
                        sent.messageRemoteId()));
            }
        } catch (RuntimeException storeFailed) {
            LOG.warnf("Inbox: klantmail voor %s vertrok via mailbox %d maar staat nog niet in de mail-app (%s)",
                    erp.documentNumber(), mailbox.id, storeFailed.getClass().getSimpleName());
        }
        return true;
    }

    /** The document's id and customer by its number, or null. */
    @SuppressWarnings("unchecked")
    private Object[] documentByNumber(String number) {
        if (number == null || number.isBlank()) return null;
        List<Object[]> rows = em.createNativeQuery(
                "select id, customerid from sales_order where number = :number and deleted_at is null")
                .setParameter("number", number.strip()).setMaxResults(1).getResultList();
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** The addresses in an ERP address field ("a@x.be; b@y.nl"), valid ones only, none of those already taken. */
    private static List<RemoteMail.Address> erpAddresses(String field, Set<String> taken) {
        List<RemoteMail.Address> result = new ArrayList<>();
        if (field == null || field.isBlank()) return result;
        Set<String> seen = new HashSet<>(taken);
        for (String piece : field.split("[;,\\s]+")) {
            String email = MailAddresses.validRecipient(piece);
            if (email != null && seen.add(email)) result.add(new RemoteMail.Address(null, email));
        }
        return result;
    }

    /** Who sent it from the ERP; null for the system (a website order mail sent after the customer ordered). */
    private String erpActor() {
        try {
            ActorRef current = actor.current();
            if (current == null || current.username() == null || ActorRef.SYSTEM.username().equals(current.username())) return null;
            return current.username();
        } catch (RuntimeException outsideARequest) {
            return null;
        }
    }

    /** Sending is refused in Dutch (409) when the mailbox is unknown, not visible or not connected. */
    private InboxMailboxEntity sendableMailbox(Long mailboxId, String me) {
        InboxMailboxEntity mailbox = mailboxId == null ? null : InboxMailboxEntity.findById(mailboxId);
        if (mailbox == null || !visibleTo(mailbox, me)) {
            throw new BusinessRuleException("Deze mailbox bestaat niet (meer) of je mag er niet uit versturen.");
        }
        if (!InboxMailboxEntity.CONNECTED.equals(mailbox.status)) {
            throw new BusinessRuleException("Deze mailbox moet opnieuw gekoppeld worden voor er mail kan vertrekken.");
        }
        return mailbox;
    }

    private RemoteMail.Sent send(InboxMailboxEntity mailbox, RemoteMail.Outgoing mail) {
        try {
            return providers.of(mailbox).send(mailbox, mail);
        } catch (GmailException failure) {
            providers.failed(mailbox.id, failure);
            if (failure.maybeDelivered()) {
                /* A timeout, a broken connection after the request went out, or a 5xx: Google may have sent it. */
                throw new BusinessRuleException("De mail is mogelijk toch vertrokken. Kijk in Verzonden voor je opnieuw verstuurt.");
            }
            if (failure.needsReconnect()) {
                throw new BusinessRuleException("De koppeling met Google is verlopen; de mail is niet vertrokken. "
                        + "Koppel de mailbox opnieuw en verstuur dan.");
            }
            throw new BusinessRuleException("Versturen is mislukt; de mail is niet vertrokken. Probeer het zo opnieuw.");
        }
    }

    /** After a send that worked, storing must not turn the answer into an error: the mail left either way. */
    private long afterSendSafely(java.util.function.Supplier<Long> work) {
        try {
            return work.get();
        } catch (BusinessRuleException | NotFoundException expected) {
            throw expected;
        } catch (RuntimeException storeFailed) {
            LOG.warnf("Inbox: verstuurde mail niet meteen opgeslagen (%s)", storeFailed.getClass().getSimpleName());
            throw new BusinessRuleException("De mail is verstuurd; het gesprek verschijnt bij de volgende synchronisatie.");
        }
    }

    /** The sync may store the same new message in the same moment; a second try in a new transaction reads it. */
    private static long retryOnUniqueViolation(java.util.function.Supplier<Long> work) {
        try {
            return QuarkusTransaction.requiringNew().call(work::get);
        } catch (RuntimeException first) {
            if (!ThreadStore.uniqueViolation(first)) throw first;
            return QuarkusTransaction.requiringNew().call(work::get);
        }
    }

    private long afterSend(InboxMailboxEntity mailbox, RemoteMail.Sent sent, Long knownThreadId, String state,
                           LocalDate followUpOn, InboxDirectory.Party party, String me, String subject) {
        Long threadId = knownThreadId;
        if (sent.thread() != null) {
            ThreadStore.Stored stored = store.store(mailbox, sent.thread(), ThreadStore.Origin.SEND);
            if (!stored.removed() && stored.threadId() != null) threadId = stored.threadId();
        }
        if (threadId == null) {
            throw new BusinessRuleException("De mail is verstuurd; het gesprek verschijnt bij de volgende synchronisatie.");
        }
        InboxThreadEntity thread = InboxThreadEntity.findById(threadId);
        if (thread == null) throw new NotFoundException("Gesprek", threadId);
        InboxMessageEntity message = InboxMessageEntity.find("mailboxId = ?1 and remoteId = ?2", mailbox.id,
                sent.messageRemoteId()).firstResult();
        if (message != null) message.sentBy = me;
        applyState(thread, state, followUpOn, me);
        if (thread.assignee == null) thread.assignee = me;
        for (InboxMessageEntity row : InboxMessageEntity.<InboxMessageEntity>list("threadId = ?1 and unread = true", threadId)) {
            row.unread = false;
            row.labels = ThreadStore.withLabel(row.labels, "UNREAD", false);
        }
        thread.unread = false;
        if (party != null) {
            thread.partyType = party.type();
            thread.partyId = party.id();
            thread.linkSource = InboxThreadEntity.LINK_MANUAL;
            thread.kind = InboxThreadEntity.CONVERSATION;
        }
        if (activity != null && activity.isResolvable()) {
            /* A private mailbox shows nothing of its mail in the company-wide Logboek, not even the subject. */
            String label = InboxMailboxEntity.OWNER.equals(mailbox.visibility) ? "Privé-mailbox" : ThreadStore.cut(subject, 255);
            activity.get().record("MAIL_SENT", ENTITY, String.valueOf(threadId), label, "Mail verstuurd");
        }
        return threadId;
    }

    private List<RemoteMail.Address> recipients(List<String> typed, boolean required) {
        List<RemoteMail.Address> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (typed != null) {
            for (String value : typed) {
                if (value == null || value.isBlank()) continue;
                String email = MailAddresses.validRecipient(value);
                if (email == null) throw new BusinessRuleException("Een van de adressen is ongeldig. Kijk de adressen na.");
                if (seen.add(email)) result.add(new RemoteMail.Address(null, email));
            }
        }
        if (required && result.isEmpty()) throw new BusinessRuleException("Vul minstens één geldig adres in bij Aan.");
        if (result.size() > MAX_RECIPIENTS) throw new BusinessRuleException("Te veel adressen voor één mail (hoogstens 50).");
        return result;
    }

    private static List<RemoteMail.File> files(List<Upload> uploads) {
        List<RemoteMail.File> files = new ArrayList<>();
        long total = 0;
        if (uploads != null) {
            for (Upload upload : uploads) {
                if (upload == null || upload.bytes() == null) continue;
                total += upload.bytes().length;
                if (total > MAX_ATTACHMENT_BYTES) {
                    throw new BusinessRuleException("Bijlagen mogen samen hoogstens 25 MB zijn.");
                }
                files.add(new RemoteMail.File(fileName(upload.fileName()), mimeType(upload.mimeType()), upload.bytes()));
            }
        }
        return files;
    }

    private static String body(String body, List<RemoteMail.File> files) {
        String text = body == null ? "" : body.replace("\r\n", "\n").strip();
        if (text.length() > MAX_BODY_CHARS) throw new BusinessRuleException("Het bericht is te lang.");
        if (text.isEmpty() && files.isEmpty()) throw new BusinessRuleException("Schrijf een bericht of voeg een bijlage toe.");
        return text;
    }

    static String fileName(String name) {
        String base = name == null ? "" : name.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}\"]", "").strip();
        if (base.isEmpty()) base = "bijlage";
        return base.length() > 200 ? base.substring(base.length() - 200) : base;
    }

    private static final Set<String> SERVED_TYPES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp", "application/pdf");

    /** A mail's own word for its type is only kept for pictures and PDF; svg, html and the rest download as bytes. */
    static String downloadType(String stored) {
        String type = mimeType(stored);
        return SERVED_TYPES.contains(type) ? type : "application/octet-stream";
    }

    static String mimeType(String type) {
        String value = type == null ? "" : type.strip().toLowerCase(Locale.ROOT);
        int semicolon = value.indexOf(';');
        if (semicolon >= 0) value = value.substring(0, semicolon).strip();
        return value.matches("^[a-z0-9.+-]+/[a-z0-9.+-]+$") ? value : "application/octet-stream";
    }

    private String fromName(InboxMailboxEntity mailbox, ActorRef who) {
        if (mailbox.displayName != null && !mailbox.displayName.isBlank()) return mailbox.displayName.strip();
        return who.displayName();
    }

    private static String textBody(String body, String signature) {
        StringBuilder text = new StringBuilder(body);
        if (signature != null && !signature.isBlank()) text.append("\n\n").append(signature.strip());
        return text.toString();
    }

    private static String htmlBody(String body, String signature) {
        StringBuilder html = new StringBuilder("<div dir=\"ltr\">").append(MailHtml.paragraphs(body));
        if (signature != null && !signature.isBlank()) {
            html.append("<div class=\"signature\">").append(MailHtml.paragraphs(signature)).append("</div>");
        }
        return html.append("</div>").toString();
    }

    private static String attribution(InboxMessageEntity quoted) {
        String when = DateTimeFormatter.ofPattern("EEE d MMM yyyy 'om' HH:mm", DUTCH)
                .format(quoted.sentAt.atZone(ZONE)).replace(".", "");
        String who = quoted.fromName == null || quoted.fromName.isBlank()
                ? "<" + quoted.fromEmail + ">" : quoted.fromName + " <" + quoted.fromEmail + ">";
        return "Op " + when + " schreef " + who + ":";
    }

    private static String quoteText(InboxMessageEntity quoted) {
        String original = quoted.bodyText == null ? MailHtml.unescape(quoted.snippet) : quoted.bodyText
                + (quoted.quotedText == null ? "" : "\n\n" + quoted.quotedText);
        StringBuilder text = new StringBuilder(attribution(quoted)).append('\n');
        for (String line : (original == null ? "" : original).replace("\r\n", "\n").split("\n", -1)) {
            text.append(line.startsWith(">") ? ">" : "> ").append(line).append('\n');
        }
        return text.toString().stripTrailing();
    }

    private static String quoteHtml(InboxMessageEntity quoted) {
        String inner;
        if (quoted.bodyHtml != null && !quoted.bodyHtml.isBlank()) {
            /* Our own folding marker and picture references mean nothing outside the ERP. */
            org.jsoup.nodes.Document document = org.jsoup.Jsoup.parseBodyFragment(quoted.bodyHtml);
            document.select("img[" + MailHtml.CID_ATTRIBUTE + "]").remove();
            document.select("[" + MailHtml.QUOTE_ATTRIBUTE + "]").removeAttr(MailHtml.QUOTE_ATTRIBUTE);
            inner = document.body().html();
        } else {
            String text = quoted.bodyText == null ? MailHtml.unescape(quoted.snippet) : quoted.bodyText
                    + (quoted.quotedText == null ? "" : "\n\n" + quoted.quotedText);
            inner = MailHtml.paragraphs(text);
        }
        /* Straight after the signature: no br or empty block in between (it shows as a blank line in every client). */
        return "<div class=\"gmail_quote\"><div dir=\"ltr\" class=\"gmail_attr\">"
                + MailHtml.escape(attribution(quoted)) + "<br></div>"
                + "<blockquote class=\"gmail_quote\" style=\"margin:0 0 0 .8ex;border-left:1px solid #ccc;padding-left:1ex\">"
                + inner + "</blockquote></div>";
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /* ---------------------------------------------------------- attachments */

    public record Download(byte[] bytes, String fileName, String mimeType) {}

    public Download attachment(long id) {
        String me = me();
        record Found(InboxMailboxEntity mailbox, String messageRemoteId, InboxAttachmentEntity attachment) {}
        Found found = QuarkusTransaction.requiringNew().call(() -> {
            InboxAttachmentEntity attachment = InboxAttachmentEntity.findById(id);
            if (attachment == null) throw new NotFoundException("Bijlage", id);
            InboxMessageEntity message = InboxMessageEntity.findById(attachment.messageId);
            InboxMailboxEntity mailbox = message == null ? null : InboxMailboxEntity.findById(message.mailboxId);
            if (mailbox == null || !visibleTo(mailbox, me)) throw new NotFoundException("Bijlage", id);
            return new Found(mailbox, message.remoteId, attachment);
        });
        try {
            byte[] bytes = providers.of(found.mailbox()).attachment(found.mailbox(), found.messageRemoteId(), found.attachment());
            return new Download(bytes, fileName(found.attachment().fileName), downloadType(found.attachment().mimeType));
        } catch (GmailException failure) {
            providers.failed(found.mailbox().id, failure);
            if (failure.code() == GmailException.Code.NOT_FOUND) throw new NotFoundException("Bijlage", id);
            throw new BusinessRuleException("De bijlage kon niet uit de mailbox gelezen worden. Probeer het zo opnieuw.");
        }
    }
}
