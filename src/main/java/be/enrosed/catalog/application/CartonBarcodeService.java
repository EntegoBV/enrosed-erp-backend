package be.enrosed.catalog.application;

import be.enrosed.catalog.adapter.out.document.CartonLabelPdf;
import be.enrosed.catalog.adapter.out.persistence.BarcodePoolEntity;
import be.enrosed.catalog.adapter.out.persistence.CatalogDaos;
import be.enrosed.catalog.adapter.out.persistence.ProductEntity;
import be.enrosed.catalog.adapter.out.persistence.StockDaos;
import be.enrosed.catalog.application.port.out.PhotoStorage;
import be.enrosed.catalog.application.port.out.ProductRepository;
import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.catalog.domain.OrderSteps;
import be.enrosed.catalog.domain.Photo;
import be.enrosed.catalog.domain.Product;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.Language;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.audit.ActivityChangeDto;
import be.enrosed.shared.audit.ActivityChangeSet;
import be.enrosed.shared.audit.ActivityLogService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The outer carton's own barcode: hands out free EANs to the cartons that have none, and prints
 * the label the supplier sticks on them.
 *
 * Demo pieces are left out: they are shown, never shipped, and a code once handed out is spent.
 */
@ApplicationScoped
public class CartonBarcodeService {

    private final CatalogDaos.Products rows;
    private final StockDaos.BarcodePool pool;
    private final ProductRepository products;
    private final ActivityLogService activity;
    private final CartonLabelPdf pdf;
    private final PhotoStorage photos;
    private final BarcodeValidator validator;

    public CartonBarcodeService(CatalogDaos.Products rows, StockDaos.BarcodePool pool, ProductRepository products,
                                ActivityLogService activity, CartonLabelPdf pdf, PhotoStorage photos,
                                BarcodeValidator validator) {
        this.rows = rows;
        this.pool = pool;
        this.products = products;
        this.activity = activity;
        this.pdf = pdf;
        this.photos = photos;
        this.validator = validator;
    }

    public record Assigned(long productId, String sku, String code) {}

    /** Every product without a carton barcode takes the lowest free code, in one transaction. */
    @Transactional
    public List<Assigned> assignMissing() {
        List<ProductEntity> open = rows.find("demo = false and (barcodeOuter is null or trim(barcodeOuter) = '') order by id")
                .withLock(LockModeType.PESSIMISTIC_WRITE).list();
        if (open.isEmpty()) return List.of();

        List<Product> catalogue = products.findAll();
        List<BarcodePoolEntity> free = new ArrayList<>(pool.find("order by code")
                .withLock(LockModeType.PESSIMISTIC_WRITE).list());
        /* A code typed on a product by hand may still sit in the list; it is not free. */
        free.removeIf(entity -> entity.code.length() != 13 || BarcodeOwner.find(entity.code, catalogue, null) != null);
        if (free.size() < open.size()) {
            throw new BusinessRuleException("Er zijn " + open.size() + " omdoosbarcodes nodig en maar " + free.size()
                    + " vrije EAN-codes; voeg er eerst toe onder EAN-codes");
        }
        List<Assigned> assigned = new ArrayList<>();
        for (int i = 0; i < open.size(); i++) {
            ProductEntity product = open.get(i);
            BarcodePoolEntity code = free.get(i);
            product.barcodeOuter = code.code;
            pool.delete(code);
            List<ActivityChangeDto> changes = ActivityChangeSet.create()
                    .add("outerBarcode", "Omdoosbarcode", null, code.code).build();
            activity.record(ActivityLogService.ACTION_UPDATED, "PRODUCT", product.id.toString(),
                    product.sku == null || product.sku.isBlank() ? product.name : product.sku,
                    "Omdoosbarcode toegekend", changes);
            assigned.add(new Assigned(product.id, product.sku, code.code));
        }
        return assigned;
    }

