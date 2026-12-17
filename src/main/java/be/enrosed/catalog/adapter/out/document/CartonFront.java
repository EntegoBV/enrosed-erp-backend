package be.enrosed.catalog.adapter.out.document;

import be.enrosed.catalog.application.PhotoRenditionService;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

import static be.enrosed.catalog.adapter.out.document.CartonLabelPdf.LABEL_H;
import static be.enrosed.catalog.adapter.out.document.CartonLabelPdf.LABEL_W;

/** Millimetres on the long face, measured from the bottom left. */
record CartonFront(float labelX, float labelY, float logoX, float logoY, float logoWidth, float logoHeight) {
    // Official ENROSED LONDON master. Share the raster across pages, orders and colour variants.
    static final CartonDrawing LOGO = loadLogo();
    static final String LOGO_DIGEST = PhotoRenditionService.sha256(LOGO.svg());
    static final byte[] LOGO_PNG = renderLogo();
    private static final float ASPECT = 4123f / 995f;

    private static CartonDrawing loadLogo() {
        try (InputStream in = CartonFront.class.getResourceAsStream("/catalog-assets/logo-ink.svg")) {
            if (in == null) throw new IOException("Missing front logo");
            return new CartonDrawing(in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] renderLogo() {
        try {
            return LOGO.sketch(null);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static CartonFront layout(CartonLabelPdf.Label label) {
        float width = label.measured() ? label.widthCm().max(label.depthCm()).floatValue() * 10 : 500;
        float height = label.measured() ? label.heightCm().floatValue() * 10 : 400;
        float sideInset = Math.min(30, Math.max(0, Math.min(width * .06f, (width - LABEL_W) / 2)));
        float sx = width - LABEL_W - sideInset;
        float sy = Math.min(30, Math.max(0, Math.min(height * .06f, (height - LABEL_H) / 2)));
        float gap = Math.min(16, Math.min(width, height) * .04f);

        // A centred logo clears the bottom-right sticker either above it or to its left.
        float above = (height - 2 * (sy + LABEL_H + gap)) * ASPECT;
        float beside = 2 * (sx - gap) - width;
        float target = Math.min(width * .56f, (height - 2 * gap) * ASPECT);
        float w = Math.min(target, Math.max(above, beside));
        float centreX = width / 2, centreY = height / 2;
        if (w < target * .55f) {
            // Only a very small face needs the centre of its remaining print area.
            float freeHeight = height - sy - LABEL_H - 2 * gap;
            if (freeHeight * ASPECT >= sx - 2 * gap) {
                w = Math.min(target, freeHeight * ASPECT);
                centreY = (height + sy + LABEL_H) / 2;
            } else {
                w = Math.min(target, sx - 2 * gap);
                centreX = sx / 2;
            }
        }
        w = Math.max(0, w);
        float h = w / ASPECT;
        return new CartonFront(sx, sy, centreX - w / 2, centreY - h / 2, w, h);
    }
}
