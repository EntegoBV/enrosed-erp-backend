package be.enrosed.finance.matching;

import be.enrosed.finance.banking.BankStatementLineEntity;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.security.CurrentActor;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Bank matching with Claude (2026-12-08): for an open bank line the rules could not place, the screen sends the
 * candidates it built from fresh data and Claude names at most one of them. This service keeps that answer, one row per
 * line, so every screen shows the same suggestion and a line is asked once. It links nothing, books nothing and pays
 * nothing: it reads the line and counts its links with JPQL, calls no service of banking, costs, sourcing or sales, and
 * writes only `bank_ai_match`. Accepting a pick is the transaction's own Koppelen, by a person's click.
 *
 * Reads and writes each run in a transaction of their own; the question to Claude runs outside any. One question at a
 * time for the whole server, at most `enrosed.finance.ai.per-hour` an hour and `per-day` a day (in memory): a loop
 * never becomes a bill.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class BankAiMatchService {
    static final String PICKED = "PICKED";
    static final String NONE = "NONE";
    static final String REFUSED = "REFUSED";
    static final int MAX_CANDIDATES = 25;
    private static final Pattern KEY = Pattern.compile("^(cost|costpay|sales|salespay|container|purchase|odoo):[A-Za-z0-9:_-]{1,60}$");
    private static final Pattern DAY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final ZoneId BRUSSELS = ZoneId.of("Europe/Brussels");
    private static final long HOUR_NANOS = Duration.ofHours(1).toNanos();
    private static final long DAY_NANOS = Duration.ofDays(1).toNanos();
    private static final long WAIT_SECONDS = 15;
    private static final List<String> LINK_ENTITIES = List.of("PurchasePaymentEntity", "CostPaymentEntity", "CompanyCostEntity");

    private static final String NOT_ON = "AI-suggesties voor banktransacties staan hier niet aan.";
    private static final String LINKED = "Deze banktransactie is al gekoppeld of geboekt.";
    private static final String CHANGED = "Deze banktransactie veranderde intussen. Er is niets bewaard.";
    private static final String BUSY = "Claude is nog met een andere banktransactie bezig. Probeer het zo opnieuw.";

    @Inject EntityManager em;
    @Inject BankAiClient claude;
    @Inject CurrentActor actor;
    @ConfigProperty(name = "enrosed.finance.ai.per-hour", defaultValue = "60") int perHour;
    @ConfigProperty(name = "enrosed.finance.ai.per-day", defaultValue = "300") int perDay;

    /** The single slot: one question to Claude at a time, whoever asks. */
    private final Semaphore slot = new Semaphore(1);
    /** When each question of the last day left (System.nanoTime); lost on a restart. */
    private final Deque<Long> sent = new ArrayDeque<>();

    /** A candidate as checked and cleaned; its amount stays on this server. */
    private record Offer(String key, String kind, String title, String party, String number, BigDecimal amountEur,
                         String date, int earlier) {}

    /** The line as read in one transaction, with the answer stored for it (null when none). */
    private record LineState(String fingerprint, BigDecimal amountEur, LocalDate booked, String counterparty,
                             String reference, String storedFingerprint, BankAiResource.Answer stored) {}

    /** The answer after the re-checks: only an outcome PICKED carries a key (from our own list), a confidence and a known signal. */
    private record Verdict(String outcome, String pickKey, String confidence, String signal) {}

    /* ------------------------------------------------------------------ the overview */

    /** Every stored answer whose line still exists and reads as it did when asked; one query, no writes. */
    public BankAiResource.Overview overview() {
        if (!claude.available()) return new BankAiResource.Overview(false, List.of());
        List<BankAiResource.Answer> answers = QuarkusTransaction.requiringNew().call(() -> {
            List<BankAiResource.Answer> current = new ArrayList<>();
            List<Object[]> rows = em.createQuery("select m, b.amountEur, b.bookedAt, b.account, b.reference, b.counterparty"
                    + " from BankAiMatchEntity m, BankStatementLineEntity b where b.id = m.lineId order by m.lineId", Object[].class)
                    .getResultList();
            for (Object[] row : rows) {
                BankAiMatchEntity match = (BankAiMatchEntity) row[0];
                String now = fingerprint((BigDecimal) row[1], (Instant) row[2], (String) row[3], (String) row[4], (String) row[5]);
                if (now.equals(match.lineFingerprint)) current.add(answer(match));
            }
            return current;
        });
        return new BankAiResource.Overview(true, answers);
    }

    /* ------------------------------------------------------------------ a question */

    public BankAiResource.Answer ask(long lineId, BankAiResource.AskRequest request) {
        /* 1. Only with a key and the feature on. */
        if (!claude.available()) throw new BusinessRuleException(NOT_ON);
        /* 2. The request: 1 to 25 candidates, each checked and cleaned. */
        List<Offer> offers = validated(request);
        List<String> keys = offers.stream().map(Offer::key).toList();
        String me = cut(actor.name(), 100);
        /* 3 and 4. The line (404), never a linked one; an answer already stored for this content stands. */
        BankAiResource.Answer kept = reusable(QuarkusTransaction.requiringNew().call(() -> lineState(lineId)), keys);
        if (kept != null) return kept;
        /* 5. The caps, then the single slot. */
        refuseAboveCaps(false);
        boolean taken;
        try {
            taken = slot.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new BusinessRuleException(BUSY);
        }
        if (!taken) throw new BusinessRuleException(BUSY);
        try {
            /* Read again inside the slot: another screen may have asked for this line while this one waited. */
            LineState line = QuarkusTransaction.requiringNew().call(() -> lineState(lineId));
            kept = reusable(line, keys);
            if (kept != null) return kept;
            refuseAboveCaps(true);
            /* 6. The prompt and the question, outside any transaction. */
            BankAiPrompt.Line said = new BankAiPrompt.Line(line.amountEur().signum() < 0, line.booked(), line.counterparty(), line.reference());
            List<BankAiPrompt.Option> options = offers.stream().map(offer -> new BankAiPrompt.Option(offer.kind(), offer.title(),
                    offer.party(), offer.number(), offer.date(), BankAiPrompt.amountWord(line.amountEur(), offer.amountEur()), offer.earlier())).toList();
            BankAiClient.Reply reply = claude.ask(lineId, BankAiPrompt.SYSTEM, BankAiPrompt.user(BankAiPrompt.tag(), said, options));
            /* 7. The re-checks. */
            Verdict verdict = verdict(reply, offers);
            /* 8. Stored only when the line still reads the same and is still open. */
            return QuarkusTransaction.requiringNew().call(() -> store(lineId, line.fingerprint(), keys, verdict, reply, me));
        } finally {
            /* 9. */
            slot.release();
        }
    }

    /* ------------------------------------------------------------------ "Niet juist" */

    public BankAiResource.Answer dismiss(long lineId) {
        String me = cut(actor.name(), 100);
        return QuarkusTransaction.requiringNew().call(() -> {
            BankAiMatchEntity row = em.find(BankAiMatchEntity.class, lineId, LockModeType.PESSIMISTIC_WRITE);
            if (row == null) throw new NotFoundException("Er is geen AI-suggestie voor deze banktransactie.");
            if (row.dismissedAt == null) {
                row.dismissedAt = Instant.now();
                row.dismissedBy = me;
            }
            return answer(row);
        });
    }

    /* ------------------------------------------------------------------ the steps */

    private static List<Offer> validated(BankAiResource.AskRequest request) {
        List<BankAiResource.Candidate> candidates = request == null ? null : request.candidates();
        if (candidates == null || candidates.isEmpty() || candidates.size() > MAX_CANDIDATES)
            throw new BusinessRuleException("Stuur 1 tot 25 mogelijke documenten mee.");
        Set<String> seen = new HashSet<>();
        List<Offer> offers = new ArrayList<>();
        for (BankAiResource.Candidate candidate : candidates) {
            if (candidate == null || candidate.key() == null || !KEY.matcher(candidate.key()).matches())
                throw new BusinessRuleException("Een mogelijk document heeft een ongeldige sleutel.");
            if (!seen.add(candidate.key())) throw new BusinessRuleException("Een mogelijk document staat er twee keer in.");
            if (candidate.kind() == null || !BankAiPrompt.KIND_WORDS.containsKey(candidate.kind()))
                throw new BusinessRuleException("Een mogelijk document heeft een onbekende soort.");
            if (candidate.amountEur() == null || candidate.amountEur().signum() <= 0)
                throw new BusinessRuleException("Een mogelijk document heeft geen geldig bedrag.");
            String date = candidate.date() == null || candidate.date().isBlank() ? null : candidate.date().strip();
            if (date != null && !validDay(date)) throw new BusinessRuleException("Een mogelijk document heeft een ongeldige datum.");
            if (candidate.earlier() == null || candidate.earlier() < 0 || candidate.earlier() > 999)
                throw new BusinessRuleException("Een mogelijk document heeft een ongeldig aantal eerdere koppelingen.");
            offers.add(new Offer(candidate.key(), candidate.kind(),
                    BankAiPrompt.safe(candidate.title(), BankAiPrompt.MAX_TITLE, true),
                    BankAiPrompt.safe(candidate.party(), BankAiPrompt.MAX_PARTY, true),
                    BankAiPrompt.safe(candidate.number(), BankAiPrompt.MAX_NUMBER, true),
                    candidate.amountEur(), date, candidate.earlier()));
        }
        return offers;
    }

    private static boolean validDay(String date) {
        if (!DAY.matcher(date).matches()) return false;
        try {
            LocalDate.parse(date);
            return true;
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    private LineState lineState(long lineId) {
        BankStatementLineEntity line = em.find(BankStatementLineEntity.class, lineId);
        if (line == null) throw new NotFoundException("Banktransactie", lineId);
        if (linked(line)) throw new BusinessRuleException(LINKED);
        if (line.amountEur == null || line.amountEur.signum() == 0) throw new BusinessRuleException("Deze banktransactie heeft geen bedrag.");
        BankAiMatchEntity row = em.find(BankAiMatchEntity.class, lineId);
        return new LineState(fingerprint(line), line.amountEur, day(line), line.counterparty, line.reference,
                row == null ? null : row.lineFingerprint, row == null ? null : answer(row));
    }

    /** The stored answer when it still covers this question: same content and "Niet juist", declined, or every key asked before. */
    private static BankAiResource.Answer reusable(LineState line, List<String> keys) {
        BankAiResource.Answer stored = line.stored();
        if (stored == null || !line.fingerprint().equals(line.storedFingerprint())) return null;
        if (stored.dismissed() || REFUSED.equals(stored.outcome()) || new HashSet<>(stored.candidateKeys()).containsAll(keys)) return stored;
        return null;
    }

    /**
     * A refusal is kept as REFUSED and never asked again for this content. A number outside the list counts as 0 and
     * the key always comes from our own copy of the list, never from the model's text. Only HIGH or MEDIUM makes a pick.
     * Confidence and signal describe a pick, so NONE keeps neither: counts per confidence read real picks only.
     */
    private static Verdict verdict(BankAiClient.Reply reply, List<Offer> offers) {
        if (reply.refused()) return new Verdict(REFUSED, null, null, null);
        BankAiPrompt.Pick pick = reply.pick();
        /* Set.of(...).contains(null) throws, so a missing word is tested first. */
        String confidence = upper(pick.confidence());
        if (confidence != null && !BankAiPrompt.CONFIDENCES.contains(confidence)) confidence = null;
        String signal = upper(pick.signal());
        if (signal != null && !BankAiPrompt.SIGNALS.contains(signal)) signal = null;
        int chosen = pick.candidate();
        boolean listed = chosen >= 1 && chosen <= offers.size();
        boolean sure = "HIGH".equals(confidence) || "MEDIUM".equals(confidence);
        if (!listed || !sure) return new Verdict(NONE, null, null, null);
        return new Verdict(PICKED, offers.get(chosen - 1).key(), confidence, signal);
    }

    private BankAiResource.Answer store(long lineId, String fingerprint, List<String> keys, Verdict verdict,
                                        BankAiClient.Reply reply, String me) {
        BankStatementLineEntity line = em.find(BankStatementLineEntity.class, lineId);
        if (line == null) throw new NotFoundException("Banktransactie", lineId);
        if (linked(line) || !fingerprint(line).equals(fingerprint)) throw new BusinessRuleException(CHANGED);
        BankAiMatchEntity row = em.find(BankAiMatchEntity.class, lineId, LockModeType.PESSIMISTIC_WRITE);
        /* "Niet juist" given while Claude was asked: the person's word stands. */
        if (row != null && row.dismissedAt != null && fingerprint.equals(row.lineFingerprint)) return answer(row);
        boolean created = row == null;
        if (created) {
            row = new BankAiMatchEntity();
            row.lineId = lineId;
        }
        row.lineFingerprint = fingerprint;
        row.candidateKeys = String.join(",", keys);
        row.pickKey = verdict.pickKey();
        row.confidence = verdict.confidence();
        row.pickSignal = verdict.signal();
        row.outcome = verdict.outcome();
        row.model = cut(reply.model(), 60);
        row.inputTokens = tokens(reply.inputTokens());
        row.outputTokens = tokens(reply.outputTokens());
        row.askedAt = Instant.now();
        row.askedBy = me;
        row.dismissedAt = null;
        row.dismissedBy = null;
        if (created) em.persist(row);
        return answer(row);
    }

    /* ------------------------------------------------------------------ the caps */

    /** Refuses above the hour or day cap; with `note` the question is counted when it may go. */
    private void refuseAboveCaps(boolean note) {
        long now = System.nanoTime();
        synchronized (sent) {
            while (!sent.isEmpty() && now - sent.peekFirst() >= DAY_NANOS) sent.pollFirst();
            long lastHour = sent.stream().filter(at -> now - at < HOUR_NANOS).count();
            if (lastHour >= perHour) throw new BusinessRuleException("Er gingen dit uur al veel vragen naar Claude. Probeer het later opnieuw.");
            if (sent.size() >= perDay) throw new BusinessRuleException("Er gingen vandaag al veel vragen naar Claude. Probeer het later opnieuw.");
            if (note) sent.addLast(now);
        }
    }

    /* ------------------------------------------------------------------ small parts */

    /** Linked or booked: a "Boeken als", a sales receipt, a TICA settlement, or a purchase payment, cost payment or older cost link. */
    private boolean linked(BankStatementLineEntity line) {
        if (line.classification != null || line.salesPaymentId != null || line.ticaSettlementId != null) return true;
        for (String entity : LINK_ENTITIES) {
            Long count = em.createQuery("select count(p) from " + entity + " p where p.bankStatementLineId = :line", Long.class)
                    .setParameter("line", line.id).getSingleResult();
            if (count != null && count > 0) return true;
        }
        return false;
    }

    private static String fingerprint(BankStatementLineEntity line) {
        return fingerprint(line.amountEur, line.bookedAt, line.account, line.reference, line.counterparty);
    }

    /** sha-256 of amount|booked_at|account|reference|counterparty, hex. */
    static String fingerprint(BigDecimal amountEur, Instant bookedAt, String account, String reference, String counterparty) {
        String text = String.join("|", amountEur == null ? "" : amountEur.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                bookedAt == null ? "" : bookedAt.toString(), account == null ? "" : account, reference == null ? "" : reference,
                counterparty == null ? "" : counterparty);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 is not available", missing);
        }
    }

    /** The booking day in the line's own time zone (Odoo lines are stamped 00:00 Brussels). */
    private static LocalDate day(BankStatementLineEntity line) {
        ZoneId zone = BRUSSELS;
        try {
            if (line.timeZone != null && !line.timeZone.isBlank()) zone = ZoneId.of(line.timeZone.strip());
        } catch (DateTimeException unknown) {
            zone = BRUSSELS;
        }
        return line.bookedAt == null ? null : line.bookedAt.atZone(zone).toLocalDate();
    }

    static BankAiResource.Answer answer(BankAiMatchEntity row) {
        List<String> keys = row.candidateKeys == null || row.candidateKeys.isBlank() ? List.of() : List.of(row.candidateKeys.split(","));
        return new BankAiResource.Answer(row.lineId, keys, row.pickKey, row.confidence, row.pickSignal, row.outcome,
                row.dismissedAt != null, row.askedAt);
    }

    private static String upper(String value) {
        return value == null ? null : value.strip().toUpperCase(Locale.ROOT);
    }

    private static Integer tokens(long count) {
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, count));
    }

    private static String cut(String value, int max) {
        String text = value == null ? "" : value.strip();
        return text.length() <= max ? text : text.substring(0, max);
    }
}
