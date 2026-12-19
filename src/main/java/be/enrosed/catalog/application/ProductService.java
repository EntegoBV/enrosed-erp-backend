package be.enrosed.catalog.application;

import be.enrosed.catalog.adapter.out.persistence.CanonicalCatalogDaos;
import be.enrosed.catalog.adapter.out.persistence.ProductFamilyEntity;
import be.enrosed.catalog.application.port.out.PhotoStorage;
import be.enrosed.catalog.application.port.out.ProductRepository;
import be.enrosed.catalog.application.port.out.ProductSupplierRepository;
import be.enrosed.catalog.domain.Barcodes;
import be.enrosed.catalog.domain.CatalogChannel;
import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.catalog.domain.Photo;
import be.enrosed.catalog.domain.PhotoRole;
import be.enrosed.catalog.domain.Packaging;
import be.enrosed.catalog.domain.PackagingKind;
import be.enrosed.catalog.domain.ProductCostBasis;
import be.enrosed.catalog.domain.ProductCostBreakdown;
import be.enrosed.catalog.domain.Product;
import be.enrosed.catalog.domain.ProductSupplier;
import be.enrosed.catalog.domain.ProductText;
import be.enrosed.catalog.domain.PurchaseMirror;
import be.enrosed.catalog.domain.PublicationState;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.Language;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.UnitNames;
import be.enrosed.shared.audit.ActivityChangeDto;
import be.enrosed.shared.audit.ActivityChangeSet;
import be.enrosed.shared.audit.ActivityLogService;
import be.enrosed.shared.security.ActorRef;
import be.enrosed.push.StaffActionPushNotifier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import be.enrosed.catalog.adapter.out.persistence.CategoryEntity;
import be.enrosed.catalog.adapter.out.persistence.CatalogDaos;
import jakarta.enterprise.inject.Instance;
import be.enrosed.shared.security.CurrentActor;
import be.enrosed.catalog.domain.StockBatchContext;
import be.enrosed.catalog.domain.StockMovement;
import be.enrosed.catalog.application.port.out.StockLedger;
import be.enrosed.media.MediaLegacySourceType;
import be.enrosed.media.MediaService;
import be.enrosed.media.MediaTargetType;
import jakarta.transaction.Transactional;

import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Everything that happens to a product.
 *
 * The photo series hangs off it too: the file goes to storage, the order and
 * the metadata stay with the product. The first photo is the primary one and
 * appears on lists and documents.
 */
@ApplicationScoped
public class ProductService {

    private static final String ACTIVITY_ENTITY = "PRODUCT";

    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(ProductService.class);

    private final ProductRepository products;
    private final PhotoStorage photoStorage;
    private final ProductValidator validator;
    private final CanonicalCatalogDaos.Families families;
    private final ProductFamilyWriteGuard familyWrites;
    private final FamilyPhotoCompatibilityService familyPhotos;

    @Inject
    WebsiteRebuildService websiteRebuild;

    /* The stock book and who writes in it; pure unit tests run without either. */
    @Inject
    Instance<StockLedger> ledger;
    @Inject
    Instance<CurrentActor> actor;

    /** The line of costs over time; absent in the pure unit tests. */
    @Inject
    Instance<ProductCostHistoryService> costHistory;
    @Inject
    Instance<ActivityLogService> activity;
    @Inject
    Event<StaffActionPushNotifier.Ready> staffPush;
    @Inject
    Event<ProductPhotoCleanup.DeleteReady> photoDeleteCleanup;
    @Inject
    Event<ProductPhotoCleanup.UploadReady> photoUploadCleanup;
    /* Stock per location; pure unit tests run on the single figure. */
    @Inject
    Instance<StockService> stock;
    /* Moving a series to another category; absent in pure unit tests. */
    @Inject
    Instance<CatalogDaos.Categories> categoryDao;
    @Inject
    Instance<FamilyCollectionAlignmentService> familyCollections;
    @Inject
    Instance<FamilyMemberCacheService> familyMembers;
    @Inject
    Instance<FeaturedProductSelectionService> featuredProducts;
    /* The company's free EAN list; a saved product's codes leave it. */
    @Inject
    Instance<BarcodePoolService> barcodePool;
    /* Supplier-agreement history owns separate photo rows and blobs. */
    @Inject
    Instance<ProductSupplierAgreementPhotoService> supplierAgreementPhotos;
    @Inject
    Instance<ProductSupplierAgreementService> supplierAgreements;
    @Inject
    Instance<MediaService> mediaRegistry;
    @Inject
    Instance<PublishedFamilyGalleryGuard> publishedFamilyGallery;
    /* The suppliers of a product; pure unit tests run without it and keep today's behaviour. */
    @Inject
    Instance<ProductSupplierRepository> productSuppliers;

    @Inject
    public ProductService(
            ProductRepository products, PhotoStorage photoStorage, ProductValidator validator,
            CanonicalCatalogDaos.Families families,
            ProductFamilyWriteGuard familyWrites,
            FamilyPhotoCompatibilityService familyPhotos) {
        this.products = products;
        this.photoStorage = photoStorage;
        this.validator = validator;
        this.families = families;
        this.familyWrites = familyWrites;
        this.familyPhotos = familyPhotos;
    }

    /** Test compatibility for pure domain tests that do not share family photo blobs. */
    public ProductService(ProductRepository products, PhotoStorage photoStorage,
                          ProductValidator validator) {
        this(products, photoStorage, validator, null, null, null);
    }

    public List<Product> forPricing(java.util.Collection<Long> ids) {
        return products.findAllById(ids);
    }

    public List<Product> list() {
        return products.findAll();
    }

    /**
     * Products an anonymous website visitor may put on a quote request.
     *
     * The canonical family is the publication aggregate for the current
     * website catalogue. Flat products created before families existed keep
     * their own WEBSITE state as a safe compatibility path. Demo pieces are
     * never orderable, even when stale data accidentally left one published.
     */
    public List<Product> websiteOrderableProducts() {
        return products.findAll().stream()
                .filter(Product::active)
                .filter(product -> !product.demo())
                .filter(this::isWebsitePublished)
                .toList();
    }

    private boolean isWebsitePublished(Product product) {
        if (product.familyId() == null) {
            return product.isPublishedTo(CatalogChannel.WEBSITE);
        }
        if (families == null) return false;
        ProductFamilyEntity family = families.findById(product.familyId());
        return family != null && family.active
                && family.websiteStatus == PublicationState.PUBLISHED;
    }

    /** The products supplierId makes (its rows plus legacy products); see {@link #offeredBy}. */
    public List<Product> listBySupplier(long supplierId) {
        return offeredBy(supplierId).stream().map(Offered::product).toList();
    }

    /** A product and what one supplier offers it at (its row, or a legacy offer computed from the product). */
    public record Offered(Product product, ProductSupplier offer) {}

    /**
     * Products supplierId makes: rows of it whose product exists (active or inactive) plus legacy products whose own
     * supplier it is and that have no row of it; loaded with findBySupplier(supplierId) + findAllById(row product ids).
     */
    public List<Offered> offeredBy(long supplierId) {
        List<Product> own = products.findBySupplier(supplierId);
        if (!rowsResolvable()) {
            return own.stream().map(product -> new Offered(product, ProductSupplier.preferredOf(product))).toList();
        }
        List<ProductSupplier> rowsOfSupplier = productSuppliers.get().findBySupplier(supplierId);
        Map<Long, Product> byId = new LinkedHashMap<>();
        own.forEach(product -> byId.put(product.id(), product));
        Set<Long> missing = rowsOfSupplier.stream().map(ProductSupplier::productId)
                .filter(productId -> !byId.containsKey(productId))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        products.findAllById(missing).forEach(product -> byId.put(product.id(), product));
        return ProductSupplierOffers.of(supplierId, byId.values(), rowsOfSupplier).entrySet().stream()
                .map(entry -> new Offered(byId.get(entry.getKey()), entry.getValue()))
                .toList();
    }

    /** Family + product locks as update() takes them; returns the product as it is now. */
    @Transactional(Transactional.TxType.MANDATORY)
    public Product lockForPurchaseWrite(long productId) {
        Product observed = get(productId);
        lockFamilies(observed.familyId());
        if (familyWrites != null) {
            Long lockedFamilyId = familyWrites.lockProduct(productId);
            if (!Objects.equals(lockedFamilyId, observed.familyId())) {
                throw new BusinessRuleException(
                        "Product is gelijktijdig naar een andere familie verplaatst; laad het opnieuw");
            }
        }
        return get(productId);
    }

    /**
     * Writes only the five mirror columns (updatePurchaseMirror). No validator, no ensurePublishable, no website
     * rebuild, no activity. When supplierId changes it first calls supplierAgreements.beforeProductChange(before, after).
     */
    @Transactional(Transactional.TxType.MANDATORY)
    public void writePurchaseMirror(long productId, PurchaseMirror mirror) {
        Product before = get(productId);
        if (PurchaseMirror.of(before).sameAs(mirror)) return;
        if (!Objects.equals(before.supplierId(), mirror.supplierId())
                && supplierAgreements != null && supplierAgreements.isResolvable()) {
            supplierAgreements.get().beforeProductChange(before, before.withPurchaseMirror(mirror));
        }
        products.updatePurchaseMirror(productId, mirror);
    }

