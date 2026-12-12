package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static be.enrosed.inbox.FileSearchDtos.invalid;

/**
 * UX round (2026-12-10, Emre: "soms willen we meteen bestanden zoeken"; be-contract.md 13.3): the files of every chat
 * the caller sees, with filters. Real files (not the pictures inside a text) of mails whose body is stored, in the
 * mailboxes the caller sees, newest first; Meldingen files too (their chat says where they stand). total counts up to
 * 500; the cursor is the last file's "sentAt|attachment id" (base64url), as GET /chat/files.
 *
 * Also the relations a question to Claude may name (POST /ai/search): candidates(), the chats the caller sees whose
 * name or address starts a word with a word of the question, at most 25. Names only, never a mail's text.
 */
@ApplicationScoped
public class FileSearch {
    private static final int DEFAULT_LIMIT = 40;
    private static final int MAX_LIMIT = 100;
    private static final int MAX_TOTAL = 500;
    private static final int PERSON_MAX = 100;
    static final int MAX_CANDIDATES = 200;
    /** Fix round: the most chats one search question names to Claude (the newest first). */
    static final int AI_CANDIDATES = 25;
    /**
     * Fix round: words of a question that never name a relation (Dutch, English, French): left out before the names are
     * matched, so "van" does not bring every "Van den ..." along.
     */
    static final Set<String> NOT_A_NAME = Set.of("van", "voor", "met", "aan", "het", "een", "der", "den", "des", "die", "dat", "wat", "wie",
            "uit", "over", "naar", "bij", "mijn", "ons", "onze", "hun", "haar", "zijn", "deze", "dit", "vorige", "volgende", "laatste",
            "maand", "week", "jaar", "dag", "gisteren", "vandaag", "mail", "mails", "e-mail", "bericht", "berichten", "bestand", "bestanden",
            "bijlage", "bijlagen", "document", "documenten", "offerte", "offertes", "factuur", "facturen", "foto", "foto's", "fotos", "pdf",
            "the", "from", "for", "with", "and", "last", "this", "month", "year", "file", "files", "invoice", "quote", "attachment",
            "les", "pour", "avec", "une", "dernier", "mois", "facture", "devis", "fichier", "januari", "februari", "maart",
            "april", "mei", "juni", "juli", "augustus", "september", "oktober", "november", "december", "jan", "feb", "mrt", "apr",
            "jun", "jul", "aug", "sep", "okt", "nov", "dec", "gestuurd", "verstuurd", "gekregen", "ontvangen", "stuurde", "zocht", "zoek");
    static final Set<String> KINDS = Set.of("PDF", "IMAGE", "DOC", "SHEET", "OTHER");

