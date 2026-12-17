package be.enrosed.catalog.application;

import be.enrosed.catalog.application.PhotoUploadPolicy.InvalidPhotoException;
import be.enrosed.catalog.application.PhotoUploadPolicy.ValidatedPhoto;
import jakarta.enterprise.context.ApplicationScoped;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Locale;

/** Builds the bandwidth-sized rendition while retaining the exact upload as the large source. */
@ApplicationScoped
public class PhotoRenditionService {

    /** Canonical gallery manifests define the browser rendition by width, preserving aspect. */
    public static final int MAX_SMALL_WIDTH = 480;
    /** The lighter copy for website, mail and offers; the upload stays the print-quality source. */
    public static final int MAX_WEB_WIDTH = 1600;
    public static final String POLICY_VERSION = "website-small-v1";

    private static final float JPEG_QUALITY = 0.85f;
    private static final long MAX_DECODED_PIXELS = 40_000_000L;

    public Rendition small(ValidatedPhoto source) {
        return render(source, MAX_SMALL_WIDTH);
    }

    public Rendition web(ValidatedPhoto source) {
        return render(source, MAX_WEB_WIDTH);
    }

    /** Read-only delivery copies; the print/upload source is never replaced. */
    public Rendition custom(ValidatedPhoto source, int width, int quality) {
        if (width < 160 || width > 2400 || quality < 40 || quality > 95) {
            throw invalid("Kies een breedte van 160–2400 pixels en JPEG-kwaliteit van 40–95");
        }
        return render(source, width, quality / 100f, true);
    }

    public Rendition medium(ValidatedPhoto source) {
        return render(source, 1280);
    }

    /**
     * The ERP's own small/medium copy (PhotoDeliveryService, 2026-12-15): as {@link #render(ValidatedPhoto, int)},
     * except that a JPEG with an EXIF turn is turned upright and made small instead of being served as the whole
     * original. Every other photo gets exactly the bytes of {@link #small}/{@link #medium}. The website and the
     * catalogue keep {@link #small}.
     */
    public Rendition upright(ValidatedPhoto source, int maxWidth) {
        return render(source, maxWidth, JPEG_QUALITY, false, true);
    }

    private Rendition render(ValidatedPhoto source, int maxWidth) {
        return render(source, maxWidth, JPEG_QUALITY, false);
    }

    private Rendition render(ValidatedPhoto source, int maxWidth, float quality, boolean recompress) {
        return render(source, maxWidth, quality, recompress, false);
    }

