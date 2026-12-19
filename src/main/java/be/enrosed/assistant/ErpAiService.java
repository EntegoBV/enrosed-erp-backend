package be.enrosed.assistant;

import be.enrosed.media.MediaUploadPolicy;
import be.enrosed.shared.BusinessRuleException;
import com.fasterxml.jackson.databind.JsonNode;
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

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * AI in the ERP (2026-12-11). Question: only the question, today's date and the name lists the screen sends go to
 * Claude; back comes a query the browser runs over its own figures. Explain: the aggregated figures a screen computed
 * (at most 30 KB) go to Claude; back come a few Dutch bullets whose every figure is one of those facts. Order lines: the
 * customer's text and/or one file go to Claude with the active, non-demo catalogue that this service reads itself (ids,
 * SKUs, names, colour, Maat, family, sales unit, carton content); back come lines matched only to that catalogue.
 *
 * Nothing is stored, sent or booked: the catalogue is read in a short read-only transaction of its own (columns only,
 * no entity kept), Claude is asked outside any, and the quote is the screen's own click. At most `enrosed.ai.per-hour`
 * requests an hour and `per-day` a day for the three together, counted in memory apart from the other AI features.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class ErpAiService {
    private static final Logger LOG = Logger.getLogger(ErpAiService.class);
    static final int MAX_CUSTOMERS = 600;
    static final int MAX_PRODUCTS = 400;
    static final int MAX_FAMILIES = 100;
    static final int MAX_SUPPLIERS = 100;
    static final int MAX_CATEGORIES = 100;
    static final int MAX_FACTS_BYTES = 30 * 1024;
    static final int MAX_FILE_BYTES = 20 * 1024 * 1024;
    /* The catalogue is about 84 products; this only bounds the prompt should it ever grow far beyond that. */
    static final int MAX_CATALOGUE = 600;
    private static final int MAX_OTHER_NAME = 50;
    private static final ZoneId BRUSSELS = ZoneId.of("Europe/Brussels");
    private static final long HOUR_NANOS = Duration.ofHours(1).toNanos();
    private static final long DAY_NANOS = Duration.ofDays(1).toNanos();
    private static final Pattern DAY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Set<String> READABLE = Set.of("application/pdf", "image/jpeg", "image/png", "image/webp", "image/gif");

    static final String FAILED = "De AI kon dit niet verwerken.";
    static final String TOO_MANY = "Even te veel vragen aan de AI. Probeer het straks opnieuw.";
    static final String BAD_QUESTION = "Stel een vraag van hoogstens 300 tekens.";
    static final String BAD_TODAY = "De datum van vandaag is ongeldig.";
    static final String BAD_LISTS = "Te veel namen meegestuurd.";
    static final String BAD_SCREEN = "Dit scherm kan niet uitgelegd worden.";
    static final String BAD_TITLE = "De titel is te lang.";
    static final String BAD_PERIOD = "De periode is ongeldig.";
    static final String BAD_FACTS = "De cijfers ontbreken.";
    static final String FACTS_TOO_BIG = "Te veel cijfers om uit te leggen.";
    static final String NOTHING_TO_READ = "Plak een tekst of kies een bestand.";
    static final String TEXT_TOO_LONG = "Plak hoogstens 20.000 tekens.";
    static final String NOT_READABLE = "Alleen PDF, JPG, PNG, WEBP of GIF kan gelezen worden.";
    static final String FILE_TOO_BIG = "Een bestand mag hoogstens 20 MB groot zijn.";

    @Inject EntityManager em;
    @Inject ErpAiClient claude;
    @ConfigProperty(name = "enrosed.ai.per-hour", defaultValue = "120") int perHour;
    @ConfigProperty(name = "enrosed.ai.per-day", defaultValue = "600") int perDay;

    /** When each request of the last day left (System.nanoTime); lost on a restart. */
    private final Deque<Long> sent = new ArrayDeque<>();

    public ErpAiResource.Status status() {
        return new ErpAiResource.Status(claude.available());
    }

    /* ------------------------------------------------------------------ question */

    public ErpAiResource.QuestionAnswer question(ErpAiResource.QuestionRequest request) {
        if (!claude.available()) throw refusal(409, FAILED);
        String question = request == null || request.question() == null ? "" : request.question().strip();
        if (question.isEmpty() || question.length() > ErpAiPrompts.MAX_QUESTION) throw refusal(400, BAD_QUESTION);
        LocalDate today = today(request.today());
        ErpAiChecks.Names customers = ErpAiChecks.names(bounded(request.customers(), MAX_CUSTOMERS));
        ErpAiChecks.Names products = ErpAiChecks.products(bounded(request.products(), MAX_PRODUCTS));
        ErpAiChecks.Names families = ErpAiChecks.names(bounded(request.families(), MAX_FAMILIES));
        ErpAiChecks.Names suppliers = ErpAiChecks.names(bounded(request.suppliers(), MAX_SUPPLIERS));
        ErpAiChecks.Names categories = ErpAiChecks.categories(bounded(request.costCategories(), MAX_CATEGORIES));
        refuseAboveCaps();
        ErpAiClient.Reply<ErpAiPrompts.Query> reply;
        try {
            reply = claude.question(ErpAiPrompts.questionUser(ErpAiPrompts.tag(), today, question,
                    new ErpAiPrompts.QuestionLists(customers.prompt(), products.prompt(), families.prompt(),
                            suppliers.prompt(), categories.prompt())));
        } catch (ErpAiClient.AiFailed failed) {
            throw refusal(409, FAILED);
        }
        try {
            return ErpAiChecks.cleanedQuery(reply.model(), reply.answer(), customers, products, families, categories, question);
        } catch (RuntimeException unreadable) {
            LOG.warnf("ERP AI: the question by %s could not be checked (%s)", reply.model(), unreadable.getClass().getSimpleName());
            throw refusal(409, FAILED);
        }
    }

    /** yyyy-MM-dd as sent; the server's day in Brussels when empty. */
    private static LocalDate today(String said) {
        if (said == null || said.isBlank()) return LocalDate.now(BRUSSELS);
        LocalDate day = isoDay(said);
        if (day == null) throw refusal(400, BAD_TODAY);
        return day;
    }

    private static List<String> bounded(List<String> said, int max) {
        if (said != null && said.size() > max) throw refusal(400, BAD_LISTS);
        return said;
    }

    /* ------------------------------------------------------------------ explain */

    public ErpAiResource.ExplainAnswer explain(ErpAiResource.ExplainRequest request) {
        if (!claude.available()) throw refusal(409, FAILED);
        if (request == null) throw refusal(400, BAD_FACTS);
        String screen = request.screen() == null ? "" : request.screen().strip().toUpperCase(Locale.ROOT);
        if (!ErpAiPrompts.SCREENS.contains(screen)) throw refusal(400, BAD_SCREEN);
        String title = request.title() == null ? "" : request.title().strip();
        if (title.codePointCount(0, title.length()) > ErpAiPrompts.MAX_TITLE) throw refusal(400, BAD_TITLE);
        String from = null;
        String to = null;
        if (request.period() != null) {
            LocalDate first = periodDay(request.period().from());
            LocalDate last = periodDay(request.period().to());
            if (first != null && last != null && first.isAfter(last)) throw refusal(400, BAD_PERIOD);
            from = first == null ? null : first.toString();
            to = last == null ? null : last.toString();
        }
        JsonNode facts = request.facts();
        if (facts == null || !facts.isObject()) throw refusal(400, BAD_FACTS);
        String json = facts.toString();
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_FACTS_BYTES) throw refusal(413, FACTS_TOO_BIG);
        /* JSON escapes for the angle brackets: the same data, and nothing in it reads as a tag. */
        String quoted = json.replace("<", "\\u003c").replace(">", "\\u003e");
        refuseAboveCaps();
        ErpAiClient.Reply<ErpAiPrompts.Explanation> reply;
        try {
            String prompt = ErpAiPrompts.explainUser(ErpAiPrompts.tag(), screen, title, from, to, quoted);
            reply = "CUSTOMER".equals(screen) ? claude.customerExplanation(prompt) : claude.explain(prompt);
        } catch (ErpAiClient.AiFailed failed) {
            throw refusal(409, FAILED);
        }
        ErpAiChecks.CheckedExplanation checked;
        try {
            checked = ErpAiChecks.cleanedExplanation(reply.model(), reply.answer(), ErpAiChecks.Figures.of(facts, title, from, to));
        } catch (RuntimeException unreadable) {
            LOG.warnf("ERP AI: the explanation by %s could not be checked (%s)", reply.model(), unreadable.getClass().getSimpleName());
            throw refusal(409, FAILED);
        }
        if (checked.dropped() > 0) {
            LOG.infof("ERP AI: explain by %s, %d part(s) left out for a figure that is not in the facts", reply.model(), checked.dropped());
        }
        if (checked.answer() == null) throw refusal(409, FAILED);
        if ("CUSTOMER".equals(screen)) {
            // The dossier displays exact euros and dates. Do not persist an AI's rounded version of them.
            var answer = checked.answer();
            var bullets = answer.bullets().stream().filter(b -> qualitative(b.text())).limit(3).toList();
            if (bullets.isEmpty()) throw refusal(409, FAILED);
            return new ErpAiResource.ExplainAnswer(answer.model(), bullets,
                    qualitative(answer.suggestion()) ? answer.suggestion() : null);
        }
        return checked.answer();
    }

    private static boolean qualitative(String sentence) {
        return sentence != null && !sentence.matches("(?isu).*(?:[\\p{N}\\p{Sc}%;]|\\b(?:eur|euro)\\b).*")
                && !sentence.matches("(?isu).*(?:niet|nooit|geen).{0,32}(?:opgevolgd|opvolging gehad|antwoord gekregen|gecontacteerd|gereageerd).*");
    }

    /** A day of the period: null when empty, else yyyy-MM-dd or a 400. */
    private static LocalDate periodDay(String said) {
        if (said == null || said.isBlank()) return null;
        LocalDate day = isoDay(said);
        if (day == null) throw refusal(400, BAD_PERIOD);
        return day;
    }

    /* ------------------------------------------------------------------ order lines */

    /** `file` is the uploaded temp file (null without one); `name` and `browserType` only help the sniffing. */
    public ErpAiResource.OrderLines orderLines(String text, Path file, String name, String browserType) {
        if (!claude.available()) throw refusal(409, FAILED);
        String typed = text == null ? "" : text.strip();
        if (typed.codePointCount(0, typed.length()) > ErpAiPrompts.MAX_ORDER_TEXT) throw refusal(400, TEXT_TOO_LONG);
        byte[] bytes = null;
        String type = null;
        if (file != null) {
            MediaUploadPolicy.ValidatedFile validated;
            try {
                long size = Files.size(file);
                if (size > MAX_FILE_BYTES) throw refusal(413, FILE_TOO_BIG);
                if (size == 0) throw refusal(400, NOT_READABLE);
                try (InputStream input = Files.newInputStream(file)) {
                    validated = MediaUploadPolicy.validate(name, browserType, input);
                }
            } catch (BusinessRuleException | IOException refused) {
                throw refusal(400, NOT_READABLE);
            }
            bytes = validated.bytes();
            type = validated.contentType();
            if (bytes.length > MAX_FILE_BYTES) throw refusal(413, FILE_TOO_BIG);
            if (bytes.length == 0 || !READABLE.contains(type)) throw refusal(400, NOT_READABLE);
        }
        String order = ErpAiPrompts.lines(typed, ErpAiPrompts.MAX_ORDER_TEXT);
        if (order.isEmpty() && bytes == null) throw refusal(400, NOTHING_TO_READ);
        refuseAboveCaps();
        List<ErpAiPrompts.CatalogueRow> catalogue;
        try {
            catalogue = QuarkusTransaction.requiringNew().call(this::catalogue);
        } catch (RuntimeException unreadable) {
            LOG.warnf("ERP AI: the catalogue could not be read (%s)", unreadable.getClass().getSimpleName());
            throw refusal(409, FAILED);
        }
        ErpAiClient.Reply<ErpAiPrompts.OrderReading> reply;
        try {
            reply = claude.orderLines(bytes, type, ErpAiPrompts.orderUser(ErpAiPrompts.tag(), catalogue, order, bytes != null));
        } catch (ErpAiClient.AiFailed failed) {
            throw refusal(409, FAILED);
        }
        Map<Long, ErpAiChecks.Known> known = new HashMap<>();
        for (ErpAiPrompts.CatalogueRow row : catalogue) known.put(row.id(), new ErpAiChecks.Known(row.id(), row.sku(), row.name()));
        try {
            return ErpAiChecks.cleanedOrder(reply.model(), reply.answer(), known);
        } catch (RuntimeException unreadable) {
            LOG.warnf("ERP AI: the order lines by %s could not be checked (%s)", reply.model(), unreadable.getClass().getSimpleName());
            throw refusal(409, FAILED);
        }
    }

    /**
     * Every active, non-demo product with its family name and its short names in the other languages; columns only,
     * nothing managed, nothing written. Run inside a read-only transaction of its own.
     */
    List<ErpAiPrompts.CatalogueRow> catalogue() {
        List<Object[]> rows = em.createQuery("select p.id, p.sku, p.name, p.colour, p.variantSize, p.familyId, p.familyKey,"
                        + " p.packagingSalesUnit, p.packagingUnitKey, p.packagingKind, p.packagingPiecesPerUnit, p.piecesPerCarton,"
                        + " p.cartonLengthCm, p.cartonWidthCm, p.cartonHeightCm, p.cartonWeightKg, p.piecesPerHc"
                        + " from ProductEntity p where p.active = true and p.demo = false"
                        + " order by p.familyId, p.variantPosition, p.sku, p.id", Object[].class)
                .setMaxResults(MAX_CATALOGUE)
                .getResultList();
        if (rows.isEmpty()) return List.of();
        List<Long> ids = new ArrayList<>();
        Set<Long> familyIds = new LinkedHashSet<>();
        for (Object[] row : rows) {
            ids.add((Long) row[0]);
            if (row[5] != null) familyIds.add((Long) row[5]);
        }
        Map<Long, String> families = new HashMap<>();
        if (!familyIds.isEmpty()) {
            for (Object[] family : em.createQuery("select f.id, f.name from ProductFamilyEntity f where f.id in :ids", Object[].class)
                    .setParameter("ids", familyIds).getResultList()) {
                families.put((Long) family[0], (String) family[1]);
            }
        }
        Map<Long, Map<String, String>> texts = new HashMap<>();
        for (Object[] text : em.createQuery("select t.product.id, t.language, t.name from ProductTextEntity t"
                        + " where t.product.id in :ids", Object[].class)
                .setParameter("ids", ids).getResultList()) {
            if (text[1] == null || text[2] == null) continue;
            texts.computeIfAbsent((Long) text[0], id -> new HashMap<>())
                    .put(((Enum<?>) text[1]).name().toLowerCase(Locale.ROOT), (String) text[2]);
        }
        List<ErpAiPrompts.CatalogueRow> catalogue = new ArrayList<>();
        for (Object[] row : rows) {
            long id = (Long) row[0];
            Map<String, String> names = texts.getOrDefault(id, Map.of());
            String name = blankToNull((String) row[2]);
            if (name == null) name = blankToNull(names.get("nl"));
            String familyName = row[5] == null ? null : blankToNull(families.get((Long) row[5]));
            if (familyName == null) familyName = blankToNull((String) row[6]);
            String salesUnit = row[7] == null ? "PIECE" : ((Enum<?>) row[7]).name();
            String packaging = row[9] == null ? null : ((Enum<?>) row[9]).name();
            Integer displayPieces = (Integer) row[10];
            int perCarton = row[11] == null ? 0 : (Integer) row[11];
            boolean noCartonEvidence = nonPositive((BigDecimal) row[12]) && nonPositive((BigDecimal) row[13])
                    && nonPositive((BigDecimal) row[14]) && nonPositive((BigDecimal) row[15])
                    && (row[16] == null || (Integer) row[16] <= 0);
            Integer knownPerCarton = perCarton <= 0 || perCarton == 1 && noCartonEvidence ? null : perCarton;
            catalogue.add(new ErpAiPrompts.CatalogueRow(id, (String) row[1], name, (String) row[3], (String) row[4],
                    familyName, salesUnit, (String) row[8], displayPieces == null || displayPieces < 1 ? null : displayPieces,
                    packaging, knownPerCarton, otherNames(name, names)));
        }
        return List.copyOf(catalogue);
    }

    /** "fr Name" for every other language whose name is short and differs from the Dutch one; one entry per name. */
    private static List<String> otherNames(String dutch, Map<String, String> names) {
        Set<String> seen = new LinkedHashSet<>();
        if (dutch != null) seen.add(dutch.strip().toLowerCase(Locale.ROOT));
        List<String> other = new ArrayList<>();
        for (String language : List.of("fr", "en", "de", "es", "pl", "pt", "tr", "el")) {
            String name = blankToNull(names.get(language));
            if (name == null || name.length() > MAX_OTHER_NAME || !seen.add(name.toLowerCase(Locale.ROOT))) continue;
            other.add(language + " " + name);
        }
        return List.copyOf(other);
    }

    private static boolean nonPositive(BigDecimal value) {
        return value == null || value.signum() <= 0;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /* ------------------------------------------------------------------ small parts */

    /** yyyy-MM-dd between 2000 and 2100, else null. */
    private static LocalDate isoDay(String said) {
        String value = said.strip();
        if (!DAY.matcher(value).matches()) return null;
        try {
            LocalDate day = LocalDate.parse(value);
            return day.getYear() < 2000 || day.getYear() > 2100 ? null : day;
        } catch (DateTimeParseException invalid) {
            return null;
        }
    }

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

    /** The usual JSON body of a refusal, with a status of its own. */
    static WebApplicationException refusal(int status, String message) {
        return new WebApplicationException(message, Response.status(status)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .header("Cache-Control", "no-store")
                .entity(Map.of("status", status, "message", message, "timestamp", Instant.now().toString()))
                .build());
    }
}
