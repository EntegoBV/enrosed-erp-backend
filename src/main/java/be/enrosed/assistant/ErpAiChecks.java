package be.enrosed.assistant;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The post-checks of the three ERP AI answers. Pure: no database, no network, nothing injected. What Claude says is
 * never taken as it is: names only as they were sent, enums only from their lists, dates ISO, numbers in range, texts
 * clamped, and in an explanation every figure has to be one of the facts.
 */
final class ErpAiChecks {

    private ErpAiChecks() {}

    static final int MAX_QUERY_TITLE = 80;
    static final int MAX_BULLET = 160;
    static final int MAX_SUGGESTION = 200;
    static final int MAX_BULLETS = 5;
    static final int MAX_LINE_TEXT = 160;
    static final int MAX_LINE_NOTE = 120;
    static final int MAX_NOTES = 300;
    static final int MAX_LINES = 80;
    static final int MAX_QUANTITY = 100_000;
    static final int DEFAULT_LIMIT = 10;
    static final int MAX_LIMIT = 50;
    private static final int MAX_FILTER_CUSTOMERS = 10;
    private static final int MAX_FILTER_PRODUCTS = 20;
    private static final int MAX_FILTER_FAMILIES = 10;
    private static final int MAX_FILTER_COUNTRIES = 10;
    private static final int MAX_FILTER_CATEGORIES = 10;

    static final String NOT_UNDERSTOOD = "Dat kan ik niet uit je cijfers halen";
    static final String NOT_COMPUTABLE = "Dat kan ik nog niet uitrekenen";

    private static final Pattern DAY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern CATEGORY_CODE = Pattern.compile("^[A-Z0-9_]{1,40}$");
    private static final Pattern LANGUAGE = Pattern.compile("^([a-z]{2})(?:[-_][a-z]{2})?$");
    private static final Set<String> COUNTRIES = Set.of(Locale.getISOCountries());
    private static final Set<String> LANGUAGES = Set.of(Locale.getISOLanguages());

    /* ------------------------------------------------------------------ names as sent */

    /** Names as they go into the prompt, and the way back from what the model says to the value as the screen sent it. */
    record Names(List<String> prompt, Map<String, String> byKey) {
        static final Names NONE = new Names(List.of(), Map.of());

        /** The value as sent when the model's word is one of the list (case-insensitive, exact); else null. */
        String given(String said) {
            if (said == null) return null;
            return byKey.get(key(said));
        }
    }

    /** Plain names: a blank one or one over 120 characters is left out, a name repeated (any case) counts once. */
    static Names names(List<String> said) {
        if (said == null) return Names.NONE;
        List<String> prompt = new ArrayList<>();
        Map<String, String> byKey = new HashMap<>();
        for (String one : said) {
            String name = usable(one);
            if (name == null) continue;
            String clean = ErpAiPrompts.line(name, ErpAiPrompts.MAX_NAME);
            if (clean.isEmpty() || byKey.putIfAbsent(key(clean), name) != null) continue;
            prompt.add(clean);
        }
        return new Names(List.copyOf(prompt), Map.copyOf(byKey));
    }

    /**
     * Products as "SKU · name": the prompt gets the entry, the way back is the SKU (the part before the first " · ",
     * or the whole entry without one), found by the SKU or by the whole entry.
     */
    static Names products(List<String> said) {
        if (said == null) return Names.NONE;
        List<String> prompt = new ArrayList<>();
        Map<String, String> byKey = new HashMap<>();
        for (String one : said) {
            String entry = usable(one);
            if (entry == null) continue;
            int split = entry.indexOf(" · ");
            String sku = (split < 0 ? entry : entry.substring(0, split)).strip();
            if (sku.isEmpty()) continue;
            String clean = ErpAiPrompts.line(entry, ErpAiPrompts.MAX_NAME);
            if (clean.isEmpty() || byKey.putIfAbsent(key(sku), sku) != null) continue;
            byKey.putIfAbsent(key(clean), sku);
            prompt.add(clean);
        }
        return new Names(List.copyOf(prompt), Map.copyOf(byKey));
    }