    private boolean rowsResolvable() {
        return productSuppliers != null && productSuppliers.isResolvable();
    }

    private static <T> T keep(T requested, T current) {
        return requested != null ? requested : current;
    }

    public Product get(long id) {
        return products.findById(id).orElseThrow(() -> new NotFoundException("Product", id));
    }

    /** Explicit groups that may be copied between colour/size variants. */
    public enum SharedField {
        NAME,
        DESCRIPTION,
        DIMENSIONS,
        PACKAGING,
        CARTON,
        PURCHASE_PRICE,
        SALES_PRICE,
        HS_CODE,
        /** The agreement with the supplier; only copied between colours bought from the same supplier. */
        SUPPLIER_NOTE
    }

    public record SharedFieldsResult(List<Long> updatedProductIds, int updatedProducts) {
        public SharedFieldsResult {
            updatedProductIds = updatedProductIds == null
                    ? List.of() : List.copyOf(updatedProductIds);
        }
    }

    @Transactional
    public Product create(Product product) {
        Product withSku = product.sku() == null || product.sku().isBlank()
                ? product.withSku(nextSku())
                : product;
        Product prepared = withSku.withSupplierNote(normalizeOptional(withSku.supplierNote()))
                .withPublicationMetadata(
                normalizeOptional(withSku.familyKey()), normalizeHandle(withSku.publicHandle()),
                withSku.websiteStatus() == null ? PublicationState.DRAFT : withSku.websiteStatus(),
                withSku.orderAppStatus() == null ? PublicationState.DRAFT : withSku.orderAppStatus());
        lockFamilies(prepared.familyId());
        prepared = canonicalFamilyMetadata(prepared);
        prepared = assignFamilyPosition(prepared, null);
        validator.validate(prepared);
        ensureUniqueSku(prepared.sku(), null);
        ensureUniqueBarcodes(prepared, null);
        ensureUniqueHandle(prepared.publicHandle(), null);
        ensurePublishable(prepared);
        Product saved = products.save(prepared);
        if (saved.id() != null && saved.supplierId() != null && rowsResolvable()) {
            /* The product's own supplier becomes its first row, the Voorkeur. */
            ProductSupplierRules.promote(productSuppliers.get(), ProductSupplier.preferredOf(saved), Instant.now());
        }
        consumePoolCodes(saved);
        validateFamilies(prepared.familyId());
        syncFamilyPhotos(saved.id(), prepared.familyId());
        queueWebsite();
        Product created = saved.id() == null ? saved : get(saved.id());
        recordActivity(ActivityLogService.ACTION_CREATED, created, "Product aangemaakt");
        if (staffPush != null && created.id() != null) {
            staffPush.fire(StaffActionPushNotifier.Ready.productCreated(
                    created.id(), created.name(), created.sku(), currentActor()));
        }
        return created;
    }

    @Transactional
    public Product update(long id, Product changes) {
        return update(id, changes, false);
    }

    /**
     * Copies only explicitly selected operational fields from one family member to selected
     * siblings. The family and every product row are locked before their membership is checked
     * again. All candidates are validated before the first save, so one invalid target rolls the
     * complete command back instead of leaving half a colour series changed.
     */
    @Transactional
    public SharedFieldsResult applySharedFields(
            long sourceId,
            Long expectedFamilyId,
            List<Long> requestedTargetIds,
            Set<SharedField> requestedFields) {
        if (expectedFamilyId == null) {
            throw new BusinessRuleException("De verwachte productfamilie is verplicht");
        }
        if (requestedTargetIds == null || requestedTargetIds.isEmpty()) {
            throw new BusinessRuleException("Kies minstens één kleur of maat om bij te werken");
        }
        if (requestedFields == null || requestedFields.isEmpty()) {
            throw new BusinessRuleException("Kies minstens één gedeeld veld om toe te passen");
        }
        if (requestedFields.stream().anyMatch(Objects::isNull)) {
            throw new BusinessRuleException("Elk gedeeld veld moet een geldige naam hebben");
        }
        if (requestedTargetIds.stream().anyMatch(Objects::isNull)) {
            throw new BusinessRuleException("Elk doelproduct moet een geldig product-id hebben");
        }

        LinkedHashSet<Long> uniqueTargetIds = new LinkedHashSet<>(requestedTargetIds);
        if (uniqueTargetIds.size() != requestedTargetIds.size()) {
            throw new BusinessRuleException("Een doelproduct mag maar één keer voorkomen");
        }
        if (uniqueTargetIds.contains(sourceId)) {
            throw new BusinessRuleException("Het bronproduct kan niet ook een doelproduct zijn");
        }
        List<Long> targetIds = uniqueTargetIds.stream().sorted().toList();
        Set<SharedField> fields = Set.copyOf(requestedFields);

        /* Observe first so every potentially involved family can be locked in canonical order.
           Membership is authoritative only after the product locks below are held. */
        Product observedSource = get(sourceId);
        List<Product> observedTargets = targetIds.stream().map(this::get).toList();
        if (familyWrites != null) {
            List<Long> familyIds = new ArrayList<>();
            familyIds.add(expectedFamilyId);
            familyIds.add(observedSource.familyId());
            observedTargets.stream().map(Product::familyId).forEach(familyIds::add);
            familyWrites.lockFamilies(familyIds);

            List<Long> productIds = new ArrayList<>(targetIds.size() + 1);
            productIds.add(sourceId);
            productIds.addAll(targetIds);
            familyWrites.lockProducts(productIds);
        }

        Product source = get(sourceId);
        requireSharedFieldFamily(source, expectedFamilyId, "Bronproduct");
        List<Product> targets = targetIds.stream().map(this::get).toList();
        targets.forEach(target -> requireSharedFieldFamily(
                target, expectedFamilyId, "Doelproduct " + productIdentity(target)));

        /* Validate the entire prospective state before persisting any target. */
        Map<Long, Product> candidates = new LinkedHashMap<>();
        for (Product target : targets) {
            Product candidate = copySharedFields(source, target, fields);
            validator.validate(candidate);
            ensurePublishable(candidate);
            candidates.put(target.id(), candidate);
        }

        List<Long> updatedIds = new ArrayList<>();
        for (Product target : targets) {
            Product candidate = candidates.get(target.id());
            if (candidate.equals(target)) continue;

            Product saved = products.save(candidate);
            Product updated = saved.id() == null ? saved : get(saved.id());
            syncSharedPurchaseRow(source, updated, fields);
            updatedIds.add(updated.id());
            List<ActivityChangeDto> changes = productChanges(target, updated);
            if (changes.isEmpty()) {
                /* Translation-only changes are real product work too, even though their private
                   text is deliberately absent from the activity delta. */
                recordActivity(ActivityLogService.ACTION_UPDATED, updated,
                        "Gedeelde productgegevens toegepast");
            } else {
                recordActivity(ActivityLogService.ACTION_UPDATED, updated,
                        "Gedeelde productgegevens toegepast", changes);
            }
        }

        if (!updatedIds.isEmpty()) {
            if (familyWrites != null) {
                familyWrites.validateFamilies(
                        List.of(expectedFamilyId),
                        ProductFamilyWriteGuard.WriteKind.INCREMENTAL_EDIT);
            }
            queueWebsite();
        }
        return new SharedFieldsResult(updatedIds, updatedIds.size());
    }

    /** A colour bought from the source's supplier that took its price or note: its Voorkeur row follows. */
    private void syncSharedPurchaseRow(Product source, Product target, Set<SharedField> fields) {
        if (!rowsResolvable() || target.id() == null || target.supplierId() == null
                || !Objects.equals(source.supplierId(), target.supplierId())
                || !(fields.contains(SharedField.PURCHASE_PRICE) || fields.contains(SharedField.SUPPLIER_NOTE))) {
            return;
        }
        ProductSupplierRepository rows = productSuppliers.get();
        ProductSupplierRules.ensureOwnRow(rows, target, Instant.now()).ifPresent(row -> {
            if (PurchaseMirror.of(row).sameAs(PurchaseMirror.of(target))) return;
            rows.save(row.withPurchase(target.exwPrice(), target.exwCurrency(), target.extraUnitCost(),
                    target.supplierNote()));
        });
    }

    private static void requireSharedFieldFamily(
            Product product, long expectedFamilyId, String label) {
        if (product.familyId() == null) {
            throw new BusinessRuleException(label + " hoort niet bij een productfamilie");
        }
        if (!Objects.equals(product.familyId(), expectedFamilyId)) {
            throw new BusinessRuleException(
                    label + " hoort niet bij de verwachte productfamilie " + expectedFamilyId);
        }
    }

    private static String productIdentity(Product product) {
        if (product.sku() != null && !product.sku().isBlank()) return product.sku();
        if (product.name() != null && !product.name().isBlank()) return product.name();
        return "#" + product.id();
    }

