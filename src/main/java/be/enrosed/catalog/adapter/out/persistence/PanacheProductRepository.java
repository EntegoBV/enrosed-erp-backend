package be.enrosed.catalog.adapter.out.persistence;

import be.enrosed.catalog.application.port.out.ProductRepository;
import be.enrosed.catalog.application.CategoryPublicKey;
import be.enrosed.catalog.domain.Photo;
import be.enrosed.catalog.domain.Product;
import be.enrosed.catalog.domain.PurchaseMirror;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@ApplicationScoped
public class PanacheProductRepository implements ProductRepository {

    @jakarta.inject.Inject jakarta.enterprise.inject.Instance<be.enrosed.shared.http.RequestReads> reads;

    private final CatalogDaos.Products dao;
    private final EntityManager entityManager;

    public PanacheProductRepository(CatalogDaos.Products dao, EntityManager entityManager) {
        this.dao = dao;
        this.entityManager = entityManager;
    }

    @Override
    public List<Product> findAll() {
        return be.enrosed.shared.http.RequestReads.once(reads, "products",
                () -> dao.listAll().stream().map(CatalogMapper::toDomain).toList());
    }

    @Override
    public List<Product> findBySupplier(long supplierId) {
        return dao.list("supplierId", supplierId).stream().map(CatalogMapper::toDomain).toList();
    }

    @Override
    public List<Product> findByFamily(long familyId) {
        return dao.list("familyId = ?1 order by variantPosition, id", familyId).stream()
                .map(CatalogMapper::toDomain).toList();
    }

    @Override
    public Optional<Product> findById(long id) {
        return Optional.ofNullable(dao.findById(id)).map(CatalogMapper::toDomain);
    }

    @Override
    public Optional<Photo> findPhoto(long productId, long photoId) {
        return entityManager.createQuery(
                        "select f from ProductPhotoEntity f where f.id = :photo and f.product.id = :product",
                        ProductPhotoEntity.class)
                .setParameter("photo", photoId).setParameter("product", productId)
                .getResultList().stream().findFirst().map(CatalogMapper::toDomain);
    }

    @Override
    public List<Product> findAllById(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return dao.list("id in ?1", ids).stream().map(CatalogMapper::toDomain).toList();
    }

    /** One targeted update of exactly the five mirror columns; the managed entity is refreshed afterwards. */
    @Override
    public void updatePurchaseMirror(long productId, PurchaseMirror mirror) {
        ProductEntity entity = dao.findById(productId);
        if (entity == null) throw new be.enrosed.shared.NotFoundException("Product", productId);
        entityManager.flush();
        dao.update("supplierId = ?1, supplierNote = ?2, exwPrice = ?3, exwCurrency = ?4, extraUnitCost = ?5 "
                        + "where id = ?6", mirror.supplierId(), mirror.supplierNote(), mirror.exwPrice(),
                mirror.exwCurrency(), mirror.extraUnitCost(), productId);
        entityManager.refresh(entity);
    }

    @Override
    public Optional<Product> findBySku(String sku) {
        Long id = ProductSkuCode.resolve(entityManager, sku);
        return id == null ? Optional.empty() : findById(id);
    }

    @Override
    public List<Product> byCartonCode(String code, String alternate) {
        return dao.list("active = true and (barcodeOuter in (?1, ?2) or barcodeInner in (?1, ?2))", code, alternate)
                .stream().map(CatalogMapper::toDomain).toList();
    }

    @Override
    public Optional<Product> findByPublicHandle(String publicHandle) {
        return dao.find("publicHandle", publicHandle).firstResultOptional().map(CatalogMapper::toDomain);
    }

