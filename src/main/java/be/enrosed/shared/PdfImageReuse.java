package be.enrosed.shared;

import com.openhtmltopdf.pdfboxout.PdfBoxImage;
import com.openhtmltopdf.pdfboxout.PdfBoxOutputDevice;
import com.openhtmltopdf.pdfboxout.PdfBoxRenderer;
import com.openhtmltopdf.pdfboxout.PdfBoxUserAgent;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSBoolean;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSInteger;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSNull;
import org.apache.pdfbox.cos.COSStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDStream;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The company logo as pdfbox writes it into a PDF, encoded once per process instead of once per PDF (2026-12-18).
 *
 * openhtmltopdf hands every image of a document to pdfbox, which decodes the PNG and deflates it again: for the
 * 4064 x 675 RGBA logo about a third of a sales PDF's time. The encoding is a pure function of the image bytes, so the
 * first PDF of the process lets pdfbox make it as always and keeps what it made: the image stream and its soft mask,
 * their dictionaries (same keys, same order, same values, same direct flags) and their encoded bytes. Every later PDF
 * gets new pdfbox objects built from that, in its own document, so it is written byte for byte as before; only the
 * decode and deflate are skipped. Only the bytes registered here (the logo, {@link Brand}) are reused; any other image,
 * and anything this class does not expect, goes the usual way. Used by {@link PdfFonts} and CatalogPdfFonts (the
 * purchase, inspection, partner pakbon and pakbon v2 PDFs).
 */
public final class PdfImageReuse {

    private static final Logger LOG = Logger.getLogger(PdfImageReuse.class);

    /** The image files to reuse, by their length (a cheap first test before the full comparison). */
    private static final Map<Integer, byte[]> REUSED = new ConcurrentHashMap<>();
    /** What pdfbox made of each of them in the first PDF, by length. */
    private static final Map<Integer, Part> MADE = new ConcurrentHashMap<>();
    /** The user agent's output device, the one object that turns image bytes into a PDF image (realizeImage). */
    private static final Field OUTPUT_DEVICE = outputDevice();

    private PdfImageReuse() {
    }

    /** These image bytes (a PNG as the templates embed it) are encoded once per process. */
    static void register(byte[] image) {
        if (image != null && image.length > 0) REUSED.put(image.length, image.clone());
    }