    /** Build from the target and replace only whitelisted groups from the source. */
    private static Product copySharedFields(
            Product source, Product target, Set<SharedField> fields) {
        boolean name = fields.contains(SharedField.NAME);
        boolean description = fields.contains(SharedField.DESCRIPTION);
        /* A price belongs to a supplier: only colours bought from the same (preferred) supplier take it. */
        boolean samePurchasePrice = fields.contains(SharedField.PURCHASE_PRICE)
                && Objects.equals(source.supplierId(), target.supplierId());

        Packaging packaging = target.packaging();
        if (fields.contains(SharedField.PACKAGING)) {
            Packaging sourcePackaging = source.packaging();
            packaging = new Packaging(
                    sourcePackaging.kind(),
                    sourcePackaging.dimensions(),
                    target.packaging().barcode(),
                    sourcePackaging.piecesPerUnit(), sourcePackaging.salesUnit(),
                    sourcePackaging.unitKey(), sourcePackaging.requestedOrderStep());
        }

        List<ProductText> texts = name || description
                ? copySharedTexts(source, target, name, description)
                : target.texts();

        return new Product(
                target.id(),
                target.sku(),
                name ? source.name() : target.name(),
                fields.contains(SharedField.DIMENSIONS)
                        ? source.dimensions() : target.dimensions(),
                packaging,
                target.colour(),
                target.variantSize(),
                target.colourHex(),
                description ? source.description() : target.description(),
                target.categoryId(),
                target.supplierId(),
                fields.contains(SharedField.SUPPLIER_NOTE)
                        && java.util.Objects.equals(source.supplierId(), target.supplierId())
                        ? source.supplierNote() : target.supplierNote(),
                target.active(),
                target.familyId(),
                target.canonicalVariantKey(),
                target.canonicalBarcode(),
                target.variantPosition(),
                target.inventoryKnown(),
                target.familyKey(),
                target.publicHandle(),
                target.websiteStatus(),
                target.orderAppStatus(),
                target.barcodes(),
                fields.contains(SharedField.HS_CODE) ? source.hsCode() : target.hsCode(),
                fields.contains(SharedField.CARTON) ? source.carton() : target.carton(),
                samePurchasePrice ? source.exwPrice() : target.exwPrice(),
                samePurchasePrice ? source.exwCurrency() : target.exwCurrency(),
                samePurchasePrice ? source.extraUnitCost() : target.extraUnitCost(),
                target.landedCostEur(),
                target.landedCostSource(),
                fields.contains(SharedField.SALES_PRICE)
                        ? source.markupPct() : target.markupPct(),
                fields.contains(SharedField.SALES_PRICE)
                        ? source.fixedSalesPriceEur() : target.fixedSalesPriceEur(),
                target.stockQuantity(),
                target.photos(),
                texts,
                target.demo());
    }

    /**
     * Name and description may be shared; colour translations always remain attached to their
     * target variant (the Maat has none: it is language-neutral). Only filled source cells are
     * applied, so an incomplete master never erases a translation that was already present on
     * another colour.
     */
    private static List<ProductText> copySharedTexts(
            Product source, Product target, boolean copyName, boolean copyDescription) {
        Map<Language, ProductText> sourceByLanguage = source.texts().stream()
                .collect(Collectors.toMap(
                        ProductText::language,
                        text -> text,
                        (left, right) -> right,
                        () -> new EnumMap<>(Language.class)));
        Map<Language, ProductText> targetByLanguage = target.texts().stream()
                .collect(Collectors.toMap(
                        ProductText::language,
                        text -> text,
                        (left, right) -> right,
                        () -> new EnumMap<>(Language.class)));
        /* Keep the target's persisted ordering so a semantic no-op cannot become an apparent
           change merely because enum order differs. New source-only languages are appended in
           their existing source order. */
        Set<Language> languages = new LinkedHashSet<>();
        target.texts().stream().map(ProductText::language).forEach(languages::add);
        source.texts().stream().map(ProductText::language).forEach(languages::add);

        List<ProductText> result = new ArrayList<>();
        for (Language language : languages) {
            ProductText sourceText = sourceByLanguage.get(language);
            ProductText targetText = targetByLanguage.get(language);
            ProductText merged = new ProductText(
                    language,
                    copyName
                            ? filledSourceOrTarget(textName(sourceText), textName(targetText))
                            : textName(targetText),
                    copyDescription
                            ? filledSourceOrTarget(
                                    textDescription(sourceText), textDescription(targetText))
                            : textDescription(targetText),
                    targetText == null ? null : targetText.colour());
            if (!merged.isEmpty()) result.add(merged);
        }
        return List.copyOf(result);
    }

    private static String textName(ProductText text) {
        return text == null ? null : text.name();
    }

    private static String textDescription(ProductText text) {
        return text == null ? null : text.description();
    }

    private static String filledSourceOrTarget(String source, String target) {
        return source == null || source.isBlank() ? target : source;
    }

    /** Dedicated command: unlike the backward-compatible full PUT, null explicitly unlinks. */
    @Transactional
    public Product assignFamily(long id, Long familyId) {
        Product current = get(id);
        Product changes = current.withCanonicalIdentity(
                familyId, current.canonicalVariantKey(), current.canonicalBarcode(),
                current.variantPosition(), current.inventoryKnown());
        if (familyId == null) {
            changes = changes.withPublicationMetadata(
                    null, null, PublicationState.DRAFT, PublicationState.DRAFT);
        }
        return update(id, changes, true);
    }

    private Product update(long id, Product changes, boolean familyExplicit) {
        Product observed = get(id);
        Long requestedFamilyId = familyExplicit || changes.familyId() != null
                ? changes.familyId() : observed.familyId();
        lockFamilies(observed.familyId(), requestedFamilyId);
        if (familyWrites != null) {
            Long lockedFamilyId = familyWrites.lockProduct(id);
            if (!Objects.equals(lockedFamilyId, observed.familyId())) {
                throw new BusinessRuleException(
                        "Product is gelijktijdig naar een andere familie verplaatst; laad het opnieuw");
            }
        }
        Product current = get(id);
        /* Null = keep for the four purchase fields: a client that leaves them out (the suppliers editor, which edits
           them as rows) never clears them. The note keeps its own rule in supplierNoteForUpdate. */
        changes = changes.withPurchaseMirror(new PurchaseMirror(
                keep(changes.supplierId(), current.supplierId()),
                changes.supplierNote(),
                keep(changes.exwPrice(), current.exwPrice()),
                keep(changes.exwCurrency(), current.exwCurrency()),
                keep(changes.extraUnitCost(), current.extraUnitCost())));
        Product merged = mergeUpdate(current, changes, familyExplicit);
        if (supplierAgreements != null && supplierAgreements.isResolvable()) {
            supplierAgreements.get().beforeProductChange(current, merged);
        }
        if (rowsResolvable()) {
            /* The product's purchase columns copy its Voorkeur row: a changed value lands on that row (last write
               wins), a changed supplier becomes the Voorkeur. Unchanged values only heal a product without its row. */
            ProductSupplierRepository rows = productSuppliers.get();
            PurchaseMirror before = PurchaseMirror.of(current);
            PurchaseMirror after = PurchaseMirror.of(merged);
            if (after.sameAs(before)) {
                ProductSupplierRules.ensureOwnRow(rows, current, Instant.now());
            } else if (after.supplierId() != null) {
                ProductSupplier target = ProductSupplierRules.applyProductEdit(rows, current, before, after,
                        Instant.now());
                merged = merged.withPurchaseMirror(PurchaseMirror.of(target));
            }
        }
        /* A series shares one category. Changing it on one variant moves the
           whole series - the alternative, silently snapping back to the old
           category, looked like a form that does not save. Compared against
           the family, not the product: a half-moved series (one variant
           already right, the others behind) is repaired by simply saving. */
        if (merged.familyId() != null && Objects.equals(merged.familyId(), current.familyId())
                && changes.categoryId() != null) {
            moveFamilyToCategory(merged.familyId(), changes.categoryId());
        }
        merged = canonicalFamilyMetadata(merged);
        merged = assignFamilyPosition(merged, current);
        validator.validate(merged);
        ensureUniqueSku(merged.sku(), current.id());
        ensureUniqueBarcodes(merged, current.id());
        ensureUniqueHandle(merged.publicHandle(), current.id());
        ensurePublishable(merged);
        Product saved = products.save(merged);
        consumePoolCodes(saved);
        validateFamilies(current.familyId(), merged.familyId());
        syncFamilyPhotos(saved.id(), current.familyId(), merged.familyId());
        queueWebsite();
        Product updated = saved.id() == null ? saved : get(saved.id());
        List<ActivityChangeDto> changesMade = productChanges(current, updated);
        if (!changesMade.isEmpty()) {
            recordActivity(ActivityLogService.ACTION_UPDATED, updated, "Product bijgewerkt", changesMade);
        }
        return updated;
    }

