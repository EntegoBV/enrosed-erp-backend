package be.enrosed.insight;

import be.enrosed.assistant.ErpAiResource;
import be.enrosed.assistant.ErpAiService;
import be.enrosed.research.CompanyResearch;
import be.enrosed.research.CompanyResearchService;
import be.enrosed.sales.adapter.out.persistence.SalesEntities;
import be.enrosed.sales.application.CustomerDeletionListener;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static be.enrosed.insight.CustomerFigures.*;

/** Latest figures are independent from the append-only advice. Refreshing sales never removes an answer. */
@ApplicationScoped
public class CustomerInsightService implements CustomerDeletionListener {
    private static final Logger LOG = Logger.getLogger(CustomerInsightService.class);
    private static final ZoneId BRUSSELS = ZoneId.of("Europe/Brussels");
    private static final Duration LEASE = Duration.ofMinutes(2);
    private static final Duration FRESH = Duration.ofMinutes(1);
    private static final int PAGE = 5;

    @Inject EntityManager em;
    @Inject CustomerFigures calculator;
    @Inject CompanyResearchService research;
    @Inject ErpAiService ai;
    @Inject ObjectMapper json;

    private final ThreadPoolExecutor writers = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), Thread.ofPlatform().name("customer-advice-", 1).daemon(true).factory());

    public record Advice(long id, Instant createdAt, Figures basis, ErpAiResource.ExplainAnswer answer) {}
    public record History(List<Advice> items, boolean more) {}
    public record View(long customerId, Instant checkedAt, boolean refreshNeeded, Snapshot data,
                       boolean aiAvailable, String adviceState, boolean adviceCurrent, History history, CompanyResearch.View companyCheck) {}
    private record Job(long customerId, String token, Figures facts) {}
    private record Start(View view, Job job) {}

    private record Directory(long revision, LocalDate day, Instant at, List<Glance> rows) {}
    private Directory directory;

    /** One small read per open directory. Share the computation across devices for up to a minute. */
    public synchronized List<Glance> directory() {
        long current = revision();
        LocalDate today = LocalDate.now(BRUSSELS);
        if (directory == null || !directory.day().equals(today) || current != directory.revision()
                || directory.at().plus(FRESH).isBefore(Instant.now())) {
            directory = new Directory(current, today, Instant.now(), calculator.glances(today));
        }
        return directory.rows();
    }

    @PreDestroy
    void stop() { writers.shutdownNow(); }

    @Override
    public void beforeDelete(long customerId) {
        CustomerAdviceEntity.delete("customerId", customerId);
        CustomerInsightEntity.deleteById(customerId);
    }

    /** Serve the saved snapshot immediately. A client rechecks stale data without hiding it. */
    @Transactional
    public View read(long id, boolean refresh) {
        CustomerInsightEntity row = refresh ? calculate(id, true) : CustomerInsightEntity.findById(id);
        if (row == null) row = calculate(id, false);
        return view(row);
    }

    @Transactional
    public History earlier(long id, long before) {
        if (before <= 0 || CustomerInsightEntity.findById(id) == null) throw new NotFoundException();
        return history(id, before);
    }

    private History history(long id, long before) {
        List<CustomerAdviceEntity> entries = CustomerAdviceEntity.<CustomerAdviceEntity>find(
                "customerId = ?1 and id < ?2 order by id desc", id, before).page(0, PAGE + 1).list();
        return new History(entries.stream().limit(PAGE).map(row -> new Advice(row.id, row.createdAt,
                decode(row.basisJson, Figures.class), decode(row.answerJson, ErpAiResource.ExplainAnswer.class))).toList(),
                entries.size() > PAGE);
    }

    private boolean running(CustomerInsightEntity row) {
        return row.adviceToken != null && row.requestedAt != null && row.requestedAt.plus(LEASE).isAfter(Instant.now());
    }

    private View view(CustomerInsightEntity row) {
        Snapshot data = decode(row.figuresJson, Snapshot.class);
        History previous = history(row.customerId, Long.MAX_VALUE);
        boolean current = !previous.items().isEmpty() && previous.items().getFirst().basis().equals(data.figures());
        String state = running(row) ? "RUNNING" : row.adviceToken != null ? "INTERRUPTED"
                : row.failure != null ? row.failure : "IDLE";
        return new View(row.customerId, row.checkedAt, stale(row, data.figures()), data, ai.status().available(),
                state, current, previous, research.savedForCustomer(row.customerId));
    }

    private long revision() {
        // Indexed high-water mark. No change to a sale, payment or catalogue row is required for caching.
        Long latest = em.createQuery("select max(a.id) from ActivityLogEntity a", Long.class).getSingleResult();
        return latest == null ? 0 : latest;
    }

    private boolean stale(CustomerInsightEntity row, Figures figures) {
        return !LocalDate.now(BRUSSELS).equals(figures.today()) || row.checkedAt.plus(FRESH).isBefore(Instant.now())
                || row.activityId != revision();
    }

    /** Lock only this customer's snapshot. The customer is locked only while creating its first row. */
    private CustomerInsightEntity calculate(long id, boolean force) {
        CustomerInsightEntity row = CustomerInsightEntity.findById(id, LockModeType.PESSIMISTIC_WRITE);
        if (row == null) {
            if (em.find(SalesEntities.CustomerEntity.class, id, LockModeType.PESSIMISTIC_WRITE) == null) {
                throw new NotFoundException();
            }
            row = CustomerInsightEntity.findById(id, LockModeType.PESSIMISTIC_WRITE);
        }
        if (row != null && !force && !stale(row, decode(row.figuresJson, Snapshot.class).figures())) return row;
        long marker = revision();
        Snapshot data = calculator.calculate(id, LocalDate.now(BRUSSELS));
        boolean first = row == null;
        if (first) {
            row = new CustomerInsightEntity();
            row.customerId = id;
        }
        row.checkedAt = Instant.now();
        row.activityId = marker;
        row.figuresJson = encode(data);
        if (first) row.persist();
        return row;
    }

    /** Only an explicit tap can start AI. The server supplies all figures and chooses their owner. */
    public View advise(long id, boolean regenerate) {
        Start start = QuarkusTransaction.requiringNew().call(() -> reserve(id, regenerate));
        if (start.job() == null) return start.view();
        try {
            writers.execute(() -> generate(start.job()));
        } catch (RejectedExecutionException full) {
            finish(start.job(), null, "BUSY");
            return QuarkusTransaction.requiringNew().call(() -> view(CustomerInsightEntity.findById(id)));
        }
        return start.view();
    }

    private Start reserve(long id, boolean regenerate) {
        CustomerInsightEntity row = calculate(id, false);
        View current = view(row);
        if (running(row) || !current.aiAvailable() || current.data().figures().documents() == 0
                || current.adviceCurrent() && (!regenerate || current.history().items().getFirst().createdAt()
                        .plusSeconds(20).isAfter(Instant.now()))) return new Start(current, null);
        row.adviceToken = UUID.randomUUID().toString();
        row.requestedAt = Instant.now();
        row.failure = null;
        return new Start(view(row), new Job(id, row.adviceToken, current.data().figures()));
    }

    private void generate(Job job) {
        ErpAiResource.ExplainAnswer answer;
        try {
            // A customer can disappear, or a stale lease be replaced, while this request is queued.
            boolean valid = QuarkusTransaction.requiringNew().call(() -> {
                CustomerInsightEntity row = CustomerInsightEntity.findById(job.customerId());
                return row != null && job.token().equals(row.adviceToken) && running(row);
            });
            if (!valid) return;
            Figures facts = job.facts();
            answer = ai.explain(new ErpAiResource.ExplainRequest("CUSTOMER", "Klant-inzicht",
                    new ErpAiResource.Period(facts.yearAgo().toString(), facts.today().toString()),
                    json.valueToTree(forAi(facts))));
        } catch (RuntimeException failed) {
            boolean limited = failed instanceof WebApplicationException web && web.getResponse().getStatus() == 429;
            LOG.warnf("Customer advice unavailable (%s)", failed.getClass().getSimpleName());
            finish(job, null, limited ? "LIMITED" : "FAILED");
            return;
        }
        finish(job, answer, null);
    }

    /** An old reply never replaces newer work. Its own original figures stay with it even after a payment. */
    private void finish(Job job, ErpAiResource.ExplainAnswer answer, String failure) {
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                CustomerInsightEntity row = CustomerInsightEntity.findById(job.customerId(), LockModeType.PESSIMISTIC_WRITE);
                if (row == null || !job.token().equals(row.adviceToken)) return;
                if (answer != null) {
                    var advice = new CustomerAdviceEntity();
                    advice.customerId = job.customerId();
                    advice.createdAt = Instant.now();
                    advice.basisJson = encode(job.facts());
                    advice.answerJson = encode(answer);
                    advice.persist();
                }
                row.adviceToken = null;
                row.failure = failure;
            });
        } catch (RuntimeException failed) {
            LOG.warnf("Could not save customer advice (%s)", failed.getClass().getSimpleName());
        }
    }

    /** Match the former insightFacts. No customer name, identifiers, address, document or payment rows. */
    private static Map<String, Object> forAi(Figures f) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("today", f.today().toString());
        values.put("year", f.year());
        values.put("previousYear", f.year() - 1);
        values.put("lastOrderDate", f.lastOrder() == null ? null : f.lastOrder().toString());
        values.put("daysSinceLastOrder", f.daysSinceLastOrder());
        values.put("weeksSinceLastOrder", f.daysSinceLastOrder() == null ? null : Math.round(f.daysSinceLastOrder() / 7.0));
        values.put("monthsSinceLastOrder", f.daysSinceLastOrder() == null ? null : Math.round(f.daysSinceLastOrder() / 30.44));
        values.put("ordersLast12Months", f.ordersLast12Months());
        values.put("averageDaysBetweenOrders", f.rhythmDays());
        values.put("averageWeeksBetweenOrders", f.rhythmDays() == null ? null : Math.round(f.rhythmDays() / 7.0));
        values.put("invoicedThisYearExclVat", f.invoicedThisYear());
        values.put("samePeriodLastYearUntil", f.yearAgo().toString());
        values.put("invoicedSamePeriodLastYearExclVat", f.invoicedSamePeriodLastYear());
        values.put("openInclVat", f.openInclVat());
        values.put("overdueInclVat", f.overdueInclVat());
        values.put("averageDaysToPay", f.avgDaysToPay());
        values.put("topProductsLast12Months", f.top().stream()
                .map(p -> Map.of("product", p.name(), "revenueExclVat", p.revenueExclVat())).toList());
        if (f.openQuotes() > 0) {
            values.put("openQuotes", f.openQuotes());
            values.put("openQuotesExclVat", f.openQuotesExclVat());
        }
        return values;
    }

    private String encode(Object data) {
        try { return json.writeValueAsString(data); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Cannot store insight", e); }
    }

    private <T> T decode(String data, Class<T> type) {
        try { return json.readValue(data, type); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Cannot read insight", e); }
    }
}
