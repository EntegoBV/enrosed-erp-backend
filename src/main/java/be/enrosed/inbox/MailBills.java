package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.BadRequestException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 2026-12-15, categories: the bills (Betalingen), one row per bill over Chats and Meldingen, of the mailboxes the caller
 * sees. A bill: the incoming mails of 90 days with the same bill_key (MailSortListener.key). Open unless ticked since its
 * newest mail (inbox_bill) or PAID in the ERP; a chat's Afgehandeld never closes a bill (BESLUITEN-MAIL 2). No start
 * date: on day one every unpaid bill of 90 days is open (BESLUITEN-MAIL 1). The caller's hidden senders and the chats
 * they put in "Overig" are left out; a chat they put in "Betaling" without a bill gives one row for its newest mail.
 */
@ApplicationScoped
public class MailBills {
    static final Duration WINDOW = Duration.ofDays(90);
    private static final Duration ERP_FOR = Duration.ofSeconds(30);
    private static final int EXCERPT = 160;
    static final String DONE = "DONE";
    static final String ERP = "ERP";

    private final EntityManager em;
    private final InboxService inbox;
    private final InboxDirectory directory;
    private final AdminIdentityProvider names;

    private volatile ErpNumbers erp;
    private volatile Instant erpAt;

    public MailBills(EntityManager em, InboxService inbox, InboxDirectory directory, AdminIdentityProvider names) {
        this.em = em;
        this.inbox = inbox;
        this.directory = directory;
        this.names = names;
    }

    /** One incoming mail of a bill, as read. */
    record Mail(long id, long threadId, long mailboxId, Instant sentAt, int bill, String key, String ref, String amount,
                boolean reminder, String subject, String snippet, String fromName, String fromEmail, boolean unread,
                boolean hasFiles, String partyType, Long partyId, String counterpartEmail, String counterpartName,
                String kind, Instant doneAt, String doneBy) {
        String chatKey() {
            return InboxChats.Key.of(partyType, partyId, counterpartEmail).text();
        }
    }

    /** One bill: its mails newest first, its row, whether it is open and why not. */
    record Bill(String key, List<Mail> mails, Mail row, boolean open, String closedBy, Instant doneAt, String doneBy,
                ChatSortDtos.BillErp erp) {
        Mail newest() {
            return mails.get(0);
        }
    }

    /* ================================================================== reading */

    /** Every bill of 90 days the caller sees (open and closed), newest first. */
    @SuppressWarnings("unchecked")
    List<Bill> all(String me, List<Long> boxes) {
        if (boxes.isEmpty()) return List.of();
        Instant since = Instant.now().minus(WINDOW);
        List<Object[]> rows = em.createNativeQuery("select m.id, m.thread_id, m.mailbox_id, m.sent_at, m.bill, m.bill_key,"
                        + " m.bill_ref, m.bill_amount, m.bill_reminder, m.subject, m.snippet, m.from_name, m.from_email, m.unread,"
                        + " m.has_attachments, t.party_type, t.party_id, t.counterpart_email, t.counterpart_name, t.kind,"
                        + " b.done_at, b.done_by from inbox_message m join inbox_thread t on t.id = m.thread_id"
                        + " left join inbox_bill b on b.bill_key = m.bill_key"
                        + " where m.bill_key is not null and m.sent_at >= :since and t.mailbox_id in (:boxes)"
                        + " and t.removed_as is null and t.kind <> 'INTERNAL' and m.direction = 'IN'"
                        + " and (m.bill = 2 or t.party_type is null or t.party_type <> 'CUSTOMER')"
                        + " order by m.sent_at desc, m.id desc")
                .setParameter("since", since).setParameter("boxes", boxes).getResultList();
        Map<String, String> manual = ChatCategoryResource.of(em, me);
        Set<String> hidden = HiddenSendersResource.of(em, me);
        Map<String, List<Mail>> byKey = new LinkedHashMap<>();
        Set<Long> billMails = new HashSet<>();
        /* The same number in one conversation is one bill, also when the invoice came from an invoicing platform and the
           reminder from the company itself: the newest mail's key stands for both, so a tick holds until a newer mail. */
        Map<String, String> inThread = new HashMap<>();
        for (Object[] row : rows) {
            Mail mail = mail(row);
            if (hidden(mail, hidden) || "other".equals(manual.get(mail.chatKey()))) continue;
            String number = MailSort.blind(mail.ref());
            String key = number.length() < 4 ? mail.key() : inThread.computeIfAbsent(mail.threadId() + "#" + number, same -> mail.key());
            byKey.computeIfAbsent(key, same -> new ArrayList<>()).add(mail);
            billMails.add(mail.id());
        }
        List<Mail> chosen = chosen(manual, billMails, hidden, boxes, since);
        for (Mail mail : chosen) byKey.computeIfAbsent(mail.key(), key -> new ArrayList<>()).add(mail);
        ErpNumbers numbers = erpNumbers();
        List<Bill> bills = new ArrayList<>(byKey.size());
        for (Map.Entry<String, List<Mail>> entry : byKey.entrySet()) bills.add(bill(entry.getKey(), entry.getValue(), numbers));
        bills.sort(Comparator.comparing((Bill bill) -> bill.newest().sentAt()).thenComparingLong(bill -> bill.row().id()).reversed());
        return bills;
    }

