package be.enrosed.inbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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
     */
    public Stored storeInNewTransaction(InboxMailboxEntity mailbox, RemoteMail.Thread remote, Origin origin) {
        try {
            return QuarkusTransaction.requiringNew().call(() -> store(mailbox, remote, origin));
        } catch (RuntimeException first) {
            if (!uniqueViolation(first)) throw first;
            return QuarkusTransaction.requiringNew().call(() -> store(mailbox, remote, origin));
        }
    }

    static boolean uniqueViolation(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.hibernate.exception.ConstraintViolationException) return true;
            if (cause instanceof java.sql.SQLException sql && "23505".equals(sql.getSQLState())) return true;
        }
        return false;
    }

    public Stored store(InboxMailboxEntity mailbox, RemoteMail.Thread remote, Origin origin) {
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
        InboxThreadEntity thread = InboxThreadEntity.find("mailboxId = ?1 and remoteId = ?2", mailbox.id, remote.remoteId())
                .firstResult();
        if (kept.isEmpty()) {
            if (remote.complete() && thread != null) {
                deleteThread(thread.id);
                return new Stored(thread.id, List.of(), true);
            }
            return new Stored(thread == null ? null : thread.id, List.of(), false);
        }
        boolean isNew = thread == null;
        String before = isNew ? null : fingerprint(thread);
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
        }

        List<String> remoteIds = kept.stream().map(RemoteMail.Message::remoteId).toList();
        Map<String, InboxMessageEntity> existing = new HashMap<>();
        for (InboxMessageEntity row : InboxMessageEntity.<InboxMessageEntity>list(
                "mailboxId = ?1 and remoteId in ?2", mailbox.id, remoteIds)) existing.put(row.remoteId, row);
        List<InboxMessageEntity> added = new ArrayList<>();
        boolean bodiesChanged = false;
        for (RemoteMail.Message message : kept) {
            InboxMessageEntity row = existing.get(message.remoteId());
            if (row == null) {
                row = newMessage(mailbox, thread.id, message, own, now);
                row.persist();
                added.add(row);
            } else {
                String labels = labels(message.labels());
                if (!labels.equals(row.labels)) {
                    row.labels = labels;
                    row.unread = has(message.labels(), "UNREAD");
                }
                if (!thread.id.equals(row.threadId)) row.threadId = thread.id;
            }
            if (message.body() != null && row.bodyFetchedAt == null) {
                applyBody(row, message.body(), now);
                bodiesChanged = true;
            }
        }
        if (remote.complete()) {
            List<Long> gone = InboxMessageEntity.<InboxMessageEntity>list("threadId = ?1", thread.id).stream()
                    .filter(row -> !remoteIds.contains(row.remoteId)).map(row -> row.id).toList();
            if (!gone.isEmpty()) {
                InboxAttachmentEntity.delete("messageId in ?1", gone);
                InboxMessageEntity.delete("id in ?1", gone);
            }
        }
        InboxMessageEntity.flush();

        List<InboxMessageEntity> all = InboxMessageEntity.list("threadId = ?1 order by sentAt, id", thread.id);
        if (all.isEmpty()) {
            deleteThread(thread.id);
            return new Stored(thread.id, List.of(), true);
        }
        aggregate(thread, all, own);
        applyParty(thread);
        thread.kind = kind(thread, all);
        applyState(thread, all, added, isNew, origin, now);
        applyInsights(thread, all, now);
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

    private InboxMessageEntity newMessage(InboxMailboxEntity mailbox, Long threadId, RemoteMail.Message message,
                                          Own own, Instant now) {
        InboxMessageEntity row = new InboxMessageEntity();
        row.threadId = threadId;
        row.mailboxId = mailbox.id;
        row.remoteId = message.remoteId();
        row.rfcMessageId = cut(headerValue(message.header("Message-ID")), 998);
        row.referencesHeader = cut(headerValue(message.header("References")), 20_000);
        RemoteMail.Address from = MailAddresses.first(message.header("From"));
        row.fromEmail = from == null ? "" : cut(from.email(), 254);
        row.fromName = from == null ? null : cut(from.name(), 200);
        row.toJson = MailAddresses.toJson(json, MailAddresses.parse(message.header("To")));
        row.ccJson = MailAddresses.toJson(json, MailAddresses.parse(message.header("Cc")));
        List<RemoteMail.Address> replyTo = MailAddresses.parse(message.header("Reply-To"));
        row.replyToJson = replyTo.isEmpty() ? null : MailAddresses.toJson(json, replyTo);
        row.subject = cut(MailAddresses.decode(message.header("Subject")), 500);
        row.sentAt = message.sentAt() == null ? now : message.sentAt();
        row.labels = labels(message.labels());
        row.unread = has(message.labels(), "UNREAD");
        boolean out = has(message.labels(), "SENT") || own.contains(row.fromEmail);
        row.direction = out ? InboxMessageEntity.OUT : InboxMessageEntity.IN;
        /* A rule someone set for this sender ("Naar Meldingen", "Dit is een persoon") goes before our own judgement. */
        Boolean rule = out ? null : senderRule(row.fromEmail);
        row.automated = !out && (rule != null ? rule : automated(message, row.fromEmail));
        row.snippet = cut(oneLine(MailHtml.unescape(message.snippet())), 400);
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

    /** Every StoreListener in turn. One that throws is logged by class names only and the store goes on. */
    private void tell(String what, Long threadId, java.util.function.Consumer<StoreListener> call) {
        for (StoreListener listener : listeners()) {
            try {
                call.accept(listener);
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: store listener %s failed in %s, conversation %s (%s)%s",
                        listener.getClass().getSimpleName().replace("_ClientProxy", ""), what, threadId,
                        failure.getClass().getSimpleName(),
                        rollbackOnly() ? "; its statement aborted the store's transaction" : "");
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
        if (clean != null && byCid.size() > 0) {
            /* An inline part the HTML never shows is a file after all (some clients mark every part inline). */
            Set<String> shown = new HashSet<>();
            org.jsoup.Jsoup.parseBodyFragment(clean.html()).select("img[" + MailHtml.CID_ATTRIBUTE + "]")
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
     * Round 9 (be-build.md 6.3 C4): one MailChain.split fills every body column (body_html with our marks, body_text,
     * quoted_text, has_quote, own_text, signature_text, footer_text, chain_json, chain_state, chain_v, chain_at,
     * own_rich). False when the cleaner could not be used (then the caller stores the mail as before round 9).
     */
    private boolean clean(InboxMessageEntity row, MailHtml.Clean clean, String text, boolean files, Instant now) {
        try {
            String plain = text == null || text.isBlank() ? null : safe(text);
            if (plain != null && plain.length() > MAX_TEXT_CHARS) plain = plain.substring(0, MAX_TEXT_CHARS);
            MailChain.Result split = MailChain.split(clean == null ? null : clean.html(), plain, row.automated, row.subject, files);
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
        if (newestIn != null) {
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
        if (InboxThreadEntity.LINK_MANUAL.equals(thread.linkSource)) return;
        /* A link the automatic reading made stays for as long as that party exists; a person changes it by hand. */
        if (InboxThreadEntity.LINK_AI.equals(thread.linkSource) && thread.partyId != null
                && directory.party(thread.partyType, thread.partyId) != null) return;
        List<String> order = new ArrayList<>();
        if (thread.counterpartEmail != null && !thread.counterpartEmail.isBlank()) order.add(thread.counterpartEmail);
        for (String participant : thread.participants.strip().split(" ")) {
            if (!participant.isBlank() && !order.contains(participant)) order.add(participant);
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

    public static void deleteThread(Long threadId) {
        InboxAttachmentEntity.delete("messageId in (select m.id from InboxMessageEntity m where m.threadId = ?1)", threadId);
        InboxMessageEntity.delete("threadId", threadId);
        InboxNoteEntity.delete("partyId is null and threadId = ?1", threadId);
        InboxNoteEntity.update("threadId = null where threadId = ?1", threadId);
        InboxTaskEntity.update("threadId = null where threadId = ?1", threadId);
        InboxThreadEntity.delete("id", threadId);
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