    /**
     * Lets the renderer's user agent realize a registered image from what the first PDF made. Call before the layout
     * (createPDF); when anything is not as expected the renderer is left as it was.
     */
    public static void attach(PdfBoxRenderer renderer) {
        if (OUTPUT_DEVICE == null || REUSED.isEmpty()) return;
        try {
            if (!(renderer.getSharedContext().getUserAgentCallback() instanceof PdfBoxUserAgent agent)) return;
            PdfBoxOutputDevice device = (PdfBoxOutputDevice) OUTPUT_DEVICE.get(agent);
            PDDocument document = renderer.getPdfDocument();
            if (device == null || document == null) return;
            Object wrapped = Proxy.newProxyInstance(PdfBoxOutputDevice.class.getClassLoader(),
                    new Class<?>[] {PdfBoxOutputDevice.class}, (proxy, method, args) -> {
                        if ("realizeImage".equals(method.getName()) && args != null && args.length == 1
                                && args[0] instanceof PdfBoxImage image) {
                            realize(device, document, image);
                            return null;
                        }
                        try {
                            return method.invoke(device, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            OUTPUT_DEVICE.set(agent, wrapped);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            LOG.debugf("PDF-logo: zonder hergebruik (%s)", failure.getClass().getSimpleName());
        }
    }

    /** As PdfBoxFastOutputDevice.realizeImage, from the kept encoding when the image is a registered one. */
    private static void realize(PdfBoxOutputDevice device, PDDocument document, PdfBoxImage image) {
        byte[] bytes = image.getBytes();
        byte[] known = bytes == null ? null : REUSED.get(bytes.length);
        if (known == null || !Arrays.equals(known, bytes)) {
            device.realizeImage(image);
            return;
        }
        Part made = MADE.get(bytes.length);
        if (made != null) {
            try {
                PDImageXObject xobject = new PDImageXObject(new PDStream((COSStream) made.build(document)), null);
                image.clearBytes();
                image.setXObject(xobject);
                return;
            } catch (IOException | RuntimeException failure) {
                LOG.debugf("PDF-logo: opnieuw gecodeerd (%s)", failure.getClass().getSimpleName());
            }
        }
        device.realizeImage(image);
        if (made == null && image.getXObject() != null) {
            Part kept = Part.of(image.getXObject().getCOSObject());
            if (kept != null) MADE.putIfAbsent(bytes.length, kept);
        }
    }

    private static Field outputDevice() {
        try {
            Field field = PdfBoxUserAgent.class.getDeclaredField("_outputDevice");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            LOG.debugf("PDF-logo: zonder hergebruik (%s)", failure.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * A pdfbox object as made for the first PDF: a stream (its dictionary and encoded bytes), a dictionary, an array or
     * a constant (a name, a number, a boolean, null). Anything else (an indirect reference, a string, a float) and the
     * object is not kept, so it is made by pdfbox every time.
     */
    private record Part(Kind kind, List<COSName> keys, List<Part> values, boolean direct, byte[] raw, COSBase constant) {

        enum Kind { STREAM, DICTIONARY, ARRAY, CONSTANT }

        static Part of(COSBase base) {
            try {
                return snapshot(base);
            } catch (IOException | RuntimeException failure) {
                return null;
            }
        }

        private static Part snapshot(COSBase base) throws IOException {
            if (base instanceof COSStream stream) {
                byte[] raw;
                try (InputStream in = stream.createRawInputStream()) {
                    raw = in.readAllBytes();
                }
                /* The raw output stream sets /Length when it closes: only kept when it is there with this value, so
                   the copy's /Length stays in its place. */
                if (stream.getInt(COSName.LENGTH) != raw.length) return null;
                Part dictionary = entries(stream, Kind.STREAM, raw);
                return dictionary;
            }
            if (base instanceof COSDictionary dictionary) return entries(dictionary, Kind.DICTIONARY, null);
            if (base instanceof COSArray array) {
                List<Part> values = new ArrayList<>(array.size());
                for (int index = 0; index < array.size(); index++) {
                    Part value = snapshot(array.get(index));
                    if (value == null) return null;
                    values.add(value);
                }
                return new Part(Kind.ARRAY, List.of(), values, array.isDirect(), null, null);
            }
            if (base instanceof COSName || base instanceof COSBoolean || base instanceof COSNull) {
                return new Part(Kind.CONSTANT, List.of(), List.of(), base.isDirect(), null, base);
            }
            if (base instanceof COSInteger number) {
                /* COSInteger.get gives the shared instance for small values and a new one otherwise, as pdfbox does. */
                COSInteger again = COSInteger.get(number.longValue());
                if (again.isDirect() != number.isDirect()) return null;
                return new Part(Kind.CONSTANT, List.of(), List.of(), number.isDirect(), null, number);
            }
            return null;
        }

        private static Part entries(COSDictionary dictionary, Kind kind, byte[] raw) throws IOException {
            List<COSName> keys = new ArrayList<>(dictionary.size());
            List<Part> values = new ArrayList<>(dictionary.size());
            for (Map.Entry<COSName, COSBase> entry : dictionary.entrySet()) {
                Part value = snapshot(entry.getValue());
                if (value == null) return null;
                keys.add(entry.getKey());
                values.add(value);
            }
            return new Part(kind, List.copyOf(keys), List.copyOf(values), dictionary.isDirect(), raw, null);
        }

        /** New pdfbox objects for this document, equal to the kept ones. */
        COSBase build(PDDocument document) throws IOException {
            switch (kind) {
                case STREAM -> {
                    COSStream stream = document.getDocument().createCOSStream();
                    fill(stream, document);
                    try (OutputStream out = stream.createRawOutputStream()) {
                        out.write(raw);
                    }
                    return stream;
                }
                case DICTIONARY -> {
                    COSDictionary dictionary = new COSDictionary();
                    fill(dictionary, document);
                    return dictionary;
                }
                case ARRAY -> {
                    COSArray array = new COSArray();
                    for (Part value : values) array.add(value.build(document));
                    array.setDirect(direct);
                    return array;
                }
                default -> {
                    return constant instanceof COSInteger number ? COSInteger.get(number.longValue()) : constant;
                }
            }
        }

        private void fill(COSDictionary dictionary, PDDocument document) throws IOException {
            for (int index = 0; index < keys.size(); index++) dictionary.setItem(keys.get(index), values.get(index).build(document));
            dictionary.setDirect(direct);
        }
    }
}
