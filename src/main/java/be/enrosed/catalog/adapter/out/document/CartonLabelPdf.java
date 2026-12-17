package be.enrosed.catalog.adapter.out.document;

import be.enrosed.catalog.adapter.out.storage.CartonArtworkStore;
import be.enrosed.catalog.application.Ean13Image;
import be.enrosed.catalog.application.PhotoRenditionService;
import be.enrosed.catalog.domain.Packaging;
import be.enrosed.shared.Language;
import be.enrosed.shared.UnitNames;
import jakarta.enterprise.context.ApplicationScoped;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.util.Matrix;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Two A4 pages per article, a dedicated 100 x 80 mm vector label, or a ZIP of standalone supplier assets.
 * The sticker is independent of the order. The guide carries the current contents and quantities.
 */
@ApplicationScoped
public class CartonLabelPdf {

    public enum Format {
        SHEET, LABEL, ZIP;

        public static Format parse(String value) {
            if (value == null) return SHEET;
            if (value.strip().equalsIgnoreCase("ZIP")) return ZIP;
            return value.strip().equalsIgnoreCase("LABEL") ? LABEL : SHEET;
        }
    }

    public record Label(String sku, String name, String colour, String ean13,
                        BigDecimal widthCm, BigDecimal depthCm, BigDecimal heightCm,
                        Integer piecesPerCarton, BigDecimal weightKg,
                        /** Cartons on the purchase order; null outside an order. */
                        Integer cartons, long productId, String photoKey, Packaging packaging) {
        // The approved sleeve print follows the photographed 5 × 2 tray. The commercial
        // display count in the catalogue is independent of this artwork.
        boolean sleevedStem() {
            return isSleevedStem(sku);
        }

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

    private final CartonArtworkStore artwork;
    private final PdfImageEncoder encoder;

    public CartonLabelPdf(CartonArtworkStore artwork, PdfImageEncoder encoder) {
        this.artwork = artwork;
        this.encoder = encoder;
    }

    private record PrintAssets(CartonArtworkStore.Assets images, CartonDrawing drawing) {}

    /** Use the same clearances in the physical SVG, the guide and the 3D view. */
    private static float printWidth(float depth) { return depth * .78f; }
    private static float tapeDrop(float height) { return Math.min(70, height * .25f); }
    private static float printHeight(float height) { return height * .86f - tapeDrop(height); }

    private record PrintSize(String width, String height) {}

    private PrintSize size(Label label, CartonArtworkStore.Assets assets) {
        if (!label.measured() || assets.sketchPng() == null) return null;
        var pixels = encoder.inspect(assets.sketchPng());
        float depth = label.widthCm().min(label.depthCm()).floatValue() * 10;
        float height = label.heightCm().floatValue() * 10;
        float scale = Math.min(printWidth(depth) / pixels.width(), printHeight(height) / pixels.height());
        return new PrintSize(number(BigDecimal.valueOf(scale * pixels.width())),
                number(BigDecimal.valueOf(scale * pixels.height())));
    }

    private static PrintSize logoSize(Label label) {
        var front = CartonFront.layout(label);
        if (!label.measured() || front.logoWidth() <= 0) return null;
        return new PrintSize(number(BigDecimal.valueOf(front.logoWidth())),
                number(BigDecimal.valueOf(front.logoHeight())));
    }

    private static byte[] printSvg(byte[] source, PrintSize size) {
        if (source == null || size == null) return source;
        // The bundled masters have a fixed viewBox. Change only the physical size on the root element.
        return new String(source, StandardCharsets.UTF_8)
                .replaceFirst("width=\"[0-9]+\"", "width=\"" + size.width + "mm\"")
                .replaceFirst("height=\"[0-9]+\"", "height=\"" + size.height + "mm\"")
                .getBytes(StandardCharsets.UTF_8);
    }

    public byte[] render(List<Label> labels, Format format, Function<String, InputStream> photos) {
        try {
            if (format == Format.ZIP) return archive(labels, photos);
            return pdf(labels, format == Format.LABEL ? null : label -> images(label, photos));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not build the carton labels", e);
        }
    }

    @FunctionalInterface
    private interface LoadAssets {
        PrintAssets load(Label label) throws IOException;
    }

    /** Only artwork inputs belong here. A different order always gets fresh quantities on the guide. */
    private PrintAssets images(Label label, Function<String, InputStream> photos) throws IOException {
        var drawing = CartonDrawing.forSku(label.sku());
        String key = String.join("\0", "carton-v3", CartonFront.LOGO_DIGEST, label.sku(), description(label), label.ean13(),
                String.valueOf(label.widthCm()), String.valueOf(label.depthCm()), String.valueOf(label.heightCm()),
                label.photoKey() == null ? "" : label.photoKey(),
                drawing.svg() == null ? "" : PhotoRenditionService.sha256(drawing.svg()));
        String fingerprint = PhotoRenditionService.sha256(key.getBytes(StandardCharsets.UTF_8));
        var stored = artwork.find(label.productId(), fingerprint);
        if (stored != null) return new PrintAssets(stored, drawing);

        byte[] photo = null;
        if (label.photoKey() != null) {
            try (InputStream source = photos.apply(label.photoKey())) {
                if (source != null) photo = encoder.cartonPhoto(source.readAllBytes());
            }
        }
        byte[] sketch = drawing.sketch(photo);
        var assets = new CartonArtworkStore.Assets(boxPng(label, sketch), photo, sketch);
        // Retry a transiently inaccessible photo on the next download.
        if (label.photoKey() == null || photo != null) artwork.save(label.productId(), fingerprint, assets);
        return new PrintAssets(assets, drawing);
    }

    private byte[] archive(List<Label> labels, Function<String, InputStream> photos) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.setLevel(1);
            for (Label label : labels) {
                PrintAssets print = images(label, photos);
                var assets = print.images();
                String sku = label.sku().replaceAll("[^A-Za-z0-9_-]+", "-");
                sku = sku.substring(0, Math.min(64, sku.length()));
                String base = sku + "-" + label.ean13() + "/" + sku;
                entry(zip, base + "-guide.pdf", pdf(List.of(label), ignored -> print));
                entry(zip, base + "-label-100x80mm.pdf", pdf(List.of(label), null));
                entry(zip, base + "-carton.png", assets.boxPng());
                entry(zip, base + "-front-logo.svg", printSvg(CartonFront.LOGO.svg(), logoSize(label)));
                entry(zip, base + "-front-logo.png", CartonFront.LOGO_PNG);
                entry(zip, base + "-side-panel.png", assets.sketchPng());
                entry(zip, base + "-side-panel.svg", printSvg(print.drawing().svg(), size(label, assets)));
                entry(zip, base + "-photo.jpg", assets.photoJpeg());
            }
        }
        return out.toByteArray();
    }

    private static void entry(ZipOutputStream zip, String path, byte[] bytes) throws IOException {
        if (bytes == null) return;
        zip.putNextEntry(new ZipEntry(path));
        zip.write(bytes);
        zip.closeEntry();
    }

    private byte[] pdf(List<Label> labels, LoadAssets load) throws IOException {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Fonts fonts = fonts(doc, true);
            PDImageXObject logo = load == null ? null : wordmark(doc);
            PDImageXObject frontLogo = load == null ? null : CartonDrawing.proof(doc, CartonFront.LOGO_PNG);
            for (Label label : labels) {
                if (load == null) {
                    try (var cs = page(doc, new PDRectangle(LABEL_W * MM, LABEL_H * MM))) {
                        sticker(cs, fonts, label);
                    }
                    continue;
                }
                PrintAssets print = load.load(label);
                var assets = print.images();
                var sketch = CartonDrawing.proof(doc, assets.sketchPng());
                var box = PDImageXObject.createFromByteArray(doc, assets.boxPng(), "Carton");
                var photo = assets.photoJpeg() == null ? null : JPEGFactory.createFromByteArray(doc, assets.photoJpeg());
                try (var cs = page(doc, PDRectangle.A4)) {
                    header(cs, fonts, label, logo, "OUTER CARTON    /    PLACEMENT     1   OF   2");
                    placement(cs, fonts, label, box, sketch, print.drawing().svg() == null);
                }
                try (var cs = page(doc, PDRectangle.A4)) {
                    header(cs, fonts, label, logo, "OUTER CARTON    /    ARTWORK     2   OF   2");
                    originals(cs, fonts, label, photo, sketch, size(label, assets), frontLogo);
                }
            }
            doc.getDocumentInformation().setTitle(load == null ? "Outer carton labels" : "Outer carton artwork");
            doc.getDocumentInformation().setAuthor("Enrosed");
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static Fonts fonts(PDDocument doc, boolean subset) throws IOException {
        return new Fonts(font(doc, "fonts/DejaVuSans.ttf", subset), font(doc, "fonts/DejaVuSans-Bold.ttf", subset));
    }

    private static PDPageContentStream page(PDDocument doc, PDRectangle size) throws IOException {
        PDPage page = new PDPage(size);
        doc.addPage(page);
        var cs = new PDPageContentStream(doc, page);
        cs.transform(Matrix.getScaleInstance(MM, MM));
        return cs;
    }

    /** The same clean PNG goes to the artwork store, the placement guide and the ZIP. */
    private static byte[] boxPng(Label label, byte[] sketch) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            var ink = CartonDrawing.proof(doc, sketch);
            try (var cs = page(doc, new PDRectangle(160 * MM, 116 * MM))) {
                // The preview is rasterised before save, so it needs embedded fonts immediately.
                carton(cs, fonts(doc, false), label, ink, CartonDrawing.proof(doc, CartonFront.LOGO_PNG));
            }
            return CartonDrawing.png(new PDFRenderer(doc).renderImageWithDPI(0, 254, ImageType.RGB));
        }
    }

    /* ---- the sticker, in its own 100 x 80 mm box ---- */

    private static void sticker(PDPageContentStream cs, Fonts fonts, Label label) throws IOException {
        fill(cs, Color.WHITE, 0, 0, LABEL_W, LABEL_H);
        float inner = LABEL_W - 12;
        float skuSize = fit(fonts.bold, label.sku(), 11, inner);
        centered(cs, fonts.bold, skuSize, Color.BLACK, label.sku(), LABEL_W / 2, 67);

        List<String> lines = wrapDescription(fonts.regular, 3.3f, label, inner);
        float y = 60.5f;
        for (String line : lines) {
            centered(cs, fonts.regular, fit(fonts.regular, line, 3.3f, inner), Color.BLACK, line, LABEL_W / 2, y);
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

    public static boolean isSleevedStem(String sku) {
        return sku != null && "stem-slv".equals(CartonDrawing.modelForSku(sku));
    }

    public static String artworkName(String sku, String name) {
        if (name == null || !isSleevedStem(sku)) return name;
        return name.replaceFirst("(?i)\\s*[-–·]?\\s*\\bdisplay of \\d+\\b", "").strip();
    }

    private static String description(Label label) {
        String name = label.name() == null ? "" : artworkName(label.sku(), label.name().strip());
        String colour = label.colour() == null ? "" : label.colour().strip();
        if (colour.isEmpty() || name.toLowerCase().contains(colour.toLowerCase())) return name;
        return name.isEmpty() ? colour : name + " · " + colour;
    }

    /** The colour is essential for cartons that share the same drawing, even with a long product name. */
    private static List<String> wrapDescription(PDFont font, float size, Label label, float max) throws IOException {
        var lines = wrap(font, size, description(label), max, 2);
        String colour = label.colour();
        if (lines.size() == 2 && lines.getLast().endsWith(" …") && colour != null && !colour.isBlank()
                && !String.join(" ", lines).toLowerCase(java.util.Locale.ROOT)
                        .contains(colour.strip().toLowerCase(java.util.Locale.ROOT))) {
            lines.set(1, lines.getLast() + " · " + colour.strip());
        }
        return lines;
    }

    /* ---- two consecutive A4 pages per article ---- */

    /** Reuse one black rose wordmark on every page of the guide. The label itself stays unchanged. */
    private static PDImageXObject wordmark(PDDocument doc) throws IOException {
        try (InputStream source = CartonLabelPdf.class.getResourceAsStream("/seed-images/logo.png")) {
            if (source == null) throw new IOException("Missing Enrosed wordmark");
            return CartonDrawing.proof(doc, source.readAllBytes());
        }
    }

    private static void header(PDPageContentStream cs, Fonts f, Label label, PDImageXObject logo, String title)
            throws IOException {
        contain(cs, logo, 15, 279, 31, 5.3f);
        right(cs, f.bold, 3, ROSE, title, 195, 280);
        stroke(cs, ROSE, 0.4f, 15, 275, 195, 275);
        text(cs, f.bold, fit(f.bold, label.sku(), 8.3f, 180), INK, label.sku(), 15, 263);
        float y = 256;
        for (String line : wrapDescription(f.regular, 3.7f, label, 180)) {
            text(cs, f.regular, fit(f.regular, line, 3.7f, 180), MUTED, line, 15, y);
            y -= 4.7f;
        }
    }

    private static void footer(PDPageContentStream cs, Fonts f, Label label, String note) throws IOException {
        stroke(cs, LINE, .25f, 15, 20, 195, 20);
        text(cs, f.regular, fit(f.regular, note, 2.85f, 140), MUTED, note, 15, 13);
        right(cs, f.bold, 3, INK, label.ean13(), 195, 13);
    }

    private static void placement(PDPageContentStream cs, Fonts f, Label label, PDImageXObject box,
                                  PDImageXObject sketch, boolean traced) throws IOException {
        facts(cs, f, label, 15, 242);
        stroke(cs, LINE, .25f, 15, 231, 195, 231);
        boolean withContents = displayContents(cs, f, label);
        contain(cs, box, 24, 112, 162, withContents ? 108 : 115);
        if (!label.measured()) {
            centered(cs, f.bold, 3.1f, ROSE, "Example only. Confirm the carton dimensions before printing.", 105, 107);
        } else if (!fitsSticker(label) || CartonFront.layout(label).logoWidth() <= 0) {
            centered(cs, f.bold, 3.1f, ROSE, "Confirm logo and label placement before printing. Space is limited.", 105, 107);
        }
        stroke(cs, LINE, .25f, 15, 102, 195, 102);
        text(cs, f.bold, 3, ROSE, "01    FRONT  /  LONG SIDE", 15, 93);
        text(cs, f.bold, 3, ROSE, "02    LEFT END", 94, 93);
        text(cs, f.bold, 3, ROSE, "03    RIGHT END", 149, 93);

        text(cs, f.bold, 4.2f, INK, "Logo and one label", 15, 82);
        paragraph(cs, f, "Centre the black logo on the front. Apply one 100 × 80 mm label at the bottom right, clear of folds.",
                15, 74, 67, 3.25f, 5);
        paragraph(cs, f, "Check the SKU and colour. Keep tape and straps off the barcode. Scan the first printed label.",
                15, 49, 67, 3.25f, 5);
        panel(cs, label, sketch, 117, 67);
        panel(cs, label, sketch, 172, 67);
        if (sketch != null) {
            text(cs, f.bold, 3.65f, INK, "Same black print on both ends", 94, 39);
            paragraph(cs, f, "Print directly on the carton in black ink only. Centre below the tape. Keep both drawings upright.",
                    94, 32, 101, 3.1f, 4.5f);
        } else {
            text(cs, f.bold, 3.6f, ROSE, "Side artwork unavailable", 94, 39);
            text(cs, f.regular, 3.1f, INK, "Confirm the drawing before printing either end.", 94, 32);
        }
        footer(cs, f, label, traced && sketch != null ? "Photo trace. Approve the drawing before printing."
                : "Placement guide only. See the next page for the artwork and actual-size label.");
    }

    private static void originals(PDPageContentStream cs, Fonts f, Label label,
                                  PDImageXObject photo, PDImageXObject sketch, PrintSize size,
                                  PDImageXObject frontLogo) throws IOException {
        stroke(cs, LINE, .25f, 15, 246, 195, 246);
        text(cs, f.bold, 3.15f, ROSE, "PRODUCT PHOTO", 15, 237);
        text(cs, f.bold, 3.15f, ROSE, "SIDE PANEL ARTWORK", 111, 237);
        if (photo != null) contain(cs, photo, 16, 149, 82, 79);
        else centered(cs, f.regular, 3.4f, MUTED, "No photo for this colour", 57, 187);
        if (sketch != null) contain(cs, sketch, 112, 149, 82, 79);
        else centered(cs, f.regular, 3.4f, MUTED, "Drawing unavailable", 153, 187);
        text(cs, f.regular, 3.05f, MUTED, label.packaging().soldAsDisplay()
                ? "Colour reference only. See artwork for layout." : "Reference only", 15, 139);
        if (sketch != null) {
            String dimensions = size == null ? "Confirm size" : size.width + " × " + size.height + " mm";
            String spec = "Both ends  /  Black ink  /  " + dimensions;
            text(cs, f.regular, fit(f.regular, spec, 3.05f, 84), MUTED, spec, 111, 139);
        }
        stroke(cs, LINE, .25f, 15, 132, 195, 132);

        printBlock(cs, f, label, frontLogo);
        footer(cs, f, label, "Use the separate artwork files in the ZIP for production.");
    }

    private static boolean displayContents(PDPageContentStream cs, Fonts f, Label label) throws IOException {
        // For sales by display the carton quantity counts displays, not individual flowers.
        var pack = label.packaging();
        boolean showContents = pack.soldAsDisplay() && label.piecesPerCarton() != null
                && pack.piecesPerUnit() != null && pack.piecesPerUnit() > 0;
        if (label.sleevedStem()) {
            centered(cs, f.bold, 3.65f, ROSE, "Display artwork  /  5 roses across, 2 rows deep", 105, 223);
        } else if (showContents) {
            int displays = label.piecesPerCarton();
            int pieces = pack.piecesPerUnit();
            String contents = displays + (displays == 1 ? " display" : " displays") + " × "
                    + UnitNames.count(pack.unitKey(), pieces, Language.EN) + " per display = "
                    + UnitNames.count(pack.unitKey(), (long) displays * pieces, Language.EN) + " per carton";
            centered(cs, f.bold, fit(f.bold, contents, 3.65f, 177), ROSE, contents, 105, 223);
        }
        return label.sleevedStem() || showContents;
    }

    private static void printBlock(PDPageContentStream cs, Fonts f, Label label, PDImageXObject frontLogo)
            throws IOException {
        text(cs, f.bold, 3.15f, ROSE, "OUTER CARTON LABEL", 15, 123);
        right(cs, f.bold, 3.15f, INK, "100 × 80 mm", 115, 123);
        cs.saveGraphicsState();
        cs.transform(Matrix.getTranslateInstance(15, 34));
        sticker(cs, f, label);
        cs.setStrokingColor(MUTED);
        cs.setLineWidth(.15f);
        cs.setLineDashPattern(new float[]{1.2f, 1.2f}, 0);
        cs.addRect(0, 0, LABEL_W, LABEL_H);
        cs.stroke();
        cs.restoreGraphicsState();

        text(cs, f.bold, 3.15f, ROSE, "FRONT LOGO", 125, 123);
        contain(cs, frontLogo, 125, 98, 70, 18);
        PrintSize logo = logoSize(label);
        String logoSpec = "Black ink  /  " + (logo == null ? "Confirm size" : logo.width + " × " + logo.height + " mm");
        text(cs, f.regular, fit(f.regular, logoSpec, 3.05f, 70), MUTED, logoSpec, 125, 92);
        stroke(cs, LINE, .25f, 125, 86, 195, 86);
        text(cs, f.bold, 3.7f, INK, "Print label at 100%", 125, 78);
        paragraph(cs, f, "Use white adhesive paper. Choose actual size and turn off “fit to page”. Cut along the dashed line.",
                125, 71, 70, 3.05f, 4.5f);
        text(cs, f.bold, 3.05f, INK, "Scan to check  " + label.ean13(), 125, 51);
        stroke(cs, INK, .28f, 125, 40, 175, 40);
        for (int mm = 0; mm <= 50; mm += 10) stroke(cs, INK, .28f, 125 + mm, 40, 125 + mm, 43);
        text(cs, f.regular, 2.85f, MUTED, "This line must measure 50 mm.", 125, 34);
    }

    /** Page indices come from the laid-out purchase order, so its footer and page count include these sheets. */
    public record AgreementPage(int index, String reference, Label label) {}

    public void drawAgreements(PDDocument doc, List<AgreementPage> pages, Function<String, InputStream> photos)
            throws IOException {
        Fonts fonts = fonts(doc, true);
        var wordmark = wordmark(doc);
        var frontLogo = CartonDrawing.proof(doc, CartonFront.LOGO_PNG);
        for (var page : pages) {
            var label = page.label();
            var print = images(label, photos);
            var assets = print.images();
            try (var cs = new PDPageContentStream(doc, doc.getPage(page.index()),
                    PDPageContentStream.AppendMode.APPEND, true, true)) {
                cs.transform(Matrix.getScaleInstance(MM, MM));
                header(cs, fonts, label, wordmark, "CARTON AGREEMENT    /    " + page.reference());
                facts(cs, fonts, label, 15, 242);
                stroke(cs, LINE, .25f, 15, 231, 195, 231);
                displayContents(cs, fonts, label);
                var box = PDImageXObject.createFromByteArray(doc, assets.boxPng(), "Carton");
                var sketch = CartonDrawing.proof(doc, assets.sketchPng());
                contain(cs, box, 12, 134, 112, 82);
                text(cs, fonts.bold, 3.15f, ROSE, "BOTH SHORT SIDES", 127, 210);
                if (sketch != null) {
                    contain(cs, sketch, 127, 151, 68, 54);
                    var size = size(label, assets);
                    String dimensions = size == null ? "Confirm size" : size.width + " × " + size.height + " mm";
                    String spec = "Black ink  /  " + dimensions;
                    text(cs, fonts.regular, fit(fonts.regular, spec, 3.05f, 68), MUTED, spec, 127, 145);
                } else {
                    text(cs, fonts.bold, 3.3f, ROSE, "Drawing pending", 127, 177);
                }

                text(cs, fonts.bold, 3.05f, INK, "Front", 15, 128);
                text(cs, fonts.regular, 3.05f, INK, "Centre the logo. Place one label at the bottom right, clear of folds and tape.", 35, 128);
                text(cs, fonts.bold, 3.05f, INK, "Ends", 15, 122);
                text(cs, fonts.regular, 3.05f, INK, "Print the same upright drawing on both short sides, centred below the tape.", 35, 122);
                stroke(cs, LINE, .25f, 15, 119, 195, 119);
                // The shared print block is translated only. Never scale the physical sticker.
                cs.saveGraphicsState();
                cs.transform(Matrix.getTranslateInstance(0, -9));
                printBlock(cs, fonts, label, frontLogo);
                cs.restoreGraphicsState();

                String note = !label.measured() || !fitsSticker(label) || CartonFront.layout(label).logoWidth() <= 0
                        ? "Example only. Confirm dimensions and placement with ENROSED before printing."
                        : sketch == null || print.drawing().svg() == null
                        ? "Confirm the side drawing with ENROSED before printing."
                        : "Use the supplied artwork for this SKU and colour only.";
                text(cs, fonts.bold, fit(fonts.bold, note, 2.85f, 179), ROSE, note, 15, 18);
            }
        }
    }

    private static void paragraph(PDPageContentStream cs, Fonts f, String value, float x, float y, float w,
                                  float size, float leading) throws IOException {
        for (String line : wrap(f.regular, size, value, w, 5)) {
            text(cs, f.regular, size, INK, line, x, y);
            y -= leading;
        }
    }

    private static void contain(PDPageContentStream cs, PDImageXObject image, float x, float y, float w, float h)
            throws IOException {
        float scale = Math.min(w / image.getWidth(), h / image.getHeight());
        float width = image.getWidth() * scale, height = image.getHeight() * scale;
        cs.drawImage(image, x + (w - width) / 2, y + (h - height) / 2, width, height);
    }

    private static boolean fitsSticker(Label label) {
        return !label.measured() || (Math.max(label.widthCm().floatValue(), label.depthCm().floatValue()) * 10 >= LABEL_W
                && label.heightCm().floatValue() * 10 >= LABEL_H);
    }

    private static void panel(PDPageContentStream cs, Label label, PDImageXObject sketch, float x, float y)
            throws IOException {
        float w = label.measured() ? Math.min(label.widthCm().floatValue(), label.depthCm().floatValue()) * 10 : 400;
        float h = label.measured() ? label.heightCm().floatValue() * 10 : 400;
        float scale = Math.min(46 / w, 38 / h);
        Matrix matrix = new Matrix(scale, 0, 0, scale, x - scale * w / 2, y - scale * h / 2);
        endPanel(cs, matrix, FRONT, w, h, sketch);
    }

    private static void endPanel(PDPageContentStream cs, Matrix matrix, Color colour, float depth, float height,
                                 PDImageXObject sketch) throws IOException {
        float tape = Math.min(50, depth * .2f), drop = tapeDrop(height);
        face(cs, matrix, colour, depth, height, new float[]{(depth - tape) / 2, height - drop, tape, drop});
        if (sketch == null) return;
        cs.saveGraphicsState();
        cs.transform(matrix);
        contain(cs, sketch, depth * .11f, height * .09f, printWidth(depth), printHeight(height));
        cs.restoreGraphicsState();
    }

    private static void facts(PDPageContentStream cs, Fonts fonts, Label label, float x, float y) throws IOException {
        List<String[]> facts = new ArrayList<>();
        facts.add(new String[]{"Carton barcode", label.ean13()});
        if (label.measured()) {
            facts.add(new String[]{"Carton W × D × H", number(label.widthCm()) + " × " + number(label.depthCm())
                    + " × " + number(label.heightCm()) + " cm"});
        }
        if (label.piecesPerCarton() != null) {
            String units = label.packaging().soldAsDisplay() ? "Displays per carton" : "Pieces per carton";
            facts.add(new String[]{units, label.piecesPerCarton().toString()});
        }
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
    private static void carton(PDPageContentStream cs, Fonts fonts, Label label, PDImageXObject sketch,
                               PDImageXObject logo) throws IOException {
        boolean measured = label.measured();
        float w = measured ? label.widthCm().floatValue() * 10 : 500;
        float d = measured ? label.depthCm().floatValue() * 10 : 400;
        float h = measured ? label.heightCm().floatValue() * 10 : 400;
        /* The long side faces the reader: that is where the sticker goes. */
        float front = Math.max(w, d);
        float depth = Math.min(w, d);

        double yaw = Math.toRadians(39);
        double pitch = Math.toRadians(20);
        float xx = (float) Math.cos(yaw);
        float xy = (float) (-Math.sin(yaw) * Math.sin(pitch));
        float yx = (float) Math.sin(yaw);
        float yy = (float) (Math.cos(yaw) * Math.sin(pitch));
        float zy = (float) Math.cos(pitch);

        float spanX = front * xx + depth * yx;
        float spanY = h * zy - front * xy + depth * yy;
        float scale = Math.min(144 / spanX, 106 / spanY);
        xx *= scale; xy *= scale; yx *= scale; yy *= scale; zy *= scale;
        spanX *= scale; spanY *= scale;
        float ox = 80 - spanX / 2;
        float oy = 59 - spanY / 2 - front * xy;

        /* Soft ground under the box. */
        polygon(cs, new Color(0xee, 0xea, 0xeb),
                ox - 5, oy - 1.5f, ox + front * xx + 1, oy + front * xy - 4,
                ox + spanX + 8, oy + front * xy + depth * yy - 1, ox + depth * yx + 3, oy + depth * yy + 1);

        Matrix frontFace = new Matrix(xx, xy, 0, zy, ox, oy);
        Matrix sideFace = new Matrix(yx, yy, 0, zy, ox + front * xx, oy + front * xy);
        Matrix topFace = new Matrix(xx, xy, yx, yy, ox, oy + h * zy);
        float tape = Math.min(50, depth * 0.2f);

        face(cs, frontFace, FRONT, front, h, null);
        endPanel(cs, sideFace, SIDE, depth, h, sketch);
        face(cs, topFace, TOP, front, depth, new float[]{0, depth / 2 - tape / 2, front, tape});
        /* The seam of the flaps, on the tape. */
        cs.saveGraphicsState();
        cs.transform(topFace);
        stroke(cs, EDGE, 0.2f / scale, 0, depth / 2, front, depth / 2);
        cs.restoreGraphicsState();

        var layout = CartonFront.layout(label);
        cs.saveGraphicsState();
        cs.transform(frontFace);
        if (layout.logoWidth() > 0) {
            cs.drawImage(logo, layout.logoX(), layout.logoY(), layout.logoWidth(), layout.logoHeight());
        }
        if (!fitsSticker(label)) {
            cs.restoreGraphicsState();
            return;
        }
        cs.transform(Matrix.getTranslateInstance(layout.labelX(), layout.labelY()));
        sticker(cs, fonts, label);
        cs.setStrokingColor(EDGE);
        cs.setLineWidth(0.15f / scale);
        cs.addRect(0, 0, LABEL_W, LABEL_H);
        cs.stroke();
        cs.restoreGraphicsState();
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

    private static void polygon(PDPageContentStream cs, Color fill, float... points) throws IOException {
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

    private static PDFont font(PDDocument document, String resource, boolean subset) throws IOException {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("Lettertype " + resource + " zit niet in de jar");
            return PDType0Font.load(document, in, subset);
        }
    }
}