    /** The photo series and purchasing-owned fields are never overwritten by a full product PUT. */
    private static Product mergeUpdate(
            Product current, Product changes, boolean familyExplicit) {
        String colour = changes.colour();
        /* Backward compatible partial PUT: null means omitted/preserve for older clients;
           an explicit blank string is the wire-level clear operation. */
        String variantSize = changes.variantSize() == null
                ? current.variantSize() : normalizeOptional(changes.variantSize());
        return new Product(
                current.id(),
                changes.sku() == null || changes.sku().isBlank() ? current.sku() : changes.sku(),
                changes.name(),
                changes.dimensions(),
                changes.packaging(),
                colour,
                variantSize,
                changes.colourHex() == null
                        ? current.colourHex() : normalizeOptional(changes.colourHex()),
                changes.description(),
                changes.categoryId(),
                changes.supplierId(),
                supplierNoteForUpdate(current, changes),
                changes.active(),
                /* Legacy full PUTs omitted this new field. Only the dedicated family command
                   treats null as an explicit unlink. */
                familyExplicit || changes.familyId() != null
                        ? changes.familyId() : current.familyId(),
                changes.canonicalVariantKey() == null
                        ? current.canonicalVariantKey() : normalizeOptional(changes.canonicalVariantKey()),
                changes.canonicalBarcode() == null
                        ? current.canonicalBarcode() : normalizeOptional(changes.canonicalBarcode()),
                changes.variantPosition(),
                changes.inventoryKnown(),
                familyExplicit && changes.familyId() == null
                        ? null : changes.familyKey() == null
                            ? current.familyKey() : normalizeOptional(changes.familyKey()),
                changes.publicHandle() == null
                        ? current.publicHandle() : normalizeHandle(changes.publicHandle()),
                changes.websiteStatus() == null
                        ? current.publicationState(CatalogChannel.WEBSITE) : changes.websiteStatus(),
                changes.orderAppStatus() == null
                        ? current.publicationState(CatalogChannel.ORDER_APP) : changes.orderAppStatus(),
                changes.barcodes(),
                changes.hsCode(),
                changes.carton(),
                changes.exwPrice(),
                changes.exwCurrency(),
                changes.extraUnitCost(),
                current.landedCostEur(),
                current.landedCostSource(),
                changes.markupPct(),
                changes.fixedSalesPriceEur(),
                /* Stock belongs to purchasing, not to a product update. */
                current.stockQuantity(),
                current.photos(),
                /* Public translations have their own revisioned, atomic endpoint. A stale
                   general product PUT must never overwrite that independently saved snapshot.
                   Only per-language copies of a replaced base colour follow the new base; the
                   Maat is language-neutral, so an edited size reaches every catalogue as is. */
                current.textsFollowingColourChange(colour),
                changes.demo());
    }

    /**
     * Older full-PUT clients echo the complete product, including the old
     * supplier note, when only the supplier changes. Treat an omitted or
     * unchanged note as stale relationship data; only a genuinely different
     * explicit note belongs to the new supplier.
     */
    private static String supplierNoteForUpdate(Product current, Product changes) {
        if (Objects.equals(current.supplierId(), changes.supplierId())) {
            return changes.supplierNote() == null
                    ? current.supplierNote() : normalizeOptional(changes.supplierNote());
        }
        String requested = normalizeOptional(changes.supplierNote());
        return requested == null || Objects.equals(requested, current.supplierNote())
                ? null : requested;
    }

    /**
     * Makes a copy of a product.
     *
     * Meant for the same article in another colour: all sizes, prices and
     * packaging data come along, the photos and barcodes do not. Those differ
     * per colour, and a copied barcode is worse than none - two articles with
     * the same EAN cause a problem in the customer's warehouse that nobody
     * spots right away.
     */
    @Transactional
    public Product duplicate(long id, String newColour) {
        return duplicate(id, newColour, null, null);
    }

    /** Copies one stock-bearing SKU as another colour and/or size variant. */
    @Transactional
    public Product duplicate(long id, String newColour, String newColourHex, String newVariantSize) {
        Product source = get(id);
        if (rowsResolvable()) ProductSupplierRules.ensureOwnRow(productSuppliers.get(), source, Instant.now());
        String requestedColour = normalizeOptional(newColour);
        /* Same colour in another case is the same colour - compare in capitals. */
        String requestedHex = normalizeOptional(newColourHex);
        if (requestedHex != null) requestedHex = requestedHex.toUpperCase();
        String requestedSize = normalizeOptional(newVariantSize);
        /* null is legacy omitted/inherit; a supplied blank string explicitly clears. */
        String colour = newColour == null ? source.colour() : requestedColour;
        String size = newVariantSize == null ? source.variantSize() : requestedSize;
        boolean colourChanged = !java.util.Objects.equals(colour, source.colour());
        String colourHex = newColourHex != null
                ? requestedHex : colourChanged ? null : source.colourHex();
        if (java.util.Objects.equals(colour, source.colour())
                && java.util.Objects.equals(size, source.variantSize())
                && java.util.Objects.equals(colourHex, source.colourHex())) {
            throw new BusinessRuleException(
                    "De nieuwe variant moet in kleur, kleurcode of maat verschillen van het bronproduct");
        }
        /* The gift box comes along with its size and weight; its EAN is as
           unique as any other barcode and stays behind, like the piece and
           carton codes. */
        Packaging packaging = new Packaging(source.packaging().kind(),
                source.packaging().dimensions(), null, source.packaging().piecesPerUnit(),
                source.packaging().salesUnit(), source.packaging().unitKey(),
                source.packaging().requestedOrderStep());
        Product copy = create(new Product(
                null, null, source.name(), source.dimensions(), packaging,
                colour, size, colourHex,
                source.description(),
                source.categoryId(), source.supplierId(), source.supplierNote(), source.active(),
                source.familyId(), null, null, source.variantPosition() + 1, false,
                source.familyKey(), null, PublicationState.DRAFT, PublicationState.DRAFT,
                Barcodes.none(), source.hsCode(), source.carton(),
                source.exwPrice(), source.exwCurrency(), source.extraUnitCost(),
                source.landedCostEur(), source.landedCostSource(),
                source.markupPct(), source.fixedSalesPriceEur(),
                /* Stock starts at zero: this is a new article. */
                0, List.of(),
                /* Translated names and descriptions come along; the per-language
                   colour comes along for size/swatch-only variants, but is cleared
                   when the actual colour label changed. The new Maat needs no
                   translation: it is one language-neutral value. */
                source.texts().stream()
                        .map(text -> new ProductText(text.language(), text.name(),
                                text.description(), colourChanged ? null : text.colour()))
                        .filter(text -> !text.isEmpty())
                        .toList(),
                source.demo()));
        copySupplierRows(source, copy);
        /* The copy takes the cost along, so its history starts with that cost instead of empty. */
        if (copy.id() != null && source.landedCostEur() != null && costHistory != null && costHistory.isResolvable()) {
            costHistory.get().recordCopy(copy.id(), source.id(), source.landedCostEur(), source.landedCostSource(),
                    ProductCostBasis.of(copy.packaging()));
        }
        return copy;
    }

    /**
     * A colour copy is made by the same suppliers: every active row of the source except the one create made (same
     * supplier), not preferred, with all its values and note. Agreement photos are not copied (as today).
     */
    private void copySupplierRows(Product source, Product copy) {
        if (copy.id() == null || source.id() == null || !rowsResolvable()) return;
        ProductSupplierRepository rows = productSuppliers.get();
        for (ProductSupplier row : rows.findByProduct(source.id())) {
            if (!row.active() || Objects.equals(row.supplierId(), copy.supplierId())) continue;
            if (rows.find(copy.id(), row.supplierId()).isPresent()) continue;
            rows.save(new ProductSupplier(null, copy.id(), row.supplierId(), false, true, row.versionLabel(),
                    row.supplierReference(), row.exwPrice(), row.exwCurrency(), row.extraUnitCost(), row.moq(),
                    row.leadTimeDays(), row.supplierNote(), null, null));
        }
        rows.flush();
    }

    @Transactional
    public void delete(long id) {
        Product observed = get(id);
        lockFamilies(observed.familyId());
        if (familyWrites != null) {
            Long lockedFamilyId = familyWrites.lockProduct(id);
            if (!Objects.equals(lockedFamilyId, observed.familyId())) {
                throw new BusinessRuleException(
                        "Product is gelijktijdig naar een andere familie verplaatst; laad het opnieuw");
            }
        }
        Product product = get(id);
        ProductRepository.ReferenceCounts references = products.referenceCounts(id);
        if (references.total() > 0) {
            throw new BusinessRuleException(deleteBlockedMessage(product, references));
        }
        if (supplierAgreements != null && supplierAgreements.isResolvable()) {
            supplierAgreements.get().beforeProductDelete(id);
        }
        if (supplierAgreementPhotos != null && supplierAgreementPhotos.isResolvable()) {
            supplierAgreementPhotos.get().deleteAllForProduct(id);
        }
        unlinkMediaTarget(MediaTargetType.PRODUCT, id);
        products.deleteById(id);
        draftEmptyFamily(product.familyId());
        validateFamilies(product.familyId());
        syncFamilyPhotos(null, product.familyId());
        queueWebsite();
        recordActivity(ActivityLogService.ACTION_DELETED, product, "Product verwijderd");
        if (photoDeleteCleanup != null) {
            List<String> storageKeys = product.photos().stream().map(Photo::storageKey).toList();
            if (!storageKeys.isEmpty()) {
                photoDeleteCleanup.fire(new ProductPhotoCleanup.DeleteReady(storageKeys));
            }
        }
    }