    /** Cost category codes: upper case, letters, digits and _, at most 40; anything else is left out. */
    static Names categories(List<String> said) {
        if (said == null) return Names.NONE;
        List<String> prompt = new ArrayList<>();
        Map<String, String> byKey = new HashMap<>();
        for (String one : said) {
            if (one == null) continue;
            String code = one.strip().toUpperCase(Locale.ROOT);
            if (!CATEGORY_CODE.matcher(code).matches() || byKey.putIfAbsent(key(code), code) != null) continue;
            prompt.add(code);
        }
        return new Names(List.copyOf(prompt), Map.copyOf(byKey));
    }

    private static String usable(String name) {
        if (name == null) return null;
        String stripped = name.strip();
        return stripped.isEmpty() || stripped.length() > ErpAiPrompts.MAX_NAME ? null : stripped;
    }

    private static String key(String name) {
        return ErpAiPrompts.line(name, ErpAiPrompts.MAX_NAME).toLowerCase(Locale.ROOT);
    }

    /* ------------------------------------------------------------------ question */

    /**
     * The post-check of a query: a metric outside its list makes it not understood; groupBy, compare and sort outside
     * theirs fall back to NONE, NONE and DESC; dates ISO or null (swapped when the wrong way round); names only as
     * sent (products as SKU); channels from their list; countries as ISO codes; the limit 1 to 50 (10 when missing).
     */
    static ErpAiResource.QuestionAnswer cleanedQuery(String model, ErpAiPrompts.Query raw, Names customers, Names products,
                                                     Names families, Names categories, String question) {
        String title = text(raw.title(), MAX_QUERY_TITLE);
        if (!raw.understood()) return notUnderstood(model, title == null ? NOT_UNDERSTOOD : title);
        String metric = oneOf(value(raw.metric()), ErpAiPrompts.METRICS, null);
        if (metric == null) return notUnderstood(model, NOT_COMPUTABLE);
        if (title == null) title = Optional.ofNullable(text(question, MAX_QUERY_TITLE)).orElse("Je vraag");
        String from = day(value(raw.from()));
        String to = day(value(raw.to()));
        if (from != null && to != null && from.compareTo(to) > 0) {
            String earlier = to;
            to = from;
            from = earlier;
        }
        Integer said = value(raw.limit());
        int limit = said == null || said < 1 ? DEFAULT_LIMIT : Math.min(said, MAX_LIMIT);
        return new ErpAiResource.QuestionAnswer(model, true, title, metric,
                oneOf(value(raw.groupBy()), ErpAiPrompts.GROUPS, "NONE"),
                from, to,
                given(raw.customers(), customers, MAX_FILTER_CUSTOMERS),
                given(raw.products(), products, MAX_FILTER_PRODUCTS),
                given(raw.families(), families, MAX_FILTER_FAMILIES),
                channels(raw.channels()),
                countries(raw.countries()),
                given(raw.costCategories(), categories, MAX_FILTER_CATEGORIES),
                oneOf(value(raw.compare()), ErpAiPrompts.COMPARES, "NONE"),
                oneOf(value(raw.sort()), ErpAiPrompts.SORTS, "DESC"),
                limit);
    }

    static ErpAiResource.QuestionAnswer notUnderstood(String model, String title) {
        return new ErpAiResource.QuestionAnswer(model, false, title, null, null, null, null,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null, null, null);
    }

    private static List<String> given(List<String> said, Names names, int max) {
        if (said == null) return List.of();
        Set<String> kept = new LinkedHashSet<>();
        for (String one : said) {
            String name = names.given(text(one, ErpAiPrompts.MAX_NAME));
            if (name == null) continue;
            kept.add(name);
            if (kept.size() == max) break;
        }
        return List.copyOf(kept);
    }

