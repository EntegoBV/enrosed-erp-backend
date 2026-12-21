package be.enrosed.research;

import be.enrosed.account.LoginRequestReceived;
import be.enrosed.account.CustomerLoginRequestEntity;
import be.enrosed.contact.ContactInquiryEntity;
import be.enrosed.contact.ContactInquiryReceived;
import be.enrosed.sales.application.WebOrderEvents;
import be.enrosed.sales.application.WebsiteQuotePushNotifier;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.NotFoundException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static be.enrosed.research.CompanyResearch.*;

/**
 * After commit only. A successful public submission never waits for a lookup or depends on its outcome.
 * The same business identifiers in a quote and its login share a run, as do staff on different devices.
 * Every remote call sits outside a database transaction. A request opened after a restart can reclaim a stale run.
 */
@ApplicationScoped
public class CompanyResearchService {
    private static final Logger LOG = Logger.getLogger(CompanyResearchService.class);
    private static final Duration LEASE = Duration.ofMinutes(3);
    private static final Duration REUSE = Duration.ofHours(24);
    private static final Duration BACKOFF = Duration.ofMinutes(10);
    private static final Duration COOLDOWN = Duration.ofSeconds(30);

    @Inject ResearchRequests requests;
    @Inject CompanyRegisters registers;
    @Inject CompanyWebSearch web;
    @Inject ObjectMapper json;
    @ConfigProperty(name = "enrosed.research.enabled", defaultValue = "true") boolean enabled;
    @ConfigProperty(name = "enrosed.research.per-hour", defaultValue = "15") int perHour;
    @ConfigProperty(name = "enrosed.research.per-day", defaultValue = "60") int perDay;

