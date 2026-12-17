package be.enrosed.finance.reading;

import be.enrosed.media.MediaUploadPolicy;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.company.CompanyProfile;
import be.enrosed.shared.company.CompanyProfileService;
import be.enrosed.sourcing.tracking.bill.BillText;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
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
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Factuur lezen (2026-12-10, read in full since 2026-12-17): one PDF or photo that a person dropped on Kosten & bank
 * goes to Claude, and everything printed on it comes back for the invoice popup to prefill. Nothing is stored, linked
 * or booked here: no file kept, no row written. The server reads three things for the prompt (our own company details,
 * the names of his lists Aan wie and Leveranciers, the categories in use) and checks the answer itself
 * (InvoiceReadingChecks): a failed total, own-party or text check asks Claude once more, never twice. Matching the
 * reading to a party, a container or a bank line happens in the browser; saving is the popup's own button.
 *
 * At most `enrosed.finance.reading.per-hour` readings an hour and `per-day` a day, counted in memory and apart from the
 * bank AI's counters; a repair round counts with its reading.
 */
@ApplicationScoped
public class InvoiceReadingService {
    private static final Logger LOG = Logger.getLogger(InvoiceReadingService.class);
    static final int MAX_BYTES = 20 * 1024 * 1024;
    private static final Set<String> READABLE = Set.of("application/pdf", "image/jpeg", "image/png", "image/webp", "image/gif");
    private static final Set<String> KINDS = Set.of("COST", "CONTAINER", "CREDIT_NOTE", "RECEIPT", "SALES", "OTHER");
    private static final Set<String> PURPOSES = Set.of("COST", "GOODS", "FREIGHT", "INSPECTION", "INVESTMENT");
    private static final Set<String> CONFIDENCES = Set.of("HIGH", "MEDIUM", "LOW");
    private static final Set<String> REGIMES = Set.of("BE", "EU_GOODS", "EU_SERVICES", "NON_EU_SERVICES", "FOREIGN_VAT",
            "EXEMPT", "OUT_OF_SCOPE", "NO_INVOICE", "IMPORT_VAT_PAID");
    private static final Set<String> COST_KINDS = Set.of("GOODS", "SERVICES", "INVESTMENT");
    private static final Set<String> EXPENSE_TYPES = Set.of("STANDARD", "RESTAURANT", "RECEPTION", "GIFT", "CAR", "MIXED");
    private static final Set<String> PAYMENT_METHODS = Set.of("CARD", "TRANSFER", "DIRECT_DEBIT", "ONLINE", "CASH");
    /**
     * The time a reading may take: a long invoice gets its time once; the repair round comes only after a quick first
     * one, without a second try, so both together stay under the 120 s the native app waits.
     */
    private static final Duration FIRST_ROUND = Duration.ofSeconds(170);
    private static final Duration REPAIR_ROUND = Duration.ofSeconds(60);
    private static final long REPAIR_AFTER_AT_MOST_MS = 45_000;
    /** The field names `doubtful` may hold, in the spelling of the JSON. */
    private static final List<String> FIELDS = List.of("kind", "purpose", "name", "knownAs", "vatNumber", "companyNumber", "iban",
            "bic", "street", "postalCode", "city", "country", "email", "phone", "website", "invoiceNumber", "invoiceDate",
            "dueDate", "paymentTerm", "deliveryDate", "periodFrom", "periodTo", "customerNumber", "orderNumber", "references",
            "creditedInvoice", "currency", "totalExcl", "vatAmount", "totalIncl", "vatPct", "prepaid", "amountDue", "totalEur",
            "exchangeRate", "vatLines", "lines", "vatRegime", "vatRegimeReason", "costKind", "expenseType", "paymentReference",
            "paymentMethod", "paid", "paidOn", "description", "category", "notes");
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern COUNTRY = Pattern.compile("^[A-Z]{2}$");
    private static final Pattern BIC = Pattern.compile("^[A-Z]{6}[A-Z0-9]{2}([A-Z0-9]{3})?$");
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000000");
    private static final long HOUR_NANOS = Duration.ofHours(1).toNanos();
    private static final long DAY_NANOS = Duration.ofDays(1).toNanos();
    private static final int MAX_REFERENCES = 12;
    static final int MAX_LINES = 60;
    /** Names of his lists that go along, in all; the bank assist accepts the same. */
    static final int MAX_KNOWN = 400;
    private static final int MAX_DAYS_TERM = 400;
    /** BillText reads at most eight pages. */
    private static final int PDF_TEXT_PAGES = 8;