    @Override
    public Product save(Product product) {
        ProductEntity entity = product.id() == null ? null : dao.findById(product.id(), LockModeType.PESSIMISTIC_WRITE);
        if (entity != null) {
            // Stock writers use this same lock; a previously read domain object must not restore stale stock.
            entityManager.flush();
            entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
        }
        if (entity == null) entity = new ProductEntity();
        boolean existing = entity.id != null;
        int stockBefore = entity.stockQuantity;
        boolean inventoryKnownBefore = entity.inventoryKnown;

        if (entity.id != null && (entity.packaging().salesUnit() != product.packaging().salesUnit()
                || entity.packaging().unitPieces() != product.packaging().unitPieces())) {
            if (count("select count(l) from StockLevelEntity l where l.productId = :productId and l.loosePieces <> 0", entity.id) > 0
                    || count("select count(m) from StockMovementEntity m where m.productId = :productId and m.ticaSaleId is not null", entity.id) > 0) {
                throw new be.enrosed.shared.BusinessRuleException(
                        "Dit product heeft losse voorraad of TICA-voorraadboekingen; de vastgelegde voorraadbasis kan niet worden gewijzigd.");
            }
            /* Partner meldingen count in sales units of the current basis; another basis would change their meaning. */
            if (count("select count(m) from StockMovementEntity m where m.productId = :productId and m.kind in ('PARTNER_SALE', 'PARTNER_BUYBACK')", entity.id) > 0) {
                throw new be.enrosed.shared.BusinessRuleException(
                        "Dit product heeft veilingverkopen; de vastgelegde voorraadbasis kan niet worden gewijzigd.");
            }
            /* Once batches are started (paused or not), levels and batches are in pieces of the old basis and are
               never converted: any count left, negatives included, refuses the change. */
            if (batchesStarted()
                    && (count("select count(l) from StockLevelEntity l where l.productId = :productId and l.quantity <> 0", entity.id) > 0
                    || count("select count(b) from StockBatchEntity b where b.productId = :productId and b.piecesLeft <> 0", entity.id) > 0)) {
                throw new be.enrosed.shared.BusinessRuleException(
                        "Dit product heeft voorraad in batches; de voorraadbasis kan niet worden gewijzigd. Tel de voorraad eerst op 0.");
            }
        }
        String previousSku = entity.sku;
        boolean skuChanged = !Objects.equals(previousSku, product.sku());
        if (skuChanged) ProductSkuCode.ensureAvailable(entityManager, product.sku(), entity.id);
        CatalogMapper.apply(product, entity);
        if (existing) {
            entity.stockQuantity = stockBefore;
            entity.inventoryKnown = inventoryKnownBefore;
        }
        CatalogMapper.applyPhotos(product, entity);
        CatalogMapper.applyTexts(product, entity);

        if (entity.id == null) dao.persist(entity);
        dao.flush();
        be.enrosed.shared.http.RequestReads.forget(reads);
        if (skuChanged) {
            ProductSkuCode.reserve(entityManager, previousSku, entity.id);
            ProductSkuCode.reserve(entityManager, entity.sku, entity.id);
        }
        clearInvalidFeaturedReferences(entity);
        entityManager.flush();
        return CatalogMapper.toDomain(entity);
    }

    @Override
    public Product savePhotos(Product product) {
        ProductEntity entity = product.id() == null ? null : dao.findById(product.id());
        if (entity == null) throw new be.enrosed.shared.NotFoundException("Product", product.id());
        // Photo actions must not trim legacy text, infer swatches or rewrite commercial data.
        CatalogMapper.applyPhotos(product, entity);
        dao.flush();
        be.enrosed.shared.http.RequestReads.forget(reads);
        return CatalogMapper.toDomain(entity);
    }

    @Override
    public Optional<Product> setStock(long productId, int quantity) {
        ProductEntity entity = dao.findById(productId);
        if (entity == null) return Optional.empty();
        Product before = CatalogMapper.toDomain(entity);
        dao.update("stockQuantity = ?1, inventoryKnown = true where id = ?2", quantity, productId);
        dao.getEntityManager().refresh(entity);
        return Optional.of(before);
    }