    /**
     * Records the cost price coming out of a purchase calculation. Called by
     * the sourcing side whenever a calculation is applied.
     */
    @Transactional
    public void applyLandedCost(long productId, BigDecimal landedCostEur, String source) {
        applyLandedCost(productId, landedCostEur, source, null, null, null, null);
    }

    /** Writes the cost and keeps the one before it in the history, with the container it came from. */
    @Transactional
    public void applyLandedCost(long productId, BigDecimal landedCostEur, String source,
                                Long purchaseOrderId, Integer quantity, BigDecimal exwPrice, String exwCurrency) {
        applyLandedCost(productId, landedCostEur, source, purchaseOrderId, quantity, exwPrice, exwCurrency,
                null, null);
    }

    /**
     * Writes the cost and keeps it in the history together with the basis it
     * holds on (the product's packaging right now: per display or per piece)
     * and what one unit was made of. The extra unit cost is in the EXW currency.
     */
    @Transactional
    public void applyLandedCost(long productId, BigDecimal landedCostEur, String source,
                                Long purchaseOrderId, Integer quantity, BigDecimal exwPrice, String exwCurrency,
                                BigDecimal extraUnitCost, ProductCostBreakdown breakdown) {
        Product current = get(productId);
        Product updated = current.withLandedCost(landedCostEur, source);
        /* A live product may carry open publication points (a missing handle or swatch); a new cost must not wait for
           those, or one such product blocks the whole container. Only a point the cost itself brings in refuses. */
        ensureNoNewPublicationIssues(current, updated);
        products.save(updated);
        if (costHistory != null && costHistory.isResolvable()) {
            costHistory.get().record(productId, current.landedCostEur(), landedCostEur, source,
                    purchaseOrderId, quantity, exwPrice, exwCurrency, extraUnitCost,
                    ProductCostBasis.of(current.packaging()), breakdown);
        }
        queueWebsite();
    }

    /**
     * Books stock in or out.
     *
     * Positive when a purchase order is received, negative when a sales order
     * goes out the door. Stock may sink below zero - that is a signal the
     * bookkeeping is off, and hiding it by silently clamping to zero helps
     * nobody.
     */
    @Transactional
    public void adjustStock(long productId, int delta) {
        adjustStock(productId, delta, null);
    }

    /**
     * Books a purchase receipt at the receiving location.
     *
     * @param reference the purchase order number the pieces came in on
     */
    @Transactional
    public void adjustStock(long productId, int delta, String reference) {
        receiveStock(productId, delta, reference, null);
    }

    /** Broken on arrival: counted in the book without ever touching the shelf. */
    @Transactional
    public void noteDamagedOnArrival(long productId, int quantity, String reference, Long locationId) {
        if (stock == null || !stock.isResolvable()) return;
        StockService service = stock.get();
        long where = locationId != null ? locationId : service.mainLocation().id();
        service.noteDamagedOnArrival(productId, where, quantity, reference);
    }

    /** Pieces found broken after booking: they leave the shelf as damaged. */
    public void takeOutDamaged(long productId, int quantity, String reference, Long locationId) {
        takeOutDamaged(productId, quantity, reference, locationId, null);
    }

    /**
     * Extra damage on a booked receipt: pinned to that container's batch; the movement still carries no purchase order
     * id (it must not show twice in "Schade en tekorten", the line's damagedQuantity already counts it).
     */
    public void takeOutDamaged(long productId, int quantity, String reference, Long locationId,
                               Long pinPurchaseOrderId) {
        if (quantity <= 0 || stock == null || !stock.isResolvable()) return;
        StockService service = stock.get();
        long where = locationId != null ? locationId : service.mainLocation().id();
        service.takeOut(productId, where, quantity, StockMovement.Kind.DAMAGED, reference, null,
                StockBatchContext.pinned(pinPurchaseOrderId));
    }

    /** @param locationId where the container was unloaded; null means the warehouse */
    @Transactional
    public void receiveStock(long productId, int delta, String reference, Long locationId) {
        receiveStock(productId, delta, reference, locationId, StockBatchContext.NONE);
    }

    /** The same, naming the container line the pieces came on (the batch they become). */
    @Transactional
    public void receiveStock(long productId, int delta, String reference, Long locationId, StockBatchContext batch) {
        if (stock != null && stock.isResolvable()) {
            StockService service = stock.get();
            long where = locationId != null ? locationId : service.mainLocation().id();
            service.add(productId, where, delta, StockMovement.Kind.PURCHASE_RECEIPT, reference,
                    batch == null ? StockBatchContext.NONE : batch);
            return;
        }
        if (!products.adjustStock(productId, delta)) {
            throw new NotFoundException("Product", productId);
        }
        book(productId, delta, StockMovement.Kind.PURCHASE_RECEIPT, reference);
        queueWebsite();
    }

    /**
     * Books a shipped sales order out of the warehouse.
     *
     * Only ever called after an explicit confirmation in the app - shipping
     * is a human decision, never a side effect.
     */
    @Transactional
    public void sellStock(long productId, int quantity, String reference) {
        sellStock(productId, quantity, reference, StockBatchContext.NONE);
    }

    /** The same, naming the sales document (and the container a container sale is pinned to) for the batches. */
    @Transactional
    public void sellStock(long productId, int quantity, String reference, StockBatchContext batch) {
        if (quantity <= 0) return;
        if (stock != null && stock.isResolvable()) {
            StockService service = stock.get();
            service.sell(productId, service.mainLocation().id(), quantity, reference,
                    batch == null ? StockBatchContext.NONE : batch);
            return;
        }
        if (!products.adjustStock(productId, -quantity)) {
            throw new NotFoundException("Product", productId);
        }
        book(productId, -quantity, StockMovement.Kind.SALE, reference);
        queueWebsite();
    }

    /**
     * Books credited goods back into the warehouse, at the main location.
     * Only ever called after an explicit confirmation on the credit note;
     * damaged returns are written off by hand afterwards.
     */
    @Transactional
    public void returnStock(long productId, int quantity, String reference) {
        returnStock(productId, quantity, reference, StockBatchContext.NONE);
    }

    /** The same, naming the credit note and the invoice whose pieces come back (they restore its batch takes). */
    @Transactional
    public void returnStock(long productId, int quantity, String reference, StockBatchContext batch) {
        if (quantity <= 0) return;
        if (stock != null && stock.isResolvable()) {
            StockService service = stock.get();
            service.add(productId, service.mainLocation().id(), quantity, StockMovement.Kind.SALE_RETURN, reference,
                    batch == null ? StockBatchContext.NONE : batch);
            return;
        }
        if (!products.adjustStock(productId, quantity)) {
            throw new NotFoundException("Product", productId);
        }
        book(productId, quantity, StockMovement.Kind.SALE_RETURN, reference);
        queueWebsite();
    }

    public List<StockMovement> stockMovements(long productId) {
        get(productId);
        return stockLedger().forProduct(productId);
    }

    /** Removes one line from the stock book; the count is not touched. */
    @Transactional
    public void deleteStockMovement(long productId, long movementId) {
        if (!stockLedger().delete(productId, movementId)) {
            throw new NotFoundException("Voorraadbeweging", movementId);
        }
        LOG.infof("Voorraadregel %d van product %d verwijderd door %s", movementId, productId, actorName());
    }

    private void book(long productId, int delta, StockMovement.Kind kind, String reference) {
        int after = products.findById(productId).map(Product::stockQuantity).orElse(0);
        stockLedger().record(new StockMovement(null, productId, Instant.now(), delta, after, kind,
                reference, actorName()));
    }

    private StockLedger stockLedger() {
        return ledger != null && ledger.isResolvable() ? ledger.get() : StockLedger.NONE;
    }

    private String actorName() {
        return currentActor().username();
    }

    private ActorRef currentActor() {
        return actor != null && actor.isResolvable() ? actor.get().current() : ActorRef.SYSTEM;
    }

    /** Audit joins the catalogue write transaction and never accepts a client-supplied actor. */
    private void recordActivity(String action, Product product, String summary) {
        if (activity == null || !activity.isResolvable()) return;
        activity.get().record(action, ACTIVITY_ENTITY,
                product.id() == null ? null : product.id().toString(),
                product.sku() == null || product.sku().isBlank() ? product.name() : product.sku(),
                summary);
    }

    private void recordActivity(String action, Product product, String summary,
                                List<ActivityChangeDto> changes) {
        if (activity == null || !activity.isResolvable()) return;
        activity.get().record(action, ACTIVITY_ENTITY,
                product.id() == null ? null : product.id().toString(),
                product.sku() == null || product.sku().isBlank() ? product.name() : product.sku(),
                summary, changes);
    }

    /**
     * "Prijs geldt per" in the editor's own words ("Display van 12", "Eén
     * diamant"), so the log reads like the screen. Null for both sides while
     * the basis itself stays: a renamed unit or a recounted display is
     * already logged as Eenheid or Stuks per display, never as a new basis.
     */
    private static String salesUnitLabel(Packaging packaging, boolean basisChanged) {
        if (!basisChanged) return null;
        return packaging.soldAsDisplay() ? "Display van " + packaging.unitPieces()
                : "Eén " + UnitNames.one(packaging.unitKey(), Language.NL);
    }