    private static List<String> channels(List<String> said) {
        if (said == null) return List.of();
        Set<String> kept = new LinkedHashSet<>();
        for (String one : said) {
            String code = oneOf(one, ErpAiPrompts.CHANNELS, null);
            if (code != null) kept.add(code);
        }
        return List.copyOf(kept);
    }

    private static List<String> countries(List<String> said) {
        if (said == null) return List.of();
        Set<String> kept = new LinkedHashSet<>();
        for (String one : said) {
            String code = country(one);
            if (code == null) continue;
            kept.add(code);
            if (kept.size() == MAX_FILTER_COUNTRIES) break;
        }
        return List.copyOf(kept);
    }

    /** An ISO 3166 code; UK is GB and EL is GR (the EU's VAT prefixes); anything else is null. */
    static String country(String said) {
        String code = code(said);
        if (code == null) return null;
        if (code.equals("UK")) code = "GB";
        if (code.equals("EL")) code = "GR";
        return code.length() == 2 && COUNTRIES.contains(code) ? code : null;
    }

    /* ------------------------------------------------------------------ explain */

    /** The bullets that pass, how many were dropped for a figure that is not in the facts, and the suggestion. */
    record CheckedExplanation(ErpAiResource.ExplainAnswer answer, int dropped) {}

    /**
     * The post-check of an explanation: a tone outside its list is INFO; texts clamped; a bullet or suggestion with a
     * figure that is not in the facts is left out; at most 5 bullets. The answer is null when no bullet is left.
     */
    static CheckedExplanation cleanedExplanation(String model, ErpAiPrompts.Explanation raw, Figures figures) {
        List<ErpAiResource.Bullet> kept = new ArrayList<>();
        int dropped = 0;
        List<ErpAiPrompts.Bullet> said = raw == null || raw.bullets() == null ? List.of() : raw.bullets();
        for (ErpAiPrompts.Bullet one : said) {
            if (one == null) continue;
            String text = text(one.text(), MAX_BULLET);
            if (text == null) continue;
            if (!figures.allows(text)) {
                dropped++;
                continue;
            }
            kept.add(new ErpAiResource.Bullet(oneOf(one.tone(), ErpAiPrompts.TONES, "INFO"), text));
            if (kept.size() == MAX_BULLETS) break;
        }
        String suggestion = raw == null ? null : text(value(raw.suggestion()), MAX_SUGGESTION);
        if (suggestion != null && !figures.allows(suggestion)) {
            suggestion = null;
            dropped++;
        }
        if (kept.isEmpty()) return new CheckedExplanation(null, dropped);
        return new CheckedExplanation(new ErpAiResource.ExplainAnswer(model, List.copyOf(kept), suggestion), dropped);
    }

    /**
     * The figures an explanation may use: every number in the facts (also inside their strings), and their text for
     * codes and dates written as they are (PO-2026-005, 2026-11-03). A sentence passes when each number in it is one of
     * them, rounded as written (€ 1.234 for 1234.4, 12.000 for 12,345, 34 % for 0.341), a year, a small count up to
     * 12, or a number of days, weeks or months up to 31.
     */
    static final class Figures {
        private static final Pattern THOUSANDS_NL = Pattern.compile("^\\d{1,3}(\\.\\d{3})+(,\\d+)?$");
        private static final Pattern DECIMAL_NL = Pattern.compile("^\\d+(,\\d+)?$");
        private static final Pattern THOUSANDS_EN = Pattern.compile("^\\d{1,3}(,\\d{3})+(\\.\\d+)?$");
        private static final Pattern DECIMAL_EN = Pattern.compile("^\\d+\\.\\d+$");
        private static final Pattern DIGIT = Pattern.compile("\\d");
        private static final Pattern LETTER = Pattern.compile("\\p{L}");
        private static final Pattern GLUED_THOUSANDS = Pattern.compile("^\\d[\\d.,]*[kK]$");
        private static final Set<String> TIME_WORDS = Set.of("dag", "dagen", "week", "weken", "maand", "maanden", "jaar",
                "jaren", "uur", "uren", "werkdagen");
        private static final String EDGE = "()[]{}\"'“”‘’«»,.;:!?…";
        private static final String SIGNS = "€$£+±~≈<>=−–-";
        private static final String TRAILERS = "%‰€";

