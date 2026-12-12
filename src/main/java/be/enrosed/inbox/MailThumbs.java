package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.shared.NotFoundException;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.rendering.PageDrawer;
import org.apache.pdfbox.rendering.PageDrawerParameters;
import org.jboss.logging.Logger;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.event.IIOReadProgressListener;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Round 9 (be-fast; be-contract.md 6.3, be-build.md 8.2 F9): thumbnails of the pictures and PDFs a mail carries.
 * The first request reads the file from the mailbox once (outside any transaction), makes both sizes from one decode
 * (s: the long edge at most 320 px, m: 960 px, never larger than the picture), JPEG at quality 0.8, upright by the
 * camera's EXIF orientation and on white where it was transparent, and keeps them in inbox_thumb; every later request
 * is a database read. The picture's own size (upright; a PDF: its first page at 72 dpi) goes on the attachment.
 *
 * A file that gets no thumbnail (another type, too large, damaged, more than 40 megapixels, a WebP of more than Full
 * HD, a PDF without pages, a decode that took too long) is marked NONE on the attachment: final, the clients show a
 * tile. Only the bytes of a png, jpeg, gif or webp reach a picture decoder, whatever the mail called the file (a TIFF
 * or BMP named .png gets none). The decoding runs on daemon threads of this class, at most two files at a time and
 * of those at most one WebP or PDF; a WebP or PDF waits for its own room before it takes a general one and before its
 * file is read, so a waiting one holds nothing a picture needs and costs no Gmail call (a request that finds no room
 * waits up to 20 s, then BUSY). Each decode has a time limit; when it is over the decode is told to stop and does so
 * within one drawing step of the page (PDF) or one row of the picture (png, jpeg, gif), so it gives its room back:
 * a png, jpeg or gif is decoded with source subsampling (about 4 megapixels at most); the WebP decoder the backend
 * ships (TwelveMonkeys) cannot subsample and needs about 30 MB of heap per megapixel of a lossy WebP (measured: 12
 * megapixels ran out of a 256 MB heap), hence its limit; a PDF is read with a bounded stream cache and its pictures
 * subsampled while the first page is drawn. These bounds keep one decode far below the production heap (3 GB): a
 * Full HD WebP about 160 MB at most, a picture about 50 MB. Production ends the process on an OutOfMemoryError
 * (-XX:+ExitOnOutOfMemoryError in the Dockerfile; Railway starts it again): an out-of-memory is a restart there, not a
 * NONE. Once a day the thumbnails of attachments that are gone are removed.
 */
@ApplicationScoped
public class MailThumbs {
    private static final Logger LOG = Logger.getLogger(MailThumbs.class);
    static final String DONE = "DONE";
    static final String NONE = "NONE";
    private static final Set<String> PICTURES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");
    private static final String PDF = "application/pdf";
    private static final String WEBP = "image/webp";
    /** The format names of the decoders a picture may reach (ImageReaderSpi.getFormatNames, lower case). */
    private static final Set<String> PICTURE_FORMATS = Set.of("png", "jpeg", "jpg", "gif", "webp");
    /**
     * A larger picture gets no thumbnail: it is a tile from the start (Attachment.thumb false, NO_THUMB), never a BUSY
     * that a client asks again. Its decode would hold about twelve times its size (a 13.6 MB JPEG: +126 MB of heap).
     */
    private static final long MAX_PICTURE_BYTES = 14L * 1024 * 1024;
    private static final long MAX_PDF_BYTES = 10L * 1024 * 1024;
    /** A picture of more pixels gets no thumbnail (as PhotoRenditionService). */
    private static final long MAX_PIXELS = 40_000_000L;
    /** What one decode may hold at most, in pixels, after source subsampling. */
    private static final long DECODED_PIXELS = 4_000_000L;
    /** A WebP of more pixels than Full HD (1920 x 1080) gets no thumbnail: its decoder holds the whole frame. */
    private static final long MAX_WEBP_PIXELS = 2_100_000L;
    private static final int SMALL_EDGE = 320;
    private static final int MEDIUM_EDGE = 960;
    private static final float QUALITY = 0.8f;
    private static final long PDF_MILLIS = 6_000;
    private static final long PICTURE_MILLIS = 10_000;
    private static final long PERMIT_WAIT_MILLIS = 20_000;
    /** The scratch memory one PDF may use while it is read. */
    private static final long PDF_MEMORY = 64L * 1024 * 1024;
    private static final String BUSY_MESSAGE = "De bijlage kon niet uit de mailbox gelezen worden. Probeer het zo opnieuw.";
    private static final String NO_THUMB_MESSAGE = "Van dit bestand wordt geen voorbeeld gemaakt.";

