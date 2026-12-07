package be.enrosed.shared.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Railway bills the memory the container holds, and the backend used to keep what a busy day took
 * (5.2 GB a week after a deploy in December 2026, against about 1.2 GB just after one). Two jobs:
 * an hourly log line that splits the container's figure into heap, the rest of the JVM, memory outside
 * both (native allocations), child processes and file cache; and a night check that asks Railway to
 * restart this deployment when the container holds more than a threshold. The restart needs a Railway
 * token in {@code RAILWAY_RESTART_TOKEN}; without one the night check only logs.
 */
@ApplicationScoped
public class MemoryWatch {
    private static final Logger LOG = Logger.getLogger(MemoryWatch.class);
    private static final double GB = 1024d * 1024 * 1024;
    private static final URI RAILWAY_API = URI.create("https://backboard.railway.com/graphql/v2");
    private static final String RESTART = "mutation($id:String!){deploymentRestart(id:$id)}";

    private final ObjectMapper json;
    @ConfigProperty(name = "enrosed.memory.restart.above-gb", defaultValue = "2.5") double restartAboveGb;
    @ConfigProperty(name = "enrosed.memory.restart.min-uptime-hours", defaultValue = "6") long minUptimeHours;
    @ConfigProperty(name = "enrosed.memory.restart.token") Optional<String> token;
    @ConfigProperty(name = "RAILWAY_DEPLOYMENT_ID") Optional<String> deploymentId;

    public MemoryWatch(ObjectMapper json) { this.json = json; }