    /** "Volle omdoos", "Per display" or "Per stolp": "Klant bestelt per" in plain Dutch. */
    private static String orderStepLabel(Packaging packaging) {
        return switch (packaging.orderStep()) {
            case CARTON -> "Volle omdoos";
            case PACKAGE -> packaging.kind() == PackagingKind.GIFT_BOX ? "Per geschenkverpakking" : "Per display";
            case UNIT -> "Per " + (packaging.soldAsDisplay() ? "display" : UnitNames.one(packaging.unitKey(), Language.NL));
        };
    }

    private static List<ActivityChangeDto> productChanges(Product before, Product after) {
        Dimensions beforeDimensions = before.dimensions() == null ? Dimensions.empty() : before.dimensions();
        Dimensions afterDimensions = after.dimensions() == null ? Dimensions.empty() : after.dimensions();
        Carton beforeCarton = before.carton() == null ? Carton.empty() : before.carton();
        Carton afterCarton = after.carton() == null ? Carton.empty() : after.carton();
        Barcodes beforeCodes = before.barcodes() == null ? Barcodes.none() : before.barcodes();
        Barcodes afterCodes = after.barcodes() == null ? Barcodes.none() : after.barcodes();
        boolean basisChanged = before.packaging().salesUnit() != after.packaging().salesUnit();
        return ActivityChangeSet.create()
                .add("name", "Naam", before.name(), after.name())
                .add("sku", "SKU", before.sku(), after.sku())
                .add("colour", "Kleur", before.colour(), after.colour())
                .add("variantSize", "Variantformaat", before.variantSize(), after.variantSize())
                .add("colourHex", "Kleurstaal", before.colourHex(), after.colourHex())
                .add("categoryId", "Categorie", before.categoryId(), after.categoryId())
                .add("supplierId", "Leverancier", before.supplierId(), after.supplierId())
                .privateValue("supplierNote", "Leveranciersnotitie",
                        before.supplierNote(), after.supplierNote())
                .add("active", "Actief", before.active(), after.active())
                .add("demo", "Demo", before.demo(), after.demo())
                .add("familyId", "Productreeks", before.familyId(), after.familyId())
                .add("canonicalVariantKey", "Variantcode",
                        before.canonicalVariantKey(), after.canonicalVariantKey())
                .add("canonicalBarcode", "Canonieke barcode",
                        before.canonicalBarcode(), after.canonicalBarcode())
                .add("variantPosition", "Variantvolgorde",
                        before.variantPosition(), after.variantPosition())
                .add("inventoryKnown", "Voorraad gekend",
                        before.inventoryKnown(), after.inventoryKnown())
                .add("familyKey", "Reekssleutel", before.familyKey(), after.familyKey())
                .add("publicHandle", "Publieke URL", before.publicHandle(), after.publicHandle())
                .add("websiteStatus", "Website", before.websiteStatus(), after.websiteStatus())
                .add("orderAppStatus", "Bestelapp", before.orderAppStatus(), after.orderAppStatus())
                .add("packaging", "Verpakking", before.packaging().label(), after.packaging().label())
                .add("packagingPieces", "Stuks per display",
                        before.packaging().piecesPerUnit(), after.packaging().piecesPerUnit())
                .add("salesUnit", "Prijs geldt per",
                        salesUnitLabel(before.packaging(), basisChanged),
                        salesUnitLabel(after.packaging(), basisChanged))
                .add("unitKey", "Eenheid",
                        UnitNames.one(before.packaging().unitKey(), Language.NL),
                        UnitNames.one(after.packaging().unitKey(), Language.NL))
                .add("orderStep", "Klant bestelt per", orderStepLabel(before.packaging()),
                        orderStepLabel(after.packaging()))
                .add("packagingBarcode", "Verpakkingsbarcode",
                        before.packaging().barcode(), after.packaging().barcode())
                .add("dimensions", "Productafmetingen", beforeDimensions.label(), afterDimensions.label())
                .add("innerBarcode", "Stukbarcode", beforeCodes.inner(), afterCodes.inner())
                .add("outerBarcode", "Omdoosbarcode", beforeCodes.outer(), afterCodes.outer())
                .add("hsCode", "HS-code", before.hsCode(), after.hsCode())
                .add("piecesPerCarton", "Stuks per karton",
                        beforeCarton.piecesPerCarton(), afterCarton.piecesPerCarton())
                .add("cartonDimensions", "Kartonafmetingen",
                        beforeCarton.dimensions().label(), afterCarton.dimensions().label())
                .add("cartonWeight", "Kartongewicht", beforeCarton.weightKg(), afterCarton.weightKg())
                .add("piecesPerHc", "Stuks per 40' HC", beforeCarton.piecesPerHc(), afterCarton.piecesPerHc())
                .add("piecesPer20Ft", "Stuks per 20ft GP", beforeCarton.piecesPer20Ft(), afterCarton.piecesPer20Ft())
                .add("exwPrice", "EXW-prijs", before.exwPrice(), after.exwPrice())
                .add("exwCurrency", "EXW-valuta", before.exwCurrency(), after.exwCurrency())
                .add("extraUnitCost", "Extra kost per stuk",
                        before.extraUnitCost(), after.extraUnitCost())
                .add("fixedSalesPriceEur", "Vaste verkoopprijs",
                        before.fixedSalesPriceEur(), after.fixedSalesPriceEur())
                .add("markupPct", "Marge", before.markupPct(), after.markupPct())
                .privateValue("description", "Beschrijving", before.description(), after.description())
                .build();
    }

    /**
     * Manual stock correction after a recount: the new count replaces the
     * old one, and the stock book gets a line saying so.
     */
    @Transactional
    public Product setStock(long productId, int quantity) {
        if (quantity < 0) {
            throw new BusinessRuleException("Voorraad kan niet negatief zijn");
        }
        if (stock != null && stock.isResolvable()) {
            /* With locations the count belongs to one of them: the warehouse. */
            StockService service = stock.get();
            service.setLevel(productId, service.mainLocation().id(), quantity,
                    StockMovement.Kind.MANUAL_CORRECTION, null);
            return get(productId);
        }
        Product before = products.setStock(productId, quantity)
                .orElseThrow(() -> new NotFoundException("Product", productId));
        int delta = quantity - (before.inventoryKnown() ? before.stockQuantity() : 0);
        book(productId, delta, StockMovement.Kind.MANUAL_CORRECTION, null);
        LOG.infof("Voorraad van %s (%s) manueel gezet: %d -> %d",
                before.sku(), before.name(), before.stockQuantity(), quantity);
        queueWebsite();
        return get(productId);
    }

    /* ------------------------------------------------------------ fotos */

    /**
     * Adds a validated photo of at most 25 MB. The original bytes go to
     * storage without rescaling or recompression.
     */
    @Transactional
    public Product addPhoto(long productId, String filename, InputStream data) {
        PhotoUploadPolicy.ValidatedPhoto upload = PhotoUploadPolicy.validate(filename, data);
        Product product = lockProductForPhotoWrite(productId);
        rejectDuplicatePhoto(product, upload);
        PhotoStorage.Stored stored = photoStorage.store(
                upload.originalFilename(), upload.contentType(), upload.bytes());
        if (photoUploadCleanup != null) {
            photoUploadCleanup.fire(new ProductPhotoCleanup.UploadReady(
                    productId, stored.storageKey()));
        }

        List<Photo> photos = new ArrayList<>(product.photos().size() + 1);
        product.photos().stream().filter(photo -> !photo.inherited()).forEach(photos::add);
        photos.add(new Photo(null, stored.storageKey(), upload.originalFilename(), upload.contentType(),
                stored.sizeBytes(), stored.widthPx(), stored.heightPx(), photos.size()));
        product.photos().stream().filter(Photo::inherited).forEach(photos::add);

        Product saved = products.savePhotos(product.withPhotos(renumber(photos)));
        recordActivity(ActivityLogService.ACTION_PHOTO_ADDED, saved, "Productfoto toegevoegd",
                ActivityChangeSet.create()
                        .add("photoCount", "Aantal productfoto's",
                                product.photos().size(), saved.photos().size())
                        .privateValue("photo.filename", "Bestand", null, upload.originalFilename())
                        .build());
        queueWebsite();
        return saved;
    }

