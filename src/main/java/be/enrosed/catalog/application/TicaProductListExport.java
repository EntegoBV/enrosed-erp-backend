package be.enrosed.catalog.application;

import be.enrosed.catalog.adapter.out.persistence.*;
import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.catalog.domain.Packaging;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.Language;
import be.enrosed.shared.UnitNames;
import be.enrosed.shared.UnprocessableBusinessRuleException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import java.math.BigDecimal;
import java.text.Collator;
import java.util.*;

@ApplicationScoped
public class TicaProductListExport {
    private static final int MAX_SELECTED = 1000;
    @Inject EntityManager entities;
    @Inject PublicProductNameResolver publicNames;

    public record Row(String sku, String productName, String familyName, String categoryName, String colour,
                      String variantSize, String description, String ean, String photoKey, BigDecimal priceExclVat,
                      String priceUnit, String priceSource, int stockUnits, int loosePieces, String salesUnit,
                      Dimensions dimensions, Packaging packaging, String cartonBarcode, Carton carton,
                      String hsCode, String innerBarcode, String cartonStock) {}
    public record Data(String locationName, String filename, List<Row> rows, Map<String, byte[]> thumbnails) {}
    private record Labels(Long productId, String family, String category) {}
    private record ImageOption(Long productId, String small, String original, int priority) {}
    private record StoredImage(String key, byte[] bytes) {}

    /** A null selection is the location assortment: products in stock there now or earlier. A staff selection is always explicit and nonempty. */
    @Transactional
    public Data load(long locationId, Set<Long> selected) {
        StockLocationEntity point = entities.find(StockLocationEntity.class, locationId);
        if (!TicaPriceLocations.activePoint(point)) throw new BusinessRuleException("Kies een actief ERP-verkooppunt.");
        if (selected != null && (selected.isEmpty() || selected.size() > MAX_SELECTED
                || selected.stream().anyMatch(id -> id == null || id < 1))) {
            throw new UnprocessableBusinessRuleException("Kies 1 tot 1000 geldige producten voor de productlijst.");
        }

        Map<Long, StockLevelEntity> levels = new HashMap<>();
        Set<Long> ids = new HashSet<>();
        for (var level : entities.createQuery("from StockLevelEntity s where s.locationId = :point", StockLevelEntity.class)
                .setParameter("point", locationId).getResultList()) {
            levels.put(level.productId, level);
            if (level.quantity > 0 || (level.quantity == 0 && level.loosePieces != null && level.loosePieces > 0))
                ids.add(level.productId);
        }
        Map<Long, ProductTicaLocationPriceEntity> localPrices = new HashMap<>();
        for (var price : entities.createQuery("""
                from ProductTicaLocationPriceEntity p where p.id in (
                    select max(h.id) from ProductTicaLocationPriceEntity h
                    where h.stockLocationId = :point group by h.productId)
                """, ProductTicaLocationPriceEntity.class).setParameter("point", locationId).getResultList()) {
            // A price alone never puts a product on the location's list: only current or earlier stock does.
            localPrices.put(price.productId, price);
        }
        if (selected == null) addPreviouslyStocked(locationId, ids);
        else ids = selected;
        if (ids.isEmpty()) throw emptyAssortment();
        // Fetch the translated names in the product query; load photo metadata separately in bulk.
        var textGraph = entities.createEntityGraph(ProductEntity.class);
        textGraph.addAttributeNodes("texts");
        List<ProductEntity> products = entities.createQuery("""
                select p from ProductEntity p left join fetch p.texts where p.id in :ids and p.demo = false
                """, ProductEntity.class).setParameter("ids", ids)
                .setHint("jakarta.persistence.fetchgraph", textGraph).getResultList();
        if (selected != null && products.size() != selected.size())
            throw new UnprocessableBusinessRuleException("Een gekozen product bestaat niet meer of is een demoproduct.");
        if (products.isEmpty()) throw emptyAssortment();
        ids = new HashSet<>();
        for (var product : products) ids.add(product.id);

        Map<Long, Labels> labels = new HashMap<>();
        for (var item : entities.createQuery("""
                select p.id, coalesce(nullif(trim(nl.name), ''), nullif(trim(en.name), ''), f.name),
                       coalesce(c.name, f.categoryName)
                from ProductEntity p left join ProductFamilyEntity f on f.id = p.familyId
                left join f.texts nl on nl.language = :dutch left join f.texts en on en.language = :english
                left join CategoryEntity c on c.id = p.categoryId
                where p.id in :ids
                """, Labels.class).setParameter("dutch", Language.NL).setParameter("english", Language.EN)
                .setParameter("ids", ids).getResultList()) {
            labels.put(item.productId(), item);
        }
        Map<Long, ProductChannelPriceEntity> general = new HashMap<>();
        for (var price : entities.createQuery("""
                from ProductChannelPriceEntity p where p.channel = 'TICA' and p.productId in :ids
                """, ProductChannelPriceEntity.class).setParameter("ids", ids).getResultList())
            general.put(price.productId, price);

        Map<String, byte[]> thumbnails = new HashMap<>();
        Map<Long, String> pictures = pictures(ids, thumbnails);
        List<Row> rows = new ArrayList<>();
        for (var product : products) {
            var price = ProductChannelPriceService.locationPrice(point, localPrices.get(product.id),
                    ProductChannelPriceService.dto(general.get(product.id)));
            var label = labels.get(product.id);
            var level = levels.get(product.id);
            var pack = product.packaging();
            int quantity = level == null ? 0 : level.quantity;
            String unit = pack.soldAsDisplay() ? (quantity == 1 ? "display" : "displays")
                    : UnitNames.noun(pack.unitKey(), quantity, Language.NL);
            String ean = first(product.canonicalBarcode, product.barcodeInner);
            String innerBarcode = product.barcodeInner == null || product.barcodeInner.isBlank()
                    || product.barcodeInner.strip().equals(ean.strip()) ? null : product.barcodeInner;
            var nl = product.texts.stream().filter(t -> t.language == Language.NL).findFirst().orElse(null);
            rows.add(new Row(product.sku, withoutColour(publicNames.name(product, Language.NL), product), label.family(), label.category(),
                    first(nl == null ? null : nl.colour, product.colour), product.variantSize,
                    first(nl == null ? null : nl.description, product.description),
                    ean, pictures.get(product.id), price.priceExclVat(), priceUnit(price, pack), source(price),
                    quantity, level == null || level.loosePieces == null ? 0 : level.loosePieces, unit,
                    new Dimensions(product.productLengthCm, product.productWidthCm, product.productHeightCm, product.productWeightKg),
                    pack, product.barcodeOuter, product.carton(), product.hsCode, innerBarcode,
                    cartonStock(quantity, product.carton(), pack)));
        }
        var alphabet = Comparator.nullsLast(Collator.getInstance(Language.NL.locale()));
        rows.sort(Comparator.comparing((Row row) -> first(row.familyName(), row.productName()), alphabet)
                .thenComparing(Row::colour, alphabet).thenComparing(Row::variantSize, alphabet).thenComparing(Row::sku, alphabet));
        String code = point.code.replaceAll("[^A-Za-z0-9_-]+", "-");
        return new Data(point.name, "ENROSED-TICA-" + (code.isBlank() ? point.id : code) + "-productlijst.pdf",
                rows, thumbnails);
    }