    /* A file's kind by its mime type; by its name's extension when the mime type says nothing (a generic one). */
    private static final String MIME = "lower(a.mime_type)";
    private static final String NAME = "lower(a.file_name)";
    private static final String GENERIC = MIME + " in ('', 'application/octet-stream', 'binary/octet-stream', 'application/x-download',"
            + " 'application/download', 'application/unknown', 'application/force-download') or " + MIME + " not like '%/%'";
    private static final String MIME_PDF = MIME + " in ('application/pdf', 'application/x-pdf')";
    private static final String MIME_IMAGE = MIME + " like 'image/%'";
    private static final String MIME_DOC = MIME + " in ('application/msword', 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',"
            + " 'application/vnd.oasis.opendocument.text', 'application/rtf', 'text/rtf', 'text/plain')";
    private static final String MIME_SHEET = MIME + " in ('application/vnd.ms-excel', 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',"
            + " 'application/vnd.oasis.opendocument.spreadsheet', 'text/csv', 'application/csv')";
    private static final String KIND_SQL = "(case when " + MIME_PDF + " then 'PDF' when " + MIME_IMAGE + " then 'IMAGE' when " + MIME_DOC
            + " then 'DOC' when " + MIME_SHEET + " then 'SHEET' when " + GENERIC + " then (case when " + ext("pdf") + " then 'PDF' when "
            + ext("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "tif", "tiff") + " then 'IMAGE' when "
            + ext("doc", "docx", "odt", "rtf", "txt") + " then 'DOC' when " + ext("xls", "xlsx", "ods", "csv")
            + " then 'SHEET' else 'OTHER' end) else 'OTHER' end)";

    @Inject InboxService inbox;
    @Inject InboxChats chats;
    @Inject InboxDirectory directory;
    @Inject EntityManager em;

    private static String ext(String... extensions) {
        StringBuilder sql = new StringBuilder("(");
        for (int index = 0; index < extensions.length; index++) {
            if (index > 0) sql.append(" or ");
            sql.append(NAME).append(" like '%.").append(extensions[index]).append('\'');
        }
        return sql.append(')').toString();
    }

    /** What GET /files was asked, checked: every field null when not given. */
    record Filters(InboxChats.Search words, String kind, InboxChats.Key chat, String person, String direction, LocalDate after,
                   LocalDate before) {}

    /** The parameters as the call gives them; a bad one is a 400 with a Dutch sentence. */
    static Filters filters(String q, String kind, String chat, String person, String direction, String after, String before) {
        InboxChats.Search words = null;
        if (q != null && !q.isBlank()) {
            words = InboxChats.Search.of(q);
            if (words == null) throw invalid("Zoek op minstens twee tekens.");
        }
        String kindCode = null;
        if (kind != null && !kind.isBlank()) {
            kindCode = kind.strip().toUpperCase(Locale.ROOT);
            if (!KINDS.contains(kindCode)) throw invalid("Onbekende soort bestand: kies PDF, IMAGE, DOC, SHEET of OTHER.");
        }
        InboxChats.Key key = null;
        if (chat != null && !chat.isBlank()) {
            try {
                key = InboxChats.Key.parse(chat);
            } catch (BadRequestException unknown) {
                throw invalid("Onbekende chat.");
            }
        }
        String who = null;
        if (person != null && !person.isBlank()) {
            who = ThreadStore.oneLine(person).strip();
            if (who.length() < 2) throw invalid("Zoek een persoon op minstens twee tekens.");
            if (who.length() > PERSON_MAX) who = who.substring(0, PERSON_MAX);
        }
        String way = null;
        if (direction != null && !direction.isBlank()) {
            way = direction.strip().toUpperCase(Locale.ROOT);
            if (!InboxMessageEntity.IN.equals(way) && !InboxMessageEntity.OUT.equals(way)) {
                throw invalid("Richting is IN of OUT.");
            }
        }
        LocalDate from = day(after);
        LocalDate to = day(before);
        if (from != null && to != null && from.isAfter(to)) throw invalid("De begindatum ligt na de einddatum.");
        return new Filters(words, kindCode, key, who, way, from, to);
    }

    /** A day as yyyy-mm-dd, or null when not given; anything else is a 400. */
    static LocalDate day(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException invalidDay) {
            throw invalid("Een datum schrijf je als jjjj-mm-dd.");
        }
    }

    /** The first moment of a day in Brussels, and the first moment of the day after another one: a period, both days in. */
    static Instant startOf(LocalDate day) {
        return day.atStartOfDay(InboxService.ZONE).toInstant();
    }

