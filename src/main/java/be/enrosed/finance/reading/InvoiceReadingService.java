package be.enrosed.finance.reading;

import be.enrosed.media.MediaUploadPolicy;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.company.CompanyProfile;
import be.enrosed.shared.company.CompanyProfileService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Factuur lezen (2026-12-10): one PDF or photo that a person dropped on Kosten & bank goes to Claude, and the fields
 * printed on it come back for the cost or container popup to prefill. Nothing is stored, linked or booked here: no
 * database, no transaction of its own (apart from reading our company name for the prompt), no file kept. Matching the
 * reading to a party, a container or a bank line happens in the browser; saving is the popup's own button.
 *
 * At most `enrosed.finance.reading.per-hour` readings an hour and `per-day` a day, counted in memory and apart from the
 * bank AI's counters.
 */
@ApplicationScoped
public class InvoiceReadingService {
    private static final Logger LOG = Logger.getLogger(InvoiceReadingService.class);
    static final int MAX_BYTES = 20 * 1024 * 1024;
    private static final Set<String> READABLE = Set.of("application/pdf", "image/jpeg", "image/png", "image/webp", "image/gif");
    private static final Set<String> KINDS = Set.of("COST", "CONTAINER", "CREDIT_NOTE", "RECEIPT", "SALES", "OTHER");
    private static final Set<String> CONFIDENCES = Set.of("HIGH", "MEDIUM", "LOW");
    private static final Set<String> REGIMES = Set.of("BE", "EU_GOODS", "EU_SERVICES", "NON_EU_SERVICES", "FOREIGN_VAT",
            "EXEMPT", "OUT_OF_SCOPE", "NO_INVOICE", "IMPORT_VAT_PAID");
    private static final Set<String> CATEGORIES = Set.of("BEURS", "HUUR", "BOEKHOUDER", "TRANSPORT", "MARKETING", "SOFTWARE",
            "VERZEKERING", "REIS", "MATERIAAL", "LOON", "ANDERE");
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern COUNTRY = Pattern.compile("^[A-Z]{2}$");
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000000");
    private static final long HOUR_NANOS = Duration.ofHours(1).toNanos();
    private static final long DAY_NANOS = Duration.ofDays(1).toNanos();
    private static final int MAX_REFERENCES = 12;

    static final String NOT_READABLE = "Alleen PDF, JPG, PNG of WEBP tot 20 MB kan gelezen worden.";
    static final String NOT_READ = "De factuur kon niet automatisch gelezen worden.";
    static final String TOO_MANY = "Even te veel facturen gelezen. Probeer het straks opnieuw.";

    @Inject InvoiceReadingClient claude;
    @Inject CompanyProfileService company;
    @ConfigProperty(name = "enrosed.finance.reading.per-hour", defaultValue = "60") int perHour;
    @ConfigProperty(name = "enrosed.finance.reading.per-day", defaultValue = "300") int perDay;

    /** When each reading of the last day left (System.nanoTime); lost on a restart. */
    private final Deque<Long> sent = new ArrayDeque<>();

    public InvoiceReadingResource.Status status() {
        return new InvoiceReadingResource.Status(claude.available());
    }

