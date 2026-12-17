package be.enrosed.sourcing.adapter.out.document;

import be.enrosed.catalog.adapter.out.document.CartonLabelPdf;
import be.enrosed.catalog.adapter.out.document.CatalogPdfFonts;
import be.enrosed.catalog.adapter.out.document.PdfImageEncoder;
import be.enrosed.catalog.application.CartonBarcodeService;
import be.enrosed.catalog.application.ProductService;
import be.enrosed.catalog.application.ProductSupplierAgreementPhotoService;
import be.enrosed.catalog.application.ProductSupplierAgreementService;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.catalog.domain.OrderSteps;
import be.enrosed.catalog.domain.Product;
import be.enrosed.shared.Brand;
import be.enrosed.shared.Language;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.PurchaseInspectionText;
import be.enrosed.sourcing.domain.PurchaseOrder;
import be.enrosed.sourcing.domain.PurchaseOrderLine;
import be.enrosed.sourcing.domain.Supplier;
import io.quarkus.qute.Location;
import io.quarkus.qute.Template;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.awt.Color;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** A blank inspection worksheet. Financial order/product objects never enter its template. */
@ApplicationScoped
public class PdfPurchaseInspectionRenderer {
    private static final Logger LOG = Logger.getLogger(PdfPurchaseInspectionRenderer.class);
    private final Template template;
    private final Brand brand;
    private final CatalogPdfFonts fonts;
    private final CartonBarcodeService cartonBarcodes;
    private final ProductService products;
    private final ProductSupplierAgreementService agreements;
    private final ProductSupplierAgreementPhotoService agreementPhotos;
    private final PdfImageEncoder images;

    public PdfPurchaseInspectionRenderer(@Location("purchase-inspection.html") Template template,
            Brand brand, CatalogPdfFonts fonts, CartonBarcodeService cartonBarcodes, ProductService products,
            ProductSupplierAgreementService agreements,
            ProductSupplierAgreementPhotoService agreementPhotos, PdfImageEncoder images) {
        this.template = template;
        this.brand = brand;
        this.fonts = fonts;
        this.cartonBarcodes = cartonBarcodes;
        this.products = products;
        this.agreements = agreements;
        this.agreementPhotos = agreementPhotos;
        this.images = images;
    }

    public static Language language(String value) {
        String normalized = value == null || value.isBlank() ? "EN" : value.strip().toUpperCase(Locale.ROOT);
        if (!normalized.equals("EN") && !normalized.equals("NL")) {
            throw new BadRequestException("Inspection PDF language must be EN or NL");
        }
        return Language.valueOf(normalized);
    }

    public record Options(Language language, boolean includePhotos, boolean includeSupplierAgreements,
                          boolean includeCartonSheets) {
        public Options {
            language = PdfPurchaseInspectionRenderer.language(language == null ? null : language.name());
        }
    }

    public record Fact(String label, String value) {}
    public record InspectionLine(int position, Long lineId, Long productId, String sku, String name,
            String colour, String variantSize, int ordered, String piecesPerCarton, String cartons,
            String photo, List<Fact> facts, String agreementReference, String cartonReference, boolean display) {}
    public record ReferencePhoto(int position, String caption, String dataUri) {}
    public record Agreement(String reference, List<String> appliesTo, List<String> paragraphs,
            List<ReferencePhoto> photos) {}
    public record Brief(String number, String generatedOn, List<Fact> shipment,
            String supplierName, List<String> supplierAddress, List<Fact> supplierContact,
            List<InspectionLine> lines, List<Agreement> agreements, long orderedPieces,
            long orderedDisplays, String totalCartons) {}

    public PdfPurchaseRenderer.Document render(PurchaseOrder order, Supplier supplier, Options options) {
        Map<String, CartonLabelPdf.Label> sheets = new LinkedHashMap<>();
        Brief brief = prepare(order, supplier, options, sheets);
        String html = template.data("brief", brief).data("t", PurchaseInspectionText.of(options.language()))
                .data("includePhotos", options.includePhotos())
                .data("cartonReferences", List.copyOf(sheets.keySet()))
                .data("logo", brand.logoDataUri()).data("language", options.language().code()).render();
        String number = order.number() == null ? String.valueOf(order.id()) : order.number();
        String filename = "inspection-" + number.replaceAll("[^\\p{L}\\p{N}._-]", "-")
                + "-" + options.language().code() + ".pdf";
        byte[] pdf = PurchaseCartonSheets.render(html, fonts, cartonBarcodes, sheets);
        return new PdfPurchaseRenderer.Document(filename, pdf, "application/pdf");
    }

