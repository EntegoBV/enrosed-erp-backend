package be.enrosed.media.share;

import be.enrosed.inbox.MailInvoiceFacts;
import be.enrosed.sourcing.tracking.bill.BillParser;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.BuiltinFormats;
import org.apache.poi.ss.usermodel.DataFormatter;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The reading without AI (Gedeeld, 2026-12-18): what the server can read itself, and all that runs when the AI is off
 * or used up. A PDF's text layer (PDFBox, the first 8 pages, at least 200 characters a page, the rule of
 * InvoiceReadingService), the text of an XLSX or DOCX (read as a stream within a fixed memory budget, see below; PPTX
 * is not read), CSV and TXT; then amounts, numbers, IBANs and VAT numbers (MailInvoiceFacts), container numbers with a
 * valid ISO 6346 check digit, EAN-13 numbers with a valid check digit, e-mail addresses (only to recognise a customer on
 * the server) and a first guess of the kind from printed words.
 */
final class SharedText {
    private SharedText() {}

    static final String PDF = "application/pdf";
    static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    static final String PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation";
    /** Characters of a document's text that go to Claude; the server's own matching reads the same. */
    static final int MAX_TEXT = 15_000;
    private static final int MIN_CHARS_PER_PAGE = 200;
    private static final int PDF_TEXT_PAGES = 8;