    /** `file` is the uploaded temp file; `name` and `browserType` only help the sniffing, never decide it. */
    public InvoiceReadingResource.Result read(Path file, String name, String browserType) {
        if (!claude.available()) throw new BusinessRuleException(NOT_READ);
        byte[] bytes;
        String type;
        try {
            if (file == null || Files.size(file) > MAX_BYTES) throw notReadable();
            MediaUploadPolicy.ValidatedFile validated;
            try (InputStream input = Files.newInputStream(file)) {
                validated = MediaUploadPolicy.validate(name, browserType, input);
            }
            bytes = validated.bytes();
            type = validated.contentType();
        } catch (BusinessRuleException | IOException refused) {
            throw notReadable();
        }
        if (bytes.length == 0 || bytes.length > MAX_BYTES || !READABLE.contains(type)) throw notReadable();
        refuseAboveCaps();
        InvoiceReadingClient.Reply reply;
        try {
            reply = claude.read(bytes, type, InvoiceReadingPrompt.system(buyer()));
        } catch (InvoiceReadingClient.ReadingFailed failed) {
            throw new BusinessRuleException(NOT_READ);
        }
        InvoiceReadingResource.Result result;
        try {
            result = cleaned(reply.model(), reply.reading());
        } catch (RuntimeException unreadable) {
            LOG.warnf("Invoice reading: the answer by %s could not be checked (%s)", reply.model(), unreadable.getClass().getSimpleName());
            throw new BusinessRuleException(NOT_READ);
        }
        LOG.infof("Invoice reading: %s by %s in %d ms, %d in, %d out, stop %s", result.kind(), reply.model(), reply.millis(),
                reply.inputTokens(), reply.outputTokens(), reply.stop());
        return result;
    }

    /* ------------------------------------------------------------------ the post-check */

    static InvoiceReadingResource.Result cleaned(String model, InvoiceReadingPrompt.Reading raw) {
        InvoiceReadingPrompt.Supplier said = raw.supplier();
        InvoiceReadingResource.Supplier supplier = said == null
                ? new InvoiceReadingResource.Supplier(null, null, null, null, null)
                : new InvoiceReadingResource.Supplier(
                        text(said.name(), 200),
                        compact(said.vatNumber(), 30),
                        compact(said.iban(), 34),
                        code(said.country(), COUNTRY),
                        email(said.email()));
        return new InvoiceReadingResource.Result(
                model,
                oneOf(raw.kind(), KINDS, "OTHER"),
                supplier,
                text(raw.invoiceNumber(), 120),
                day(raw.invoiceDate()),
                day(raw.dueDate()),
                code(raw.currency(), CURRENCY),
                amount(raw.totalIncl()),
                amount(raw.totalExcl()),
                amount(raw.vatAmount()),
                percent(raw.vatPct()),
                oneOf(value(raw.vatRegime()), REGIMES, null),
                text(raw.vatRegimeReason(), 120),
                text(raw.paymentReference(), 120),
                references(raw.references()),
                Optional.ofNullable(text(Optional.ofNullable(raw.description()), 160)).orElse(""),
                oneOf(value(raw.category()), CATEGORIES, null),
                raw.paid(),
                oneOf(raw.confidence(), CONFIDENCES, "LOW"),
                text(raw.notes(), 300));
    }

    private static String value(Optional<String> said) {
        return said == null ? null : said.orElse(null);
    }

    /** Upper-cased and trimmed; outside the list it is `otherwise`. */
    private static String oneOf(String said, Set<String> allowed, String otherwise) {
        if (said == null) return otherwise;
        String wanted = said.strip().toUpperCase(Locale.ROOT);
        return allowed.contains(wanted) ? wanted : otherwise;
    }

    /** Control characters out, whitespace folded, cut to `max` characters; blank is null. */
    private static String text(Optional<String> said, int max) {
        String value = value(said);
        if (value == null) return null;
        String clean = value.codePoints()
                .map(point -> Character.isISOControl(point) ? ' ' : point)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString().replaceAll("\\s+", " ").strip();
        if (clean.isEmpty() || clean.equalsIgnoreCase("null")) return null;
        if (clean.codePointCount(0, clean.length()) > max) clean = clean.substring(0, clean.offsetByCodePoints(0, max)).strip();
        return clean;
    }

    /** A VAT number or IBAN: no spaces, dots or dashes, upper case. */
    private static String compact(Optional<String> said, int max) {
        String value = text(said, 120);
        if (value == null) return null;
        String clean = value.replaceAll("[\\s.\\-]", "").toUpperCase(Locale.ROOT);
        if (clean.isEmpty() || clean.length() > max || !clean.matches("[A-Z0-9]+")) return null;
        return clean;
    }