    private void addPreviouslyStocked(long locationId, Set<Long> ids) {
        // The before-balance is after minus delta. This also covers a seeded balance whose only movement
        // is the final sale/transfer; a zero-to-zero count and a negative balance's loose remainder do not qualify.
        // Damage reported on arrival is a note against the receipt, without a deduction from the shelf.
        ids.addAll(entities.createQuery("""
                select distinct m.productId from StockMovementEntity m where m.locationId = :point and (
                    m.quantityAfter > 0 or (m.quantityAfter = 0 and coalesce(m.loosePiecesAfter, 0) > 0)
                    or ((m.quantityAfter > m.delta or (m.quantityAfter = m.delta and
                          coalesce(m.loosePiecesAfter, 0) > coalesce(m.looseDelta, 0)))
                        and (m.kind <> 'DAMAGED' or m.purchaseOrderId is not null or not exists (
                            select 1 from PurchaseOrderLineEntity line where line.productId = m.productId
                            and line.order.receivingLocationId = :point and line.order.number = m.reference
                            and line.damagedQuantity > 0))))
                """, Long.class).setParameter("point", locationId).getResultList());
        // Booked counts can outlive an ordinary editable ledger line; open counts are only drafts.
        ids.addAll(entities.createQuery("""
                select distinct line.productId from StockCountLineEntity line
                join StockCountEntity sheet on sheet.id = line.countId
                where sheet.locationId = :point and sheet.status = 'GEBOEKT' and line.bookedAt is not null
                and (line.bookedQuantity > 0 or line.liveAtBooking > 0)
                """, Long.class).setParameter("point", locationId).getResultList());
    }

    private static UnprocessableBusinessRuleException emptyAssortment() {
        return new UnprocessableBusinessRuleException(
                "Dit verkooppunt heeft nu en vroeger geen voorraad gehad. Kies zelf producten.");
    }

    private static String priceUnit(ProductChannelPriceService.Price price, Packaging pack) {
        if (price.unit() == null) return null;
        return switch (price.unit()) {
            case PIECE -> UnitNames.per(pack.unitKey(), Language.NL);
            case DISPLAY -> "per display";
            case TICA_ARTICLE -> "per TICA-artikel";
        };
    }

    private static String source(ProductChannelPriceService.Price price) {
        if (price.priceExclVat() == null) return null;
        if (!price.inherited()) return "Locatieprijs";
        return "TICA".equals(price.source()) ? "Algemene TICA-prijs uit verkoop" : "Algemene TICA-prijs";
    }

