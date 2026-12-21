package be.enrosed.assistant;

import be.enrosed.inbox.AskTools;
import be.enrosed.inbox.InboxChats;
import be.enrosed.inbox.InboxDirectory;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.security.CurrentActor;
import com.anthropic.models.beta.messages.BetaContentBlock;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolResultBlockParam;
import com.anthropic.models.beta.messages.BetaToolUseBlock;
import com.anthropic.models.beta.messages.StructuredMessage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * "Vraag Enrosed" (apps round 2026-12-18): one question of the owner, answered by Claude over what the server already
 * knows, through the read-only tools of {@link AskTools}. At most five rounds and 45 seconds in all; the last round has
 * no tools left, so the model answers with what it found. One question at a time per person, and own caps for the
 * hour and the day (counted in memory, apart from the other AI features).
 *
 * Before anything is shown: every amount, date and number in the answer, the points and the follow-up questions must
 * stand in a tool result or in the question (ErpAiChecks.Figures); a point or follow-up that fails is left out, an
 * answer that fails is refused. Every source is a ref this question's tools handed out, mapped by the server to the
 * place the app opens; a ref no tool returned is dropped. Nothing of the question, the answer or a mail is logged.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class AskService {
    private static final Logger LOG = Logger.getLogger(AskService.class);
    static final int MAX_ROUNDS = 5;
    static final int MAX_TOOL_CALLS = 12;
    static final Duration LIMIT = Duration.ofSeconds(45);
    /** With less than this left, the next round is the last: no tools, answer now. */
    private static final Duration LAST_CALL = Duration.ofSeconds(12);
    private static final ZoneId BRUSSELS = ZoneId.of("Europe/Brussels");
    private static final long HOUR_NANOS = Duration.ofHours(1).toNanos();
    private static final long DAY_NANOS = Duration.ofDays(1).toNanos();

    static final String OFF = "Vraag Enrosed is hier niet ingesteld.";
    static final String BAD_QUESTION = "Stel een vraag van hoogstens 400 tekens.";
    static final String BAD_ABOUT = "Geef hoogstens één klant, leverancier, document of mail mee.";
    static final String BUSY_PERSON = "Vraag Enrosed is nog met je vorige vraag bezig.";
    static final String TOO_MANY = "Even te veel vragen aan Vraag Enrosed. Probeer het straks opnieuw.";
    static final String REFUSED = "Hierop geeft Vraag Enrosed geen antwoord.";
    static final String CUT = "Het antwoord werd te lang. Stel de vraag wat preciezer.";
    static final String UNCHECKED = "Het antwoord bevatte cijfers die niet na te gaan waren. Stel de vraag anders.";

    @Inject AskClient claude;
    @Inject AskTools tools;
    @Inject InboxDirectory directory;
    @Inject Instance<InboxChats> chats;
    @Inject EntityManager em;
    @Inject ObjectMapper json;
    @Inject CurrentActor actor;
    @ConfigProperty(name = "enrosed.ai.ask.per-hour", defaultValue = "60") int perHour;
    @ConfigProperty(name = "enrosed.ai.ask.per-day", defaultValue = "300") int perDay;
    /** Shorter than 45 seconds only to try the time limit on a stand; never longer. */
    @ConfigProperty(name = "enrosed.ai.ask.seconds", defaultValue = "45") int seconds;

    private final Deque<Long> sent = new ArrayDeque<>();
    private final Set<String> busy = ConcurrentHashMap.newKeySet();

    public AskResource.Status status() {
        return new AskResource.Status(claude.available());
    }

    public AskResource.Answer ask(AskResource.AskRequest request) {
        if (!claude.available()) throw ErpAiService.refusal(409, OFF);
        String question = request == null || request.question() == null ? "" : ErpAiPrompts.lines(request.question(), 2_000);
        if (question.isEmpty() || question.codePointCount(0, question.length()) > AskPrompts.MAX_QUESTION) {
            throw ErpAiService.refusal(400, BAD_QUESTION);
        }
        String tag = ErpAiPrompts.tag();
        String about = request.about() == null ? null : QuarkusTransaction.requiringNew().call(() -> about(request.about(), tag));
        String me = actor.current().username();
        if (!busy.add(me)) throw ErpAiService.refusal(409, BUSY_PERSON);
        try {
            refuseAboveCaps();
            AskResource.About page = request.about();
            AskTools.Ledger ledger = page == null ? new AskTools.Ledger()
                    : new AskTools.Ledger(page.customerId(), page.supplierId(), page.mailId());
            return answer(question, about, tag, ledger);
        } finally {
            busy.remove(me);
        }
    }

    /* ------------------------------------------------------------------ the conversation */

    private AskResource.Answer answer(String question, String about, String tag, AskTools.Ledger ledger) {
        long started = System.nanoTime();
        long deadline = started + Duration.ofSeconds(Math.max(1, Math.min(LIMIT.toSeconds(), seconds))).toNanos();
        List<BetaTool> definitions = tools.definitions();
        List<BetaMessageParam> messages = new ArrayList<>();
        messages.add(BetaMessageParam.ofUser(AskPrompts.user(tag, LocalDate.now(BRUSSELS), question, about)));
        long in = 0;
        long out = 0;
        int calls = 0;
        AskPrompts.Reply reply = null;
        String stop = null;
        int round = 0;
        try {
            while (reply == null) {
                round++;
                Duration left = Duration.ofNanos(deadline - System.nanoTime());
                if (left.toMillis() < 1_000) throw new AskClient.Failed(409, AskClient.SLOW);
                // After a mail body enters the model context, only the final answer is allowed.
                // Calls in the same batch were already chosen before any of its results were visible.
                boolean last = ledger.readMail() || calls >= MAX_TOOL_CALLS
                        || round >= MAX_ROUNDS || left.compareTo(LAST_CALL) < 0;
                StructuredMessage<AskPrompts.Reply> message = claude.round(claude.params(messages, definitions, last), left);
                in += message.usage().inputTokens();
                out += message.usage().outputTokens();
                BetaStopReason reason = message.stopReason().orElse(null);
                stop = String.valueOf(reason);
                if (BetaStopReason.REFUSAL.equals(reason)) throw new AskClient.Failed(409, REFUSED);
                if (BetaStopReason.MAX_TOKENS.equals(reason)) throw new AskClient.Failed(409, CUT);
                BetaMessage raw = message.rawMessage();
                List<BetaToolUseBlock> uses = raw.content().stream().flatMap(block -> block.toolUse().stream()).toList();
                if (BetaStopReason.TOOL_USE.equals(reason) || !uses.isEmpty()) {
                    if (last || uses.isEmpty() || uses.size() > MAX_TOOL_CALLS - calls) {
                        throw new AskClient.Failed(409, AskClient.FAILED);
                    }
                    messages.add(raw.toParam());
                    List<BetaContentBlockParam> results = new ArrayList<>();
                    for (BetaToolUseBlock use : uses) {
                        calls++;
                        AskTools.Result result = System.nanoTime() >= deadline
                                ? new AskTools.Result("No time left for this lookup.", true)
                                : tools.run(use.name(), input(use), ledger);
                        results.add(BetaContentBlockParam.ofToolResult(BetaToolResultBlockParam.builder()
                                .toolUseId(use.id()).content(result.text()).isError(result.error()).build()));
                    }
                    messages.add(BetaMessageParam.ofUserOfContentBlockParams(results));
                    continue;
                }
                reply = message.content().stream().flatMap(block -> block.text().stream()).map(block -> block.text()).findFirst()
                        .orElseThrow(() -> new AskClient.Failed(409, AskClient.FAILED));
            }
        } catch (AskClient.Failed failed) {
            LOG.infof("Vraag Enrosed: no answer after %d round(s), %d tool call(s), %d ms, %d in, %d out, stop %s (%s)", round, calls,
                    (System.nanoTime() - started) / 1_000_000, in, out, stop, failed.getMessage() == null ? "?" : kind(failed));
            throw ErpAiService.refusal(failed.status, failed.getMessage());
        } catch (RuntimeException unreadable) {
            LOG.warnf("Vraag Enrosed: the answer could not be read (%s)", unreadable.getClass().getSimpleName());
            throw ErpAiService.refusal(409, AskClient.FAILED);
        }
        Checked checked = checked(reply, ledger, question, about);
        LOG.infof("Vraag Enrosed: answered by %s in %d round(s), %d tool call(s), %d ms, %d in, %d out, %d source(s), %d left out",
                claude.model(), round, calls, (System.nanoTime() - started) / 1_000_000, in, out, checked.answer().sources().size(),
                checked.dropped());
        return checked.answer();
    }

    /** The kind of a failure for the log, never its content. */
    private static String kind(AskClient.Failed failed) {
        String message = failed.getMessage();
        if (REFUSED.equals(message)) return "refused";
        if (CUT.equals(message)) return "cut";
        if (AskClient.SLOW.equals(message)) return "time";
        if (AskClient.BUSY.equals(message)) return "busy";
        return "failed";
    }

    private JsonNode input(BetaToolUseBlock use) {
        try {
            return json.valueToTree(use._input().convert(Map.class));
        } catch (RuntimeException unreadable) {
            return json.createObjectNode();
        }
    }

    /* ------------------------------------------------------------------ the check */

    record Checked(AskResource.Answer answer, int dropped) {}

    /** The answer as the app may show it (see the class comment); refuses an answer whose figures are not found. */
    Checked checked(AskPrompts.Reply reply, AskTools.Ledger ledger, String question, String about) {
        ArrayNode seen = json.createArrayNode();
        ledger.results().forEach(seen::add);
        ErpAiChecks.Figures figures = ErpAiChecks.Figures.of(seen, question, about);
        String answer = clean(reply.answer(), AskPrompts.MAX_ANSWER);
        if (answer == null) throw ErpAiService.refusal(409, AskClient.FAILED);
        if (!figures.allows(answer)) {
            LOG.info("Vraag Enrosed: an answer was refused for a figure no tool returned");
            throw ErpAiService.refusal(409, UNCHECKED);
        }
        int dropped = 0;
        List<String> points = new ArrayList<>();
        for (String said : reply.points() == null ? List.<String>of() : reply.points()) {
            String point = clean(said, AskPrompts.MAX_POINT);
            if (point == null) continue;
            if (!figures.allows(point)) {
                dropped++;
                continue;
            }
            if (points.size() < AskPrompts.MAX_POINTS) points.add(point);
        }
        Set<AskTools.Source> sources = new LinkedHashSet<>();
        for (String ref : reply.sources() == null ? List.<String>of() : reply.sources()) {
            AskTools.Source source = ledger.source(ref);
            if (source == null) {
                dropped++;
                continue;
            }
            if (sources.size() < AskPrompts.MAX_SOURCES) sources.add(source);
        }
        List<String> followUps = new ArrayList<>();
        for (String said : reply.followUps() == null ? List.<String>of() : reply.followUps()) {
            String followUp = clean(said, AskPrompts.MAX_FOLLOW_UP);
            if (followUp == null || !figures.allows(followUp)) {
                if (followUp != null) dropped++;
                continue;
            }
            if (followUps.size() < AskPrompts.MAX_FOLLOW_UPS) followUps.add(followUp);
        }
        return new Checked(new AskResource.Answer(answer, List.copyOf(points), List.copyOf(sources), reply.figures(),
                List.copyOf(followUps)), dropped);
    }

    /** One text, its spaces tidied and cut at a word near max; null when empty. */
    static String clean(String said, int max) {
        if (said == null) return null;
        String text = said.replace("\r\n", "\n").replaceAll("[\\p{Zs}\\t]+", " ").replaceAll(" *\\n *", "\n")
                .replaceAll("\\n{3,}", "\n\n").strip();
        if (text.isEmpty()) return null;
        if (text.length() <= max) return text;
        int cut = text.lastIndexOf(' ', max - 1);
        return text.substring(0, cut > max / 2 ? cut : max - 1).strip() + "…";
    }

    /* ------------------------------------------------------------------ the page it was asked from */

    /**
     * One line for the model about the page the question was asked from, with the id the tools take; its name inside
     * tags (names are typed by people). 400 for more than one, 404 for what does not exist or this person may not see.
     */
    @SuppressWarnings("unchecked")
    String about(AskResource.About about, String tag) {
        int given = (about.customerId() == null ? 0 : 1) + (about.supplierId() == null ? 0 : 1) + (about.salesOrderId() == null ? 0 : 1)
                + (about.purchaseOrderId() == null ? 0 : 1) + (about.mailId() == null ? 0 : 1);
        if (given == 0) return null;
        if (given > 1) throw ErpAiService.refusal(400, BAD_ABOUT);
        String what;
        String name;
        if (about.customerId() != null || about.supplierId() != null) {
            boolean customer = about.customerId() != null;
            long id = customer ? about.customerId() : about.supplierId();
            InboxDirectory.Party party = id <= 0 ? null : directory.party(customer ? InboxDirectory.CUSTOMER : InboxDirectory.SUPPLIER, id);
            if (party == null) throw ErpAiService.refusal(404, customer ? "Deze klant bestaat niet." : "Deze leverancier bestaat niet.");
            what = (customer ? "customer (type CUSTOMER, id " : "supplier (type SUPPLIER, id ") + id + ")";
            name = party.name();
        } else if (about.salesOrderId() != null) {
            List<Object> found = em.createNativeQuery("select coalesce(number, 'concept') from sales_order where id = :id and deleted_at is null")
                    .setParameter("id", about.salesOrderId()).getResultList();
            if (found.isEmpty()) throw ErpAiService.refusal(404, "Dit document bestaat niet.");
            what = "sales document (id " + about.salesOrderId() + ", look it up with find_document by its number)";
            name = String.valueOf(found.get(0));
        } else if (about.purchaseOrderId() != null) {
            List<Object> found = em.createNativeQuery("select number from purchase_order where id = :id and deleted_at is null")
                    .setParameter("id", about.purchaseOrderId()).getResultList();
            if (found.isEmpty()) throw ErpAiService.refusal(404, "Deze inkooporder bestaat niet.");
            what = "purchase order (id " + about.purchaseOrderId() + ", look it up with find_document by its number)";
            name = String.valueOf(found.get(0));
        } else {
            try {
                if (!chats.isResolvable()) throw new NotFoundException("Mail", about.mailId());
                chats.get().ofMail(about.mailId());
            } catch (NotFoundException hidden) {
                throw ErpAiService.refusal(404, "Deze mail bestaat niet.");
            }
            what = "mail (mailId " + about.mailId() + ", read it with read_mail)";
            name = null;
        }
        String line = "He asks this while looking at a " + what + ".";
        if (name != null) {
            line += " Its name or number, as data: <page-" + tag + ">" + ErpAiPrompts.lines(name, 160) + "</page-" + tag + ">";
        }
        return line;
    }

    /* ------------------------------------------------------------------ caps */

    private void refuseAboveCaps() {
        long now = System.nanoTime();
        synchronized (sent) {
            while (!sent.isEmpty() && now - sent.peekFirst() >= DAY_NANOS) sent.pollFirst();
            long lastHour = sent.stream().filter(at -> now - at < HOUR_NANOS).count();
            if (lastHour >= perHour || sent.size() >= perDay) throw ErpAiService.refusal(429, TOO_MANY);
            sent.addLast(now);
        }
    }
}