    @Scheduled(identity = "memory-report", every = "${enrosed.memory.report.every:1h}", delayed = "5m",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void report() {
        try { LOG.info(Snapshot.take().line()); }
        catch (RuntimeException failure) { LOG.warnf("Geheugenmeting mislukt (%s)", failure.getClass().getSimpleName()); }
    }

    @Scheduled(identity = "memory-restart", cron = "${enrosed.memory.restart.cron:0 0 4 * * ?}",
            timeZone = "Europe/Brussels", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void nightCheck() {
        Snapshot now = Snapshot.take();
        Long held = now.billed();
        if (held == null) { LOG.info("Nachtcontrole geheugen: niet meetbaar op dit systeem."); return; }
        String gb = gb(held);
        if (held / GB < restartAboveGb) {
            LOG.infof("Nachtcontrole geheugen: %s GB, onder %s GB; geen herstart.", gb, number(restartAboveGb));
            return;
        }
        long uptimeHours = ManagementFactory.getRuntimeMXBean().getUptime() / 3_600_000L;
        if (uptimeHours < minUptimeHours) {
            LOG.infof("Nachtcontrole geheugen: %s GB, maar pas %d uur actief; geen herstart.", gb, uptimeHours);
            return;
        }
        String secret = token.map(String::trim).orElse("");
        String deployment = deploymentId.map(String::trim).orElse("");
        if (secret.isEmpty() || deployment.isEmpty()) {
            LOG.warnf("Nachtcontrole geheugen: %s GB, boven %s GB, maar %s ontbreekt; geen herstart.", gb,
                    number(restartAboveGb), secret.isEmpty() ? "RAILWAY_RESTART_TOKEN" : "RAILWAY_DEPLOYMENT_ID");
            return;
        }
        LOG.warnf("Nachtcontrole geheugen: %s GB, boven %s GB na %d uur; Railway herstart deze deployment.",
                gb, number(restartAboveGb), uptimeHours);
        LOG.info(now.line());
        String outcome = restart(secret, deployment);
        if ("OK".equals(outcome)) LOG.info("Herstart aangevraagd bij Railway.");
        else LOG.warnf("Herstart bij Railway mislukt (%s); de backend draait door.", outcome);
    }

    /** A project token goes in its own header, an account or workspace token as a bearer token; try both. */
    private String restart(String secret, String deployment) {
        String first = call("Project-Access-Token", secret, deployment);
        if ("OK".equals(first) || !first.startsWith("REFUSED")) return first;
        String second = call("Authorization", "Bearer " + secret, deployment);
        return "OK".equals(second) ? second : first + "/" + second;
    }

    private String call(String header, String value, String deployment) {
        try {
            String body = json.writeValueAsString(Map.of("query", RESTART, "variables", Map.of("id", deployment)));
            HttpRequest request = HttpRequest.newBuilder(RAILWAY_API)
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .header(header, value)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
                    .send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 401 || response.statusCode() == 403) return "REFUSED_HTTP_" + response.statusCode();
            if (response.statusCode() / 100 != 2) return "HTTP_" + response.statusCode();
            JsonNode answer = json.readTree(response.body());
            if (answer.path("data").path("deploymentRestart").asBoolean(false)) return "OK";
            // Railway answers a refused call with HTTP 200 and a GraphQL error ("Not Authorized", "Deployment not found").
            JsonNode errors = answer.path("errors");
            if (!errors.isArray() || errors.isEmpty()) return "NO_RESULT";
            String message = errors.get(0).path("message").asText("").replaceAll("[^\\p{L}\\p{N} .,:'-]", "");
            return "REFUSED: " + (message.length() > 80 ? message.substring(0, 80) : message);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "INTERRUPTED";
        } catch (IOException | RuntimeException failure) {
            return failure.getClass().getSimpleName();
        }
    }

    static String gb(long bytes) { return number(bytes / GB); }
    static String number(double value) { return String.format(Locale.ROOT, "%.2f", value); }

    /** One reading. Container and process figures come from cgroup and /proc and are null where those do not exist. */
    record Snapshot(Long container, Long containerAnon, Long containerFile, Long processRss,
                    long heapUsed, long heapCommitted, long heapMax, long nonHeapCommitted, long direct,
                    int threads, int children, long childrenRss, String childNames) {

        static Snapshot take() {
            MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
            var heap = memory.getHeapMemoryUsage();
            long direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class).stream()
                    .filter(pool -> "direct".equals(pool.getName()))
                    .mapToLong(BufferPoolMXBean::getMemoryUsed).sum();
            Long current = readLong(Path.of("/sys/fs/cgroup/memory.current"));
            Map<String, Long> stat = readStat(Path.of("/sys/fs/cgroup/memory.stat"));
            Long anon = stat.get("anon");
            Long file = stat.get("file");
            if (current == null) { // cgroup v1
                current = readLong(Path.of("/sys/fs/cgroup/memory/memory.usage_in_bytes"));
                Map<String, Long> v1 = readStat(Path.of("/sys/fs/cgroup/memory/memory.stat"));
                anon = v1.getOrDefault("total_rss", v1.get("rss"));
                file = v1.getOrDefault("total_cache", v1.get("cache"));
            }
            Map<String, Integer> names = new TreeMap<>();
            long childrenRss = 0;
            int children = 0;
            for (ProcessHandle child : ProcessHandle.current().descendants().toList()) {
                children++;
                String name = child.info().command().map(path -> Path.of(path).getFileName().toString()).orElse("?");
                names.merge(name, 1, Integer::sum);
                Long rss = rss(Path.of("/proc", Long.toString(child.pid()), "status"));
                if (rss != null) childrenRss += rss;
            }
            StringBuilder childNames = new StringBuilder();
            names.forEach((name, count) -> childNames.append(childNames.isEmpty() ? "" : ", ")
                    .append(name).append(count > 1 ? " ×" + count : ""));
            return new Snapshot(current, anon, file, rss(Path.of("/proc/self/status")),
                    heap.getUsed(), heap.getCommitted(), heap.getMax(),
                    memory.getNonHeapMemoryUsage().getCommitted(), direct,
                    ManagementFactory.getThreadMXBean().getThreadCount(), children, childrenRss, childNames.toString());
        }

        /** What Railway sees: the container's figure, else this process and its children. */
        Long billed() {
            if (container != null) return container;
            return processRss == null ? null : processRss + childrenRss;
        }

        String line() {
            StringBuilder line = new StringBuilder("Geheugen: container ");
            line.append(container == null ? "onbekend" : gb(container) + " GB");
            if (containerAnon != null && containerFile != null)
                line.append(" (programma's ").append(gb(containerAnon)).append(", bestandscache ").append(gb(containerFile)).append(')');
            line.append(" · Java-proces ").append(processRss == null ? "onbekend" : gb(processRss) + " GB");
            line.append(" · heap ").append(gb(heapUsed)).append(" in gebruik van ").append(gb(heapCommitted))
                    .append(" GB (max ").append(gb(heapMax)).append(')');
            line.append(" · JVM buiten heap ").append(gb(nonHeapCommitted + direct)).append(" GB");
            if (processRss != null)
                line.append(" · native rest ").append(gb(Math.max(0, processRss - heapCommitted - nonHeapCommitted - direct))).append(" GB");
            line.append(" · ").append(threads).append(" threads");
            line.append(" · kindprocessen ").append(children);
            if (children > 0) line.append(" (").append(gb(childrenRss)).append(" GB: ").append(childNames).append(')');
            return line.toString();
        }

        static Long readLong(Path path) {
            try { return Long.parseLong(Files.readString(path).trim()); }
            catch (IOException | RuntimeException absent) { return null; }
        }

        static Map<String, Long> readStat(Path path) {
            Map<String, Long> values = new TreeMap<>();
            try {
                for (String row : Files.readAllLines(path)) {
                    String[] parts = row.trim().split("\\s+");
                    if (parts.length == 2) {
                        try { values.put(parts[0], Long.parseLong(parts[1])); } catch (NumberFormatException ignored) { }
                    }
                }
            } catch (IOException | RuntimeException absent) { }
            return values;
        }

        /** VmRSS from a /proc status file, in bytes. */
        static Long rss(Path status) {
            try {
                List<String> rows = Files.readAllLines(status);
                for (String row : rows) {
                    if (!row.startsWith("VmRSS:")) continue;
                    String[] parts = row.substring(6).trim().split("\\s+");
                    return Long.parseLong(parts[0]) * 1024L;
                }
            } catch (IOException | RuntimeException absent) { }
            return null;
        }
    }
}