    /** The labels of these products, in the given order. */
    public byte[] labels(Collection<Long> productIds, CartonLabelPdf.Format format) {
        Map<Long, Integer> wanted = new LinkedHashMap<>();
        if (productIds != null) productIds.stream().filter(Objects::nonNull).forEach(id -> wanted.put(id, null));
        return labels(wanted, format);
    }

    /** With the pieces ordered per product, the sheet also says how many cartons there are to label. */
    public byte[] labels(Map<Long, Integer> orderedPieces, CartonLabelPdf.Format format) {
        if (orderedPieces.isEmpty()) throw new BusinessRuleException("Kies minstens één product voor de omdoosetiketten");
        Map<Long, Product> found = new HashMap<>();
        products.findAllById(orderedPieces.keySet()).forEach(product -> found.put(product.id(), product));
        List<CartonLabelPdf.Label> labels = new ArrayList<>();
        List<String> without = new ArrayList<>();
        orderedPieces.forEach((id, pieces) -> {
            Product product = found.get(id);
            if (product == null) return;
            String code = BarcodeOwner.normalize(product.barcodes() == null ? null : product.barcodes().outer());
            String sku = printSku(product);
            if (code == null) without.add(sku);
            else if (!printable(code)) {
                throw new BusinessRuleException("Omdoosbarcode " + code + " van " + sku
                        + " is geen geldige EAN-13. Controleer de cijfers voordat je afdrukt.");
            } else labels.add(label(product, sku, code, pieces));
        });
        /* Never a sheet that quietly misses a carton. */
        if (!without.isEmpty()) {
            throw new BusinessRuleException("Nog geen omdoosbarcode op " + String.join(", ", without)
                    + "; ken ze toe onder EAN-codes › Omdozen. Een demo krijgt haar barcode bij Product bewerken");
        }
        if (labels.isEmpty()) throw new BusinessRuleException("Geen producten gevonden voor de omdoosetiketten");
        return pdf.render(labels, format, this::openPhoto);
    }

    /** The supplier order keeps incomplete products visible, without printing a bogus barcode. */
    public CartonLabelPdf.Label agreementLabel(Product product, int ordered) {
        if (product == null || product.id() == null || product.barcodes() == null) return null;
        String code = BarcodeOwner.normalize(product.barcodes().outer());
        if (!printable(code)) return null;
        return label(product, printSku(product), code, ordered);
    }

    private boolean printable(String code) {
        return code != null && code.length() == 13 && validator.validate(code).valid();
    }

    private static String printSku(Product product) {
        return product.sku() == null || product.sku().isBlank() ? product.name() : product.sku().trim();
    }

    public void drawAgreements(org.apache.pdfbox.pdmodel.PDDocument doc, List<CartonLabelPdf.AgreementPage> pages)
            throws java.io.IOException {
        pdf.drawAgreements(doc, pages, this::openPhoto);
    }

    /** Read one original at a time, only for formats with artwork. */
    private InputStream openPhoto(String key) {
        if (key == null || key.isBlank()) return null;
        try {
            return photos.read(key);
        } catch (NotFoundException missing) {
            // A photo removed during a bulk export is missing just like an unset one.
            return null;
        }
    }

    private static CartonLabelPdf.Label label(Product product, String sku, String code, Integer orderedPieces) {
        Carton carton = product.carton();
        Dimensions size = carton == null ? null : carton.dimensions();
        int perCarton = OrderSteps.knownPiecesPerCarton(carton);
        Integer cartons = orderedPieces == null || orderedPieces <= 0 || perCarton <= 0
                ? null : carton.cartonsFor(orderedPieces);
        Photo photo = product.photoForSalesDocument();
        return new CartonLabelPdf.Label(sku, product.nameIn(Language.EN), product.colourIn(Language.EN), code,
                size == null ? null : size.lengthCm(), size == null ? null : size.widthCm(),
                size == null ? null : size.heightCm(), perCarton <= 0 ? null : perCarton,
                carton == null ? null : carton.weightKg(), cartons, product.id(),
                photo == null ? null : photo.storageKey(), product.packaging());
    }
}