    private Rendition render(ValidatedPhoto source, int maxWidth, float quality, boolean recompress, boolean turnUpright) {
        if (source == null || source.bytes() == null || source.bytes().length == 0) {
            throw invalid("De kleine fotoversie kon niet worden gemaakt");
        }
        try (ImageInputStream input = ImageIO.createImageInputStream(
                new ByteArrayInputStream(source.bytes()))) {
            if (input == null) throw invalid("De foto kon niet worden gedecodeerd");
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw invalid("De foto kon niet worden gedecodeerd");
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, false, false);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                requireSafeDimensions(width, height);
                if (!recompress && fits(width, height, maxWidth)) {
                    Rendition light = turnUpright ? lightPng(source, reader, width, height) : null;
                    return light != null ? light : original(source, width, height, ReuseReason.ALREADY_SMALL);
                }
                int frameCount = frameCount(reader);
                if (frameCount != 1) {
                    return original(source, width, height,
                            frameCount > 1 ? ReuseReason.ANIMATED
                                    : ReuseReason.FRAME_COUNT_UNKNOWN);
                }
                int orientation = 1;
                if ("image/jpeg".equals(source.contentType())) {
                    orientation = jpegExifOrientation(source.bytes());
                    boolean turnable = turnUpright && orientation >= 2 && orientation <= 8;
                    if (orientation != 1 && !turnable) {
                        return original(source, width, height, ReuseReason.JPEG_ORIENTATION);
                    }
                }

                BufferedImage decoded = reader.read(0);
                if (decoded == null) throw invalid("De foto kon niet worden gedecodeerd");
                /* Upright first fixes the width the browser sees; a turn of 5..8 swaps width and height. */
                BufferedImage scaled = orientation == 1 ? scale(decoded, maxWidth)
                        : orient(scale(decoded, orientation >= 5
                                ? Math.max(1, (int) Math.round(maxWidth * (double) decoded.getWidth() / decoded.getHeight()))
                                : maxWidth), orientation);
                boolean alpha = decoded.getColorModel().hasAlpha();
                String contentType = alpha ? "image/png" : "image/jpeg";
                byte[] bytes = alpha ? png(scaled) : jpeg(scaled, quality);
                if (bytes.length == 0) throw invalid("De kleine fotoversie is leeg");
                /* A browser rendition must never make the transfer heavier. This also avoids a
                   duplicate blob for already well-compressed or tiny alpha sources. */
                if (bytes.length >= source.bytes().length) {
                    return original(source, width, height, ReuseReason.NOT_SMALLER);
                }
                return new Rendition(
                        filename(source.originalFilename(), contentType), contentType, bytes,
                        sha256(bytes), scaled.getWidth(), scaled.getHeight(), true, null);
            } finally {
                reader.dispose();
            }
        } catch (InvalidPhotoException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new InvalidPhotoException(
                    "De kleine fotoversie kon niet worden gemaakt", exception);
        }
    }

    /** From this size on an unscaled PNG is worth a second look; a smaller one is not what makes a screen wait. */
    private static final int HEAVY_PNG_BYTES = 300_000;

    /**
     * The ERP's own copy of a PNG that already has the right width but weighs 1 to 2 MB (2026-12-15): the same
     * pixels as a JPEG, only when no pixel is see-through and it gets at least a third lighter. Null: keep the original.
     */
    private static Rendition lightPng(ValidatedPhoto source, ImageReader reader, int width, int height) throws Exception {
        if (!"image/png".equals(source.contentType()) || source.bytes().length < HEAVY_PNG_BYTES || frameCount(reader) != 1) return null;
        BufferedImage decoded = reader.read(0);
        if (decoded == null || !opaque(decoded)) return null;
        BufferedImage plain = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = plain.createGraphics();
        try {
            graphics.drawImage(decoded, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        byte[] bytes = jpeg(plain, 0.92f);
        if (bytes.length == 0 || bytes.length > source.bytes().length * 2L / 3) return null;
        return new Rendition(filename(source.originalFilename(), "image/jpeg"), "image/jpeg", bytes,
                sha256(bytes), width, height, true, null);
    }

    private static boolean opaque(BufferedImage image) {
        if (!image.getColorModel().hasAlpha()) return true;
        int[] row = new int[image.getWidth()];
        for (int y = 0; y < image.getHeight(); y++) {
            image.getRGB(0, y, row.length, 1, row, 0, row.length);
            for (int pixel : row) if ((pixel >>> 24) != 0xff) return false;
        }
        return true;
    }

    private static boolean fits(int width, int height, int maxWidth) {
        return width > 0 && height > 0 && width <= maxWidth;
    }

    private static void requireSafeDimensions(int width, int height) {
        if (width <= 0 || height <= 0 || (long) width * height > MAX_DECODED_PIXELS) {
            throw invalid("De foto heeft te veel pixels om veilig te verwerken");
        }
    }

    private static int frameCount(ImageReader reader) {
        try {
            return reader.getNumImages(true);
        } catch (Exception ignored) {
            /* Unknown is not equivalent to static: retaining the exact source is the only way
               to guarantee that an animation is never collapsed to frame zero. */
            return -1;
        }
    }

    private static Rendition original(
            ValidatedPhoto source, int width, int height, ReuseReason reason) {
        return new Rendition(
                source.originalFilename(), source.contentType(), source.bytes(),
                sha256(source.bytes()), width, height, false, reason);
    }

    private static BufferedImage scale(BufferedImage source, int maxWidth) {
        double factor = Math.min(1d, (double) maxWidth / source.getWidth());
        int width = Math.max(1, (int) Math.round(source.getWidth() * factor));
        int height = Math.max(1, (int) Math.round(source.getHeight() * factor));
        boolean alpha = source.getColorModel().hasAlpha();
        BufferedImage target = new BufferedImage(
                width, height, alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        try {
            if (!alpha) {
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, width, height);
            }
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING,
                    RenderingHints.VALUE_RENDER_QUALITY);
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                    RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setRenderingHint(RenderingHints.KEY_COLOR_RENDERING,
                    RenderingHints.VALUE_COLOR_RENDER_QUALITY);
            graphics.drawImage(source, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    /** Turned and mirrored as EXIF orientation 2..8 says, as a browser shows the original (as MailThumbs.orient). */
    public static BufferedImage orient(BufferedImage source, int orientation) {
        int width = source.getWidth();
        int height = source.getHeight();
        boolean swap = orientation >= 5;
        AffineTransform turn = new AffineTransform();
        switch (orientation) {
            case 2 -> { turn.translate(width, 0); turn.scale(-1, 1); }
            case 3 -> { turn.translate(width, height); turn.rotate(Math.PI); }
            case 4 -> { turn.translate(0, height); turn.scale(1, -1); }
            case 5 -> { turn.rotate(Math.PI / 2); turn.scale(1, -1); }
            case 6 -> { turn.translate(height, 0); turn.rotate(Math.PI / 2); }
            case 7 -> { turn.scale(-1, 1); turn.translate(-height, 0); turn.translate(0, width); turn.rotate(3 * Math.PI / 2); }
            case 8 -> { turn.translate(0, width); turn.rotate(3 * Math.PI / 2); }
            default -> { return source; }
        }
        BufferedImage target = new BufferedImage(swap ? height : width, swap ? width : height,
                source.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            graphics.drawImage(source, turn, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    private static byte[] png(BufferedImage image) throws Exception {
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            if (!ImageIO.write(image, "png", output)) {
                throw invalid("PNG-encoder voor de kleine fotoversie ontbreekt");
            }
            return output.toByteArray();
        }
    }

    private static byte[] jpeg(BufferedImage image, float quality) throws Exception {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) throw invalid("JPEG-encoder voor de kleine fotoversie ontbreekt");
        ImageWriter writer = writers.next();
        try (ByteArrayOutputStream output = new ByteArrayOutputStream();
             ImageOutputStream imageOutput = ImageIO.createImageOutputStream(output)) {
            writer.setOutput(imageOutput);
            ImageWriteParam parameters = writer.getDefaultWriteParam();
            if (parameters.canWriteCompressed()) {
                parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                parameters.setCompressionQuality(quality);
            }
            if (parameters.canWriteProgressive()) {
                parameters.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
            }
            writer.write(null, new IIOImage(image, null, null), parameters);
            imageOutput.flush();
            return output.toByteArray();
        } finally {
            writer.dispose();
        }
    }

    /** Missing EXIF means normal orientation; malformed EXIF fails safe by retaining the source. */
    public static int jpegExifOrientation(byte[] bytes) {
        if (bytes == null || bytes.length < 4
                || unsigned(bytes[0]) != 0xff || unsigned(bytes[1]) != 0xd8) return 0;
        int offset = 2;
        while (offset + 4 <= bytes.length) {
            while (offset < bytes.length && unsigned(bytes[offset]) == 0xff) offset++;
            if (offset >= bytes.length) return 1;
            int marker = unsigned(bytes[offset++]);
            if (marker == 0xd9 || marker == 0xda) return 1;
            if (marker == 0x01 || marker >= 0xd0 && marker <= 0xd7) continue;
            if (offset + 2 > bytes.length) return 0;
            int length = bigEndian16(bytes, offset);
            if (length < 2 || offset + length > bytes.length) return 0;
            int payload = offset + 2;
            int payloadLength = length - 2;
            if (marker == 0xe1 && payloadLength >= 6
                    && asciiEquals(bytes, payload, "Exif\0\0")) {
                return exifOrientation(bytes, payload + 6, payloadLength - 6);
            }
            offset += length;
        }
        return 1;
    }

    private static int exifOrientation(byte[] bytes, int tiff, int length) {
        if (length < 8 || tiff < 0 || tiff + length > bytes.length) return 0;
        boolean little;
        if (bytes[tiff] == 'I' && bytes[tiff + 1] == 'I') little = true;
        else if (bytes[tiff] == 'M' && bytes[tiff + 1] == 'M') little = false;
        else return 0;
        if (read16(bytes, tiff + 2, little) != 42) return 0;
        long ifdRelative = read32(bytes, tiff + 4, little);
        if (ifdRelative < 8 || ifdRelative > length - 2L) return 0;
        int ifd = tiff + (int) ifdRelative;
        int count = read16(bytes, ifd, little);
        if (count < 0 || ifd + 2L + count * 12L > tiff + length) return 0;
        for (int index = 0; index < count; index++) {
            int entry = ifd + 2 + index * 12;
            if (read16(bytes, entry, little) != 0x0112) continue;
            if (read16(bytes, entry + 2, little) != 3
                    || read32(bytes, entry + 4, little) != 1) return 0;
            int orientation = read16(bytes, entry + 8, little);
            return orientation >= 1 && orientation <= 8 ? orientation : 0;
        }
        return 1;
    }

    private static int bigEndian16(byte[] bytes, int offset) {
        return unsigned(bytes[offset]) << 8 | unsigned(bytes[offset + 1]);
    }

    private static int read16(byte[] bytes, int offset, boolean little) {
        if (offset < 0 || offset + 2 > bytes.length) return -1;
        return little
                ? unsigned(bytes[offset]) | unsigned(bytes[offset + 1]) << 8
                : unsigned(bytes[offset]) << 8 | unsigned(bytes[offset + 1]);
    }

    private static long read32(byte[] bytes, int offset, boolean little) {
        if (offset < 0 || offset + 4 > bytes.length) return -1;
        if (little) {
            return (long) unsigned(bytes[offset])
                    | (long) unsigned(bytes[offset + 1]) << 8
                    | (long) unsigned(bytes[offset + 2]) << 16
                    | (long) unsigned(bytes[offset + 3]) << 24;
        }
        return (long) unsigned(bytes[offset]) << 24
                | (long) unsigned(bytes[offset + 1]) << 16
                | (long) unsigned(bytes[offset + 2]) << 8
                | unsigned(bytes[offset + 3]);
    }

    private static boolean asciiEquals(byte[] bytes, int offset, String value) {
        byte[] expected = value.getBytes(StandardCharsets.ISO_8859_1);
        if (offset < 0 || offset + expected.length > bytes.length) return false;
        for (int index = 0; index < expected.length; index++) {
            if (bytes[offset + index] != expected[index]) return false;
        }
        return true;
    }

    private static int unsigned(byte value) {
        return value & 0xff;
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception impossible) {
            throw new IllegalStateException("SHA-256 ontbreekt", impossible);
        }
    }

    static String filename(String original, String contentType) {
        String value = original == null || original.isBlank() ? "foto" : original;
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        if (slash >= 0) value = value.substring(slash + 1);
        int dot = value.lastIndexOf('.');
        String stem = dot > 0 ? value.substring(0, dot) : value;
        String extension = "image/png".equals(contentType) ? ".png" : ".jpg";
        return stem + "-small" + extension;
    }

    private static InvalidPhotoException invalid(String message) {
        return new InvalidPhotoException(message, null);
    }

    public enum ReuseReason {
        ALREADY_SMALL,
        ANIMATED,
        FRAME_COUNT_UNKNOWN,
        JPEG_ORIENTATION,
        NOT_SMALLER
    }

    public record Rendition(
            String filename,
            String contentType,
            byte[] bytes,
            String sha256,
            int width,
            int height,
            boolean resized,
            ReuseReason reuseReason) {
        public String extension() {
            return switch (contentType == null ? "" : contentType.toLowerCase(Locale.ROOT)) {
                case "image/jpeg" -> ".jpg";
                case "image/png" -> ".png";
                case "image/gif" -> ".gif";
                case "image/webp" -> ".webp";
                default -> "";
            };
        }
    }
}
