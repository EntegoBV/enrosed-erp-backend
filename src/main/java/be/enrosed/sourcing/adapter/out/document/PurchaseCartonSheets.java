package be.enrosed.sourcing.adapter.out.document;

import be.enrosed.catalog.adapter.out.document.CartonLabelPdf;
import be.enrosed.catalog.adapter.out.document.CatalogPdfFonts;
import be.enrosed.catalog.application.CartonBarcodeService;
import be.enrosed.catalog.domain.Product;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Shared by the supplier order and the inspection brief. Only reference IDs go to the templates. */
final class PurchaseCartonSheets {
    private PurchaseCartonSheets() {}

    static String add(Map<String, CartonLabelPdf.Label> sheets, CartonBarcodeService barcodes,
                      Product product, int ordered, int position) {
        var label = barcodes.agreementLabel(product, ordered);
        if (label == null) return null;
        String reference = "C" + position;
        sheets.put(reference, label);
        return reference;
    }

    /** Both documents reserve one full page per reference before their final sign-off page. */
    static byte[] render(String html, CatalogPdfFonts fonts, CartonBarcodeService cartonBarcodes,
                         Map<String, CartonLabelPdf.Label> sheets) {
        if (sheets.isEmpty()) return fonts.render(html);
        return fonts.renderWithOverlay(html, renderer -> {
            // Resolve the reserved sheets by ID, never by guessing the length of the manual agreements.
            var slots = renderer.findPagePositionsByID(Pattern.compile("carton-C[0-9]+"));
            List<CartonLabelPdf.AgreementPage> pages = new ArrayList<>();
            var seen = new java.util.HashSet<Integer>();
            var remaining = new HashMap<>(sheets);
            for (var slot : slots) {
                String reference = slot.getId().substring("carton-".length());
                var label = remaining.remove(reference);
                int page = slot.getPageNo();
                if (label == null || page < 1 || page >= renderer.getPdfDocument().getNumberOfPages() - 1
                        || !seen.add(page)) {
                    throw new IllegalStateException("Invalid carton agreement page for " + reference);
                }
                pages.add(new CartonLabelPdf.AgreementPage(page, reference, label));
            }
            if (!remaining.isEmpty()) throw new IllegalStateException("Missing carton agreement pages");
            cartonBarcodes.drawAgreements(renderer.getPdfDocument(), pages);
        });
    }
}