    private static String code(Optional<String> said, Pattern shape) {
        String value = text(said, 10);
        if (value == null) return null;
        String upper = value.toUpperCase(Locale.ROOT);
        return shape.matcher(upper).matches() ? upper : null;
    }

    private static String email(Optional<String> said) {
        String value = text(said, 120);
        if (value == null || value.contains(" ") || value.indexOf('@') < 1 || value.indexOf('@') == value.length() - 1) return null;
        return value;
    }

    /** An ISO day between 1990 and 2100, else null. */
    private static String day(Optional<String> said) {
        String value = text(said, 20);
        if (value == null) return null;
        try {
            LocalDate date = LocalDate.parse(value);
            if (date.getYear() < 1990 || date.getYear() > 2100) return null;
            return date.toString();
        } catch (DateTimeParseException wrong) {
            return null;
        }
    }

    /** Two decimals; a figure beyond a billion is not a reading but a mistake. */
    private static BigDecimal amount(Optional<BigDecimal> said) {
        BigDecimal value = said == null ? null : said.orElse(null);
        if (value == null || value.abs().compareTo(MAX_AMOUNT) >= 0) return null;
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    /** 0 to 100, two decimals at most, written without trailing zeros (21, 5.5). */
    private static BigDecimal percent(Optional<BigDecimal> said) {
        BigDecimal value = said == null ? null : said.orElse(null);
        if (value == null || value.signum() < 0 || value.compareTo(BigDecimal.valueOf(100)) > 0) return null;
        BigDecimal rounded = value.setScale(2, RoundingMode.HALF_UP);
        BigDecimal whole = rounded.stripTrailingZeros();
        return whole.scale() < 0 ? whole.setScale(0) : whole;
    }

    /** At most 12, each at most 60 characters, each once (case-insensitive), in the order printed. */
    private static List<String> references(List<String> said) {
        if (said == null) return List.of();
        Set<String> seen = new LinkedHashSet<>();
        List<String> kept = new ArrayList<>();
        for (String one : said) {
            String clean = text(Optional.ofNullable(one), 60);
            if (clean == null || !seen.add(clean.toUpperCase(Locale.ROOT))) continue;
            kept.add(clean);
            if (kept.size() == MAX_REFERENCES) break;
        }
        return List.copyOf(kept);
    }

    /* ------------------------------------------------------------------ small parts */

    /** The one line about us for the prompt: our name and VAT number from the company settings, else just "Enrosed". */
    private String buyer() {
        String name = "Enrosed";
        String legal = null;
        String vat = null;
        try {
            CompanyProfile profile = QuarkusTransaction.requiringNew().call(company::get);
            if (profile != null) {
                String own = text(Optional.ofNullable(profile.name()), 80);
                if (own != null) name = own;
                legal = text(Optional.ofNullable(profile.legalName()), 80);
                vat = compact(Optional.ofNullable(profile.vatNumber()), 30);
            }
        } catch (RuntimeException unavailable) {
            LOG.debugf("Invoice reading: company profile not read (%s)", unavailable.getClass().getSimpleName());
        }
        StringBuilder line = new StringBuilder("On purchase invoices Enrosed is the buyer: ").append(name);
        if (legal != null && !legal.equalsIgnoreCase(name)) line.append(" (").append(legal).append(')');
        if (vat != null) line.append(", VAT number ").append(vat);
        return line.append(", Belgium. Those are our own details, never the supplier's.").toString();
    }

    /** Refuses above the hour or day cap; otherwise counts this reading. */
    private void refuseAboveCaps() {
        long now = System.nanoTime();
        synchronized (sent) {
            while (!sent.isEmpty() && now - sent.peekFirst() >= DAY_NANOS) sent.pollFirst();
            long lastHour = sent.stream().filter(at -> now - at < HOUR_NANOS).count();
            if (lastHour >= perHour || sent.size() >= perDay) throw refusal(429, TOO_MANY);
            sent.addLast(now);
        }
    }

    private static WebApplicationException notReadable() {
        return refusal(400, NOT_READABLE);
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