        private final List<Double> numbers = new ArrayList<>();
        /* Numbers of the facts themselves (not read from a text) of at most 2: a share that may be written as a percentage. */
        private final List<Double> shares = new ArrayList<>();
        private final StringBuilder haystack = new StringBuilder();

        /** The facts' numbers and text, plus whatever else the screen sent along (its title and period). */
        static Figures of(JsonNode facts, String... more) {
            Figures figures = new Figures();
            figures.walk(facts);
            for (String one : more) if (one != null) figures.text(one);
            return figures;
        }

        private void walk(JsonNode node) {
            if (node == null) return;
            if (node.isNumber()) {
                double value = Math.abs(node.doubleValue());
                if (Double.isFinite(value)) numbers.add(value);
                if (Double.isFinite(value) && value <= 2) shares.add(value);
            } else if (node.isTextual()) {
                text(node.textValue());
            } else if (node.isArray()) {
                for (JsonNode child : node) walk(child);
            } else if (node.isObject()) {
                for (Map.Entry<String, JsonNode> field : node.properties()) {
                    haystack.append(field.getKey().toLowerCase(Locale.ROOT)).append('\n');
                    walk(field.getValue());
                }
            }
        }

        private void text(String value) {
            String normal = spaces(value);
            haystack.append(normal.toLowerCase(Locale.ROOT)).append('\n');
            for (String word : normal.split(" ")) {
                String core = core(trim(word));
                if (core.isEmpty() || !DIGIT.matcher(core).find() || LETTER.matcher(core).find() || core.contains("/")) continue;
                for (String part : core.split("[–-]")) {
                    Parsed parsed = parse(part);
                    if (parsed != null) numbers.add(parsed.value());
                }
            }
        }

        /** Whether every number in the sentence is one of the facts (see the class comment). */
        boolean allows(String sentence) {
            String[] words = spaces(sentence).split(" ");
            for (int index = 0; index < words.length; index++) {
                String token = trim(words[index]);
                if (token.isEmpty() || !DIGIT.matcher(token).find()) continue;
                String next = index + 1 < words.length ? trim(words[index + 1]).toLowerCase(Locale.ROOT) : "";
                if (!number(token, next)) return false;
            }
            return true;
        }

        private boolean number(String token, String next) {
            String core = core(token);
            boolean code = LETTER.matcher(core).find() || core.contains("/") || core.matches(".*\\d[–-]\\d.*");
            /* A code or a date as the facts write it (PO-2026-005, R3-104, 2026-11-03, 12/11). */
            if (code && haystack.indexOf(token.toLowerCase(Locale.ROOT)) >= 0) return true;
            if (code && haystack.indexOf(core.toLowerCase(Locale.ROOT)) >= 0) return true;
            /* 48k is 48 thousand, checked as such. */
            double glued = 1d;
            if (GLUED_THOUSANDS.matcher(core).matches()) {
                glued = 1_000d;
                core = core.substring(0, core.length() - 1);
            }
            /* Q3, 3e, 2x: an ordinal or a period word, not a figure; a date written with a slash. */
            if (LETTER.matcher(core).find() || core.contains("/")) return true;
            double multiplier = glued * switch (next) {
                case "miljoen", "mln", "mio" -> 1_000_000d;
                case "miljard" -> 1_000_000_000d;
                case "duizend", "k" -> 1_000d;
                default -> 1d;
            };
            boolean time = TIME_WORDS.contains(next);
            for (String part : core.split("[–-]")) {
                if (part.isEmpty()) continue;
                Parsed parsed = parse(part);
                if (parsed == null) return false;
                if (!known(parsed, part, multiplier, time)) return false;
            }
            return true;
        }

