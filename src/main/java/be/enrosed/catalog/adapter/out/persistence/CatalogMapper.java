package be.enrosed.catalog.adapter.out.persistence;

import be.enrosed.catalog.domain.*;
import be.enrosed.shared.Language;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Translates between the JPA entities and the domain records.
 *
 * Deliberately by hand: the domain must not be welded to Hibernate, and
 * this keeps visible which database field ends up where.
 */
final class CatalogMapper {

    private CatalogMapper() {}

    static Photo toDomain(ProductPhotoEntity photo) {
        return new Photo(photo.id, photo.storageKey, photo.originalFilename,
                photo.contentType, photo.sizeBytes, photo.widthPx, photo.heightPx,
                photo.position, photo.familyPhotoId, leadRoles(photo.leadRoles));
    }

    static Product toDomain(ProductEntity entity) {
        List<Photo> photos = new ArrayList<>();
        for (ProductPhotoEntity photo : entity.photos) {
            photos.add(toDomain(photo));
        }
        List<ProductText> texts = new ArrayList<>();
        for (ProductTextEntity text : entity.texts) {
            /* A row may now exist only for independently managed website copy.
               The operational Product aggregate must not expose such a row as an
               empty document translation and then accidentally erase it on PUT. */
            if (hasDocumentText(text)) {
                texts.add(new ProductText(text.language, text.name, text.description,
                        text.colour));
            }
        }
        return new Product(
                entity.id,
                entity.sku,
                entity.name,
                new Dimensions(entity.productLengthCm, entity.productWidthCm, entity.productHeightCm,
                        entity.productWeightKg),
                packaging(entity),
                entity.colour,
                entity.variantSize,
                entity.colourHex,
                entity.description,
                entity.categoryId,
                entity.supplierId,
                entity.supplierNote,
                entity.active,
                entity.familyId,
                entity.canonicalVariantKey,
                entity.canonicalBarcode,
                entity.variantPosition,
                entity.inventoryKnown,
                entity.familyKey,
                entity.publicHandle,
                entity.websiteStatus == null ? PublicationState.DRAFT : entity.websiteStatus,
                entity.orderAppStatus == null ? PublicationState.DRAFT : entity.orderAppStatus,
                new Barcodes(entity.barcodeInner, entity.barcodeOuter),
                entity.hsCode,
                carton(entity),
                entity.exwPrice,
                entity.exwCurrency,
                entity.extraUnitCost,
                entity.landedCostEur,
                entity.landedCostSource,
                entity.markupPct,
                entity.fixedSalesPriceEur,
                entity.stockQuantity,
                photos,
                texts,
                entity.demo);
    }

    /** The packaging of a row as the domain reads it; public projections that work on rows use it too. */
    static Packaging packaging(ProductEntity entity) {
        return new Packaging(entity.packagingKind == null ? PackagingKind.NONE : entity.packagingKind,
                new Dimensions(entity.packagingLengthCm, entity.packagingWidthCm,
                        entity.packagingHeightCm, entity.packagingWeightKg),
                entity.packagingBarcode, entity.packagingPiecesPerUnit, entity.packagingSalesUnit,
                entity.packagingUnitKey, OrderStep.parse(entity.packagingOrderStep));
    }

    static Carton carton(ProductEntity entity) {
        return new Carton(new Dimensions(entity.cartonLengthCm, entity.cartonWidthCm, entity.cartonHeightCm),
                entity.piecesPerCarton, entity.cartonWeightKg,
                entity.piecesPerHc, entity.piecesPer20Ft);
    }