    private Brief prepare(PurchaseOrder order, Supplier supplier, Options options,
                          Map<String, CartonLabelPdf.Label> sheets) {
        Map<String, String> t = PurchaseInspectionText.of(options.language());
        Map<Long, Product> byId = new HashMap<>();
        Map<String, String> photoCache = new HashMap<>();
        Map<Long, ProductSupplierAgreementService.ResolvedAgreement> resolved = new HashMap<>();
        Map<String, Group> groups = new LinkedHashMap<>();
        List<InspectionLine> lines = new ArrayList<>();
        long totalCartons = 0;
        boolean packingKnown = true;
        for (PurchaseOrderLine line : order.lines()) {
            if (line == null) continue;
            int position = lines.size() + 1;
            Product product = line.productId() == null ? null : byId.computeIfAbsent(line.productId(), id -> {
                try { return products.get(id); }
                catch (NotFoundException missing) { return null; }
            });
            String reference = null;
            if (options.includeSupplierAgreements() && product != null && order.supplierId() != null) {
                /* This supplier's own agreement for the product: the Voorkeur's (colour-shared) one, or its row's. */
                var agreement = resolved.computeIfAbsent(product.id(), id -> Objects.equals(product.supplierId(),
                        order.supplierId()) ? agreements.resolve(id) : agreements.resolve(id, order.supplierId()));
                if (agreement != null && agreement.available()
                        && ((agreement.note() != null && !agreement.note().isBlank()) || !agreement.photos().isEmpty())
                        && Objects.equals(agreement.supplierId(), order.supplierId())) {
                    Group group = groups.computeIfAbsent(agreement.groupKey(), key ->
                            new Group("A" + (groups.size() + 1), agreement));
                    group.appliesTo.add(t.get("line") + " " + position + " · " + value(product.sku())
                            + " · " + value(product.colourIn(options.language())));
                    reference = group.reference;
                }
            }
            int ordered = line.ordered();
            var carton = product == null ? null : product.carton();
            int packing = OrderSteps.knownPiecesPerCarton(carton);
            long count = packing == 0 ? 0 : (ordered + (long) packing - 1) / packing;
            if (packing == 0) packingKnown = false;
            totalCartons += count;
            String cartonReference = options.includeCartonSheets()
                    ? PurchaseCartonSheets.add(sheets, cartonBarcodes, product, ordered, position) : null;
            List<Fact> facts = new ArrayList<>();
            facts.add(new Fact(t.get("productDimensions"), dimensions(product == null ? null : product.dimensions())));
            facts.add(new Fact(t.get("productBarcode"), value(productBarcode(product))));
            facts.add(new Fact(t.get("innerBarcode"), value(product == null || product.barcodes() == null ? null : product.barcodes().inner())));
            var packaging = product == null ? null : product.packaging();
            facts.add(new Fact(t.get("presentation"), packaging == null || !packaging.isPresent() ? "-"
                    : (options.language() == Language.NL ? packaging.kind().dutchLabel()
                            : packaging.kind() == be.enrosed.catalog.domain.PackagingKind.DISPLAY ? "Display" : "Gift box")
                            + " · " + dimensions(packaging.dimensions())));
            facts.add(new Fact(t.get("packagingBarcode"), value(packaging == null ? null : packaging.barcode())));
            facts.add(new Fact(t.get("packagingPieces"), packaging == null || !packaging.isPresent()
                    || packaging.piecesPerUnit() == null ? "-" : packaging.piecesPerUnit().toString()));
            facts.add(new Fact(t.get("cartonDimensions"), dimensions(carton == null ? null : carton.dimensions())));
            facts.add(new Fact(t.get("cartonWeight"), carton == null || carton.weightKg() == null
                    || carton.weightKg().signum() <= 0 ? "-" : decimal(carton.weightKg()) + " kg"));
            String outer = product == null || product.barcodes() == null ? null : product.barcodes().outer();
            facts.add(new Fact(t.get("cartonBarcode"), options.includeCartonSheets() && cartonReference == null
                    ? t.get("cartonPending") : value(outer)));
            lines.add(new InspectionLine(position, line.id(), line.productId(),
                    value(product == null ? null : product.sku()),
                    product == null ? t.get("missingProduct") + " #" + line.productId() : value(product.nameIn(options.language())),
                    value(product == null ? null : product.colourIn(options.language())),
                    value(product == null ? null : product.variantSize()), ordered,
                    packing == 0 ? "-" : Integer.toString(packing), packing == 0 ? "-" : Long.toString(count),
                    options.includePhotos() ? photo(product, photoCache) : null, List.copyOf(facts), reference,
                    cartonReference, packaging != null && packaging.soldAsDisplay()));
        }
        List<Agreement> preparedAgreements = new ArrayList<>();
        for (Group group : groups.values()) {
            List<ReferencePhoto> photos = new ArrayList<>();
            for (var reference : group.source.photos()) {
                String dataUri = null;
                try (InputStream data = agreementPhotos.open(group.source.sourceProductId(), reference.id()).data()) {
                    dataUri = images.encodeContained(data.readAllBytes(), 1000, 680, Color.WHITE);
                } catch (Exception failure) {
                    LOG.warnf("Inspection agreement image %d unavailable", reference.id());
                }
                // Keep a numbered missing-image placeholder rather than silently dropping evidence.
                photos.add(new ReferencePhoto(reference.position() + 1,
                        reference.caption() == null ? null : wrapTokens(reference.caption()), dataUri));
            }
            preparedAgreements.add(new Agreement(group.reference, List.copyOf(group.appliesTo),
                    paragraphs(group.source.note()), List.copyOf(photos)));
        }
        List<Fact> shipment = List.of(
                new Fact(t.get("orderDate"), date(order.orderDate())),
                new Fact(t.get("container"), containerLabel(order)),
                new Fact(t.get("departure"), value(order.recordedDeparturePort())),
                new Fact(t.get("destination"), value(order.recordedDestinationPort())),
                new Fact(t.get("shipped"), date(order.shippedOn())),
                new Fact(t.get("arrival"), date(order.expectedArrival())),
                new Fact(t.get("tracking"), value(order.trackingReference())));
        return new Brief(value(order.number()), LocalDate.now().toString(), shipment,
                value(supplier == null ? null : supplier.name()),
                supplier == null ? List.of() : supplier.documentAddressLines().stream().map(PdfPurchaseInspectionRenderer::wrapTokens).toList(),
                List.of(new Fact(t.get("contact"), value(supplier == null ? null : supplier.contact())),
                        new Fact(t.get("email"), value(supplier == null ? null : supplier.email())),
                        new Fact(t.get("phone"), value(supplier == null ? null : supplier.phone()))),
                List.copyOf(lines), List.copyOf(preparedAgreements),
                lines.stream().filter(line -> !line.display()).mapToLong(InspectionLine::ordered).sum(),
                lines.stream().filter(InspectionLine::display).mapToLong(InspectionLine::ordered).sum(),
                packingKnown && !lines.isEmpty() ? Long.toString(totalCartons) : "-");
    }

