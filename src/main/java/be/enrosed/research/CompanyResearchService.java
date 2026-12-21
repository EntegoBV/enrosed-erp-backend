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
    private static final Duration FRESH_VAT = Duration.ofHours(24);
    private static final Duration BACKOFF = Duration.ofMinutes(10);
    private static final Duration COOLDOWN = Duration.ofSeconds(30);

    @Inject ResearchRequests requests;
    @Inject CompanyRegisters registers;
    @Inject CompanyWebSearch web;
    @Inject ObjectMapper json;
    @ConfigProperty(name = "enrosed.research.enabled", defaultValue = "true") boolean enabled;
    @ConfigProperty(name = "enrosed.research.per-hour", defaultValue = "15") int perHour;
    @ConfigProperty(name = "enrosed.research.per-day", defaultValue = "60") int perDay;

    private final ExecutorService earlyProfiles = Executors.newVirtualThreadPerTaskExecutor();
    private final ExecutorService vatChecks = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("company-vies").daemon(true).factory());
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(40), Thread.ofPlatform().name("company-research-", 1).daemon(true).factory());

    private record Claim(View view, Long runId, CompanyInput input) {
        static Claim reuse(View view) { return new Claim(view, null, null); }
    }

    @PreDestroy
    void shutdown() { workers.shutdownNow(); vatChecks.shutdownNow(); earlyProfiles.shutdownNow(); }

    /** Adopt the verified lookup key for reports written before it existed, without replaying a single search. */
    void restoreLinks(@Observes io.quarkus.runtime.StartupEvent ready) {
        if (!enabled) return;
        workers.execute(() -> {
            try {
                long after = 0;
                while (!Thread.currentThread().isInterrupted()) {
                    long cursor = after;
                    after = QuarkusTransaction.requiringNew().call(() -> {
                        var rows = ResearchRun.<ResearchRun>find("id > ?1 and confirmedKey is null and state = 'READY'"
                                + " and reportJson is not null order by id", cursor).page(0, 100).list();
                        for (var row : rows) {
                            String key = SavedResearch.confirmedKey(report(row));
                            if (key != null) row.confirmedKey = key;
                        }
                        return rows.size() == 100 ? rows.getLast().id : 0L;
                    });
                    if (after == 0) break;
                }
            } catch (RuntimeException failed) {
                LOG.warnf("Could not link old research reports (%s)", failed.getClass().getSimpleName());
            }
        });
    }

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
        ResearchRun latest = latest(subject);
        View current = latest == null ? View.empty(subject.open() ? "NONE" : "SKIPPED") : view(latest, subject.open(), subject);
        if (kind != Kind.CUSTOMER) return current;
        return current.forCustomer(subject.input());
    }

    /** Fetch index metadata only, in two reads regardless of the number of customers. No report text or external calls. */
    @Transactional
    public List<CustomerStatus> customerStatuses() {
        if (!enabled) return List.of();
        var customers = requests.customerIdentities();
        if (customers.isEmpty()) return List.of();
        var rows = ResearchRun.getEntityManager().createQuery("select r.fingerprint,r.state,max(r.startedAt),r.confirmedKey from ResearchRun r"
                + " where (r.state = 'READY' and r.reportJson is not null) or (r.activeKey is not null and r.startedAt >= ?1)"
                + " group by r.fingerprint,r.state,r.confirmedKey", Object[].class)
                .setParameter(1, Instant.now().minus(LEASE)).getResultList();
        Map<String, Instant> times = new HashMap<>();
        var running = new HashSet<String>();
        for (Object[] row : rows) {
            if ("READY".equals(row[1])) {
                times.merge((String) row[0], (Instant) row[2], CompanyResearchService::newer);
                if (row[3] != null) times.merge((String) row[3], (Instant) row[2], CompanyResearchService::newer);
            } else running.add((String) row[0]);
        }
        var result = new java.util.ArrayList<CustomerStatus>();
        customers.forEach((id, key) -> {
            Instant saved = newer(times.get(key.direct()), times.get(key.confirmed()));
            boolean active = running.contains(key.direct());
            if (saved != null || active) result.add(new CustomerStatus(id, saved, active));
        });
        return result;
    }

    private static Instant newer(Instant first, Instant second) {
        return second == null || first != null && first.isAfter(second) ? first : second;
    }

    /** Keep three prior completed checks for a linked dossier. Never start a search from history. */
    @Transactional
    public List<View> previous(long id) {
        if (!enabled) return List.of();
        var subject = requests.lookup(Kind.CUSTOMER, id);
        return ResearchRun.<ResearchRun>find("(fingerprint = ?1 or confirmedKey = ?2) and state = 'READY' and reportJson is not null"
                + " order by startedAt desc, id desc", subject.key(), subject.input().confirmedKey())
                .page(0, 4).list().stream().skip(1).map(row -> view(row, false, subject))
                .filter(row -> row.report() != null).toList();
    }

    public View start(Kind kind, long id, boolean refresh) {
        if (!enabled) return View.empty("OFF");
        return schedule(claim(kind, id, refresh));
    }

    /** A deliberate staff action. Polling only reads, even if a run disappeared after a restart. */
    public View draft(CompanyInput input, boolean poll, boolean refresh) {
        if (!enabled) return View.empty("OFF");
        var subject = new ResearchRequests.Subject(input, true);
        if (poll) return QuarkusTransaction.requiringNew().call(() -> readDraft(subject));
        return schedule(claim(Kind.CUSTOMER, 0, refresh, subject));
    }

    private View readDraft(ResearchRequests.Subject subject) {
        ResearchRun latest = latest(subject);
        return latest == null ? View.empty("NONE") : view(latest, true, subject);
    }

    private View schedule(Claim claim) {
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
    private Claim claim(Kind kind, long id, boolean refresh) {
        return claim(kind, id, refresh, null);
    }

    private synchronized Claim claim(Kind kind, long id, boolean refresh, ResearchRequests.Subject draft) {
        try {
            return QuarkusTransaction.requiringNew().call(() ->
                    reserve(kind, draft == null ? requests.lookup(kind, id) : draft, refresh));
        } catch (RuntimeException failed) {
            // A second replica can have won the unique active_key during a rolling release.
            for (Throwable cause = failed; cause != null; cause = cause.getCause()) {
                if (cause instanceof NotFoundException missing) throw missing;
                if (cause instanceof org.hibernate.exception.ConstraintViolationException) {
                    return Claim.reuse(QuarkusTransaction.requiringNew().call(() -> draft == null ? get(kind, id) : readDraft(draft)));
                }
                if (cause == cause.getCause()) break;
            }
            throw failed;
        }
    }

    private Claim reserve(Kind kind, ResearchRequests.Subject subject, boolean refresh) {
        if (subject == null) return Claim.reuse(View.empty("SKIPPED"));
        CompanyInput input = subject.input();
        String key = subject.key();
        if (kind == Kind.CUSTOMER && input.vat().problem() != null
                && (!input.canSearchName() || input.vat().countryMismatch())) {
            return Claim.reuse(View.empty("NONE").forCustomer(input));
        }
        Instant now = Instant.now();
        ResearchRun recent = latest(subject);
        if (recent != null) {
            View view = view(recent, subject.open(), subject);
            if (!subject.open() || "RUNNING".equals(view.state())) return Claim.reuse(view);
            // A completed investigation never expires on opening. Only a deliberate update can spend again.
            if (!refresh && "READY".equals(view.state()) && view.report() != null) return Claim.reuse(view);
            Duration ttl = refresh ? COOLDOWN : BACKOFF;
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
                    : new View("LIMITED", recent.startedAt, null, view(recent, false, subject).report()));
        }
        ResearchRun row = new ResearchRun();
        row.fingerprint = key;
        row.activeKey = key;
        row.state = "RUNNING";
        row.startedAt = now;
        row.persistAndFlush();
        return new Claim(view(row, true, subject), row.id, input);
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
                    new HashSet<>(keys.values()), Instant.now().minus(FRESH_VAT)).list();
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

    private ResearchRun latest(ResearchRequests.Subject subject) {
        return ResearchRun.<ResearchRun>find("fingerprint = ?1 or confirmedKey = ?2 order by startedAt desc, id desc",
                subject.key(), subject.input().confirmedKey()).firstResult();
    }

    /** A dossier only reads existing checks. Opening a customer cannot trigger an external query or charge. */
    public View savedForCustomer(long customerId) {
        if (!enabled) return null;
        var subject = requests.customer(customerId);
        CompanyInput input = subject.input();
        ResearchRun prior = completed(subject);
        if (prior == null) return null;
        Report saved = matching(prior, subject);
        if (saved == null || conflict(input.company(), saved.vat(), saved.registry())) return null;
        if (prior.startedAt.plus(FRESH_VAT).isBefore(Instant.now())) {
            saved = saved.withNote("Dit is een eerdere bedrijfscheck. Controleer het btw-nummer opnieuw in VIES voor je het gebruikt.");
        }
        return new View("READY", prior.startedAt, null, saved);
    }

    private ResearchRun completed(ResearchRequests.Subject subject) {
        return ResearchRun.<ResearchRun>find("(fingerprint = ?1 or confirmedKey = ?2) and state = 'READY' and reportJson is not null"
                + " order by startedAt desc, id desc", subject.key(), subject.input().confirmedKey()).firstResult();
    }

    private Report matching(ResearchRun row, ResearchRequests.Subject subject) {
        Report data = report(row);
        return data == null || subject.key().equals(row.fingerprint) ? data : SavedResearch.forConfirmed(data, subject.input());
    }

    private View view(ResearchRun row, boolean open, ResearchRequests.Subject subject) {
        boolean expired = row.activeKey != null && row.startedAt.plus(LEASE).isBefore(Instant.now());
        if (row.activeKey != null || "FAILED".equals(row.state)) {
            ResearchRun previous = completed(subject);
            if (previous != null) {
                Report prior = matching(previous, subject);
                if (prior != null) {
                    Report saved = prior.withNote(expired || "FAILED".equals(row.state)
                            ? "De nieuwe controle is niet gelukt. Dit is het vorige resultaat."
                            : "Dit is de vorige controle. De nieuwe gegevens volgen automatisch.");
                    return new View(expired ? "FAILED" : row.state, previous.startedAt,
                            open ? row.startedAt.plus(COOLDOWN) : null, saved);
                }
            }
        }
        Report result = matching(row, subject);
        if (result != null && "READY".equals(row.state) && row.startedAt.plus(FRESH_VAT).isBefore(Instant.now())) {
            result = result.withNote("Dit is een bewaard rapport. Controleer het btw-nummer opnieuw voor gebruik.");
        }
        return new View(expired ? "FAILED" : row.state, row.startedAt, open ? row.startedAt.plus(COOLDOWN) : null, result);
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
            CompletableFuture<Web> early = null;
            if (("BE".equals(input.vat().prefix()) || "FR".equals(input.vat().prefix())) && input.vat().problem() == null) {
                // A slow national VAT service should not prevent the annual accounts appearing immediately.
                var checking = CompletableFuture.supplyAsync(() -> registers.check(input), vatChecks);
                Vat waiting = new Vat("PENDING", input.vat().number(), null, null, null,
                        "UNKNOWN", input.vat().countryMismatch(), input.fromMessage());
                filing = registers.filing(input, waiting);
                if (!checking.isDone()) {
                    if (!save(id, combine(input, waiting, filing, pending), "RUNNING")) return;
                    if (!waiting.countryMismatch() && filing.registry() != null
                            && "MATCH".equals(CompanyInput.compare(input.company(), filing.registry().name()))) {
                        // This registry already matches both number and name. The final VIES reply still gates disclosure.
                        Filing matched = filing;
                        early = CompletableFuture.supplyAsync(() -> web.research(input, waiting, matched), earlyProfiles);
                    }
                }
                vat = checking.join();
                if (filing.registry() == null && "FR".equals(input.vat().prefix()) && "VALID".equals(vat.status())) {
                    filing = registers.filing(input, vat);
                }
            } else {
                vat = input.vat().problem() == null
                        ? CompletableFuture.supplyAsync(() -> registers.check(input), vatChecks).join()
                        : registers.check(input);
                if (!save(id, combine(input, vat, Filing.none(), pending), "RUNNING")) return;
                filing = registers.filing(input, vat);
            }
            if (filing.registry() != null && !save(id, combine(input, vat, filing, pending), "RUNNING")) return;
            boolean searchNumber = CompanyWebSearch.canFindNumber(input, vat, filing);
            Alternative verified = searchNumber ? verifyAlternative(input, registers.numberByName(input), true) : null;
            if (verified != null) {
                filing = verified.filing();
                if (!save(id, verified.annotate(combine(input, vat, filing, pending)), "RUNNING")) return;
            }
            Web summary;
            if (early != null) summary = early.join();
            else if (verified == null || verified.proposal() == null) summary = web.research(input, vat, filing);
            else summary = web.research(verified.input(), verified.vat(), filing);
            if (verified == null && searchNumber && summary.candidate() != null) {
                verified = verifyAlternative(input, summary.candidate(), false);
                if (verified != null) filing = verified.filing();
            }
            Report result = combine(input, vat, filing, summary);
            if (verified != null) result = verified.annotate(result);
            save(id, result, "READY");
            LOG.infof("Company research completed: VAT %s, register %s, web %s", vat.status(),
                    filing.registry() == null ? "-" : filing.registry().state(), summary.state());
        } catch (RuntimeException failed) {
            LOG.warnf("Company research interrupted (%s)", failed.getClass().getSimpleName());
            save(id, null, "FAILED");
        }
    }

    /** The model cannot declare a number valid or change the submitted details. Require an independent VIES match. */
    private record Alternative(CompanyInput input, Vat vat, Filing filing, Suggestion proposal) {
        Report annotate(Report result) {
            if (proposal == null) return result.withNote("Mogelijke onderneming op naam en land. VIES heeft deze koppeling niet bevestigd. Controleer het register.");
            return result.withSuggestion(proposal)
                    .withNote("De bedrijfsgegevens horen bij het voorgestelde nummer " + vat.number()
                            + ". Het opgegeven nummer blijft ongewijzigd.");
        }
    }

    private Alternative verifyAlternative(CompanyInput input, Fact found, boolean officialSearch) {
        if (found == null || found.text().equals(input.vat().number())) return null;
        CompanyInput candidate = CompanyInput.create(input.company(), input.country(), found.text(), null, false);
        if (candidate.vat().problem() != null || candidate.vat().countryMismatch()) return null;
        var checking = CompletableFuture.supplyAsync(() -> registers.check(candidate), vatChecks);
        Filing filing = officialSearch ? registers.filing(candidate, new Vat("PENDING", candidate.vat().number(),
                null, null, null, "UNKNOWN", false, false)) : null;
        Vat checked = checking.join();
        if (!"VALID".equals(checked.status()) || !"MATCH".equals(checked.nameMatch())) {
            // A unique national registry hit provides a labelled lead, never a valid number or copyable address.
            if (filing != null && filing.registry() != null && !"DIFFERENT".equals(checked.nameMatch())
                    && "ACTIVE".equals(filing.registry().situation())
                    && "MATCH".equals(CompanyInput.compare(input.company(), filing.registry().name()))) {
                return new Alternative(candidate, checked, filing, null);
            }
            return null;
        }
        if (filing == null) filing = registers.filing(candidate, checked);
        Suggestion proposal = Address.suggest(candidate, checked, filing.registry(), null, found);
        return proposal == null ? null : new Alternative(candidate, checked, filing, proposal);
    }

    private boolean save(long id, Report report, String state) {
        return QuarkusTransaction.requiringNew().call(() -> {
            ResearchRun row = ResearchRun.findById(id, LockModeType.PESSIMISTIC_WRITE);
            if (row == null || row.activeKey == null) return false;
            if (report != null) {
                Report next = report;
                if ("READY".equals(state)) {
                    row.confirmedKey = SavedResearch.confirmedKey(report);
                    // Reuse earlier public evidence for the same confirmed VAT and normalized legal name,
                    // including harmless variations such as BV vs B.V. Never cross an unverified identity.
                    var prior = ResearchRun.<ResearchRun>find("(fingerprint = ?1 or confirmedKey = ?2) and state = 'READY'"
                            + " and reportJson is not null order by startedAt desc, id desc", row.fingerprint, row.confirmedKey)
                            .page(0, 4).list();
                    for (var previous : prior) {
                        Report old = report(previous);
                        if (!row.fingerprint.equals(previous.fingerprint)) {
                            if (row.confirmedKey == null || !row.confirmedKey.equals(SavedResearch.confirmedKey(old))) continue;
                            String country = "UNSUPPORTED".equals(report.vat().status()) ? "GB" : null;
                            CompanyInput verified = CompanyInput.create(report.company(), country, report.vat().number(), null, false);
                            old = SavedResearch.forConfirmed(old, verified);
                            if (old == null) continue;
                        }
                        if (old == null) break;
                        if (next.identityConflict()) {
                            next = SavedResearch.retainHolder(next, old, previous.startedAt);
                            break;
                        }
                        if (old.identityConflict()) break;
                        next = SavedResearch.fillGaps(next, old, previous.startedAt);
                    }
                }
                row.reportJson = json.writeValueAsString(next);
            }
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
        var customers = new HashSet<String>();
        requests.customerIdentities().values().forEach(keys -> {
            customers.add(keys.direct());
            if (keys.confirmed() != null) customers.add(keys.confirmed());
        });
        var keep = requests.retainedIdentities();
        Map<String, Integer> copies = new HashMap<>();
        var em = ResearchRun.getEntityManager();
        var rows = em.createQuery("select r.id, r.fingerprint, r.state, r.startedAt, r.confirmedKey from ResearchRun r"
                + " order by r.startedAt desc, r.id desc", Object[].class).getResultList();
        var obsolete = new java.util.ArrayList<Long>();
        for (Object[] row : rows) {
            String key = (String) row[1];
            if ("READY".equals(row[2])) {
                boolean linked = customers.contains(key) && copies.merge(key, 1, Integer::sum) <= 4;
                String alias = (String) row[4];
                if (alias != null && customers.contains(alias) && copies.merge(alias, 1, Integer::sum) <= 4) linked = true;
                if (keep.remove(key) || linked) continue;
            }
            if (((Instant) row[3]).isBefore(cutoff)) obsolete.add((Long) row[0]);
        }
        for (int i = 0; i < obsolete.size(); i += 500) {
            ResearchRun.delete("id in ?1 and startedAt < ?2", obsolete.subList(i, Math.min(i + 500, obsolete.size())), cutoff);
        }
    }
}
