package be.enrosed.inbox;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.safety.Cleaner;
import org.jsoup.safety.Safelist;
import org.jsoup.select.Elements;
import org.jsoup.select.NodeTraversor;
import org.jsoup.select.NodeVisitor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Mail HTML is untrusted. Everything a mail shows in the ERP passes through here first: an allow-list of ordinary
 * formatting, links that open in a new tab, pictures from the mail itself by attachment id, and earlier quoted mail
 * marked so the screen can fold it.
 */
public final class MailHtml {
    private MailHtml() {}

    public static final String QUOTE_ATTRIBUTE = "data-inbox-quote";
    public static final String CID_ATTRIBUTE = "data-inbox-cid";
    /*
     * Round 9: the marks the cleaner (MailChain) puts in a stored body. REST wraps everything after the writer's own
     * part, one wrapper per ancestor level; PART marks the root of an earlier mail ("<index>"); SIGNATURE and FOOTER the
     * signature block and the legal footer of the own part. The sanitiser's allow-list has no data- attributes, so a
     * mark in a stored body is always ours. None of them may leave the ERP: withoutMarks() takes them off.
     */
    public static final String REST_ATTRIBUTE = "data-inbox-rest";
    public static final String PART_ATTRIBUTE = "data-inbox-part";
    public static final String SIGNATURE_ATTRIBUTE = "data-inbox-signature";
    public static final String FOOTER_ATTRIBUTE = "data-inbox-footer";
    /** Every mark of ours on an element (the cid pictures are not among them: withoutMarks() drops those whole). */
    private static final List<String> MARKS = List.of(QUOTE_ATTRIBUTE, REST_ATTRIBUTE, PART_ATTRIBUTE,
            SIGNATURE_ATTRIBUTE, FOOTER_ATTRIBUTE);
    private static final int MAX_STYLE_CHARS = 100_000;
    private static final int MAX_HTML_CHARS = 2_000_000;
    private static final String QUOTE_SELECTORS = "blockquote.gmail_quote, div.gmail_quote, blockquote[type=cite], "
            + "#divRplyFwdMsg, #appendonsend, .yahoo_quoted, .moz-cite-prefix";
    private static final Pattern OUTLOOK_HEADER = Pattern.compile("^\\s*(From|Van|De|Von|Da)\\s*:.*",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Safelist SAFELIST = buildSafelist();

    private static Safelist buildSafelist() {
        Safelist list = new Safelist()
                .addTags("a", "abbr", "address", "article", "b", "big", "blockquote", "br", "caption", "center", "cite",
                        "code", "col", "colgroup", "dd", "del", "div", "dl", "dt", "em", "figcaption", "figure", "font",
                        "footer", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hr", "i", "img", "ins", "kbd", "li",
                        "main", "mark", "ol", "p", "pre", "q", "s", "section", "small", "span", "strike", "strong",
                        "style", "sub", "sup", "table", "tbody", "td", "tfoot", "th", "thead", "tr", "tt", "u", "ul", "wbr")
                .addAttributes(":all", "style", "class", "id", "dir", "lang", "align", "width", "height", "bgcolor",
                        "cellpadding", "cellspacing", "border", "colspan", "rowspan", "valign", "title")
                .addAttributes("a", "href", "name")
                .addAttributes("img", "src", "alt")
                .addAttributes("font", "color", "face", "size")
                .addAttributes("blockquote", "type", "cite")
                .addAttributes("style", "type", "media")
                .addProtocols("a", "href", "http", "https", "mailto", "tel")
                .addProtocols("img", "src", "http", "https", "cid");
        return list;
    }

    /** The result of sanitising one mail body. */
    public record Clean(String html, boolean hasQuote, String text) {}

    /**
     * Sanitises the HTML of one mail. cidToAttachmentId turns a Content-ID (without angle brackets, lower case) into
     * our attachment id, or null when the mail does not carry that part (the picture is dropped then).
     */
    public static Clean sanitise(String rawHtml, Function<String, Long> cidToAttachmentId) {
        return sanitise(rawHtml, cidToAttachmentId, true);
    }

    /**
     * Round 9 (be-build.md 6.3 C4): markQuote false leaves the quote unmarked, for the cleaner (MailChain), which marks
     * the whole rest itself; true is the round-7 behaviour (one data-inbox-quote wrapper around the first marker).
     */
    public static Clean sanitise(String rawHtml, Function<String, Long> cidToAttachmentId, boolean markQuote) {
        if (rawHtml == null || rawHtml.isBlank()) return null;
        String raw = rawHtml.length() > MAX_HTML_CHARS ? rawHtml.substring(0, MAX_HTML_CHARS) : rawHtml;
        Document dirty = Jsoup.parse(raw);
        /* Mail clients put their styles in the head; the cleaner only keeps the body, so move them in first. */
        int styleChars = 0;
        List<Element> styles = new ArrayList<>(dirty.select("style"));
        for (Element style : styles) style.remove();
        Element body = dirty.body();
        for (int index = styles.size() - 1; index >= 0; index--) {
            Element style = styles.get(index);
            String css = safeCss(style.data());
            styleChars += css.length();
            if (styleChars > MAX_STYLE_CHARS) continue;
            Element copy = new Element("style");
            copy.appendChild(new org.jsoup.nodes.DataNode(css));
            body.prependChild(copy);
        }
        Document clean = new Cleaner(SAFELIST).clean(dirty);
        clean.outputSettings().prettyPrint(false);
        for (Element element : clean.select("[style]")) {
            element.attr("style", safeCss(element.attr("style")));
        }
        for (Element link : clean.select("a[href]")) {
            link.attr("target", "_blank");
            link.attr("rel", "noopener noreferrer nofollow");
        }
        for (Element image : clean.select("img")) {
            String src = image.attr("src").strip();
            if (src.regionMatches(true, 0, "cid:", 0, 4)) {
                String cid = src.substring(4).strip();
                if (cid.startsWith("<") && cid.endsWith(">") && cid.length() > 2) cid = cid.substring(1, cid.length() - 1);
                Long id = cidToAttachmentId == null ? null : cidToAttachmentId.apply(cid.toLowerCase(Locale.ROOT));
                if (id == null) {
                    image.remove();
                } else {
                    image.removeAttr("src");
                    image.attr(CID_ATTRIBUTE, String.valueOf(id));
                }
            } else if (src.isEmpty()) {
                image.remove();
            }
        }
        boolean quoted = markQuote && markQuote(clean.body());
        String html = clean.body().html();
        return new Clean(html, quoted, textOf(clean.body(), true));
    }

    /**
     * A stored body as it may leave the ERP (quoted under an answer, forwarded): our five marks taken off (the elements
     * that carry them stay, so nothing of the text moves) and the pictures we point at by attachment id left out (they
     * mean nothing outside the ERP). Null and blank come back as they are. For a body with only the quote mark of
     * before round 9 this answers exactly what InboxService.quoteHtml made of it then.
     */
    public static String withoutMarks(String html) {
        if (html == null || html.isBlank()) return html;
        Document document = Jsoup.parseBodyFragment(html);
        document.select("img[" + CID_ATTRIBUTE + "]").remove();
        for (String mark : MARKS) document.select("[" + mark + "]").removeAttr(mark);
        return document.body().html();
    }

    /** @import could load remote styles; the old IE expression() and behavior ran script. */
    private static String safeCss(String css) {
        if (css == null) return "";
        return css.replaceAll("(?i)@import[^;]*;?", "")
                .replaceAll("(?i)expression\\s*\\(", "(")
                .replaceAll("(?i)behavior\\s*:", "x-behavior:")
                .replaceAll("(?i)javascript:", "")
                .replace("</", "<\\/");
    }

    /** Wraps the first quote marker and all its following siblings in one data-inbox-quote element. */
    static boolean markQuote(Element body) {
        Element first = null;
        int firstIndex = Integer.MAX_VALUE;
        Elements all = body.getAllElements();
        Map<Element, Integer> order = new java.util.IdentityHashMap<>();
        for (int index = 0; index < all.size(); index++) order.put(all.get(index), index);
        for (Element candidate : body.select(QUOTE_SELECTORS)) {
            int index = order.getOrDefault(candidate, Integer.MAX_VALUE);
            if (index < firstIndex) {
                first = candidate;
                firstIndex = index;
            }
        }
        for (Element candidate : body.select("div[style]")) {
            String style = candidate.attr("style").toLowerCase(Locale.ROOT);
            if (!style.contains("border-top")) continue;
            if (!OUTLOOK_HEADER.matcher(candidate.text()).matches()) continue;
            int index = order.getOrDefault(candidate, Integer.MAX_VALUE);
            if (index < firstIndex) {
                first = candidate;
                firstIndex = index;
            }
        }
        if (first == null || first == body) return false;
        if (!hasContentBefore(body, first)) return false;
        Element parent = first.parent();
        if (parent == null) return false;
        Element wrapper = new Element("div").attr(QUOTE_ATTRIBUTE, "");
        first.before(wrapper);
        List<Node> moving = new ArrayList<>();
        for (Node node = first; node != null; node = node.nextSibling()) moving.add(node);
        for (Node node : moving) wrapper.appendChild(node);
        trimBefore(wrapper);
        return true;
    }

    /**
     * Mail clients leave line breaks and empty blocks between the reply and the quote; once the quote folds away they
     * would show as a blank block above it. Removes them right before the wrapper, also at the end of the element
     * that stands there.
     */
    private static void trimBefore(Element wrapper) {
        Node previous = wrapper.previousSibling();
        while (previous != null) {
            if (blank(previous)) {
                Node earlier = previous.previousSibling();
                previous.remove();
                previous = earlier;
                continue;
            }
            if (previous instanceof Element element) trimTrailing(element, 0);
            break;
        }
    }

    private static void trimTrailing(Element element, int depth) {
        if (depth > 20) return;
        Node last = element.childNodeSize() == 0 ? null : element.childNode(element.childNodeSize() - 1);
        while (last != null) {
            if (blank(last)) {
                last.remove();
                last = element.childNodeSize() == 0 ? null : element.childNode(element.childNodeSize() - 1);
                continue;
            }
            if (last instanceof Element child && !"table".equals(child.tagName())) trimTrailing(child, depth + 1);
            break;
        }
    }

    /** Whitespace, a br, or a block or span with nothing visible in it. */
    private static boolean blank(Node node) {
        if (node instanceof TextNode text) return text.getWholeText().replace('\u00a0', ' ').isBlank();
        if (!(node instanceof Element element)) return false;
        String tag = element.tagName();
        if ("br".equals(tag)) return true;
        if (!Set.of("div", "p", "span", "font", "b", "i", "u", "strong", "em").contains(tag)) return false;
        return element.text().replace('\u00a0', ' ').isBlank() && element.select("img, hr, table, iframe").isEmpty();
    }

    /** A mail that starts with the quote (a forward) keeps it in view: there would be nothing else to read. */
    private static boolean hasContentBefore(Element body, Element marker) {
        StringBuilder before = new StringBuilder();
        boolean[] media = {false};
        NodeTraversor.filter(new org.jsoup.select.NodeFilter() {
            @Override
            public FilterResult head(Node node, int depth) {
                if (node == marker) return FilterResult.STOP;
                if (node instanceof TextNode text) before.append(text.text());
                if (node instanceof Element element && "img".equals(element.tagName())) media[0] = true;
                return FilterResult.CONTINUE;
            }
        }, body);
        return media[0] || !before.toString().isBlank();
    }

    /** Readable plain text of sanitised HTML; withoutQuote leaves the marked quote out. */
    public static String textOf(Element root, boolean withoutQuote) {
        StringBuilder out = new StringBuilder();
        NodeTraversor.traverse(new NodeVisitor() {
            @Override
            public void head(Node node, int depth) {
                if (node instanceof TextNode text) {
                    if (insideSkipped(text)) return;
                    out.append(text.text());
                } else if (node instanceof Element element) {
                    String tag = element.tagName();
                    if ("br".equals(tag)) out.append('\n');
                    else if (block(tag) && !out.isEmpty() && out.charAt(out.length() - 1) != '\n') out.append('\n');
                }
            }

            @Override
            public void tail(Node node, int depth) {
                if (node instanceof Element element && block(element.tagName())
                        && !out.isEmpty() && out.charAt(out.length() - 1) != '\n') out.append('\n');
            }

            private boolean insideSkipped(Node node) {
                for (Node parent = node.parentNode(); parent != null; parent = parent.parentNode()) {
                    if (parent instanceof Element element) {
                        if ("style".equals(element.tagName())) return true;
                        if (withoutQuote && element.hasAttr(QUOTE_ATTRIBUTE)) return true;
                    }
                }
                return false;
            }
        }, root);
        String text = collapseBlankLines(trimLineEnds(out.toString().replace('\u00a0', ' ')));
        return text.strip();
    }

    private static boolean block(String tag) {
        return switch (tag) {
            case "p", "div", "tr", "li", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "table", "hr", "pre",
                 "section", "article", "header", "footer", "ul", "ol" -> true;
            default -> false;
        };
    }

    /** Plain text of any HTML (a Gmail signature), without sanitising: only the text is kept. */
    public static String plainTextOf(String html) {
        if (html == null || html.isBlank()) return null;
        Document document = Jsoup.parse(html);
        document.select("script, style, head").remove();
        String text = textOf(document.body(), false);
        return text.isBlank() ? null : text;
    }

    /** The text and the quoted earlier mail of a plain-text body; quote null when there is none. */
    public record Split(String text, String quote) {}

    private static final List<Pattern> REPLY_HEADERS = List.of(
            Pattern.compile("^On\\s.+\\swrote:\\s*$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^Op\\s.+\\sschreef.*:\\s*$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^Le\\s.+\\sa\\s+écrit\\s*:\\s*$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^Am\\s.+\\sschrieb.*:\\s*$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^-{2,}\\s*(Original Message|Oorspronkelijk bericht|Message d'origine|Ursprüngliche Nachricht)\\s*-{2,}\\s*$",
                    Pattern.CASE_INSENSITIVE));

    public static Split splitPlain(String text) {
        if (text == null) return new Split(null, null);
        String normalised = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalised.split("\n", -1);
        int cut = -1;
        for (int index = 0; index < lines.length && cut < 0; index++) {
            String line = lines[index].strip();
            /* A reply header is one short line; long lines are never run through the patterns (backtracking). */
            if (line.isEmpty() || line.length() > 1_000) continue;
            String joined = index + 1 < lines.length ? line + " " + lines[index + 1].strip() : line;
            for (Pattern pattern : REPLY_HEADERS) {
                if (pattern.matcher(line).matches() || (line.length() < 200 && joined.length() < 1_200
                        && pattern.matcher(joined).matches()
                        && !lines[index + 1].strip().isEmpty())) {
                    cut = index;
                    break;
                }
            }
        }
        if (cut < 0) {
            /* A trailing block of "> " lines without a header line above it. */
            int last = lines.length - 1;
            while (last >= 0 && lines[last].isBlank()) last--;
            if (last >= 0 && lines[last].startsWith(">")) {
                int start = last;
                while (start - 1 >= 0 && (lines[start - 1].startsWith(">") || lines[start - 1].isBlank())) start--;
                while (start <= last && lines[start].isBlank()) start++;
                cut = start;
            }
        }
        if (cut <= 0) return new Split(trimBlank(normalised), null);
        String before = trimBlank(String.join("\n", java.util.Arrays.copyOfRange(lines, 0, cut)));
        if (before.isEmpty()) return new Split(trimBlank(normalised), null);
        String quote = String.join("\n", java.util.Arrays.copyOfRange(lines, cut, lines.length)).strip();
        return new Split(before, quote.isEmpty() ? null : quote);
    }

    /** Spaces and tabs at the end of every line go; one pass, linear in the length (no backtracking pattern). */
    static String trimLineEnds(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int pending = 0;
        for (int index = 0; index < text.length(); index++) {
            char c = text.charAt(index);
            if (c == ' ' || c == '\t') {
                pending++;
                continue;
            }
            if (c != '\n') for (int k = index - pending; k < index; k++) out.append(text.charAt(k));
            pending = 0;
            out.append(c);
        }
        for (int k = text.length() - pending; k < text.length(); k++) out.append(text.charAt(k));
        return out.toString();
    }

    /** At most one empty line in a row; linear. */
    static String collapseBlankLines(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int newlines = 0;
        for (int index = 0; index < text.length(); index++) {
            char c = text.charAt(index);
            newlines = c == '\n' ? newlines + 1 : 0;
            if (newlines <= 2) out.append(c);
        }
        return out.toString();
    }

    /** Without leading and trailing blank lines (a no-break space counts as blank), trailing spaces per line. */
    static String trimBlank(String text) {
        return trimLineEnds(text.replace('\u00a0', ' ')).strip();
    }

    /** Escaped text as HTML paragraphs, a line break as br. */
    public static String paragraphs(String text) {
        if (text == null || text.isBlank()) return "";
        StringBuilder html = new StringBuilder();
        for (String paragraph : text.replace("\r\n", "\n").strip().split("\\n\\s*\\n")) {
            html.append("<p>").append(escape(paragraph).replace("\n", "<br>")).append("</p>");
        }
        return html.toString();
    }

    public static String escape(String text) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (char c : text.toCharArray()) {
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    /** Gmail's snippet arrives HTML-escaped. */
    public static String unescape(String text) {
        if (text == null || text.indexOf('&') < 0) return text;
        return org.jsoup.parser.Parser.unescapeEntities(text, false);
    }
}
