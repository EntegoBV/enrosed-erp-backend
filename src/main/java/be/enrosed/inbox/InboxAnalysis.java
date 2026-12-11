package be.enrosed.inbox;

import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.audit.ActivityLogService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static be.enrosed.inbox.CrmDtos.AiSettings;
import static be.enrosed.inbox.CrmDtos.AiSettingsInput;

/**
 * The automatic reading of new incoming mail (Emre, 2026-12-07: "Jij mag nieuwe inkomende mails zelf analyseren",
 * "Jij mag zelf de emails al goed sorteren en koppelen met klanten die je denkt"). Once a minute, on its own clock
 * and outside every transaction of the sync: each new mail a person sent to a team mailbox is read once by the fast
 * model (InboxAi.read), which says what language it is in, what it is about, one Dutch line for the list, whether it
 * asks for an answer, which of the look-alike relations the sender belongs to and, for a short foreign mail, what it
 * says in Dutch.
 *
 * What it reads: the newest mail from the other side of a conversation (kind CONVERSATION) in a mailbox the whole
 * team sees, when that mail is no automatic mail, has its body stored, is at most `auto-days` old and was never read
 * before. Never a private mailbox, never the backlog of a mailbox that is read in for the first time (those mails
 * have no stored body), never automatic mail.
 *
 * What it changes: its own columns (inbox_message.ai_summary, ai_at and translation_nl; inbox_thread.ai_*) and one
 * thing more: a relation the model chose with HIGH confidence among those the server offered is linked, with
 * link_source AI, to the sender's conversations in team mailboxes that have no relation and were never linked or
 * unlinked by hand, but only when the sender's address itself ties them to that relation (tie()). A name, a
 * signature or a look-alike domain can be copied by anyone, and a stranger linked into a customer's chat would get
 * the answers meant for the customer; such a reading keeps its line and leaves the link to a person. Nothing else:
 * no mail is sent, no state moves. Every column is written by name, so nothing a sync round or a click changed on the
 * same row in the meantime is undone.
 *
 * Bounds: `auto-per-tick` mails a round and `auto-daily-max` a day (the day's count stands in inbox_setting). A mail
 * is claimed before it is read, so a refusal, a failure or a restart never gets it read twice. When the service or
 * the account is the trouble, the round stops there and the next rounds wait.
 */
@ApplicationScoped
public class InboxAnalysis {
    private static final Logger LOG = Logger.getLogger(InboxAnalysis.class);
    /** inbox_setting: the team's switch ("false" = off, absent = on) and the day's count ("2026-12-08|17"). */
    static final String SWITCH = "ai_auto";
    static final String COUNTER = "ai_auto_day";
    private static final String SETTING_ENTITY = "INBOX_SETTING";
    /** How much of one mail is read; a longer mail is judged by its start. */
    private static final int MAX_READ_CHARS = 8_000;
    /** A mail up to this long comes back in Dutch with the reading, when it is not Dutch. */
    private static final int MAX_DUTCH_SOURCE_CHARS = 2_500;
    private static final int MAX_DUTCH_CHARS = 12_000;
    private static final int MAX_CANDIDATES = 8;
    private static final int MAX_SUMMARY_CHARS = 140;
    private static final Duration PAUSE = Duration.ofMinutes(10);
    private static final Duration ACCOUNT_PAUSE = Duration.ofHours(1);