    private final ExecutorService vatChecks = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("company-vies").daemon(true).factory());
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(40), Thread.ofPlatform().name("company-research-", 1).daemon(true).factory());

    private record Claim(View view, Long runId, CompanyInput input) {
        static Claim reuse(View view) { return new Claim(view, null, null); }
    }

    @PreDestroy
    void shutdown() { workers.shutdownNow(); vatChecks.shutdownNow(); }

    void login(@Observes(during = TransactionPhase.AFTER_SUCCESS) LoginRequestReceived event) {
        if (!event.changed()) prepare(Kind.LOGIN, event.id());
    }

    void contact(@Observes(during = TransactionPhase.AFTER_SUCCESS) ContactInquiryReceived event) {
        prepare(Kind.CONTACT, event.id());
    }

    void quote(@Observes(during = TransactionPhase.AFTER_SUCCESS) WebsiteQuotePushNotifier.Ready event) {
        prepare(Kind.SALE, event.orderId());
    }

    void order(@Observes(during = TransactionPhase.AFTER_SUCCESS) WebOrderEvents.Placed event) {
        prepare(Kind.SALE, event.orderId());
    }

    private void prepare(Kind kind, long id) {
        if (!enabled) return;
        try {
            workers.execute(() -> {
                try {
                    Claim claim = claim(kind, id, false);
                    if (claim.runId() != null) perform(claim);
                } catch (RuntimeException failed) {
                    LOG.warnf("Company research not prepared (%s)", failed.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException full) {
            LOG.warn("Company research queue busy, will retry when staff open the request");
        }
    }

    @Transactional
    public View get(Kind kind, long id) {
        if (!enabled) return View.empty("OFF");
        var subject = requests.lookup(kind, id);
        if (subject == null) return View.empty("SKIPPED");
        ResearchRun latest = latest(subject.key());
        View current = latest == null ? View.empty(subject.open() ? "NONE" : "SKIPPED") : view(latest, subject.open());
        if (kind != Kind.CUSTOMER) return current;
        if ("READY".equals(current.state()) && current.report() != null && current.startedAt().plus(REUSE).isBefore(Instant.now())) {
            current = new View("READY", current.startedAt(), current.refreshAt(),
                    current.report().withNote("Deze controle is ouder dan één dag. Controleer het btw-nummer opnieuw voor gebruik."));
        }
        return current.forCustomer(subject.input());
    }

    /** At most three prior checks from the normal retention window. Never start searches from history. */
    @Transactional
    public List<View> previous(long id) {
        if (!enabled) return List.of();
        var subject = requests.lookup(Kind.CUSTOMER, id);
        return ResearchRun.<ResearchRun>find("fingerprint = ?1 and state = 'READY' and reportJson is not null"
                + " and startedAt >= ?2 order by startedAt desc, id desc", subject.key(), Instant.now().minus(Duration.ofDays(14)))
                .page(0, 4).list().stream().skip(1).map(row -> view(row, false))
                .filter(row -> row.report() != null).toList();
    }

    public View start(Kind kind, long id, boolean refresh) {
        if (!enabled) return View.empty("OFF");
        Claim claim = claim(kind, id, refresh);
        if (claim.runId() != null) {
            try {
                workers.execute(() -> perform(claim));
            } catch (RejectedExecutionException full) {
                save(claim.runId(), null, "FAILED");
                return View.empty("BUSY");
            }
        }
        return claim.view();
    }

    /** Serialize the short check-and-reserve through commit, including the global rolling limits. */
    private synchronized Claim claim(Kind kind, long id, boolean refresh) {
        try {
            return QuarkusTransaction.requiringNew().call(() -> reserve(kind, id, refresh));
        } catch (RuntimeException failed) {
            // A second replica can have won the unique active_key during a rolling release.
            for (Throwable cause = failed; cause != null; cause = cause.getCause()) {
                if (cause instanceof NotFoundException missing) throw missing;
                if (cause instanceof org.hibernate.exception.ConstraintViolationException) {
                    return Claim.reuse(QuarkusTransaction.requiringNew().call(() -> get(kind, id)));
                }
                if (cause == cause.getCause()) break;
            }
            throw failed;
        }
    }

    private Claim reserve(Kind kind, long id, boolean refresh) {
        var subject = requests.lookup(kind, id);
        if (subject == null) return Claim.reuse(View.empty("SKIPPED"));
        CompanyInput input = subject.input();
        String key = subject.key();
        if (kind == Kind.CUSTOMER && input.vat().problem() != null
                && (!input.canSearchName() || input.vat().countryMismatch())) {
            return Claim.reuse(View.empty("NONE").forCustomer(input));
        }
        Instant now = Instant.now();
        ResearchRun recent = latest(key);
        if (recent != null) {
            View view = view(recent, subject.open());
            if (!subject.open() || "RUNNING".equals(view.state())) return Claim.reuse(view);
            boolean unavailable = "FAILED".equals(view.state()) || view.report() == null
                    || "UNAVAILABLE".equals(view.report().vat().status())
                    || "UNAVAILABLE".equals(view.report().aiState())
                    || view.report().registry() != null && "UNAVAILABLE".equals(view.report().registry().state());
            Duration ttl = refresh ? COOLDOWN : unavailable ? BACKOFF : REUSE;
            boolean expiredLease = recent.activeKey != null;
            if (!expiredLease && recent.startedAt.plus(ttl).isAfter(now)) return Claim.reuse(view);
            if (expiredLease) {
                recent.activeKey = null;
                recent.state = "FAILED";
                ResearchRun.flush();
            }
        } else if (!subject.open()) return Claim.reuse(View.empty("SKIPPED"));
        if (ResearchRun.count("startedAt >= ?1", now.minus(Duration.ofHours(1))) >= perHour
                || ResearchRun.count("startedAt >= ?1", now.minus(Duration.ofDays(1))) >= perDay) {
            return Claim.reuse(recent == null ? View.empty("LIMITED")
                    : new View("LIMITED", recent.startedAt, null, view(recent, false).report()));
        }
        ResearchRun row = new ResearchRun();
        row.fingerprint = key;
        row.activeKey = key;
        row.state = "RUNNING";
        row.startedAt = now;
        row.persistAndFlush();
        return new Claim(view(row, true), row.id, input);
    }

    public Map<Long, Hint> loginHints(List<CustomerLoginRequestEntity> rows) {
        Map<Long, ResearchRequests.Subject> subjects = new HashMap<>();
        rows.forEach(row -> subjects.put(row.id, ResearchRequests.loginSubject(row)));
        return hints(subjects);
    }

    public Map<Long, Hint> contactHints(List<ContactInquiryEntity> rows) {
        Map<Long, ResearchRequests.Subject> subjects = new HashMap<>();
        rows.forEach(row -> subjects.put(row.id, ResearchRequests.contactSubject(row)));
        return hints(subjects);
    }

    /** One bounded cache read per staff page. Scrolling through the inbox never contacts providers. */
    private Map<Long, Hint> hints(Map<Long, ResearchRequests.Subject> subjects) {
        if (!enabled) return Map.of();
        try {
            Map<Long, String> keys = new HashMap<>();
            subjects.forEach((id, subject) -> {
                if (subject != null && subject.open()) keys.put(id, subject.key());
            });
            if (keys.isEmpty()) return Map.of();
            var runs = ResearchRun.<ResearchRun>find("fingerprint in ?1 and startedAt >= ?2 order by id desc",
                    new HashSet<>(keys.values()), Instant.now().minus(REUSE)).list();
            Map<String, Hint> found = new HashMap<>();
            for (var run : runs) {
                if (found.containsKey(run.fingerprint)) continue;
                Report data = report(run);
                found.put(run.fingerprint, data == null || !"READY".equals(run.state) ? null : hint(data));
            }
            Map<Long, Hint> result = new HashMap<>();
            keys.forEach((id, key) -> {
                if (found.get(key) != null) result.put(id, found.get(key));
            });
            return result;
        } catch (RuntimeException failed) {
            LOG.warnf("Company hints unavailable (%s)", failed.getClass().getSimpleName());
            return Map.of();
        }
    }

    private static Hint hint(Report data) {
        Vat vat = data.vat();
        if ("DIFFERENT".equals(vat.nameMatch()) || data.registry() != null
                && "DIFFERENT".equals(CompanyInput.compare(data.company(), data.registry().name()))) {
            return new Hint("Naam wijkt af", true);
        }
        if (vat.countryMismatch()) return new Hint("Btw-land wijkt af", true);
        if (data.registry() != null && "INACTIVE".equals(data.registry().situation())) return new Hint("Niet actief", true);
        return switch (vat.status()) {
            case "VALID" -> new Hint("Btw geldig" + (data.registry() != null && data.registry().startDate() != null
                    ? " · sinds " + data.registry().startDate().substring(0, 4) : ""), !data.warnings().isEmpty());
            case "INVALID" -> new Hint("Niet bevestigd in VIES", true);
            case "FORMAT" -> new Hint("Controleer btw-nummer", true);
            case "UNAVAILABLE" -> new Hint("VIES niet bereikbaar", true);
            case "UNSUPPORTED" -> new Hint("Land buiten VIES", false);
            default -> new Hint(data.activity() == null ? "Geen btw-nummer" : "AI-beschrijving · geen btw-nummer", false);
        };
    }

    private ResearchRun latest(String fingerprint) {
        return ResearchRun.<ResearchRun>find("fingerprint = ?1 order by startedAt desc, id desc", fingerprint).firstResult();
    }

    /** A dossier only reads existing checks. Opening a customer cannot trigger an external query or charge. */
    public View savedForCustomer(long customerId) {
        if (!enabled) return null;
        var subject = requests.customer(customerId);
        CompanyInput input = subject.input();
        ResearchRun prior = completed(subject.key());
        if (prior == null) return null;
        Report saved = report(prior);
        if (saved == null || conflict(input.company(), saved.vat(), saved.registry())) return null;
        if (prior.startedAt.plus(REUSE).isBefore(Instant.now())) {
            saved = saved.withNote("Dit is een eerdere bedrijfscheck. Controleer het btw-nummer opnieuw in VIES voor je het gebruikt.");
        }
        return new View("READY", prior.startedAt, null, saved);
    }

    private ResearchRun completed(String key) {
        return ResearchRun.<ResearchRun>find("fingerprint = ?1 and state = 'READY' and reportJson is not null"
                + " order by startedAt desc, id desc", key).firstResult();
    }

    private View view(ResearchRun row, boolean open) {
        boolean expired = row.activeKey != null && row.startedAt.plus(LEASE).isBefore(Instant.now());
        if (row.activeKey != null || "FAILED".equals(row.state)) {
            ResearchRun previous = completed(row.fingerprint);
            if (previous != null) {
                Report prior = report(previous);
                if (prior != null) {
                    Report saved = prior.withNote(expired || "FAILED".equals(row.state)
                            ? "De nieuwe controle is niet gelukt. Dit is het vorige resultaat."
                            : "Dit is de vorige controle. De nieuwe gegevens volgen automatisch.");
                    return new View(expired ? "FAILED" : row.state, previous.startedAt,
                            open ? row.startedAt.plus(COOLDOWN) : null, saved);
                }
            }
        }
        return new View(expired ? "FAILED" : row.state, row.startedAt, open ? row.startedAt.plus(COOLDOWN) : null,
                report(row));
    }

    private Report report(ResearchRun row) {
        if (row.reportJson == null) return null;
        try {
            Report saved = json.readValue(row.reportJson, Report.class);
            // Old snapshots already contain the VIES reply. Offer a verified office without a new paid check.
            if (saved != null && !saved.identityConflict() && saved.suggestion() == null && "VALID".equals(saved.vat().status())
                    && saved.vat().address() != null && saved.vat().number() != null) {
                CompanyInput original = CompanyInput.create(saved.company(), null, saved.vat().number(), null, false);
                Suggestion offer = Address.suggest(original, saved.vat(), saved.registry(), null, null);
                if (offer != null) return saved.withSuggestion(offer);
            }
            return saved;
        } catch (JsonProcessingException bad) {
            LOG.warn("Unreadable company research report");
            return null;
        }
    }

    private void perform(Claim claim) {
        long id = claim.runId();
        try {
            CompanyInput input = claim.input();
            Web pending = Web.empty("PENDING");
            Vat vat;
            Filing filing;
            if ("BE".equals(input.vat().prefix()) && input.vat().problem() == null) {
                // A slow national VAT service should not prevent the annual accounts appearing immediately.
                var checking = CompletableFuture.supplyAsync(() -> registers.check(input), vatChecks);
                Vat waiting = new Vat("PENDING", input.vat().number(), null, null, null,
                        "UNKNOWN", input.vat().countryMismatch(), input.fromMessage());
                filing = registers.filing(input, waiting);
                if (!checking.isDone() && !save(id, combine(input, waiting, filing, pending), "RUNNING")) return;
                vat = checking.join();
            } else {
                vat = input.vat().problem() == null
                        ? CompletableFuture.supplyAsync(() -> registers.check(input), vatChecks).join()
                        : registers.check(input);
                if (!save(id, combine(input, vat, Filing.none(), pending), "RUNNING")) return;
                filing = registers.filing(input, vat);
            }
            if (filing.registry() != null && !save(id, combine(input, vat, filing, pending), "RUNNING")) return;
            boolean searchNumber = CompanyWebSearch.canFindNumber(input, vat, filing);
            Suggestion verified = null;
            if (searchNumber && "BE".equals(input.country())) {
                verified = verifyAlternative(input, registers.belgianNumber(input));
                if (verified != null && !save(id, combine(input, vat, filing, pending).withSuggestion(verified), "RUNNING")) return;
            }
            Web summary = web.research(input, vat, filing);
            Report result = combine(input, vat, filing, summary);
            if (verified == null && searchNumber && summary.candidate() != null) {
                verified = verifyAlternative(input, summary.candidate());
            }
            save(id, verified == null ? result : result.withSuggestion(verified), "READY");
            LOG.infof("Company research completed: VAT %s, register %s, web %s", vat.status(),
                    filing.registry() == null ? "-" : filing.registry().state(), summary.state());
        } catch (RuntimeException failed) {
            LOG.warnf("Company research interrupted (%s)", failed.getClass().getSimpleName());
            save(id, null, "FAILED");
        }
    }

    /** The model cannot declare a number valid or change the submitted details. Require an independent VIES match. */
    private Suggestion verifyAlternative(CompanyInput input, Fact found) {
        if (found == null || found.text().equals(input.vat().number())) return null;
        CompanyInput candidate = CompanyInput.create(input.company(), input.country(), found.text(), null, false);
        if (candidate.vat().problem() != null || candidate.vat().countryMismatch()) return null;
        Vat checked = CompletableFuture.supplyAsync(() -> registers.check(candidate), vatChecks).join();
        return Address.suggest(candidate, checked, null, null, found);
    }

    private boolean save(long id, Report report, String state) {
        return QuarkusTransaction.requiringNew().call(() -> {
            ResearchRun row = ResearchRun.findById(id, LockModeType.PESSIMISTIC_WRITE);
            if (row == null || row.activeKey == null) return false;
            if (report != null) row.reportJson = json.writeValueAsString(report);
            row.state = state;
            if (!"RUNNING".equals(state)) row.activeKey = null;
            return true;
        });
    }

    @Scheduled(every = "12h", delayed = "2m", identity = "company-research-retention",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    @Transactional
    void clean() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(14));
        if (ResearchRun.count("startedAt < ?1", cutoff) == 0) return;
        var keep = requests.retainedIdentities();
        var em = ResearchRun.getEntityManager();
        var rows = em.createQuery("select r.id, r.fingerprint, r.state, r.startedAt from ResearchRun r"
                + " order by r.startedAt desc, r.id desc", Object[].class).getResultList();
        var obsolete = new java.util.ArrayList<Long>();
        for (Object[] row : rows) {
            if ("READY".equals(row[2]) && keep.remove((String) row[1])) continue;
            if (((Instant) row[3]).isBefore(cutoff)) obsolete.add((Long) row[0]);
        }
        for (int i = 0; i < obsolete.size(); i += 500) {
            ResearchRun.delete("id in ?1 and startedAt < ?2", obsolete.subList(i, Math.min(i + 500, obsolete.size())), cutoff);
        }
    }
}