    /** Prefer a catalogue lead, then the SKU's usual main image. A missing blob can fall back to another real photo. */
    private Map<Long, String> pictures(Set<Long> ids, Map<String, byte[]> thumbnails) {
        List<ImageOption> options = new ArrayList<>(entities.createQuery("""
                select p.id, f.smallStorageKey, coalesce(f.largeStorageKey, ph.storageKey),
                       case when locate('CATALOGUE', ph.leadRoles) > 0 then 0
                            when locate('WEBSITE', ph.leadRoles) > 0 then 1
                            when ph.familyPhotoId is not null then 2 else 3 end
                from ProductPhotoEntity ph join ph.product p
                left join ProductFamilyPhotoEntity f on f.id = ph.familyPhotoId
                where p.id in :ids and (ph.familyPhotoId is null or (f.family.id = p.familyId
                      and (f.variantProduct.id is null or f.variantProduct.id = p.id)))
                order by p.id, ph.position, ph.id
                """, ImageOption.class).setParameter("ids", ids).getResultList());
        // A newly uploaded family image may already belong to this SKU before a product projection exists.
        options.addAll(entities.createQuery("""
                select p.id, f.smallStorageKey, f.largeStorageKey,
                       case when f.variantProduct.id = p.id then 4 else 5 end
                from ProductEntity p join ProductFamilyPhotoEntity f on f.family.id = p.familyId
                where p.id in :ids and (f.variantProduct.id = p.id or (f.variantProduct.id is null
                      and nullif(trim(f.variantExternalId), '') is null and nullif(trim(f.variantColor), '') is null))
                order by p.id, f.position, f.id
                """, ImageOption.class).setParameter("ids", ids).getResultList());
        options.sort(Comparator.comparingInt(ImageOption::priority));
        Map<Long, LinkedHashSet<String>> paths = new HashMap<>();
        for (var image : options) {
            var keys = paths.computeIfAbsent(image.productId(), unused -> new LinkedHashSet<>());
            if (image.small() != null && !image.small().isBlank()) keys.add(image.small());
            if (image.original() != null && !image.original().isBlank()) keys.add(image.original());
        }
        Map<Long, String> chosen = new HashMap<>();
        Set<String> attempted = new HashSet<>();
        while (true) {
            Set<String> next = new HashSet<>();
            paths.forEach((product, optionsForProduct) -> {
                if (chosen.containsKey(product)) return;
                for (String key : optionsForProduct) {
                    if (thumbnails.containsKey(key)) { chosen.put(product, key); break; }
                    if (!attempted.contains(key)) { next.add(key); break; }
                }
            });
            if (next.isEmpty()) return chosen;
            attempted.addAll(next);
            // Fetch only the currently preferred keys. Stream scalar blobs so the persistence context does not retain originals.
            var query = entities.createQuery("select b.storageKey, b.data from PhotoBlobEntity b where b.storageKey in :keys",
                    StoredImage.class).setParameter("keys", next).setHint("org.hibernate.fetchSize", 4);
            try (var blobs = query.getResultStream()) {
                blobs.forEach(blob -> {
                    byte[] thumbnail = ProductListPdf.thumbnail(blob.bytes());
                    if (thumbnail != null) thumbnails.put(blob.key(), thumbnail);
                });
            }
        }
    }

    private static final java.util.regex.Pattern TRAILING_BRACKET = java.util.regex.Pattern.compile("\\s*\\(([^()]*)\\)\\s*$");

    /**
     * Stock in full omdozen, the rest in the stock unit: "3" or "3 + 5 displays los".
     * Carton content counts the same unit as the stock; no line without a real carton of 2 or more.
     */
    static String cartonStock(int stock, Carton carton, Packaging pack) {
        if (carton == null || carton.piecesPerCarton() < 2 || stock <= 0) return null;
        int full = stock / carton.piecesPerCarton();
        int rest = stock % carton.piecesPerCarton();
        if (rest == 0) return String.valueOf(full);
        String unit = pack.soldAsDisplay() ? (rest == 1 ? "display" : "displays")
                : UnitNames.noun(pack.unitKey(), rest, Language.NL);
        return full + " + " + rest + " " + unit + " los";
    }

    /** The list shows the colour on its own "Kleur" line, so a trailing "(colour)" in the name is dropped. Other brackets stay. */
    static String withoutColour(String name, ProductEntity product) {
        if (name == null) return null;
        var bracket = TRAILING_BRACKET.matcher(name);
        if (!bracket.find()) return name;
        String inside = bracket.group(1).strip();
        boolean colour = inside.equalsIgnoreCase(product.colour == null ? "" : product.colour.strip())
                || product.texts.stream().anyMatch(t -> t.colour != null && inside.equalsIgnoreCase(t.colour.strip()));
        String shorter = name.substring(0, bracket.start()).strip();
        return colour && !shorter.isEmpty() ? shorter : name;
    }

    private static String first(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