    @Inject InboxService inbox;
    @Inject InboxProviders providers;
    @Inject InboxConfig config;

    /**
     * Two files decode at a time, and of those one WebP or PDF (the decoders that hold most); a permit is given back
     * when its decode really ended, not when a caller gave up. Always taken in this order: heavy first, then permits
     * (never the other way round, so two waiting requests can never hold what the other waits for).
     */
    private final Semaphore permits = new Semaphore(2);
    private final Semaphore heavy = new Semaphore(1);
    private volatile ScheduledThreadPoolExecutor pool;

    /** Whether a thumbnail can be asked for an attachment (Attachment.thumb, ChatFile.thumb). */
    static boolean offered(String mimeType, long sizeBytes, String thumbState) {
        if (NONE.equals(thumbState)) return false;
        String type = InboxService.mimeType(mimeType);
        if (PICTURES.contains(type)) return sizeBytes <= MAX_PICTURE_BYTES;
        return PDF.equals(type) && sizeBytes <= MAX_PDF_BYTES;
    }

    void schedule(@Observes StartupEvent start) {
        /* The thumbnails of attachments that are gone, once a day (the first ten minutes after a start). */
        pool().scheduleWithFixedDelay(this::removeOrphans, 10, 24 * 60, TimeUnit.MINUTES);
    }

    @PreDestroy
    void stop() {
        ScheduledThreadPoolExecutor running = pool;
        if (running != null) running.shutdownNow();
    }

    private ScheduledThreadPoolExecutor pool() {
        ScheduledThreadPoolExecutor running = pool;
        if (running == null) {
            synchronized (this) {
                running = pool;
                if (running == null) {
                    int[] number = {0};
                    running = new ScheduledThreadPoolExecutor(3, task -> {
                        Thread thread = new Thread(task, "inbox-thumbs-" + (++number[0]));
                        thread.setDaemon(true);
                        return thread;
                    });
                    running.setRemoveOnCancelPolicy(true);
                    pool = running;
                }
            }
        }
        return running;
    }

    void removeOrphans() {
        try {
            long removed = QuarkusTransaction.requiringNew().call(() -> InboxThumbEntity.delete(
                    "attachmentId not in (select a.id from InboxAttachmentEntity a)"));
            if (removed > 0) LOG.infof("Inbox: %d thumbnails of attachments that are gone were removed", removed);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the thumbnails of gone attachments were not removed (%s)", failure.getClass().getSimpleName());
        }
    }

    /* ---------------------------------------------------------------- the request */

    /** What the database knows of an attachment the caller may see. */
    private record Found(InboxMailboxEntity mailbox, String messageRemoteId, InboxAttachmentEntity attachment, byte[] stored) {}

    /** A thumbnail made: both sizes and the picture's own size. */
    record Made(byte[] small, int smallWidth, int smallHeight, byte[] medium, int mediumWidth, int mediumHeight,
                int width, int height) {}