    private static final class Group {
        final String reference;
        final ProductSupplierAgreementService.ResolvedAgreement source;
        final List<String> appliesTo = new ArrayList<>();
        Group(String reference, ProductSupplierAgreementService.ResolvedAgreement source) {
            this.reference = reference;
            this.source = source;
        }
    }

    private String photo(Product product, Map<String, String> cache) {
        if (product == null) return null;
        // Match the carton artwork. If the selected file is missing, try only this variant's own photos.
        var selected = product.photoForSalesDocument();
        if (selected == null) return null;
        String image = photo(selected.storageKey(), product.id(), cache);
        if (image != null) return image;
        for (var candidate : product.photos()) {
            if (candidate.inherited() || Objects.equals(candidate.storageKey(), selected.storageKey())) continue;
            image = photo(candidate.storageKey(), product.id(), cache);
            if (image != null) return image;
        }
        return null;
    }

    private String photo(String key, Long productId, Map<String, String> cache) {
        if (key == null || key.isBlank()) return null;
        if (cache.containsKey(key)) return cache.get(key);
        String image = null;
        try (InputStream data = products.photoData(key)) {
            image = images.encodeContained(data.readAllBytes(), 700, 700, Color.WHITE);
        } catch (Exception failure) {
            LOG.warnf("Inspection product image unavailable for product %d", productId);
        }
        cache.put(key, image);
        return image;
    }

    static List<String> paragraphs(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<String> result = new ArrayList<>();
        for (String paragraph : text.strip().split("\\R")) {
            // Bounded table rows can flow over pages even for very long unbroken instructions.
            for (int offset = 0; offset < paragraph.length();) {
                int end = Math.min(offset + 500, paragraph.length());
                if (end < paragraph.length()) {
                    int boundary = end;
                    while (boundary > offset && !Character.isWhitespace(paragraph.charAt(boundary))) boundary--;
                    if (boundary > offset) end = boundary;
                    else while (end < paragraph.length() && !Character.isWhitespace(paragraph.charAt(end))) end++;
                }
                result.add(wrapTokens(paragraph.substring(offset, end).strip()));
                offset = end;
                while (offset < paragraph.length() && Character.isWhitespace(paragraph.charAt(offset))) offset++;
            }
        }
        return List.copyOf(result);
    }

    static String dimensions(Dimensions dimensions) {
        if (dimensions == null || dimensions.isBlank()) return "-";
        return positive(dimensions.lengthCm()) + " × " + positive(dimensions.widthCm()) + " × "
                + positive(dimensions.heightCm()) + " cm";
    }

    private static String productBarcode(Product product) {
        if (product == null) return null;
        if (product.barcodes() != null && product.barcodes().inner() != null
                && !product.barcodes().inner().isBlank()) return product.barcodes().inner();
        return product.canonicalBarcode();
    }

    private static String containerLabel(PurchaseOrder order) {
        if (order.containerType() == null) return "-";
        return order.containerType().code() + " · " + order.containerType().label();
    }

    private static String positive(BigDecimal value) { return value == null || value.signum() <= 0 ? "-" : decimal(value); }
    private static String decimal(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }
    private static String date(LocalDate value) { return value == null ? "-" : value.toString(); }
    private static String value(String value) { return value == null || value.isBlank() ? "-" : wrapTokens(value.strip()); }
    private static String wrapTokens(String text) { return text.replaceAll("(\\S{32})(?=\\S)", "$1\u200b"); }
}