    private static final Pattern BOX = Pattern.compile("(?<![A-Z0-9])([A-Z]{3}[UJZ])\\s?([0-9]{6})\\s?-?\\s?([0-9])(?![0-9])");
    private static final Pattern EAN = Pattern.compile("(?<![0-9])([0-9]{13})(?![0-9])");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,190}\\.[A-Za-z]{2,24}");

    /** What the server read itself. `text` is "" for a photo, a scan or a file it cannot read. */
    record PreRead(String text, int pages, boolean textLayer, MailInvoiceFacts.Facts facts, Set<String> containers,
                   Set<String> eans, Set<String> emails, String kindGuess) {
        static final PreRead NONE = new PreRead("", 0, false, MailInvoiceFacts.Facts.NONE, Set.of(), Set.of(), Set.of(), null);
    }

    static PreRead read(byte[] bytes, String contentType) {
        String text = "";
        int pages = 0;
        boolean textLayer = false;
        try {
            switch (contentType == null ? "" : contentType) {
                case PDF -> {
                    try (PDDocument document = Loader.loadPDF(bytes)) {
                        pages = document.getNumberOfPages();
                        int read = Math.max(1, Math.min(PDF_TEXT_PAGES, pages));
                        /* PDFBox's own reading order with the spaces between words: BillText reads table cells and glues
                           the words of a PDF that has no space glyphs (Chrome, many generators), which would hide numbers. */
                        PDFTextStripper stripper = new PDFTextStripper();
                        stripper.setSortByPosition(true);
                        stripper.setStartPage(1);
                        stripper.setEndPage(read);
                        String flat = Normalizer.normalize(stripper.getText(document), Normalizer.Form.NFKC);
                        if (flat.strip().length() >= MIN_CHARS_PER_PAGE * read) {
                            text = flat;
                            textLayer = true;
                        }
                    } catch (IOException unreadable) {
                        text = "";
                    }
                }
                case XLSX -> { text = xlsx(bytes); textLayer = !text.isBlank(); }
                case DOCX -> { text = docx(bytes); textLayer = !text.isBlank(); }
                case "text/csv", "text/plain" -> { text = plain(bytes); textLayer = !text.isBlank(); }
                default -> { /* pictures and PPTX: nothing the server reads itself */ }
            }
        } catch (RuntimeException | OutOfMemoryError unreadable) {
            text = "";
            textLayer = false;
        }
        text = SharedReadingPrompt.cut(text, MAX_TEXT);
        if (text.isBlank()) return new PreRead("", pages, false, MailInvoiceFacts.Facts.NONE, Set.of(), Set.of(), Set.of(), null);
        return new PreRead(text, pages, textLayer, MailInvoiceFacts.of(text), containers(text), eans(text), emails(text), guess(text));
    }

    /** Container numbers with a valid ISO 6346 check digit, written with or without spaces. */
    static Set<String> containers(String text) {
        Set<String> found = new LinkedHashSet<>();
        if (text == null) return found;
        Matcher box = BOX.matcher(text.toUpperCase(Locale.ROOT));
        while (box.find()) {
            String number = box.group(1) + box.group(2) + box.group(3);
            if (BillParser.validContainer(number)) found.add(number);
        }
        return found;
    }

    static Set<String> eans(String text) {
        Set<String> found = new LinkedHashSet<>();
        if (text == null) return found;
        Matcher ean = EAN.matcher(text);
        while (ean.find()) if (validEan(ean.group(1))) found.add(ean.group(1));
        return found;
    }

    static boolean validEan(String digits) {
        if (digits == null || !digits.matches("[0-9]{13}")) return false;
        int sum = 0;
        for (int i = 0; i < 12; i++) sum += (digits.charAt(i) - '0') * (i % 2 == 0 ? 1 : 3);
        return (10 - sum % 10) % 10 == digits.charAt(12) - '0';
    }

    private static Set<String> emails(String text) {
        Set<String> found = new LinkedHashSet<>();
        Matcher mail = EMAIL.matcher(text);
        while (mail.find() && found.size() < 20) found.add(mail.group().toLowerCase(Locale.ROOT));
        return found;
    }

    /** Printed words per kind; a heading may be letter-spaced ("C O M M E R C I A L  I N V O I C E"). */
    private static final List<Map.Entry<String, Pattern>> WORDS = List.of(
            word("PACKING_LIST", "PACKING LIST", "PAKLIJST"),
            word("BILL_OF_LADING", "BILL OF LADING", "SEA WAYBILL"),
            word("COMMERCIAL_INVOICE", "COMMERCIAL INVOICE"),
            word("PROFORMA_INVOICE", "PROFORMA", "PRO FORMA"),
            word("CUSTOMS", "CUSTOMS DECLARATION", "INVOERAANGIFTE", "MRN"),
            word("INSPECTION_REPORT", "INSPECTION REPORT", "INSPECTIERAPPORT"),
            word("CREDIT_NOTE", "CREDITNOTA", "CREDIT NOTE", "GUTSCHRIFT"),
            word("RECEIPT", "KASTICKET", "KASSABON", "RECEIPT"),
            word("SUPPLIER_INVOICE", "FACTUUR", "INVOICE", "RECHNUNG", "FACTURE"));

    private static Map.Entry<String, Pattern> word(String kind, String... words) {
        List<String> parts = new ArrayList<>();
        for (String word : words) {
            /* A word of six letters or more may be letter-spaced; a short one ("MRN") must stand as written. */
            String body = word.length() < 6 ? Pattern.quote(word)
                    : String.join("\\s*", word.replace(" ", "").chars().mapToObj(c -> Pattern.quote(String.valueOf((char) c))).toList());
            parts.add(body);
        }
        return Map.entry(kind, Pattern.compile("(?<![A-Z])(?:" + String.join("|", parts) + ")(?![A-Z])"));
    }

    /** The kind whose word is printed first (titles stand on top); null when nothing says it. */
    static String guess(String text) {
        if (text == null) return null;
        String upper = text.toUpperCase(Locale.ROOT);
        String found = null;
        int first = Integer.MAX_VALUE;
        for (Map.Entry<String, Pattern> rule : WORDS) {
            Matcher matcher = rule.getValue().matcher(upper);
            if (matcher.find() && matcher.start() < first) {
                first = matcher.start();
                found = rule.getKey();
            }
        }
        return found;
    }

    static int pages(byte[] bytes) {
        try (PDDocument document = Loader.loadPDF(bytes)) {
            return document.getNumberOfPages();
        } catch (Exception unreadable) {
            return 0;
        }
    }

    /* ------------------------------------------------------------------ Office files, read as a stream */

    /*
     * XLSX and DOCX are read straight from their zip parts with a streaming XML reader, never as a whole workbook or
     * document in memory (review 2026-12-18, S1: an 8 to 25 MB workbook of a few big sheets needed 1.25 GB and more in
     * XSSFWorkbook, and the production JVM exits on its first OutOfMemoryError). What stays in memory is fixed: the
     * text (MAX_TEXT in all), the shared strings up to STRINGS_CHARS and STRINGS_COUNT, the number formats. Only the
     * parts that are needed are unzipped, at most INFLATE_BUDGET bytes per file whatever the zip claims, a sheet, the
     * strings or the document at most SHEET_BUDGET, the workbook, its relations and its styles PART_BUDGET each; past
     * it the text read so far counts. XML with a DTD is not read. The XML reader is not coalescing, so a long text comes
     * in chunks of a few KB and is cut at MAX_TEXT; what it does keep whole (a tag with its attributes, a comment, a
     * CDATA section, a processing instruction) may not pass MARKUP_LIMIT bytes, and elements nest at most MAX_DEPTH
     * deep (verification 2026-12-18, V1: one 380 MB text node or attribute in a 389 KB file needed about 2 GB).
     */
    private static final long INFLATE_BUDGET = 400L * 1024 * 1024;
    private static final long SHEET_BUDGET = 64L * 1024 * 1024;
    private static final long PART_BUDGET = 8L * 1024 * 1024;
    private static final int MARKUP_LIMIT = 1024 * 1024;
    private static final int MAX_DEPTH = 500;
    private static final int STRINGS_CHARS = 2_000_000;
    private static final int STRINGS_COUNT = 1_000_000;
    private static final int MAX_SHEETS = 60;
    private static final int MAX_PLAIN_BYTES = MAX_TEXT * 4 + 4;
    private static final XMLInputFactory XML = xmlFactory();

    private static XMLInputFactory xmlFactory() {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, true);
        factory.setProperty(XMLInputFactory.IS_COALESCING, false);
        return factory;
    }

    /** CSV and TXT: only the first bytes are decoded; a character cut at the end becomes one replacement sign. */
    private static String plain(byte[] bytes) {
        return new String(bytes, 0, Math.min(bytes.length, MAX_PLAIN_BYTES), StandardCharsets.UTF_8);
    }

    /** Bytes unzipped so far for one file; past the budget the reading stops. */
    private static final class Budget {
        private long left;

        Budget(long bytes) {
            left = bytes;
        }

        void take(long bytes) throws IOException {
            left -= bytes;
            if (left < 0) throw new IOException("inflate budget");
        }
    }

    /** One zip part as a stream that counts against the file's budget and its own limit, its markup bounded. */
    private static InputStream counted(InputStream part, Budget budget, long partLimit) {
        return new Markup(new FilterInputStream(part) {
            private long read;

            @Override
            public int read() throws IOException {
                int b = super.read();
                if (b >= 0) count(1);
                return b;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                int n = super.read(buffer, offset, length);
                if (n > 0) count(n);
                return n;
            }

            private void count(long n) throws IOException {
                read += n;
                if (partLimit > 0 && read > partLimit) throw new IOException("part budget");
                budget.take(n);
            }
        });
    }

    /**
     * Stops the reading (an IOException, so the text read so far counts) when one piece of markup that the XML reader
     * keeps whole runs past MARKUP_LIMIT bytes: a tag with its attributes (quotes followed, so a '>' in a value does not
     * end it), a comment, a CDATA section, a processing instruction or a declaration. Text between tags is not limited
     * here: the reader hands it over in chunks.
     */
    private static final class Markup extends FilterInputStream {
        private static final int TEXT = 0, OPEN = 1, TAG = 2, QUOTED = 3, BANG = 4, COMMENT = 5, CDATA = 6, PI = 7, DECLARATION = 8;
        private int state = TEXT;
        private int quote;
        private int depth;
        private int last1 = -1, last2 = -1;
        private long run;

        Markup(InputStream input) {
            super(input);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) see(b);
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int n = super.read(buffer, offset, length);
            for (int index = 0; index < n; index++) see(buffer[offset + index] & 0xff);
            return n;
        }

        private void see(int b) throws IOException {
            switch (state) {
                case TEXT -> {
                    if (b == '<') {
                        state = OPEN;
                        run = 0;
                    }
                }
                case OPEN -> state = b == '!' ? BANG : b == '?' ? PI : tag(b);
                case TAG -> tag(b);
                case QUOTED -> { if (b == quote) state = TAG; }
                case BANG -> {
                    state = b == '-' ? COMMENT : b == '[' ? CDATA : DECLARATION;
                    depth = 0;
                }
                case COMMENT -> { if (b == '>' && last1 == '-' && last2 == '-') state = TEXT; }
                case CDATA -> { if (b == '>' && last1 == ']' && last2 == ']') state = TEXT; }
                case PI -> { if (b == '>' && last1 == '?') state = TEXT; }
                case DECLARATION -> {
                    if (b == '[') depth++;
                    else if (b == ']') depth = Math.max(0, depth - 1);
                    else if (b == '>' && depth == 0) state = TEXT;
                }
                default -> state = TEXT;
            }
            last2 = last1;
            last1 = b;
            if (state != TEXT && ++run > MARKUP_LIMIT) throw new IOException("markup too long");
        }

        private int tag(int b) {
            if (b == '"' || b == '\'') {
                quote = b;
                return state = QUOTED;
            }
            return state = b == '>' ? TEXT : TAG;
        }
    }

    private interface ZipWork<T> {
        T read(ZipFile zip, Map<String, ZipEntry> entries, Budget budget) throws IOException;
    }

    private interface PartWork {
        void read(InputStream input) throws XMLStreamException;
    }

    /**
     * The zip of an Office file, opened from a temp file so each part is unzipped only when it is read (a sheet that is
     * not needed is never unzipped); the temp file is removed whatever happens.
     */
    private static <T> T withZip(byte[] bytes, T none, ZipWork<T> work) {
        Path temp = null;
        try {
            temp = Files.createTempFile("gedeeld-office-", ".zip");
            Files.write(temp, bytes);
            try (ZipFile zip = new ZipFile(temp.toFile())) {
                Map<String, ZipEntry> entries = new HashMap<>();
                Enumeration<? extends ZipEntry> all = zip.entries();
                for (int count = 0; all.hasMoreElements() && count < 20_000; count++) {
                    ZipEntry entry = all.nextElement();
                    String name = entry.getName().replace('\\', '/');
                    entries.putIfAbsent(name.startsWith("/") ? name.substring(1) : name, entry);
                }
                return work.read(zip, entries, new Budget(INFLATE_BUDGET));
            }
        } catch (IOException | RuntimeException unreadable) {
            return none;
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    /* the temp folder is cleaned by the system */
                }
            }
        }
    }

    private static void part(ZipFile zip, ZipEntry entry, Budget budget, long limit, PartWork work) throws IOException, XMLStreamException {
        if (entry == null) return;
        try (InputStream input = counted(zip.getInputStream(entry), budget, limit)) {
            work.read(input);
        }
    }

    private record SheetRef(String name, String path) {}

    /** What is kept of a workbook besides its text: its sheets in order, the shared strings and the number formats. */
    private static final class Book {
        final List<SheetRef> sheets = new ArrayList<>();
        final Map<String, String> relations = new HashMap<>();
        final List<String> strings = new ArrayList<>();
        final List<Integer> styleFormats = new ArrayList<>();
        final Map<Integer, String> formats = new HashMap<>();
    }

    static String xlsx(byte[] bytes) {
        return withZip(bytes, "", SharedText::xlsx);
    }

    private static String xlsx(ZipFile zip, Map<String, ZipEntry> entries, Budget budget) {
        Book book = new Book();
        List<String> sheetNames = new ArrayList<>();
        List<String> relationIds = new ArrayList<>();
        try {
            part(zip, entries.get("xl/workbook.xml"), budget, PART_BUDGET, input -> workbook(input, sheetNames, relationIds));
            part(zip, entries.get("xl/_rels/workbook.xml.rels"), budget, PART_BUDGET, input -> relations(input, book.relations));
        } catch (IOException | XMLStreamException | RuntimeException broken) {
            sheetNames.clear();
            relationIds.clear();
        }
        try {
            part(zip, entries.get("xl/styles.xml"), budget, PART_BUDGET, input -> styles(input, book));
        } catch (IOException | XMLStreamException | RuntimeException tooBig) {
            /* no number formats: numbers stay as they are stored */
            book.styleFormats.clear();
            book.formats.clear();
        }
        try {
            part(zip, entries.get("xl/sharedStrings.xml"), budget, SHEET_BUDGET, input -> strings(input, book));
        } catch (IOException | XMLStreamException | RuntimeException broken) {
            /* the strings read so far count */
        }
        for (int index = 0; index < sheetNames.size() && index < MAX_SHEETS; index++) {
            String target = book.relations.get(relationIds.get(index));
            if (target != null && entries.containsKey(target)) book.sheets.add(new SheetRef(sheetNames.get(index), target));
        }
        if (book.sheets.isEmpty()) {
            /* no readable workbook part: every sheet in the order of its name */
            entries.keySet().stream().filter(name -> name.matches("xl/worksheets/[^/]+\\.xml"))
                    .sorted(Comparator.comparingInt(String::length).thenComparing(name -> name)).limit(MAX_SHEETS)
                    .forEach(name -> book.sheets.add(new SheetRef(name.substring(name.lastIndexOf('/') + 1).replace(".xml", ""), name)));
        }
        StringBuilder out = new StringBuilder();
        for (SheetRef sheet : book.sheets) {
            out.append('[').append(sheet.name()).append("]\n");
            try {
                part(zip, entries.get(sheet.path()), budget, SHEET_BUDGET, input -> sheet(input, book, out));
            } catch (IOException | XMLStreamException | RuntimeException stopped) {
                /* past the budget or a broken sheet: what was read counts */
                break;
            }
            if (out.length() > MAX_TEXT) break;
        }
        return out.toString();
    }

    private static XMLStreamReader xml(InputStream input) throws XMLStreamException {
        return new javax.xml.stream.util.StreamReaderDelegate(XML.createXMLStreamReader(input)) {
            private int depth;

            @Override
            public int next() throws XMLStreamException {
                int event = super.next();
                if (event == XMLStreamConstants.START_ELEMENT && ++depth > MAX_DEPTH) throw new XMLStreamException("too deep");
                if (event == XMLStreamConstants.END_ELEMENT) depth--;
                return event;
            }
        };
    }

    /** Text as the reader hands it over: in chunks, a CDATA section as its own event. */
    private static boolean text(int event) {
        return event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA || event == XMLStreamConstants.SPACE;
    }

    private static void workbook(InputStream input, List<String> names, List<String> ids) throws XMLStreamException {
        XMLStreamReader reader = xml(input);
        try {
            while (reader.hasNext()) {
                if (reader.next() == XMLStreamConstants.START_ELEMENT && "sheet".equals(reader.getLocalName())) {
                    String name = attribute(reader, "name");
                    String id = null;
                    for (int index = 0; index < reader.getAttributeCount(); index++) {
                        String namespace = reader.getAttributeNamespace(index);
                        if ("id".equals(reader.getAttributeLocalName(index)) && namespace != null && !namespace.isEmpty()) id = reader.getAttributeValue(index);
                    }
                    if (name != null && id != null && names.size() < MAX_SHEETS) {
                        names.add(name);
                        ids.add(id);
                    }
                }
            }
        } finally {
            reader.close();
        }
    }

    private static void relations(InputStream input, Map<String, String> relations) throws XMLStreamException {
        XMLStreamReader reader = xml(input);
        try {
            while (reader.hasNext()) {
                if (reader.next() == XMLStreamConstants.START_ELEMENT && "Relationship".equals(reader.getLocalName())) {
                    String id = attribute(reader, "Id");
                    String target = attribute(reader, "Target");
                    if (id == null || target == null || "External".equals(attribute(reader, "TargetMode"))) continue;
                    relations.put(id, target.startsWith("/") ? target.substring(1) : "xl/" + target);
                }
            }
        } finally {
            reader.close();
        }
    }

    /** The number format of each cell style (cellXfs) and the workbook's own format codes (numFmts). */
    private static void styles(InputStream input, Book book) throws XMLStreamException {
        XMLStreamReader reader = xml(input);
        try {
            boolean cellXfs = false;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    switch (reader.getLocalName()) {
                        case "numFmt" -> {
                            Integer id = integer(attribute(reader, "numFmtId"));
                            String code = attribute(reader, "formatCode");
                            if (id != null && code != null && book.formats.size() < 2_000) book.formats.put(id, code);
                        }
                        case "cellXfs" -> cellXfs = true;
                        case "xf" -> {
                            if (cellXfs && book.styleFormats.size() < 65_000) {
                                Integer id = integer(attribute(reader, "numFmtId"));
                                book.styleFormats.add(id == null ? 0 : id);
                            }
                        }
                        default -> { }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT && "cellXfs".equals(reader.getLocalName())) {
                    cellXfs = false;
                }
            }
        } finally {
            reader.close();
        }
    }

    /** The shared strings in order, until STRINGS_CHARS: a cell that points past them is left out. */
    private static void strings(InputStream input, Book book) throws XMLStreamException {
        XMLStreamReader reader = xml(input);
        try {
            int kept = 0;
            StringBuilder item = null;
            int phonetic = 0;
            boolean inText = false;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    switch (reader.getLocalName()) {
                        case "si" -> item = new StringBuilder();
                        case "rPh" -> phonetic++;
                        case "t" -> inText = phonetic == 0 && item != null;
                        default -> { }
                    }
                } else if (text(event) && inText) {
                    append(item, reader);
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    switch (reader.getLocalName()) {
                        case "si" -> {
                            kept += item == null ? 0 : item.length();
                            book.strings.add(item == null || item.isEmpty() ? "" : item.toString());
                            item = null;
                            if (kept > STRINGS_CHARS || book.strings.size() >= STRINGS_COUNT) return;
                        }
                        case "rPh" -> phonetic = Math.max(0, phonetic - 1);
                        case "t" -> inText = false;
                        default -> { }
                    }
                }
            }
        } finally {
            reader.close();
        }
    }

    /** One sheet's rows as "a | b | c" lines, until the text holds MAX_TEXT. */
    private static void sheet(InputStream input, Book book, StringBuilder out) throws XMLStreamException {
        DataFormatter format = new DataFormatter(Locale.ROOT);
        XMLStreamReader reader = xml(input);
        try {
            StringBuilder line = new StringBuilder();
            StringBuilder value = new StringBuilder();
            String type = null;
            int style = 0;
            boolean inValue = false;
            boolean inInline = false;
            boolean inCell = false;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    switch (reader.getLocalName()) {
                        case "row" -> line.setLength(0);
                        case "c" -> {
                            inCell = true;
                            type = attribute(reader, "t");
                            Integer s = integer(attribute(reader, "s"));
                            style = s == null ? 0 : s;
                            value.setLength(0);
                        }
                        case "v" -> inValue = inCell && !inInline;
                        case "is" -> inInline = inCell;
                        case "t" -> inValue = inInline;
                        default -> { }
                    }
                } else if (text(event) && inValue) {
                    append(value, reader);
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    switch (reader.getLocalName()) {
                        case "v", "t" -> inValue = false;
                        case "is" -> inInline = false;
                        case "c" -> {
                            inCell = false;
                            String text = cell(type, style, value.toString(), book, format).strip();
                            if (!text.isEmpty() && line.length() < MAX_TEXT) {
                                if (!line.isEmpty()) line.append(" | ");
                                line.append(text);
                            }
                        }
                        case "row" -> {
                            if (!line.isEmpty()) out.append(line).append('\n');
                            line.setLength(0);
                            if (out.length() > MAX_TEXT) return;
                        }
                        default -> { }
                    }
                }
            }
        } finally {
            reader.close();
        }
    }

    /** A cell as DataFormatter shows it in the workbook: shared and inline strings, booleans, numbers in their format. */
    private static String cell(String type, int style, String raw, Book book, DataFormatter format) {
        if (raw.isEmpty()) return "";
        switch (type == null || type.isEmpty() ? "n" : type) {
            case "s" -> {
                Integer index = integer(raw.strip());
                return index == null || index < 0 || index >= book.strings.size() ? "" : book.strings.get(index);
            }
            case "b" -> {
                return "1".equals(raw.strip()) ? "TRUE" : "FALSE";
            }
            case "n" -> {
                try {
                    double number = Double.parseDouble(raw.strip());
                    int id = style >= 0 && style < book.styleFormats.size() ? book.styleFormats.get(style) : 0;
                    String code = book.formats.get(id);
                    if (code == null) code = BuiltinFormats.getBuiltinFormat(id);
                    if (code == null) code = "General";
                    return format.formatRawCellContents(number, id, code);
                } catch (RuntimeException unformatted) {
                    return raw;
                }
            }
            default -> {
                return raw;
            }
        }
    }

    /** A DOCX's body in reading order: a paragraph a line, a table row as "a | b | c", until MAX_TEXT. */
    static String docx(byte[] bytes) {
        return withZip(bytes, "", (zip, entries, budget) -> {
            StringBuilder out = new StringBuilder();
            try {
                part(zip, entries.get("word/document.xml"), budget, SHEET_BUDGET, input -> document(input, out));
            } catch (IOException | XMLStreamException | RuntimeException stopped) {
                /* past the budget or a broken file: the text read so far counts */
            }
            return out.toString();
        });
    }

    private static void document(InputStream input, StringBuilder out) throws XMLStreamException {
        XMLStreamReader reader = xml(input);
        try {
            StringBuilder paragraph = new StringBuilder();
            StringBuilder cell = new StringBuilder();
            List<String> row = new ArrayList<>();
            int rowChars = 0;
            int tables = 0;
            boolean inText = false;
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    switch (reader.getLocalName()) {
                        case "tbl" -> tables++;
                        case "tr" -> {
                            if (tables == 1) {
                                row.clear();
                                rowChars = 0;
                            }
                        }
                        case "tc" -> { if (tables == 1) cell.setLength(0); }
                        case "t" -> inText = true;
                        case "tab" -> { if (paragraph.length() < MAX_TEXT) paragraph.append(' '); }
                        default -> { }
                    }
                } else if (text(event) && inText) {
                    append(paragraph, reader);
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    switch (reader.getLocalName()) {
                        case "t" -> inText = false;
                        case "p" -> {
                            String text = paragraph.toString().strip();
                            if (!text.isEmpty()) {
                                if (tables == 0) out.append(text).append('\n');
                                else if (cell.length() < MAX_TEXT) cell.append(cell.isEmpty() ? "" : " ").append(text);
                            }
                            paragraph.setLength(0);
                        }
                        case "tc" -> {
                            if (tables == 1 && !cell.toString().isBlank() && rowChars < MAX_TEXT) {
                                String text = cell.toString().strip();
                                row.add(text);
                                rowChars += text.length() + 3;
                            }
                        }
                        case "tr" -> { if (tables == 1 && !row.isEmpty()) out.append(String.join(" | ", row)).append('\n'); }
                        case "tbl" -> tables = Math.max(0, tables - 1);
                        default -> { }
                    }
                    if (out.length() > MAX_TEXT) return;
                }
            }
        } finally {
            reader.close();
        }
    }

    /** The reader's characters, while the builder holds less than MAX_TEXT. */
    private static void append(StringBuilder into, XMLStreamReader reader) {
        if (into == null || into.length() >= MAX_TEXT) return;
        int length = Math.min(reader.getTextLength(), MAX_TEXT - into.length());
        into.append(reader.getTextCharacters(), reader.getTextStart(), length);
    }

    private static String attribute(XMLStreamReader reader, String name) {
        for (int index = 0; index < reader.getAttributeCount(); index++) {
            if (name.equals(reader.getAttributeLocalName(index))) return reader.getAttributeValue(index);
        }
        return null;
    }

    private static Integer integer(String value) {
        if (value == null || value.isBlank() || value.length() > 9) return null;
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException notNumber) {
            return null;
        }
    }
}