    private static boolean hidden(Mail mail, Set<String> hidden) {
        if (hidden.isEmpty()) return false;
        return (mail.fromEmail() != null && hidden.contains(mail.fromEmail().toLowerCase(Locale.ROOT)))
                || (mail.counterpartEmail() != null && hidden.contains(mail.counterpartEmail().toLowerCase(Locale.ROOT)));
    }

    private static Mail mail(Object[] row) {
        return new Mail(number(row[0]), number(row[1]), number(row[2]), instant(row[3]), row[4] == null ? 0 : (int) number(row[4]),
                (String) row[5], (String) row[6], (String) row[7], Boolean.TRUE.equals(row[8]), (String) row[9], (String) row[10],
                (String) row[11], (String) row[12], Boolean.TRUE.equals(row[13]), Boolean.TRUE.equals(row[14]), (String) row[15],
                row[16] == null ? null : number(row[16]), (String) row[17], (String) row[18], (String) row[19], instant(row[20]),
                (String) row[21]);
    }

    /**
     * The chats put in "Betaling" by the caller: one mail each, their newest incoming one of 90 days with files (else
     * their newest), so a later plain mail does not take the invoice's place; none when that mail is a bill already.
     * Its key is the one that mail would have without a number, so a tick on it holds.
     */
    @SuppressWarnings("unchecked")
    private List<Mail> chosen(Map<String, String> manual, Set<Long> billMails, Set<String> hidden, List<Long> boxes, Instant since) {
        List<String> keys = manual.entrySet().stream().filter(entry -> "payments".equals(entry.getValue()))
                .map(Map.Entry::getKey).toList();
        if (keys.isEmpty()) return List.of();
        List<Object[]> rows = em.createNativeQuery("select x.id, x.thread_id, x.mailbox_id, x.sent_at, x.rfc_message_id, x.remote_id,"
                        + " x.subject, x.snippet, x.from_name, x.from_email, x.unread, x.has_attachments, x.party_type, x.party_id,"
                        + " x.counterpart_email, x.counterpart_name, x.kind, x.chat_k from (select m.id, m.thread_id, m.mailbox_id,"
                        + " m.sent_at, m.rfc_message_id, m.remote_id, m.subject, m.snippet, m.from_name, m.from_email, m.unread,"
                        + " m.has_attachments, t.party_type, t.party_id, t.counterpart_email, t.counterpart_name, t.kind, "
                        + InboxChats.KEY_SQL + " as chat_k, row_number() over (partition by " + InboxChats.KEY_SQL
                        + " order by m.has_attachments desc, m.sent_at desc, m.id desc) as rank_n from inbox_message m join inbox_thread t on t.id = m.thread_id"
                        + " where m.direction = 'IN' and m.sent_at >= :since and t.mailbox_id in (:boxes) and t.removed_as is null"
                        + " and t.kind <> 'INTERNAL') x where x.rank_n = 1 and x.chat_k in (:keys)")
                .setParameter("since", since).setParameter("boxes", boxes).setParameter("keys", keys).getResultList();
        List<Mail> mails = new ArrayList<>();
        for (Object[] row : rows) {
            if (billMails.contains(number(row[0]))) continue;
            String key = MailSortListener.key(null, null, null, (String) row[4], number(row[2]), (String) row[5]);
            Object[] mark = marks(key);
            Mail mail = new Mail(number(row[0]), number(row[1]), number(row[2]), instant(row[3]), 0, key, null, null, false,
                    (String) row[6], (String) row[7], (String) row[8], (String) row[9], Boolean.TRUE.equals(row[10]),
                    Boolean.TRUE.equals(row[11]), (String) row[12], row[13] == null ? null : number(row[13]), (String) row[14],
                    (String) row[15], (String) row[16], mark == null ? null : instant(mark[0]), mark == null ? null : (String) mark[1]);
            if (!hidden(mail, hidden)) mails.add(mail);
        }
        return mails;
    }

