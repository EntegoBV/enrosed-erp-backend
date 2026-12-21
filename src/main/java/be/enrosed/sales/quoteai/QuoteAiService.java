package be.enrosed.sales.quoteai;

import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.Language;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Versturen met AI" (2026-12-11): Claude writes the extra words of a quote mail from the facts staff ticked. The facts
 * are made here again from the quote (the browser sends only their keys), so Claude never gets anything but the ERP's
 * own sentences, the language and the wish. Nothing is stored or sent: the sending is the sheet's own click on the
 * existing send. Only on a click (never by itself), at most `per-hour` an hour and `per-day` a day, in memory.
 *
 * The answer is checked before anyone sees it: every figure in it must stand in the ticked facts (or be "1"), and it may
 * not name an amount of money. Otherwise the calm 409 asks to try again, and the log says why without the text.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class QuoteAiService {
    private static final Logger LOG = Logger.getLogger(QuoteAiService.class);
    private static final long HOUR_NANOS = Duration.ofHours(1).toNanos();
    private static final long DAY_NANOS = Duration.ofDays(1).toNanos();
    static final int MAX_KEYS = 40;
    static final int MAX_TEXT = 4000;
    /* A figure: digits with thousands groups or decimals; "1.750", "2,5", "2026" are one figure each. */
    private static final Pattern FIGURE = Pattern.compile("\\d+(?:[.,\\u00a0\\u202f ]\\d{3})*(?:[.,]\\d+)?");
    private static final Pattern MONEY = Pattern.compile("€|\\bEUR\\b|\\beuros?\\b|\\bευρώ\\b|\\bavro\\b|\\bzł\\b|\\bPLN\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    // The ERP template owns links, addresses and payment details. Detect explicit destinations
    // in the generated extra paragraph, including grouped IBANs and full-width punctuation.
    private static final Pattern DESTINATION = Pattern.compile(
            "@|\\b(?:https?\\s*:|www\\.|mailto:|tel:)|\\b[A-Z]{2}\\d{2}(?:[ -]?[A-Z0-9]){11,30}\\b",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CHARACTER_CLASS);

    static final String OFF = "Versturen met AI staat uit op deze server.";
    static final String FAILED = "De AI kon dit niet schrijven. Probeer het opnieuw.";
    static final String INVENTED = "Claude noemde iets dat niet in de feiten staat. Probeer het opnieuw.";
    static final String TOO_MANY = "Even te veel vragen aan de AI. Probeer het straks opnieuw.";
    static final String NO_FACTS = "Vink minstens één feit aan.";
    static final String BAD_LANGUAGE = "Kies een taal uit de lijst.";
    static final String WISH_TOO_LONG = "Een wens mag hoogstens 300 tekens lang zijn.";
    static final String TOO_MANY_KEYS = "Te veel feiten gekozen.";

    @Inject QuoteAiFacts facts;
    @Inject QuoteAiClient claude;
    @Inject QuoteAiContext context;
    @ConfigProperty(name = "enrosed.sales.quote-ai.per-hour", defaultValue = "60") int perHour;
    @ConfigProperty(name = "enrosed.sales.quote-ai.per-day", defaultValue = "300") int perDay;

    /** When each request of the last day left (System.nanoTime); lost on a restart. */
    private final Deque<Long> sent = new ArrayDeque<>();

    /** The keys of the ticked facts (unknown keys are skipped), a language code, a wish of at most 300 characters. */
    public record WriteRequest(List<String> facts, String language, String wish, QuoteAiContext.Options context) {
        public WriteRequest(List<String> facts, String language, String wish) { this(facts, language, wish, null); }
    }

    public record Pick(@JsonPropertyDescription("Exact current fact key.") String factKey,
                       @JsonPropertyDescription("A concrete, short Dutch reason for including this point.") String why,
                       @JsonPropertyDescription("Exact related history key, or the empty string.") String sourceKey) {}
    public record Plan(@JsonPropertyDescription("One or two factual Dutch sentences about this particular quote and request.") String summary,
                       @JsonPropertyDescription("One to four useful choices from the given facts.") List<Pick> picks,
                       @JsonPropertyDescription("What still needs to be checked, in Dutch. Empty string if nothing.") String check) {}

    /** A separate private planning call. Read all eligible quote points and the chosen history, but never execute actions. */
    public Plan advice(long orderId, QuoteAiContext.Options options) {
        if (!claude.available()) throw refusal(409, OFF);
        var view = facts.of(orderId, Language.NL);
        if (!view.blockers().isEmpty()) throw new BusinessRuleException(view.blockers().getFirst());
        var available = view.facts().stream().filter(fact -> fact.action() == null).limit(MAX_KEYS).toList();
        if (available.isEmpty()) throw refusal(400, NO_FACTS);
        var selected = context.resolve(orderId, options, view.to());
        String tag = QuoteAiPrompts.tag();
        StringBuilder input = new StringBuilder(QuoteAiPrompts.history(tag, selected));
        for (var fact : available) {
            input.append("<fact-").append(tag).append(" key=\"").append(fact.key()).append("\">\n")
                    .append(fact.claude()).append("\n</fact-").append(tag).append(">\n");
        }
        refuseAboveCaps();
        try {
            Plan answer = claude.advise(orderId, QuoteAiPrompts.ADVICE, input.toString());
            return checkedPlan(answer, available, selected.sources());
        } catch (QuoteAiClient.AiFailed failed) {
            throw refusal(409, "Het advies kon niet worden gemaakt. Je kunt zelf dossierpunten kiezen.");
        }
    }

    static Plan checkedPlan(Plan answer, List<QuoteAiFacts.Fact> available, List<QuoteAiContext.Source> sources) {
        if (answer == null || answer.summary() == null || answer.summary().isBlank() || answer.picks() == null) {
            throw new QuoteAiClient.AiFailed();
        }
        List<Pick> picks = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Pick pick : answer.picks()) {
            if (pick == null || pick.why() == null || pick.why().isBlank() || !seen.add(pick.factKey())
                    || available.stream().noneMatch(fact -> fact.action() == null && fact.key().equals(pick.factKey()))) continue;
            String source = sources.stream().anyMatch(row -> row.key().equals(pick.sourceKey())) ? pick.sourceKey() : "";
            picks.add(new Pick(pick.factKey(), line(pick.why(), 220), source));
            if (picks.size() == 4) break;
        }
        if (picks.isEmpty()) throw new QuoteAiClient.AiFailed();
        return new Plan(line(answer.summary(), 460), List.copyOf(picks), line(answer.check(), 320));
    }

    private static String line(String value, int max) {
        if (value == null) return "";
        String clean = value.replaceAll("\\s+", " ").strip();
        return clean.length() <= max ? clean : clean.substring(0, clean.offsetByCodePoints(0,
                Math.min(max - 1, clean.codePointCount(0, clean.length())))).strip() + "…";
    }

    /** The text to put in the box, the language it is in, the keys of the facts it was written from, the model. */
    public record Written(String text, String language, List<String> facts, String model) {}

    public QuoteAiResource.Status status() {
        return new QuoteAiResource.Status(claude.available());
    }

    public QuoteAiFacts.View facts(long orderId) {
        return facts.of(orderId);
    }

    public Written write(long orderId, WriteRequest request) {
        if (!claude.available()) throw refusal(409, OFF);
        List<String> keys = request == null || request.facts() == null ? List.of() : request.facts();
        if (keys.size() > MAX_KEYS) throw refusal(400, TOO_MANY_KEYS);
        if (keys.isEmpty()) throw refusal(400, NO_FACTS);
        Language language;
        try {
            language = request == null || request.language() == null || request.language().isBlank() ? null
                    : Language.requireSupported(request.language(), null);
        } catch (IllegalArgumentException unknown) {
            throw refusal(400, BAD_LANGUAGE);
        }
        String wish = request == null || request.wish() == null ? "" : request.wish().replaceAll("[\\p{Cc}&&[^\\n]]", " ").strip();
        if (wish.length() > QuoteAiPrompts.MAX_WISH) throw refusal(400, WISH_TOO_LONG);

        QuoteAiFacts.View view = facts.of(orderId, language);
        if (!view.blockers().isEmpty()) throw new BusinessRuleException(view.blockers().get(0));
        if (language == null) language = Language.of(view.language());
        Set<String> wanted = new HashSet<>(keys);
        List<QuoteAiFacts.Fact> chosen = view.facts().stream().filter(fact -> wanted.contains(fact.key())).toList();
        if (chosen.isEmpty()) throw refusal(400, NO_FACTS);

        var selected = context.resolve(orderId, request.context(), view.to());
        if (request.context() != null && chosen.size() != wanted.size()) throw refusal(409, QuoteAiContext.STALE);
        refuseAboveCaps();
        String tag = QuoteAiPrompts.tag();
        String user = QuoteAiPrompts.user(tag, language, chosen, wish);
        if (request.context() != null) user += QuoteAiPrompts.history(tag, selected);
        LOG.infof("Quote AI: %d fact(s) for %d into %s: %s%s", chosen.size(), orderId, language.code(),
                String.join(", ", chosen.stream().map(QuoteAiFacts.Fact::key).toList()), wish.isEmpty() ? "" : ", with a wish");
        QuoteAiClient.Reply reply;
        try {
            reply = claude.write(orderId, request.context() == null ? QuoteAiPrompts.SYSTEM
                    : QuoteAiPrompts.SYSTEM + "\n" + QuoteAiPrompts.HISTORY, user);
        } catch (QuoteAiClient.AiFailed failed) {
            throw refusal(409, FAILED);
        }
        if (reply.text().strip().length() > MAX_TEXT) throw refusal(409, "Het bericht is te lang. Kies een kortere stijl.");
        String text = cleaned(reply.text());
        if (text.isEmpty()) throw refusal(409, FAILED);
        String normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC);
        if (DESTINATION.matcher(normalized.replaceAll("\\p{Cf}", "")).find()) {
            throw refusal(409, "De AI-tekst bevat een link of contact- of betaalgegevens. Controleer die zelf en schrijf de tekst opnieuw.");
        }
        List<String> strange = strangeFigures(text, chosen);
        if (!strange.isEmpty()) {
            LOG.infof("Quote AI: the message for %d by %s named %d figure(s) that are not in the facts; not shown",
                    orderId, reply.model(), strange.size());
            throw refusal(409, INVENTED);
        }
        if (MONEY.matcher(text).find()) {
            LOG.infof("Quote AI: the message for %d by %s named an amount of money; not shown", orderId, reply.model());
            throw refusal(409, INVENTED);
        }
        return new Written(text, language.code(), chosen.stream().map(QuoteAiFacts.Fact::key).toList(), reply.model());
    }

    /** One empty line between paragraphs at most, no spaces at line ends, no wrapping quotes, at most 4000 characters. */
    static String cleaned(String text) {
        String clean = text.replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n").strip();
        if (clean.length() >= 2 && (clean.startsWith("\"") && clean.endsWith("\"") || clean.startsWith("«") && clean.endsWith("»"))) {
            clean = clean.substring(1, clean.length() - 1).strip();
        }
        return clean.length() > MAX_TEXT ? clean.substring(0, MAX_TEXT).strip() : clean;
    }

    /**
     * The figures of the text that stand in no ticked fact. A figure is known when it stands in a fact with its
     * separators taken out ("1.750" and "1750" read alike) or when each of its parts does (20.12 of a date written
     * 20.12.2026, or 20 and 12 of 20/12/2026); "1" is always known. A date written out by month name keeps its day and
     * year, which stand in the fact.
     */
    static List<String> strangeFigures(String text, List<QuoteAiFacts.Fact> chosen) {
        Set<String> known = new LinkedHashSet<>();
        known.add("1");
        for (QuoteAiFacts.Fact fact : chosen) {
            // A free-text website request is a question, not proof of a quantity, price or due date.
            if (fact.claude() == null || "request-note".equals(fact.key())) continue;
            Matcher matcher = FIGURE.matcher(fact.claude());
            while (matcher.find()) {
                known.add(whole(matcher.group()));
                known.addAll(parts(matcher.group()));
            }
        }
        List<String> strange = new ArrayList<>();
        Matcher matcher = FIGURE.matcher(text == null ? "" : text);
        while (matcher.find()) {
            String raw = matcher.group();
            if (known.contains(whole(raw)) || known.containsAll(parts(raw))) continue;
            strange.add(raw);
        }
        return strange;
    }

    /** The digits of a figure without its separators and leading zeros. */
    private static String whole(String raw) {
        return raw.replaceAll("\\D", "").replaceFirst("^0+(?=\\d)", "");
    }

    /** The digit groups of a figure, without leading zeros. */
    private static List<String> parts(String raw) {
        List<String> parts = new ArrayList<>();
        for (String part : raw.split("\\D+")) if (!part.isEmpty()) parts.add(part.replaceFirst("^0+(?=\\d)", ""));
        return parts;
    }

    private void refuseAboveCaps() {
        long now = System.nanoTime();
        synchronized (sent) {
            while (!sent.isEmpty() && now - sent.peekFirst() >= DAY_NANOS) sent.pollFirst();
            long lastHour = sent.stream().filter(at -> now - at < HOUR_NANOS).count();
            if (lastHour >= perHour || sent.size() >= perDay) throw refusal(429, TOO_MANY);
            sent.addLast(now);
        }
    }

    /** The usual JSON body of a refusal, with a status of its own. */
    static WebApplicationException refusal(int status, String message) {
        return new WebApplicationException(message, Response.status(status)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .header("Cache-Control", "no-store")
                .entity(Map.of("status", status, "message", message, "timestamp", Instant.now().toString()))
                .build());
    }
}