    /** A single SQL update avoids lost stock when separate orders arrive together. */
    @Override
    public boolean adjustStock(long productId, int delta) {
        ProductEntity entity = dao.findById(productId);
        if (entity == null) return false;
        boolean updated = dao.update(
                "stockQuantity = stockQuantity + ?1, inventoryKnown = true where id = ?2",
                delta, productId) == 1;
        if (updated) dao.getEntityManager().refresh(entity);
        return updated;
    }

    @Override
    public void deleteById(long id) {
        // A first channel price or stock posting may still be uncommitted; serialize before checking its references.
        ProductEntity entity = dao.findById(id, LockModeType.PESSIMISTIC_WRITE);
        if (entity == null) return;
        if (count("select count(m) from StockMovementEntity m where m.productId = :productId and m.kind in ('PARTNER_SALE', 'PARTNER_BUYBACK')", id) > 0) {
            throw new be.enrosed.shared.BusinessRuleException(
                    "Dit product heeft veilingverkopen. Zet het inactief om de historie te bewaren.");
        }
        if (count("select count(s) from TicaSale s where s.productId = :productId or s.stockProductId = :productId", id) > 0
                || count("select count(m) from StockMovementEntity m where m.productId = :productId and m.ticaSaleId is not null", id) > 0
                || count("select count(p) from ProductChannelPriceEntity p where p.productId = :productId", id) > 0
                || count("select count(p) from ProductTicaLocationPriceEntity p where p.productId = :productId", id) > 0
                || count("select count(p) from ProductChannelPriceHistoryEntity p where p.productId = :productId", id) > 0) {
            throw new be.enrosed.shared.BusinessRuleException(
                    "Dit product heeft TICA-verkopen of kanaalprijshistorie. Zet het inactief om de historie te bewaren.");
        }
        clearFeaturedReferences(id);
        /* Family images are merchandising content and outlive an individual SKU. */
        List<ProductFamilyPhotoEntity> linkedImages = entityManager.createQuery(
                        "from ProductFamilyPhotoEntity image where image.variantProduct.id = :productId",
                        ProductFamilyPhotoEntity.class)
                .setParameter("productId", id)
                .getResultList();
        linkedImages.forEach(image -> image.variantProduct = null);
        entityManager.flush();
        deleteProductOwnedMetadata(id);
        entityManager.createQuery("update ProductSkuCode set productId = null where productId = :id")
                .setParameter("id", id).executeUpdate();
        dao.deleteById(id);
        be.enrosed.shared.http.RequestReads.forget(reads);
    }

    private void clearFeaturedReferences(long productId) {
        entityManager.createQuery(
                        "from ProductFamilyEntity item where item.cardFeaturedProductId = :productId",
                        ProductFamilyEntity.class)
                .setParameter("productId", productId).getResultList()
                .forEach(item -> item.cardFeaturedProductId = null);
        entityManager.createQuery(
                        "from ProductCollectionEntity item where item.featuredProductId = :productId",
                        ProductCollectionEntity.class)
                .setParameter("productId", productId).getResultList()
                .forEach(item -> item.featuredProductId = null);
        entityManager.createQuery(
                        "from CategoryEntity item where item.featuredProductId = :productId",
                        CategoryEntity.class)
                .setParameter("productId", productId).getResultList()
                .forEach(item -> item.featuredProductId = null);
    }