    static final String NOT_READABLE = "Alleen PDF, JPG, PNG of WEBP tot 20 MB kan gelezen worden.";
    static final String NOT_READ = "De factuur kon niet automatisch gelezen worden.";
    static final String TOO_MANY = "Even te veel facturen gelezen. Probeer het straks opnieuw.";

    @Inject InvoiceReadingClient claude;
    @Inject CompanyProfileService company;
    @Inject EntityManager em;
    @ConfigProperty(name = "enrosed.finance.reading.per-hour", defaultValue = "60") int perHour;
    @ConfigProperty(name = "enrosed.finance.reading.per-day", defaultValue = "300") int perDay;

    /** When each reading of the last day left (System.nanoTime); lost on a restart. */
    private final Deque<Long> sent = new ArrayDeque<>();

    /** His lists as the prompt names them, and the exact list spelling per name key for `knownAs`. */
    record Lists(List<InvoiceReadingPrompt.Known> costParties, List<InvoiceReadingPrompt.Known> suppliers,
                 List<String[]> categories, Map<String, String> names, Set<String> categoryCodes) {
        static Lists empty() {
            return of(List.of(), List.of(), List.of());
        }

        static Lists of(List<InvoiceReadingPrompt.Known> costParties, List<InvoiceReadingPrompt.Known> suppliers, List<String> ownCodes) {
            List<String[]> categories = new ArrayList<>(InvoiceReadingPrompt.CATEGORIES);
            Set<String> codes = new LinkedHashSet<>();
            for (String[] category : InvoiceReadingPrompt.CATEGORIES) codes.add(category[0]);
            for (String code : ownCodes) {
                String clean = InvoiceReadingPrompt.upper(InvoiceReadingPrompt.safe(code, 60));
                if (!clean.isEmpty() && codes.add(clean)) categories.add(new String[] {clean, "eigen categorie"});
            }
            Map<String, String> names = new LinkedHashMap<>();
            /* The key is the name as the prompt shows it; the value the list's own spelling, double spaces and all. */
            for (InvoiceReadingPrompt.Known known : suppliers) names.putIfAbsent(InvoiceReadingPrompt.safe(known.name(), 120).toLowerCase(Locale.ROOT), known.name());
            for (InvoiceReadingPrompt.Known known : costParties) names.putIfAbsent(InvoiceReadingPrompt.safe(known.name(), 120).toLowerCase(Locale.ROOT), known.name());
            return new Lists(List.copyOf(costParties), List.copyOf(suppliers), List.copyOf(categories), Map.copyOf(names), Set.copyOf(codes));
        }
    }

    public InvoiceReadingResource.Status status() {
        return new InvoiceReadingResource.Status(claude.available());
    }

    /** `file` is the uploaded temp file; `name` and `browserType` only help the sniffing, never decide it. The model is told the name. */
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
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Brussels"));
        CompanyProfile profile = profile();
        Lists lists = lists();
        String context = InvoiceReadingPrompt.context(new InvoiceReadingPrompt.Context(own(profile), today.toString(),
                name, lists.costParties(), lists.suppliers(), lists.categories()));
        InvoiceReadingChecks.Own own = ownForChecks(profile);
        String text = pdfText(type, bytes);