    /**
     * The JPEG bytes of one size ("s" or "m"; null is s) of an attachment's thumbnail. 404 (NotFoundException) when
     * the attachment is gone or not visible; InboxRefusal NO_THUMB (404) when it gets none, BUSY (409) when the
     * mailbox cannot give the file now, THUMBS_OFF (409) when the switch is off.
     */
    public byte[] thumb(long id, String sizeText) {
        if (!config.thumbsEnabled()) throw new InboxRefusal(InboxCodes.THUMBS_OFF, "Voorbeelden van bijlagen staan uit.");
        String size = sizeText == null || sizeText.isBlank() ? InboxThumbEntity.SMALL : sizeText.strip().toLowerCase(Locale.ROOT);
        if (!InboxThumbEntity.SMALL.equals(size) && !InboxThumbEntity.MEDIUM.equals(size)) {
            throw new BadRequestException("Kies grootte s of m.");
        }
        String me = inbox.me();
        Found found = QuarkusTransaction.requiringNew().call(() -> {
            InboxAttachmentEntity attachment = InboxAttachmentEntity.findById(id);
            if (attachment == null) throw new NotFoundException("Bijlage", id);
            InboxMessageEntity message = InboxMessageEntity.findById(attachment.messageId);
            InboxMailboxEntity mailbox = message == null ? null : InboxMailboxEntity.findById(message.mailboxId);
            if (mailbox == null || !InboxService.visibleTo(mailbox, me)) throw new NotFoundException("Bijlage", id);
            InboxThumbEntity kept = InboxThumbEntity.findById(key(id, size));
            if (kept != null) return new Found(mailbox, message.remoteId, attachment, kept.bytes);
            if (!offered(attachment.mimeType, attachment.sizeBytes, attachment.thumbState)) throw noThumb();
            return new Found(mailbox, message.remoteId, attachment, null);
        });
        if (found.stored() != null) return found.stored();
        if (!InboxMailboxEntity.CONNECTED.equals(found.mailbox().status)) throw busy();
        String declared = InboxService.mimeType(found.attachment().mimeType);
        boolean pdf = PDF.equals(declared);
        /* A WebP or PDF waits for its own room first, before a general permit and before its file is read: while one
           is being drawn, the next one waits holding nothing a png or jpeg needs, and costs no Gmail call. */
        boolean heavyHeld = pdf || WEBP.equals(declared);
        if (heavyHeld && !take(heavy)) throw busy();
        if (!take(permits)) {
            if (heavyHeld) heavy.release();
            throw busy();
        }
        byte[] bytes;
        try {
            bytes = read(found, id);
        } catch (RuntimeException failure) {
            permits.release();
            if (heavyHeld) heavy.release();
            throw failure;
        }
        long limit = pdf ? MAX_PDF_BYTES : MAX_PICTURE_BYTES;
        if (bytes == null || bytes.length == 0 || bytes.length > limit) {
            permits.release();
            if (heavyHeld) heavy.release();
            markNone(id, "the file is empty or larger than its limit");
            throw noThumb();
        }
        /* What the bytes are decides, not only what the mail said they are: a WebP the mail called something else
           gives its general permit back and queues as a WebP, in the same order (its own room first). */
        if (!heavyHeld && webp(bytes)) {
            permits.release();
            if (!take(heavy)) throw busy();
            heavyHeld = true;
            if (!take(permits)) {
                heavy.release();
                throw busy();
            }
        }
        boolean weighty = heavyHeld;
        /* The permits go back exactly once: by the decode when it ends, or here when the decode never began. */
        AtomicBoolean claimed = new AtomicBoolean();
        Runnable release = () -> {
            permits.release();
            if (weighty) heavy.release();
        };
        Future<Made> work;
        try {
            work = pool().submit(() -> {
                if (!claimed.compareAndSet(false, true)) return null;
                try {
                    return pdf ? pdf(bytes) : picture(bytes);
                } finally {
                    release.run();
                }
            });
        } catch (RejectedExecutionException stopping) {
            release.run();
            throw busy();
        }
        Made made;
        try {
            made = work.get(pdf ? PDF_MILLIS : PICTURE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException slow) {
            work.cancel(true);
            if (claimed.compareAndSet(false, true)) release.run();
            markNone(id, "the decode took longer than its limit");
            throw noThumb();
        } catch (ExecutionException | CancellationException failed) {
            Throwable cause = failed.getCause() == null ? failed : failed.getCause();
            markNone(id, cause.getClass().getSimpleName());
            throw noThumb();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw busy();
        }
        if (made == null) {
            markNone(id, "no picture came out");
            throw noThumb();
        }
        keep(id, made);
        return InboxThumbEntity.MEDIUM.equals(size) ? made.medium() : made.small();
    }

    /** A permit within the wait (PERMIT_WAIT_MILLIS); false when there was no room (or this thread was interrupted). */
    private static boolean take(Semaphore semaphore) {
        try {
            return semaphore.tryAcquire(PERMIT_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** The file from its mailbox, outside any transaction (as InboxService.attachment). */
    private byte[] read(Found found, long id) {
        try {
            return providers.of(found.mailbox()).attachment(found.mailbox(), found.messageRemoteId(), found.attachment());
        } catch (GmailException failure) {
            providers.failed(found.mailbox().id, failure);
            if (failure.code() == GmailException.Code.NOT_FOUND) throw new NotFoundException("Bijlage", id);
            throw busy();
        } catch (NotFoundException gone) {
            throw gone;
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: attachment %d not read for its thumbnail (%s)", id, failure.getClass().getSimpleName());
            throw busy();
        }
    }

    /** Both sizes and the picture's size, once (a second request that made them in the same moment reads the first). */
    private void keep(long id, Made made) {
        Supplier<Void> work = () -> {
            Instant now = Instant.now();
            put(id, InboxThumbEntity.SMALL, made.small(), made.smallWidth(), made.smallHeight(), now);
            put(id, InboxThumbEntity.MEDIUM, made.medium(), made.mediumWidth(), made.mediumHeight(), now);
            InboxAttachmentEntity attachment = InboxAttachmentEntity.findById(id);
            if (attachment != null) {
                attachment.width = made.width();
                attachment.height = made.height();
                attachment.thumbState = DONE;
            }
            return null;
        };
        try {
            try {
                QuarkusTransaction.requiringNew().call(work::get);
            } catch (RuntimeException first) {
                if (!ThreadStore.uniqueViolation(first)) throw first;
                QuarkusTransaction.requiringNew().call(work::get);
            }
        } catch (RuntimeException failure) {
            /* The answer is made all the same; the next request makes it again. */
            LOG.warnf("Inbox: the thumbnails of attachment %d were not kept (%s)", id, failure.getClass().getSimpleName());
        }
    }

    private static void put(long id, String size, byte[] bytes, int width, int height, Instant now) {
        if (InboxThumbEntity.findById(key(id, size)) != null) return;
        InboxThumbEntity row = new InboxThumbEntity();
        row.thumbKey = key(id, size);
        row.attachmentId = id;
        row.thumbSize = size;
        row.width = width;
        row.height = height;
        row.bytes = bytes;
        row.createdAt = now;
        row.persist();
    }

    private void markNone(long id, String why) {
        LOG.infof("Inbox: attachment %d gets no thumbnail (%s)", id, why);
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                InboxAttachmentEntity attachment = InboxAttachmentEntity.findById(id);
                if (attachment != null && !DONE.equals(attachment.thumbState)) attachment.thumbState = NONE;
            });
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: attachment %d not marked (%s)", id, failure.getClass().getSimpleName());
        }
    }

    static String key(long id, String size) {
        return id + ":" + size;
    }

    private static InboxRefusal noThumb() {
        return InboxRefusal.gone(InboxCodes.NO_THUMB, NO_THUMB_MESSAGE);
    }

    private static InboxRefusal busy() {
        return new InboxRefusal(InboxCodes.BUSY, BUSY_MESSAGE);
    }

    /* ---------------------------------------------------------------- pictures */

    /**
     * A png, jpeg, gif or webp: decoded once, subsampled to about 4 megapixels at most, turned upright. Other bytes
     * (a TIFF or BMP the mail called a png) reach no decoder. When this thread is interrupted (the time limit is over)
     * the decoder is told to stop at its next row and nothing comes out.
     */
    static Made picture(byte[] bytes) throws IOException {
        if (!pictureBytes(bytes)) throw new IOException("not a png, jpeg, gif or webp");
        /* From memory, as the bytes are: ImageIO.createImageInputStream would copy them into a temp file first (its
           disk cache is on in this backend), a disk write per thumbnail. */
        try (ImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("no reader for this picture");
            ImageReader reader = readers.next();
            try {
                if (!pictureReader(reader)) throw new IOException("not a png, jpeg, gif or webp decoder");
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > MAX_PIXELS) throw new IOException("too many pixels");
                if (webp(bytes) && (long) width * height > MAX_WEBP_PIXELS) throw new IOException("a WebP of too many pixels");
                ImageReadParam param = reader.getDefaultReadParam();
                int step = subsampling(width, height);
                if (step > 1) param.setSourceSubsampling(step, step, 0, 0);
                Stopper stopper = new Stopper();
                reader.addIIOReadProgressListener(stopper);
                BufferedImage decoded = reader.read(0, param);
                /* A decoder that was told to stop hands back what it had: that is no picture to keep. */
                if (stopper.stopped || Thread.currentThread().isInterrupted()) throw new IOException("stopped");
                if (decoded == null) throw new IOException("nothing decoded");
                int orientation = jpegExifOrientation(bytes);
                BufferedImage upright = orient(onWhite(decoded), orientation);
                boolean turned = orientation >= 5 && orientation <= 8;
                return made(upright, turned ? height : width, turned ? width : height);
            } finally {
                reader.dispose();
            }
        }
    }