    static Instant endOf(LocalDate day) {
        return day.plusDays(1).atStartOfDay(InboxService.ZONE).toInstant();
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public FileSearchDtos.FilePage files(String q, String kind, String chat, String person, String direction, String after,
                                         String before, String cursorText, Integer limit) {
        return files(q, kind, chat, person, direction, after, before, cursorText, limit, null, null);
    }

    /**
     * Fix round: mailboxId and chatKind (ALL, UNLINKED, CUSTOMER, ...: GET /chats' kind) narrow the files as the list's
     * own filters narrow its chats, so the three groups of a search answer the same question.
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public FileSearchDtos.FilePage files(String q, String kind, String chat, String person, String direction, String after,
                                         String before, String cursorText, Integer limit, Long mailboxId, String chatKind) {
        String me = inbox.me();
        String partyKind = InboxService.code(chatKind, "ALL");
        if (!InboxChats.KINDS.contains(partyKind)) throw invalid("Onbekend soort relatie.");
        if ("ALL".equals(partyKind)) partyKind = null;
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) throw invalid("Het aantal per pagina moet tussen 1 en 100 liggen.");
        Filters filters = filters(q, kind, chat, person, direction, after, before);
        ChatFiles.Cursor cursor;
        try {
            cursor = cursorText == null || cursorText.isBlank() ? null : ChatFiles.Cursor.decode(cursorText);
        } catch (BadRequestException unreadable) {
            throw invalid("Ongeldige cursor.");
        }
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        if (mailboxId != null) boxes = boxes.stream().filter(mailboxId::equals).toList();
        if (boxes.isEmpty()) return new FileSearchDtos.FilePage(0, List.of(), null);

        Map<String, Object> params = new LinkedHashMap<>();
        String where = where(filters, boxes, params) + InboxChats.kindSql(partyKind, params);
        /* How many there are in all, up to 500: without the cursor, so every page says the same. */
        Query counting = em.createNativeQuery("select count(*) from (select a.id from inbox_attachment a"
                + " join inbox_message m on m.id = a.message_id join inbox_thread t on t.id = m.thread_id where " + where
                + " limit " + MAX_TOTAL + ") x");
        params.forEach(counting::setParameter);
        long total = ((Number) counting.getSingleResult()).longValue();
        if (total == 0) return new FileSearchDtos.FilePage(0, List.of(), null);

        if (cursor != null) {
            where += " and (m.sent_at < :at or (m.sent_at = :at and a.id < :file))";
            params.put("at", cursor.at());
            params.put("file", cursor.file());
        }
        Query query = em.createNativeQuery("select a.id, a.file_name, a.mime_type, a.size_bytes, a.width, a.height, a.thumb_state,"
                + " m.id as mail_id, m.thread_id, m.sent_at, m.direction, m.from_name, m.from_email, m.subject"
                + " from inbox_attachment a join inbox_message m on m.id = a.message_id join inbox_thread t on t.id = m.thread_id"
                + " where " + where + " order by m.sent_at desc, a.id desc");
        params.forEach(query::setParameter);
        List<Object[]> rows = query.setMaxResults(size + 1).getResultList();
        List<Object[]> shown = rows.subList(0, Math.min(size, rows.size()));

        Set<Long> threadIds = new LinkedHashSet<>();
        for (Object[] row : shown) threadIds.add(number(row[8]));
        Map<Long, InboxThreadEntity> threads = new HashMap<>();
        if (!threadIds.isEmpty()) {
            for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>list("id in ?1", List.copyOf(threadIds))) {
                threads.put(thread.id, thread);
            }
        }
        Map<Long, String> names = chats.chatNames(threads.values(), boxes);
        List<FileSearchDtos.FileHit> items = new ArrayList<>(shown.size());
        for (Object[] row : shown) {
            InboxThreadEntity thread = threads.get(number(row[8]));
            if (thread == null) continue;
            String mimeType = (String) row[2];
            long sizeBytes = number(row[3]);
            String fromName = (String) row[11];
            String fromEmail = (String) row[12];
            String subject = (String) row[13];
            items.add(new FileSearchDtos.FileHit(number(row[0]), (String) row[1], mimeType, sizeBytes, integer(row[4]), integer(row[5]),
                    MailThumbs.offered(mimeType, sizeBytes, (String) row[6]), number(row[7]), thread.id, instant(row[9]),
                    (String) row[10], InboxChats.Key.of(thread).text(), names.get(thread.id),
                    fromName == null || fromName.isBlank() ? fromEmail : fromName.strip(),
                    subject == null || subject.isBlank() ? thread.subject : subject.strip()));
        }
        String next = null;
        if (rows.size() > size && !items.isEmpty()) {
            FileSearchDtos.FileHit last = items.get(items.size() - 1);
            next = new ChatFiles.Cursor(last.at(), last.id()).encode();
        }
        return new FileSearchDtos.FilePage(total, items, next);
    }

    /** Native SQL (aliases a, m, t): the files the filters ask for in these mailboxes; binds its values. */
    private String where(Filters filters, List<Long> boxes, Map<String, Object> params) {
        params.put("boxes", boxes);
        /* UX round 3: never the files of a conversation moved to Trash or Spam from the chats. */
        StringBuilder sql = new StringBuilder("t.mailbox_id in (:boxes) and " + InboxThreadEntity.SHOWN_SQL
                + " and a.inline_part = false and m.body_fetched_at is not null");
        if (filters.chat() != null) sql.append(" and ").append(ChatSearch.chatSql(filters.chat(), boxes, params));
        if (filters.direction() != null) {
            sql.append(" and m.direction = :direction");
            params.put("direction", filters.direction());
        }
        if (filters.after() != null) {
            sql.append(" and m.sent_at >= :after");
            params.put("after", startOf(filters.after()));
        }
        if (filters.before() != null) {
            sql.append(" and m.sent_at < :before");
            params.put("before", endOf(filters.before()));
        }
        if (filters.kind() != null) {
            sql.append(" and ").append(KIND_SQL).append(" = :kind");
            params.put("kind", filters.kind());
        }
        InboxChats.Search words = filters.words();
        if (words != null) {
            for (int index = 0; index < words.words().size(); index++) {
                String lower = "w" + index;
                params.put(lower, "%" + InboxService.likeEscape(words.words().get(index)) + "%");
                sql.append(" and (").append(like(NAME, lower)).append(" or ").append(like("lower(m.subject)", lower))
                        .append(" or ").append(like("lower(m.from_name)", lower)).append(" or ").append(like("lower(m.from_email)", lower));
                if (words.cased(index)) {
                    String cased = "c" + index;
                    params.put(cased, "%" + InboxService.likeEscape(words.typed().get(index)) + "%");
                    sql.append(" or ").append(like("a.file_name", cased)).append(" or ").append(like("m.subject", cased))
                            .append(" or ").append(like("m.from_name", cased));
                }
                sql.append(')');
            }
        }
        if (filters.person() != null) {
            String person = filters.person().toLowerCase(Locale.ROOT);
            params.put("person", "%" + InboxService.likeEscape(person) + "%");
            sql.append(" and (").append(like("lower(m.from_name)", "person")).append(" or ").append(like("lower(m.from_email)", "person"))
                    .append(" or ").append(like("lower(t.counterpart_name)", "person")).append(" or ")
                    .append(like("lower(t.counterpart_email)", "person"));
            /* The chat's name: a relation whose name or contact person holds it. */
            Map<String, List<Long>> named = new LinkedHashMap<>();
            int count = 0;
            for (InboxDirectory.Party party : directory.all()) {
                if (count >= MAX_CANDIDATES) break;
                if (holds(party.name(), person) || holds(party.contact(), person)) {
                    named.computeIfAbsent(party.type(), ignored -> new ArrayList<>()).add(party.id());
                    count++;
                }
            }
            int group = 0;
            for (Map.Entry<String, List<Long>> entry : named.entrySet()) {
                String type = "pt" + group;
                String ids = "pi" + group++;
                sql.append(" or (t.party_type = :").append(type).append(" and t.party_id in (:").append(ids).append("))");
                params.put(type, entry.getKey());
                params.put(ids, entry.getValue());
            }
            sql.append(')');
        }
        return sql.toString();
    }

    private static String like(String column, String parameter) {
        return column + " like :" + parameter + " escape '!'";
    }

    private static boolean holds(String value, String lowerWord) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerWord);
    }

    /** The value, or one of its words, starts with the word (lower case). */
    static boolean startsWord(String value, String lowerWord) {
        if (value == null) return false;
        String text = value.toLowerCase(Locale.ROOT);
        for (int at = text.indexOf(lowerWord); at >= 0; at = text.indexOf(lowerWord, at + 1)) {
            if (at == 0 || !Character.isLetterOrDigit(text.charAt(at - 1))) return true;
        }
        return false;
    }

    /* ---------------------------------------------------------------- the names a question may mean (POST /ai/search) */

    /** A chat the caller sees that a question may be about: its key and its name (the relation's, else the person's). */
    record Candidate(String key, String name, String email) {}

    /**
     * The chats in the caller's mailboxes whose name, person or address has a word that starts with a word of the
     * question (words of three characters or more that can be a name), the most recent first, at most 25 (fix round:
     * fewer names leave for one question). Runs in the caller's transaction; never reads a mail.
     */
    @SuppressWarnings("unchecked")
    List<Candidate> candidates(String question, List<Long> boxes) {
        if (boxes.isEmpty()) return List.of();
        List<String> words = new ArrayList<>();
        for (String piece : question.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}@._-]+")) {
            String word = piece.replaceAll("^[._-]+|[._-]+$", "");
            if (word.length() >= 3 && words.size() < 12 && !words.contains(word) && !NOT_A_NAME.contains(word)) words.add(word);
        }
        if (words.isEmpty()) return List.of();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("boxes", boxes);
        StringBuilder any = new StringBuilder();
        for (int index = 0; index < words.size(); index++) {
            /* Fix round: a name or an address that STARTS with the word, or one of whose words or parts does ("anna" in
               "Anna Peeters" and "anna.p@...", not in "Johanna"). */
            String start = "q" + index;
            String inner = "r" + index;
            String escaped = InboxService.likeEscape(words.get(index));
            params.put(start, escaped + "%");
            params.put(inner, "% " + escaped + "%");
            String part = "s" + index;
            params.put(part, "%." + escaped + "%");
            if (index > 0) any.append(" or ");
            any.append(like("lower(t.counterpart_name)", start)).append(" or ").append(like("lower(t.counterpart_name)", inner))
                    .append(" or ").append(like("lower(t.counterpart_email)", start)).append(" or ").append(like("lower(t.counterpart_email)", part));
        }
        Map<String, List<Long>> named = new LinkedHashMap<>();
        int count = 0;
        for (InboxDirectory.Party party : directory.all()) {
            if (count >= MAX_CANDIDATES) break;
            for (String word : words) {
                if (startsWord(party.name(), word) || startsWord(party.contact(), word)) {
                    named.computeIfAbsent(party.type(), ignored -> new ArrayList<>()).add(party.id());
                    count++;
                    break;
                }
            }
        }
        int group = 0;
        for (Map.Entry<String, List<Long>> entry : named.entrySet()) {
            String type = "ct" + group;
            String ids = "ci" + group++;
            any.append(" or (t.party_type = :").append(type).append(" and t.party_id in (:").append(ids).append("))");
            params.put(type, entry.getKey());
            params.put(ids, entry.getValue());
        }
        Query query = em.createNativeQuery("select t.id from inbox_thread t where t.mailbox_id in (:boxes) and "
                + InboxThreadEntity.SHOWN_SQL + " and (" + any
                + ") order by t.last_message_at desc, t.id desc");
        params.forEach(query::setParameter);
        List<Long> ids = new ArrayList<>();
        for (Object id : query.setMaxResults(2_000).getResultList()) ids.add(number(id));
        if (ids.isEmpty()) return List.of();
        Map<Long, InboxThreadEntity> byId = new LinkedHashMap<>();
        for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>list("id in ?1", ids)) byId.put(thread.id, thread);
        /* One candidate per chat, in the order of its newest conversation. */
        Map<String, InboxThreadEntity> newestOfChat = new LinkedHashMap<>();
        for (Long id : ids) {
            InboxThreadEntity thread = byId.get(id);
            if (thread == null) continue;
            newestOfChat.putIfAbsent(InboxChats.Key.of(thread).text(), thread);
            if (newestOfChat.size() >= AI_CANDIDATES) break;
        }
        Map<Long, String> names = chats.chatNames(newestOfChat.values(), boxes);
        List<Candidate> found = new ArrayList<>(newestOfChat.size());
        for (Map.Entry<String, InboxThreadEntity> entry : newestOfChat.entrySet()) {
            InboxThreadEntity thread = entry.getValue();
            String name = names.get(thread.id);
            found.add(new Candidate(entry.getKey(), name == null || name.isBlank() ? thread.counterpartEmail : name,
                    thread.counterpartEmail));
        }
        return found;
    }

    private static long number(Object value) {
        return ((Number) value).longValue();
    }

    private static Integer integer(Object value) {
        return value == null ? null : ((Number) value).intValue();
    }

    /** A timestamp column as an Instant, whatever the driver hands back for it. */
    private static Instant instant(Object value) {
        if (value instanceof Instant instant) return instant;
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof java.time.OffsetDateTime offset) return offset.toInstant();
        if (value instanceof java.time.ZonedDateTime zoned) return zoned.toInstant();
        if (value instanceof java.time.LocalDateTime local) return local.atZone(java.time.ZoneOffset.UTC).toInstant();
        throw new IllegalStateException("not a moment: " + (value == null ? "null" : value.getClass().getName()));
    }
}