        Attempt first = attempt(bytes, type, context, null, lists, own, text, today, FIRST_ROUND, true);
        if (first == null) throw new BusinessRuleException(NOT_READ);
        Attempt kept = first;
        boolean repaired = false;
        if (first.outcome().repair() && first.reply().millis() <= REPAIR_AFTER_AT_MOST_MS) {
            Attempt second = attempt(bytes, type, context, InvoiceReadingPrompt.repair(first.outcome().problems()), lists, own, text, today,
                    REPAIR_ROUND, false);
            repaired = second != null;
            if (second != null && second.outcome().failures() + lost(first.result(), second.result()) < first.outcome().failures()) kept = second;
        }
        InvoiceReadingResource.Result result = withChecks(kept.result(), kept.outcome());
        LOG.infof("Invoice reading: %s by %s in %d ms, %d in, %d out, stop %s, %d lines, %d checks failed%s", result.kind(),
                kept.reply().model(), kept.reply().millis(), kept.reply().inputTokens(), kept.reply().outputTokens(),
                kept.reply().stop(), result.lines().size(), kept.outcome().failures(),
                repaired ? (kept == first ? ", repair round kept the first answer" : ", repaired") : "");
        return result;
    }

    /** One call and its checks; null when the call failed or its answer could not be checked. */
    private record Attempt(InvoiceReadingClient.Reply reply, InvoiceReadingResource.Result result, InvoiceReadingChecks.Outcome outcome) {}

    private Attempt attempt(byte[] bytes, String type, String context, String repair, Lists lists, InvoiceReadingChecks.Own own,
                            String text, LocalDate today, Duration most, boolean again) {
        InvoiceReadingClient.Reply reply;
        try {
            reply = claude.read(bytes, type, context, repair, most, again);
        } catch (InvoiceReadingClient.ReadingFailed failed) {
            return null;
        }
        try {
            InvoiceReadingResource.Result result = withoutOwnAccount(cleaned(reply.model(), reply.reading(), lists), own);
            return new Attempt(reply, result, InvoiceReadingChecks.check(result, own, text, today, rowsComplete(reply.reading().vatLines())));
        } catch (RuntimeException unreadable) {
            LOG.warnf("Invoice reading: the answer by %s could not be checked (%s)", reply.model(), unreadable.getClass().getSimpleName());
            return null;
        }
    }

    /** A direct debit prints the account it takes from: ours, never the one to pay to. */
    private static InvoiceReadingResource.Result withoutOwnAccount(InvoiceReadingResource.Result result, InvoiceReadingChecks.Own own) {
        InvoiceReadingResource.Supplier said = result.supplier();
        if (said == null || said.iban() == null || own == null || !own.ibans().contains(said.iban())) return result;
        return result.withSupplier(new InvoiceReadingResource.Supplier(said.name(), said.vatNumber(), null, said.country(), said.email(),
                said.knownAs(), said.companyNumber(), null, said.street(), said.postalCode(), said.city(), said.phone(), said.website()));
    }

    /** How many of the figures that matter the second answer no longer holds: leaving one blank is no repair. */
    private static int lost(InvoiceReadingResource.Result first, InvoiceReadingResource.Result second) {
        int lost = 0;
        if (first.totalIncl() != null && second.totalIncl() == null) lost++;
        if (first.totalExcl() != null && second.totalExcl() == null) lost++;
        if (first.vatAmount() != null && second.vatAmount() == null) lost++;
        if (first.invoiceNumber() != null && second.invoiceNumber() == null) lost++;
        if (first.vatLines().size() > second.vatLines().size()) lost++;
        return lost;
    }

    /** The model's doubtful fields plus those the checks dispute, in the order of the shape; the checks' sentences. */
    static InvoiceReadingResource.Result withChecks(InvoiceReadingResource.Result result, InvoiceReadingChecks.Outcome outcome) {
        Set<String> doubtful = new LinkedHashSet<>(result.doubtful());
        doubtful.addAll(outcome.doubtful());
        /* An account number that is no IBAN (a Chinese bank) is nothing to warn about. */
        if (result.supplier() != null && result.supplier().iban() != null && !result.supplier().iban().matches("[A-Z]{2}\\d{2}.*")) doubtful.remove("iban");
        List<String> ordered = FIELDS.stream().filter(doubtful::contains).toList();
        return result.withChecks(ordered, outcome.sentences());
    }

    /* ------------------------------------------------------------------ the post-check */

    static InvoiceReadingResource.Result cleaned(String model, InvoiceReadingPrompt.Reading raw, Lists lists) {
        InvoiceReadingPrompt.Supplier said = raw.supplier();
        InvoiceReadingResource.Supplier supplier = said == null
                ? new InvoiceReadingResource.Supplier(null, null, null, null, null, null, null, null, null, null, null, null, null)
                : new InvoiceReadingResource.Supplier(
                        text(said.name(), 200),
                        compact(said.vatNumber(), 30),
                        compact(said.iban(), 34),
                        code(said.country(), COUNTRY),
                        email(said.email()),
                        knownAs(said.knownAs(), lists),
                        text(said.companyNumber(), 40),
                        code(compact(said.bic(), 11), BIC),
                        text(said.street(), 200),
                        text(said.postalCode(), 20),
                        text(said.city(), 100),
                        text(said.phone(), 40),
                        text(said.website(), 200));
        String kind = oneOf(raw.kind(), KINDS, "OTHER");
        String invoiceDate = day(raw.invoiceDate());
        String dueDate = day(raw.dueDate());
        boolean computed = false;
        if (dueDate == null && invoiceDate != null) {
            Integer days = days(raw.paymentTermDays());
            if (days != null) {
                LocalDate due = LocalDate.parse(invoiceDate).plusDays(days);
                if (raw.endOfMonth()) due = due.withDayOfMonth(due.lengthOfMonth());
                dueDate = due.toString();
                computed = true;
            }
        }
        List<InvoiceReadingResource.VatLine> vatLines = vatLines(raw.vatLines());
        Totals totals = totals(amount(raw.totalExcl()), amount(raw.vatAmount()), amount(raw.totalIncl()),
                rowsComplete(raw.vatLines()) ? vatLines : List.of());
        List<InvoiceReadingResource.Line> lines = lines(raw.lines());
        return new InvoiceReadingResource.Result(
                model,
                kind,
                supplier,
                text(raw.invoiceNumber(), 120),
                invoiceDate,
                dueDate,
                code(raw.currency(), CURRENCY),
                totals.incl(),
                totals.excl(),
                totals.vat(),
                oneRate(raw.vatLines()),
                oneOf(raw.vatRegime(), REGIMES, null),
                text(raw.vatRegimeReason(), 120),
                text(raw.paymentReference(), 120),
                references(raw.references()),
                Optional.ofNullable(text(raw.description(), 160)).orElse(""),
                oneOf(raw.category(), lists.categoryCodes(), null),
                raw.paid(),
                oneOf(raw.confidence(), CONFIDENCES, "LOW"),
                text(raw.notes(), 300),
                oneOf(raw.purpose(), PURPOSES, null),
                oneOf(raw.costKind(), COST_KINDS, null),
                oneOf(raw.expenseType(), EXPENSE_TYPES, null),
                text(raw.paymentTerm(), 120),
                computed,
                day(raw.deliveryDate()),
                day(raw.periodFrom()),
                day(raw.periodTo()),
                text(raw.customerNumber(), 60),
                text(raw.orderNumber(), 60),
                text(raw.creditedInvoice(), 120),
                vatLines,
                lines,
                amount(raw.prepaid()),
                amount(raw.amountDue()),
                amount(raw.totalEur()),
                decimal(raw.exchangeRate(), 6, true),
                oneOf(raw.paymentMethod(), PAYMENT_METHODS, null),
                day(raw.paidOn()),
                doubtful(raw.doubtful()),
                List.of());
    }

    /** Upper-cased and trimmed; outside the list it is `otherwise`. */
    private static String oneOf(String said, Set<String> allowed, String otherwise) {
        if (said == null) return otherwise;
        String wanted = said.strip().toUpperCase(Locale.ROOT);
        return allowed.contains(wanted) ? wanted : otherwise;
    }

    /** Control characters out, whitespace folded, cut to `max` characters; blank is null. */
    private static String text(String value, int max) {
        if (value == null) return null;
        String clean = value.codePoints()
                .map(point -> Character.isISOControl(point) ? ' ' : point)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString().replaceAll("\\s+", " ").strip();
        if (clean.isEmpty() || clean.equalsIgnoreCase("null")) return null;
        if (clean.codePointCount(0, clean.length()) > max) clean = clean.substring(0, clean.offsetByCodePoints(0, max)).strip();
        return clean;
    }

    /** A VAT number, IBAN or BIC: no spaces, dots or dashes, upper case. */
    private static String compact(String said, int max) {
        String value = text(said, 120);
        if (value == null) return null;
        String clean = value.replaceAll("[\\s.\\-\u00A0\u202F]", "").toUpperCase(Locale.ROOT);
        if (clean.isEmpty() || clean.length() > max || !clean.matches("[A-Z0-9]+")) return null;
        return clean;
    }

    private static String code(String said, Pattern shape) {
        String value = text(said, 12);
        if (value == null) return null;
        String upper = value.toUpperCase(Locale.ROOT);
        return shape.matcher(upper).matches() ? upper : null;
    }

    private static String email(String said) {
        String value = text(said, 120);
        if (value == null || value.contains(" ") || value.indexOf('@') < 1 || value.indexOf('@') == value.length() - 1) return null;
        return value;
    }

    /** Only a name that stands in his lists, in the list's own spelling. */
    private static String knownAs(String said, Lists lists) {
        String value = text(said, 120);
        if (value == null) return null;
        return lists.names().get(InvoiceReadingPrompt.safe(value, 120).toLowerCase(Locale.ROOT));
    }

    /** An ISO day between 1990 and 2100, else null. */
    private static String day(String said) {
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

    /** Days of a payment term: a whole number from 0 to 400. */
    private static Integer days(String said) {
        BigDecimal value = number(said);
        if (value == null || value.signum() < 0 || value.compareTo(BigDecimal.valueOf(MAX_DAYS_TERM)) > 0) return null;
        try {
            return value.intValueExact();
        } catch (ArithmeticException notWhole) {
            return null;
        }
    }

    /** Two decimals; a figure beyond a billion is not a reading but a mistake. */
    private static BigDecimal amount(String said) {
        BigDecimal value = number(said);
        if (value == null || value.abs().compareTo(MAX_AMOUNT) >= 0) return null;
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    /** 0 to 100, two decimals at most, written without trailing zeros (21, 5.5). */
    private static BigDecimal percent(String said) {
        BigDecimal value = number(said);
        if (value == null || value.signum() < 0 || value.compareTo(BigDecimal.valueOf(100)) > 0) return null;
        return whole(value.setScale(2, RoundingMode.HALF_UP));
    }

    /** At most `scale` decimals, without trailing zeros; `positive` refuses zero and below. */
    private static BigDecimal decimal(String said, int scale, boolean positive) {
        BigDecimal value = number(said);
        if (value == null || value.abs().compareTo(MAX_AMOUNT) >= 0 || (positive && value.signum() <= 0)) return null;
        return whole(value.setScale(scale, RoundingMode.HALF_UP));
    }

    private static BigDecimal whole(BigDecimal value) {
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }

    /**
     * A figure as the model wrote it: "1874.30" as asked, but also "1.874,30", "1,874.30", "€ 244,00" or "-12.50";
     * anything else is null.
     */
    static BigDecimal number(String said) {
        String value = text(said, 40);
        if (value == null) return null;
        String clean = value.replaceAll("[\\s'\u00A0\u202F€$£¥%]|EUR|USD|CNY|GBP|RMB", "");
        boolean negative = clean.startsWith("-") || clean.startsWith("−") || (clean.startsWith("(") && clean.endsWith(")"))
                || clean.endsWith("-");
        clean = clean.replaceAll("[-−()+]", "");
        if (!clean.matches("[0-9.,]+") || !clean.matches(".*\\d.*")) return null;
        int dot = clean.lastIndexOf('.');
        int comma = clean.lastIndexOf(',');
        String normal;
        if (dot >= 0 && comma >= 0) {
            normal = dot > comma ? clean.replace(",", "") : clean.replace(".", "").replace(',', '.');
        } else if (comma >= 0) {
            boolean thousands = clean.indexOf(',') != comma || clean.length() - comma - 1 == 3;
            normal = thousands ? clean.replace(",", "") : clean.replace(',', '.');
        } else if (dot >= 0 && clean.indexOf('.') != dot) {
            normal = clean.replace(".", "");
        } else {
            normal = clean;
        }
        try {
            BigDecimal number = new BigDecimal(normal);
            return negative ? number.negate() : number;
        } catch (NumberFormatException wrong) {
            return null;
        }
    }

    /** Rows with a rate and a base; a VAT figure that is not printed follows from them (0 at rate 0). Others are left out. */
    private static List<InvoiceReadingResource.VatLine> vatLines(List<InvoiceReadingPrompt.VatLine> said) {
        if (said == null) return List.of();
        List<InvoiceReadingResource.VatLine> kept = new ArrayList<>();
        for (InvoiceReadingPrompt.VatLine row : said) {
            if (row == null) continue;
            BigDecimal rate = percent(row.rate());
            BigDecimal base = amount(row.base());
            BigDecimal vat = amount(row.vat());
            if (rate == null || base == null) continue;
            if (vat == null) vat = base.multiply(rate).divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
            kept.add(new InvoiceReadingResource.VatLine(rate, base, vat));
            if (kept.size() == 20) break;
        }
        return List.copyOf(kept);
    }

    /** Every row the model gave has its rate and its base, so the rows may be added up. */
    static boolean rowsComplete(List<InvoiceReadingPrompt.VatLine> said) {
        if (said == null) return true;
        for (InvoiceReadingPrompt.VatLine row : said) {
            if (row != null && (percent(row.rate()) == null || amount(row.base()) == null)) return false;
        }
        return said.size() <= 20;
    }

    /** The document's one rate, also when its row prints no figures ("€ 12,50 incl. 21 % btw"); null for a mix or none. */
    private static BigDecimal oneRate(List<InvoiceReadingPrompt.VatLine> said) {
        if (said == null) return null;
        BigDecimal one = null;
        for (InvoiceReadingPrompt.VatLine row : said) {
            BigDecimal rate = row == null ? null : percent(row.rate());
            if (rate == null) continue;
            if (one != null && one.compareTo(rate) != 0) return null;
            one = rate;
        }
        return one;
    }

    /** The grand totals; one that is not printed follows from the other two, or from the rows of the VAT summary. */
    record Totals(BigDecimal excl, BigDecimal vat, BigDecimal incl) {}

    /** A till rounds a cash total to 5 cents: the rows may miss the printed total by that much. */
    private static final BigDecimal CASH_ROUNDING = new BigDecimal("0.05");

    static Totals totals(BigDecimal excl, BigDecimal vat, BigDecimal incl, List<InvoiceReadingResource.VatLine> rows) {
        if (excl == null && vat == null && !rows.isEmpty()) {
            BigDecimal bases = rows.stream().map(InvoiceReadingResource.VatLine::base).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal vats = rows.stream().map(InvoiceReadingResource.VatLine::vat).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal sum = bases.add(vats);
            if (incl == null) return new Totals(bases, vats, sum);
            /* Rows that do not lead to the printed total say nothing about it: the check names it. */
            if (sum.subtract(incl).abs().compareTo(CASH_ROUNDING) <= 0) return new Totals(bases, incl.subtract(bases), incl);
            return new Totals(null, null, incl);
        }
        if (excl == null && vat != null && incl != null) return new Totals(incl.subtract(vat), vat, incl);
        if (vat == null && excl != null && incl != null && incl.compareTo(excl) >= 0) return new Totals(excl, incl.subtract(excl), incl);
        if (incl == null && excl != null && vat != null) return new Totals(excl, vat, excl.add(vat));
        return new Totals(excl, vat, incl);
    }

    /** At most 60 lines, each with a text; a figure that cannot be read is null. */
    private static List<InvoiceReadingResource.Line> lines(List<InvoiceReadingPrompt.Line> said) {
        if (said == null) return List.of();
        List<InvoiceReadingResource.Line> kept = new ArrayList<>();
        for (InvoiceReadingPrompt.Line line : said) {
            if (line == null) continue;
            String description = text(line.description(), 300);
            BigDecimal total = amount(line.total());
            if (description == null && total == null) continue;
            kept.add(new InvoiceReadingResource.Line(description == null ? "" : description, decimal(line.quantity(), 4, false),
                    text(line.unit(), 20), decimal(line.unitPrice(), 4, false), total, percent(line.vatRate())));
            if (kept.size() == MAX_LINES) break;
        }
        return List.copyOf(kept);
    }

    /** Known field names only ("supplier.iban" is "iban"), each once. */
    private static List<String> doubtful(List<String> said) {
        if (said == null) return List.of();
        Set<String> kept = new LinkedHashSet<>();
        for (String one : said) {
            if (one == null) continue;
            String wanted = one.strip();
            int dot = wanted.lastIndexOf('.');
            if (dot >= 0) wanted = wanted.substring(dot + 1);
            for (String field : FIELDS) if (field.equalsIgnoreCase(wanted)) kept.add(field);
        }
        return List.copyOf(kept);
    }

    /** At most 12, each at most 60 characters, each once (case-insensitive), in the order printed. */
    private static List<String> references(List<String> said) {
        if (said == null) return List.of();
        Set<String> seen = new LinkedHashSet<>();
        List<String> kept = new ArrayList<>();
        for (String one : said) {
            String clean = text(one, 60);
            if (clean == null || !seen.add(clean.toUpperCase(Locale.ROOT))) continue;
            kept.add(clean);
            if (kept.size() == MAX_REFERENCES) break;
        }
        return List.copyOf(kept);
    }

    /* ------------------------------------------------------------------ what the server tells the model */

    private CompanyProfile profile() {
        try {
            return QuarkusTransaction.requiringNew().call(company::get);
        } catch (RuntimeException unavailable) {
            LOG.debugf("Invoice reading: company profile not read (%s)", unavailable.getClass().getSimpleName());
            return null;
        }
    }

    /** Our name, legal name, VAT number, address and IBAN from the company settings, else just "Enrosed". */
    private static InvoiceReadingPrompt.Own own(CompanyProfile profile) {
        if (profile == null) return new InvoiceReadingPrompt.Own("Enrosed", null, null, null, null);
        String name = Optional.ofNullable(text(profile.name(), 80)).orElse("Enrosed");
        String address = String.join(", ", java.util.stream.Stream.of(text(profile.addressLine(), 120),
                        String.join(" ", java.util.stream.Stream.of(text(profile.postalCode(), 20), text(profile.city(), 80))
                                .filter(java.util.Objects::nonNull).toList()))
                .filter(part -> part != null && !part.isBlank()).toList());
        return new InvoiceReadingPrompt.Own(name, text(profile.legalName(), 80), compact(profile.vatNumber(), 30),
                compact(profile.iban(), 34), address.isBlank() ? null : address);
    }

    private InvoiceReadingChecks.Own ownForChecks(CompanyProfile profile) {
        List<String> names = new ArrayList<>(List.of("Enrosed"));
        Set<String> ibans = new LinkedHashSet<>();
        try {
            for (String key : QuarkusTransaction.requiringNew().call(() ->
                    em.createQuery("select a.key from BankAccountEntity a", String.class).setMaxResults(50).getResultList())) {
                String iban = compact(key, 34);
                if (iban != null && iban.matches("[A-Z]{2}\\d{2}[A-Z0-9]{11,30}")) ibans.add(iban);
            }
        } catch (RuntimeException unavailable) {
            LOG.debugf("Invoice reading: own accounts not read (%s)", unavailable.getClass().getSimpleName());
        }
        if (profile == null) return new InvoiceReadingChecks.Own(null, names, Set.copyOf(ibans));
        if (profile.name() != null) names.add(profile.name());
        if (profile.legalName() != null) names.add(profile.legalName());
        String iban = compact(profile.iban(), 34);
        if (iban != null) ibans.add(iban);
        return new InvoiceReadingChecks.Own(compact(profile.vatNumber(), 30), List.copyOf(names), Set.copyOf(ibans));
    }

    /**
     * His lists: the goods suppliers with their country first, then Aan wie (not merged away) with their usual
     * category, most recently touched first, 400 names in all; and every category code on a cost. Names, countries and
     * category codes only: no IBAN, VAT number, address or amount goes along.
     */
    private Lists lists() {
        try {
            return QuarkusTransaction.requiringNew().call(() -> {
                /* Native: the supplier entity is a nested class whose entity name is not the plain one. */
                @SuppressWarnings("unchecked")
                List<Object[]> supplierRows = em.createNativeQuery("select name, country from supplier where name is not null order by lower(name), id")
                        .setMaxResults(MAX_KNOWN).getResultList();
                List<InvoiceReadingPrompt.Known> suppliers = new ArrayList<>();
                for (Object[] row : supplierRows) known(suppliers, (String) row[0], (String) row[1]);
                List<Object[]> partyRows = em.createQuery("select p.name, p.category from CostPartyEntity p where p.mergedIntoId is null "
                                + "order by coalesce(p.updatedAt, p.createdAt) desc, p.id desc", Object[].class)
                        .setMaxResults(Math.max(0, MAX_KNOWN - suppliers.size())).getResultList();
                List<InvoiceReadingPrompt.Known> parties = new ArrayList<>();
                for (Object[] row : partyRows) known(parties, (String) row[0], (String) row[1]);
                parties.sort(java.util.Comparator.comparing(known -> known.name().toLowerCase(Locale.ROOT)));
                List<String> codes = em.createQuery("select distinct upper(c.category) from CompanyCostEntity c where c.category is not null "
                        + "order by upper(c.category)", String.class).setMaxResults(200).getResultList();
                return Lists.of(parties, suppliers, codes);
            });
        } catch (RuntimeException unavailable) {
            LOG.warnf("Invoice reading: the lists were not read (%s)", unavailable.getClass().getSimpleName());
            return Lists.empty();
        }
    }

    private static void known(List<InvoiceReadingPrompt.Known> into, String name, String detail) {
        if (name == null || name.isBlank() || name.strip().length() > 200 || InvoiceReadingPrompt.safe(name, 120).isEmpty()) return;
        into.add(new InvoiceReadingPrompt.Known(name.strip(), detail == null ? null : InvoiceReadingPrompt.safe(detail, 60)));
    }

    /* ------------------------------------------------------------------ small parts */

    /**
     * The PDF's text layer for the text check; "" for a photo, a scan, or a PDF that reaches BillText's page limit
     * (its totals may stand on a page that was not read).
     */
    private static String pdfText(String type, byte[] bytes) {
        if (!"application/pdf".equals(type)) return "";
        List<BillText.Line> lines = BillText.read(bytes);
        if (lines.stream().anyMatch(line -> line.page() >= PDF_TEXT_PAGES)) return "";
        return BillText.flat(lines);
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