    /**
     * The same picture twice helps nobody. Compared by content, not by name:
     * a renamed copy is still the same photo. Only photos of the same byte
     * size are read back from storage, so the check stays cheap. Series
     * photos carry the checksum of their original, so no bytes are read for them.
     */
    private void rejectDuplicatePhoto(Product product, PhotoUploadPolicy.ValidatedPhoto upload) {
        Set<Long> seriesIds = product.photos().stream().filter(Photo::inherited)
                .map(Photo::familyPhotoId).collect(Collectors.toSet());
        if (!seriesIds.isEmpty()) {
            String checksum = FamilyPhotoUploadService.sha256(upload.bytes());
            String seriesKey = "sha256-" + checksum + ".";
            boolean known = product.photos().stream().anyMatch(existing -> existing.inherited()
                    && existing.storageKey() != null && existing.storageKey().startsWith(seriesKey));
            if (!known && families != null && product.familyId() != null) {
                ProductFamilyEntity family = families.findById(product.familyId());
                known = family != null && family.photos.stream().anyMatch(image ->
                        seriesIds.contains(image.id) && checksum.equalsIgnoreCase(image.largeSha256));
            }
            if (known) {
                throw new BusinessRuleException("Deze foto staat al bij de reeksfoto's van dit product.");
            }
        }
        for (Photo existing : product.photos()) {
            if (existing.inherited() || existing.sizeBytes() != upload.bytes().length) continue;
            byte[] stored;
            try (InputStream in = photoStorage.read(existing.storageKey())) {
                stored = in.readAllBytes();
            } catch (Exception unreadable) {
                continue;
            }
            if (java.util.Arrays.equals(stored, upload.bytes())) {
                throw new BusinessRuleException("Deze foto staat al bij dit product ("
                        + existing.originalFilename() + ")");
            }
        }
    }

    @Transactional
    public Product removePhoto(long productId, long photoId) {
        Product product = lockProductForPhotoWrite(productId);
        Photo target = product.photos().stream()
                .filter(photo -> photo.id() != null && photo.id() == photoId)
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Foto", photoId));
        if (target.inherited()) {
            throw new BusinessRuleException(
                    "Deze foto komt uit het model en is hier alleen-lezen; beheer haar in de modelgalerij");
        }

        if (product.familyId() != null && families != null) {
            ProductFamilyEntity family = families.findById(product.familyId());
            if (family != null && (Objects.equals(family.catalogueOverviewPhotoId, -photoId)
                    || Objects.equals(family.catalogueDetailPhotoId, -photoId))) {
                throw new BusinessRuleException("Kies eerst een andere catalogusfoto of Automatisch "
                        + "voordat je deze foto verwijdert");
            }
            /* The quote page falls back to its automatic photo; do not keep a reference to nothing. */
            if (family != null && Objects.equals(family.websiteQuotePhotoId, -photoId)) {
                family.websiteQuotePhotoId = null;
            }
        }
        List<Photo> photos = new ArrayList<>(product.photos());
        photos.remove(target);
        Product updated = product.withPhotos(renumber(photos));
        ensurePublishable(updated);
        Product saved = products.savePhotos(updated);
        if (saved.familyId() != null && families != null && publishedFamilyGallery != null
                && publishedFamilyGallery.isResolvable()) {
            ProductFamilyEntity family = families.findById(saved.familyId());
            if (family != null) publishedFamilyGallery.get().validate(family);
        }
        unlinkLegacyMedia(MediaLegacySourceType.PRODUCT_PHOTO, photoId);
        recordActivity(ActivityLogService.ACTION_PHOTO_DELETED, saved, "Productfoto verwijderd",
                ActivityChangeSet.create()
                        .add("photoCount", "Aantal productfoto's",
                                product.photos().size(), saved.photos().size())
                        .privateValue("photo.filename", "Bestand", target.originalFilename(), null)
                        .build());
        queueWebsite();
        if (photoDeleteCleanup != null) {
            photoDeleteCleanup.fire(new ProductPhotoCleanup.DeleteReady(
                    List.of(target.storageKey())));
        }
        return saved;
    }

    private void unlinkLegacyMedia(MediaLegacySourceType sourceType, long sourceId) {
        if (mediaRegistry != null && mediaRegistry.isResolvable()) {
            mediaRegistry.get().unlinkLegacy(sourceType, sourceId);
        }
    }

    private void unlinkMediaTarget(MediaTargetType targetType, long targetId) {
        if (mediaRegistry != null && mediaRegistry.isResolvable()) {
            mediaRegistry.get().unlinkTarget(targetType, targetId);
        }
    }

    /** Orders the series by the given ids; the first becomes the primary photo. */
    @Transactional
    public Product reorderPhotos(long productId, List<Long> photoIdsInOrder) {
        Product product = lockProductForPhotoWrite(productId);
        List<Photo> photos = new ArrayList<>(product.photos());

        List<Long> wanted = photoIdsInOrder == null ? List.of() : photoIdsInOrder;
        boolean containsInherited = photos.stream().filter(Photo::inherited)
                .anyMatch(photo -> photo.id() != null && wanted.contains(photo.id()));
        if (containsInherited) {
            throw new BusinessRuleException(
                    "Geërfde modelfoto's zijn alleen-lezen; wijzig hun volgorde in de modelgalerij");
        }
        List<Photo> productOwned = photos.stream().filter(photo -> !photo.inherited()).toList();
        if (wanted.size() != productOwned.size()
                || new HashSet<>(wanted).size() != wanted.size()
                || productOwned.stream().anyMatch(photo -> photo.id() == null
                        || !wanted.contains(photo.id()))) {
            throw new BusinessRuleException(
                    "De fotovolgorde moet elke product-eigen foto exact één keer bevatten");
        }

        List<Photo> ordered = new ArrayList<>(photos.size());
        for (Long photoId : wanted) {
            productOwned.stream().filter(photo -> photo.id().equals(photoId))
                    .findFirst().ifPresent(ordered::add);
        }
        /* Family projections remain read-only and keep their canonical relative order. */
        photos.stream().filter(Photo::inherited).forEach(ordered::add);

        Product saved = products.savePhotos(product.withPhotos(renumber(ordered)));
        List<Long> previousOrder = productOwned.stream().map(Photo::id).toList();
        if (!previousOrder.equals(wanted)) {
            recordActivity(ActivityLogService.ACTION_PHOTO_REORDERED, saved,
                    "Volgorde van productfoto's gewijzigd",
                    ActivityChangeSet.create()
                            .privateValue("photoOrder", "Fotovolgorde", previousOrder, wanted)
                            .build());
        }
        queueWebsite();
        return saved;
    }

    /**
     * Makes one photo open a channel - the website or the printed catalogue -
     * or takes that role away again. One lead per channel: giving it to a
     * photo takes it from the one that had it. The internal lead stays the
     * first of the series.
     */
    @Transactional
    public Product setPhotoLead(long productId, long photoId, PhotoRole role, boolean lead) {
        if (role == null) throw new BusinessRuleException("Kies waar de foto voorop moet staan");
        Product product = lockProductForPhotoWrite(productId);
        boolean known = product.photos().stream().anyMatch(photo -> photo.id() != null && photo.id() == photoId);
        if (!known) throw new NotFoundException("Foto", photoId);
        List<Photo> photos = product.photos().stream().map(photo -> {
            java.util.Set<PhotoRole> roles = new java.util.HashSet<>(photo.leadFor());
            boolean target = photo.id() != null && photo.id() == photoId;
            if (target && lead) roles.add(role); else roles.remove(role);
            return roles.equals(photo.leadFor()) ? photo : photo.withLeadFor(roles);
        }).toList();
        if (photos.equals(product.photos())) return product;
        Product saved = products.savePhotos(product.withPhotos(photos));
        String subject = switch (role) {
            case WEBSITE -> "Websitefoto";
            case CATALOGUE -> "Catalogusfoto";
            case DOCUMENT -> "Foto op offertes en facturen";
        };
        recordActivity(ActivityLogService.ACTION_PHOTO_REORDERED, saved,
                subject + (lead ? " gekozen" : " losgelaten"),
                ActivityChangeSet.create()
                        .privateValue("photo.lead." + role.name().toLowerCase(), "Foto", null, lead ? photoId : null)
                        .build());
        /* No public feed reads the photo of quotes and invoices: the website has nothing to rebuild. */
        if (role != PhotoRole.DOCUMENT) queueWebsite();
        return saved;
    }

    public Photo photo(long productId, long photoId) {
        return get(productId).photos().stream()
                .filter(photo -> photo.id() != null && photo.id() == photoId)
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Foto", photoId));
    }

    public InputStream photoData(String storageKey) {
        return photoStorage.read(storageKey);
    }

    /* ---------------------------------------------------------- helpers */

    /** Serializes product-photo writes with family gallery projection rebuilds. */
    private Product lockProductForPhotoWrite(long productId) {
        Product observed = get(productId);
        lockFamilies(observed.familyId());
        if (familyWrites != null) {
            Long lockedFamilyId = familyWrites.lockProduct(productId);
            if (!Objects.equals(lockedFamilyId, observed.familyId())) {
                throw new BusinessRuleException(
                        "Product is gelijktijdig naar een ander model verplaatst; laad het opnieuw");
            }
        }
        return get(productId);
    }

    private void ensureUniqueSku(String sku, Long currentId) {
        products.findBySku(sku).ifPresent(existing -> {
            if (currentId == null || !currentId.equals(existing.id())) {
                throw new BusinessRuleException("SKU " + sku + " bestaat al");
            }
        });
    }

