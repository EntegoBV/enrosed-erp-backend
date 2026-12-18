package be.enrosed.media.share;

import be.enrosed.catalog.application.PhotoRenditionService;
import be.enrosed.shared.BusinessRuleException;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.List;

/**
 * Photos of paper as one A4 PDF, as the web does for invoice photos (image-to-pdf.ts): an 18 pt margin, each photo
 * upright by its EXIF orientation, at most 2,480 px on its long side, JPEG 0.85. One photo is decoded at a time, and
 * never at more than 40 megapixels: a larger photo (a 48 MP camera, a panorama) is decoded at every 2nd or 3rd pixel,
 * and any photo at no more than about twice the size it is drawn at. Also the first pages of a long scan, so a 25 MB
 * PDF never goes to Claude whole.
 */
final class SharedPdf {
    private SharedPdf() {}

    private static final float MARGIN = 18f;
    private static final int MAX_SIDE = 2_480;
    /** A picture as Claude sees it: the web size. */
    static final int CLAUDE_SIDE = 1_600;
    private static final float QUALITY = 0.85f;
    private static final long MAX_PIXELS = 40_000_000L;
    static final String NOT_READABLE = "Een foto kon niet gelezen worden.";

    /** The pictures in their order, one page each. */
    static byte[] photos(List<byte[]> pictures) {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (byte[] bytes : pictures) {
                BufferedImage image = upright(bytes, MAX_SIDE);
                PDImageXObject jpeg = JPEGFactory.createFromImage(document, image, QUALITY);
                image.flush();
                PDPage page = new PDPage(PDRectangle.A4);
                document.addPage(page);
                float width = PDRectangle.A4.getWidth() - 2 * MARGIN;
                float height = PDRectangle.A4.getHeight() - 2 * MARGIN;
                float scale = Math.min(width / jpeg.getWidth(), height / jpeg.getHeight());
                float drawWidth = jpeg.getWidth() * scale;
                float drawHeight = jpeg.getHeight() * scale;
                try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                    content.drawImage(jpeg, MARGIN + (width - drawWidth) / 2, MARGIN + (height - drawHeight) / 2, drawWidth, drawHeight);
                }
            }
            document.save(out);
            return out.toByteArray();
        } catch (IOException failed) {
            throw new BusinessRuleException(NOT_READABLE);
        }
    }

    /**
     * A picture as it leaves for Claude: upright, at most 1,600 px on its long side, drawn anew as a JPEG. Only the
     * pixels go: no EXIF (no place, no time, no phone), whatever the original carried, and never the whole original
     * that the library's web copy keeps for a small or turned photo.
     */
    static byte[] forClaude(byte[] bytes) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            BufferedImage image = upright(bytes, CLAUDE_SIDE);
            javax.imageio.ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            try (javax.imageio.stream.ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
                writer.setOutput(stream);
                javax.imageio.ImageWriteParam param = writer.getDefaultWriteParam();
                param.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(QUALITY);
                writer.write(null, new javax.imageio.IIOImage(image, null, null), param);
            } finally {
                writer.dispose();
                image.flush();
            }
            return out.toByteArray();
        } catch (IOException failed) {
            throw new BusinessRuleException(NOT_READABLE);
        }
    }

    /** The first `most` pages of a PDF; the PDF itself when it has no more, or when it cannot be cut. */
    static byte[] firstPages(byte[] bytes, int most) {
        try (PDDocument source = Loader.loadPDF(bytes)) {
            int pages = source.getNumberOfPages();
            if (pages <= most) return bytes;
            for (int index = pages - 1; index >= most; index--) source.removePage(index);
            try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                source.save(out);
                return out.toByteArray();
            }
        } catch (IOException | RuntimeException unreadable) {
            return bytes;
        }
    }

    private static BufferedImage upright(byte[] bytes, int maxSide) throws IOException {
        BufferedImage decoded = decode(bytes, maxSide);
        BufferedImage turned = PhotoRenditionService.orient(decoded, PhotoRenditionService.jpegExifOrientation(bytes));
        int longSide = Math.max(turned.getWidth(), turned.getHeight());
        double factor = longSide > maxSide ? (double) maxSide / longSide : 1.0;
        int width = Math.max(1, (int) Math.round(turned.getWidth() * factor));
        int height = Math.max(1, (int) Math.round(turned.getHeight() * factor));
        /* Always redrawn on white RGB: a PNG with transparency or a grey scan becomes a plain JPEG page. */
        BufferedImage target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, width, height);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(turned, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        decoded.flush();
        turned.flush();
        return target;
    }

    /**
     * The first image of the bytes, read at every n-th pixel: n keeps it at most MAX_PIXELS and, when it is drawn
     * smaller anyway, its long side at least `maxSide`. Width and height come from the header first, so no larger
     * picture is ever held in memory.
     */
    private static BufferedImage decode(byte[] bytes, int maxSide) {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (input == null) throw new BusinessRuleException(NOT_READABLE);
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new BusinessRuleException(NOT_READABLE);
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                long width = reader.getWidth(0);
                long height = reader.getHeight(0);
                if (width <= 0 || height <= 0) throw new BusinessRuleException(NOT_READABLE);
                int forPixels = (int) Math.ceil(Math.sqrt((double) (width * height) / MAX_PIXELS));
                int forSide = (int) (Math.max(width, height) / maxSide);
                int step = Math.max(1, Math.max(forPixels, forSide));
                ImageReadParam param = reader.getDefaultReadParam();
                if (step > 1) param.setSourceSubsampling(step, step, 0, 0);
                BufferedImage image = reader.read(0, param);
                if (image == null) throw new BusinessRuleException(NOT_READABLE);
                return image;
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException unreadable) {
            if (unreadable instanceof BusinessRuleException refused) throw refused;
            throw new BusinessRuleException(NOT_READABLE);
        }
    }
}