    /** Product edits may inactivate or move a selected member; stale cards must not survive. */
    private void clearInvalidFeaturedReferences(ProductEntity product) {
        if (product.id == null) return;
        entityManager.createQuery(
                        "from ProductFamilyPhotoEntity image where image.variantProduct.id = :productId",
                        ProductFamilyPhotoEntity.class)
                .setParameter("productId", product.id).getResultList().stream()
                .filter(image -> image.family == null
                        || !Objects.equals(image.family.id, product.familyId))
                .forEach(image -> image.variantProduct = null);
        entityManager.createQuery(
                        "from ProductFamilyEntity item where item.cardFeaturedProductId = :productId",
                        ProductFamilyEntity.class)
                .setParameter("productId", product.id).getResultList().stream()
                .filter(family -> !product.active || !Objects.equals(family.id, product.familyId))
                .forEach(family -> family.cardFeaturedProductId = null);

        entityManager.createQuery(
                        "from ProductCollectionEntity item where item.featuredProductId = :productId",
                        ProductCollectionEntity.class)
                .setParameter("productId", product.id).getResultList().stream()
                .filter(collection -> !isCollectionMember(product, collection.id))
                .forEach(collection -> collection.featuredProductId = null);

        ProductFamilyEntity family = product.familyId == null
                ? null : entityManager.find(ProductFamilyEntity.class, product.familyId);
        entityManager.createQuery(
                        "from CategoryEntity item where item.featuredProductId = :productId",
                        CategoryEntity.class)
                .setParameter("productId", product.id).getResultList().stream()
                .filter(category -> !isCategoryMember(product, family, category))
                .forEach(category -> category.featuredProductId = null);
    }

    private boolean isCollectionMember(ProductEntity product, Long collectionId) {
        if (!product.active || product.familyId == null || collectionId == null) return false;
        return entityManager.createQuery(
                        "select count(item) from ProductFamilyCollectionEntity item "
                                + "where item.family.id = :familyId and item.collection.id = :collectionId",
                        Long.class)
                .setParameter("familyId", product.familyId)
                .setParameter("collectionId", collectionId)
                .getSingleResult() > 0;
    }

    private static boolean isCategoryMember(
            ProductEntity product, ProductFamilyEntity family, CategoryEntity category) {
        if (!product.active) return false;
        if (family == null) return Objects.equals(product.categoryId, category.id);
        if (!family.active) return false;
        if (Objects.equals(family.categoryId, category.id)) {
            return true;
        }
        return category.code != null && !category.code.isBlank()
                && Objects.equals(family.categoryKey, CategoryPublicKey.from(category.code));
    }

    private void deleteProductOwnedMetadata(long productId) {
        deleteByProductId("StockBatchMoveEntity", productId);
        deleteByProductId("StockBatchEntity", productId);
        deleteByProductId("ProductSupplierEntity", productId);
        deleteByProductId("ProductExternalIdentifierEntity", productId);
        deleteByProductId("ProductPriceObservationEntity", productId);
        deleteByProductId("ProductProvenanceEntity", productId);
        deleteByProductId("ProductDimensionObservationEntity", productId);
        deleteByProductId("ProductPackageEntity", productId);
    }

    private void deleteByProductId(String entityName, long productId) {
        entityManager.createQuery("delete from " + entityName + " item where item.productId = :productId")
                .setParameter("productId", productId)
                .executeUpdate();
    }

    @Override
    public ReferenceCounts referenceCounts(long productId) {
        return new ReferenceCounts(
                count("select count(l) from PurchaseOrderLineEntity l where l.productId = :productId",
                        productId),
                count("select count(l) from SalesOrderLineEntity l where l.productId = :productId",
                        productId),
                count("select count(i) from SalesPalletItemEntity i where i.productId = :productId",
                        productId),
                count("select count(l) from QuoteRevisionLineEntity l where l.productId = :productId",
                        productId));
    }

    /** A batch start is recorded (a stock_batch_run row), paused or not. */
    private boolean batchesStarted() {
        return entityManager.createQuery("select count(r) from StockBatchRunEntity r", Long.class)
                .getSingleResult() > 0;
    }

    private long count(String query, long productId) {
        return entityManager.createQuery(query, Long.class)
                .setParameter("productId", productId)
                .getSingleResult();
    }

    @Override
    public long countActiveByFamily(long familyId) {
        return dao.count("familyId = ?1 and active = true", familyId);
    }

    @Override
    public long countByCategory(long categoryId) {
        return dao.count("categoryId", categoryId);
    }

    @Override
    public long countByHsCode(String hsCode) {
        return dao.count("hsCode", hsCode);
    }

    @Override
    public long countBySupplier(long supplierId) {
        return dao.count("supplierId", supplierId);
    }
}