    /**
     * The subsampling that decodes at most about 4 megapixels and, where the picture allows it, at least twice the
     * medium edge (the rest is scaled down smoothly).
     */
    static int subsampling(int width, int height) {
        int longEdge = Math.max(width, height);
        int step = Math.max(1, longEdge / (2 * MEDIUM_EDGE));
        while ((long) (width / step) * (height / step) > DECODED_PIXELS) step++;
        return step;
    }

    /** RIFF....WEBP: a WebP, whatever the mail called it. */
    static boolean webp(byte[] bytes) {
        return bytes != null && bytes.length >= 12 && asciiEquals(bytes, 0, "RIFF") && asciiEquals(bytes, 8, "WEBP");
    }

    /** The first bytes of a png (89 P N G \r \n 1A \n), a jpeg (FF D8 FF), a gif (GIF8) or a webp: nothing else is decoded. */
    static boolean pictureBytes(byte[] bytes) {
        if (bytes == null || bytes.length < 4) return false;
        if (bytes.length >= 8 && unsigned(bytes[0]) == 0x89 && asciiEquals(bytes, 1, "PNG\r\n") && unsigned(bytes[6]) == 0x1a
                && unsigned(bytes[7]) == 0x0a) return true;
        if (unsigned(bytes[0]) == 0xff && unsigned(bytes[1]) == 0xd8 && unsigned(bytes[2]) == 0xff) return true;
        if (asciiEquals(bytes, 0, "GIF8")) return true;
        return webp(bytes);
    }