    /**
     * Words about bank accounts, in the languages customers write in. A mail from an unknown address that brings up a
     * bank account is the one mail that must never land in a known relation's chat by itself (the classic "our
     * account number has changed"): for such a mail no relation is offered at all. A person can still link it.
     */
    private static final Pattern BANK_WORDS = Pattern.compile(
            "(?<![\\p{L}\\p{N}])(?:iban|bic|rib|swift[\\s-]*code)(?![\\p{L}\\p{N}])|bankrekening|rekeningnummer|bankgegevens|bank\\s*account"
                    + "|bank\\s*details|banking\\s*details|account\\s*number|coordonn[ée]es\\s+bancaires|compte\\s+bancaire"
                    + "|bankverbindung|kontonummer|kontoverbindung|cuenta\\s+bancaria|conta\\s+banc[áa]ria|rachun(?:ek|ku)\\s+bankow"
                    + "|banka\\s+hesab", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    /** Why a relation is offered, in the model's words; the keys are InboxDirectory.Hit's reasons. */
    private static final Map<String, String> WHY = Map.of(
            "ADDRESS", "this very address is on their record",
            "COMPANY", "other addresses at the sender's mail domain are theirs, and several relations share that domain",
            "CONTACT", "their contact person has the sender's name",
            "NAME", "the sender's name reads like their name",
            "DOMAIN", "the sender's mail domain reads like their name",
            "SIGNATURE", "their name stands in the last lines of the mail");

    @Inject InboxAi ai;
    @Inject InboxConfig config;
    @Inject InboxDirectory directory;
    @Inject EntityManager em;
    /* Round 9 (be-legs): a link of the reading files a conversation filed per correspondent again (link()). */
    @Inject ThreadStore store;
    @Inject Instance<ActivityLogService> activity;

    @ConfigProperty(name = "enrosed.inbox.ai.auto", defaultValue = "true") boolean allowed;
    @ConfigProperty(name = "enrosed.inbox.ai.auto-per-tick", defaultValue = "6") int perTick;
    @ConfigProperty(name = "enrosed.inbox.ai.auto-daily-max", defaultValue = "300") int dailyMax;
    @ConfigProperty(name = "enrosed.inbox.ai.auto-days", defaultValue = "3") int days;

    /** After a failure that the next mail would meet too: no round before this moment (kept in memory only). */
    private volatile long pausedUntil;

    /* ------------------------------------------------------------- settings */

    @Transactional
    public AiSettings settings() {
        boolean available = ai.available();
        return new AiSettings(available, available && allowed && switchedOn(), readToday(), Math.max(0, dailyMax));
    }

    /** The team's switch. Turning it on where it cannot work (no key, or the server says no) is refused with the reason. */
    @Transactional
    public AiSettings change(AiSettingsInput input) {
        if (input == null || input.auto() == null) throw new BadRequestException("Geef aan of nieuwe mail gelezen mag worden.");
        boolean on = input.auto();
        if (on && !ai.available()) throw new BusinessRuleException(InboxAi.NO_KEY);
        if (on && !allowed) throw new BusinessRuleException("Het automatisch lezen van nieuwe mail staat op deze server uit (INBOX_AI_AUTO).");
        if (on != switchedOn()) {
            put(SWITCH, String.valueOf(on));
            if (activity != null && activity.isResolvable()) {
                activity.get().record(ActivityLogService.ACTION_UPDATED, SETTING_ENTITY, SWITCH, "Mail",
                        on ? "Nieuwe mail laten lezen door Claude: aan" : "Nieuwe mail laten lezen door Claude: uit");
            }
        }
        return settings();
    }

    private static boolean switchedOn() {
        InboxSettingEntity row = InboxSettingEntity.findById(SWITCH);
        return row == null || row.value == null || !"false".equalsIgnoreCase(row.value.strip());
    }

    private static String today() {
        return LocalDate.now(InboxService.ZONE).toString();
    }

    private static int readToday() {
        InboxSettingEntity row = InboxSettingEntity.findById(COUNTER);
        if (row == null || row.value == null) return 0;
        String[] parts = row.value.split("\\|");
        if (parts.length != 2 || !parts[0].equals(today())) return 0;
        try {
            return Math.max(0, Integer.parseInt(parts[1].strip()));
        } catch (NumberFormatException unreadable) {
            return 0;
        }
    }

    private static void put(String name, String value) {
        InboxSettingEntity row = InboxSettingEntity.findById(name);
        if (row == null) {
            row = new InboxSettingEntity();
            row.name = name;
            row.value = value;
            row.persist();
        } else {
            row.value = value;
        }
    }

    /* ----------------------------------------------------------- the round */

    /** Follows the sync's own switch: where no mail is read in, none is read by Claude either. */
    @Scheduled(identity = "inbox-ai-reading", every = "60s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (!allowed || !config.syncEnabled() || !ai.available() || System.currentTimeMillis() < pausedUntil) return;
        try {
            round();
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox AI: the automatic reading stopped this round (%s)", failure.getClass().getSimpleName());
        }
    }

    private void round() {
        List<long[]> mails = QuarkusTransaction.requiringNew().call(() -> {
            if (!switchedOn()) return List.<long[]>of();
            int room = Math.min(perTick, dailyMax - readToday());
            return room <= 0 ? List.<long[]>of() : waiting(room);
        });
        for (long[] mail : mails) {
            if (!readOne(mail[0], mail[1])) break;
        }
    }

    /** The conversations whose newest mail from the other side waits to be read, newest first: {thread, mail}. */
    private List<long[]> waiting(int limit) {
        List<Long> boxes = teamMailboxes();
        if (boxes.isEmpty()) return List.of();
        Instant since = Instant.now().minus(Duration.ofDays(Math.max(1, days)));
        List<Object[]> rows = em.createQuery(
                        "select t.id, m.id from InboxThreadEntity t, InboxMessageEntity m"
                                + " where m.threadId = t.id and t.kind = :kind and t.mailboxId in :boxes and " + InboxThreadEntity.SHOWN
                                + " and t.lastMessageAt >= :since and t.lastInboundAt >= :since"
                                + " and m.direction = :inbound and m.sentAt = t.lastInboundAt and m.automated = false"
                                + " and m.bodyFetchedAt is not null and m.aiAt is null and (t.aiMessageId is null or t.aiMessageId <> m.id)"
                                + " order by t.lastInboundAt desc, m.id desc", Object[].class)
                .setParameter("kind", InboxThreadEntity.CONVERSATION).setParameter("boxes", boxes).setParameter("since", since)
                .setParameter("inbound", InboxMessageEntity.IN).setMaxResults(limit * 2).getResultList();
        List<long[]> found = new ArrayList<>();
        Set<Long> threads = new HashSet<>();
        for (Object[] row : rows) {
            long threadId = ((Number) row[0]).longValue();
            if (found.size() < limit && threads.add(threadId)) found.add(new long[] {threadId, ((Number) row[1]).longValue()});
        }
        return found;
    }

    private static List<Long> teamMailboxes() {
        return InboxMailboxEntity.<InboxMailboxEntity>list("visibility", InboxMailboxEntity.TEAM).stream().map(box -> box.id).toList();
    }

    /**
     * One mail: claimed and counted in a transaction of its own, the question made in a second, asked outside any,
     * the answer kept in a third. False stops the round.
     */
    private boolean readOne(long threadId, long messageId) {
        Asked asked;
        try {
            if (!QuarkusTransaction.requiringNew().call(() -> claim(threadId, messageId))) return true;
            asked = QuarkusTransaction.requiringNew().call(() -> question(threadId, messageId));
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox AI: mail %d could not be made ready for reading (%s)", messageId, failure.getClass().getSimpleName());
            return true;
        }
        if (asked == null) return true;
        InboxAi.Reading reading;
        try {
            reading = ai.read(asked.ask());
        } catch (InboxAi.Failed failure) {
            /* InboxAi logged what went wrong. The mail stays claimed: it is not tried again. */
            if (!failure.general()) return true;
            boolean account = failure.kind() != InboxAi.Failed.Kind.BUSY && failure.kind() != InboxAi.Failed.Kind.DOWN;
            Duration pause = account ? ACCOUNT_PAUSE : PAUSE;
            pausedUntil = System.currentTimeMillis() + pause.toMillis();
            LOG.warnf("Inbox AI: the automatic reading waits %d minutes (%s)", pause.toMinutes(), failure.kind());
            return false;
        }
        try {
            QuarkusTransaction.requiringNew().run(() -> keep(asked, reading));
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox AI: the reading of mail %d could not be kept (%s)", messageId, failure.getClass().getSimpleName());
        }
        return true;
    }

    /* ------------------------------------------------------------ the question */

    /** A relation the server offers for an unknown sender, why, and what ties the sender's address to it (null: nothing). */
    private record Offer(InboxDirectory.Party party, String why, String tie) {}

    /**
     * What was asked about one mail: the question, the relations offered in the order of their numbers, the sender's
     * address in lower case, and whether a Dutch translation was asked for.
     */
    private record Asked(InboxAi.ReadingAsk ask, List<InboxDirectory.PartyKey> offered, String address, boolean translate) {}

    /**
     * Checks that the mail is still one to read, marks it as read before anything leaves the building and counts it
     * for today: whatever happens after this, the mail is never sent a second time. The mark stands twice: on the
     * mail (ai_at) and on the conversation (ai_message_id, the mail its reading is of). What an earlier mail's
     * reading said about the conversation goes at once, since it no longer describes the newest mail; only the
     * language stays, as a hint, until this reading has one. False: the mail is gone, was read before, or has no
     * words to read (marked all the same, not counted).
     */
    private boolean claim(long threadId, long messageId) {
        InboxThreadEntity thread = InboxThreadEntity.findById(threadId);
        InboxMessageEntity mail = InboxMessageEntity.findById(messageId);
        if (thread == null || mail == null || !thread.id.equals(mail.threadId)) return false;
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(thread.mailboxId);
        if (mailbox == null || !InboxMailboxEntity.TEAM.equals(mailbox.visibility)
                || !InboxThreadEntity.CONVERSATION.equals(thread.kind) || !InboxMessageEntity.IN.equals(mail.direction)
                || mail.automated || mail.bodyFetchedAt == null || mail.aiAt != null) {
            return false;
        }
        Instant now = Instant.now();
        int claimed = InboxThreadEntity.update("aiMessageId = ?1, aiAt = ?2, aiCategory = null, aiSummary = null, aiNeedsReply = null"
                + " where id = ?3 and (aiMessageId is null or aiMessageId <> ?4)", messageId, now, threadId, messageId);
        if (claimed == 0) return false;
        InboxMessageEntity.update("aiAt = ?1 where id = ?2", now, messageId);
        if (ownWords(mail) == null) return false;
        put(COUNTER, today() + "|" + (readToday() + 1));
        return true;
    }

    /**
     * The mail's own words (never the quoted mail under them); the snippet when there are none; null without either.
     * Round 9 (be-clean C8): the cleaner's own text (ChatClean.readable).
     */
    private static String ownWords(InboxMessageEntity mail) {
        String text = ChatClean.readable(mail);
        return text == null || text.isBlank() ? null : text;
    }

    private Asked question(long threadId, long messageId) {
        InboxThreadEntity thread = InboxThreadEntity.findById(threadId);
        InboxMessageEntity mail = InboxMessageEntity.findById(messageId);
        String text = thread == null || mail == null ? null : ownWords(mail);
        if (text == null) return null;
        boolean shortened = text.length() > MAX_READ_CHARS;
        String sent = ThreadStore.safe(shortened ? text.substring(0, MAX_READ_CHARS) : text).strip();
        boolean translate = (mail.translationNl == null || mail.translationNl.isBlank()) && text.length() <= MAX_DUTCH_SOURCE_CHARS
                && !"nl".equals(InboxInsights.language(text));
        String address = mail.fromEmail == null ? "" : mail.fromEmail.strip().toLowerCase(Locale.ROOT);
        List<Offer> offers = offers(thread, mail, address);
        List<String> lines = new ArrayList<>();
        for (Offer offer : offers) lines.add((lines.size() + 1) + ". " + words(offer));
        return new Asked(ai.readingAsk(thread, mail, sent, shortened, lines, translate),
                offers.stream().map(offer -> offer.party().key()).toList(), address, translate);
    }

    /**
     * The relations an unknown sender may belong to, at most eight: the one earlier mail from this very address was
     * linked to (by a colleague, else by a reading), the single owner of the sender's mail domain, and the
     * look-alikes of InboxDirectory, each with what ties the sender's address to it, if anything. None when the
     * conversation has a relation, when its own link was made or removed by hand, or when a colleague took the
     * relation off this sender's newest hand-linked mail: what a person decided is not second-guessed. None either for
     * a mail that brings up a bank account (BANK_WORDS).
     */
    private List<Offer> offers(InboxThreadEntity thread, InboxMessageEntity mail, String address) {
        if (thread.partyId != null || InboxThreadEntity.LINK_MANUAL.equals(thread.linkSource) || address.isEmpty()) return List.of();
        String text = ownWords(mail);
        if (text != null && BANK_WORDS.matcher(text).find()) return List.of();
        InboxThreadEntity byHand = newestOf(address, InboxThreadEntity.LINK_MANUAL);
        if (byHand != null && byHand.partyId == null) return List.of();
        Map<InboxDirectory.PartyKey, Offer> found = new LinkedHashMap<>();
        InboxDirectory.Party chosen = byHand == null ? null : directory.party(byHand.partyType, byHand.partyId);
        if (chosen != null) {
            found.put(chosen.key(), new Offer(chosen, "a colleague linked earlier mail from this very address to them", null));
        }
        InboxThreadEntity read = newestOf(address, InboxThreadEntity.LINK_AI);
        InboxDirectory.Party before = read == null ? null : directory.party(read.partyType, read.partyId);
        if (before != null) {
            found.putIfAbsent(before.key(), new Offer(before,
                    "an earlier automatic reading, not a person, linked mail from this very address to them", null));
        }
        InboxDirectory.Match domain = directory.lookupDomain(address);
        InboxDirectory.Party owner = domain == null ? null : directory.party(domain.party().type(), domain.party().id());
        if (owner != null) found.putIfAbsent(owner.key(), new Offer(owner, "the sender's mail domain is theirs alone", null));
        for (InboxDirectory.Hit hit : directory.similar(mail.fromName, address, ChatClean.withSignature(mail), MAX_CANDIDATES)) {
            found.putIfAbsent(hit.party().key(),
                    new Offer(hit.party(), WHY.getOrDefault(hit.reason(), "they resemble the sender"), null));
        }
        return found.values().stream().limit(MAX_CANDIDATES)
                .map(offer -> new Offer(offer.party(), offer.why(), tie(address, offer.party().key(), byHand))).toList();
    }

    /** The newest conversation with this counterpart address whose link has the given source; null without one. */
    private static InboxThreadEntity newestOf(String address, String linkSource) {
        return InboxThreadEntity.<InboxThreadEntity>find(
                "lower(counterpartEmail) = ?1 and linkSource = ?2 order by lastMessageAt desc, id desc", address, linkSource).firstResult();
    }

    /**
     * What ties the sender's address itself to a relation, in the model's words; null when nothing does. Only what a
     * stranger cannot write into a mail counts: the address is the relation's (on its record, or remembered for it by
     * a colleague), its mail domain is the relation's (no public mail provider, and the relation has an address there
     * or the domain was remembered for it), or a colleague linked mail from this very address to them by hand (byHand:
     * the address's newest conversation linked by hand). A name, a contact person, a signature, an earlier automatic
     * reading or a domain that only reads like their name ("bloemenjanssens-bv.com") never ties anyone.
     */
    private String tie(String address, InboxDirectory.PartyKey party, InboxThreadEntity byHand) {
        if (address.isEmpty()) return null;
        List<String> known = directory.addressesOf(party);
        if (known.contains(address)) return "this very address is theirs";
        String domain = InboxDirectory.domainOf(address);
        if (domain != null && !InboxDirectory.isPublicDomain(domain)) {
            InboxDirectory.Match owner = directory.lookupDomain(address);
            if (owner != null && owner.party().equals(party)) return "the sender's mail domain is theirs";
            for (String own : known) if (domain.equals(InboxDirectory.domainOf(own))) return "the sender's mail domain is theirs";
        }
        if (byHand != null && byHand.partyId != null && byHand.partyId == party.id() && party.type().equals(byHand.partyType)) {
            return "a colleague linked earlier mail from this very address to them";
        }
        return null;
    }

    /**
     * "Bloemen Janssens (customer; Gent, BE; contact person: Jan Janssens); listed because their contact person has the
     * sender's name; the sender's address does not tie them to this relation".
     */
    private static String words(Offer offer) {
        InboxDirectory.Party party = offer.party();
        StringBuilder text = new StringBuilder(oneLine(party.name(), 200)).append(" (").append(party.type().toLowerCase(Locale.ROOT));
        if (party.meta() != null && !party.meta().isBlank()) text.append("; ").append(oneLine(party.meta(), 120));
        if (party.contact() != null && !party.contact().isBlank()) text.append("; contact person: ").append(oneLine(party.contact(), 120));
        text.append("); listed because ").append(offer.why());
        return text.append(offer.tie() == null ? "; the sender's address does not tie them to this relation"
                : "; the sender's address ties them to this relation: " + offer.tie()).toString();
    }

    private static String oneLine(String value, int max) {
        String line = ThreadStore.oneLine(value);
        return line.length() <= max ? line : ThreadStore.safe(line.substring(0, max));
    }

    /* -------------------------------------------------------------- the answer */

    /**
     * Keeps what the reading said. The answer is data: codes are compared without regard to case, lengths are cut,
     * the chosen number must be one that was offered. The line and the translation belong to the mail; the
     * conversation's columns and the link only follow while this mail is still the one its reading is of (a newer
     * mail that was claimed meanwhile gets its own).
     */
    private void keep(Asked asked, InboxAi.Reading reading) {
        long threadId = asked.ask().threadId();
        long messageId = asked.ask().messageId();
        Instant now = Instant.now();
        String language = language(reading.language());
        String category = reading.category() == null ? "" : reading.category().strip().toUpperCase(Locale.ROOT);
        if (!InboxInsights.TOPIC_CODES.contains(category)) category = InboxInsights.OTHER;
        String summary = summary(reading.summary());

        InboxMessageEntity.update("aiSummary = ?1 where id = ?2", summary, messageId);
        String dutch = reading.dutch() == null ? "" : ThreadStore.safe(reading.dutch()).strip();
        if (asked.translate() && !"nl".equals(language) && !dutch.isEmpty() && dutch.length() <= MAX_DUTCH_CHARS) {
            InboxMessageEntity.update("translationNl = ?1, translationAt = ?2 where id = ?3 and translationNl is null", dutch, now, messageId);
        }
        int current = InboxThreadEntity.update("aiLanguage = ?1, aiCategory = ?2, aiSummary = ?3, aiNeedsReply = ?4, aiAt = ?5"
                + " where id = ?6 and aiMessageId = ?7", language, category, summary, reading.needsReply(), now, threadId, messageId);
        if (current > 0) link(asked, reading, threadId, now);
        InboxThreadEntity.update("updatedAt = ?1 where id = ?2", now, threadId);
    }

    /**
     * A HIGH choice among the offered relations links the sender's conversations that are still without a relation:
     * this one and, so one correspondent stays one chat, the others in team mailboxes whose counterpart is the same
     * address. Only when the sender's address ties them to that relation, checked here again whatever the model said
     * (the answer is data): otherwise the reading keeps its line and the chat its "Lijkt op" for a person to decide.
     * A link made or removed by hand is never touched. An automatic sender's conversation that gets a relation counts
     * as a conversation from then on, as with every other way of linking.
     */
    private void link(Asked asked, InboxAi.Reading reading, long threadId, Instant now) {
        int number = reading.candidate();
        if (number < 1 || number > asked.offered().size()) return;
        if (reading.confidence() == null || !"HIGH".equalsIgnoreCase(reading.confidence().strip())) return;
        InboxDirectory.PartyKey chosen = asked.offered().get(number - 1);
        InboxDirectory.Party party = directory.party(chosen.type(), chosen.id());
        List<Long> boxes = teamMailboxes();
        if (party == null || boxes.isEmpty() || asked.address().isEmpty()) return;
        InboxThreadEntity byHand = newestOf(asked.address(), InboxThreadEntity.LINK_MANUAL);
        /* A colleague took the relation off this sender's mail. */
        if (byHand != null && byHand.partyId == null) return;
        if (tie(asked.address(), party.key(), byHand) == null) {
            LOG.infof("Inbox AI: the reading of mail %d chose %s %d, which the sender's address does not tie them to; not linked",
                    asked.ask().messageId(), party.type().toLowerCase(Locale.ROOT), party.id());
            return;
        }

        String theirs = " t.partyId is null and (t.linkSource is null or t.linkSource <> :manual) and t.mailboxId in :boxes"
                + " and (t.id = :thread or lower(t.counterpartEmail) = :address)";
        Map<String, Object> who = new HashMap<>();
        who.put("manual", InboxThreadEntity.LINK_MANUAL);
        who.put("boxes", boxes);
        who.put("thread", threadId);
        who.put("address", asked.address());

        /* Round 9 (be-legs, 9.1 L3): with filing per correspondent on, the Gmail conversations filed so that this links
           a part of are filed again afterwards (two of their parts that now stand in one chat become one). */
        List<Object[]> legged = List.of();
        if (store.legsOn()) {
            jakarta.persistence.Query parts = em.createQuery("select distinct t.mailboxId, t.remoteId from InboxThreadEntity t"
                    + " where t.leg is not null and" + theirs);
            who.forEach(parts::setParameter);
            @SuppressWarnings("unchecked")
            List<Object[]> found = parts.getResultList();
            legged = found;
        }

        Map<String, Object> kind = new HashMap<>(who);
        kind.put("conversation", InboxThreadEntity.CONVERSATION);
        kind.put("notification", InboxThreadEntity.NOTIFICATION);
        update("update InboxThreadEntity t set t.kind = :conversation where t.kind = :notification and" + theirs, kind);

        Map<String, Object> linked = new HashMap<>(who);
        linked.put("type", party.type());
        linked.put("party", party.id());
        linked.put("ai", InboxThreadEntity.LINK_AI);
        linked.put("now", now);
        int count = update("update InboxThreadEntity t set t.partyType = :type, t.partyId = :party, t.linkSource = :ai, t.updatedAt = :now"
                + " where" + theirs, linked);
        if (!legged.isEmpty()) {
            em.clear();
            for (Object[] conversation : legged) store.refile((Long) conversation[0], (String) conversation[1]);
        }
        if (count > 0) {
            LOG.infof("Inbox AI: the reading of mail %d linked %d conversation(s) to %s %d", asked.ask().messageId(), count,
                    party.type().toLowerCase(Locale.ROOT), party.id());
        }
    }

    private int update(String hql, Map<String, Object> parameters) {
        Query query = em.createQuery(hql);
        parameters.forEach(query::setParameter);
        return query.executeUpdate();
    }

    /** Two lower-case letters, also from "fr-BE"; null for anything else. */
    private static String language(String value) {
        String code = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        if (code.length() > 2 && (code.charAt(2) == '-' || code.charAt(2) == '_')) code = code.substring(0, 2);
        return InboxAi.languageCode(code);
    }

    /** One line of at most 140 characters; null when there is none. */
    private static String summary(String value) {
        String line = ThreadStore.oneLine(ThreadStore.safe(value == null ? "" : value));
        if (line.isEmpty()) return null;
        return line.length() <= MAX_SUMMARY_CHARS ? line : ThreadStore.safe(line.substring(0, MAX_SUMMARY_CHARS - 1)).stripTrailing() + "…";
    }
}