    static void apply(Product product, ProductEntity entity) {
        boolean publicNameInherited = blank(entity.publicName)
                || sameText(entity.publicName, entity.name);
        entity.sku = product.sku();
        entity.name = blankToNull(product.name());
        if (publicNameInherited) entity.publicName = entity.name;

        Dimensions size = product.dimensions() == null ? Dimensions.empty() : product.dimensions();
        entity.productLengthCm = size.lengthCm();
        entity.productWidthCm = size.widthCm();
        entity.productHeightCm = size.heightCm();
        entity.productWeightKg = size.weightKg();

        Packaging packaging = product.packaging();
        entity.packagingKind = packaging.kind();
        Dimensions packagingSize = packaging.isPresent() ? packaging.dimensions() : Dimensions.empty();
        entity.packagingLengthCm = packagingSize.lengthCm();
        entity.packagingWidthCm = packagingSize.widthCm();
        entity.packagingHeightCm = packagingSize.heightCm();
        entity.packagingWeightKg = packaging.isPresent() ? packagingSize.weightKg() : null;
        entity.packagingBarcode = packaging.barcode();
        entity.packagingPiecesPerUnit = packaging.isPresent() ? packaging.piecesPerUnit() : null;
        entity.packagingSalesUnit = packaging.salesUnit();
        /* Like the sales unit, the name of one piece survives "no packaging". */
        entity.packagingUnitKey = packaging.unitKey();
        /* The step too; as given, so a product nobody set stays on the default carton. */
        entity.packagingOrderStep = packaging.requestedOrderStep() == null
                ? null : packaging.requestedOrderStep().name();

        entity.colour = product.colour();
        entity.variantSize = blankToNull(product.variantSize());
        /* A standard colour name carries its own swatch; only an explicit
           sample overrides it. Applied here so every write path - editor,
           copy, CSV import - agrees. */
        String swatch = be.enrosed.shared.ColourSwatches.orDefault(
                blankToNull(product.colourHex()), product.colour());
        entity.colourHex = swatch == null ? null : swatch.toUpperCase();
        entity.description = blankToNull(product.description());
        entity.categoryId = product.categoryId();
        entity.supplierId = product.supplierId();
        entity.supplierNote = blankToNull(product.supplierNote());
        entity.active = product.active();
        entity.demo = product.demo();
        entity.familyId = product.familyId();
        entity.canonicalVariantKey = blankToNull(product.canonicalVariantKey());
        entity.canonicalBarcode = blankToNull(product.canonicalBarcode());
        entity.variantPosition = product.variantPosition();
        entity.inventoryKnown = product.inventoryKnown();
        entity.familyKey = blankToNull(product.familyKey());
        entity.publicHandle = blankToNull(product.publicHandle());
        entity.websiteStatus = product.publicationState(CatalogChannel.WEBSITE);
        entity.orderAppStatus = product.publicationState(CatalogChannel.ORDER_APP);

        Barcodes codes = product.barcodes() == null ? Barcodes.none() : product.barcodes();
        entity.barcodeInner = blankToNull(codes.inner());
        entity.barcodeOuter = blankToNull(codes.outer());
        entity.hsCode = blankToNull(product.hsCode());

        Carton carton = product.carton() == null ? Carton.empty() : product.carton();
        Dimensions cartonSize = carton.dimensions() == null ? Dimensions.empty() : carton.dimensions();
        entity.cartonLengthCm = cartonSize.lengthCm();
        entity.cartonWidthCm = cartonSize.widthCm();
        entity.cartonHeightCm = cartonSize.heightCm();
        entity.piecesPerCarton = carton.piecesPerCarton();
        entity.cartonWeightKg = carton.weightKg();
        entity.piecesPerHc = carton.piecesPerHc();
        entity.piecesPer20Ft = carton.piecesPer20Ft();

        entity.exwPrice = product.exwPrice();
        entity.exwCurrency = product.exwCurrency();
        entity.extraUnitCost = product.extraUnitCost();
        entity.landedCostEur = product.landedCostEur();
        entity.landedCostSource = product.landedCostSource();
        entity.markupPct = product.markupPct();
        entity.fixedSalesPriceEur = product.fixedSalesPriceEur();
        entity.stockQuantity = product.stockQuantity();
    }

    /**
     * Updates the translations: one row per language, empty rows disappear.
     *
     * A language whose fields were all cleared is dropped rather than left
     * as an empty row - otherwise the table grows rows that say nothing and
     * the translation status counts wrong.
     */
    static void applyTexts(Product product, ProductEntity entity) {
        Map<Language, ProductText> wanted = new LinkedHashMap<>();
        for (ProductText text : product.texts()) {
            if (text != null && text.language() != null && !text.isEmpty()) {
                wanted.put(text.language(), text);
            }
        }

        entity.texts.removeIf(existing -> {
            if (wanted.containsKey(existing.language)) return false;
            if (blank(existing.publicName)) return true;
            clearDocumentText(existing);
            return false;
        });

        for (ProductTextEntity existing : entity.texts) {
            ProductText text = wanted.remove(existing.language);
            if (text == null) continue; // public-only row
            boolean publicNameInherited = blank(existing.publicName)
                    || sameText(existing.publicName, existing.name);
            existing.name = blankToNull(text.name());
            existing.description = blankToNull(text.description());
            existing.colour = blankToNull(text.colour());
            /* The Maat is language-neutral: a legacy per-language copy is cleared on save. */
            existing.variantSize = null;
            if (publicNameInherited) existing.publicName = existing.name;
        }

        for (ProductText text : wanted.values()) {
            ProductTextEntity added = new ProductTextEntity();
            added.product = entity;
            added.language = text.language();
            added.name = blankToNull(text.name());
            added.publicName = added.name;
            added.description = blankToNull(text.description());
            added.colour = blankToNull(text.colour());
            entity.texts.add(added);
        }
    }

    /** Updates the photo series: new ones in, vanished ones out, order kept. */
    static void applyPhotos(Product product, ProductEntity entity) {
        List<Photo> wanted = product.photos();

        entity.photos.removeIf(existing -> wanted.stream()
                .noneMatch(photo -> photo.id() != null && photo.id().equals(existing.id)));

        for (Photo photo : wanted) {
            ProductPhotoEntity target = entity.photos.stream()
                    .filter(existing -> photo.id() != null && photo.id().equals(existing.id))
                    .findFirst()
                    .orElse(null);
            if (target == null) {
                target = new ProductPhotoEntity();
                target.product = entity;
                entity.photos.add(target);
            }
            target.storageKey = photo.storageKey();
            target.originalFilename = photo.originalFilename();
            target.contentType = photo.contentType();
            target.sizeBytes = photo.sizeBytes();
            target.widthPx = photo.widthPx();
            target.heightPx = photo.heightPx();
            target.position = photo.position();
            target.familyPhotoId = photo.familyPhotoId();
            target.leadRoles = photo.leadFor().isEmpty() ? null : photo.leadFor().stream()
                    .map(Enum::name).sorted().collect(java.util.stream.Collectors.joining(","));
        }
        entity.photos.sort((a, b) -> Integer.compare(a.position, b.position));
    }