        private boolean known(Parsed parsed, String written, double multiplier, boolean time) {
            double value = parsed.value() * multiplier;
            boolean whole = parsed.whole() && multiplier == 1d;
            if (whole && value <= 12) return true;
            if (whole && time && value <= 31) return true;
            if (whole && written.length() == 4 && value >= 1990 && value <= 2100) return true;
            double tolerance = parsed.step() * multiplier / 2;
            for (double fact : numbers) {
                if (Math.abs(value - fact) <= tolerance + 0.005 * fact + 1e-9) return true;
            }
            /* A share the facts hold as a fraction (0.341), written as a percentage (34 %). */
            for (double share : shares) {
                double percent = share * 100;
                if (Math.abs(value - percent) <= tolerance + 0.005 * percent + 1e-9) return true;
            }
            return false;
        }

        /** A number as written: its value, the step of its last written digit (rounded) and whether it is whole. */
        record Parsed(double value, double step, boolean whole) {}

        static Parsed parse(String written) {
            String integer;
            String decimals;
            if (THOUSANDS_NL.matcher(written).matches() || DECIMAL_NL.matcher(written).matches()) {
                int comma = written.indexOf(',');
                integer = (comma < 0 ? written : written.substring(0, comma)).replace(".", "");
                decimals = comma < 0 ? "" : written.substring(comma + 1);
            } else if (THOUSANDS_EN.matcher(written).matches() || DECIMAL_EN.matcher(written).matches()) {
                int dot = written.indexOf('.');
                integer = (dot < 0 ? written : written.substring(0, dot)).replace(",", "");
                decimals = dot < 0 ? "" : written.substring(dot + 1);
            } else {
                return null;
            }
            try {
                double value = new BigDecimal(decimals.isEmpty() ? integer : integer + "." + decimals).doubleValue();
                if (!decimals.isEmpty()) return new Parsed(value, Math.pow(10, -decimals.length()), false);
                /* 12.000 for 12,345: the trailing zeros say how it was rounded, but never by more than 5 %. */
                int zeros = 0;
                for (int at = integer.length() - 1; at > 0 && integer.charAt(at) == '0'; at--) zeros++;
                double step = Math.pow(10, zeros);
                while (step > 1 && step / 2 > 0.05 * value) step /= 10;
                return new Parsed(value, step, true);
            } catch (NumberFormatException wrong) {
                return null;
            }
        }

        private static String spaces(String value) {
            return value == null ? "" : value.replaceAll("[\\p{Z}\\s]+", " ").strip();
        }

        private static String trim(String word) {
            int start = 0;
            int end = word.length();
            while (start < end && EDGE.indexOf(word.charAt(start)) >= 0) start++;
            while (end > start && EDGE.indexOf(word.charAt(end - 1)) >= 0) end--;
            return word.substring(start, end);
        }

        /** Without a leading currency or sign and a trailing % or €. */
        private static String core(String token) {
            int start = 0;
            int end = token.length();
            while (start < end && SIGNS.indexOf(token.charAt(start)) >= 0) start++;
            while (end > start && TRAILERS.indexOf(token.charAt(end - 1)) >= 0) end--;
            return token.substring(start, end);
        }
    }

    /* ------------------------------------------------------------------ order lines */

    /** One catalogue product the answer may name: its id, SKU and Dutch name. */
    record Known(long id, String sku, String name) {}

