package be.enrosed.inbox;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Factuur zoeken in je mail (2026-12-17): a mail that is its own receipt (no attachment), as a plain A4 PDF made here
 * from its text: from, to, date, subject and the body as text. Only escaped text: no HTML, no pictures, nothing fetched.
 * At most 20 pages; a sign the font lacks becomes "?".
 */
final class MailAsPdf {
    private static final float MARGIN = 50;
    private static final float SIZE = 10;
    private static final float LEADING = 13.5f;
    private static final int MAX_PAGES = 20;
    private static final int MAX_CHARS = 60_000;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(InboxService.ZONE);

    private MailAsPdf() {}

    static byte[] of(String from, String to, Instant sentAt, String subject, String body) {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDFont regular = font(document, "fonts/DejaVuSans.ttf");
            PDFont bold = font(document, "fonts/DejaVuSans-Bold.ttf");
            List<Object[]> lines = new ArrayList<>();
            float width = PDRectangle.A4.getWidth() - 2 * MARGIN;
            Map<Integer, Boolean> known = new HashMap<>();
            head(lines, "Van", from, regular, bold, width, known);
            head(lines, "Aan", to, regular, bold, width, known);
            head(lines, "Datum", sentAt == null ? "" : DAY.format(sentAt), regular, bold, width, known);
            head(lines, "Onderwerp", subject, regular, bold, width, known);
            lines.add(new Object[] {regular, ""});
            String text = body == null ? "" : body;
            if (text.length() > MAX_CHARS) text = text.substring(0, MAX_CHARS);
            for (String paragraph : text.replace("\r", "").split("\n", -1)) {
                for (String line : wrap(clean(paragraph, regular, known), regular, width)) lines.add(new Object[] {regular, line});
            }
            float top = PDRectangle.A4.getHeight() - MARGIN;
            int perPage = (int) ((top - MARGIN) / LEADING);
            int index = 0;
            int pages = 0;
            while (index < lines.size() && pages < MAX_PAGES) {
                PDPage page = new PDPage(PDRectangle.A4);
                document.addPage(page);
                pages++;
                try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                    float y = top;
                    for (int count = 0; count < perPage && index < lines.size(); count++, index++) {
                        Object[] line = lines.get(index);
                        String value = (String) line[1];
                        if (!value.isEmpty()) {
                            content.beginText();
                            content.setFont((PDFont) line[0], SIZE);
                            content.newLineAtOffset(MARGIN, y);
                            content.showText(value);
                            content.endText();
                        }
                        y -= LEADING;
                    }
                }
            }
            if (pages == 0) document.addPage(new PDPage(PDRectangle.A4));
            document.save(out);
            return out.toByteArray();
        } catch (IOException failure) {
            throw new IllegalStateException("mail as pdf", failure);
        }
    }

    private static void head(List<Object[]> lines, String label, String value, PDFont regular, PDFont bold, float width,
                             Map<Integer, Boolean> known) throws IOException {
        String text = label + ": " + clean(value == null ? "" : value.replaceAll("\\s+", " ").strip(), regular, known);
        boolean first = true;
        for (String line : wrap(text, bold, width)) {
            lines.add(new Object[] {first ? bold : regular, line});
            first = false;
        }
    }

    /** Printable signs the font has; tabs as spaces, everything else "?". */
    private static String clean(String text, PDFont font, Map<Integer, Boolean> known) {
        StringBuilder out = new StringBuilder(text.length());
        text.replace('\t', ' ').codePoints().forEach(code -> {
            if (Character.isISOControl(code)) return;
            boolean ok = known.computeIfAbsent(code, key -> {
                try {
                    font.encode(new String(Character.toChars(key)));
                    return true;
                } catch (IOException | IllegalArgumentException missing) {
                    return false;
                }
            });
            out.appendCodePoint(ok ? code : '?');
        });
        return out.toString();
    }

    private static List<String> wrap(String text, PDFont font, float width) throws IOException {
        List<String> out = new ArrayList<>();
        if (text.isEmpty()) {
            out.add("");
            return out;
        }
        StringBuilder line = new StringBuilder();
        for (String word : text.split(" ", -1)) {
            String candidate = line.isEmpty() ? word : line + " " + word;
            if (fits(candidate, font, width)) {
                line.setLength(0);
                line.append(candidate);
                continue;
            }
            if (!line.isEmpty()) out.add(line.toString());
            line.setLength(0);
            /* A word longer than the line (a link): cut it. */
            String rest = word;
            while (!rest.isEmpty() && !fits(rest, font, width)) {
                int cut = rest.length() - 1;
                while (cut > 1 && !fits(rest.substring(0, cut), font, width)) cut = Math.max(1, cut - Math.max(1, cut / 8));
                out.add(rest.substring(0, cut));
                rest = rest.substring(cut);
            }
            line.append(rest);
        }
        out.add(line.toString());
        return out;
    }

    private static boolean fits(String text, PDFont font, float width) throws IOException {
        return font.getStringWidth(text) / 1000 * SIZE <= width;
    }

    private static PDFont font(PDDocument document, String resource) throws IOException {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IOException("font missing");
            return PDType0Font.load(document, in, true);
        }
    }
}