    /** "WEBSITE,CATALOGUE" back into roles; an unknown word is ignored rather than fatal. */
    static java.util.Set<be.enrosed.catalog.domain.PhotoRole> leadRoles(String stored) {
        if (stored == null || stored.isBlank()) return java.util.Set.of();
        java.util.Set<be.enrosed.catalog.domain.PhotoRole> roles = new java.util.HashSet<>();
        for (String word : stored.split(",")) {
            try {
                roles.add(be.enrosed.catalog.domain.PhotoRole.valueOf(word.strip()));
            } catch (IllegalArgumentException ignored) {
                /* A role this version does not know stays in the column untouched. */
            }
        }
        return roles;
    }

    static Category toDomain(CategoryEntity entity) {
        List<CategoryText> texts = entity.texts.stream()
                .map(text -> new CategoryText(text.language, text.name, text.description,
                        text.eyebrow, text.mobileName, text.navigationName, text.footerName))
                .toList();
        List<Photo> photos = entity.photos.stream()
                .sorted(java.util.Comparator.comparingInt(photo -> photo.position))
                .map(photo -> new Photo(photo.id, photo.storageKey, photo.originalFilename,
                        photo.contentType, photo.sizeBytes, photo.widthPx, photo.heightPx, photo.position))
                .toList();
        return new Category(entity.id, entity.code, entity.name, entity.description,
                entity.eyebrow, entity.position, entity.mobileName, entity.navigationName,
                entity.footerName, entity.featuredProductId, texts, entity.revision, photos);
    }

    static void apply(Category category, CategoryEntity entity) {
        entity.code = category.code();
        entity.name = category.name();
        entity.description = category.description();
        entity.eyebrow = blankToNull(category.eyebrow());
        entity.position = category.position();
        entity.mobileName = blankToNull(category.mobileName());
        entity.navigationName = blankToNull(category.navigationName());
        entity.footerName = blankToNull(category.footerName());
        entity.featuredProductId = category.featuredProductId();
        applyCategoryTexts(category, entity);
    }

    private static void applyCategoryTexts(Category category, CategoryEntity entity) {
        Map<Language, CategoryText> wanted = new LinkedHashMap<>();
        for (CategoryText text : category.texts()) {
            if (text != null && text.language() != null && !text.isEmpty()) {
                if (wanted.put(text.language(), text) != null) {
                    throw new be.enrosed.shared.BusinessRuleException(
                            "Elke categorietaal mag exact één keer voorkomen");
                }
            }
        }
        entity.texts.removeIf(existing -> !wanted.containsKey(existing.language));
        for (CategoryTextEntity existing : entity.texts) {
            CategoryText text = wanted.remove(existing.language);
            existing.name = blankToNull(text.name());
            existing.description = blankToNull(text.description());
            existing.eyebrow = blankToNull(text.eyebrow());
            existing.mobileName = blankToNull(text.mobileName());
            existing.navigationName = blankToNull(text.navigationName());
            existing.footerName = blankToNull(text.footerName());
        }
        for (CategoryText text : wanted.values()) {
            CategoryTextEntity added = new CategoryTextEntity();
            added.category = entity;
            added.language = text.language();
            added.name = blankToNull(text.name());
            added.description = blankToNull(text.description());
            added.eyebrow = blankToNull(text.eyebrow());
            added.mobileName = blankToNull(text.mobileName());
            added.navigationName = blankToNull(text.navigationName());
            added.footerName = blankToNull(text.footerName());
            entity.texts.add(added);
        }
    }

    static HsCode toDomain(HsCodeEntity entity) {
        return new HsCode(entity.id, entity.code, entity.description, entity.dutyRatePct);
    }

    static void apply(HsCode hsCode, HsCodeEntity entity) {
        entity.code = hsCode.code();
        entity.description = hsCode.description();
        entity.dutyRatePct = hsCode.dutyRatePct();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static boolean sameText(String first, String second) {
        return first != null && second != null
                && first.strip().equalsIgnoreCase(second.strip());
    }

    /** A legacy per-language Maat is not document text: the Maat is language-neutral. */
    private static boolean hasDocumentText(ProductTextEntity text) {
        return !blank(text.name) || !blank(text.description) || !blank(text.colour);
    }

    private static void clearDocumentText(ProductTextEntity text) {
        text.name = null;
        text.description = null;
        text.colour = null;
        text.variantSize = null;
    }
}
