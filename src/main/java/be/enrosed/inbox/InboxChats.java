package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.company.CompanyProfile;
import be.enrosed.shared.company.CompanyProfileService;
import be.enrosed.shared.security.AdminIdentityProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.Query;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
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
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.enrosed.inbox.ChatDtos.*;
import static be.enrosed.inbox.InboxDtos.Address;
import static be.enrosed.inbox.InboxDtos.Attachment;
import static be.enrosed.inbox.InboxDtos.Insight;
import static be.enrosed.inbox.InboxDtos.Moment;
import static be.enrosed.inbox.InboxDtos.MomentPage;
import static be.enrosed.inbox.InboxDtos.Upload;

/**
 * Chats (round 7; Emre, 2026-12-07: "het moet echt gelijk whatsapp zijn", "alles aanelkaar wiren"). A chat is every
 * conversation with one correspondent: the customer, supplier, prospect or contact the conversations are linked to,
 * else the address of someone nobody linked yet. Gmail threads stay what is stored and what an answer goes into; a
 * chat is a view over them, and its key is computed, never stored: the party and the counterpart of a conversation
 * already change in many places, and the key follows by itself. Only what a chat has of its own (Afgehandeld, always
 * translate) is kept, in inbox_chat.
 *
 * A list groups the conversations of its scope (people: CONVERSATION; notifications: NOTIFICATION and INTERNAL) in
 * one SQL query a page. One chat on its own (its detail, the answer of an action) reads as its row among the people
 * when it has a conversation with people, else among the notifications, with its unread mails counted over all its
 * conversations; the same rule picks its "newest conversation": where an answer goes, what a star or "unread"
 * lands on.
 *
 * Visibility, sending and what one conversation can do stay with InboxService; every query here runs within the
 * mailboxes the caller may see. No provider call happens inside a transaction.
 */
@ApplicationScoped
public class InboxChats {
    private static final Logger LOG = Logger.getLogger(InboxChats.class);
    private final ChatArchiveUndo archiveUndo = new ChatArchiveUndo();
    static final List<String> PEOPLE = List.of(InboxThreadEntity.CONVERSATION);
    static final List<String> NOTIFICATIONS = List.of(InboxThreadEntity.NOTIFICATION, InboxThreadEntity.INTERNAL);
    private static final int DEFAULT_LIMIT = 40;
    private static final int MAX_LIMIT = 100;
    /** With through= the first page of a chat grows until it reaches that mail (and a few before it), up to this many. */
    private static final int THROUGH_MAX = 400;
    private static final int THROUGH_LEAD = 8;
    /** How many bodies go along with a page, and how many one call may ask for. */
    private static final int BODIES = 12;
    /** How many conversations one call reads from the mailbox for their bodies. */
    private static final int REMOTE_THREADS = 6;
    private static final int MAX_SUBJECTS = 20;
    private static final int MAX_HITS = 20;
    /** How many Meldingen chats a people search names beside its own rows (withNotices). */
    private static final int NOTICES = 10;
    private static final int MAX_WORDS = 5;
    /** How many relations one searched word may name (customers come first in the directory). */
    private static final int MAX_NAMED = 1_500;
    /** Of the mails that hold a searched word, how many one search takes, the newest first (mails()). */
    private static final int MAX_SCANNED = 2_000;
    /** A searched word this long or longer is also looked for in the stored text of the mails. */
    private static final int TEXT_WORD = 3;
    /** How long, and for how many searches at most, what a search found in the mails is kept. */
    private static final long FOUND_MILLIS = 60_000;
    private static final int FOUND_KEPT = 16;
    /** How well a name or an address holds what was typed (fit()): from the start of a word, inside one, not at all. */
    private static final int FIT_WORD = 0;
    private static final int FIT_INSIDE = 1;
    private static final int FIT_NONE = 2;
    private static final int EXCERPT_CHARS = 120;
    private static final int SUBJECT_CHARS = 70;
    private static final int MAX_RECIPIENTS = 20;
    /** Of the people a search finds, this many places stay free for addresses nobody linked when relations fill the list. */
    private static final int ADDRESS_PLACES = 8;
    private static final int RECENT_CHATS = 12;
    private static final int MAX_NOTES = 200;
    private static final int MAX_TASKS = 100;
    private static final int MAX_PEOPLE = 12;
    /** The oldest page of a chat also shows what the ERP did in the week before its first mail (the quote it answers). */
    private static final Duration MOMENT_LEAD = Duration.ofDays(7);
    private static final int MOMENT_PAGE = 12;
    private static final int MOMENT_ROUNDS = 4;
    /** The kinds of relation the ERP does something with; a contact has no moments, so it is not asked for them. */
    private static final Set<String> MOMENT_TYPES = Set.of(InboxDirectory.CUSTOMER, InboxDirectory.SUPPLIER, InboxDirectory.PROSPECT);
    private static final Set<String> FILTERS = Set.of("ALL", "UNREAD", "TO_ANSWER", "ARCHIVED", "STARRED");
    static final Set<String> KINDS = Set.of("ALL", "UNLINKED", InboxDirectory.CUSTOMER, InboxDirectory.SUPPLIER,
            InboxDirectory.PROSPECT, InboxDirectory.CONTACT);
    private static final Pattern LANGUAGE = Pattern.compile("^([A-Za-z]{2})(?:[-_].*)?$");
    /** The two lists a row stands in (ChatRow.scope, ChatHit.scope). */
    static final String SCOPE_PEOPLE = "people";
    static final String SCOPE_NOTIFICATIONS = "notifications";
    /** The longest second line a row hands out (ChatRow.preview). */
    private static final int PREVIEW_CHARS = 160;
    /** What JavaScript's \s matches: the web's rules below are ported with this class, not Java's ASCII \s. */
    private static final String JS_SPACE = "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF";
    private static final Pattern JS_SPACES = Pattern.compile("[" + JS_SPACE + "]+");
    /** What JavaScript's trim() takes off both ends. \z, not $: Java's $ also stops before a last U+0085, JavaScript's does not. */
    private static final Pattern JS_TRIM = Pattern.compile("^[" + JS_SPACE + "]+|[" + JS_SPACE + "]+\\z");
    /* inbox-model.ts snippetAfterSubject(): a subject's trailing dots and ellipsis, and what may lead the rest. */
    private static final Pattern SUBJECT_TAIL = Pattern.compile("[" + JS_SPACE + ".…]+\\z");
    private static final Pattern REST_LEAD = Pattern.compile("^[" + JS_SPACE + ".,;:!?…·\\-–—]+");
    private static final Pattern WORD_CHAR = Pattern.compile("[\\p{L}\\p{N}]");
    /* inbox-model.ts initials(): what is no part of a name, and where its words split. */
    private static final Pattern NOT_NAME = Pattern.compile("[^\\p{L}\\p{N}" + JS_SPACE + "@.&\\-]");
    private static final Pattern NAME_SPLIT = Pattern.compile("[" + JS_SPACE + ".&@\\-]+");
    /** inbox-model.ts IDENTITY_HUES: eight calm identity colours; a name always gets the same one. */
    private static final int[] HUES = {162, 24, 284, 206, 338, 46, 122, 250};
    private static final Locale DUTCH = Locale.forLanguageTag("nl");
    /** Word_Break MidLetter, MidNumLet and Single_Quote: with the marks, Cf, Lm and Sk they are Unicode's Case_Ignorable. */
    private static final String MID_WORD = "'.:\u00B7\u0387\u055F\u05F4\u2018\u2019\u2024\u2027\uFE13\uFE52\uFE55\uFF07\uFF0E\uFF1A";
    /* restates(): a reply or forward mark in front of a subject (on text whose spaces are single), punctuation. */
    private static final Pattern REPLY_MARK = Pattern.compile("^(?:re|fw|fwd|aw|antw|tr|wg) ?: ?");
    private static final Pattern PUNCTUATION = Pattern.compile("\\p{P}");
    /** The longest lead ("Schrijft over een levering") before ": " after which a reading's line may only repeat the subject. */
    private static final int LEAD_WORDS = 6;
    private static final int RESTATE_MIN = 8;
    private static final int RESTATE_SLACK = 12;
    /** brand(): a domain's first labels that name a mail system, not who sends. */
    private static final Set<String> MAIL_LABELS = Set.of("mail", "email", "e", "m", "news", "nieuws", "newsletter",
            "nieuwsbrief", "info", "noreply", "no-reply", "notifications", "notification", "notify", "bounce", "mailer",
            "mailing");
    /** brand(): the second level in front of a country code that is no name either (bbc.co.uk, amazon.com.tr). */
    private static final Set<String> SECOND_LEVEL = Set.of("co", "com");
    /** brand(): how an internationalised domain label starts (IDNA's ACE prefix). */
    private static final String PUNYCODE = "xn--";

    /* The key of a conversation's chat in SQL (alias t), the same on PostgreSQL and H2; Key.of is its twin in Java. */
    private static final String LINKED = "(t.party_id is not null and t.party_type is not null)";
    static final String KEY_SQL = "case when " + LINKED + " then lower(t.party_type) || '-' || cast(t.party_id as varchar)"
            + " when t.counterpart_email = '' then 'e-" + Key.NO_ADDRESS + "' else 'e-' || lower(t.counterpart_email) end";
    /**
     * Notices fix (2026-12-18): a conversation (alias t) that is only a copy we sent to the mailbox's own address, such
     * as an outbox mail to ourselves (it stays OUT). In that address's chat, the ERP's own notices to itself, it is no
     * news: the row's newest conversation and its moment are the newest other one (grouped()); a chat of copies only
     * keeps its newest copy.
     */
    private static final String OWN_COPY = "case when t.kind = '" + InboxThreadEntity.INTERNAL + "' and t.last_direction = '"
            + InboxMessageEntity.OUT + "' and exists (select 1 from inbox_mailbox b where b.id = t.mailbox_id"
            + " and lower(b.email) = lower(t.counterpart_email)) then 1 else 0 end";
    /** Afgehandeld: someone said so (c) and the other side wrote nothing newer than the mark since (g). */
    private static final String ARCHIVED = "(c.archived_at is not null and (g.in_at is null or g.in_at <= c.archived_at))";
    /** Same precedence as grouped(): a sent copy stays in the timeline but cannot lead the subjects or take a star. */
    private static final String ANSWER_ORDER = " order by case when t.kind = 'CONVERSATION' then 0"
            + " when t.kind = 'INTERNAL' and t.lastDirection = 'OUT' and exists (select b.id from InboxMailboxEntity b"
            + " where b.id = t.mailboxId and lower(b.email) = lower(t.counterpartEmail)) then 2 else 1 end,"
            + " t.lastMessageAt desc, t.id desc";
    private static final String SHELL = "select m.id, m.threadId, m.mailboxId, m.direction, m.fromName, m.fromEmail, m.toJson,"
            + " m.ccJson, m.sentAt, m.snippet, m.unread, m.hasQuote, m.hasAttachments, m.bodyFetchedAt, m.sentBy,"
            + " m.erpDocumentId, m.translationNl, m.aiSummary, m.subject from InboxMessageEntity m where ";

    @Inject InboxService inbox;
    @Inject InboxDirectory directory;
    @Inject InboxCcActivity ccActivity;
    @Inject ThreadStore store;
    @Inject InboxProviders providers;
    @Inject InboxMoments moments;
    @Inject InboxNotes notes;
    @Inject InboxTasks tasks;
    @Inject AdminIdentityProvider names;
    @Inject CompanyProfileService company;
    @Inject ObjectMapper json;
    @Inject EntityManager em;
    /* Round 9 (be-build.md 4.1 B2): the seams of be-clean and be-send, asked while a page, a row or a chat is built. */
    @Inject ChatClean chatClean;
    @Inject ChatSend chatSend;
    /* Round 9, be-fast: "Naar Meldingen" / "Dit is een persoon" (ChatRow.scopeRule, POST /chat/scope). */
    @Inject SenderRules senderRules;
    @Inject InboxCleanBackfill cleanPass;
    /* 2026-12-15, categories: tags and hit on every row, category= on the list. */
    @Inject MailBoard board;

    /** What searches found in the mails, per mailboxes, scope and words (mails()). */
    private final Map<MailMatchKey, MailMatch> searched = new java.util.concurrent.ConcurrentHashMap<>();

    /** UX round 3 (ChatBulk): what searches found is read again, so no mail moved to Trash or Spam is still found. */
    void forgetFound() {
        searched.clear();
    }

    /* ---------------------------------------------------------------- the key */

    /**
     * A chat's key taken apart: a party (type as the directory spells it, id) or an address in lower case. Mail
     * without any address on the other side (a broken From, a mail of ours with only a blind copy) shares one chat.
     */
    record Key(String type, Long id, String email) {
        static final String NO_ADDRESS = "onbekend";
        private static final Pattern PARTY = Pattern.compile("^(customer|supplier|prospect|contact)-(\\d{1,18})$");

        /**
         * Every key a list or an old link hands out opens: after "e-" stands the conversation's counterpart as it was
         * stored, and a broken From stores what it says ("rick @esta.nl", "@shop.nl"). The address is only ever a
         * value compared with the stored one, so it needs no other shape than that.
         */
        static Key parse(String raw) {
            String value = raw == null ? "" : raw.strip();
            if (value.startsWith("e-") && value.length() > 2 && value.length() <= 300) {
                String email = value.substring(2).toLowerCase(Locale.ROOT);
                return new Key(null, null, NO_ADDRESS.equals(email) ? "" : email);
            }
            Matcher party = PARTY.matcher(value);
            if (party.matches()) return new Key(party.group(1).toUpperCase(Locale.ROOT), Long.parseLong(party.group(2)), null);
            throw new BadRequestException("Onbekende chat.");
        }

        static Key of(InboxThreadEntity thread) {
            return of(thread.partyType, thread.partyId, thread.counterpartEmail);
        }

        /** The chat of a conversation with this party (when linked) and this counterpart address. */
        static Key of(String partyType, Long partyId, String counterpartEmail) {
            if (partyType != null && partyId != null) return new Key(partyType, partyId, null);
            return new Key(null, null, counterpartEmail == null ? "" : counterpartEmail.toLowerCase(Locale.ROOT));
        }

        static Key of(InboxDirectory.Party party) {
            return new Key(party.type(), party.id(), null);
        }

        boolean party() {
            return type != null;
        }

        String text() {
            return party() ? type.toLowerCase(Locale.ROOT) + "-" + id : "e-" + (email.isEmpty() ? NO_ADDRESS : email);
        }
    }

    /** HQL (alias t): the conversations of one chat among the mailboxes the caller may see; bind() fills it in. */
    private static String of(Key key) {
        /* UX round 3: a conversation moved to Trash or Spam from the chats is no longer one of the chat's. */
        return "t.mailboxId in :boxes and " + InboxThreadEntity.SHOWN + " and " + (key.party() ? "t.partyType = :ktype and t.partyId = :kid"
                : "(t.partyId is null or t.partyType is null) and lower(t.counterpartEmail) = :kmail");
    }

    private static <Q extends Query> Q bind(Q query, Key key, List<Long> boxes) {
        query.setParameter("boxes", boxes);
        if (key.party()) {
            query.setParameter("ktype", key.type());
            query.setParameter("kid", key.id());
        } else {
            query.setParameter("kmail", key.email());
        }
        return query;
    }

    /** A chat's conversations, people first and the newest first; extra: one more HQL condition with its values. */
    private List<InboxThreadEntity> threads(Key key, List<Long> boxes, String extra, Map<String, Object> values, Integer max) {
        if (boxes.isEmpty()) return List.of();
        var query = bind(em.createQuery("select t from InboxThreadEntity t where " + of(key)
                + (extra == null ? "" : " and " + extra) + ANSWER_ORDER, InboxThreadEntity.class), key, boxes);
        values.forEach(query::setParameter);
        if (max != null) query.setMaxResults(max);
        return query.getResultList();
    }

    private List<InboxThreadEntity> threads(Key key, List<Long> boxes) {
        return threads(key, boxes, null, Map.of(), null);
    }

    private List<Long> boxIds(String me) {
        return inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
    }

    /** The party a key names as the directory has it now; one made a moment ago is read again. Null when it is gone. */
    private InboxDirectory.Party party(Key key) {
        InboxDirectory.Party found = directory.party(key.type(), key.id());
        if (found == null) {
            directory.invalidate();
            found = directory.party(key.type(), key.id());
        }
        return found;
    }

    private static <T> T tx(Supplier<T> work) {
        return QuarkusTransaction.requiringNew().call(work::get);
    }

    /** Two people can make a chat's own row in the same moment; the second try reads what the first one stored. */
    private static <T> T txOnce(Supplier<T> work) {
        try {
            return tx(work);
        } catch (RuntimeException first) {
            if (!ThreadStore.uniqueViolation(first)) throw first;
            return tx(work);
        }
    }

    /* ---------------------------------------------------------------- the grouped query */

    /**
     * One chat as the grouped query gives it. newestId: its newest conversation within the scope asked for.
     * Round 9 (be-fast): changedAt, the newest updated_at of its conversations and of its own row (ChatRow.changedAt);
     * pinnedAt, when it was pinned (null: not pinned).
     */
    private record Agg(String key, Instant lastAt, Long newestId, int threads, long unread, boolean starred,
                       LocalDate reminderOn, boolean open, Instant lastInboundAt, Instant archivedAt, Instant changedAt,
                       Instant pinnedAt, boolean withPeople) {
        boolean archived() {
            return archivedAt != null && (lastInboundAt == null || !lastInboundAt.isAfter(archivedAt));
        }

        /**
         * This chat with what its other conversations add to what a chat counts over all of them: unread mail, the
         * conversations, a star, the earliest reminder, the newest change. The newest conversation, "te beantwoorden"
         * and Afgehandeld stay this scope's own, as in its list.
         */
        Agg with(Agg others) {
            LocalDate reminder = reminderOn == null ? others.reminderOn
                    : others.reminderOn == null || reminderOn.isBefore(others.reminderOn) ? reminderOn : others.reminderOn;
            return new Agg(key, lastAt, newestId, threads + others.threads, unread + others.unread, starred || others.starred,
                    reminder, open, lastInboundAt, archivedAt, later(changedAt, others.changedAt), pinnedAt,
                    withPeople || others.withPeople);
        }

        /**
         * This chat with a newer change (changedAcross()), and whether it has a conversation with people in the
         * mailboxes asked (round 9 fix, EE-14: such a chat is a chat with people in every list).
         */
        Agg changedBy(Instant moment, boolean people) {
            Instant newer = later(changedAt, moment);
            return Objects.equals(newer, changedAt) && people == withPeople ? this : new Agg(key, lastAt, newestId, threads,
                    unread, starred, reminderOn, open, lastInboundAt, archivedAt, newer, pinnedAt, people);
        }
    }

    /**
     * Round 9 (be-fast, be-contract.md 5.5): the chats of one page with the newest change over all their conversations
     * in these mailboxes, people and automatic alike. A list asks one scope, but the chat a client keeps on disk holds
     * all of its conversations, so a new automatic mail in a chat with people must move that chat's changedAt too.
     * One statement for the page.
     */
    @SuppressWarnings("unchecked")
    private List<Agg> changedAcross(List<Agg> aggs, List<Long> boxes) {
        if (aggs.isEmpty() || boxes.isEmpty()) return aggs;
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("boxes", boxes);
        params.put("keys", aggs.stream().map(Agg::key).distinct().toList());
        /* Round 9 fix (EE-14): the same pass says which of them have a conversation with people (people_n). */
        String sql = "select x.chat_k, max(x.updated_at), max(x.people_n) from (select " + KEY_SQL + " as chat_k,"
                + " t.updated_at as updated_at, case when t.kind = 'CONVERSATION' then 1 else 0 end as people_n"
                + " from inbox_thread t where t.mailbox_id in (:boxes) and " + InboxThreadEntity.SHOWN_SQL + ") x"
                + " where x.chat_k in (:keys) group by x.chat_k";
        Map<String, Instant> newest = new HashMap<>();
        Set<String> people = new HashSet<>();
        for (Object[] row : (List<Object[]>) query(sql, params).getResultList()) {
            newest.put((String) row[0], instant(row[1]));
            if (row[2] != null && number(row[2]) == 1) people.add((String) row[0]);
        }
        List<Agg> moved = new ArrayList<>(aggs.size());
        for (Agg agg : aggs) moved.add(agg.changedBy(newest.get(agg.key()), people.contains(agg.key())));
        return moved;
    }

    /** The later of two moments; null when both are. */
    private static Instant later(Instant one, Instant other) {
        if (one == null) return other;
        if (other == null) return one;
        return other.isAfter(one) ? other : one;
    }

    /**
     * The conversations of these mailboxes and kinds, grouped per chat (plain SQL: the grouping key is computed, and
     * the newest conversation of a group needs a window). One pass over inbox_thread; the unread mails are counted
     * only for conversations that are unread. partyKind narrows on the chat's party type (UNLINKED: address chats),
     * key on one chat, search marks the chats of which a conversation holds the words (hit_n).
     */
    private static String grouped(Map<String, Object> params, List<Long> boxes, List<String> kinds, String partyKind, Key key,
                                  String search, LocalDate today, boolean newest) {
        return grouped(params, boxes, kinds, partyKind, key, search, today, newest, Map.of());
    }

    private static String grouped(Map<String, Object> params, List<Long> boxes, List<String> kinds, String partyKind, Key key,
                                  String search, LocalDate today, boolean newest, Map<String, ChatDtos.CcActivity> copies) {
        params.put("boxes", boxes);
        params.put("kinds", kinds);
        params.put("today", today);
        /* UX round 3: a conversation moved to Trash or Spam from the chats is in no list and no count. */
        StringBuilder where = new StringBuilder("t.mailbox_id in (:boxes) and t.kind in (:kinds) and " + InboxThreadEntity.SHOWN_SQL)
                .append(kindSql(partyKind, params));
        if (key != null) {
            if (key.party()) {
                where.append(" and t.party_type = :ktype and t.party_id = :kid");
                params.put("ktype", key.type());
                params.put("kid", key.id());
            } else {
                where.append(" and not ").append(LINKED).append(" and lower(t.counterpart_email) = :kmail");
                params.put("kmail", key.email());
            }
        }
        /* Notices fix: only the Meldingen hold INTERNAL conversations; the people's lists do without the look. */
        String copy = kinds.contains(InboxThreadEntity.INTERNAL) ? OWN_COPY : "0";
        return "select x.chat_k as chat_k,"
                + " coalesce(max(case when x.copy_n = 0 then x.last_message_at end), max(x.last_message_at)) as last_at,"
                + " max(case when x.rank_n = 1 then x.id end) as newest_id, count(x.id) as thread_n, sum(x.unread_n) as unread_n,"
                + " max(case when x.starred = true then 1 else 0 end) as star_n,"
                + " min(case when x.state = 'WAITING' then x.follow_up_on end) as remind_on,"
                + " max(case when x.state = 'OPEN' or (x.state = 'WAITING' and x.follow_up_on <= :today) then 1 else 0 end) as open_n,"
                + " max(x.last_inbound_at) as in_at, max(x.hit_n) as hit_n, max(x.updated_at) as changed_at"
                + " from (select t.id as id, t.last_message_at as last_message_at, t.last_inbound_at as last_inbound_at,"
                + " t.starred as starred, t.state as state, t.follow_up_on as follow_up_on, t.updated_at as updated_at, "
                + KEY_SQL + " as chat_k, " + copy + " as copy_n, "
                + (newest ? "row_number() over (partition by " + KEY_SQL + " order by " + copy + ", t.last_message_at desc, t.id desc)" : "0")
                + " as rank_n, case when t.unread = true then (select count(*) from inbox_message m where m.thread_id = t.id"
                + " and m.unread = true and m.direction = 'IN') else 0 end as unread_n, "
                + (search == null ? "0" : "case when " + search + " then 1 else 0 end") + " as hit_n"
                + " from inbox_thread t where " + where + InboxCcActivity.union(params, copies, partyKind) + ") x group by x.chat_k";
    }

