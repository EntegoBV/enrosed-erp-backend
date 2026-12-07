package be.enrosed.inbox.demo;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The files of the example mailbox, made on request from the file name: nothing is stored, nothing is fetched.
 * A PDF is a one-page document with a few lines of text, a picture a small drawn rose, anything else a short text.
 */
public final class DemoFiles {
    private DemoFiles() {}

    public static byte[] bytesFor(String fileName, String mimeType) {
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        String type = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
        if (name.endsWith(".pdf") || type.equals("application/pdf")) {
            return pdf(List.of("Enrosed - voorbeeldbestand", fileName == null ? "document.pdf" : fileName,
                    "Dit document hoort bij de voorbeeldmailbox van het ERP.", "Er staat geen echte informatie in."));
        }
        if (type.startsWith("image/") || name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".jpeg")) {
            return png();
        }
        return ("Voorbeeldbestand van de voorbeeldmailbox: " + (fileName == null ? "" : fileName) + "\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** A minimal valid PDF 1.4 (one page, Helvetica, a correct cross-reference table). */
    static byte[] pdf(List<String> lines) {
        StringBuilder content = new StringBuilder("BT /F1 16 Tf 60 760 Td 22 TL\n");
        for (int index = 0; index < lines.size(); index++) {
            if (index == 1) content.append("/F1 11 Tf\n");
            content.append('(').append(pdfText(lines.get(index))).append(") '\n");
        }
        content.append("ET\n");
        List<String> objects = new ArrayList<>();
        objects.add("<< /Type /Catalog /Pages 2 0 R >>");
        objects.add("<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
        objects.add("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>");
        objects.add("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>");
        byte[] stream = content.toString().getBytes(StandardCharsets.ISO_8859_1);
        objects.add("<< /Length " + stream.length + " >>\nstream\n" + content + "endstream");
        StringBuilder pdf = new StringBuilder("%PDF-1.4\n");
        List<Integer> offsets = new ArrayList<>();
        for (int index = 0; index < objects.size(); index++) {
            offsets.add(pdf.toString().getBytes(StandardCharsets.ISO_8859_1).length);
            pdf.append(index + 1).append(" 0 obj\n").append(objects.get(index)).append("\nendobj\n");
        }
        int xref = pdf.toString().getBytes(StandardCharsets.ISO_8859_1).length;
        pdf.append("xref\n0 ").append(objects.size() + 1).append("\n0000000000 65535 f \n");
        for (int offset : offsets) pdf.append(String.format("%010d 00000 n \n", offset));
        pdf.append("trailer\n<< /Size ").append(objects.size() + 1).append(" /Root 1 0 R >>\nstartxref\n")
                .append(xref).append("\n%%EOF\n");
        return pdf.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static String pdfText(String value) {
        StringBuilder out = new StringBuilder();
        for (char c : value.toCharArray()) {
            if (c == '(' || c == ')' || c == '\\') out.append('\\').append(c);
            else if (c < 256) out.append(c);
            else out.append('?');
        }
        return out.toString();
    }

    /** A 480 x 320 picture: a pink rose in a dome on a calm background. */
    static byte[] png() {
        BufferedImage image = new BufferedImage(480, 320, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setColor(new Color(0xF6, 0xF1, 0xEC));
            g.fillRect(0, 0, 480, 320);
            g.setColor(new Color(0xDD, 0xE6, 0xEE));
            g.fillRoundRect(170, 50, 140, 210, 120, 120);
            g.setColor(new Color(0x4F, 0x7A, 0x4A));
            g.fillRect(236, 150, 8, 100);
            g.setColor(new Color(0xE0, 0x6C, 0x8C));
            g.fillOval(200, 90, 80, 72);
            g.setColor(new Color(0xC2, 0x4D, 0x70));
            g.fillOval(218, 104, 44, 40);
            g.setColor(new Color(0x6B, 0x4E, 0x3D));
            /* Shapes only: text would need system fonts, which a slim container may not have. */
            g.fillRect(160, 250, 160, 22);
        } finally {
            g.dispose();
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        } catch (IOException impossible) {
            return new byte[0];
        }
    }
}
