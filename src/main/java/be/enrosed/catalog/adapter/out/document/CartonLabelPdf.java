package be.enrosed.catalog.adapter.out.document;

import be.enrosed.catalog.application.Ean13Image;
import jakarta.enterprise.context.ApplicationScoped;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.util.Matrix;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * The sticker for the outer carton, for the supplier who prints and sticks it.
 *
 * SHEET is an A4 page per product: the carton drawn in 3D at its own proportions with the sticker
 * at its true size and place, and the same sticker at 100 % below to print. LABEL is the sticker
 * alone, one page of 100 x 80 mm each, for a label printer.
 *
 * Everything is vector and drawn in millimetres, straight onto the page: a barcode has to keep its
 * exact bar width, which an HTML layout or a scaled picture does not promise. English, because the
 * reader is the supplier. The sticker says only what stays true for every order (SKU, product,
 * code); what is in the carton stands on the sheet around it.
 */
@ApplicationScoped
public class CartonLabelPdf {

    public enum Format {
        SHEET, LABEL;

        public static Format parse(String value) {
            return value != null && value.strip().equalsIgnoreCase("LABEL") ? LABEL : SHEET;
        }
    }

    public record Label(String sku, String name, String colour, String ean13,
                        BigDecimal widthCm, BigDecimal depthCm, BigDecimal heightCm,
                        Integer piecesPerCarton, BigDecimal weightKg,
                        /** Cartons on the purchase order; null outside an order. */
                        Integer cartons) {
        boolean measured() {
            return positive(widthCm) && positive(depthCm) && positive(heightCm);
        }
    }

    private static final float MM = 72f / 25.4f;
    public static final float LABEL_W = 100;
    public static final float LABEL_H = 80;
    /** 200 % of the nominal 0.33 mm: within the 0.495-1.016 mm range for cartons scanned in a warehouse. */
    private static final float MODULE = 0.66f;
    private static final float BAR_H = 38;

    private static final Color INK = new Color(0x29, 0x25, 0x29);
    private static final Color MUTED = new Color(0x66, 0x5c, 0x5e);
    private static final Color ROSE = new Color(0x63, 0x25, 0x3e);
    private static final Color LINE = new Color(0xdd, 0xd6, 0xd8);
    private static final Color FRONT = new Color(0xd8, 0xb2, 0x86);
    private static final Color SIDE = new Color(0xbf, 0x95, 0x68);
    private static final Color TOP = new Color(0xe9, 0xcd, 0xa8);
    private static final Color EDGE = new Color(0x8f, 0x6a, 0x45);
    private static final Color TAPE = new Color(0xf3, 0xe2, 0xc6);

    private record Fonts(PDFont regular, PDFont bold) {}

