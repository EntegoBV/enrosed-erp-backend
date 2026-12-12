package be.enrosed.finance.assist;

import be.enrosed.shared.BusinessRuleException;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Extra AI on Bank and Transacties (2026-12-10). Proposals: the bank text of up to 25 lines goes to Claude, masked as
 * the bank AI masks it, with the Aan wie names; back come a proposed Aan wie, category, description, country, VAT
 * regime, deductibility kind and one Dutch line on what the transaction is. Question: only the question, today's date
 * and the Aan wie names go to Claude; back comes a filter that the screen runs over its own data. Never an amount, an
 * account or a card number.
 *
 * Nothing is stored, linked or booked: the lines are read in a short transaction of their own (columns only, no entity
 * kept), Claude is asked outside any, and booking stays the screen's own button. At most
 * `enrosed.finance.assist.per-hour` requests an hour and `per-day` a day for both endpoints together, counted in memory
 * apart from the bank AI and Factuur lezen.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class BankAssistService {
    private static final Logger LOG = Logger.getLogger(BankAssistService.class);
    static final int MAX_LINES = 25;
    static final int MAX_PARTIES = 400;
    private static final int MAX_WORDS = 6;
    private static final int MAX_FILTER_PARTIES = 6;
    private static final int MAX_CATEGORIES = 4;
    private static final int MAX_MERCHANT = 120;
    private static final int MAX_DESCRIPTION = 80;
    private static final int MAX_EXPLANATION = 160;
    private static final int MAX_TITLE = 80;
    private static final int MAX_WORD = 40;
    private static final int DEFAULT_LIMIT = 10;
    private static final int MAX_LIMIT = 50;
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000000");
    private static final ZoneId BRUSSELS = ZoneId.of("Europe/Brussels");
    private static final long HOUR_NANOS = Duration.ofHours(1).toNanos();
    private static final long DAY_NANOS = Duration.ofDays(1).toNanos();
    private static final Set<String> COUNTRIES = Set.of(Locale.getISOCountries());
    private static final Pattern DAY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    /* A masked card number ('5559 20XX XXXX 3069'), and any run of six digits or more (spaces, dots, dashes between). */
    private static final Pattern CARD = Pattern.compile("\\d{4} ?\\d{2}[Xx*]{2} ?[Xx*]{4} ?\\d{4}");
    private static final Pattern DIGIT_RUN = Pattern.compile("\\d(?:[ .\\-]?\\d){5,}");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\[(?:rekening|nummer|bedrag)]", Pattern.CASE_INSENSITIVE);

    static final String BAD_LINES = "Kies 1 tot 25 transacties.";
    static final String BAD_PARTIES = "Stuur hoogstens 400 namen mee.";
    static final String BAD_QUESTION = "Stel een vraag van hoogstens 300 tekens.";
    static final String BAD_TODAY = "De datum van vandaag is ongeldig.";
    static final String FAILED = "De AI kon geen voorstel maken.";
    static final String TOO_MANY = "Even te veel vragen aan de AI. Probeer het straks opnieuw.";
    static final String NOT_UNDERSTOOD = "Dat kan ik niet uit je bank halen";

    @Inject EntityManager em;
    @Inject BankAssistClient claude;
    @ConfigProperty(name = "enrosed.finance.assist.per-hour", defaultValue = "120") int perHour;
    @ConfigProperty(name = "enrosed.finance.assist.per-day", defaultValue = "600") int perDay;

    /** When each request of the last day left (System.nanoTime); lost on a restart. */
    private final Deque<Long> sent = new ArrayDeque<>();

    /** The Aan wie names as they go into the prompt, and the way back from what the model says to the name as sent. */
    record Parties(List<BankAssistPrompt.Party> prompt, Map<String, String> byKey) {
        List<String> names() {
            return prompt.stream().map(BankAssistPrompt.Party::name).toList();
        }

        /** The name exactly as the screen sent it, when the model's word is one of the list (case-insensitive); else null. */
        String given(String said) {
            if (said == null) return null;
            return byKey.get(key(said));
        }
    }

    public BankAssistResource.Status status() {
        return new BankAssistResource.Status(claude.available());
    }

    /* ------------------------------------------------------------------ proposals */

    public BankAssistResource.Proposals proposals(BankAssistResource.ProposalsRequest request) {
        if (!claude.available()) throw new BusinessRuleException(FAILED);
        List<Long> asked = lineIds(request == null ? null : request.lineIds());
        Parties parties = parties(request == null ? null : request.parties());
        List<BankAssistPrompt.Line> lines = QuarkusTransaction.requiringNew().call(() -> lines(asked));
        if (lines.isEmpty()) return new BankAssistResource.Proposals(claude.model(), List.of());
        refuseAboveCaps();
        BankAssistClient.Reply<BankAssistPrompt.ProposalList> reply;
        try {
            reply = claude.proposals(BankAssistPrompt.proposalsUser(BankAssistPrompt.tag(), lines, parties.prompt()), lines.size());
        } catch (BankAssistClient.AssistFailed failed) {
            throw new BusinessRuleException(FAILED);
        }
        try {
            return cleanedProposals(reply.model(), reply.answer(), lines.stream().map(BankAssistPrompt.Line::id).toList(), parties);
        } catch (RuntimeException unreadable) {
            LOG.warnf("Bank assist: the proposals by %s could not be checked (%s)", reply.model(), unreadable.getClass().getSimpleName());
            throw new BusinessRuleException(FAILED);
        }
    }

    /** 1 to 25 different ids; nulls and repeats are dropped first. */
    private static List<Long> lineIds(List<Long> said) {
        if (said == null) throw refusal(400, BAD_LINES);
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (Long id : said) if (id != null) ids.add(id);
        if (ids.isEmpty() || ids.size() > MAX_LINES) throw refusal(400, BAD_LINES);
        return List.copyOf(ids);
    }

    /** At most 400 parties; a blank name or one over 120 characters is left out, a name repeated (any case) counts once. */
    static Parties parties(List<BankAssistResource.Party> said) {
        if (said == null) return new Parties(List.of(), Map.of());
        if (said.size() > MAX_PARTIES) throw refusal(400, BAD_PARTIES);
        List<BankAssistPrompt.Party> prompt = new ArrayList<>();
        Map<String, String> byKey = new HashMap<>();
        for (BankAssistResource.Party party : said) {
            if (party == null) continue;
            String name = usableName(party.name());
            if (name == null) continue;
            String clean = BankAssistPrompt.partyName(name);
            if (clean.isEmpty() || byKey.putIfAbsent(key(clean), name) != null) continue;
            prompt.add(new BankAssistPrompt.Party(clean, BankAssistPrompt.partyCategory(party.category()),
                    BankAssistPrompt.partyRegime(party.vatRegime())));
        }
        return new Parties(List.copyOf(prompt), Map.copyOf(byKey));
    }

    /** Names only, for a question: the same rules. */
    static Parties partyNames(List<String> said) {
        if (said == null) return new Parties(List.of(), Map.of());
        if (said.size() > MAX_PARTIES) throw refusal(400, BAD_PARTIES);
        return parties(said.stream().map(name -> new BankAssistResource.Party(name, null, null)).toList());
    }

    private static String usableName(String name) {
        if (name == null) return null;
        String stripped = name.strip();
        return stripped.isEmpty() || stripped.length() > BankAssistPrompt.MAX_PARTY ? null : stripped;
    }

    /** The asked lines that exist, in the order asked: columns only, nothing managed, nothing written. */
    private List<BankAssistPrompt.Line> lines(List<Long> ids) {
        List<Object[]> rows = em.createQuery("select b.id, b.amountEur, b.bookedAt, b.timeZone, b.counterparty, b.reference"
                + " from BankStatementLineEntity b where b.id in :ids", Object[].class).setParameter("ids", ids).getResultList();
        Map<Long, BankAssistPrompt.Line> found = new HashMap<>();
        for (Object[] row : rows) {
            long id = (Long) row[0];
            BigDecimal amount = (BigDecimal) row[1];
            Boolean moneyOut = amount == null || amount.signum() == 0 ? null : amount.signum() < 0;
            found.put(id, new BankAssistPrompt.Line(id, moneyOut, day((Instant) row[2], (String) row[3]), (String) row[4], (String) row[5]));
        }
        return ids.stream().map(found::get).filter(line -> line != null).toList();
    }

    /**
     * The post-check: a proposal only for a line asked, at most once, in the order asked; `party` only as one of the
     * names sent (else null); a category, VAT regime or deductibility kind outside its list is null and makes the
     * confidence LOW; a country only as an ISO code; strings clamped, the merchant without numbers.
     */
    static BankAssistResource.Proposals cleanedProposals(String model, BankAssistPrompt.ProposalList raw, List<Long> asked, Parties parties) {
        Map<Long, Integer> order = new HashMap<>();
        for (int index = 0; index < asked.size(); index++) order.putIfAbsent(asked.get(index), index);
        Map<Long, BankAssistResource.Proposal> kept = new LinkedHashMap<>();
        List<BankAssistPrompt.Proposal> said = raw == null || raw.proposals() == null ? List.of() : raw.proposals();
        for (BankAssistPrompt.Proposal one : said) {
            if (one == null || !order.containsKey(one.lineId()) || kept.containsKey(one.lineId())) continue;
            boolean doubt = false;
            String category = code(value(one.category()));
            if (category != null && !BankAssistPrompt.CATEGORIES.contains(category)) {
                category = null;
                doubt = true;
            }
            String regime = code(value(one.vatRegime()));
            if (regime != null && !BankAssistPrompt.REGIMES.contains(regime)) {
                regime = null;
                doubt = true;
            }
            String expense = code(value(one.expenseType()));
            if (expense != null && !BankAssistPrompt.EXPENSE_TYPES.contains(expense)) {
                expense = null;
                doubt = true;
            }
            String confidence = code(one.confidence());
            if (doubt || confidence == null || !BankAssistPrompt.CONFIDENCES.contains(confidence)) confidence = "LOW";
            kept.put(one.lineId(), new BankAssistResource.Proposal(
                    one.lineId(),
                    merchant(one.merchant()),
                    parties.given(text(value(one.party()), BankAssistPrompt.MAX_PARTY)),
                    category,
                    orEmpty(text(one.description(), MAX_DESCRIPTION)),
                    orEmpty(text(one.explanation(), MAX_EXPLANATION)),
                    country(value(one.country())),
                    regime,
                    expense,
                    one.bankFee(),
                    one.personal(),
                    confidence));
        }
        List<BankAssistResource.Proposal> proposals = new ArrayList<>(kept.values());
        proposals.sort(Comparator.comparingInt(proposal -> order.get(proposal.lineId())));
        return new BankAssistResource.Proposals(model, List.copyOf(proposals));
    }

    /* ------------------------------------------------------------------ a question */

    public BankAssistResource.Answer question(BankAssistResource.QuestionRequest request) {
        if (!claude.available()) throw new BusinessRuleException(FAILED);
        String question = request == null || request.question() == null ? "" : request.question().strip();
        if (question.isEmpty() || question.length() > BankAssistPrompt.MAX_QUESTION) throw refusal(400, BAD_QUESTION);
        LocalDate today = today(request.today());
        Parties parties = partyNames(request.parties());
        refuseAboveCaps();
        BankAssistClient.Reply<BankAssistPrompt.Filter> reply;
        try {
            reply = claude.question(BankAssistPrompt.questionUser(BankAssistPrompt.tag(), today, question, parties.names()));
        } catch (BankAssistClient.AssistFailed failed) {
            throw new BusinessRuleException(FAILED);
        }
        try {
            return cleanedAnswer(reply.model(), reply.answer(), parties, question);
        } catch (RuntimeException unreadable) {
            LOG.warnf("Bank assist: the filter by %s could not be checked (%s)", reply.model(), unreadable.getClass().getSimpleName());
            throw new BusinessRuleException(FAILED);
        }
    }

    /** yyyy-MM-dd as sent; the server's day in Brussels when empty. */
    private static LocalDate today(String said) {
        if (said == null || said.isBlank()) return LocalDate.now(BRUSSELS);
        String value = said.strip();
        if (!DAY.matcher(value).matches()) throw refusal(400, BAD_TODAY);
        try {
            LocalDate day = LocalDate.parse(value);
            if (day.getYear() < 2000 || day.getYear() > 2100) throw refusal(400, BAD_TODAY);
            return day;
        } catch (DateTimeParseException invalid) {
            throw refusal(400, BAD_TODAY);
        }
    }

    /**
     * The post-check: dates ISO or null (swapped when the wrong way round), parties only as names sent, categories only
     * codes of the list, words lower case, amounts positive with two decimals, enums valid (else ALL, ALL, LIST), the
     * limit 1 to 50 (10 when missing). Not understood: only the title.
     */
    static BankAssistResource.Answer cleanedAnswer(String model, BankAssistPrompt.Filter raw, Parties parties, String question) {
        String title = text(raw.title(), MAX_TITLE);
        if (!raw.understood()) {
            return new BankAssistResource.Answer(model, false, title == null ? NOT_UNDERSTOOD : title, null, null, null,
                    List.of(), List.of(), List.of(), null, null, null, null, null);
        }
        if (title == null) title = Optional.ofNullable(text(question, MAX_TITLE)).orElse("Je vraag");
        String from = day(value(raw.from()));
        String to = day(value(raw.to()));
        if (from != null && to != null && from.compareTo(to) > 0) {
            String earlier = to;
            to = from;
            from = earlier;
        }
        BigDecimal min = amount(value(raw.minAmount()));
        BigDecimal max = amount(value(raw.maxAmount()));
        if (min != null && max != null && min.compareTo(max) > 0) {
            BigDecimal lower = max;
            max = min;
            min = lower;
        }
        int limit = raw.limit() < 1 ? DEFAULT_LIMIT : Math.min(raw.limit(), MAX_LIMIT);
        return new BankAssistResource.Answer(model, true, title,
                oneOf(raw.direction(), BankAssistPrompt.DIRECTIONS, "ALL"),
                from, to,
                words(raw.words()),
                filterParties(raw.parties(), parties),
                categories(raw.categories()),
                min, max,
                oneOf(raw.status(), BankAssistPrompt.STATUSES, "ALL"),
                oneOf(raw.show(), BankAssistPrompt.SHOWS, "LIST"),
                limit);
    }

    private static List<String> words(List<String> said) {
        if (said == null) return List.of();
        Set<String> kept = new LinkedHashSet<>();
        for (String one : said) {
            String word = text(one, MAX_WORD);
            if (word == null) continue;
            word = word.toLowerCase(Locale.ROOT);
            if (word.length() < 2) continue;
            kept.add(word);
            if (kept.size() == MAX_WORDS) break;
        }
        return List.copyOf(kept);
    }

    private static List<String> filterParties(List<String> said, Parties parties) {
        if (said == null) return List.of();
        Set<String> kept = new LinkedHashSet<>();
        for (String one : said) {
            String name = parties.given(text(one, BankAssistPrompt.MAX_PARTY));
            if (name == null) continue;
            kept.add(name);
            if (kept.size() == MAX_FILTER_PARTIES) break;
        }
        return List.copyOf(kept);
    }

    private static List<String> categories(Collection<String> said) {
        if (said == null) return List.of();
        Set<String> kept = new LinkedHashSet<>();
        for (String one : said) {
            String code = code(one);
            if (code == null || !BankAssistPrompt.CATEGORIES.contains(code)) continue;
            kept.add(code);
            if (kept.size() == MAX_CATEGORIES) break;
        }
        return List.copyOf(kept);
    }

    /* ------------------------------------------------------------------ small parts */

    /** Refuses above the hour or day cap; otherwise counts this request. */
    private void refuseAboveCaps() {
        long now = System.nanoTime();
        synchronized (sent) {
            while (!sent.isEmpty() && now - sent.peekFirst() >= DAY_NANOS) sent.pollFirst();
            long lastHour = sent.stream().filter(at -> now - at < HOUR_NANOS).count();
            if (lastHour >= perHour || sent.size() >= perDay) throw refusal(429, TOO_MANY);
            sent.addLast(now);
        }
    }

    /** The booking day in the line's own time zone (Odoo lines are stamped 00:00 Brussels). */
    private static LocalDate day(Instant bookedAt, String timeZone) {
        if (bookedAt == null) return null;
        ZoneId zone = BRUSSELS;
        try {
            if (timeZone != null && !timeZone.isBlank()) zone = ZoneId.of(timeZone.strip());
        } catch (DateTimeException unknown) {
            zone = BRUSSELS;
        }
        return bookedAt.atZone(zone).toLocalDate();
    }

    private static String key(String name) {
        return BankAssistPrompt.partyName(name).toLowerCase(Locale.ROOT);
    }

    private static <T> T value(Optional<T> said) {
        return said == null ? null : said.orElse(null);
    }

    /** Upper-cased and trimmed; blank or "null" is null. */
    private static String code(String said) {
        String value = text(said, 40);
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    private static String oneOf(String said, List<String> allowed, String otherwise) {
        String code = code(said);
        return code != null && allowed.contains(code) ? code : otherwise;
    }

    /** Control characters out, whitespace folded, cut to `max` characters; blank or "null" is null. */
    private static String text(String said, int max) {
        if (said == null) return null;
        String clean = said.codePoints()
                .map(point -> Character.isISOControl(point) || Character.getType(point) == Character.FORMAT ? ' ' : point)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString().replaceAll("\\s+", " ").strip();
        if (clean.isEmpty() || clean.equalsIgnoreCase("null")) return null;
        if (clean.codePointCount(0, clean.length()) > max) clean = clean.substring(0, clean.offsetByCodePoints(0, max)).strip();
        return clean;
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    /** Who was paid, never a number of six digits or more, a masked card or one of the mask's placeholders; may be empty. */
    static String merchant(String said) {
        String value = text(said, 300);
        if (value == null) return "";
        value = CARD.matcher(value).replaceAll(" ");
        value = DIGIT_RUN.matcher(value).replaceAll(" ");
        value = PLACEHOLDER.matcher(value).replaceAll(" ");
        value = value.replace('<', ' ').replace('>', ' ').replaceAll("\\s+", " ").strip();
        return orEmpty(text(value, MAX_MERCHANT));
    }

    /** An ISO 3166 code; UK is GB and EL is GR (the EU's VAT prefixes); anything else is null. */
    private static String country(String said) {
        String code = code(said);
        if (code == null) return null;
        if (code.equals("UK")) code = "GB";
        if (code.equals("EL")) code = "GR";
        return code.length() == 2 && COUNTRIES.contains(code) ? code : null;
    }

    /** An ISO day between 2000 and 2100, else null. */
    private static String day(String said) {
        String value = text(said, 20);
        if (value == null || !DAY.matcher(value).matches()) return null;
        try {
            LocalDate date = LocalDate.parse(value);
            return date.getYear() < 2000 || date.getYear() > 2100 ? null : date.toString();
        } catch (DateTimeParseException wrong) {
            return null;
        }
    }

    /** Positive (a sign is dropped), two decimals, below a billion; zero or nonsense is null. */
    private static BigDecimal amount(BigDecimal said) {
        if (said == null) return null;
        BigDecimal value = said.abs();
        if (value.signum() == 0 || value.compareTo(MAX_AMOUNT) >= 0) return null;
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    /** The usual JSON body of a refusal, with a status of its own. */
    private static WebApplicationException refusal(int status, String message) {
        return new WebApplicationException(message, Response.status(status)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .header("Cache-Control", "no-store")
                .entity(Map.of("status", status, "message", message, "timestamp", Instant.now().toString()))
                .build());
    }
}
