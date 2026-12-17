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
        float sx = width < LABEL_W + 100 ? (width - LABEL_W) / 2
                : Math.max((width - LABEL_W) / 2, width - LABEL_W - Math.max(30, width * .14f));
        float sy = height >= LABEL_H + 60 ? Math.max(32, (height - LABEL_H) * .42f)
                : Math.max(0, (height - LABEL_H) / 2);

        // Reserve clear space on all sides of the logo, including the edge closest to the label.
        float gap = Math.min(20, Math.min(width, height) * .07f);
        float above = height - gap - (sy + LABEL_H + gap);
        float beside = sx - 2 * gap;
        float target = width * .56f;
        boolean shallow = above * ASPECT < target * .8f && beside > above * ASPECT;
        float available = shallow ? Math.min(beside, (height - 2 * gap) * ASPECT) : above * ASPECT;
        float w = Math.max(0, Math.min(target, available));
        float h = w / ASPECT;
        float x = ((shallow ? sx : width) - w) / 2;
        float y = shallow ? (height - h) / 2 : Math.max(sy + LABEL_H + gap, height * .69f - h / 2);
        return new CartonFront(sx, sy, x, Math.min(y, height - gap - h), w, h);
    }
}
