package be.enrosed.catalog.adapter.out.document;

import com.github.weisj.jsvg.SVGDocument;
import com.github.weisj.jsvg.parser.SVGLoader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/** The print master is shared by colours. Only local, bundled SVGs can be rendered. */
record CartonDrawing(byte[] svg) {
    static String modelForSku(String sku) {
        String variant = sku.strip().toLowerCase(Locale.ROOT);
        String model = variant.replaceFirst("-[a-z]{2}$", "");
        return switch (model) {
            case "fb-25" -> "fb";
            case "fbh-25", "fbh-40" -> variant.endsWith("-pd") ? "fbh-pd" : "fbh";
            case "fhh-25", "fhh-40" -> "fhh";
            case "dom-12x25-nb" -> "dom-12x25";
            default -> model;
        };
    }

    static CartonDrawing forSku(String sku) throws IOException {
        String name = modelForSku(sku);
        if (!name.matches("[a-z0-9-]{1,60}")) return new CartonDrawing(null);
        try (InputStream source = CartonDrawing.class.getResourceAsStream("/carton-art/" + name + ".svg")) {
            return new CartonDrawing(source == null ? null : source.readAllBytes());
        }
    }

    byte[] sketch(byte[] photo) throws IOException {
        if (svg == null) return photo == null ? null : trace(photo);
        SVGDocument drawing = new SVGLoader().load(new ByteArrayInputStream(svg));
        if (drawing == null) throw new IOException("Unreadable carton artwork");
        var size = drawing.size();
        double scale = 2100d / Math.max(size.width, size.height);
        BufferedImage canvas = new BufferedImage((int) Math.ceil(size.width * scale),
                (int) Math.ceil(size.height * scale), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = canvas.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.scale(scale, scale);
            drawing.render(null, g);
        } finally {
            g.dispose();
        }
        return png(canvas);
    }

    /** New models without a vector master get a proof from their own photo, never a different product. */
    private static byte[] trace(byte[] photo) throws IOException {
        BufferedImage source = ImageIO.read(new ByteArrayInputStream(photo));
        double scale = 620d / Math.max(source.getWidth(), source.getHeight());
        int w = Math.max(1, (int) Math.round(source.getWidth() * scale)) + 12;
        int h = Math.max(1, (int) Math.round(source.getHeight() * scale)) + 12;
        BufferedImage grey = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
        BufferedImage ink = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = grey.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(source, 6, 6, w - 12, h - 12, null);
        } finally {
            g.dispose();
        }
        // Smooth fine textures, then keep the strongest contours in solid black.
        var pixels = grey.getRaster();
        int[] values = new int[w * h];
        for (int y = 1; y < h - 1; y++) for (int x = 1; x < w - 1; x++) {
            int sum = 0;
            for (int j = y - 1; j <= y + 1; j++) for (int i = x - 1; i <= x + 1; i++)
                sum += pixels.getSample(i, j, 0);
            values[y * w + x] = sum / 9;
        }
        int count = 0;
        for (int y = 3; y < h - 3; y++) for (int x = 3; x < w - 3; x++) {
            int i = y * w + x;
            int dx = values[i + 2] - values[i - 2];
            int dy = values[i + 2 * w] - values[i - 2 * w];
            if (dx * dx + dy * dy > 54 * 54) {
                ink.setRGB(x, y, Color.BLACK.getRGB());
                count++;
            }
        }
        return count < 100 || count > w * h / 3 ? null : png(ink);
    }

    static byte[] png(BufferedImage image) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    /** A small, antialiased proof inside the guide. The ZIP retains the full transparent print master. */
    static PDImageXObject proof(PDDocument doc, byte[] png) throws IOException {
        if (png == null) return null;
        BufferedImage original = ImageIO.read(new ByteArrayInputStream(png));
        int w = original.getWidth(), h = original.getHeight();
        double scale = Math.min(1, 770d / Math.max(w, h));
        BufferedImage proof = new BufferedImage(Math.max(1, (int) (w * scale)),
                Math.max(1, (int) (h * scale)), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = proof.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(original, 0, 0, proof.getWidth(), proof.getHeight(), null);
        } finally {
            g.dispose();
        }
        return org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(doc, proof);
    }
}