    /**
     * The post-check of order lines: a product only from the catalogue sent (else no product, no SKU and confidence
     * LOW, also when the model named none), the SKU always the catalogue's own; a quantity a whole number 1 to 100,000
     * (else null and LOW); unit and confidence from their lists (an unknown unit is UNKNOWN and LOW); texts clamped; a
     * line without words and without product left out; at most 80 lines. The customer name is never Enrosed; the language an ISO 639-1 code.
     */
    static ErpAiResource.OrderLines cleanedOrder(String model, ErpAiPrompts.OrderReading raw, Map<Long, Known> catalogue) {
        List<ErpAiResource.OrderLine> kept = new ArrayList<>();
        List<ErpAiPrompts.OrderLine> said = raw == null || raw.lines() == null ? List.of() : raw.lines();
        for (ErpAiPrompts.OrderLine one : said) {
            if (one == null) continue;
            Long id = value(one.productId());
            Known product = id == null ? null : catalogue.get(id);
            String text = text(one.text(), MAX_LINE_TEXT);
            if (text == null && product != null) text = text(product.name(), MAX_LINE_TEXT);
            if (text == null) continue;
            BigDecimal saidQuantity = value(one.quantity());
            Integer quantity = quantity(saidQuantity);
            String unitSaid = code(one.unit());
            String unit = oneOf(unitSaid, ErpAiPrompts.UNITS, "UNKNOWN");
            /* No product, a quantity or unit outside the rules: the reader has to look, so LOW. */
            boolean doubt = product == null || saidQuantity != null && quantity == null
                    || unitSaid != null && !ErpAiPrompts.UNITS.contains(unitSaid);
            String confidence = doubt ? "LOW" : oneOf(one.confidence(), ErpAiPrompts.CONFIDENCES, "LOW");
            kept.add(new ErpAiResource.OrderLine(text,
                    product == null ? null : product.id(),
                    product == null ? null : product.sku(),
                    quantity,
                    unit,
                    confidence,
                    text(value(one.note()), MAX_LINE_NOTE)));
            if (kept.size() == MAX_LINES) break;
        }
        String customer = raw == null ? null : text(value(raw.customerName()), ErpAiPrompts.MAX_NAME);
        if (customer != null && customer.toLowerCase(Locale.ROOT).contains("enrosed")) customer = null;
        return new ErpAiResource.OrderLines(model, customer,
                raw == null ? null : language(value(raw.language())),
                List.copyOf(kept),
                raw == null ? null : text(value(raw.notes()), MAX_NOTES));
    }

    /** A whole number from 1 to 100,000; a fraction, zero, a negative or more is null. */
    static Integer quantity(BigDecimal said) {
        if (said == null || said.signum() <= 0) return null;
        BigDecimal whole = said.stripTrailingZeros();
        if (whole.scale() > 0 || whole.compareTo(BigDecimal.valueOf(MAX_QUANTITY)) > 0) return null;
        return whole.intValueExact();
    }

    /** nl, fr, en ...; nl-BE reads as nl; anything that is not an ISO 639-1 code is null. */
    static String language(String said) {
        String value = text(said, 10);
        if (value == null) return null;
        var match = LANGUAGE.matcher(value.toLowerCase(Locale.ROOT));
        if (!match.matches()) return null;
        String code = match.group(1);
        return LANGUAGES.contains(code) ? code : null;
    }

    /* ------------------------------------------------------------------ small parts */

    static <T> T value(Optional<T> said) {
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
    static String text(String said, int max) {
        if (said == null) return null;
        String clean = said.codePoints()
                .map(point -> Character.isISOControl(point) || Character.getType(point) == Character.FORMAT ? ' ' : point)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString().replaceAll("\\s+", " ").strip();
        if (clean.isEmpty() || clean.equalsIgnoreCase("null")) return null;
        if (clean.codePointCount(0, clean.length()) > max) clean = clean.substring(0, clean.offsetByCodePoints(0, max)).strip();
        return clean;
    }

    /** An ISO day between 2000 and 2100, else null. */
    static String day(String said) {
        String value = text(said, 20);
        if (value == null || !DAY.matcher(value).matches()) return null;
        try {
            LocalDate date = LocalDate.parse(value);
            return date.getYear() < 2000 || date.getYear() > 2100 ? null : date.toString();
        } catch (DateTimeParseException wrong) {
            return null;
        }
    }
}