    public byte[] render(List<Label> labels, Format format) {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Fonts fonts = new Fonts(font(document, "fonts/DejaVuSans.ttf"), font(document, "fonts/DejaVuSans-Bold.ttf"));
            for (Label label : labels) {
                PDPage page = new PDPage(format == Format.LABEL
                        ? new PDRectangle(LABEL_W * MM, LABEL_H * MM) : PDRectangle.A4);
                document.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(document, page)) {
                    /* From here on every coordinate is a millimetre. */
                    cs.transform(Matrix.getScaleInstance(MM, MM));
                    if (format == Format.LABEL) sticker(cs, fonts, label);
                    else sheet(cs, fonts, label);
                }
            }
            document.getDocumentInformation().setTitle("Outer carton labels");
            document.getDocumentInformation().setAuthor("Enrosed");
            document.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not build the carton labels", e);
        }
    }

    /* ---- the sticker, in its own 100 x 80 mm box ---- */

    private static void sticker(PDPageContentStream cs, Fonts fonts, Label label) throws IOException {
        fill(cs, Color.WHITE, 0, 0, LABEL_W, LABEL_H);
        float inner = LABEL_W - 12;
        float skuSize = fit(fonts.bold, label.sku(), 11, inner);
        centered(cs, fonts.bold, skuSize, Color.BLACK, label.sku(), LABEL_W / 2, 67);

        List<String> lines = wrap(fonts.regular, 3.3f, description(label), inner, 2);
        float y = 60.5f;
        for (String line : lines) {
            centered(cs, fonts.regular, 3.3f, Color.BLACK, line, LABEL_W / 2, y);
            y -= 4.3f;
        }

        String bits = Ean13Image.modules(label.ean13());
        float left = (LABEL_W - (11 + 95 + 7) * MODULE) / 2 + 11 * MODULE;
        float base = 13;
        cs.setNonStrokingColor(Color.BLACK);
        for (int i = 0; i < bits.length(); ) {
            if (bits.charAt(i) != '1') { i++; continue; }
            int run = i;
            while (run < bits.length() && bits.charAt(run) == '1') run++;
            boolean guard = i < 3 || (i >= 45 && i < 50) || i >= 92;
            float drop = guard ? 3 : 0;
            /* One rectangle per bar, whatever its width: no hairline between neighbouring modules. */
            cs.addRect(left + i * MODULE, base - drop, (run - i) * MODULE, BAR_H + drop);
            i = run;
        }
        cs.fill();
        String code = label.ean13();
        float digits = 4.7f;
        float textY = base - 4.4f;
        centered(cs, fonts.regular, digits, Color.BLACK, code.substring(0, 1), left - 6 * MODULE, textY);
        centered(cs, fonts.regular, digits, Color.BLACK, spaced(code.substring(1, 7)), left + 24 * MODULE, textY);
        centered(cs, fonts.regular, digits, Color.BLACK, spaced(code.substring(7)), left + 71 * MODULE, textY);
        centered(cs, fonts.bold, 2.6f, Color.BLACK, "OUTER CARTON", LABEL_W / 2, 3.6f);
    }

    private static String spaced(String digits) {
        return String.join(" ", digits.split(""));
    }

    private static String description(Label label) {
        String name = label.name() == null ? "" : label.name().strip();
        String colour = label.colour() == null ? "" : label.colour().strip();
        if (colour.isEmpty() || name.toLowerCase().contains(colour.toLowerCase())) return name;
        return name.isEmpty() ? colour : name + " · " + colour;
    }

    /* ---- the A4 sheet ---- */

    private static void sheet(PDPageContentStream cs, Fonts fonts, Label label) throws IOException {
        float margin = 15;
        text(cs, fonts.bold, 3.2f, ROSE, "ENROSED", margin, 280);
        right(cs, fonts.regular, 3.2f, MUTED, "Outer carton label", 195, 280);
        text(cs, fonts.bold, fit(fonts.bold, label.sku(), 9, 180), INK, label.sku(), margin, 268);
        float y = 261;
        for (String line : wrap(fonts.regular, 3.8f, description(label), 180, 2)) {
            text(cs, fonts.regular, 3.8f, MUTED, line, margin, y);
            y -= 5;
        }
        facts(cs, fonts, label, margin, 246);
        carton(cs, fonts, label);

        stroke(cs, LINE, 0.25f, margin, 116, 195, 116);
        text(cs, fonts.bold, 4, INK, "Print this label at 100 % (actual size)", margin, 108);
        text(cs, fonts.regular, 3, MUTED, "100 × 80 mm. Do not choose “fit to page”. Black on white, on adhesive paper.",
                margin, 103);
        cs.saveGraphicsState();
        cs.transform(Matrix.getTranslateInstance(margin, 18));
        sticker(cs, fonts, label);
        cs.setStrokingColor(MUTED);
        cs.setLineWidth(0.15f);
        cs.setLineDashPattern(new float[]{1.2f, 1.2f}, 0);
        cs.addRect(0, 0, LABEL_W, LABEL_H);
        cs.stroke();
        cs.restoreGraphicsState();

        float x = 124;
        text(cs, fonts.bold, 3.6f, INK, "How to apply", x, 94);
        String[] steps = {
                "One label on every carton, on a long side, as drawn.",
                "Keep it flat and upright, away from edges and corners.",
                "No tape, straps or wrinkles over the barcode.",
                "This code belongs to " + label.sku() + " only. Never use it on another colour or size.",
                "Scan one printed label before you print them all: it must read " + label.ean13() + "." };
        y = 87;
        for (int i = 0; i < steps.length; i++) {
            text(cs, fonts.bold, 3, ROSE, String.valueOf(i + 1), x, y);
            for (String line : wrap(fonts.regular, 3, steps[i], 66, 4)) {
                text(cs, fonts.regular, 3, INK, line, x + 5, y);
                y -= 4.2f;
            }
            y -= 2;
        }
        /* A ruler shows at once when a printer scaled the page. */
        stroke(cs, INK, 0.25f, x, 24, x + 50, 24);
        for (int mm = 0; mm <= 50; mm += 10) stroke(cs, INK, 0.25f, x + mm, 24, x + mm, 26);
        text(cs, fonts.regular, 2.6f, MUTED, "This line must measure 50 mm on paper.", x, 19.5f);
    }

    private static void facts(PDPageContentStream cs, Fonts fonts, Label label, float x, float y) throws IOException {
        List<String[]> facts = new ArrayList<>();
        facts.add(new String[]{"Carton barcode", label.ean13()});
        if (label.measured()) {
            facts.add(new String[]{"Carton W × D × H", number(label.widthCm()) + " × " + number(label.depthCm())
                    + " × " + number(label.heightCm()) + " cm"});
        }
        if (label.piecesPerCarton() != null) facts.add(new String[]{"Pieces per carton", label.piecesPerCarton().toString()});
        if (positive(label.weightKg())) facts.add(new String[]{"Gross weight", number(label.weightKg()) + " kg"});
        if (label.cartons() != null) facts.add(new String[]{"Labels needed", label.cartons().toString()});
        float step = 180f / facts.size();
        for (String[] fact : facts) {
            text(cs, fonts.regular, 2.7f, MUTED, fact[0], x, y);
            text(cs, fonts.bold, Math.min(3.5f, fit(fonts.bold, fact[1], 3.5f, step - 3)), INK, fact[1], x, y - 5);
            x += step;
        }
    }

    /* ---- the carton in 3D ---- */

    /**
     * A parallel projection from the front right, a little above. Each side of the box is then an
     * affine map of a flat drawing, so the sticker on it is the same vector drawing, not a picture.
     */
    private static void carton(PDPageContentStream cs, Fonts fonts, Label label) throws IOException {
        boolean measured = label.measured();
        float w = measured ? label.widthCm().floatValue() * 10 : 500;
        float d = measured ? label.depthCm().floatValue() * 10 : 400;
        float h = measured ? label.heightCm().floatValue() * 10 : 400;
        /* The long side faces the reader: that is where the sticker goes. */
        float front = Math.max(w, d);
        float depth = Math.min(w, d);

        double yaw = Math.toRadians(33);
        double pitch = Math.toRadians(22);
        float xx = (float) Math.cos(yaw);
        float xy = (float) (-Math.sin(yaw) * Math.sin(pitch));
        float yx = (float) Math.sin(yaw);
        float yy = (float) (Math.cos(yaw) * Math.sin(pitch));
        float zy = (float) Math.cos(pitch);

        float spanX = front * xx + depth * yx;
        float spanY = h * zy - front * xy + depth * yy;
        float scale = Math.min(120 / spanX, 94 / spanY);
        xx *= scale; xy *= scale; yx *= scale; yy *= scale; zy *= scale;
        spanX *= scale; spanY *= scale;
        float ox = 105 - spanX / 2;
        float oy = 180 - spanY / 2 - front * xy;

        /* Soft ground under the box. */
        polygon(cs, new Color(0xee, 0xea, 0xeb), null,
                ox - 5, oy - 1.5f, ox + front * xx + 1, oy + front * xy - 4,
                ox + spanX + 8, oy + front * xy + depth * yy - 1, ox + depth * yx + 3, oy + depth * yy + 1);

        Matrix frontFace = new Matrix(xx, xy, 0, zy, ox, oy);
        Matrix sideFace = new Matrix(yx, yy, 0, zy, ox + front * xx, oy + front * xy);
        Matrix topFace = new Matrix(xx, xy, yx, yy, ox, oy + h * zy);
        float tape = Math.min(50, depth * 0.2f);
        float tapeDrop = Math.min(70, h * 0.25f);

        face(cs, frontFace, FRONT, front, h, null);
        face(cs, sideFace, SIDE, depth, h, new float[]{depth / 2 - tape / 2, h - tapeDrop, tape, tapeDrop});
        face(cs, topFace, TOP, front, depth, new float[]{0, depth / 2 - tape / 2, front, tape});
        /* The seam of the flaps, on the tape. */
        cs.saveGraphicsState();
        cs.transform(topFace);
        stroke(cs, EDGE, 0.2f / scale, 0, depth / 2, front, depth / 2);
        cs.restoreGraphicsState();

        /* The sticker at its true size: right on the long side, 3 cm above the floor where there is room. */
        float sx = Math.max((front - LABEL_W) / 2, front - LABEL_W - Math.max(30, front * 0.14f));
        if (front < LABEL_W + 100) sx = (front - LABEL_W) / 2;
        float sy = h >= LABEL_H + 60 ? Math.max(32, (h - LABEL_H) * 0.42f) : Math.max(0, (h - LABEL_H) / 2);
        cs.saveGraphicsState();
        cs.transform(frontFace);
        cs.transform(Matrix.getTranslateInstance(sx, sy));
        sticker(cs, fonts, label);
        cs.setStrokingColor(EDGE);
        cs.setLineWidth(0.15f / scale);
        cs.addRect(0, 0, LABEL_W, LABEL_H);
        cs.stroke();
        cs.restoreGraphicsState();

        /* A line from the sticker to its name, left of the box. */
        float px = ox + sx * xx;
        float py = oy + sx * xy + (sy + LABEL_H / 2) * zy;
        float lx = ox - 7;
        stroke(cs, ROSE, 0.3f, px, py, lx, py);
        cs.setNonStrokingColor(ROSE);
        cs.addRect(px - 0.7f, py - 0.7f, 1.4f, 1.4f);
        cs.fill();
        right(cs, fonts.bold, 3.2f, ROSE, "Label here", lx - 1.5f, py + 0.4f);
        right(cs, fonts.regular, 2.6f, MUTED, "long side", lx - 1.5f, py - 3.6f);

        if (measured) {
            float frontCm = front / 10, depthCm = depth / 10;
            centered(cs, fonts.bold, 3.2f, INK, number(BigDecimal.valueOf(frontCm)) + " cm",
                    ox + front * xx / 2 - 6, oy + front * xy / 2 - 8);
            text(cs, fonts.bold, 3.2f, INK, number(BigDecimal.valueOf(depthCm)) + " cm",
                    ox + front * xx + depth * yx / 2 + 4, oy + front * xy + depth * yy / 2 - 6);
            text(cs, fonts.bold, 3.2f, INK, number(label.heightCm()) + " cm",
                    ox + spanX + 3, oy + front * xy + depth * yy + h * zy / 2);
        } else {
            centered(cs, fonts.regular, 3, MUTED, "Example carton: the size is not recorded yet", 105, 122);
        }
    }

    private static void face(PDPageContentStream cs, Matrix matrix, Color colour, float w, float h, float[] tape)
            throws IOException {
        cs.saveGraphicsState();
        cs.transform(matrix);
        fill(cs, colour, 0, 0, w, h);
        if (tape != null) fill(cs, TAPE, tape[0], tape[1], tape[2], tape[3]);
        cs.setStrokingColor(EDGE);
        cs.setLineWidth(w / 400);
        cs.setLineJoinStyle(1);
        cs.addRect(0, 0, w, h);
        cs.stroke();
        cs.restoreGraphicsState();
    }

    /* ---- small drawing helpers, all in millimetres ---- */

    private static void polygon(PDPageContentStream cs, Color fill, Color line, float... points) throws IOException {
        cs.moveTo(points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) cs.lineTo(points[i], points[i + 1]);
        cs.closePath();
        cs.setNonStrokingColor(fill);
        cs.fill();
    }

    private static void fill(PDPageContentStream cs, Color colour, float x, float y, float w, float h) throws IOException {
        cs.setNonStrokingColor(colour);
        cs.addRect(x, y, w, h);
        cs.fill();
    }

    private static void stroke(PDPageContentStream cs, Color colour, float width, float x1, float y1, float x2, float y2)
            throws IOException {
        cs.setStrokingColor(colour);
        cs.setLineWidth(width);
        cs.moveTo(x1, y1);
        cs.lineTo(x2, y2);
        cs.stroke();
    }

    private static void text(PDPageContentStream cs, PDFont font, float size, Color colour, String value, float x, float y)
            throws IOException {
        cs.beginText();
        cs.setNonStrokingColor(colour);
        cs.setFont(font, size);
        cs.newLineAtOffset(x, y);
        cs.showText(printable(font, value));
        cs.endText();
    }

    private static void centered(PDPageContentStream cs, PDFont font, float size, Color colour, String value, float x, float y)
            throws IOException {
        text(cs, font, size, colour, value, x - width(font, value, size) / 2, y);
    }

    private static void right(PDPageContentStream cs, PDFont font, float size, Color colour, String value, float x, float y)
            throws IOException {
        text(cs, font, size, colour, value, x - width(font, value, size), y);
    }

    private static float width(PDFont font, String value, float size) throws IOException {
        return font.getStringWidth(printable(font, value)) / 1000 * size;
    }

    private static float fit(PDFont font, String value, float size, float max) throws IOException {
        float wide = width(font, value, size);
        return wide <= max ? size : size * max / wide;
    }

    /** A character the typeface lacks becomes a space: a name typed in Chinese never blocks the print. */
    private static String printable(PDFont font, String value) {
        StringBuilder out = new StringBuilder();
        value.codePoints().forEach(point -> {
            String one = Character.isISOControl(point) ? " " : Character.toString(point);
            try {
                font.encode(one);
                out.append(one);
            } catch (IOException | IllegalArgumentException missing) {
                out.append(' ');
            }
        });
        return out.toString();
    }

    private static List<String> wrap(PDFont font, float size, String value, float max, int maxLines) throws IOException {
        List<String> lines = new ArrayList<>();
        String line = "";
        for (String word : value.strip().split("\\s+")) {
            String next = line.isEmpty() ? word : line + " " + word;
            if (!line.isEmpty() && width(font, next, size) > max) {
                lines.add(line);
                line = word;
            } else line = next;
        }
        if (!line.isEmpty()) lines.add(line);
        if (lines.size() <= maxLines) return lines;
        List<String> cut = new ArrayList<>(lines.subList(0, maxLines));
        cut.set(maxLines - 1, cut.get(maxLines - 1) + " …");
        return cut;
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    private static String number(BigDecimal value) {
        return value.setScale(1, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static PDFont font(PDDocument document, String resource) throws IOException {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("Lettertype " + resource + " zit niet in de jar");
            return PDType0Font.load(document, in);
        }
    }
}