    /**
     * One barcode, one meaning. The codes on this product must differ from
     * each other (a piece and its carton never share a code) and from every
     * code elsewhere in the catalogue - the message says where it sits.
     */
    private void ensureUniqueBarcodes(Product product, Long currentId) {
        List<BarcodeOwner.Carried> own = new java.util.ArrayList<>();
        Barcodes codes = product.barcodes() == null ? Barcodes.none() : product.barcodes();
        checkOwnBarcode(own, codes.inner(), "stukbarcode");
        if (product.packaging().isPresent()) {
            checkOwnBarcode(own, product.packaging().barcode(),
                    "barcode op de " + product.packaging().kind().dutchLabel().toLowerCase());
        }
        checkOwnBarcode(own, codes.outer(), "omdoosbarcode");
        if (own.isEmpty()) return;

        List<Product> catalogue = products.findAll();
        for (BarcodeOwner.Carried carried : own) {
            BarcodeOwner owner = BarcodeOwner.find(carried.code(), catalogue, currentId);
            if (owner != null) {
                throw new BusinessRuleException(owner.describe(carried.code()));
            }
        }
    }

    private static void checkOwnBarcode(List<BarcodeOwner.Carried> own, String value, String level) {
        String code = BarcodeOwner.normalize(value);
        if (code == null) return;
        for (BarcodeOwner.Carried earlier : own) {
            if (earlier.code().equals(code)) {
                throw new BusinessRuleException("Barcode " + code + " staat op dit product zowel als "
                        + earlier.level() + " als " + level + "; elke barcode hoort bij één ding");
            }
        }
        own.add(new BarcodeOwner.Carried(code, level));
    }

    /** For the form: who carries this code, or null when it is free. */
    public BarcodeOwner barcodeOwner(String barcode, Long excludeProductId) {
        return BarcodeOwner.find(barcode, products.findAll(), excludeProductId);
    }

    private void ensureUniqueHandle(String publicHandle, Long currentId) {
        if (publicHandle == null) return;
        products.findByPublicHandle(publicHandle).ifPresent(existing -> {
            if (currentId == null || !currentId.equals(existing.id())) {
                throw new BusinessRuleException("Publieke handle " + publicHandle + " bestaat al");
            }
        });
    }

    /** Like ensurePublishable, but only for points the change adds: what was already open stays a publication task. */
    private static void ensureNoNewPublicationIssues(Product before, Product after) {
        boolean published = after.publicationState(CatalogChannel.WEBSITE) == PublicationState.PUBLISHED
                || after.publicationState(CatalogChannel.ORDER_APP) == PublicationState.PUBLISHED;
        if (!published) return;
        List<String> added = new ArrayList<>(after.publicationIssues());
        added.removeAll(before.publicationIssues());
        if (!added.isEmpty()) {
            throw new BusinessRuleException("Product kan nog niet gepubliceerd worden: " + String.join("; ", added));
        }
    }

    private static void ensurePublishable(Product product) {
        boolean published = product.publicationState(CatalogChannel.WEBSITE) == PublicationState.PUBLISHED
                || product.publicationState(CatalogChannel.ORDER_APP) == PublicationState.PUBLISHED;
        if (published && !product.publicationIssues().isEmpty()) {
            throw new BusinessRuleException(
                    "Product kan nog niet gepubliceerd worden: "
                            + String.join("; ", product.publicationIssues()));
        }
    }

    /** Family publication and URL identity are family-owned, never copied onto unique flat SKUs. */
    /** Codes now on a product leave the company's free list. */
    private void consumePoolCodes(Product saved) {
        if (barcodePool == null || !barcodePool.isResolvable()) return;
        Barcodes codes = saved.barcodes() == null ? Barcodes.none() : saved.barcodes();
        barcodePool.get().consume(codes.inner(), codes.outer(), saved.packaging().barcode());
    }

    private void moveFamilyToCategory(long familyId, long categoryId) {
        if (families == null || categoryDao == null || !categoryDao.isResolvable()) return;
        ProductFamilyEntity family = families.findById(familyId);
        if (family == null) return;
        CategoryEntity category = categoryDao.get().findById(categoryId);
        if (category == null) throw new BusinessRuleException("Onbekende categorie " + categoryId);
        boolean unchanged = java.util.Objects.equals(family.categoryId, category.id);
        family.categoryId = category.id;
        family.categoryKey = CategoryPublicKey.from(category.code);
        family.categoryName = category.name;
        family.categoryPosition = category.position;
        if (!unchanged) family.updatedAt = Instant.now();
        if (!unchanged && familyCollections != null && familyCollections.isResolvable()) {
            familyCollections.get().alignPrimary(family);
        }
        if (familyMembers != null && familyMembers.isResolvable()) familyMembers.get().sync(family);
        families.flush();
        /* The old category may still feature one of the moved variants, not only the saved one. */
        if (!unchanged && featuredProducts != null && featuredProducts.isResolvable()) {
            featuredProducts.get().clearInvalidReferencesForFamily(family);
            families.flush();
        }
    }

    private Product canonicalFamilyMetadata(Product product) {
        if (product.familyId() == null || families == null) return product;
        ProductFamilyEntity family = families.findById(product.familyId());
        if (family == null) {
            throw new BusinessRuleException("Onbekende productfamilie " + product.familyId());
        }
        return product.withCategoryId(family.categoryId).withPublicationMetadata(
                family.familyKey, null, PublicationState.DRAFT, PublicationState.DRAFT);
    }

    private static String normalizeOptional(String value) {
        if (value == null || value.isBlank()) return null;
        return value.trim();
    }

    private static String normalizeHandle(String value) {
        String normalized = normalizeOptional(value);
        return normalized == null ? null : normalized.toLowerCase(Locale.ROOT);
    }

    private void lockFamilies(Long... familyIds) {
        if (familyWrites != null) familyWrites.lockFamilies(Arrays.asList(familyIds));
    }

    private Product assignFamilyPosition(Product candidate, Product current) {
        return familyWrites == null ? candidate : familyWrites.assignPosition(candidate, current);
    }

    private void validateFamilies(Long... familyIds) {
        if (familyWrites != null) {
            familyWrites.validateFamilies(
                    Arrays.asList(familyIds),
                    ProductFamilyWriteGuard.WriteKind.INCREMENTAL_EDIT);
        }
    }

    private void syncFamilyPhotos(Long productId, Long... familyIds) {
        if (familyPhotos == null || families == null) return;
        Arrays.stream(familyIds).filter(Objects::nonNull).distinct().sorted()
                .map(families::findById).filter(Objects::nonNull).forEach(familyPhotos::sync);
        if (productId != null) {
            Product product = get(productId);
            if (product.familyId() == null) familyPhotos.clearInherited(productId);
        }
    }

    private String nextSku() {
        int highest = products.findAll().stream()
                .map(Product::sku)
                .filter(sku -> sku != null && sku.startsWith("ENR-P"))
                .map(sku -> sku.replaceAll("\\D", ""))
                .filter(digits -> !digits.isBlank())
                .mapToInt(Integer::parseInt)
                .max()
                .orElse(0);
        return String.format("ENR-P%02d", highest + 1);
    }

    private static List<Photo> renumber(List<Photo> photos) {
        List<Photo> result = new ArrayList<>(photos.size());
        for (int i = 0; i < photos.size(); i++) {
            Photo photo = photos.get(i);
            result.add(new Photo(photo.id(), photo.storageKey(), photo.originalFilename(),
                    photo.contentType(), photo.sizeBytes(), photo.widthPx(), photo.heightPx(),
                    i, photo.familyPhotoId(), photo.leadFor()));
        }
        return result;
    }

    private void queueWebsite() {
        if (websiteRebuild != null
                && (familyWrites == null || familyWrites.websiteBuildReady())) {
            websiteRebuild.queue();
        }
    }

    /** Preserve family content and media, but never leave an empty family publicly visible. */
    private void draftEmptyFamily(Long familyId) {
        if (familyId == null || families == null || products.countActiveByFamily(familyId) > 0) return;
        ProductFamilyEntity family = families.findById(familyId);
        if (family == null) return;
        family.websiteStatus = PublicationState.DRAFT;
        family.orderAppStatus = PublicationState.DRAFT;
        family.catalogueStatus = PublicationState.DRAFT;
        family.updatedAt = Instant.now();
    }

    private static String deleteBlockedMessage(
            Product product, ProductRepository.ReferenceCounts references) {
        List<String> reasons = new ArrayList<>();
        addCount(reasons, references.purchaseOrderLines(), "inkooporderregel", "inkooporderregels");
        addCount(reasons, references.salesOrderLines(), "verkooporderregel", "verkooporderregels");
        addCount(reasons, references.salesPalletItems(), "palletregel", "palletregels");
        addCount(reasons, references.quoteRevisionLines(),
                "offertevoorstelregel", "offertevoorstelregels");
        String identity = product.sku() == null || product.sku().isBlank()
                ? product.name() : product.sku();
        return "Product " + identity + " kan niet worden verwijderd omdat het nog voorkomt in "
                + joinReasons(reasons) + ". Zet het product in plaats daarvan op inactief.";
    }

    private static void addCount(List<String> reasons, long count, String singular, String plural) {
        if (count > 0) reasons.add(count + " " + (count == 1 ? singular : plural));
    }

    private static String joinReasons(List<String> reasons) {
        if (reasons.size() == 1) return reasons.getFirst();
        return String.join(", ", reasons.subList(0, reasons.size() - 1))
                + " en " + reasons.getLast();
    }


}