    /** Whether the decoder ImageIO chose is one of png, jpeg, gif or webp (belt and braces beside pictureBytes). */
    private static boolean pictureReader(ImageReader reader) {
        if (reader.getOriginatingProvider() == null) return false;
        for (String name : reader.getOriginatingProvider().getFormatNames()) {
            if (name != null && PICTURE_FORMATS.contains(name.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /**
     * Tells a picture decoder to stop at its next row once this thread was interrupted (Future.cancel(true) after the
     * time limit). The JDK's decoders report their progress per row and stop at abort(), which must be asked from
     * the decoding thread itself (the jpeg decoder refuses another thread).
     */
    private static final class Stopper implements IIOReadProgressListener {
        volatile boolean stopped;

        private void check(ImageReader source) {
            if (!stopped && Thread.currentThread().isInterrupted()) {
                stopped = true;
                source.abort();
            }
        }

        @Override public void sequenceStarted(ImageReader source, int minIndex) {}
        @Override public void sequenceComplete(ImageReader source) {}
        @Override public void imageStarted(ImageReader source, int imageIndex) { check(source); }
        @Override public void imageProgress(ImageReader source, float percentageDone) { check(source); }
        @Override public void imageComplete(ImageReader source) {}
        @Override public void thumbnailStarted(ImageReader source, int imageIndex, int thumbnailIndex) {}
        @Override public void thumbnailProgress(ImageReader source, float percentageDone) {}
        @Override public void thumbnailComplete(ImageReader source) {}
        @Override public void readAborted(ImageReader source) { stopped = true; }
    }

    /* ---------------------------------------------------------------- PDF */

    /** The first page of a PDF, rendered so its long edge is 960 px; its size at 72 dpi is the "picture's" size. */
    static Made pdf(byte[] bytes) throws IOException {
        try (PDDocument document = Loader.loadPDF(bytes, "", null, null,
                MemoryUsageSetting.setupMainMemoryOnly(PDF_MEMORY).streamCache)) {
            if (document.getNumberOfPages() < 1) throw new IOException("no pages");
            PDPage page = document.getPage(0);
            PDRectangle box = page.getCropBox();
            float pageWidth = box.getWidth();
            float pageHeight = box.getHeight();
            int rotation = ((page.getRotation() % 360) + 360) % 360;
            if (rotation == 90 || rotation == 270) {
                float swap = pageWidth;
                pageWidth = pageHeight;
                pageHeight = swap;
            }
            if (!(pageWidth > 0) || !(pageHeight > 0)) throw new IOException("an empty page");
            float scale = Math.min(4f, MEDIUM_EDGE / Math.max(pageWidth, pageHeight));
            PDFRenderer renderer = new StoppableRenderer(document);
            /* A picture on the page is read at the size it is drawn, not at its own (a 100-megapixel scan). */
            renderer.setSubsamplingAllowed(true);
            BufferedImage rendered = renderer.renderImage(0, scale, ImageType.RGB);
            if (Thread.currentThread().isInterrupted()) throw new IOException("stopped");
            return made(rendered, Math.round(pageWidth), Math.round(pageHeight));
        }
    }

    /**
     * PDFBox's renderer never looks at the thread's interrupt flag: a page of millions of drawing steps (well within
     * 10 MB) went on for minutes after Future.cancel(true), holding a pool thread, both permits and a core. This one
     * asks before every operator of every content stream it draws (the page, its forms, patterns, glyphs and
     * annotations), so a page stops within one step of the time limit. An operator inside a form ("Do") that throws
     * is only logged by PDFBox, but the flag stays set and the page's next operator throws for good.
     */
    private static final class StoppableRenderer extends PDFRenderer {
        StoppableRenderer(PDDocument document) {
            super(document);
        }

        @Override
        protected PageDrawer createPageDrawer(PageDrawerParameters parameters) throws IOException {
            return new PageDrawer(parameters) {
                @Override
                protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("stopped");
                    super.processOperator(operator, operands);
                }
            };
        }
    }

    /* ---------------------------------------------------------------- both sizes */

    private static Made made(BufferedImage source, int width, int height) throws IOException {
        BufferedImage medium = scaled(source, MEDIUM_EDGE);
        BufferedImage small = scaled(medium, SMALL_EDGE);
        return new Made(jpeg(small), small.getWidth(), small.getHeight(), jpeg(medium), medium.getWidth(), medium.getHeight(),
                Math.max(1, width), Math.max(1, height));
    }

    /** At most edge pixels on the long side, never larger: halved smoothly first, the last step bicubic. */
    static BufferedImage scaled(BufferedImage source, int edge) {
        int longEdge = Math.max(source.getWidth(), source.getHeight());
        if (longEdge <= edge) return source;
        double factor = (double) edge / longEdge;
        int targetWidth = Math.max(1, (int) Math.round(source.getWidth() * factor));
        int targetHeight = Math.max(1, (int) Math.round(source.getHeight() * factor));
        BufferedImage current = source;
        while (current.getWidth() / 2 >= targetWidth && current.getHeight() / 2 >= targetHeight) {
            current = draw(current, current.getWidth() / 2, current.getHeight() / 2, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        }
        return draw(current, targetWidth, targetHeight, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
    }

    private static BufferedImage draw(BufferedImage source, int width, int height, Object interpolation) {
        BufferedImage target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, interpolation);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(source, 0, 0, width, height, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    /** The picture on white (transparency would turn black in a JPEG). */
    private static BufferedImage onWhite(BufferedImage source) {
        if (source.getType() == BufferedImage.TYPE_INT_RGB) return source;
        BufferedImage target = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, source.getWidth(), source.getHeight());
            graphics.drawImage(source, 0, 0, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    /** Turned and mirrored as EXIF orientation 1..8 says; 0 or 1: as it is. */
    static BufferedImage orient(BufferedImage source, int orientation) {
        if (orientation <= 1 || orientation > 8) return source;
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
        BufferedImage target = new BufferedImage(swap ? height : width, swap ? width : height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.drawImage(source, turn, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    private static byte[] jpeg(BufferedImage image) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) throw new IOException("no JPEG writer");
        ImageWriter writer = writers.next();
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(); ImageOutputStream output = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(output);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(QUALITY);
            writer.write(null, new IIOImage(image, null, null), param);
            output.flush();
            return bytes.toByteArray();
        } finally {
            writer.dispose();
        }
    }

    /* ------------------------------------------------- EXIF orientation (copied from PhotoRenditionService:208) */

    /** The EXIF orientation of a JPEG (1..8); 1 without one, 0 when it cannot be read. Never throws. */
    static int jpegExifOrientation(byte[] bytes) {
        if (bytes == null || bytes.length < 4 || unsigned(bytes[0]) != 0xff || unsigned(bytes[1]) != 0xd8) return 0;
        int offset = 2;
        while (offset + 4 <= bytes.length) {
            while (offset < bytes.length && unsigned(bytes[offset]) == 0xff) offset++;
            if (offset >= bytes.length) return 1;
            int marker = unsigned(bytes[offset++]);
            if (marker == 0xd9 || marker == 0xda) return 1;
            if (marker == 0x01 || marker >= 0xd0 && marker <= 0xd7) continue;
            if (offset + 2 > bytes.length) return 0;
            int length = unsigned(bytes[offset]) << 8 | unsigned(bytes[offset + 1]);
            if (length < 2 || offset + length > bytes.length) return 0;
            int payload = offset + 2;
            int payloadLength = length - 2;
            if (marker == 0xe1 && payloadLength >= 6 && asciiEquals(bytes, payload, "Exif\0\0")) {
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
            if (read16(bytes, entry + 2, little) != 3 || read32(bytes, entry + 4, little) != 1) return 0;
            int orientation = read16(bytes, entry + 8, little);
            return orientation >= 1 && orientation <= 8 ? orientation : 0;
        }
        return 1;
    }

    private static int read16(byte[] bytes, int offset, boolean little) {
        if (offset < 0 || offset + 2 > bytes.length) return -1;
        return little ? unsigned(bytes[offset]) | unsigned(bytes[offset + 1]) << 8
                : unsigned(bytes[offset]) << 8 | unsigned(bytes[offset + 1]);
    }

    private static long read32(byte[] bytes, int offset, boolean little) {
        if (offset < 0 || offset + 4 > bytes.length) return -1;
        if (little) {
            return (long) unsigned(bytes[offset]) | (long) unsigned(bytes[offset + 1]) << 8
                    | (long) unsigned(bytes[offset + 2]) << 16 | (long) unsigned(bytes[offset + 3]) << 24;
        }
        return (long) unsigned(bytes[offset]) << 24 | (long) unsigned(bytes[offset + 1]) << 16
                | (long) unsigned(bytes[offset + 2]) << 8 | unsigned(bytes[offset + 3]);
    }

    private static boolean asciiEquals(byte[] bytes, int offset, String value) {
        byte[] expected = value.getBytes(StandardCharsets.ISO_8859_1);
        if (offset < 0 || offset + expected.length > bytes.length) return false;
        for (int index = 0; index < expected.length; index++) if (bytes[offset + index] != expected[index]) return false;
        return true;
    }

    private static int unsigned(byte value) {
        return value & 0xff;
    }
}