    /* Package-visible since the fix round: GET /files narrows by the same kind of chat. */
    static String kindSql(String partyKind, Map<String, Object> params) {
        if (partyKind == null) return "";
        if ("UNLINKED".equals(partyKind)) return " and not " + LINKED;
        params.put("pkind", partyKind);
        return " and t.party_id is not null and t.party_type = :pkind";
    }

    /**
     * The chats of a grouped query with what each has of its own, the newest first. Round 9 (be-fast): also the
     * newest change of its conversations, its own row's updated_at and its pin (aggs() reads them).
     */
    private static String listSql(String grouped, String filters) {
        return "select g.chat_k, g.last_at, g.newest_id, g.thread_n, g.unread_n, g.star_n, g.remind_on, g.open_n, g.in_at,"
                + " c.archived_at, g.changed_at, c.updated_at, c.pinned_at from (" + grouped + ") g"
                + " left join inbox_chat c on c.chat_key = g.chat_k where 1 = 1"
                + filters + " order by g.last_at desc, g.chat_k desc";
    }

    private Query query(String sql, Map<String, Object> params) {
        Query query = em.createNativeQuery(sql);
        params.forEach(query::setParameter);
        return query;
    }

    @SuppressWarnings("unchecked")
    private List<Agg> aggs(String sql, Map<String, Object> params, int max) {
        List<Object[]> rows = query(sql, params).setMaxResults(max).getResultList();
        List<Agg> found = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            found.add(new Agg((String) row[0], instant(row[1]), row[2] == null ? null : number(row[2]), (int) number(row[3]),
                    number(row[4]), number(row[5]) == 1, date(row[6]), number(row[7]) == 1, instant(row[8]), instant(row[9]),
                    later(instant(row[10]), instant(row[11])), instant(row[12]), false));
        }
        return found;
    }

    /**
     * The figures of the chips and the Meldingen row. unread, toAnswer, unreadNotices: since round 7/8. Round 9
     * (be-fast, be-contract.md 5.4): all (filter ALL: not Afgehandeld), starred and archived of the people, all of the
     * Meldingen; each equals the number of rows GET /chats answers in all for that scope and filter.
     */
    record Counts(long unread, long toAnswer, long unreadNotices, long all, long starred, long archived, long noticesAll) {
        static final Counts NONE = new Counts(0, 0, 0, 0, 0, 0, 0);

        ChatFastDtos.ChatCounts dto() {
            return dto(null);
        }

        /** 2026-12-15: with the category figures (null while the capability is off). */
        ChatFastDtos.ChatCounts dto(ChatSortDtos.CategoryCounts categories) {
            return new ChatFastDtos.ChatCounts(new ChatFastDtos.PeopleCounts(all, unread, toAnswer, starred, archived),
                    new ChatFastDtos.NoticeCounts(noticesAll, unreadNotices), categories);
        }
    }

    /**
     * The figures beside the chats' chips: the chats with people that hold unread mail, and the ones that wait on us;
     * then the Meldingen chats that hold unread mail, counted the same way (the Meldingen row, round 8). Round 9: the
     * same two statements also count every filter of the lists (Counts).
     */
    Counts counts(List<Long> boxes, LocalDate today) {
        if (boxes.isEmpty()) return Counts.NONE;
        Map<String, Object> params = new LinkedHashMap<>();
        /* Each column its own name: two nameless ones would both read "coalesce" in the answer. */
        String sql = "select coalesce(sum(case when g.unread_n > 0 then 1 else 0 end), 0) as unread_chats,"
                + " coalesce(sum(case when g.open_n = 1 and not " + ARCHIVED + " then 1 else 0 end), 0) as answer_chats,"
                + " coalesce(sum(case when not " + ARCHIVED + " then 1 else 0 end), 0) as all_chats,"
                + " coalesce(sum(case when g.star_n = 1 then 1 else 0 end), 0) as starred_chats,"
                + " coalesce(sum(case when " + ARCHIVED + " then 1 else 0 end), 0) as archived_chats from ("
                + grouped(params, boxes, PEOPLE, null, null, null, today, false, ccActivity.latest(boxes))
                + ") g left join inbox_chat c on c.chat_key = g.chat_k";
        Object[] row = (Object[]) query(sql, params).getSingleResult();
        /* A statement of its own: the grouping binds its kinds under one name. */
        Map<String, Object> noticeParams = new LinkedHashMap<>();
        String notices = "select coalesce(sum(case when g.unread_n > 0 then 1 else 0 end), 0) as unread_notices,"
                + " coalesce(sum(case when not " + ARCHIVED + " then 1 else 0 end), 0) as all_notices from ("
                + grouped(noticeParams, boxes, NOTIFICATIONS, null, null, null, today, false)
                + ") g left join inbox_chat c on c.chat_key = g.chat_k";
        Object[] noticeRow = (Object[]) query(notices, noticeParams).getSingleResult();
        return new Counts(number(row[0]), number(row[1]), number(noticeRow[0]), number(row[2]), number(row[3]),
                number(row[4]), number(noticeRow[1]));
    }

    /* ---------------------------------------------------------------- rows */

    /**
     * The rows of grouped chats, in their order: one read for the newest conversations, one for their readings, one
     * for the names their people go by (boxes: the mailboxes the caller may see; scope: the list they stand in).
     */
    private List<ChatRow> rows(List<Agg> aggs, List<Long> boxes, String scope) {
        return rows(aggs, boxes, scope, false);
    }

    /** 2026-12-15: withHits, a sales list: each row also names the mail that asked (RowSort.hit). */
    private List<ChatRow> rows(List<Agg> aggs, List<Long> boxes, String scope, boolean withHits) {
        return rows(aggs, boxes, scope, withHits, null, Map.of());
    }

    /** 2026-12-15: view, the board a category list read already (null: read the rows' own). */
    private List<ChatRow> rows(List<Agg> aggs, List<Long> boxes, String scope, boolean withHits, MailBoard.View view,
                               Map<String, ChatDtos.CcActivity> copies) {
        if (aggs.isEmpty()) return List.of();
        List<Long> ids = aggs.stream().map(Agg::newestId).filter(Objects::nonNull).toList();
        /* Round 9 fix (EE-14): a Meldingen row of a chat that also has a conversation with people has the chat's kind
           and name, as the chat when it is opened (row(Key), canSend): a chat with people. Its scope stays the list it
           stands in (review R2/R3: the web's row menu and the rule's toAnswer go by it). The lists' aggregates know it
           from changedAcross (no statement of their own). */
        Set<String> people = new HashSet<>();
        if (SCOPE_NOTIFICATIONS.equals(scope)) for (Agg agg : aggs) if (agg.withPeople()) people.add(agg.key());
        Map<Long, InboxThreadEntity> newest = new HashMap<>();
        if (!ids.isEmpty()) {
            for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>list("id in ?1", ids)) newest.put(thread.id, thread);
        }
        Set<Long> summarised = summarised(newest.values());
        Map<Who, String> known = knownNames(newest.values(), boxes);
        Supplier<ThreadStore.Own> own = ownOnce();
        /* Round 9: what waits in the outbox, asked once for the whole answer. */
        Map<String, OutboxDtos.RowSend> pending = pending(boxes, aggs.stream().map(Agg::key).toList());
        Map<String, ChatSortDtos.RowSort> sorts = sorts(boxes, scope, aggs.stream().map(Agg::key).toList(), withHits, view);
        List<ChatRow> rows = new ArrayList<>(aggs.size());
        for (Agg agg : aggs) {
            InboxThreadEntity thread = agg.newestId() == null ? null : newest.get(agg.newestId());
            var copy = copies.get(agg.key());
            /* A missing real thread disappeared between reads. A Cc-only row has no thread by design.
               Its archive, pin and outbox state were already read with the rest of the page. */
            if (thread != null) {
                rows.add(row(agg, thread, summarised.contains(thread.id), known, scope, people.contains(agg.key()), own,
                        pending.get(agg.key()), sorts.getOrDefault(agg.key(), ChatSortDtos.RowSort.NONE)).withCc(copy));
            } else if (agg.newestId() == null && copy != null) {
                rows.add(emptyRow(Key.parse(agg.key()), copy.orderAt(), agg.archived(), agg.pinnedAt() != null,
                        pending.get(agg.key())).withCc(copy));
            }
        }
        return rows;
    }

    /** 2026-12-15: the rows' tags (MailBoard); none while the capability is off or when they cannot be read. */
    private Map<String, ChatSortDtos.RowSort> sorts(List<Long> boxes, String scope, List<String> keys, boolean withHits,
                                                    MailBoard.View view) {
        if (!board.on() || keys.isEmpty()) return Map.of();
        try {
            return board.sorts(inbox.me(), boxes, SCOPE_PEOPLE.equals(scope) ? PEOPLE : NOTIFICATIONS, keys, withHits, view);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the tags of the rows were not read (%s)", failure.getClass().getSimpleName());
            return Map.of();
        }
    }

    /**
     * Round 9 fix (EE-14): one kind per chat, in every list and in its detail. A chat with a conversation with people
     * (kind CONVERSATION) in these mailboxes is a chat with people wherever it is listed: its detail (row(Key)) reads it
     * among the people and lets it be answered (canSend). Its Meldingen row says so too (kind CONVERSATION and the
     * person's name; scope stays notifications, the list that row stands in; the lists learn it in changedAcross), and
     * a search hit in one of its automatic mails says scope people (the chat it opens). Of these keys, the ones with
     * such a conversation; one statement (for the hits of a search).
     */
    @SuppressWarnings("unchecked")
    private Set<String> withPeople(Collection<String> keys, List<Long> boxes) {
        if (keys == null || keys.isEmpty() || boxes == null || boxes.isEmpty()) return Set.of();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("boxes", boxes);
        params.put("keys", keys.stream().distinct().toList());
        params.put("people", InboxThreadEntity.CONVERSATION);
        String sql = "select distinct x.chat_k from (select " + KEY_SQL + " as chat_k from inbox_thread t"
                + " where t.mailbox_id in (:boxes) and t.kind = :people and " + InboxThreadEntity.SHOWN_SQL + ") x where x.chat_k in (:keys)";
        Set<String> found = new HashSet<>();
        for (Object row : query(sql, params).getResultList()) {
            found.add((String) (row instanceof Object[] array ? array[0] : row));
        }
        return found;
    }

    /** ChatSend.rows: the outbox part of each row asked for, by key; nothing when it fails (logged). */
    private Map<String, OutboxDtos.RowSend> pending(List<Long> boxes, List<String> keys) {
        try {
            Map<String, OutboxDtos.RowSend> found = chatSend.rows(boxes, keys);
            return found == null ? Map.of() : found;
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the outbox part of the rows failed (%s); left out", failure.getClass().getSimpleName());
            return Map.of();
        }
    }

    /**
     * ChatClean.preview: a row's second line and its kind (newest null: a chat nobody wrote in yet). When it fails
     * (logged) the round-8 line without a kind, which hides nothing.
     */
    private ChatCleanDtos.RowPreview rowPreview(InboxThreadEntity newest, String summary, String language) {
        try {
            ChatCleanDtos.RowPreview found = chatClean.preview(newest, summary, language);
            if (found != null && found.text() != null) return found;
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the row's preview failed (%s); the plain line is shown", failure.getClass().getSimpleName());
        }
        return new ChatCleanDtos.RowPreview(newest == null ? "" : preview(summary, newest.subject, newest.snippet), null);
    }

    /** Our own addresses (ThreadStore.own()), read at most once per answer and only when an automatic sender is named. */
    private Supplier<ThreadStore.Own> ownOnce() {
        ThreadStore.Own[] read = new ThreadStore.Own[1];
        return () -> {
            if (read[0] == null) read[0] = store.own();
            return read[0];
        };
    }

    /** A person in a chat: the chat's key and the address (lower case). */
    private record Who(String key, String email) {}

    /** A person's name as a conversation has it: blank, the bare address or "(onbekend)" is no name. */
    private static boolean named(String name, String email) {
        if (name == null || name.isBlank()) return false;
        String value = name.strip();
        return !value.equalsIgnoreCase(email == null ? "" : email.strip()) && !"(onbekend)".equals(value);
    }

    /**
     * For the conversations among these that have only an address for their person (a new subject we started
     * without a name in To, a From without one), the name of the newest conversation of the same chat with the same
     * address that has one, in the mailboxes the caller may see. A chat so keeps the name it knows for someone,
     * whoever wrote last.
     */
    private Map<Who, String> knownNames(Collection<InboxThreadEntity> threads, List<Long> boxes) {
        Map<Who, String> found = new HashMap<>();
        Set<Who> wanted = new HashSet<>();
        Set<String> addresses = new HashSet<>();
        for (InboxThreadEntity thread : threads) {
            String email = thread.counterpartEmail == null ? "" : thread.counterpartEmail.toLowerCase(Locale.ROOT);
            if (email.isEmpty() || named(thread.counterpartName, email)) continue;
            wanted.add(new Who(Key.of(thread).text(), email));
            addresses.add(email);
        }
        if (wanted.isEmpty() || boxes.isEmpty()) return found;
        Map<Who, Instant> when = new HashMap<>();
        for (Object[] row : em.createQuery("select t.partyType, t.partyId, t.counterpartEmail, t.counterpartName, max(t.lastMessageAt)"
                        + " from InboxThreadEntity t where t.mailboxId in :boxes and lower(t.counterpartEmail) in :addresses"
                        + " group by t.partyType, t.partyId, t.counterpartEmail, t.counterpartName", Object[].class)
                .setParameter("boxes", boxes).setParameter("addresses", List.copyOf(addresses)).getResultList()) {
            String email = ((String) row[2]).toLowerCase(Locale.ROOT);
            String name = (String) row[3];
            Who who = new Who(Key.of((String) row[0], (Long) row[1], email).text(), email);
            Instant at = (Instant) row[4];
            if (!wanted.contains(who) || !named(name, email)) continue;
            Instant before = when.get(who);
            if (before == null || at.isAfter(before)) {
                when.put(who, at);
                found.put(who, name.strip());
            }
        }
        return found;
    }

    /**
     * Who a chat's newest conversation is with: its person's name; when it gives only an address, the name the chat
     * knows for that address (knownNames()), else for the relation's own address its contact person, else the address.
     */
    private static String person(InboxThreadEntity newest, InboxDirectory.Party party, Map<Who, String> known) {
        String email = newest.counterpartEmail == null ? "" : newest.counterpartEmail;
        if (named(newest.counterpartName, email)) return newest.counterpartName;
        String name = known.get(new Who(Key.of(newest).text(), email.toLowerCase(Locale.ROOT)));
        if (name != null) return name;
        if (party != null && party.contact() != null && !party.contact().isBlank() && email.equalsIgnoreCase(party.email())) {
            return party.contact().strip();
        }
        return email.isBlank() ? "(onbekend)" : email;
    }

    /**
     * The conversations whose automatic reading may stand in a row: it is of their newest mail, and that mail came
     * from the other side. A reading of an older mail says nothing about what the row shows.
     */
    private Set<Long> summarised(Collection<InboxThreadEntity> threads) {
        Map<Long, InboxThreadEntity> byMail = new HashMap<>();
        for (InboxThreadEntity thread : threads) {
            if (thread.aiMessageId != null && thread.aiSummary != null && !thread.aiSummary.isBlank()
                    && InboxMessageEntity.IN.equals(thread.lastDirection)) byMail.put(thread.aiMessageId, thread);
        }
        Set<Long> found = new HashSet<>();
        if (byMail.isEmpty()) return found;
        for (Object[] row : em.createQuery(
                        "select m.id, m.threadId, m.sentAt, m.direction from InboxMessageEntity m where m.id in :ids", Object[].class)
                .setParameter("ids", List.copyOf(byMail.keySet())).getResultList()) {
            InboxThreadEntity thread = byMail.get((Long) row[0]);
            if (thread.id.equals(row[1]) && InboxMessageEntity.IN.equals(row[3]) && thread.lastMessageAt.equals(row[2])) {
                found.add(thread.id);
            }
        }
        return found;
    }

    /**
     * One chat's row. Its reading's line stays out when it only says the subject again (restates()); automatic mail
     * from someone without a relation or a name is named after its sender's domain (brand()).
     */
    private ChatRow row(Agg agg, InboxThreadEntity newest, boolean summarised, Map<Who, String> known, String scope,
                        boolean withPeople, Supplier<ThreadStore.Own> own, OutboxDtos.RowSend pending,
                        ChatSortDtos.RowSort sort) {
        InboxDirectory.Party found = newest.partyType == null || newest.partyId == null ? null
                : directory.party(newest.partyType, newest.partyId);
        String email = newest.counterpartEmail == null ? "" : newest.counterpartEmail;
        String person = person(newest, found, known);
        /* Round 9 fix (EE-14): a chat with people has that kind (and its person's name) in every list, also where
           Meldingen lists it for its automatic mail (withPeople, rows()), as its detail says. scope stays the list the
           row stands in (review R2/R3). */
        String kind = withPeople || SCOPE_PEOPLE.equals(scope) ? InboxThreadEntity.CONVERSATION : newest.kind;
        String name = found != null ? found.name() : automaticName(kind, person, email, own);
        String summary = summarised ? newest.aiSummary.strip() : null;
        if (summary != null && restates(summary, newest.subject)) summary = null;
        boolean archived = agg.archived();
        String language = language(newest, found);
        ChatCleanDtos.RowPreview preview = rowPreview(newest, summary, language);
        /* Round 9 (be-fast): a chat its sender's rule sent "Naar Meldingen" waits on nobody there, also when one of its
           conversations was open before (be-contract.md 8.5; the state is kept, so taking the rule away brings it
           back). Every other row says what it said in round 8 (C2), Meldingen rows included. */
        String scopeRule = scopeRule(agg.key());
        boolean toAnswer = agg.open() && !archived
                && !(SCOPE_NOTIFICATIONS.equals(scope) && SenderRules.NOTIFICATIONS.equals(scopeRule));
        // [] is authoritative, also during backfill or on an older database without category results.
        // A missing list would invite clients to treat words in our own ERP notices as customer enquiries.
        if (InboxThreadEntity.INTERNAL.equals(newest.kind)) sort = ChatSortDtos.RowSort.INTERNAL;
        return new ChatRow(agg.key(), name,
                found == null ? null : new InboxDtos.Party(found.type(), found.id(), found.name()), person, email, kind,
                newest.lastMessageAt, newest.lastDirection, newest.subject, newest.snippet,
                summary, agg.unread(), agg.threads(), toAnswer, archived,
                agg.starred(), newest.hasAttachments, agg.reminderOn(), newest.assignee,
                newest.assignee == null ? null : names.displayNameFor(newest.assignee), language, newest.urgent,
                topic(newest), scope, preview.text(), initials(name), hue(name), preview.kind(), pending,
                new ChatFastDtos.RowFast(agg.changedAt() == null ? newest.updatedAt : agg.changedAt(), agg.pinnedAt() != null,
                        scopeRule, agg.lastInboundAt() == null ? Instant.EPOCH : agg.lastInboundAt()), sort, null);
    }

    /** ChatRow.scopeRule: what someone chose for the sender of an address chat; null for a relation's chat. */
    private String scopeRule(String key) {
        if (key == null || !key.startsWith("e-")) return null;
        try {
            return senderRules.scopeRule(key.substring(2));
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the sender rule of a row was not read (%s)", failure.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * The name of a chat without relation: its person, except that automatic mail (NOTIFICATION) whose person is only
     * the bare address of a sender outside is named after that sender's domain ("nieuws@bloemenvakblad.nl" is
     * Bloemenvakblad). Our own addresses keep the address (own: ThreadStore.own(), asked only here): INTERNAL chats
     * and the ERP's offertes@ or noreply@ would all read Enrosed, and their rows could no longer be told apart.
     */
    private static String automaticName(String kind, String person, String email, Supplier<ThreadStore.Own> own) {
        if (!InboxThreadEntity.NOTIFICATION.equals(kind) || email.isBlank() || !email.equals(person)
                || own.get().contains(email)) return person;
        return brand(email);
    }

    /**
     * What the conversation is about: the rules' topic, else what the automatic reading made of it when that is one
     * of the six topics. The reading's OTHER is no topic.
     */
    private static String topic(InboxThreadEntity thread) {
        if (thread.topic != null && !thread.topic.isBlank()) return thread.topic;
        String category = thread.aiCategory == null ? "" : thread.aiCategory.strip().toUpperCase(Locale.ROOT);
        return InboxInsights.TOPIC_CODES.contains(category) ? category : null;
    }

    /** The language the other side writes in: the automatic reading, else the rules, else the relation's own. */
    private String language(InboxThreadEntity thread, InboxDirectory.Party party) {
        String language = twoLetters(thread.aiLanguage);
        if (language == null) language = twoLetters(thread.language);
        if (language == null && party != null) {
            InboxDirectory.Extra extra = directory.extra(party.key());
            language = extra == null ? null : twoLetters(extra.language());
        }
        return language;
    }

    /** "NL", "nl-BE" and "nl" are nl; a word that is no language code ("Dutch") is nothing. */
    private static String twoLetters(String value) {
        if (value == null) return null;
        Matcher matcher = LANGUAGE.matcher(value.strip());
        return matcher.matches() ? matcher.group(1).toLowerCase(Locale.ROOT) : null;
    }

    /**
     * One chat as a list would show it: among its conversations with people when it has any, else among the others.
     * What it counts (unread mails, conversations, a star, a reminder) is over all of them, as the opened chat shows
     * them all: a chat with people that also holds unread automatic mail still says so, and reading it clears both.
     */
    private ChatRow row(Key key, List<Long> boxes) {
        if (boxes.isEmpty()) return emptyRow(key, boxes);
        LocalDate today = LocalDate.now(InboxService.ZONE);
        Agg people = one(key, boxes, PEOPLE, today);
        Agg others = one(key, boxes, NOTIFICATIONS, today);
        Agg shown = people == null ? others : others == null ? people : people.with(others);
        var copy = ccActivity.latest(boxes).get(key.text());
        if (shown == null) return emptyRow(key, boxes, copy == null ? null : copy.orderAt()).withCc(copy);
        List<ChatRow> rows = rows(List.of(shown), boxes, people != null ? SCOPE_PEOPLE : SCOPE_NOTIFICATIONS);
        return (rows.isEmpty() ? emptyRow(key, boxes) : rows.get(0)).withCc(copy);
    }

    private Agg one(Key key, List<Long> boxes, List<String> kinds, LocalDate today) {
        Map<String, Object> params = new LinkedHashMap<>();
        List<Agg> found = aggs(listSql(grouped(params, boxes, kinds, null, key, null, today, true), ""), params, 1);
        return found.isEmpty() ? null : found.get(0);
    }

    /**
     * A chat nobody wrote in yet (threads = 0): the relation or the address gives the name. An unknown relation is a 404.
     * boxes: the mailboxes the caller may see (round 9: for what may wait in the outbox for this chat).
     */
    private ChatRow emptyRow(Key key, List<Long> boxes) {
        /* Round 9 (be-fast): nothing in it has a moment of its own, so changedAt is "now", as lastMessageAt. */
        return emptyRow(key, boxes, null);
    }

    /**
     * Round 9 (be-fast): at, the moment the row carries as lastMessageAt and changedAt; null is "now" (as round 8).
     * The pinned list hands the moment of the chat's own row, so the list's stamp can stay the same.
     */
    private ChatRow emptyRow(Key key, List<Long> boxes, Instant at) {
        Instant now = at == null ? Instant.now() : at;
        InboxChatEntity kept = InboxChatEntity.findById(key.text());
        return emptyRow(key, now, kept != null && kept.archivedAt != null, kept != null && kept.pinnedAt != null,
                pending(boxes, List.of(key.text())).get(key.text()));
    }

    private ChatRow emptyRow(Key key, Instant now, boolean archived, boolean pinned, OutboxDtos.RowSend pending) {
        ChatFastDtos.RowFast fast = new ChatFastDtos.RowFast(now, pinned, scopeRule(key.text()), null);
        if (!key.party()) {
            String name = key.email().isEmpty() ? "(onbekend)" : key.email();
            ChatCleanDtos.RowPreview preview = rowPreview(null, null, null);
            return new ChatRow(key.text(), name, null, name, key.email(), InboxThreadEntity.CONVERSATION, now,
                    InboxMessageEntity.OUT, "", "", null, 0, 0, false, archived, false, false, null, null, null, null, false, null,
                    SCOPE_PEOPLE, preview.text(), initials(name), hue(name), preview.kind(), pending, fast,
                    ChatSortDtos.RowSort.NONE, null);
        }
        InboxDirectory.Party found = party(key);
        if (found == null) throw new NotFoundException("Deze relatie bestaat niet (meer).");
        String person = found.contact() == null || found.contact().isBlank() ? found.name() : found.contact().strip();
        InboxDirectory.Extra extra = directory.extra(found.key());
        String language = extra == null ? null : twoLetters(extra.language());
        ChatCleanDtos.RowPreview preview = rowPreview(null, null, language);
        return new ChatRow(key.text(), found.name(), new InboxDtos.Party(found.type(), found.id(), found.name()), person,
                found.email() == null ? "" : found.email(), InboxThreadEntity.CONVERSATION, now, InboxMessageEntity.OUT,
                "", "", null, 0, 0, false, archived, false, false, null, null, null,
                language, false, null, SCOPE_PEOPLE, preview.text(), initials(found.name()),
                hue(found.name()), preview.kind(), pending, fast, ChatSortDtos.RowSort.NONE, null);
    }

    /* ---------------------------------------------------------------- the list */

    /**
     * The chats of a scope, the newest first, a page at a time. filter: ALL (not Afgehandeld), UNREAD, TO_ANSWER,
     * ARCHIVED or STARRED; kind: a party type or UNLINKED; q (2+ characters) searches every chat of the scope, also
     * the ones that are Afgehandeld unless another filter than ALL is given, and answers the mails found on the
     * first page. withNotices (round 8; Emre could not find a newsletter): a search among the people also names, on
     * its first page, the Meldingen chats that hold the words, and its mails found come from both lists.
     */
    @Transactional
    public ChatPage list(String scopeText, String filterText, String kindText, Long mailboxId, String q, String cursor,
                         Integer limit, Boolean withNotices) {
        return list(scopeText, filterText, kindText, mailboxId, q, cursor, limit, withNotices, null);
    }

    /**
     * Round 9 (be-fast, be-contract.md 8.2): withPinned=true fills ChatPage.pinned on the first page of the people,
     * filter ALL, without q, kind or mailboxId: the pinned chats that are not Afgehandeld, the oldest pin first. items
     * and its cursor stay as they are (a pinned chat also stands at its own place there).
     */
    @Transactional
    public ChatPage list(String scopeText, String filterText, String kindText, Long mailboxId, String q, String cursor,
                         Integer limit, Boolean withNotices, Boolean withPinned) {
        return list(scopeText, filterText, kindText, mailboxId, q, cursor, limit, withNotices, withPinned, null, null);
    }

    /**
     * UX round (2026-12-10, be-contract.md 13.4): after / before (yyyy-mm-dd, both days in, Brussels) limit the mails
     * found (hits) of a search to that period. The rows, the Meldingen rows and the pinned rows stay as without them; a
     * call without q ignores them. A day that does not parse, or after later than before, is a 400 with a sentence.
     */
    @Transactional
    public ChatPage list(String scopeText, String filterText, String kindText, Long mailboxId, String q, String cursor,
                         Integer limit, Boolean withNotices, Boolean withPinned, String afterText, String beforeText) {
        return list(scopeText, filterText, kindText, mailboxId, q, cursor, limit, withNotices, withPinned, afterText, beforeText, null);
    }

    /**
     * Fix round: direction (IN or OUT) limits the mails found (hits) of a search to what they sent us or what we sent
     * them. With a period or a direction the mails found are read by a query of their own that holds both, so older
     * matching mails are found too (not only those of the newest 2,000 that hold a word).
     */
    @Transactional
    public ChatPage list(String scopeText, String filterText, String kindText, Long mailboxId, String q, String cursor,
                         Integer limit, Boolean withNotices, Boolean withPinned, String afterText, String beforeText,
                         String directionText) {
        return list(scopeText, filterText, kindText, mailboxId, q, cursor, limit, withNotices, withPinned, afterText, beforeText,
                directionText, null, null);
    }

    /**
     * 2026-12-15 (capability "categories", CONTRACT-MAIL.md 3): category narrows the list to the chats with that tag
     * (MailBoard), without the caller's hidden senders; with q it is ignored (a search goes through everything). state
     * done: Verkoopkansen answered in the last 90 days (also Afgehandeld ones), the other categories Afgehandeld (as
     * filter ARCHIVED). Ignored while the capability is off, as an older server would.
     */
    @Transactional
    public ChatPage list(String scopeText, String filterText, String kindText, Long mailboxId, String q, String cursor,
                         Integer limit, Boolean withNotices, Boolean withPinned, String afterText, String beforeText,
                         String directionText, String categoryText, String stateText) {
        String category = categoryText == null || categoryText.isBlank() ? null : categoryText.strip().toLowerCase(Locale.ROOT);
        if (category != null && !MailBoard.CATEGORIES.contains(category)) throw new BadRequestException("Onbekende categorie.");
        String state = stateText == null || stateText.isBlank() ? "open" : stateText.strip().toLowerCase(Locale.ROOT);
        if (!"open".equals(state) && !"done".equals(state)) throw new BadRequestException("Onbekende staat.");
        if (category != null && (!board.on() || Search.of(q) != null)) category = null;
        boolean done = category != null && "done".equals(state);
        if (done && !"sales".equals(category)) filterText = "ARCHIVED";
        String way = null;
        if (directionText != null && !directionText.isBlank()) {
            way = directionText.strip().toUpperCase(Locale.ROOT);
            if (!InboxMessageEntity.IN.equals(way) && !InboxMessageEntity.OUT.equals(way)) throw FileSearchDtos.invalid("Richting is IN of OUT.");
        }
        LocalDate afterDay = FileSearch.day(afterText);
        LocalDate beforeDay = FileSearch.day(beforeText);
        if (afterDay != null && beforeDay != null && afterDay.isAfter(beforeDay)) {
            throw FileSearchDtos.invalid("De begindatum ligt na de einddatum.");
        }
        Instant from = afterDay == null ? null : FileSearch.startOf(afterDay);
        Instant to = beforeDay == null ? null : FileSearch.endOf(beforeDay);
        String me = inbox.me();
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) throw new BadRequestException("Het aantal per pagina moet tussen 1 en 100 liggen.");
        List<String> kinds = scope(scopeText);
        String scope = PEOPLE.equals(kinds) ? SCOPE_PEOPLE : SCOPE_NOTIFICATIONS;
        String filter = InboxService.code(filterText, "ALL");
        if (!FILTERS.contains(filter)) throw new BadRequestException("Onbekende filter.");
        String kind = InboxService.code(kindText, "ALL");
        if (!KINDS.contains(kind)) throw new BadRequestException("Onbekend soort relatie.");
        String partyKind = "ALL".equals(kind) ? null : kind;
        Position position = cursor == null || cursor.isBlank() ? null : Position.decode(cursor);
        List<Long> boxes = boxIds(me);
        if (mailboxId != null) boxes = boxes.stream().filter(mailboxId::equals).toList();
        if (boxes.isEmpty()) return new ChatPage(List.of(), null, List.of(), List.of(), List.of(), null);
        Search search = Search.of(q);
        MailMatch inMails = search == null ? null : mails(boxes, kinds, partyKind, search);

        Map<String, Object> params = new LinkedHashMap<>();
        StringBuilder filters = new StringBuilder();
        switch (filter) {
            case "UNREAD" -> filters.append(" and g.unread_n > 0");
            case "TO_ANSWER" -> filters.append(" and g.open_n = 1 and not ").append(ARCHIVED);
            case "ARCHIVED" -> filters.append(" and ").append(ARCHIVED);
            case "STARRED" -> filters.append(" and g.star_n = 1");
            default -> {
                /* A search goes through every chat, the handled ones too. */
                if (search == null) filters.append(" and not ").append(ARCHIVED);
            }
        }
        if (search != null) filters.append(" and g.hit_n = 1");
        MailBoard.View view = null;
        if (category != null) {
            view = board.view(me, boxes, kinds);
            Set<String> keys = board.keys(view, category, done);
            if (keys.isEmpty()) return new ChatPage(List.of(), null, List.of(), List.of(), List.of(), null);
            /* Verkoopkansen answered: also the Afgehandeld ones. */
            if (done && "sales".equals(category) && "ALL".equals(filter)) {
                String archived = " and not " + ARCHIVED;
                int at = filters.indexOf(archived);
                if (at >= 0) filters.delete(at, at + archived.length());
            }
            filters.append(" and g.chat_k in (:categoryKeys)");
            params.put("categoryKeys", List.copyOf(keys));
        }
        if (position != null) {
            filters.append(" and (g.last_at < :cursorAt or (g.last_at = :cursorAt and g.chat_k < :cursorKey))");
            params.put("cursorAt", position.at());
            params.put("cursorKey", position.tie());
        }
        Map<String, ChatDtos.CcActivity> copies = SCOPE_PEOPLE.equals(scope) && search == null && category == null
                ? ccActivity.latest(boxes) : Map.of();
        String grouped = grouped(params, boxes, kinds, partyKind, null, search == null ? null : searchSql(search, inMails, params),
                LocalDate.now(InboxService.ZONE), true, copies);
        List<Agg> aggs = aggs(listSql(grouped, filters.toString()), params, size + 1);
        boolean more = aggs.size() > size;
        if (more) aggs = aggs.subList(0, size);
        String next = more ? new Position(aggs.get(aggs.size() - 1).lastAt(), aggs.get(aggs.size() - 1).key()).encode() : null;
        boolean narrowedHits = from != null || to != null || way != null;
        List<ChatHit> hits = search != null && position == null
                ? hits(narrowedHits ? hitsIn(boxes, kinds, partyKind, search, from, to, way) : inMails.hits(), boxes, search) : List.of();
        List<ChatRow> notices = List.of();
        if (Boolean.TRUE.equals(withNotices) && search != null && SCOPE_PEOPLE.equals(scope) && position == null) {
            MailMatch inNotices = mails(boxes, NOTIFICATIONS, partyKind, search);
            Map<String, Object> noticeParams = new LinkedHashMap<>();
            String noticeGrouped = grouped(noticeParams, boxes, NOTIFICATIONS, partyKind, null,
                    searchSql(search, inNotices, noticeParams), LocalDate.now(InboxService.ZONE), true);
            /* As any search: every chat that holds the words, the handled ones too, whatever filter the people have. */
            notices = rows(changedAcross(aggs(listSql(noticeGrouped, " and g.hit_n = 1"), noticeParams, NOTICES), boxes), boxes,
                    SCOPE_NOTIFICATIONS);
            hits = newestHits(hits, hits(narrowedHits ? hitsIn(boxes, NOTIFICATIONS, partyKind, search, from, to, way) : inNotices.hits(),
                    boxes, search));
        }
        /* Round 9 (be-fast): the pinned chats; the stamp is the resource's (it digests the whole answer). */
        List<ChatRow> pinned = Boolean.TRUE.equals(withPinned) && SCOPE_PEOPLE.equals(scope) && "ALL".equals(filter)
                && search == null && partyKind == null && mailboxId == null && position == null ? pinnedRows(boxes) : List.of();
        /* changedAt over every conversation of each chat, not only this scope's (changedAcross). */
        List<ChatRow> page = rows(changedAcross(aggs, boxes), boxes, scope, "sales".equals(category), view, copies);
        return new ChatPage(page, next, hits, notices, pinned, null);
    }

    /**
     * The pinned chats as rows, the oldest pin first, without the ones that are Afgehandeld. A pinned chat whose
     * conversations stand only in mailboxes the caller does not see is left out (its address is not theirs to see); a
     * pinned chat without any mail at all shows as its empty row, so it can be taken off again, with the moment of its
     * own row (not "now": a list that holds it can still answer 204 to its stamp). A pin whose relation is gone and
     * holds no mail at all is taken off here (it can never show again), so the directory is not read again for it at
     * every list.
     */
    private List<ChatRow> pinnedRows(List<Long> boxes) {
        List<ChatRow> pinned = new ArrayList<>();
        for (InboxChatEntity chat : InboxChatEntity.<InboxChatEntity>list("pinnedAt is not null order by pinnedAt, chatKey")) {
            Key key;
            try {
                key = Key.parse(chat.chatKey);
            } catch (BadRequestException unreadable) {
                continue;
            }
            ChatRow row;
            if (shape(key, boxes).threads() > 0) {
                try {
                    row = row(key, boxes);
                } catch (NotFoundException gone) {
                    continue;
                }
            } else {
                switch (withoutMail(key)) {
                    case HIDDEN -> {
                        continue;
                    }
                    case GONE -> {
                        unpin(chat, Instant.now());
                        LOG.infof("Inbox: the pin of a chat whose relation is gone was taken off");
                        continue;
                    }
                    default -> row = emptyRow(key, boxes, chat.updatedAt).withCc(ccActivity.latest(boxes).get(key.text()));
                }
            }
            if (!row.archived()) pinned.add(row);
        }
        return pinned;
    }

    /** A chat the caller sees no conversation of: someone else's (HIDDEN), anyone's to show empty (EMPTY), or GONE. */
    private enum NoMail { HIDDEN, EMPTY, GONE }

    /**
     * What a chat is that the caller sees no conversation of (the rule of mine(), as a question): HIDDEN when others
     * have mail in it (a colleague's private mailbox); else EMPTY for an address, or for a relation that exists; GONE
     * for a relation that is gone. The directory as it is kept is asked first; only a relation it does not know is
     * looked up again (made a moment ago?) before it counts as gone.
     */
    private NoMail withoutMail(Key key) {
        long hidden = key.party() ? InboxThreadEntity.count("partyType = ?1 and partyId = ?2", key.type(), key.id())
                : InboxThreadEntity.count("(partyId is null or partyType is null) and lower(counterpartEmail) = ?1", key.email());
        if (hidden > 0) return NoMail.HIDDEN;
        if (!key.party() || directory.party(key.type(), key.id()) != null) return NoMail.EMPTY;
        return party(key) != null ? NoMail.EMPTY : NoMail.GONE;
    }

    private static void unpin(InboxChatEntity chat, Instant now) {
        chat.pinnedAt = null;
        chat.pinnedBy = null;
        chat.updatedAt = now;
    }

    /** The mails found among the people and among the Meldingen as one list: the newest first, each once, twenty at most. */
    private static List<ChatHit> newestHits(List<ChatHit> people, List<ChatHit> notices) {
        Map<Long, ChatHit> byMail = new LinkedHashMap<>();
        for (ChatHit hit : people) byMail.putIfAbsent(hit.messageId(), hit);
        for (ChatHit hit : notices) byMail.putIfAbsent(hit.messageId(), hit);
        return byMail.values().stream()
                .sorted(Comparator.comparing(ChatHit::sentAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Comparator.comparingLong(ChatHit::messageId).reversed()))
                .limit(MAX_HITS).toList();
    }

    private static List<String> scope(String value) {
        String scope = value == null || value.isBlank() ? "people" : value.strip().toLowerCase(Locale.ROOT);
        return switch (scope) {
            case "people" -> PEOPLE;
            case "notifications" -> NOTIFICATIONS;
            default -> throw new BadRequestException("Onbekende lijst.");
        };
    }

    /** Where a page ended: the moment of its last row and what breaks a tie (a chat's key, a mail's id). */
    private record Position(Instant at, String tie) {
        String encode() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString((at + "|" + tie).getBytes(StandardCharsets.UTF_8));
        }

        static Position decode(String value) {
            try {
                String text = new String(Base64.getUrlDecoder().decode(value.strip()), StandardCharsets.UTF_8);
                int bar = text.indexOf('|');
                return new Position(Instant.parse(text.substring(0, bar)), text.substring(bar + 1));
            } catch (RuntimeException invalid) {
                throw new BadRequestException("Ongeldige cursor.");
            }
        }

        long id() {
            try {
                return Long.parseLong(tie);
            } catch (NumberFormatException invalid) {
                throw new BadRequestException("Ongeldige cursor.");
            }
        }
    }

    /* ---------------------------------------------------------------- searching */

    /**
     * What a list is searched for: the typed words, each of which must be found in one and the same conversation
     * (in a mail of it, for the mails found). words are lower case; typed keeps the case, for a database whose
     * lower() only folds ASCII (Greek, É). Package-visible since round 9 (be-fast's search in one chat uses mailSql).
     */
    record Search(List<String> words, List<String> typed, List<List<String>> kin) {
        static Search of(String q) {
            String text = q == null ? "" : q.strip();
            if (text.length() < 2) return null;
            if (text.length() > 200) text = text.substring(0, 200);
            List<String> typed = new ArrayList<>();
            for (String piece : text.split("\\s+")) {
                if (piece.length() >= 2 && typed.size() < MAX_WORDS && !typed.contains(piece)) typed.add(piece);
            }
            if (typed.isEmpty()) typed.add(text);
            List<String> words = typed.stream().map(word -> word.toLowerCase(Locale.ROOT)).toList();
            return new Search(words, List.copyOf(typed), words.stream().map(Search::kinOf).toList());
        }

        boolean cased(int index) {
            return !typed.get(index).equals(words.get(index));
        }

        /** B4: the LIKE patterns of the words that name the same document as this one; empty for any other word. */
        private static List<String> kinOf(String word) {
            for (Map.Entry<Set<String>, List<String>> group : KIN.entrySet()) if (group.getKey().contains(word)) return group.getValue();
            return List.of();
        }

        /** The words and their kin as plain words, for the excerpt around the first match. */
        List<String> seen() {
            List<String> seen = new ArrayList<>(words);
            for (List<String> patterns : kin) {
                for (String pattern : patterns) {
                    String plain = pattern.replace("%", "").strip();
                    if (!seen.contains(plain)) seen.add(plain);
                }
            }
            return seen;
        }
    }

    /**
     * B4 (ai-ontwerp.md 8, CONTRACT-MAIL "Claude" C3): factuur, invoice, facture and rechnung, and offerte, quote, devis
     * and angebot, are found for each other. Each group: its words (as typed, lower case) and the patterns they find.
     * "facture" only where a word starts: "manufacturer" holds it.
     */
    private static final Map<Set<String>, List<String>> KIN = Map.of(
            Set.of("factuur", "facturen", "invoice", "invoices", "facture", "factures", "rechnung", "rechnungen"),
            List.of("%factuur%", "%facturen%", "%invoice%", "facture%", "% facture%", "%rechnung%"),
            Set.of("offerte", "offertes", "quote", "quotes", "quotation", "quotations", "devis", "angebot", "angebote"),
            List.of("%offerte%", "%quote%", "%quotation%", "%devis%", "%angebot%"));

    /** column like the word number index (parameter prefix + index), or like one of its kin (prefix + index + "k" + n). */
    static String likeWord(String column, String prefix, Search search, int index) {
        StringBuilder sql = new StringBuilder(like(column, prefix + index));
        for (int kin = 0; kin < search.kin().get(index).size(); kin++) sql.append(" or ").append(like(column, prefix + index + "k" + kin));
        return sql.toString();
    }

    /** The patterns likeWord names: the word itself (lower case) and its kin. */
    static void bindLower(Search search, int index, String prefix, Map<String, Object> params) {
        params.put(prefix + index, "%" + InboxService.likeEscape(search.words().get(index)) + "%");
        List<String> kin = search.kin().get(index);
        for (int at = 0; at < kin.size(); at++) params.put(prefix + index + "k" + at, kin.get(at));
    }

    private static String like(String column, String parameter) {
        return column + " like :" + parameter + " escape '!'";
    }

    /**
     * A mail (alias m) holds word number index: in its subject, its first words or, for a word of three characters
     * or more, its stored text (a shorter one stands in the text of nearly every mail). Binds the patterns.
     * Package-visible since round 9: native SQL over inbox_message with the alias m (be-fast's search in one chat).
     */
    static String mailSql(Search search, int index, Map<String, Object> params) {
        boolean text = search.words().get(index).length() >= TEXT_WORD;
        bindWord(search, index, params);
        StringBuilder sql = new StringBuilder(likeWord("lower(m.subject)", "w", search, index)).append(" or ")
                .append(likeWord("lower(m.snippet)", "w", search, index));
        if (text) sql.append(" or ").append(likeWord("lower(m.body_text)", "w", search, index));
        /* Round 9 (be-clean C8, be-contract.md 3.8): the earlier mails a mail carries only when one of them is in no
           mailbox here (chain_loose), so a sentence is found once, in the mail that wrote it. */
        if (text) sql.append(" or (m.chain_loose = true and (").append(likeWord("lower(m.quoted_text)", "w", search, index)).append("))");
        if (search.cased(index)) {
            sql.append(" or ").append(like("m.subject", "c" + index)).append(" or ").append(like("m.snippet", "c" + index));
            if (text) sql.append(" or ").append(like("m.body_text", "c" + index));
            if (text) sql.append(" or (m.chain_loose = true and ").append(like("m.quoted_text", "c" + index)).append(')');
        }
        return sql.toString();
    }

    /** The patterns of word number index: w lower case, c as typed when that differs. */
    private static void bindWord(Search search, int index, Map<String, Object> params) {
        bindLower(search, index, "w", params);
        if (search.cased(index)) params.put("c" + index, "%" + InboxService.likeEscape(search.typed().get(index)) + "%");
    }

    /**
     * What a search found in the mails themselves. threads: per word, the conversations of which a mail holds it;
     * hits: up to twenty mails that hold every word, the newest first; at: when it was read.
     */
    private record MailMatch(List<long[]> threads, List<Long> hits, long at) {}

    /**
     * Fix round: the mails that hold every word, written in a period (from inclusive, to exclusive; null: open) and/or
     * in one direction, the newest first, twenty at most; read in one query that holds the period and the direction,
     * so it does not depend on which mails a word scan kept.
     */
    @SuppressWarnings("unchecked")
    private List<Long> hitsIn(List<Long> boxes, List<String> kinds, String partyKind, Search search, Instant from, Instant to,
                              String direction) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("boxes", boxes);
        params.put("kinds", kinds);
        StringBuilder sql = new StringBuilder("select m.id from inbox_message m join inbox_thread t on t.id = m.thread_id"
                + " where t.mailbox_id in (:boxes) and t.kind in (:kinds) and " + InboxThreadEntity.SHOWN_SQL).append(kindSql(partyKind, params));
        if (from != null) {
            sql.append(" and m.sent_at >= :hfrom");
            params.put("hfrom", from);
        }
        if (to != null) {
            sql.append(" and m.sent_at < :hto");
            params.put("hto", to);
        }
        if (direction != null) {
            sql.append(" and m.direction = :hway");
            params.put("hway", direction);
        }
        for (int index = 0; index < search.words().size(); index++) sql.append(" and (").append(mailSql(search, index, params)).append(')');
        sql.append(" order by m.sent_at desc, m.id desc");
        List<Long> ids = new ArrayList<>();
        for (Object id : query(sql.toString(), params).setMaxResults(MAX_HITS).getResultList()) ids.add(number(id));
        return ids;
    }

    private record MailMatchKey(List<Long> boxes, List<String> kinds, String partyKind, List<String> typed) {}

    /**
     * What a search finds in the mails, read once for it: one pass over the stored mails of the scope gives both
     * the conversations each word stands in and the mails found, of the newest MAX_SCANNED mails that hold any of
     * the words (older ones are still found by their conversation's own subject, people and relation). Kept a minute
     * for the same words in the same mailboxes: the list asks again for every page and on every change while a
     * search stays open, and none of those reads every mail again. A mail that came in meanwhile is found once
     * that minute is over.
     */
    @SuppressWarnings("unchecked")
    private MailMatch mails(List<Long> boxes, List<String> kinds, String partyKind, Search search) {
        MailMatchKey key = new MailMatchKey(boxes.stream().sorted().toList(), kinds, partyKind, search.typed());
        long now = System.currentTimeMillis();
        MailMatch kept = searched.get(key);
        if (kept != null && now - kept.at() < FOUND_MILLIS) return kept;
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("boxes", boxes);
        params.put("kinds", kinds);
        int words = search.words().size();
        StringBuilder columns = new StringBuilder();
        StringBuilder flags = new StringBuilder();
        StringBuilder any = new StringBuilder();
        for (int index = 0; index < words; index++) {
            columns.append(", x.f").append(index);
            flags.append(", case when ").append(mailSql(search, index, params)).append(" then 1 else 0 end as f").append(index);
            any.append(index == 0 ? "" : " or ").append("x.f").append(index).append(" = 1");
        }
        /* Each word is tested once per mail, in the inner query; "offset 0 rows" keeps PostgreSQL from folding it
           into the outer one, which would test the words of every mail found a second time. */
        String sql = "select x.id, x.thread_id, x.sent_at" + columns + " from (select m.id as id, m.thread_id as thread_id,"
                + " m.sent_at as sent_at" + flags + " from inbox_message m join inbox_thread t on t.id = m.thread_id"
                + " where t.mailbox_id in (:boxes) and t.kind in (:kinds) and " + InboxThreadEntity.SHOWN_SQL + kindSql(partyKind, params)
                + " offset 0 rows) x"
                + " where " + any + " order by x.sent_at desc, x.id desc";
        List<Set<Long>> threads = new ArrayList<>();
        for (int index = 0; index < words; index++) threads.add(new LinkedHashSet<>());
        List<Long> hits = new ArrayList<>();
        for (Object[] row : (List<Object[]>) query(sql, params).setMaxResults(MAX_SCANNED).getResultList()) {
            boolean every = true;
            for (int index = 0; index < words; index++) {
                if (number(row[3 + index]) == 1) threads.get(index).add(number(row[1]));
                else every = false;
            }
            if (!every) continue;
            if (hits.size() < MAX_HITS) hits.add(number(row[0]));
        }
        MailMatch found = new MailMatch(threads.stream().map(set -> set.stream().mapToLong(Long::longValue).toArray()).toList(),
                List.copyOf(hits), now);
        if (searched.size() >= FOUND_KEPT) searched.values().removeIf(old -> now - old.at() >= FOUND_MILLIS);
        if (searched.size() >= FOUND_KEPT) {
            searched.entrySet().stream().min(Comparator.comparingLong(entry -> entry.getValue().at()))
                    .ifPresent(oldest -> searched.remove(oldest.getKey()));
        }
        searched.put(key, found);
        return found;
    }

    /**
     * A conversation (alias t) holds every word: in its subject or first words, in the person or an address that
     * takes part, in the name, person or address of its relation, or in one of its mails (inMails: what mails() found).
     */
    private String searchSql(Search search, MailMatch inMails, Map<String, Object> params) {
        List<InboxDirectory.Party> parties = directory.all();
        StringBuilder all = new StringBuilder();
        for (int index = 0; index < search.words().size(); index++) {
            String word = search.words().get(index);
            bindWord(search, index, params);
            StringBuilder one = new StringBuilder(likeWord("lower(t.subject)", "w", search, index)).append(" or ")
                    .append(likeWord("lower(t.snippet)", "w", search, index)).append(" or ").append(like("lower(t.counterpart_name)", "w" + index))
                    .append(" or ").append(like("lower(t.counterpart_email)", "w" + index)).append(" or ")
                    .append(like("t.participants", "w" + index));
            if (search.cased(index)) {
                one.append(" or ").append(like("t.subject", "c" + index)).append(" or ").append(like("t.snippet", "c" + index))
                        .append(" or ").append(like("t.counterpart_name", "c" + index));
            }
            Map<String, List<Long>> named = new LinkedHashMap<>();
            int relations = 0;
            for (InboxDirectory.Party party : parties) {
                /* A word half the address book carries says nothing; the list stays within what one statement takes. */
                if (relations >= MAX_NAMED) break;
                if (holds(party.name(), word) || holds(party.contact(), word) || addressFitting(party, word) != null) {
                    named.computeIfAbsent(party.type(), ignored -> new ArrayList<>()).add(party.id());
                    relations++;
                }
            }
            int group = 0;
            for (Map.Entry<String, List<Long>> entry : named.entrySet()) {
                String type = "y" + index + "_" + group;
                String ids = "p" + index + "_" + group++;
                one.append(" or (t.party_type = :").append(type).append(" and t.party_id in (:").append(ids).append("))");
                params.put(type, entry.getKey());
                params.put(ids, entry.getValue());
            }
            long[] threads = inMails.threads().get(index);
            if (threads.length > 0) {
                one.append(" or t.id in (:m").append(index).append(')');
                params.put("m" + index, java.util.Arrays.stream(threads).boxed().toList());
            }
            if (index > 0) all.append(" and ");
            all.append('(').append(one).append(')');
        }
        return all.toString();
    }

    private static boolean holds(String value, String word) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(word);
    }

    /**
     * Of a party's addresses (lower case) that hold a word, the one that fits it best: the very address, else one a
     * part of which starts with it, else the first that holds it; null when none does. Every address counts, a
     * customer's website logins and the remembered ones too.
     */
    private String addressFitting(InboxDirectory.Party party, String word) {
        List<String> addresses = directory.addressesOf(party.key());
        if (addresses.contains(word)) return word;
        String best = null;
        int bestFit = FIT_NONE;
        for (String address : addresses) {
            int fits = fit(address, word);
            if (fits < bestFit) {
                best = address;
                bestFit = fits;
            }
        }
        return best;
    }

    /**
     * FIT_WORD when the text starts with the typed text or one of its words does ("ines" in "Ines De Backer" and in
     * "ines@bloemen.be"), FIT_INSIDE when it holds it only inside a word ("ines" in "business"), else FIT_NONE.
     */
    private static int fit(String value, String typed) {
        if (value == null || typed.isEmpty()) return FIT_NONE;
        String text = value.toLowerCase(Locale.ROOT);
        int at = text.indexOf(typed);
        if (at < 0) return FIT_NONE;
        if (!Character.isLetterOrDigit(typed.charAt(0))) return FIT_WORD;
        for (; at >= 0; at = text.indexOf(typed, at + 1)) {
            if (at == 0 || !Character.isLetterOrDigit(text.charAt(at - 1))) return FIT_WORD;
        }
        return FIT_INSIDE;
    }

    /**
     * The mails a search found (mails()), as the list shows them under the chats, with the words around the first
     * match; each says which list its chat stands in (scope).
     */
    private List<ChatHit> hits(List<Long> ids, List<Long> boxes, Search search) {
        if (ids.isEmpty()) return List.of();
        /* The text itself is read through the entity's own mapping: a text column is not the same thing on both databases. */
        Map<Long, Object[]> mails = new HashMap<>();
        Set<Long> threadIds = new HashSet<>();
        for (Object[] row : em.createQuery("select m.id, m.threadId, m.subject, m.snippet, m.bodyText, m.sentAt, m.direction,"
                        + " m.quotedText, m.chainLoose from InboxMessageEntity m where m.id in :ids and m.mailboxId in :boxes",
                        Object[].class)
                .setParameter("ids", ids).setParameter("boxes", boxes).getResultList()) {
            mails.put((Long) row[0], row);
            threadIds.add((Long) row[1]);
        }
        if (threadIds.isEmpty()) return List.of();
        Map<Long, InboxThreadEntity> threadsById = new HashMap<>();
        for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>list("id in ?1", List.copyOf(threadIds))) {
            threadsById.put(thread.id, thread);
        }
        Map<Who, String> known = knownNames(threadsById.values(), boxes);
        Supplier<ThreadStore.Own> own = ownOnce();
        /* Round 9 fix (EE-14): a hit in an automatic mail of a chat that also has a conversation with people names the
           list that chat stands in (the people), as its row and its detail do. */
        Set<String> people = withPeople(threadsById.values().stream()
                .filter(thread -> !InboxThreadEntity.CONVERSATION.equals(thread.kind))
                .map(thread -> Key.of(thread).text()).toList(), boxes);
        List<ChatHit> hits = new ArrayList<>();
        for (Long id : ids) {
            Object[] mail = mails.get(id);
            InboxThreadEntity thread = mail == null ? null : threadsById.get((Long) mail[1]);
            /* Gone since the search read it (a sync removed it): simply not shown. */
            if (thread == null) continue;
            InboxDirectory.Party party = thread.partyType == null || thread.partyId == null ? null
                    : directory.party(thread.partyType, thread.partyId);
            /* The chat as it is now: its key and its name follow a link made since the search read the mails. */
            String key = Key.of(thread).text();
            boolean withPeople = InboxThreadEntity.CONVERSATION.equals(thread.kind) || people.contains(key);
            String kind = withPeople ? InboxThreadEntity.CONVERSATION : thread.kind;
            String name = party != null ? party.name() : automaticName(kind, person(thread, null, known),
                    thread.counterpartEmail == null ? "" : thread.counterpartEmail, own);
            String subject = mail[2] == null || ((String) mail[2]).isBlank() ? thread.subject : ((String) mail[2]).strip();
            /* Round 9 (be-clean C8): a word found only in an earlier mail the app does not have shows from there. */
            String text = (String) mail[4];
            String quoted = (String) mail[7];
            List<String> seen = search.seen();
            if (Boolean.TRUE.equals(mail[8]) && quoted != null && holding(quoted, seen) > holding(text, seen)) {
                text = quoted;
            }
            hits.add(new ChatHit(id, key, name, subject,
                    excerpt(text, (String) mail[3], seen), (Instant) mail[5], (String) mail[6],
                    withPeople ? SCOPE_PEOPLE : SCOPE_NOTIFICATIONS));
        }
        return hits;
    }

    /**
     * UX round (2026-12-10, GET /files): the name the chat of each of these conversations has, by conversation id, as a
     * mail found by a search names it (hits()): the relation's name, else the person, an automatic sender's brand. Read
     * in the caller's transaction; boxes: the mailboxes the caller sees.
     */
    Map<Long, String> chatNames(Collection<InboxThreadEntity> threads, List<Long> boxes) {
        Map<Long, String> names = new HashMap<>();
        if (threads.isEmpty()) return names;
        Map<Who, String> known = knownNames(threads, boxes);
        Supplier<ThreadStore.Own> own = ownOnce();
        Set<String> people = withPeople(threads.stream().filter(thread -> !InboxThreadEntity.CONVERSATION.equals(thread.kind))
                .map(thread -> Key.of(thread).text()).distinct().toList(), boxes);
        for (InboxThreadEntity thread : threads) {
            InboxDirectory.Party party = thread.partyType == null || thread.partyId == null ? null
                    : directory.party(thread.partyType, thread.partyId);
            String key = Key.of(thread).text();
            String kind = InboxThreadEntity.CONVERSATION.equals(thread.kind) || people.contains(key)
                    ? InboxThreadEntity.CONVERSATION : thread.kind;
            names.put(thread.id, party != null ? party.name() : automaticName(kind, person(thread, null, known),
                    thread.counterpartEmail == null ? "" : thread.counterpartEmail, own));
        }
        return names;
    }

    /** About 120 characters around the first word found in the text, on one line; the start when no word stands in it. */
    static String excerpt(String text, String fallback, List<String> words) {
        String source = text == null || text.isBlank() ? (fallback == null ? "" : fallback) : text;
        int at = -1;
        for (String word : words) {
            int found = indexOf(source, word);
            if (found >= 0 && (at < 0 || found < at)) at = found;
        }
        if (at < 0 && source == text && fallback != null) {
            /* The word stands in the subject or the first words only. */
            for (String word : words) if (indexOf(fallback, word) >= 0) return excerpt(fallback, null, words);
        }
        int from = Math.max(0, (at < 0 ? 0 : at) - EXCERPT_CHARS / 3);
        int to = Math.min(source.length(), from + EXCERPT_CHARS);
        /* A match near the end still shows a full line: the room that is left over goes in front of it. */
        from = Math.max(0, Math.min(from, to - EXCERPT_CHARS));
        /* Whole words where the cut falls inside one. */
        if (from > 0) {
            int space = source.indexOf(' ', from);
            if (space >= 0 && space < (at < 0 ? to : at)) from = space + 1;
        }
        if (to < source.length()) {
            int space = source.lastIndexOf(' ', to);
            if (space > from + EXCERPT_CHARS / 2) to = space;
        }
        String line = ThreadStore.oneLine(source.substring(from, to));
        return (from > 0 ? "… " : "") + line + (to < source.length() ? " …" : "");
    }

    /** How many of the words a text holds, whatever the case (round 9, hits: the excerpt comes from where most stand). */
    private static int holding(String text, List<String> words) {
        if (text == null || text.isEmpty()) return 0;
        int count = 0;
        for (String word : words) if (indexOf(text, word) >= 0) count++;
        return count;
    }

    /** Where a word stands in a text, whatever the case; the positions are those of the text itself. */
    private static int indexOf(String text, String word) {
        if (word.isEmpty()) return -1;
        for (int index = 0; index + word.length() <= text.length(); index++) {
            if (text.regionMatches(true, index, word, 0, word.length())) return index;
        }
        return -1;
    }

    /* ---------------------------------------------------------------- the detail */

    /**
     * A mail without its body: what a chat's page is made of. mailSubject: its own subject line (null when it had none).
     * Package-visible since round 9: ChatClean.messages reads the page through it.
     */
    record Shell(long id, long threadId, long mailboxId, String direction, String fromName, String fromEmail,
                 String toJson, String ccJson, Instant sentAt, String snippet, boolean unread, boolean hasQuote,
                 boolean hasAttachments, Instant bodyFetchedAt, String sentBy, Long erpDocumentId, String translation,
                 String summary, String mailSubject) {
        static Shell of(Object[] row) {
            return new Shell((Long) row[0], (Long) row[1], (Long) row[2], (String) row[3], (String) row[4], (String) row[5],
                    (String) row[6], (String) row[7], (Instant) row[8], (String) row[9], (Boolean) row[10], (Boolean) row[11],
                    (Boolean) row[12], (Instant) row[13], (String) row[14], (Long) row[15], (String) row[16], (String) row[17],
                    (String) row[18]);
        }
    }

    /** Where a chat's conversations sit: how many the caller sees, whether one is with people, and in which mailboxes. */
    private record Shape(long threads, boolean people, Set<Long> mailboxes) {}

    private Shape shape(Key key, List<Long> boxes) {
        long threads = 0;
        boolean people = false;
        Set<Long> mailboxes = new LinkedHashSet<>();
        if (boxes.isEmpty()) return new Shape(threads, people, mailboxes);
        for (Object[] row : bind(em.createQuery("select t.mailboxId, count(t), sum(case when t.kind = 'CONVERSATION' then 1 else 0 end)"
                + " from InboxThreadEntity t where " + of(key) + " group by t.mailboxId", Object[].class), key, boxes).getResultList()) {
            mailboxes.add((Long) row[0]);
            threads += number(row[1]);
            if (row[2] != null && number(row[2]) > 0) people = true;
        }
        return new Shape(threads, people, mailboxes);
    }

    /**
     * A chat with a page of its mails, oldest first: the newest ones, or (before) the page before a cursor. through:
     * the first page reaches back to that mail. The mails are shells; the newest twelve whose body is stored bring
     * it along. A chat nobody wrote in yet answers an empty page, so a new chat opens before its first mail.
     */
    @Transactional
    public ChatDetail detail(String keyText, String before, Long through, Integer limit) {
        return detail(keyText, before, through, limit, null, true, false, null);
    }

    /**
     * Round 9 (be-fast, be-contract.md 5.1): bodies, how many of the page's newest mails with a stored body bring it
     * along (0..100, default 12; never more than 12 while html is on); html false leaves bodyHtml out of every mail
     * (hasHtml says whether there is one); files true lists the attachments of every mail whose body is stored, shells
     * too; thread keeps the page to that one conversation of the chat (any other is a 400).
     */
    @Transactional
    public ChatDetail detail(String keyText, String before, Long through, Integer limit, Integer bodiesAsked, boolean html,
                             boolean files, Long thread) {
        String me = inbox.me();
        Key key = Key.parse(keyText);
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) throw new BadRequestException("Het aantal per pagina moet tussen 1 en 100 liggen.");
        int bodyCount = bodiesAsked == null ? BODIES : bodiesAsked;
        if (bodyCount < 0 || bodyCount > MAX_LIMIT) throw new BadRequestException("Het aantal berichten met tekst moet tussen 0 en 100 liggen.");
        if (html) bodyCount = Math.min(bodyCount, BODIES);
        boolean first = before == null || before.isBlank();
        Position cursor = first ? null : Position.decode(before);
        List<InboxMailboxEntity> visible = inbox.visibleMailboxes(me);
        Map<Long, InboxMailboxEntity> boxById = new LinkedHashMap<>();
        for (InboxMailboxEntity box : visible) boxById.put(box.id, box);
        List<Long> boxes = List.copyOf(boxById.keySet());
        InboxDirectory.Party party = key.party() ? party(key) : null;
        Shape shape = shape(key, boxes);
        if (shape.threads() == 0 && key.party() && party == null) throw new NotFoundException("Deze relatie bestaat niet (meer).");
        if (thread != null && (boxes.isEmpty() || threads(key, boxes, "t.id = :only", Map.of("only", thread), 1).isEmpty())) {
            throw new BadRequestException("Dit gesprek hoort niet bij deze chat.");
        }

        List<Shell> page = new ArrayList<>();
        String olderCursor = null;
        if (shape.threads() > 0) {
            int wanted = first && through != null ? reach(key, boxes, through, size, thread) : size;
            page.addAll(page(key, boxes, cursor, wanted + 1, thread));
            if (page.size() > wanted) {
                page.subList(wanted, page.size()).clear();
                Shell oldest = page.get(page.size() - 1);
                olderCursor = new Position(oldest.sentAt(), String.valueOf(oldest.id())).encode();
            }
        }
        List<Long> withBody = page.stream().filter(shell -> shell.bodyFetchedAt() != null).limit(bodyCount).map(Shell::id).toList();
        List<Long> withFiles = files ? page.stream().filter(shell -> shell.bodyFetchedAt() != null).map(Shell::id).toList() : withBody;
        List<Shell> oldestFirst = new ArrayList<>(page);
        java.util.Collections.reverse(oldestFirst);
        List<ChatMessage> messages = messages(oldestFirst, withBody, boxById, Set.of(), html, withFiles);

        List<Moment> erp = List.of();
        if (party != null && !oldestFirst.isEmpty() && MOMENT_TYPES.contains(party.type())) {
            Instant from = oldestFirst.get(0).sentAt();
            erp = erpMoments(key, boxes, party, olderCursor == null ? from.minus(MOMENT_LEAD) : from, cursor == null ? null : cursor.at());
        } else if (first && shape.threads() == 0 && party != null && InboxDirectory.CUSTOMER.equals(party.type())) {
            // A website request or an older ERP send may predate the first mailbox conversation.
            erp = erpMoments(key, boxes, party, Instant.EPOCH, null);
        }

        /* Where an answer goes, and from which address. */
        ThreadStore.Own own = store.own();
        List<InboxThreadEntity> ordered = threads(key, boxes, null, Map.of(), MAX_SUBJECTS);
        InboxThreadEntity newest = ordered.isEmpty() ? null : ordered.get(0);
        List<ChatSubject> subjects = subjects(ordered, boxById, own);
        List<InboxMailboxEntity> connected = visible.stream().filter(box -> InboxMailboxEntity.CONNECTED.equals(box.status)).toList();
        InboxMailboxEntity answerBox = newest == null ? null : boxById.get(newest.mailboxId);
        /* A chat without mail (or whose mailbox cannot send now) has no mailbox of its own: its first mail leaves
           from where "Mijn afzender" can be sent from. */
        InboxMailboxEntity sendBox = answerBox != null && connected.contains(answerBox) ? answerBox
                : inbox.firstMailbox(connected, me);
        /* The contract: no writing where no mailbox of the chat can send, nor in a chat of automatic mail only. */
        boolean canSend = shape.threads() == 0 ? !connected.isEmpty()
                : shape.people() && connected.stream().anyMatch(box -> shape.mailboxes().contains(box.id));
        String defaultFrom = sendBox == null ? null
                : inbox.defaultSender(sendBox, sendBox == answerBox ? subjects.get(0).from() : null, me);
        InboxChatEntity kept = InboxChatEntity.findById(key.text());

        List<CrmDtos.Note> chatNotes = List.of();
        List<CrmDtos.Task> chatTasks = List.of();
        List<Address> emails = List.of();
        Insight insight = null;
        if (first) {
            chatNotes = notesOf(key, boxes, me);
            chatTasks = tasksOf(key, boxes, me);
            emails = people(key, boxes, party, newest, shape, own);
            if (!key.party() && shape.people()) insight = insight(key, boxes, own);
        }
        String contact = party == null || party.contact() == null || party.contact().isBlank() ? null : party.contact().strip();
        /* Round 9: what of this chat waits in the outbox, on the first page only; stamp stays empty until be-fast. */
        List<OutboxDtos.OutboxItem> outbox = first ? openItems(key, boxes, me) : List.of();
        return new ChatDetail(row(key, boxes), messages, olderCursor, erp, chatNotes, chatTasks, emails, insight,
                newest == null ? null : newest.linkSource, contact, canSend, senders(connected, sendBox), defaultFrom,
                first ? subjects : List.of(), kept != null && kept.autoTranslate, outbox, null);
    }

    /** ChatSend.outbox: the chat's open outbox items; none when it fails (logged; GET /outbox still lists them). */
    private List<OutboxDtos.OutboxItem> openItems(Key key, List<Long> boxes, String me) {
        try {
            List<OutboxDtos.OutboxItem> found = chatSend.outbox(key, boxes, me);
            return found == null ? List.of() : found;
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the outbox of a chat failed (%s); left out", failure.getClass().getSimpleName());
            return List.of();
        }
    }

    /** A page of a chat's mails, the newest first, from before a cursor; thread (round 9): only that conversation. */
    private List<Shell> page(Key key, List<Long> boxes, Position before, int max, Long thread) {
        var query = bind(em.createQuery(SHELL + "m.threadId in (select t.id from InboxThreadEntity t where " + of(key) + ")"
                + (thread == null ? "" : " and m.threadId = :thread")
                + (before == null ? "" : " and (m.sentAt < :at or (m.sentAt = :at and m.id < :mail))")
                + " order by m.sentAt desc, m.id desc", Object[].class), key, boxes);
        if (thread != null) query.setParameter("thread", thread);
        if (before != null) {
            query.setParameter("at", before.at());
            query.setParameter("mail", before.id());
        }
        return query.setMaxResults(max).getResultList().stream().map(Shell::of).toList();
    }

    /**
     * How many mails the first page holds to reach back to one mail and a few before it; the usual page when that mail
     * is not of this chat (or, with thread, of that conversation).
     */
    private int reach(Key key, List<Long> boxes, long through, int size, Long thread) {
        String ofChat = "m.threadId in (select t.id from InboxThreadEntity t where " + of(key) + ")"
                + (thread == null ? "" : " and m.threadId = :thread");
        var at = bind(em.createQuery("select m.sentAt from InboxMessageEntity m where m.id = :mail and " + ofChat,
                Instant.class), key, boxes).setParameter("mail", through);
        if (thread != null) at.setParameter("thread", thread);
        List<Instant> sent = at.getResultList();
        if (sent.isEmpty()) return size;
        var count = bind(em.createQuery("select count(m) from InboxMessageEntity m where " + ofChat
                + " and (m.sentAt > :at or (m.sentAt = :at and m.id >= :mail))", Long.class), key, boxes)
                .setParameter("at", sent.get(0)).setParameter("mail", through);
        if (thread != null) count.setParameter("thread", thread);
        long newer = count.getSingleResult();
        return (int) Math.min(THROUGH_MAX, Math.max(size, newer + THROUGH_LEAD));
    }

    /**
     * Mails as the contract shapes them, in the order given. withBody: the mails whose stored body goes along;
     * unreadable: the mails whose body the mailbox could not give (bodyReady false).
     */
    private List<ChatMessage> messages(List<Shell> shells, Collection<Long> withBody, Map<Long, InboxMailboxEntity> boxById,
                                       Set<Long> unreadable) {
        return messages(shells, withBody, boxById, unreadable, true, withBody);
    }

    /**
     * Round 9 (be-fast): html false reads no bodyHtml, only whether there is one (hasHtml); withFiles: the mails whose
     * attachments are listed (the ones with a body, and with files=1 every mail whose body is stored).
     */
    private List<ChatMessage> messages(List<Shell> shells, Collection<Long> withBody, Map<Long, InboxMailboxEntity> boxById,
                                       Set<Long> unreadable, boolean html, Collection<Long> withFiles) {
        if (shells.isEmpty()) return List.of();
        Map<Long, String> subjects = new HashMap<>();
        for (Object[] row : em.createQuery("select t.id, t.subject from InboxThreadEntity t where t.id in :ids", Object[].class)
                .setParameter("ids", shells.stream().map(Shell::threadId).distinct().toList()).getResultList()) {
            subjects.put((Long) row[0], (String) row[1]);
        }
        Map<Long, Object[]> bodies = new HashMap<>();
        /* hasHtml of the mails whose body goes along; with html off the HTML itself is never read (40 bodies of a
           newsletter would be megabytes). */
        Map<Long, Boolean> hasHtml = new HashMap<>();
        if (!withBody.isEmpty()) {
            List<Long> ids = List.copyOf(withBody);
            String columns = html ? "m.id, m.bodyHtml, m.bodyText, m.quotedText"
                    : "m.id, case when m.bodyHtml is null then false else true end, m.bodyText, m.quotedText";
            for (Object[] row : em.createQuery("select " + columns + ", m.unsubscribeUrl from InboxMessageEntity m"
                    + " where m.id in :ids and m.bodyFetchedAt is not null", Object[].class).setParameter("ids", ids).getResultList()) {
                Long id = (Long) row[0];
                hasHtml.put(id, html ? row[1] != null : Boolean.TRUE.equals(row[1]));
                if (!html) row[1] = null;
                bodies.put(id, row);
            }
        }
        Map<Long, List<Attachment>> files = new HashMap<>();
        Set<Long> listed = new HashSet<>(withBody);
        listed.addAll(withFiles);
        if (!listed.isEmpty()) {
            for (InboxAttachmentEntity attachment : InboxAttachmentEntity.<InboxAttachmentEntity>list("messageId in ?1 order by id",
                    List.copyOf(listed))) {
                files.computeIfAbsent(attachment.messageId, ignored -> new ArrayList<>()).add(Attachment.of(attachment));
            }
        }
        Map<Long, String> numbers = inbox.documentNumbers(shells.stream().map(Shell::erpDocumentId).toList());
        /* Round 9: what the cleaner and the outbox add to each mail (be-clean, be-send); fast and legs are filled below. */
        Map<Long, ChatCleanDtos.MessageClean> cleaned = cleanParts(shells, Set.copyOf(bodies.keySet()),
                List.copyOf(boxById.keySet()));
        Map<Long, OutboxDtos.MessageSend> sent = sendParts(shells.stream().map(Shell::id).toList());
        /* Round 9 (be-legs, 9.1 L6): spansChats, one read when a row of the page has a leg, none otherwise. */
        Map<Long, Boolean> spans = ChatLegs.spans(em, shells.stream().map(Shell::threadId).distinct().toList());
        /* 2026-12-15, B5: bill and asksPrice, from the reads of Betalingen and Verkoopkansen. */
        Map<Long, ChatSortDtos.MessageSort> sorted = sortParts(shells);
        List<ChatMessage> messages = new ArrayList<>(shells.size());
        for (Shell shell : shells) {
            Object[] body = bodies.get(shell.id());
            InboxMailboxEntity mailbox = boxById.get(shell.mailboxId());
            String subject = subjects.getOrDefault(shell.threadId(), ThreadStore.NO_SUBJECT);
            /* A reading's line that only says the subject again (its own, or the conversation's shown above it) stays out. */
            String summary = shell.summary() != null && !shell.summary().isBlank()
                    && (restates(shell.summary(), shell.mailSubject()) || restates(shell.summary(), subject)) ? null : shell.summary();
            messages.add(new ChatMessage(shell.id(), shell.threadId(), subject,
                    shell.mailboxId(), mailbox == null ? "" : mailbox.email, shell.direction(),
                    new Address(shell.fromName(), shell.fromEmail()),
                    InboxService.addresses(MailAddresses.fromJson(json, shell.toJson())),
                    InboxService.addresses(MailAddresses.fromJson(json, shell.ccJson())), shell.sentAt(), shell.snippet(),
                    shell.unread(), body != null, body != null || !unreadable.contains(shell.id()),
                    body == null ? null : (String) body[1], body == null ? null : (String) body[2],
                    body == null ? null : (String) body[3], shell.hasQuote(), shell.hasAttachments(),
                    body != null || (listed.contains(shell.id()) && shell.bodyFetchedAt() != null)
                            ? files.getOrDefault(shell.id(), List.of()) : List.of(),
                    shell.sentBy() == null ? null : names.displayNameFor(shell.sentBy()), shell.erpDocumentId(),
                    shell.erpDocumentId() == null ? null : numbers.get(shell.erpDocumentId()), shell.translation(), summary,
                    body == null || !InboxMessageEntity.IN.equals(shell.direction()) ? null : (String) body[4],
                    cleaned.get(shell.id()), sent.get(shell.id()),
                    new ChatFastDtos.MessageFast(body != null && Boolean.TRUE.equals(hasHtml.get(shell.id()))),
                    Boolean.TRUE.equals(spans.get(shell.threadId())) ? new ChatLegsDtos.MessageLegs(true) : ChatLegsDtos.MessageLegs.NONE,
                    sorted.getOrDefault(shell.id(), ChatSortDtos.MessageSort.NONE)));
        }
        return messages;
    }

    /** MailBoard.messages for a page; nothing when it fails (logged): the mails then say null, as with the capability off. */
    private Map<Long, ChatSortDtos.MessageSort> sortParts(List<Shell> shells) {
        if (!board.on()) return Map.of();
        try {
            String me = inbox.me();
            return board.messages(me, inbox.visibleMailboxes(me).stream().map(box -> box.id).toList(),
                    shells.stream().map(Shell::id).toList());
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the bills and price questions of the mails were not read (%s)", failure.getClass().getSimpleName());
            return Map.of();
        }
    }

    /**
     * ChatClean.messages for a page (withBody: the mails whose stored body goes along in this answer); nothing when it
     * fails (logged): the mails then carry the older fields only, and the clients show bodyText, which hides nothing.
     */
    private Map<Long, ChatCleanDtos.MessageClean> cleanParts(List<Shell> shells, Set<Long> withBody, List<Long> boxes) {
        try {
            Map<Long, ChatCleanDtos.MessageClean> found = chatClean.messages(shells, withBody, boxes);
            return found == null ? Map.of() : found;
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the cleaner's part of the mails failed (%s); left out", failure.getClass().getSimpleName());
            return Map.of();
        }
    }

    /** ChatSend.messages for a page; nothing when it fails (logged). */
    private Map<Long, OutboxDtos.MessageSend> sendParts(List<Long> mailIds) {
        try {
            Map<Long, OutboxDtos.MessageSend> found = chatSend.messages(mailIds);
            return found == null ? Map.of() : found;
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the outbox's part of the mails failed (%s); left out", failure.getClass().getSimpleName());
            return Map.of();
        }
    }

    /**
     * What the ERP did with the chat's party from one moment up to another (null: up to now), oldest first. The pages
     * of a chat join up: an older page runs up to where the page after it starts. Read a few at a time, newest first,
     * until the start of the span, so only what is shown gets priced; never fails the chat itself, and runs in a
     * transaction of its own so that a document that cannot be priced leaves the chat's own reads alone.
     */
    private List<Moment> erpMoments(Key key, List<Long> boxes, InboxDirectory.Party party, Instant from, Instant to) {
        try {
            return tx(() -> {
                List<Moment> found = new ArrayList<>();
                String before = to == null ? null : to.toString();
                for (int round = 0; round < MOMENT_ROUNDS; round++) {
                    MomentPage page = moments.forParty(party.type(), party.id(), before, MOMENT_PAGE);
                    boolean reached = false;
                    for (Moment moment : page.items()) {
                        if (moment.at().isBefore(from)) {
                            reached = true;
                            break;
                        }
                        found.add(moment);
                    }
                    if (reached || page.nextCursor() == null) break;
                    before = page.nextCursor();
                }
                /* A document the ERP sent through a mailbox stands in the chat as the mail itself: no card beside it. */
                List<Long> sent = found.stream().filter(moment -> "SENT".equals(moment.kind()) && moment.documentId() != null)
                        .map(Moment::documentId).distinct().toList();
                if (!sent.isEmpty() && !boxes.isEmpty()) {
                    List<Object[]> mailed = bind(em.createQuery("select m.erpDocumentId, m.sentAt from InboxMessageEntity m"
                            + " where m.erpDocumentId in :documents and m.threadId in (select t.id from InboxThreadEntity t where "
                            + of(key) + ")", Object[].class), key, boxes).setParameter("documents", sent).getResultList();
                    // A later resend must not erase the earlier event when only one copy is available.
                    for (Object[] copy : mailed) {
                        InboxMoments.omitMatchingSend(found, (Long) copy[0], (Instant) copy[1]);
                    }
                }
                found.sort(Comparator.comparing(Moment::at).thenComparing(Moment::key));
                return found;
            });
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: ERP-momenten van een chat niet gelezen (%s)", failure.getClass().getSimpleName());
            return List.of();
        }
    }

    /** The notes of a chat: written in its conversations or on its party; the newest two hundred, oldest first. */
    private List<CrmDtos.Note> notesOf(Key key, List<Long> boxes, String me) {
        String where;
        if (!boxes.isEmpty()) {
            where = (key.party() ? "(n.partyType = :ktype and n.partyId = :kid) or " : "")
                    + "n.threadId in (select t.id from InboxThreadEntity t where " + of(key) + ")";
        } else if (key.party()) {
            where = "n.partyType = :ktype and n.partyId = :kid";
        } else {
            return List.of();
        }
        var query = em.createQuery("select n from InboxNoteEntity n where " + where + " order by n.createdAt desc, n.id desc",
                InboxNoteEntity.class);
        if (!boxes.isEmpty()) {
            bind(query, key, boxes);
        } else {
            query.setParameter("ktype", key.type());
            query.setParameter("kid", key.id());
        }
        List<InboxNoteEntity> rows = new ArrayList<>(query.setMaxResults(MAX_NOTES).getResultList());
        java.util.Collections.reverse(rows);
        return rows.stream().map(row -> notes.dto(row, me)).toList();
    }

    /** The follow-up tasks of a chat, open and done: on its conversations or on its party; the newest hundred, oldest first. */
    private List<CrmDtos.Task> tasksOf(Key key, List<Long> boxes, String me) {
        String where;
        if (!boxes.isEmpty()) {
            where = (key.party() ? "(k.partyType = :ktype and k.partyId = :kid) or " : "")
                    + "k.threadId in (select t.id from InboxThreadEntity t where " + of(key) + ")";
        } else if (key.party()) {
            where = "k.partyType = :ktype and k.partyId = :kid";
        } else {
            return List.of();
        }
        var query = em.createQuery("select k from InboxTaskEntity k where " + where + " order by k.createdAt desc, k.id desc",
                InboxTaskEntity.class);
        if (!boxes.isEmpty()) {
            bind(query, key, boxes);
        } else {
            query.setParameter("ktype", key.type());
            query.setParameter("kid", key.id());
        }
        List<InboxTaskEntity> rows = new ArrayList<>(query.setMaxResults(MAX_TASKS).getResultList());
        java.util.Collections.reverse(rows);
        return tasks.dtos(rows, me);
    }

    /**
     * The people on the other side of a chat. The first is who a new conversation goes to: the chat's address, or
     * the person of a relation's newest conversation (the relation's own address while there is no mail); then
     * whoever wrote, the newest first.
     */
    private List<Address> people(Key key, List<Long> boxes, InboxDirectory.Party party, InboxThreadEntity newest, Shape shape,
                                 ThreadStore.Own own) {
        Map<String, Address> found = new LinkedHashMap<>();
        if (!key.party()) {
            if (!key.email().isEmpty()) {
                String name = newest == null || newest.counterpartName == null || newest.counterpartName.isBlank()
                        || newest.counterpartName.equalsIgnoreCase(key.email()) ? null : newest.counterpartName;
                found.put(key.email(), new Address(name, key.email()));
            }
        } else if (newest != null && newest.counterpartEmail != null && !newest.counterpartEmail.isBlank()
                && !own.contains(newest.counterpartEmail)) {
            String email = newest.counterpartEmail.toLowerCase(Locale.ROOT);
            found.put(email, new Address(newest.counterpartName == null || newest.counterpartName.isBlank()
                    || newest.counterpartName.equalsIgnoreCase(email) ? null : newest.counterpartName, email));
        } else if (party != null && party.email() != null) {
            found.put(party.email(), new Address(party.contact() == null || party.contact().isBlank() ? null : party.contact().strip(),
                    party.email()));
        }
        if (shape.threads() > 0) {
            /* In a chat with people the senders of automatic mail (a ticket system that sat in copy) are left out. */
            for (Object[] row : bind(em.createQuery("select m.fromEmail, max(m.fromName), max(m.sentAt) from InboxMessageEntity m"
                    + " where m.direction = 'IN'" + (shape.people() ? " and m.automated = false" : "")
                    + " and m.threadId in (select t.id from InboxThreadEntity t where " + of(key) + ")"
                    + " group by m.fromEmail order by max(m.sentAt) desc", Object[].class), key, boxes)
                    .setMaxResults(MAX_PEOPLE).getResultList()) {
                String email = row[0] == null ? "" : ((String) row[0]).toLowerCase(Locale.ROOT);
                if (email.isBlank()) continue;
                String name = row[1] == null || ((String) row[1]).isBlank() ? null : ((String) row[1]).strip();
                Address known = found.get(email);
                if (known == null || (known.name() == null && name != null)) found.put(email, new Address(name, email));
            }
        }
        return List.copyOf(found.values());
    }

    /** What the newest mail of a person in an unlinked chat gives away, and who that person resembles. */
    private Insight insight(Key key, List<Long> boxes, ThreadStore.Own own) {
        List<InboxMessageEntity> source = bind(em.createQuery("select m from InboxMessageEntity m where m.direction = 'IN'"
                + " and m.automated = false and m.threadId in (select t.id from InboxThreadEntity t where " + of(key)
                + " and t.kind = 'CONVERSATION') order by m.sentAt desc, m.id desc", InboxMessageEntity.class), key, boxes)
                .setMaxResults(1).getResultList();
        return source.isEmpty() ? null : inbox.insight(source.get(0), true, own);
    }

    /**
     * The conversations an answer can go into (given people first, newest first), each with who an answer goes to by
     * the rule of the old conversation screen, and our address the other side wrote to in its newest incoming mail.
     */
    private List<ChatSubject> subjects(List<InboxThreadEntity> ordered, Map<Long, InboxMailboxEntity> boxById, ThreadStore.Own own) {
        if (ordered.isEmpty()) return List.of();
        record Head(long id, Instant sentAt, InboxService.MailHead mail) {
            boolean after(Head other) {
                return other == null || sentAt.isAfter(other.sentAt) || (sentAt.equals(other.sentAt) && id > other.id);
            }
        }
        Map<Long, Head> newest = new HashMap<>();
        Map<Long, Head> newestIn = new HashMap<>();
        for (Object[] row : em.createQuery("select m.threadId, m.id, m.sentAt, m.direction, m.fromName, m.fromEmail, m.toJson,"
                        + " m.ccJson, m.replyToJson from InboxMessageEntity m where m.threadId in :ids and (m.sentAt ="
                        + " (select max(n.sentAt) from InboxMessageEntity n where n.threadId = m.threadId) or (m.direction = 'IN'"
                        + " and m.sentAt = (select max(i.sentAt) from InboxMessageEntity i where i.threadId = m.threadId"
                        + " and i.direction = 'IN')))", Object[].class)
                .setParameter("ids", ordered.stream().map(thread -> thread.id).toList()).getResultList()) {
            Long threadId = (Long) row[0];
            Head head = new Head((Long) row[1], (Instant) row[2], new InboxService.MailHead((String) row[3], (String) row[4],
                    (String) row[5], (String) row[6], (String) row[7], (String) row[8]));
            if (head.after(newest.get(threadId))) newest.put(threadId, head);
            if (InboxMessageEntity.IN.equals(row[3]) && head.after(newestIn.get(threadId))) newestIn.put(threadId, head);
        }
        List<ChatSubject> subjects = new ArrayList<>(ordered.size());
        for (InboxThreadEntity thread : ordered) {
            Head last = newest.get(thread.id);
            InboxService.Recipients reply = inbox.replyRecipients(thread, last == null ? null : last.mail(), own);
            Head lastIn = newestIn.get(thread.id);
            InboxMailboxEntity mailbox = boxById.get(thread.mailboxId);
            String from = lastIn == null || mailbox == null ? null
                    : inbox.wroteTo(mailbox, lastIn.mail().toJson(), lastIn.mail().ccJson());
            subjects.add(new ChatSubject(thread.id, thread.subject, thread.lastMessageAt, thread.mailboxId, reply.to(), reply.cc(), from));
        }
        return subjects;
    }

    /** Every address the caller may send from, the mailbox an answer leaves from first. */
    private List<ChatSender> senders(List<InboxMailboxEntity> connected, InboxMailboxEntity first) {
        List<ChatSender> senders = new ArrayList<>();
        List<InboxMailboxEntity> ordered = new ArrayList<>(connected);
        if (first != null && ordered.remove(first)) ordered.add(0, first);
        for (InboxMailboxEntity mailbox : ordered) {
            for (InboxSenders.Sender sender : InboxSenders.of(mailbox, json)) {
                senders.add(new ChatSender(mailbox.id, sender.email(), sender.name()));
            }
        }
        return senders;
    }

    /* ---------------------------------------------------------------- bodies */

    /**
     * The mails whole, for up to twelve ids. A conversation whose bodies were never read is read from its mailbox
     * first, at most six conversations a call and never inside a transaction. What still has no body afterwards
     * answers bodyReady false; a mail of a conversation that was not read yet in this call (over the six) answers as
     * the shell it was, to be asked again.
     */
    public ChatBodies bodies(ChatBodiesInput input) {
        return bodies(input, true);
    }

    /** Round 9 (be-fast): html false leaves bodyHtml out of every mail (hasHtml says whether there is one). */
    public ChatBodies bodies(ChatBodiesInput input, boolean html) {
        String me = inbox.me();
        List<Long> ids = input == null || input.ids() == null ? List.of()
                : input.ids().stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return new ChatBodies(List.of());
        if (ids.size() > BODIES) throw new BadRequestException("Vraag hoogstens 12 berichten per keer.");
        record Need(InboxMailboxEntity mailbox, long threadId, String remoteId) {}
        List<Need> needs = new ArrayList<>();
        Set<Long> later = new HashSet<>();
        tx(() -> {
            Map<Long, InboxMailboxEntity> boxById = new HashMap<>();
            for (InboxMailboxEntity box : inbox.visibleMailboxes(me)) boxById.put(box.id, box);
            Map<Long, Long> threadOf = new HashMap<>();
            for (Object[] row : em.createQuery("select m.id, m.threadId, m.mailboxId from InboxMessageEntity m where m.id in :ids"
                    + " and m.bodyFetchedAt is null", Object[].class).setParameter("ids", ids).getResultList()) {
                if (boxById.containsKey((Long) row[2])) threadOf.put((Long) row[0], (Long) row[1]);
            }
            Set<Long> seen = new HashSet<>();
            /* Round 9 (be-legs): the rows of one Gmail conversation (one per correspondent when filed so) are one read;
               a row whose conversation waits for a later call waits too. */
            Map<String, Boolean> conversations = new HashMap<>();
            for (Long id : ids) {
                Long threadId = threadOf.get(id);
                if (threadId == null || !seen.add(threadId)) continue;
                InboxThreadEntity thread = InboxThreadEntity.findById(threadId);
                InboxMailboxEntity mailbox = thread == null ? null : boxById.get(thread.mailboxId);
                if (mailbox == null || !InboxMailboxEntity.CONNECTED.equals(mailbox.status)) continue;
                String conversation = thread.mailboxId + "\n" + thread.remoteId;
                Boolean waits = conversations.get(conversation);
                if (waits != null) {
                    if (waits) later.add(threadId);
                    continue;
                }
                if (needs.size() >= REMOTE_THREADS) {
                    later.add(threadId);
                    conversations.put(conversation, true);
                    continue;
                }
                conversations.put(conversation, false);
                needs.add(new Need(mailbox, threadId, thread.remoteId));
            }
            return null;
        });
        for (Need need : needs) {
            try {
                RemoteMail.Thread remote = providers.of(need.mailbox()).loadThread(need.mailbox(), need.remoteId());
                /* What is read here is looked at in the store's own transaction, as late as can be. */
                if (remote != null) txOnce(() -> store.store(need.mailbox(), keepRead(remote, readHere(need.threadId())), ThreadStore.Origin.OPEN));
            } catch (GmailException failure) {
                if (failure.code() == GmailException.Code.NOT_FOUND) {
                    /* The conversation is gone from the mailbox: gone here too, as when the old screen opened it, with
                       every row it has (round 9, be-legs: one per correspondent when it was filed so). */
                    tx(() -> {
                        ThreadStore.deleteConversationOf(need.threadId());
                        return null;
                    });
                } else {
                    providers.failed(need.mailbox().id, failure);
                    LOG.warnf("Inbox: berichten van gesprek %d niet geladen (%s)", need.threadId(), failure.code());
                }
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: berichten van gesprek %d niet geladen (%s)", need.threadId(), failure.getClass().getSimpleName());
            }
        }
        return tx(() -> {
            Map<Long, InboxMailboxEntity> boxById = new HashMap<>();
            for (InboxMailboxEntity box : inbox.visibleMailboxes(me)) boxById.put(box.id, box);
            List<Shell> shells = shells(ids, boxById.keySet());
            Set<Long> unreadable = new HashSet<>();
            for (Shell shell : shells) {
                if (shell.bodyFetchedAt() == null && !later.contains(shell.threadId())) unreadable.add(shell.id());
            }
            return new ChatBodies(messages(shells, ids, boxById, unreadable, html, ids));
        });
    }

    /** The mails with these ids that sit in mailboxes the caller may see, in the order asked. */
    /**
     * 2026-12-15, categories (MailBillBodies): one conversation read from its mailbox exactly as opening it does (the
     * path of bodies(): read outside a transaction, stored with Origin.OPEN, unread marks kept). False when it failed.
     */
    boolean readConversation(InboxMailboxEntity mailbox, long threadId, String remoteId) {
        try {
            RemoteMail.Thread remote = providers.of(mailbox).loadThread(mailbox, remoteId);
            if (remote != null) txOnce(() -> store.store(mailbox, keepRead(remote, readHere(threadId)), ThreadStore.Origin.OPEN));
            return true;
        } catch (GmailException failure) {
            if (failure.code() == GmailException.Code.NOT_FOUND) {
                tx(() -> {
                    ThreadStore.deleteConversationOf(threadId);
                    return null;
                });
                return true;
            }
            providers.failed(mailbox.id, failure);
            return false;
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private List<Shell> shells(List<Long> ids, Set<Long> boxes) {
        if (ids.isEmpty()) return List.of();
        Map<Long, Shell> found = new HashMap<>();
        for (Object[] row : em.createQuery(SHELL + "m.id in :ids", Object[].class).setParameter("ids", ids).getResultList()) {
            Shell shell = Shell.of(row);
            if (boxes.contains(shell.mailboxId())) found.put(shell.id(), shell);
        }
        List<Shell> ordered = new ArrayList<>();
        for (Long id : ids) if (found.containsKey(id)) ordered.add(found.get(id));
        return ordered;
    }

    /**
     * The mailbox's names of a conversation's mails that are read here. Round 9 (be-legs, 9.1 L3): of every row of its
     * Gmail conversation, since the mailbox hands the conversation over whole.
     */
    private Set<String> readHere(long threadId) {
        return new HashSet<>(em.createQuery("select m.remoteId from InboxMessageEntity m where m.unread = false and m.threadId in"
                + " (select t.id from InboxThreadEntity t, InboxThreadEntity o where o.id = :id and t.mailboxId = o.mailboxId"
                + " and t.remoteId = o.remoteId)", String.class).setParameter("id", threadId).getResultList());
    }

    /**
     * Reading a conversation's bodies never makes a mail unread again that was read here a moment ago: the mailbox
     * may not have heard of it yet (a chat is marked read while its bodies are being asked for). What changed in the
     * mailbox itself still arrives with the sync.
     */
    private static RemoteMail.Thread keepRead(RemoteMail.Thread remote, Set<String> read) {
        if (read.isEmpty() || remote.messages() == null) return remote;
        List<RemoteMail.Message> messages = new ArrayList<>(remote.messages().size());
        boolean changed = false;
        for (RemoteMail.Message message : remote.messages()) {
            if (message.labels() != null && message.labels().contains("UNREAD") && read.contains(message.remoteId())) {
                messages.add(new RemoteMail.Message(message.remoteId(),
                        message.labels().stream().filter(label -> !"UNREAD".equals(label)).toList(), message.snippet(),
                        message.sentAt(), message.headers(), message.body(), message.likelyAttachments()));
                changed = true;
            } else {
                messages.add(message);
            }
        }
        return changed ? new RemoteMail.Thread(remote.remoteId(), messages, remote.complete()) : remote;
    }

    /* ---------------------------------------------------------------- actions */

    /**
     * Read: every unread conversation of the chat, here at once and in the mailboxes one conversation after another
     * (off the request; a failure there undoes nothing here). Unread: the newest conversation in which the other
     * side wrote, on their newest mail, so the chat counts one again (InboxService.markUnread says why only here).
     */
    public ChatRow setRead(ChatReadInput input) {
        if (input == null || input.read() == null) throw new BadRequestException("Geef aan of de chat gelezen is.");
        String me = inbox.me();
        Key key = Key.parse(input.key());
        if (input.read()) {
            inbox.echoRead(tx(() -> {
                if (!Boolean.TRUE.equals(input.handled())) return inbox.markRead(threads(key, boxIds(me), "t.unread = true", Map.of(), null));
                /* The read of Afgehandeld, sent a few seconds after the click: a mail that came in since stays unread. */
                InboxChatEntity chat = InboxChatEntity.findById(key.text(), LockModeType.PESSIMISTIC_WRITE);
                if (chat == null || chat.archivedAt == null) return List.of();
                if (input.undoToken() != null && archiveUndo.current(chat, me, input.undoToken(), Instant.now()) == null) return List.of();
                return inbox.markRead(archiveThreads(key, boxIds(me), "t.unread = true and (t.lastInboundAt is null or t.lastInboundAt <= :mark)",
                        Map.of("mark", chat.archivedAt)));
            }));
        } else {
            Long target = tx(() -> {
                List<Long> boxes = boxIds(me);
                List<InboxThreadEntity> wrote = threads(key, boxes, "t.lastInboundAt is not null", Map.of(), 1);
                if (wrote.isEmpty()) wrote = threads(key, boxes, null, Map.of(), 1);
                return wrote.isEmpty() ? null : wrote.get(0).id;
            });
            if (target != null) inbox.markUnread(target);
        }
        return tx(() -> row(key, boxIds(me)));
    }

    /** A star: on the chat's newest conversation; off: from every conversation that carries one. */
    public ChatRow setStarred(ChatStarInput input) {
        if (input == null || input.starred() == null) throw new BadRequestException("Geef aan of de chat een ster krijgt.");
        String me = inbox.me();
        Key key = Key.parse(input.key());
        List<Long> targets = tx(() -> (input.starred() ? threads(key, boxIds(me), null, Map.of(), 1)
                : threads(key, boxIds(me), "t.starred = true", Map.of(), null)).stream().map(thread -> thread.id).toList());
        for (Long id : targets) inbox.setStarred(id, input.starred());
        return tx(() -> row(key, boxIds(me)));
    }

    /**
     * Afgehandeld: the chat is handled until the other side writes something newer than what it holds now, and its
     * conversations that were open or waiting are done. Undo restores the previous mark of that address, including
     * one for Meldingen. Explicit Terugzetten clears it.
     */
    public ChatArchived setArchived(ChatArchiveInput input) {
        if (input == null || input.archived() == null) throw new BadRequestException("Geef aan of de chat afgehandeld is.");
        String me = inbox.me();
        Key key = Key.parse(input.key());
        ChatArchiveUndo.Snapshot change = txOnce(() -> {
            if (input.archived()) return archive(key, me, input.seenAt());
            restore(key, input, me);
            return null;
        });
        return new ChatArchived(tx(() -> row(key, boxIds(me))), change == null ? List.of() : change.states(),
                change == null ? null : change.token());
    }

    /** Lock only the affected rows in a stable order. No need to compute the subject order for a state change. */
    private List<InboxThreadEntity> archiveThreads(Key key, List<Long> boxes, String condition, Map<String, Object> values) {
        if (boxes.isEmpty()) return List.of();
        var query = bind(em.createQuery("select t from InboxThreadEntity t where " + of(key) + " and " + condition
                + " order by t.id", InboxThreadEntity.class), key, boxes);
        values.forEach(query::setParameter);
        return query.setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
    }

    private ChatArchiveUndo.Snapshot archive(Key key, String me, Instant seen) {
        List<Long> boxes = boxIds(me);
        boolean empty = shape(key, boxes).threads() == 0;
        var copy = empty ? ccActivity.latest(boxes).get(key.text()) : null;
        if (empty && copy == null) throw new NotFoundException("Deze chat bestaat niet (meer).");
        InboxChatEntity chat = InboxChatEntity.findById(key.text(), LockModeType.PESSIMISTIC_WRITE);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        if (chat == null) {
            chat = createChat(key, now);
            em.flush(); // A simultaneous first archive retries via txOnce before touching conversations.
        }
        /* Afgehandeld lasts until the other side writes something newer than what the chat holds now, so the mark is
           the moment of its newest mail from them (of its newest mail when they never wrote), not this click: a mail
           they sent a minute ago that the sync only brings in after the click must still bring the chat back. It is
           also the mailbox's clock on both sides of the comparison. */
        Object[] newest = bind(em.createQuery("select max(t.lastInboundAt), max(t.lastMessageAt) from InboxThreadEntity t where "
                + of(key), Object[].class), key, boxes).getSingleResult();
        Instant mark = newest[0] != null ? (Instant) newest[0] : (Instant) newest[1];
        /* What he saw (seenAt, the newest mail from the other side his screen showed; the start of time when it showed
           none): the mark is never later. A mail from them the sync brought in just before the click, not on his
           screen yet, is newer than the mark, so the chat is back at once; its conversation keeps its state (it waits
           on us), so the undo and the read of Afgehandeld leave it alone. Our own mails never count as seen from them:
           a mail of theirs dated before our reply but synced after the screen showed that reply is still unseen.
           A mark that already stands is never moved back: the chat has one mark for both lists, and what an earlier
           Afgehandeld covered (Meldingen handled before the people chat) stays handled. */
        if (mark == null && copy != null) mark = copy.sentAt();
        if (mark == null) throw new NotFoundException("Deze chat bestaat niet (meer).");
        if (seen != null && newest[0] != null && seen.isBefore(mark)) mark = seen.truncatedTo(ChronoUnit.MICROS);
        if (chat.archivedAt != null && chat.archivedAt.isAfter(mark)) mark = chat.archivedAt;
        String token = UUID.randomUUID().toString();
        String open = "t.state <> 'DONE' and (t.lastInboundAt is null or t.lastInboundAt <= :mark)";
        List<ChatUndo> undo = new ArrayList<>();
        for (InboxThreadEntity thread : archiveThreads(key, boxes, open, Map.of("mark", mark))) {
            undo.add(new ChatUndo(thread.id, thread.state, thread.followUpOn, undo.isEmpty() ? token : null));
            InboxService.applyState(thread, InboxThreadEntity.DONE, null, me, now);
        }
        var change = new ChatArchiveUndo.Snapshot(token, me, now, mark, chat.archivedAt, chat.archivedBy, undo);
        chat.archivedAt = mark;
        chat.archivedBy = me;
        chat.updatedAt = now;
        em.flush();
        archiveUndo.remember(key.text(), change);
        return change;
    }

    private void restore(Key key, ChatArchiveInput input, String me) {
        List<Long> boxes = boxIds(me);
        mine(key, boxes);
        InboxChatEntity chat = InboxChatEntity.findById(key.text(), LockModeType.PESSIMISTIC_WRITE);
        String token = ChatArchiveUndo.token(input);
        var change = archiveUndo.current(chat, me, token, Instant.now());
        if (token != null && change == null) {
            throw new InboxRefusal(410, InboxCodes.UNDO_EXPIRED, "Deze actie kan niet meer ongedaan worden gemaakt.");
        }
        List<ChatUndo> restore = change == null ? input.restore() : change.states();
        List<Long> ids = restore == null ? List.of() : restore.stream().filter(Objects::nonNull).map(ChatUndo::threadId).distinct().toList();
        if (!ids.isEmpty()) {
            Map<Long, InboxThreadEntity> ofChat = new HashMap<>();
            for (InboxThreadEntity thread : archiveThreads(key, boxes, "t.id in :ids", Map.of("ids", ids))) ofChat.put(thread.id, thread);
            for (ChatUndo item : restore) {
                InboxThreadEntity thread = item == null ? null : ofChat.get(item.threadId());
                /* Not of this chat, or it moved on since (a mail came in, someone set it): leave it. */
                if (thread == null || !InboxThreadEntity.DONE.equals(thread.state)) continue;
                if (change != null && (!change.at().equals(thread.stateChangedAt) || !me.equals(thread.stateChangedBy)
                        || (thread.lastInboundAt != null && thread.lastInboundAt.isAfter(change.mark())))) continue;
                String state = InboxService.state(item.state());
                if (!InboxThreadEntity.DONE.equals(state)) InboxService.applyState(thread, state, item.followUpOn(), me);
            }
        }
        if (change == null) {
            back(key);
        } else {
            chat.archivedAt = change.previousAt();
            chat.archivedBy = change.previousBy();
            chat.updatedAt = Instant.now();
        }
        archiveUndo.forget(key.text());
    }

    /** The chat is among the chats again: the mark of Afgehandeld goes. */
    private void back(Key key) {
        InboxChatEntity chat = InboxChatEntity.findById(key.text());
        if (chat == null || chat.archivedAt == null) return;
        chat.archivedAt = null;
        chat.archivedBy = null;
        chat.updatedAt = Instant.now();
    }

    /**
     * "Herinner mij": the conversation an answer goes to waits until that day, and so does every other conversation
     * of the chat that waits on us now, so the chat leaves "te beantwoorden" until then (and is no longer Afgehandeld:
     * it has to come back). No day: the day goes from every conversation that waits. Round 9 (be-fast, decision 14):
     * no day with reopen true makes those conversations open, so the chat is "Te beantwoorden" again.
     */
    public ChatRow setReminder(ChatReminderInput input) {
        if (input == null) throw new BadRequestException("Kies een dag.");
        String me = inbox.me();
        Key key = Key.parse(input.key());
        boolean reopen = Boolean.TRUE.equals(input.reopen());
        tx(() -> {
            List<Long> boxes = boxIds(me);
            if (input.on() == null) {
                boolean opened = false;
                for (InboxThreadEntity thread : threads(key, boxes, "t.state = 'WAITING' and t.followUpOn is not null", Map.of(), null)) {
                    InboxService.applyState(thread, reopen ? InboxThreadEntity.OPEN : InboxThreadEntity.WAITING, null, me);
                    opened |= reopen;
                }
                /* What waited is open again: the chat cannot stay Afgehandeld (in practice it is not; a reminder
                   took it off Afgehandeld when it was set). */
                if (opened) back(key);
                return null;
            }
            List<InboxThreadEntity> answer = threads(key, boxes, null, Map.of(), 1);
            if (answer.isEmpty()) throw new BusinessRuleException("In deze chat staat nog geen bericht.");
            Map<Long, InboxThreadEntity> waiting = new LinkedHashMap<>();
            waiting.put(answer.get(0).id, answer.get(0));
            for (InboxThreadEntity thread : threads(key, boxes, "(t.state = 'OPEN' or (t.state = 'WAITING' and t.followUpOn <= :today))",
                    Map.of("today", LocalDate.now(InboxService.ZONE)), null)) waiting.putIfAbsent(thread.id, thread);
            for (InboxThreadEntity thread : waiting.values()) InboxService.applyState(thread, InboxThreadEntity.WAITING, input.on(), me);
            back(key);
            return null;
        });
        return tx(() -> row(key, boxIds(me)));
    }

    /** Every conversation of the chat that is not done, and its newest, goes to someone (no name: to nobody). */
    public ChatRow assign(ChatAssigneeInput input) {
        if (input == null) throw new BadRequestException("Kies een medewerker.");
        String me = inbox.me();
        Key key = Key.parse(input.key());
        String username = inbox.staffUsername(input.username());
        tx(() -> {
            List<Long> boxes = boxIds(me);
            Map<Long, InboxThreadEntity> targets = new LinkedHashMap<>();
            for (InboxThreadEntity thread : threads(key, boxes, null, Map.of(), 1)) targets.put(thread.id, thread);
            for (InboxThreadEntity thread : threads(key, boxes, "t.state <> 'DONE'", Map.of(), null)) targets.putIfAbsent(thread.id, thread);
            /* One conversation tells the colleague's phone; the others would only repeat it. */
            boolean told = false;
            for (InboxThreadEntity thread : targets.values()) told |= inbox.assign(thread, username, me, !told);
            return null;
        });
        return tx(() -> row(key, boxIds(me)));
    }

    /**
     * Links every conversation of the chat to a relation, by hand. remember: ADDRESS (what an address chat does when
     * nothing is said), DOMAIN or NONE, as on the old conversation screen. Answers the key the chat has from now on.
     * An address chat without any mail the caller sees is linked all the same: saving a contact with that address
     * moved its conversations to the contact a moment ago, and what is left to do is remember the address.
     */
    public ChatKeyAnswer link(ChatPartyInput input) {
        if (input == null || input.type() == null || input.id() == null) throw new BadRequestException("Kies een relatie.");
        String me = inbox.me();
        Key key = Key.parse(input.key());
        String type = InboxService.partyType(input.type());
        String remember = InboxService.code(input.remember(), key.party() ? "NONE" : "ADDRESS");
        if (!Set.of("ADDRESS", "DOMAIN", "NONE").contains(remember)) throw new BadRequestException("Onbekende keuze om te onthouden.");
        return txOnce(() -> {
            List<Long> boxes = boxIds(me);
            InboxDirectory.Party party = inbox.existingParty(type, input.id());
            List<InboxThreadEntity> threads = threads(key, boxes);
            /* A relation chat without mail the caller sees is only a chat while its relation exists. */
            if (threads.isEmpty() && key.party() && party(key) == null) throw new NotFoundException("Deze chat bestaat niet (meer).");
            Set<String> people = new LinkedHashSet<>();
            Long mailboxId = null;
            for (InboxThreadEntity thread : threads) {
                inbox.linkByHand(thread, party);
                people.add(InboxService.personOf(thread));
                if (mailboxId == null) mailboxId = thread.mailboxId;
            }
            /* An address chat is one address, whatever its conversations say (and it may have none yet). */
            if (!key.party()) {
                people.clear();
                people.add(key.email());
            }
            if (!"NONE".equals(remember)) {
                for (String person : people) inbox.remember(person, "DOMAIN".equals(remember), party, me, mailboxId);
            }
            /* Round 9 (be-legs, review F6): parts of a conversation filed per correspondent that now stand in one chat
               become one conversation at once, also when nothing is remembered. */
            inbox.refileLinked(threads);
            Key linked = Key.of(party);
            follow(key, linked);
            return new ChatKeyAnswer(linked.text());
        });
    }

    /**
     * Takes the relation off a chat's conversations by hand, as the old screen's unlink: they stay without one (MANUAL
     * without a party), so neither the address rules nor the automatic reading link them again. Without onlyAi every
     * conversation of the relation chat goes, and what was remembered to bring their people's mail to that relation
     * is forgotten. onlyAi ("Klopt niet" under "Automatisch gekoppeld"): only the conversations the automatic reading
     * linked go, and nothing remembered is forgotten; what a person or the address rules linked stays where it is.
     * Answers the key of the chat that now holds the newest of the conversations that went (normally the sender's
     * address chat); the chat's own key when nothing went. An address chat has no relation to lose.
     */
    public ChatKeyAnswer unlink(ChatUnlinkInput input) {
        if (input == null) throw new BadRequestException("Onbekende chat.");
        String me = inbox.me();
        Key key = Key.parse(input.key());
        boolean onlyAi = Boolean.TRUE.equals(input.onlyAi());
        if (!key.party()) return new ChatKeyAnswer(key.text());
        return txOnce(() -> {
            List<Long> boxes = boxIds(me);
            List<InboxThreadEntity> targets = onlyAi
                    ? threads(key, boxes, "t.linkSource = :automatic", Map.of("automatic", InboxThreadEntity.LINK_AI), null)
                    : threads(key, boxes);
            if (targets.isEmpty()) return new ChatKeyAnswer(key.text());
            InboxThreadEntity newest = null;
            Set<String> people = new LinkedHashSet<>();
            for (InboxThreadEntity thread : targets) {
                inbox.unlinkByHand(thread);
                if (newest == null || thread.lastMessageAt.isAfter(newest.lastMessageAt)
                        || (thread.lastMessageAt.equals(newest.lastMessageAt) && thread.id > newest.id)) newest = thread;
                if (onlyAi) continue;
                if (thread.counterpartEmail != null) people.add(thread.counterpartEmail);
                for (String participant : thread.participants.strip().split(" ")) people.add(participant);
            }
            Key now = Key.of(newest);
            if (!onlyAi) {
                /* Forgetting looks up again every conversation that leaned on what was remembered: these are written
                   first, so they read as unlinked by hand and stay out of it. */
                InboxThreadEntity.flush();
                inbox.forget(people, key.type(), key.id());
                /* "Altijd vertalen" goes along with the whole correspondent, not with a stranger the reading misplaced. */
                follow(key, now);
            }
            return new ChatKeyAnswer(now.text());
        });
    }

    /**
     * "Altijd vertalen" goes along when a chat gets another key (linked, unlinked): it is the same correspondent.
     * Round 9 (be-fast): so does a pin; it moves (the old key is no chat any more), keeping its moment and who set it.
     * And the old key's own row moves (made when it had none): conversations left that chat, which the newest change
     * of the ones that stay would not show (ChatRow.changedAt, be-contract.md 5.5).
     */
    private void follow(Key from, Key to) {
        if (from.text().equals(to.text())) return;
        ChatCategoryResource.move(em, from.text(), to.text());
        Instant now = Instant.now();
        InboxChatEntity old = own(from, now);
        old.updatedAt = now;
        if (!old.autoTranslate && old.pinnedAt == null) return;
        InboxChatEntity chat = own(to, now);
        if (old.autoTranslate && !chat.autoTranslate) {
            chat.autoTranslate = true;
            chat.updatedAt = now;
        }
        if (old.pinnedAt != null) {
            if (chat.pinnedAt == null) {
                chat.pinnedAt = old.pinnedAt;
                chat.pinnedBy = old.pinnedBy;
                chat.updatedAt = now;
            }
            old.pinnedAt = null;
            old.pinnedBy = null;
            old.updatedAt = now;
        }
    }

    /* ---------------------------------------------------------------- round 9: pin and scope (be-fast) */

    /** How many chats can be pinned at once, for the whole team (be-contract.md 8.2). */
    private static final int MAX_PINNED = 3;

    /**
     * Vastmaken (be-contract.md 8.2): for the whole team, like Afgehandeld; at most three chats (a fourth is 409
     * PIN_LIMIT). Taking a pin off a chat that has none answers its row as it is. When the three are taken, a pin
     * nobody sees in the pinned list (its chat is Afgehandeld, or its relation is gone with no mail) yields to the new
     * one. Two pins in the same moment: the pinned rows are locked first and counted after, so the second waits for
     * the first and counts it. A pin whose relation is gone and holds no mail can be taken off (the answer is then the
     * 404 of a gone chat); any other chat follows mine().
     */
    public ChatRow setPinned(ChatFastDtos.ChatPinInput input) {
        if (input == null || input.pinned() == null) throw new BadRequestException("Geef aan of de chat vastgemaakt wordt.");
        String me = inbox.me();
        Key key = Key.parse(input.key());
        txOnce(() -> {
            List<Long> boxes = boxIds(me);
            Instant now = Instant.now();
            InboxChatEntity chat = InboxChatEntity.findById(key.text());
            boolean pinnedNow = chat != null && chat.pinnedAt != null;
            boolean goneOff = !input.pinned() && pinnedNow && shape(key, boxes).threads() == 0 && withoutMail(key) == NoMail.GONE;
            if (!goneOff) mine(key, boxes);
            if (input.pinned()) {
                if (pinnedNow) return null;
                /* Locked in one order (by key), so two pins can never hold the rows the other waits for. */
                InboxChatEntity.find("pinnedAt is not null order by chatKey")
                        .withLock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE).list();
                long others = InboxChatEntity.count("pinnedAt is not null and chatKey <> ?1", key.text());
                if (others >= MAX_PINNED) others -= releaseUnseenPins(key, now);
                if (others >= MAX_PINNED) {
                    throw new InboxRefusal(InboxCodes.PIN_LIMIT, "Er kunnen hoogstens drie chats vastgemaakt worden.");
                }
                chat = own(key, now);
                chat.pinnedAt = now;
                chat.pinnedBy = me;
                chat.updatedAt = now;
            } else if (pinnedNow) {
                unpin(chat, now);
            }
            return null;
        });
        return tx(() -> row(key, boxIds(me)));
    }

    /**
     * The pins nobody sees in the pinned list, taken off so a new pin fits: on a chat that is Afgehandeld (the list
     * leaves it out; its mark against the newest mail from the other side in any mailbox, as ARCHIVED) or whose
     * relation is gone with no mail at all. Answers how many were taken off.
     */
    private int releaseUnseenPins(Key except, Instant now) {
        List<Long> everywhere = em.createQuery("select b.id from InboxMailboxEntity b", Long.class).getResultList();
        int released = 0;
        for (InboxChatEntity chat : InboxChatEntity.<InboxChatEntity>list("pinnedAt is not null and chatKey <> ?1", except.text())) {
            Key key;
            try {
                key = Key.parse(chat.chatKey);
            } catch (BadRequestException unreadable) {
                continue;
            }
            boolean unseen;
            if (chat.archivedAt != null) {
                Instant newestIn = everywhere.isEmpty() ? null : bind(em.createQuery(
                        "select max(t.lastInboundAt) from InboxThreadEntity t where " + of(key), Instant.class), key, everywhere)
                        .getSingleResult();
                unseen = newestIn == null || !newestIn.isAfter(chat.archivedAt);
            } else {
                unseen = withoutMail(key) == NoMail.GONE;
            }
            if (unseen) {
                unpin(chat, now);
                released++;
            }
        }
        return released;
    }

    /**
     * "Naar Meldingen" and "Dit is een persoon" (be-contract.md 8.5): a rule for the sender of an address chat, for the
     * whole team. scope "notifications" (NOTICE: its mail is automatic mail from now on), "people" (PERSON) or null
     * (no rule: the server judges by itself again). In the same transaction the sender's incoming mails get the flag
     * the rule gives (null: judged again from their stored labels and the address), and every conversation those
     * mails stand in is judged again (ThreadStore.kind): the chat moves to Meldingen or back, and the token moves.
     * A relation's chat is always with people (409 LINKED); nothing is hidden, the chat is one tap from back.
     */
    public ChatRow setScope(ChatFastDtos.ChatScopeInput input) {
        if (input == null) throw new BadRequestException("Onbekende chat.");
        String me = inbox.me();
        Key key = Key.parse(input.key());
        if (key.party()) throw new InboxRefusal(InboxCodes.LINKED, "Deze chat hoort bij een relatie.");
        if (key.email().isEmpty()) throw new InboxRefusal(InboxCodes.INVALID, "Deze chat heeft geen adres.");
        String scope = input.scope() == null || input.scope().isBlank() ? null : input.scope().strip().toLowerCase(Locale.ROOT);
        String rule;
        if (scope == null) rule = null;
        else if (SenderRules.NOTIFICATIONS.equals(scope)) rule = InboxSenderRuleEntity.NOTICE;
        else if (SenderRules.PEOPLE.equals(scope)) rule = InboxSenderRuleEntity.PERSON;
        else throw new BadRequestException("Onbekende lijst.");
        try {
            /* The store's judgement (ThreadStore.kind) asks SenderRules, which reads committed rows only: the rule
               stored in this very transaction is told to it for this thread. */
            txOnce(() -> senderRules.storing(key.email(), rule, () -> {
                mine(key, boxIds(me));
                applyRule(key.email(), rule, me);
                return null;
            }));
        } finally {
            /* Committed (or not): the next question reads the table again. */
            senderRules.changed();
        }
        return tx(() -> row(key, boxIds(me)));
    }

    /**
     * The mails of a conversation without a relation (HQL, alias m): the only ones a sender rule changes. A rule never
     * touches a chat of a relation (be-build.md 8.4): there `automated` keeps what the store judged, so the sender
     * still counts among the relation's people, as a recipient and for Claude's reading.
     */
    private static final String UNLINKED_MAIL = " and m.threadId in (select t.id from InboxThreadEntity t"
            + " where t.partyId is null or t.partyType is null)";

    /**
     * The rule stored (or removed), the sender's mails flagged, their conversations judged again; the address chat's
     * own row moves in every case (also when the sender wrote us nothing yet), so the change token and the row's
     * changedAt tell every screen that its scopeRule changed.
     */
    private void applyRule(String email, String rule, String me) {
        Instant now = Instant.now();
        InboxSenderRuleEntity kept = InboxSenderRuleEntity.findById(email);
        if (rule == null) {
            if (kept != null) kept.delete();
        } else if (kept == null) {
            InboxSenderRuleEntity row = new InboxSenderRuleEntity();
            row.email = email;
            row.rule = rule;
            row.createdBy = me;
            row.createdAt = now;
            row.persist();
        } else if (!rule.equals(kept.rule)) {
            kept.rule = rule;
            kept.createdBy = me;
            kept.createdAt = now;
        }
        own(Key.parse("e-" + email), now).updatedAt = now;
        InboxSenderRuleEntity.flush();
        InboxChatEntity.flush();
        if (rule != null) {
            em.createQuery("update InboxMessageEntity m set m.automated = :value where lower(m.fromEmail) = :email"
                            + " and m.direction = 'IN'" + UNLINKED_MAIL)
                    .setParameter("value", InboxSenderRuleEntity.NOTICE.equals(rule)).setParameter("email", email).executeUpdate();
        } else {
            /* No rule: each mail as the store would judge it, from what is kept of it (labels, the address). */
            List<Long> automated = new ArrayList<>();
            List<Long> person = new ArrayList<>();
            for (Object[] row : em.createQuery("select m.id, m.labels, m.fromEmail from InboxMessageEntity m"
                    + " where lower(m.fromEmail) = :email and m.direction = 'IN'" + UNLINKED_MAIL, Object[].class)
                    .setParameter("email", email).getResultList()) {
                (SenderRules.judged((String) row[1], (String) row[2]) ? automated : person).add((Long) row[0]);
            }
            for (List<Long> chunk : chunks(automated)) {
                em.createQuery("update InboxMessageEntity m set m.automated = true where m.id in :ids")
                        .setParameter("ids", chunk).executeUpdate();
            }
            for (List<Long> chunk : chunks(person)) {
                em.createQuery("update InboxMessageEntity m set m.automated = false where m.id in :ids")
                        .setParameter("ids", chunk).executeUpdate();
            }
        }
        /* 2026-12-15: whether such a mail asks to buy was judged with the old flag; MailSortPass sorts them again. */
        em.createQuery("update InboxMessageEntity m set m.sortV = null where lower(m.fromEmail) = :email and m.direction = 'IN'"
                + UNLINKED_MAIL).setParameter("email", email).executeUpdate();
        /* The bulk updates bypassed the session (everything before them is flushed): what it holds of these mails is
           read again from here on. */
        em.flush();
        em.clear();
        List<Long> threadIds = em.createQuery("select distinct m.threadId from InboxMessageEntity m"
                + " where lower(m.fromEmail) = :email and m.direction = 'IN'" + UNLINKED_MAIL, Long.class)
                .setParameter("email", email).getResultList();
        for (List<Long> chunk : chunks(threadIds)) {
            Map<Long, List<InboxMessageEntity>> byThread = new HashMap<>();
            for (InboxMessageEntity mail : InboxMessageEntity.<InboxMessageEntity>list("threadId in ?1 order by sentAt, id", chunk)) {
                byThread.computeIfAbsent(mail.threadId, ignored -> new ArrayList<>()).add(mail);
            }
            for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>list("id in ?1", chunk)) {
                List<InboxMessageEntity> all = byThread.getOrDefault(thread.id, List.of());
                if (all.isEmpty()) continue;
                String kind = store.kind(thread, all);
                if (!kind.equals(thread.kind)) {
                    thread.kind = kind;
                    store.applyInsights(thread, all, now);
                }
                /* The flags of its mails changed: open screens read the chat again. */
                thread.updatedAt = now;
            }
        }
        /* Round 9 fix (EE-2): this sender's mails whose split does not fit their flag now (CleanStore.splitMisfits: a
           person's mail kept WHOLE as automatic mail, automatic mail taken apart as a person's) are split again. */
        List<Long> misfits = em.createQuery("select m.id from InboxMessageEntity m where lower(m.fromEmail) = :email"
                + " and m.direction = 'IN' and m.bodyFetchedAt is not null"
                + " and ((m.automated = false and m.chainState = :whole) or (m.automated = true and (m.chainState = :none"
                + " or (m.chainState = :split and (m.signatureText is not null or m.footerText is not null)))))"
                + UNLINKED_MAIL, Long.class)
                .setParameter("email", email).setParameter("whole", MailChain.State.WHOLE.name())
                .setParameter("none", MailChain.State.NONE.name()).setParameter("split", MailChain.State.SPLIT.name())
                .getResultList();
        for (List<Long> chunk : chunks(misfits)) cleanPass.splitAgainNow(chunk);
    }

    /** A list in pieces of at most 500 (one "in (...)" each). */
    private static <T> List<List<T>> chunks(List<T> all) {
        List<List<T>> pieces = new ArrayList<>();
        for (int from = 0; from < all.size(); from += 500) pieces.add(all.subList(from, Math.min(all.size(), from + 500)));
        return pieces;
    }

    /** Mails from the other side are shown in Dutch by themselves in this chat, or no longer. */
    public ChatAutoTranslate setAutoTranslate(ChatTranslateInput input) {
        if (input == null || input.on() == null) throw new BadRequestException("Geef aan of deze chat altijd vertaald wordt.");
        String me = inbox.me();
        Key key = Key.parse(input.key());
        return txOnce(() -> {
            mine(key, boxIds(me));
            Instant now = Instant.now();
            InboxChatEntity chat = InboxChatEntity.findById(key.text());
            if (chat == null) {
                if (!input.on()) return new ChatAutoTranslate(false);
                chat = own(key, now);
            }
            if (chat.autoTranslate != input.on()) {
                chat.autoTranslate = input.on();
                chat.updatedAt = now;
            }
            return new ChatAutoTranslate(chat.autoTranslate);
        });
    }

    /** What a chat has of its own; made when it is first needed. */
    private static InboxChatEntity own(Key key, Instant now) {
        InboxChatEntity chat = InboxChatEntity.findById(key.text());
        return chat == null ? createChat(key, now) : chat;
    }

    private static InboxChatEntity createChat(Key key, Instant now) {
        InboxChatEntity chat = new InboxChatEntity();
        chat.chatKey = key.text();
        chat.autoTranslate = false;
        chat.updatedAt = now;
        chat.persist();
        return chat;
    }

    /**
     * A chat of which the caller sees no conversation while others do (a colleague's private mailbox) is not theirs
     * to change; a chat without any mail yet is anyone's (a relation must exist).
     */
    private void mine(Key key, List<Long> boxes) {
        if (shape(key, boxes).threads() > 0) return;
        long hidden = key.party() ? InboxThreadEntity.count("partyType = ?1 and partyId = ?2", key.type(), key.id())
                : InboxThreadEntity.count("(partyId is null or partyType is null) and lower(counterpartEmail) = ?1", key.email());
        if (hidden > 0 || (key.party() && party(key) == null)) throw new NotFoundException("Deze chat bestaat niet (meer).");
    }

    /* ---------------------------------------------------------------- sending */

    /**
     * A mail from a chat. With a conversation it is an answer there (subject, In-Reply-To, References and the
     * mailbox's thread as always); without one a new conversation starts: its subject is the first line of the text
     * when none was given, it goes to the chat's address or the person of a relation's newest conversation, and it
     * is linked to the relation at once. The chat in the answer is the one the mail landed in.
     */
    public ChatSendResult send(ChatSendInput input, List<Upload> uploads) {
        if (input == null) throw new BadRequestException("Er ontbreekt een bericht.");
        String me = inbox.me();
        Key key = Key.parse(input.key());
        InboxService.Outcome outcome = input.threadId() != null
                ? inbox.answer(input.threadId(), input.to(), input.cc(), input.body(), uploads, null, null,
                        new InboxService.SenderChoice(input.from()), input.mailLanguage())
                : inbox.startFromChat(tx(() -> start(key, input, me)), uploads, input.mailLanguage());
        return tx(() -> {
            InboxThreadEntity thread = inbox.visibleThread(outcome.threadId(), me);
            Map<Long, InboxMailboxEntity> boxById = new HashMap<>();
            for (InboxMailboxEntity box : inbox.visibleMailboxes(me)) boxById.put(box.id, box);
            List<Shell> added = new ArrayList<>(shells(outcome.messageIds(), boxById.keySet()));
            added.sort(Comparator.comparing(Shell::sentAt).thenComparing(Shell::id));
            return new ChatSendResult(row(Key.of(thread), List.copyOf(boxById.keySet())), thread.id,
                    messages(added, outcome.messageIds(), boxById, Set.of()));
        });
    }

    /** What a new conversation of a chat starts from: who it goes to, from which mailbox, about what, for which relation. */
    private InboxService.ChatStart start(Key key, ChatSendInput input, String me) {
        List<Long> boxes = boxIds(me);
        InboxDirectory.Party party = key.party() ? party(key) : null;
        List<InboxThreadEntity> newest = threads(key, boxes, null, Map.of(), 1);
        if (key.party() && party == null && newest.isEmpty()) throw new NotFoundException("Deze relatie bestaat niet (meer).");
        InboxThreadEntity last = newest.isEmpty() ? null : newest.get(0);
        String usual;
        if (!key.party()) {
            usual = key.email();
        } else if (last != null && last.counterpartEmail != null && !last.counterpartEmail.isBlank()
                && !store.own().contains(last.counterpartEmail)) {
            usual = last.counterpartEmail;
        } else {
            usual = party == null ? null : party.email();
        }
        String wroteTo = null;
        if (last != null) {
            InboxMailboxEntity mailbox = InboxMailboxEntity.findById(last.mailboxId);
            if (mailbox != null) wroteTo = inbox.wroteTo(mailbox, last.id);
        }
        String subject = input.subject() == null || input.subject().isBlank() ? subjectOf(input.body()) : input.subject();
        return new InboxService.ChatStart(input.mailboxId(), last == null ? null : last.mailboxId, input.from(), wroteTo,
                input.to(), usual, input.cc(), subject, input.body(), party);
    }

    /* Round 9 (be-send): what the outbox (InboxOutbox) asks of the chats. New lines only; each answers with the private
       builder above, so an outbox mail is planned and shown exactly as a chat plans and shows one. In the caller's
       transaction. */

    /** What a new conversation of a chat starts from, as send() plans it; an unknown relation is a NotFoundException. */
    InboxService.ChatStart outboxStart(String keyText, ChatSendInput input, String me) {
        return start(Key.parse(keyText), input, me);
    }

    /** A chat's row for the caller (with its pending outbox mark); null when the chat has none any more. */
    ChatRow outboxRow(String keyText, String me) {
        try {
            return row(Key.parse(keyText), boxIds(me));
        } catch (NotFoundException | BadRequestException gone) {
            return null;
        }
    }

    /** One stored mail as a chat shows it, its stored body along; null when the caller may not see it. */
    ChatMessage outboxMessage(long messageId, String me) {
        Map<Long, InboxMailboxEntity> boxById = new HashMap<>();
        for (InboxMailboxEntity box : inbox.visibleMailboxes(me)) boxById.put(box.id, box);
        List<Shell> found = shells(List.of(messageId), boxById.keySet());
        return found.isEmpty() ? null : messages(found, List.of(messageId), boxById, Set.of()).get(0);
    }

    /**
     * The subject of a mail that got none: its first line, at most about seventy characters of it. A greeting alone
     * on the first line ("Beste Rick,") is passed over when more follows. A mail without text is "Bericht van" the
     * company.
     */
    private String subjectOf(String body) {
        List<String> lines = new ArrayList<>();
        if (body != null) {
            for (String line : body.replace("\r\n", "\n").split("\n")) {
                String text = ThreadStore.oneLine(ThreadStore.safe(line));
                if (!text.isEmpty()) lines.add(text);
                if (lines.size() == 2) break;
            }
        }
        if (lines.isEmpty()) return "Bericht van " + companyName();
        String first = lines.get(0);
        boolean greeting = first.endsWith(",") && first.length() <= 40 && first.split(" ").length <= 5;
        String subject = subjectCut(greeting && lines.size() > 1 ? lines.get(1) : first);
        return subject.isEmpty() ? "Bericht van " + companyName() : subject;
    }

    /** Where a sentence ends: a full stop before a capital, or a question or exclamation mark before a space. */
    private static final Pattern SENTENCE_END = Pattern.compile("\\.(?=\\s+\\p{Lu})|[!?](?=\\s)");
    /** Where a sentence pauses: a comma, semicolon or colon before a space, or a dash between spaces. */
    private static final Pattern CLAUSE_END = Pattern.compile("[,;:](?=\\s)|\\s[-–—](?=\\s)");
    /** What may not stand at the end of a subject: punctuation and brackets or quotes that open. */
    private static final Pattern LOOSE_END = Pattern.compile("[\\s,;:.…\\-–—/(\\[{\"'«„“‘]+$");
    /** A word cut leaves no little word hanging ("... zoals beloofd op de"): one or two of at most two letters. */
    private static final Pattern HANGING = Pattern.compile("(?:\\s+\\p{Ll}{1,2}){1,2}$");

    /**
     * A line as a subject: whole when it fits in seventy characters, else cut where the line itself pauses within
     * them: the end of a sentence (from a third on), else a comma, semicolon, colon or dash (from half on), else the
     * last whole word; inside a word only when that one word would take more than half of it (a link). Nothing is
     * left hanging at the end: no punctuation, no little word after a word cut. A question keeps its question mark.
     */
    static String subjectCut(String line) {
        String text = line.strip();
        boolean wordCut = false;
        if (text.length() > SUBJECT_CHARS) {
            int at = lastPause(SENTENCE_END, text, SUBJECT_CHARS / 3);
            if (at >= 0 && text.charAt(at) != '.') at++;
            if (at < 0) at = lastPause(CLAUSE_END, text, SUBJECT_CHARS / 2);
            if (at < 0) {
                int space = text.lastIndexOf(' ', SUBJECT_CHARS);
                wordCut = space >= SUBJECT_CHARS / 2;
                at = wordCut ? space : SUBJECT_CHARS;
            }
            text = text.substring(0, at);
        }
        text = LOOSE_END.matcher(text).replaceAll("");
        if (wordCut) {
            Matcher hanging = HANGING.matcher(text);
            if (hanging.find() && hanging.start() >= SUBJECT_CHARS / 2) {
                text = LOOSE_END.matcher(text.substring(0, hanging.start())).replaceAll("");
            }
        }
        return text;
    }

    /** Where the last pause of this kind starts that leaves a subject of from..SUBJECT_CHARS characters; -1 without one. */
    private static int lastPause(Pattern pause, String text, int from) {
        int last = -1;
        Matcher matcher = pause.matcher(text);
        while (matcher.find() && matcher.start() < SUBJECT_CHARS) {
            if (matcher.start() >= from) last = matcher.start();
        }
        return last;
    }

    private String companyName() {
        try {
            CompanyProfile profile = company.get();
            return profile == null || profile.name() == null || profile.name().isBlank() ? "Enrosed" : profile.name().strip();
        } catch (RuntimeException unreadable) {
            return "Enrosed";
        }
    }

    /* ---------------------------------------------------------------- recipients, old links */

    /**
     * People a new chat can start with. Without text: the twelve newest chats with people. With text (2+ characters):
     * the relations of all kinds whose name, person or an address holds it and the addresses seen in mail that are no
     * relation's; twenty at most, of which a few places stay for those addresses. The best match comes first (Enter
     * takes it): a name or an address with a word that starts with the text before one that holds it only inside a
     * word ("ines" finds Ines De Backer before a "business" address), then relations before addresses, then whoever
     * wrote last.
     */
    @Transactional
    public List<ChatRecipient> recipients(String q) {
        String me = inbox.me();
        List<Long> boxes = boxIds(me);
        String needle = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        if (needle.length() > 100) needle = needle.substring(0, 100);
        if (needle.length() < 2) return recent(boxes);

        /* fit: how well the best of its names and addresses holds the text (fit()). */
        record Found(InboxDirectory.Party party, String name, String email, Instant last, int fit) {}
        Map<InboxDirectory.PartyKey, Found> relations = new LinkedHashMap<>();
        Map<String, Found> addresses = new LinkedHashMap<>();
        if (!boxes.isEmpty()) {
            /* The people of the mail itself, the newest conversation of each first: also a relation's other addresses. */
            String pattern = "%" + InboxService.likeEscape(needle) + "%";
            for (Object[] row : em.createQuery("select t.partyType, t.partyId, t.counterpartName, t.counterpartEmail, t.lastMessageAt"
                            + " from InboxThreadEntity t where t.mailboxId in :boxes and t.kind = 'CONVERSATION'"
                            + " and (lower(t.counterpartName) like :q escape '!' or lower(t.counterpartEmail) like :q escape '!')"
                            + " order by t.lastMessageAt desc, t.id desc", Object[].class)
                    .setParameter("boxes", boxes).setParameter("q", pattern).setMaxResults(1000).getResultList()) {
                String email = row[3] == null ? "" : ((String) row[3]).toLowerCase(Locale.ROOT);
                if (email.isBlank()) continue;
                String person = (String) row[2];
                int fit = Math.min(fit(person, needle), fit(email, needle));
                InboxDirectory.Party party;
                if (row[0] != null && row[1] != null) {
                    party = directory.party((String) row[0], (Long) row[1]);
                    /* Linked to a relation that is gone: neither a relation nor an address chat. */
                    if (party == null) continue;
                } else {
                    InboxDirectory.Match known = directory.lookup(email);
                    party = known == null ? null : directory.party(known.party().type(), known.party().id());
                }
                if (party != null) {
                    Found before = relations.get(party.key());
                    relations.put(party.key(), before == null ? new Found(party, party.name(), email, (Instant) row[4], fit)
                            : new Found(party, party.name(), before.email(), before.last(), Math.min(fit, before.fit())));
                } else {
                    /* The newest conversation gives the moment; the name is the newest one that is a name (a new
                       subject we started without one gives only the address). */
                    Found before = addresses.get(email);
                    String name = before != null && named(before.name(), email) ? before.name()
                            : named(person, email) ? person.strip() : email;
                    addresses.put(email, new Found(null, name, email, before == null ? (Instant) row[4] : before.last(),
                            before == null ? fit : Math.min(fit, before.fit())));
                }
            }
        }
        for (InboxDirectory.Party party : directory.all()) {
            /* Found by one of its addresses: that is the one to write to. */
            String address = addressFitting(party, needle);
            int fit = Math.min(Math.min(fit(party.name(), needle), fit(party.contact(), needle)), fit(address, needle));
            if (fit == FIT_NONE) continue;
            Found before = relations.get(party.key());
            if (before != null) {
                if (fit < before.fit()) relations.put(party.key(), new Found(party, before.name(), before.email(), before.last(), fit));
                continue;
            }
            /* A prospect that became a customer is that customer now (as in Relaties). */
            InboxDirectory.Extra extra = directory.extra(party.key());
            if (InboxDirectory.PROSPECT.equals(party.type()) && extra != null && "CUSTOMER".equals(extra.status())) continue;
            relations.put(party.key(), new Found(party, party.name(), address != null ? address : party.email(), null, fit));
        }
        /* A whole address typed: the relation its mail goes to comes first, with that very address to write to, so the
           chat a first mail lands in is the one that opens. */
        InboxDirectory.Match exact = needle.indexOf('@') > 0 ? directory.lookup(needle) : null;
        InboxDirectory.Party owner = exact == null ? null : directory.party(exact.party().type(), exact.party().id());
        if (owner != null) {
            Found before = relations.get(owner.key());
            relations.put(owner.key(), new Found(owner, owner.name(), needle, before == null ? null : before.last(), FIT_WORD));
        }
        Map<InboxDirectory.PartyKey, Instant> lastMail = relations.isEmpty() ? Map.of() : lastMail(boxes);
        List<Found> ranked = new ArrayList<>();
        for (Found found : relations.values()) {
            ranked.add(new Found(found.party(), found.name(), found.email(),
                    lastMail.getOrDefault(found.party().key(), found.last()), found.fit()));
        }
        ranked.addAll(addresses.values());
        ranked.sort(Comparator.comparingInt(Found::fit)
                .thenComparing(found -> found.party() == null)
                .thenComparing(Found::last, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(Found::name, String.CASE_INSENSITIVE_ORDER));
        if (owner != null) {
            for (int index = 1; index < ranked.size(); index++) {
                if (ranked.get(index).party() != null && ranked.get(index).party().key().equals(owner.key())) {
                    ranked.add(0, ranked.remove(index));
                    break;
                }
            }
        }
        List<ChatRecipient> result = new ArrayList<>();
        int forRelations = MAX_RECIPIENTS - Math.min(addresses.size(), ADDRESS_PLACES);
        int relationsTaken = 0;
        for (Found found : ranked) {
            if (result.size() >= MAX_RECIPIENTS) break;
            InboxDirectory.Party party = found.party();
            if (party == null) {
                result.add(new ChatRecipient(new Key(null, null, found.email()).text(), found.name(), found.email(), null, null,
                        found.last()));
            } else if (relationsTaken < forRelations) {
                relationsTaken++;
                result.add(new ChatRecipient(Key.of(party).text(), party.name(), found.email(),
                        new InboxDtos.Party(party.type(), party.id(), party.name()), party.meta(), found.last()));
            }
        }
        return result;
    }

    /** The newest mail with each relation, among the conversations with people the caller may see. */
    private Map<InboxDirectory.PartyKey, Instant> lastMail(List<Long> boxes) {
        Map<InboxDirectory.PartyKey, Instant> found = new HashMap<>();
        if (boxes.isEmpty()) return found;
        for (Object[] row : em.createQuery("select t.partyType, t.partyId, max(t.lastMessageAt) from InboxThreadEntity t"
                + " where t.mailboxId in :boxes and t.kind = 'CONVERSATION' and t.partyId is not null and t.partyType is not null"
                + " group by t.partyType, t.partyId", Object[].class).setParameter("boxes", boxes).getResultList()) {
            found.put(new InboxDirectory.PartyKey((String) row[0], (Long) row[1]), (Instant) row[2]);
        }
        return found;
    }

    /** "Recent": the newest chats with people, Afgehandeld or not. */
    private List<ChatRecipient> recent(List<Long> boxes) {
        if (boxes.isEmpty()) return List.of();
        Map<String, Object> params = new LinkedHashMap<>();
        String grouped = grouped(params, boxes, PEOPLE, null, null, null, LocalDate.now(InboxService.ZONE), true);
        List<ChatRecipient> recent = new ArrayList<>();
        for (ChatRow row : rows(aggs(listSql(grouped, ""), params, RECENT_CHATS), boxes, SCOPE_PEOPLE)) {
            InboxDirectory.Party party = row.party() == null ? null : directory.party(row.party().type(), row.party().id());
            recent.add(new ChatRecipient(row.key(), row.name(), row.counterpartEmail().isBlank() ? null : row.counterpartEmail(),
                    row.party(), party == null ? null : party.meta(), row.lastMessageAt()));
        }
        return recent;
    }

    /** The chat a conversation belongs to, with that conversation's newest mail: where an old /mail/<id> link lands. */
    @Transactional
    public ChatOfThread ofThread(long threadId) {
        InboxThreadEntity thread = inbox.visibleThread(threadId, inbox.me());
        List<Long> newest = em.createQuery("select m.id from InboxMessageEntity m where m.threadId = :id order by m.sentAt desc, m.id desc",
                Long.class).setParameter("id", threadId).setMaxResults(1).getResultList();
        return new ChatOfThread(Key.of(thread).text(), newest.isEmpty() ? null : newest.get(0));
    }

    /**
     * Apps round (2026-12-18): the chat one mail stands in, for a link that carries only the mail's id (MailDoor.mail,
     * a planner point's mail). 404, without saying why, for a mail that does not exist or lies in a mailbox this person
     * may not see.
     */
    @Transactional
    public ChatDtos.ChatOfMail ofMail(long messageId) {
        InboxMessageEntity mail = InboxMessageEntity.findById(messageId);
        if (mail == null) throw new NotFoundException("Mail", messageId);
        InboxThreadEntity thread;
        try {
            thread = inbox.visibleThread(mail.threadId, inbox.me());
        } catch (NotFoundException hidden) {
            throw new NotFoundException("Mail", messageId);
        }
        return new ChatDtos.ChatOfMail(Key.of(thread).text(), mail.id, thread.id);
    }

    /**
     * Round 9, legs (be-contract.md 7, GET /threads/{id}/whole): every mail of the Gmail conversation this conversation
     * belongs to, across its chats (one row per correspondent when it was filed so), oldest first, as shells, each with
     * the key and the name of the chat it stands in; in the mailboxes the caller sees (all rows of one Gmail conversation
     * are of one mailbox). 404 as ofThread. A conversation that is one row answers its own mails.
     */
    @Transactional
    public ChatLegsDtos.Whole whole(long threadId) {
        String me = inbox.me();
        InboxThreadEntity thread = inbox.visibleThread(threadId, me);
        Map<Long, InboxMailboxEntity> boxById = new LinkedHashMap<>();
        for (InboxMailboxEntity box : inbox.visibleMailboxes(me)) boxById.put(box.id, box);
        List<Long> boxes = List.copyOf(boxById.keySet());
        Map<Long, Key> keyOf = new LinkedHashMap<>();
        for (InboxThreadEntity row : InboxThreadEntity.<InboxThreadEntity>list("mailboxId = ?1 and remoteId = ?2 order by id",
                thread.mailboxId, thread.remoteId)) {
            keyOf.put(row.id, Key.of(row));
        }
        List<Shell> shells = em.createQuery(SHELL + "m.threadId in :ids order by m.sentAt, m.id", Object[].class)
                .setParameter("ids", List.copyOf(keyOf.keySet())).getResultList().stream().map(Shell::of).toList();
        List<ChatMessage> messages = messages(shells, List.of(), boxById, Set.of());
        Map<String, String> names = new HashMap<>();
        List<ChatLegsDtos.WholeItem> items = new ArrayList<>(messages.size());
        for (ChatMessage message : messages) {
            Key key = keyOf.get(message.threadId());
            if (key == null) continue;
            String name = names.get(key.text());
            if (name == null) {
                name = chatName(key, boxes);
                names.put(key.text(), name);
            }
            items.add(new ChatLegsDtos.WholeItem(key.text(), name, message));
        }
        return new ChatLegsDtos.Whole(items);
    }

    /** The name a chat has in the list (its row's); its key when that cannot be made. */
    private String chatName(Key key, List<Long> boxes) {
        try {
            ChatRow row = row(key, boxes);
            return row.name() == null || row.name().isBlank() ? key.text() : row.name();
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the name of a chat was not made (%s)", failure.getClass().getSimpleName());
            return key.text();
        }
    }

    /* ---------------------------------------------------------------- what a row says (round 8) */

    /**
     * A row's second line as the web draws it (inbox-page.html): the reading's line, else the subject with the first
     * words after it (afterSubject()), or whichever of the two there is; on one line, at most 160 characters.
     */
    static String preview(String summary, String subject, String snippet) {
        String line;
        if (summary != null && !summary.isBlank()) {
            line = summary;
        } else {
            String about = subject == null ? "" : subject;
            String rest = about.isBlank() ? (snippet == null ? "" : snippet) : afterSubject(about, snippet);
            line = about.isBlank() ? rest : rest.isBlank() ? about : about + " · " + rest;
        }
        return clip(ThreadStore.oneLine(line), PREVIEW_CHARS);
    }

    /** At most max characters, cut between two whole characters, with an ellipsis where it was cut. */
    private static String clip(String text, int max) {
        if (text.length() <= max) return text;
        int end = max - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end).stripTrailing() + "…";
    }

    /**
     * inbox-model.ts snippetAfterSubject(): the first words of a mail after its subject. A subject the server made
     * from those very words (a first mail sent without one: its first line, after a greeting such as "Dag Lisa,")
     * would stand there twice: the words then go on after it. Any other start comes back as it is (on one line).
     */
    static String afterSubject(String subject, String snippet) {
        String text = trimSpaces(JS_SPACES.matcher(snippet == null ? "" : snippet).replaceAll(" "));
        String words = SUBJECT_TAIL.matcher(trimSpaces(JS_SPACES.matcher(subject == null ? "" : subject).replaceAll(" ")))
                .replaceAll("");
        if (text.isEmpty() || words.length() < 4) return text;
        Matcher found = caseless(words).matcher(text);
        if (!found.find()) return text;
        int end = found.end();
        /* Whole words only, at the very start or after a greeting alone (a few words ending in a comma). */
        String before = trimSpaces(text.substring(0, found.start()));
        boolean greeting = before.endsWith(",") && before.length() <= 40 && before.split(" ").length <= 5;
        boolean wordGoesOn = end < text.length() && WORD_CHAR.matcher(String.valueOf(text.charAt(end))).matches();
        if ((!before.isEmpty() && !greeting) || wordGoesOn) return text;
        return REST_LEAD.matcher(text.substring(end)).replaceFirst("");
    }

    /**
     * The words as the web's RegExp(words, 'iu') finds them: case by Unicode's simple folding, under which İ and ı
     * match only themselves. Java's own folding takes both for an i, so a Turkish subject ("SİPARİŞ ONAYI") would
     * swallow the first words of a mail ("Sipariş onayı: ...") that the web row shows.
     */
    private static Pattern caseless(String words) {
        StringBuilder pattern = new StringBuilder();
        StringBuilder run = new StringBuilder();
        for (int index = 0; index < words.length(); ) {
            int point = words.codePointAt(index);
            index += Character.charCount(point);
            String exact = switch (point) {
                case 'i', 'I' -> "[iI]";
                case 0x130, 0x131 -> Character.toString(point);
                default -> null;
            };
            if (exact == null) {
                run.appendCodePoint(point);
                continue;
            }
            if (!run.isEmpty()) pattern.append(Pattern.quote(run.toString()));
            run.setLength(0);
            pattern.append("(?-i:").append(exact).append(')');
        }
        if (!run.isEmpty()) pattern.append(Pattern.quote(run.toString()));
        return Pattern.compile(pattern.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    /**
     * inbox-model.ts initials(): up to two letters for a name's mark, the first of its first two words, in capitals
     * ("Tuincentrum De Linde" is TD, "lily@x.cn" LX); "?" for a name without letters or digits.
     */
    static String initials(String name) {
        String cleaned = NOT_NAME.matcher(name == null ? "" : name).replaceAll(" ");
        StringBuilder letters = new StringBuilder();
        int taken = 0;
        for (String word : NAME_SPLIT.split(cleaned)) {
            if (word.isEmpty()) continue;
            letters.appendCodePoint(word.codePointAt(0));
            if (++taken == 2) break;
        }
        return taken == 0 ? "?" : letters.toString().toUpperCase(DUTCH);
    }

    /**
     * inbox-model.ts identityStyle(): the hue of a name's mark, one of eight, by a 32-bit hash of the trimmed name in
     * lower case; the same name always gets the same colour, on the web and in the native list.
     */
    static int hue(String name) {
        String text = lowerAsWeb(JS_TRIM.matcher(name == null ? "" : name).replaceAll(""));
        long hash = 0;
        for (int index = 0; index < text.length(); ) {
            int point = text.codePointAt(index);
            hash = (hash * 31 + point) & 0xFFFFFFFFL;
            index += Character.charCount(point);
        }
        return HUES[(int) (hash % HUES.length)];
    }

    /**
     * Lower case as the web's toLocaleLowerCase('nl') makes it (ICU): each code point by its own mapping, İ as i with a
     * dot above, and Σ as ς by Unicode's Final_Sigma: a cased letter before it and none after it, case-ignorable
     * characters skipped. Java's String.toLowerCase judges that by its own word breaks, so "ΚΗΠΟΣ-ΡΟΔΟΣ" got a σ before
     * the dash there, and another colour than on the web.
     */
    private static String lowerAsWeb(String text) {
        StringBuilder lower = new StringBuilder(text.length() + 2);
        for (int index = 0; index < text.length(); ) {
            int point = text.codePointAt(index);
            if (point == 0x130) {
                lower.append("i\u0307");
            } else if (point == 0x3A3) {
                lower.append(casedNext(text, index, -1) && !casedNext(text, index + 1, 1) ? '\u03C2' : '\u03C3');
            } else {
                lower.appendCodePoint(Character.toLowerCase(point));
            }
            index += Character.charCount(point);
        }
        return lower.toString();
    }

    /** Whether the first character that is not case-ignorable, back from index (step -1) or on from it (step 1), is cased. */
    private static boolean casedNext(String text, int index, int step) {
        for (int at = index; step < 0 ? at > 0 : at < text.length(); ) {
            int point = step < 0 ? text.codePointBefore(at) : text.codePointAt(at);
            at += step * Character.charCount(point);
            if (caseIgnorable(point)) continue;
            return Character.isLowerCase(point) || Character.isUpperCase(point) || Character.isTitleCase(point);
        }
        return false;
    }

    /** Unicode's Case_Ignorable: marks, format characters, modifier letters and symbols, and MID_WORD. */
    private static boolean caseIgnorable(int point) {
        return switch (Character.getType(point)) {
            case Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.FORMAT, Character.MODIFIER_LETTER,
                 Character.MODIFIER_SYMBOL -> true;
            default -> MID_WORD.indexOf(point) >= 0;
        };
    }

    /**
     * The name of an automatic sender nobody linked, from its domain (P03: a newsletter showed as its bare address):
     * the last label goes, with a co or com before a country code; then the labels in front that name a mail system
     * (news., noreply., ...). The first label left, '-' read as a space, is the name: three letters or fewer in
     * capitals (DHL), else with a capital (Bloemenvakblad). An internationalised label is read in its own letters
     * (xn--mller-kva is Müller). The address itself when no name is left.
     */
    static String brand(String email) {
        String address = email == null ? "" : email.strip();
        int at = address.lastIndexOf('@');
        if (at < 0) return address;
        List<String> labels = new ArrayList<>();
        for (String label : address.substring(at + 1).toLowerCase(Locale.ROOT).split("\\.")) {
            if (!label.isBlank()) labels.add(label.strip());
        }
        if (labels.isEmpty()) return address;
        String last = labels.remove(labels.size() - 1);
        if (last.length() == 2 && !labels.isEmpty() && SECOND_LEVEL.contains(labels.get(labels.size() - 1))) {
            labels.remove(labels.size() - 1);
        }
        while (!labels.isEmpty() && MAIL_LABELS.contains(labels.get(0))) labels.remove(0);
        if (labels.isEmpty()) return address;
        String label = labels.get(0);
        if (label.startsWith(PUNYCODE)) label = IDN.toUnicode(label, IDN.ALLOW_UNASSIGNED);
        /* A label that does not decode comes back as it was: a code, no name ("Xn  rnek 1oa"). */
        if (label.startsWith(PUNYCODE)) return address;
        String word = label.replace('-', ' ').strip();
        if (word.codePoints().noneMatch(Character::isLetter)) return address;
        if (word.length() <= 3) return word.toUpperCase(Locale.ROOT);
        int first = word.codePointAt(0);
        return Character.toString(first).toUpperCase(Locale.ROOT) + word.substring(Character.charCount(first));
    }

    /**
     * A reading's line that only says the subject again (the local stand-in writes "<what>: <subject>"; P09, P18).
     * Both in lower case, without reply and forward marks in front, punctuation read as spaces: the two are the same,
     * or both have 8 characters or more, at most 12 apart, and the line is part of the subject or ends with it (a lead
     * in front: "Vraagt de prijslijst 2027"). A line that goes on after the subject says something of its own
     * ("Bestelling 4521 geannuleerd") and stays. What follows the line's first ": " is compared too, when what stands
     * before it is six words or fewer.
     */
    static boolean restates(String summary, String subject) {
        if (summary == null || subject == null) return false;
        String about = plain(subject);
        if (same(plain(summary), about)) return true;
        int colon = summary.indexOf(": ");
        if (colon < 0) return false;
        String lead = trimSpaces(JS_SPACES.matcher(summary.substring(0, colon)).replaceAll(" "));
        int words = lead.isEmpty() ? 0 : lead.split(" ").length;
        return words <= LEAD_WORDS && same(plain(summary.substring(colon + 2)), about);
    }

    private static boolean same(String line, String subject) {
        if (line.equals(subject)) return true;
        return line.length() >= RESTATE_MIN && subject.length() >= RESTATE_MIN
                && Math.abs(line.length() - subject.length()) <= RESTATE_SLACK
                && (line.endsWith(subject) || subject.contains(line));
    }

    /** Lower case, without the reply and forward marks in front, punctuation as spaces, one space between words. */
    private static String plain(String value) {
        String text = trimSpaces(JS_SPACES.matcher(value.toLowerCase(Locale.ROOT)).replaceAll(" "));
        for (Matcher mark = REPLY_MARK.matcher(text); mark.lookingAt(); mark = REPLY_MARK.matcher(text)) {
            text = text.substring(mark.end());
        }
        return trimSpaces(JS_SPACES.matcher(PUNCTUATION.matcher(text).replaceAll(" ")).replaceAll(" "));
    }

    /** Without the plain spaces at either end (what is left after JS_SPACES became single spaces). */
    private static String trimSpaces(String value) {
        int from = 0;
        int to = value.length();
        while (from < to && value.charAt(from) == ' ') from++;
        while (to > from && value.charAt(to - 1) == ' ') to--;
        return value.substring(from, to);
    }

    /* ---------------------------------------------------------------- what a native query hands back */

    private static long number(Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }

    /** A moment as either database and driver give it; null stays null. */
    private static Instant instant(Object value) {
        if (value == null) return null;
        if (value instanceof Instant instant) return instant;
        if (value instanceof OffsetDateTime offset) return offset.toInstant();
        if (value instanceof ZonedDateTime zoned) return zoned.toInstant();
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof java.util.Date date) return date.toInstant();
        if (value instanceof java.time.LocalDateTime local) return local.toInstant(java.time.ZoneOffset.UTC);
        throw new IllegalStateException("Onbekend tijdstip: " + value.getClass().getName());
    }

    private static LocalDate date(Object value) {
        if (value == null) return null;
        if (value instanceof LocalDate date) return date;
        if (value instanceof java.sql.Date date) return date.toLocalDate();
        if (value instanceof java.time.LocalDateTime local) return local.toLocalDate();
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toLocalDateTime().toLocalDate();
        throw new IllegalStateException("Onbekende dag: " + value.getClass().getName());
    }
}