    /** done_at, done_by of a bill's mark (read, not loaded: the tick writes it with SQL). */
    @SuppressWarnings("unchecked")
    private Object[] marks(String key) {
        List<Object[]> rows = em.createNativeQuery("select done_at, done_by from inbox_bill where bill_key = :key")
                .setParameter("key", key).getResultList();
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Bill bill(String key, List<Mail> mails, ErpNumbers numbers) {
        Mail newest = mails.get(0);
        Mail row = mails.stream().filter(mail -> mail.bill() == MailSort.DOCUMENT).findFirst().orElse(newest);
        Instant doneAt = newest.doneAt();
        String reference = row.ref() != null ? row.ref() : mails.stream().map(Mail::ref).filter(Objects::nonNull).findFirst().orElse(null);
        ChatSortDtos.BillErp erp = numbers.find(reference, row, directoryName(row));
        String closedBy = null;
        /* A mark without done_at but with a name: opened again by hand, the ERP's PAID no longer closes it. */
        boolean heldOpen = doneAt == null && newest.doneBy() != null;
        if (doneAt != null && !newest.sentAt().isAfter(doneAt)) closedBy = DONE;
        else if (erp != null && "PAID".equals(erp.state())) {
            if (heldOpen) erp = null;
            else closedBy = ERP;
        }
        return new Bill(key, mails, row, closedBy == null, closedBy, DONE.equals(closedBy) ? doneAt : null, newest.doneBy(), erp);
    }

    private String directoryName(Mail mail) {
        if (mail.partyType() == null || mail.partyId() == null) return null;
        InboxDirectory.Party party = directory.party(mail.partyType(), mail.partyId());
        return party == null ? null : party.name();
    }

    /** Open, and its newest mail older than that many days: what {olderThanDays, done:true} ticks. */
    static boolean openOlderThan(Bill bill, int days) {
        return bill.open() && bill.newest().sentAt().isBefore(Instant.now().minus(Duration.ofDays(days)));
    }

    /** EIGEN-BLIK 6: the number beside "Ouder dan 30 dagen afhandelen", counted where the tick is made. */
    static long olderThan30(List<Bill> bills) {
        return bills.stream().filter(bill -> openOlderThan(bill, 30)).count();
    }

    /** The open bills' row ids, for the counts. */
    static List<Long> openIds(List<Bill> bills) {
        return bills.stream().filter(Bill::open).map(bill -> bill.row().id()).toList();
    }

    /** The open bills' row ids with their ERP word, for the change token ("Geboekt", "Op de bank" move it too). */
    static List<String> openMarks(List<Bill> bills) {
        return bills.stream().filter(Bill::open).map(bill -> bill.row().id() + (bill.erp() == null ? ""
                : ":" + bill.erp().state() + ":" + bill.erp().on())).toList();
    }

    /* ================================================================== the page */

    @jakarta.transaction.Transactional
    public ChatSortDtos.BillPage page(String stateText, String cursor, Integer limitAsked) {
        String state = stateText == null || stateText.isBlank() ? "open" : stateText.strip().toLowerCase(Locale.ROOT);
        if (!"open".equals(state) && !"done".equals(state)) throw new BadRequestException("Onbekende staat.");
        int limit = limitAsked == null ? 40 : limitAsked;
        if (limit < 1 || limit > 100) throw new BadRequestException("Het aantal per pagina moet tussen 1 en 100 liggen.");
        String me = inbox.me();
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        List<Bill> all = all(me, boxes);
        long open = all.stream().filter(Bill::open).count();
        boolean wantOpen = "open".equals(state);
        Instant afterAt = null;
        long afterId = 0;
        if (cursor != null && !cursor.isBlank()) {
            try {
                String text = new String(Base64.getUrlDecoder().decode(cursor.strip()), StandardCharsets.UTF_8);
                int bar = text.indexOf('|');
                afterAt = Instant.parse(text.substring(0, bar));
                afterId = Long.parseLong(text.substring(bar + 1));
            } catch (RuntimeException invalid) {
                throw new BadRequestException("Ongeldige cursor.");
            }
        }
        List<Bill> chosen = new ArrayList<>();
        for (Bill bill : all) {
            if (bill.open() != wantOpen) continue;
            if (afterAt != null) {
                int order = bill.newest().sentAt().compareTo(afterAt);
                if (order > 0 || (order == 0 && bill.row().id() >= afterId)) continue;
            }
            chosen.add(bill);
            if (chosen.size() > limit) break;
        }
        boolean more = chosen.size() > limit;
        if (more) chosen = chosen.subList(0, limit);
        String next = null;
        if (more) {
            Bill last = chosen.get(chosen.size() - 1);
            next = Base64.getUrlEncoder().withoutPadding().encodeToString((last.newest().sentAt() + "|" + last.row().id())
                    .getBytes(StandardCharsets.UTF_8));
        }
        return new ChatSortDtos.BillPage(dtos(chosen), next, open, olderThan30(all), null);
    }

    @SuppressWarnings("unchecked")
    private List<ChatSortDtos.Bill> dtos(List<Bill> bills) {
        if (bills.isEmpty()) return List.of();
        List<Long> ids = bills.stream().map(bill -> bill.row().id()).toList();
        Map<Long, List<ChatSortDtos.BillFile>> files = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select id, message_id, file_name, mime_type, size_bytes"
                + " from inbox_attachment where message_id in (:ids) and inline_part = false order by id").setParameter("ids", ids)
                .getResultList()) {
            files.computeIfAbsent(number(row[1]), id -> new ArrayList<>())
                    .add(new ChatSortDtos.BillFile(number(row[0]), (String) row[2], (String) row[3], number(row[4])));
        }
        List<ChatSortDtos.Bill> items = new ArrayList<>(bills.size());
        for (Bill bill : bills) {
            Mail row = bill.row();
            InboxDirectory.Party found = row.partyType() == null || row.partyId() == null ? null
                    : directory.party(row.partyType(), row.partyId());
            String name = found != null ? found.name() : person(row);
            items.add(new ChatSortDtos.Bill(row.id(), row.threadId(), row.chatKey(), name,
                    found == null ? null : new InboxDtos.Party(found.type(), found.id(), found.name()),
                    InboxChats.initials(name), InboxChats.hue(name), new InboxDtos.Address(row.fromName(), row.fromEmail()),
                    row.subject(), clip(row.snippet()), row.sentAt(), row.unread(), files.getOrDefault(row.id(), List.of()),
                    row.hasFiles(), reference(bill), amount(bill), reminder(bill), bill.mails().size(),
                    !InboxThreadEntity.CONVERSATION.equals(row.kind()), bill.open(), bill.closedBy(), bill.doneAt(),
                    doneByName(bill), bill.erp()));
        }
        return items;
    }

    /** B5: the bill as a mail of it carries it (CONTRACT-MAIL "Claude" C2), the same words as its row. */
    ChatSortDtos.MessageBill ofMail(Bill bill) {
        return new ChatSortDtos.MessageBill(bill.row().id(), reference(bill), amount(bill), reminder(bill), bill.mails().size(),
                bill.open(), bill.closedBy(), bill.doneAt(), doneByName(bill), bill.erp());
    }

    private static boolean reminder(Bill bill) {
        Mail row = bill.row();
        return row.reminder() || bill.mails().stream().anyMatch(mail -> mail.reminder() && mail.sentAt().isAfter(row.sentAt()));
    }

    private static String reference(Bill bill) {
        return bill.row().ref() != null ? bill.row().ref()
                : bill.mails().stream().map(Mail::ref).filter(Objects::nonNull).findFirst().orElse(null);
    }

    private static String amount(Bill bill) {
        return bill.row().amount() != null ? bill.row().amount()
                : bill.mails().stream().map(Mail::amount).filter(Objects::nonNull).findFirst().orElse(null);
    }

    private String doneByName(Bill bill) {
        return bill.doneAt() == null || bill.doneBy() == null ? null : names.displayNameFor(bill.doneBy());
    }

    private static String person(Mail mail) {
        if (mail.fromName() != null && !mail.fromName().isBlank()) return mail.fromName().strip();
        if (InboxThreadEntity.CONVERSATION.equals(mail.kind()) && mail.counterpartName() != null && !mail.counterpartName().isBlank()) {
            return mail.counterpartName().strip();
        }
        return mail.fromEmail() == null || mail.fromEmail().isBlank() ? "(onbekend)" : InboxChats.brand(mail.fromEmail());
    }

    private static String clip(String text) {
        if (text == null) return "";
        String plain = text.strip().replaceAll("\\s+", " ");
        return plain.length() <= EXCERPT ? plain : plain.substring(0, EXCERPT - 1).strip() + "…";
    }

    /* ================================================================== ticking */

    /**
     * Ticks or unticks bills: by mails (any mail of a bill; only mails the caller sees and that are a bill in their
     * list) or, with done true, every open bill of the caller whose newest mail is older than olderThanDays. Answers the
     * rows that changed, so undo can send exactly those back.
     */
    @jakarta.transaction.Transactional
    public ChatSortDtos.BillsDone done(ChatSortDtos.BillsDoneInput input) {
        if (input == null || input.done() == null) throw new BadRequestException("Geef op of de betalingen afgehandeld zijn.");
        boolean done = input.done();
        boolean byAge = input.olderThanDays() != null;
        List<Long> asked = input.messageIds() == null ? List.of() : input.messageIds().stream().filter(Objects::nonNull).distinct().toList();
        if (byAge == !asked.isEmpty()) throw new BadRequestException("Kies betalingen of een aantal dagen.");
        if (asked.size() > 1000) throw new BadRequestException("Maximaal 1000 betalingen tegelijk.");
        if (byAge && (!done || input.olderThanDays() < 1 || input.olderThanDays() > 365)) {
            throw new BadRequestException("Ongeldig aantal dagen.");
        }
        String me = inbox.me();
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
        List<Bill> all = all(me, boxes);
        List<Bill> target = new ArrayList<>();
        if (byAge) {
            for (Bill bill : all) if (openOlderThan(bill, input.olderThanDays())) target.add(bill);
        } else {
            Set<Long> wanted = new HashSet<>(asked);
            for (Bill bill : all) if (bill.mails().stream().anyMatch(mail -> wanted.contains(mail.id()))) target.add(bill);
        }
        Instant now = Instant.now();
        List<Long> changed = new ArrayList<>();
        for (Bill bill : target) {
            if (done == bill.open()) {
                /* One statement, so two people ticking the same bill at once both succeed. */
                em.createNativeQuery("insert into inbox_bill (bill_key, done_at, done_by, updated_at) values (:key, :now, :me, :now)"
                                + " on conflict (bill_key) do update set done_at = excluded.done_at, done_by = excluded.done_by,"
                                + " updated_at = excluded.updated_at")
                        .setParameter("key", bill.key()).setParameter("now", now).setParameter("me", me).executeUpdate();
                if (!done) {
                    /* Open again: a bill the ERP finds paid keeps the name (held open by hand), a ticked one is plain. */
                    boolean paid = bill.erp() != null && "PAID".equals(bill.erp().state());
                    em.createNativeQuery("update inbox_bill set done_at = null" + (paid ? "" : ", done_by = null") + " where bill_key = :key")
                            .setParameter("key", bill.key()).executeUpdate();
                }
                changed.add(bill.row().id());
            }
        }
        List<Bill> after = all(me, boxes);
        return new ChatSortDtos.BillsDone(after.stream().filter(Bill::open).count(), olderThan30(after), changed);
    }

    /* ================================================================== the ERP */

    /** One ERP record a number may name; party: whom it was paid to, null when the ERP does not say. */
    private record Record(String state, String key, String label, LocalDate on, String party) {}

    /**
     * The ERP's numbers, blind ("26601234"), read at most every 30 seconds. bank: the outgoing bank lines (id and when
     * booked) by each number their reference names as a whole (its runs of letters and digits, up to four joined:
     * "F-2026/118" is f2026118, a number inside an IBAN is none), oldest first.
     */
    private record ErpNumbers(Map<String, List<Record>> byNumber, Map<String, List<BankLine>> bank, Map<Long, Record> documents) {
        static final ErpNumbers NONE = new ErpNumbers(Map.of(), Map.of(), Map.of());

        /**
         * A record only when its party is the bill's sender (every word of the party in the sender's names or domain);
         * one without a party, for a number of 8 or more that only it carries, gives the word "Geboekt" and never closes
         * the bill (BESLUITEN-MAIL 1 and 3). Two candidates: none.
         */
        ChatSortDtos.BillErp find(String reference, Mail mail, String partyName) {
            Record found = null;
            String number = MailSort.blind(reference);
            if (number.length() >= 4) {
                List<Record> candidates = byNumber.getOrDefault(number, List.of());
                if (!candidates.isEmpty()) {
                    String sender = MailSort.blind(String.join(" ", Objects.toString(mail.fromName(), ""),
                            Objects.toString(stem(InboxDirectory.domainOf(mail.fromEmail())), ""),
                            Objects.toString(mail.counterpartName(), ""), Objects.toString(partyName, "")));
                    List<Record> same = candidates.stream().filter(record -> sameParty(sender, record.party())).toList();
                    if (same.size() == 1) found = same.get(0);
                    else if (same.isEmpty() && number.length() >= 8 && candidates.size() == 1 && candidates.get(0).party() == null) {
                        Record only = candidates.get(0);
                        found = new Record("BOOKED", only.key(), only.label(), only.on(), null);
                    }
                }
            }
            Record document = documents.get(mail.id());
            if (found == null && document != null) found = document;
            if (found != null) return new ChatSortDtos.BillErp(found.state(), found.key(), found.label(), found.on());
            if (number.length() >= 5 && mail.sentAt() != null) {
                for (BankLine line : bank.getOrDefault(number, List.of())) {
                    if (line.booked().isAfter(mail.sentAt())) {
                        /* Apps round (2026-12-18): the transaction itself, so "Op de bank" opens it (ERPDoor.line). */
                        return new ChatSortDtos.BillErp("BANK", "line:" + line.id(), null, line.booked().atZone(InboxService.ZONE).toLocalDate());
                    }
                }
            }
            return null;
        }
    }

    /** An outgoing bank line: its id and when it was booked. */
    private record BankLine(long id, Instant booked) {}

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]{3,}");
    private static final Set<String> LEGAL = Set.of("bv", "bvba", "nv", "vof", "cv", "srl", "sprl", "sa", "sas", "sarl", "ltd", "llc",
            "inc", "gmbh", "ag", "kg", "co", "the", "van", "der", "den", "de", "het", "and", "en", "und", "et");

    /** Every word of the party (3+ letters, no legal form) stands in the sender's names; at least one of 4+. */
    private static boolean sameParty(String sender, String party) {
        if (party == null || sender.isEmpty()) return false;
        var matcher = WORD.matcher(party.toLowerCase(Locale.ROOT));
        boolean any = false;
        while (matcher.find()) {
            String word = MailSort.blind(matcher.group());
            if (word.length() < 3 || LEGAL.contains(word)) continue;
            if (!sender.contains(word)) return false;
            if (word.length() >= 4) any = true;
        }
        return any;
    }

    /** "esta-logistics.example" -> "esta-logistics" (a public mail domain says nothing). */
    private static String stem(String domain) {
        if (domain == null || InboxDirectory.isPublicDomain(domain)) return null;
        int dot = domain.lastIndexOf('.');
        return dot > 0 ? domain.substring(0, dot) : domain;
    }

    /** Each run of letters and digits, and up to four runs joined, of 5+ characters. */
    private static Set<String> numbersIn(String text) {
        Set<String> found = new HashSet<>();
        String[] runs = text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+");
        for (int from = 0; from < runs.length; from++) {
            StringBuilder joined = new StringBuilder();
            for (int to = from; to < runs.length && to < from + 4; to++) {
                joined.append(runs[to]);
                if (joined.length() >= 5) found.add(joined.toString());
            }
        }
        return found;
    }

    private ErpNumbers erpNumbers() {
        ErpNumbers kept = erp;
        Instant at = erpAt;
        if (kept != null && at != null && at.plus(ERP_FOR).isAfter(Instant.now())) return kept;
        ErpNumbers read;
        try {
            read = readErp();
        } catch (RuntimeException failure) {
            org.jboss.logging.Logger.getLogger(MailBills.class).warnf("Inbox: the ERP's numbers were not read (%s)",
                    failure.getClass().getSimpleName());
            read = kept == null ? ErpNumbers.NONE : kept;
        }
        erp = read;
        erpAt = Instant.now();
        return read;
    }

    @SuppressWarnings("unchecked")
    private ErpNumbers readErp() {
        Map<String, List<Record>> byNumber = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select id, reference, party, paid_on, cost_date from company_cost"
                + " where reference is not null").getResultList()) {
            String number = MailSort.blind((String) row[1]);
            if (number.length() < 4) continue;
            LocalDate paid = date(row[3]);
            byNumber.computeIfAbsent(number, key -> new ArrayList<>()).add(new Record(paid != null ? "PAID" : "BOOKED",
                    "cost:" + number(row[0]), "Kost", paid != null ? paid : date(row[4]), (String) row[2]));
        }
        Map<Long, BigDecimal[]> paidByInvoice = new HashMap<>();
        Set<Long> settled = new HashSet<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select p.invoice_id, p.amount, p.settles_stream, p.currency,"
                + " i.currency from purchase_payment p join purchase_invoice i on i.id = p.invoice_id").getResultList()) {
            long invoice = number(row[0]);
            if (Boolean.TRUE.equals(row[2])) settled.add(invoice);
            if (row[1] != null && Objects.equals(row[3], row[4])) {
                paidByInvoice.computeIfAbsent(invoice, key -> new BigDecimal[] {BigDecimal.ZERO})[0] =
                        paidByInvoice.get(invoice)[0].add((BigDecimal) row[1]);
            }
        }
        /* payee is the payment stream: only the supplier's own invoice names whom it was paid to. */
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select i.id, i.number, i.amount, i.invoice_date, o.number,"
                + " case when i.payee = 'SUPPLIER' then s.name end from purchase_invoice i left join purchase_order o on o.id = i.order_id"
                + " left join supplier s on s.id = o.supplierid where i.number is not null").getResultList()) {
            String number = MailSort.blind((String) row[1]);
            if (number.length() < 4) continue;
            long id = number(row[0]);
            BigDecimal amount = (BigDecimal) row[2];
            BigDecimal paid = paidByInvoice.containsKey(id) ? paidByInvoice.get(id)[0] : BigDecimal.ZERO;
            boolean isPaid = settled.contains(id) || (amount != null && amount.signum() > 0 && paid.compareTo(amount) >= 0);
            byNumber.computeIfAbsent(number, key -> new ArrayList<>()).add(new Record(isPaid ? "PAID" : "BOOKED", "pi:" + id,
                    row[4] == null ? "Inkoop" : (String) row[4], date(row[3]), (String) row[5]));
        }
        Map<Long, Record> documents = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select d.label, o.number, d.orderid from purchase_document d"
                + " left join purchase_order o on o.id = d.orderid where d.label like 'Mail · %'").getResultList()) {
            try {
                long message = Long.parseLong(((String) row[0]).substring("Mail · ".length()).strip());
                documents.put(message, new Record("BOOKED", row[2] == null ? null : "po:" + number(row[2]),
                        row[1] == null ? "Inkoop" : (String) row[1], null, null));
            } catch (RuntimeException unreadable) {
                /* A label of another shape names no mail. */
            }
        }
        Map<String, List<BankLine>> bank = new HashMap<>();
        for (Object[] line : (List<Object[]>) em.createNativeQuery("select reference, booked_at, id from bank_statement_line"
                        + " where reference is not null and amount_eur < 0 and booked_at >= :since order by booked_at")
                .setParameter("since", Instant.now().minus(WINDOW.multipliedBy(2))).getResultList()) {
            Instant booked = instant(line[1]);
            if (booked == null) continue;
            BankLine found = new BankLine(number(line[2]), booked);
            for (String number : numbersIn((String) line[0])) bank.computeIfAbsent(number, key -> new ArrayList<>()).add(found);
        }
        return new ErpNumbers(byNumber, bank, documents);
    }

    /* ================================================================== values */

    static long number(Object value) {
        return ((Number) value).longValue();
    }

    static Instant instant(Object value) {
        if (value == null) return null;
        if (value instanceof Instant at) return at;
        if (value instanceof Timestamp at) return at.toInstant();
        if (value instanceof OffsetDateTime at) return at.toInstant();
        if (value instanceof java.time.LocalDateTime at) return at.atZone(java.time.ZoneOffset.UTC).toInstant();
        return null;
    }

    static LocalDate date(Object value) {
        if (value == null) return null;
        if (value instanceof LocalDate day) return day;
        if (value instanceof java.sql.Date day) return day.toLocalDate();
        return null;
    }
}
