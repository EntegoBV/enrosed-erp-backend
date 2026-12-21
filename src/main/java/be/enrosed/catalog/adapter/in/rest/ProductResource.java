package be.enrosed.catalog.adapter.in.rest;

import be.enrosed.catalog.application.BarcodeOwner;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.catalog.application.BarcodeValidator;
import java.util.stream.Collectors;
import java.util.Map;
import be.enrosed.catalog.domain.StockMovement;
import be.enrosed.catalog.domain.StockLocation;
import be.enrosed.catalog.application.StockService;
import be.enrosed.catalog.application.ProductService;
import be.enrosed.catalog.application.ProductOverviewOrder;
import be.enrosed.catalog.application.ProductVariantLinkService;
import be.enrosed.catalog.application.ProductPhotoExport;
import be.enrosed.catalog.application.ProductPhotoExportService;
import be.enrosed.catalog.domain.Photo;
import be.enrosed.shared.security.AdminIdentityProvider;
import be.enrosed.shared.security.CurrentActor;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.Set;

@Path("/api/products")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
public class ProductResource {

    private final ProductService products;
    private final BarcodeValidator barcodes;
    private final ProductVariantLinkService variantLinks;
    private final ProductFamilyDtoFactory familyDtos;
    private final StockService stock;
    private final ProductOverviewOrder overviewOrder;

    @Inject
    be.enrosed.catalog.application.PhotoDeliveryService photoDelivery;

    @Inject
    be.enrosed.catalog.application.ProductPhotoOverviewService photoOverviews;

    @Inject
    be.enrosed.catalog.application.ProductPhotoCommandService photoCommands;

    @jakarta.inject.Inject
    jakarta.enterprise.inject.Instance<be.enrosed.catalog.application.ProductCostHistoryService> costHistory;

    @Inject
    ProductPhotoExportService photoExport;

    @Inject
    CurrentActor actor;

    @Inject
    public ProductResource(
            ProductService products,
            BarcodeValidator barcodes,
            ProductVariantLinkService variantLinks,
            ProductFamilyDtoFactory familyDtos,
            StockService stock,
            ProductOverviewOrder overviewOrder) {
        this.products = products;
        this.barcodes = barcodes;
        this.variantLinks = variantLinks;
        this.familyDtos = familyDtos;
        this.stock = stock;
        this.overviewOrder = overviewOrder;
    }

    /** Compatibility constructor for focused resource tests. */
    public ProductResource(
            ProductService products,
            BarcodeValidator barcodes,
            ProductVariantLinkService variantLinks,
            ProductFamilyDtoFactory familyDtos,
            StockService stock) {
        this(products, barcodes, variantLinks, familyDtos, stock, null);
    }

    /**
     * Without supplierId: every product, unchanged. With supplierId: the products that supplier makes (its rows,
     * active or inactive, plus products whose own supplier it is without a row yet); on this URL only the purchase
     * fields are that supplier's ("bij deze leverancier") and {@code offer} is filled; supplierId stays the product's
     * preferred. Inactive offers stay in, so existing purchase lines keep their name, carton and stock.
     */
    @GET
    @be.enrosed.shared.http.ListETag
    public List<ProductDto> list(@QueryParam("supplierId") Long supplierId) {
        if (supplierId == null) return products.list().stream().map(ProductDto::from).toList();
        List<ProductService.Offered> offered = products.offeredBy(supplierId);
        Map<Long, be.enrosed.catalog.domain.ProductSupplier> offers = new java.util.HashMap<>();
        offered.forEach(item -> offers.put(item.product().id(), item.offer()));
        List<be.enrosed.catalog.domain.Product> found = offered.stream().map(ProductService.Offered::product).toList();
        if (overviewOrder != null) found = overviewOrder.sort(found);
        return found.stream().map(product -> {
            be.enrosed.catalog.domain.ProductSupplier offer = offers.get(product.id());
            return ProductDto.from(product.withPurchasePrice(offer.exwPrice(), offer.exwCurrency(),
                            offer.extraUnitCost()))
                    .withOffer(ProductDto.ProductSupplierOfferDto.of(offer));
        }).toList();
    }

    /** The units a product can be sold per ("stuk", "bowl", ...), in pick-list order, in Dutch. */
    @GET
    @Path("/unit-names")
    public List<UnitDto.Name> unitNames() {
        return be.enrosed.shared.UnitNames.KEYS.stream().map(UnitDto.Name::of).toList();
    }

    @GET
    @Path("/{id}")
    public ProductDto get(@PathParam("id") long id) {
        return ProductDto.from(products.get(id));
    }

    @POST
    public Response create(ProductDto dto) {
        var created = products.create(dto.toDomain(null));
        return Response.status(Response.Status.CREATED).entity(ProductDto.from(created)).build();
    }

    @PUT
    @Path("/{id}")
    public ProductDto update(@PathParam("id") long id, ProductDto dto) {
        var current = products.get(id);
        var changes = dto.toDomainForUpdate(current);
        return ProductDto.from(products.update(id, changes));
    }

    /** Applies explicitly selected common master data to selected variants in one transaction. */
    @POST
    @Path("/{sourceId}/apply-shared-fields")
    public ProductService.SharedFieldsResult applySharedFields(
            @PathParam("sourceId") long sourceId, ApplySharedFieldsRequest request) {
        if (request == null) {
            throw new BusinessRuleException("Geen gedeelde productgegevens meegestuurd");
        }
        return products.applySharedFields(
                sourceId,
                request.expectedFamilyId(),
                request.targetProductIds(),
                request.fields());
    }

    public record ApplySharedFieldsRequest(
            Long expectedFamilyId,
            List<Long> targetProductIds,
            Set<ProductService.SharedField> fields) {}

    /** Explicit family assignment; a null id intentionally unlinks the SKU. */
    @PUT
    @Path("/{id}/family")
    public ProductDto assignFamily(
            @PathParam("id") long id, FamilyAssignmentRequest request) {
        if (request == null) throw new BadRequestException("Geen familie-opdracht meegestuurd");
        return ProductDto.from(products.assignFamily(id, request.familyId()));
    }

    public record FamilyAssignmentRequest(Long familyId) {}

    /** Links two existing SKUs while the server owns family creation and membership details. */
    @POST
    @Path("/{id}/variants")
    @Transactional
    public ProductFamilyDto linkVariant(
            @PathParam("id") long id, ProductVariantLinkRequest request) {
        if (request == null || request.variantProductId() == null) {
            throw new BadRequestException("Kies een product om als variant te koppelen");
        }
        return familyDtos.from(variantLinks.link(id, request.variantProductId()).family());
    }

    /**
     * The line of landed costs the product carried, newest first; never pruned.
     * Each row names its container as it is called today, also when it is in the trash.
     */
    @GET
    @Path("/{id}/cost-history")
    public List<ProductCostHistoryDto> costHistory(@PathParam("id") long id) {
        products.get(id);
        return costHistory.get().history(id).stream().map(ProductCostHistoryDto::of).toList();
    }

    /** The pieces per location for one product, zeros included. */
    @GET
    @Path("/{id}/stock")
    public List<ProductStockDto> stockLevels(@PathParam("id") long id) {
        products.get(id);
        return stock.levelsFor(id).stream()
                .map(level -> new ProductStockDto(level.location().id(), level.location().code(),
                        level.location().name(), level.location().kind().dutchLabel(),
                        level.location().countsForWebsite(), level.quantity(), level.loosePieces(), level.piecesPerUnit()))
                .toList();
    }

    public record ProductStockDto(long locationId, String code, String name, String kindLabel,
                                  boolean countsForWebsite, int quantity, int loosePieces, int piecesPerUnit) {}

    /**
     * Manual stock correction at one location (the warehouse when none is
     * given); the product PUT deliberately leaves stock alone.
     */
    @POST
    @Path("/{id}/stock")
    public ProductDto setStock(@PathParam("id") long id, StockRequest request) {
        if (request == null || request.quantity() == null) {
            throw new BusinessRuleException("Geef het nieuwe aantal stuks op");
        }
        long locationId = request.locationId() != null ? request.locationId() : stock.mainLocation().id();
        if (request.loosePieces() == null)
            stock.setLevel(id, locationId, request.quantity(), StockMovement.Kind.MANUAL_CORRECTION, request.reference());
        else stock.setLevel(id, locationId, request.quantity(), request.loosePieces(),
                StockMovement.Kind.MANUAL_CORRECTION, request.reference());
        return ProductDto.from(products.get(id));
    }

    public record StockRequest(Integer quantity, Long locationId, String reference, Integer loosePieces) {
        public StockRequest(Integer quantity, Long locationId, String reference) { this(quantity, locationId, reference, null); }
    }

    /** Moves pieces between two locations. */
    @POST
    @Path("/{id}/stock/transfer")
    public ProductDto transferStock(@PathParam("id") long id, TransferRequest request) {
        if (request == null || request.fromLocationId() == null || request.toLocationId() == null
                || request.quantity() == null) {
            throw new BusinessRuleException("Kies van waar, naar waar en hoeveel");
        }
        stock.transfer(id, request.fromLocationId(), request.toLocationId(), request.quantity(), request.note());
        return ProductDto.from(products.get(id));
    }

    public record TransferRequest(Long fromLocationId, Long toLocationId, Integer quantity, String note) {}

    /** Pieces leaving the shelf as broken or as a demo for a customer. */
    @POST
    @Path("/{id}/stock/take-out")
    public ProductDto takeOut(@PathParam("id") long id, TakeOutRequest request) {
        if (request == null || request.quantity() == null || request.kind() == null) {
            throw new BusinessRuleException("Kies beschadigd of demo, en hoeveel");
        }
        long locationId = request.locationId() != null ? request.locationId() : stock.mainLocation().id();
        stock.takeOut(id, locationId, request.quantity(), request.kind(), request.note(), request.purchaseOrderId());
        return ProductDto.from(products.get(id));
    }

    public record TakeOutRequest(Long locationId, Integer quantity, StockMovement.Kind kind, String note,
                                 Long purchaseOrderId) {}

    /** The stock book for one product, newest first. */
    @GET
    @Path("/{id}/stock-movements")
    public List<StockMovementDto> stockMovements(@PathParam("id") long id) {
        Map<Long, String> names = stock.locations().stream()
                .collect(Collectors.toMap(StockLocation::id, StockLocation::name));
        return products.stockMovements(id).stream()
                .map(m -> new StockMovementDto(m.id(), m.at(), m.delta(), m.quantityAfter(),
                        m.kind().name(), m.kind().dutchLabel(), m.reference(), m.actor(),
                        m.locationId(), m.locationId() == null ? null : names.get(m.locationId()),
                        m.purchaseOrderId(), m.ticaSaleId(), m.sourceSoldAt(),
                        m.ticaSaleId() == null && !m.kind().isPartnerReport(),
                        m.looseDelta(), m.loosePiecesAfter(), m.unitPieces(), m.sourceQuantity(), m.sourceUnit()))
                .toList();
    }

    @DELETE
    @Path("/{id}/stock-movements/{movementId}")
    public Response deleteStockMovement(
            @PathParam("id") long id, @PathParam("movementId") long movementId) {
        products.deleteStockMovement(id, movementId);
        return Response.noContent().build();
    }

    public record StockMovementDto(Long id, java.time.Instant at, int delta, int quantityAfter,
                                   String kind, String kindLabel, String reference, String actor,
                                   Long locationId, String locationName, Long purchaseOrderId,
                                   Long ticaSaleId, java.time.LocalDateTime sourceSoldAt, boolean deletable,
                                   int looseDelta, int loosePiecesAfter, Integer unitPieces,
                                   java.math.BigDecimal sourceQuantity, String sourceUnit) {}

    /** Copies a product, usually to make the same style in another colour. */
    @POST
    @Path("/{id}/duplicate")
    public Response duplicate(@PathParam("id") long id, DuplicateRequest request) {
        var copy = variantLinks.duplicateAsVariant(
                id,
                request == null ? null : request.colour(),
                request == null ? null : request.colourHex(),
                request == null ? null : request.variantSize());
        return Response.status(Response.Status.CREATED).entity(ProductDto.from(copy)).build();
    }

    /** Additive request: older clients that only send colour remain compatible. */
    public record DuplicateRequest(String colour, String colourHex, String variantSize) {}

    @DELETE
    @Path("/{id}")
    public Response delete(@PathParam("id") long id) {
        products.delete(id);
        return Response.noContent().build();
    }

    /**
     * Validates a barcode without saving - for instant feedback in the form.
     * A well-formed code that already sits on another product is reported
     * as invalid too, naming that product and level.
     */
    @GET
    @Path("/barcode-check")
    public BarcodeValidator.Result checkBarcode(
            @QueryParam("value") String value, @QueryParam("excludeProductId") Long excludeProductId) {
        BarcodeValidator.Result result = barcodes.validate(value);
        if (!result.valid() || value == null || value.isBlank()) return result;
        BarcodeOwner owner = products.barcodeOwner(value, excludeProductId);
        return owner == null ? result : BarcodeValidator.Result.fail(owner.describe(value.trim()));
    }

    /* ------------------------------------------------------ photo export */

    public record PhotoExportRequest(String scope, String photos, String language, Set<Long> productIds) {}

    public record PhotoExportPrepared(String downloadUrl, String fileName, Instant expiresAt,
                                      int productCount, int photoCount, long totalBytes) {}

    /**
     * Prepares a ZIP of original product photos plus a read-me without
     * prices, and answers with a short-lived download link. Nothing is
     * built yet: the ZIP streams when the browser follows the link.
     */
    @io.quarkus.vertx.http.Uncompressed // carries a token or session: never compressed (BREACH)
    @POST
    @Path("/photo-export")
    public PhotoExportPrepared preparePhotoExport(PhotoExportRequest body) {
        ProductPhotoExport.Request request = ProductPhotoExport.Request.parse(
                body == null ? null : body.scope(),
                body == null ? null : body.photos(),
                body == null ? null : body.language(),
                body == null ? null : body.productIds());
        ProductPhotoExportService.Prepared prepared = photoExport.prepare(request, actor.name());
        return new PhotoExportPrepared(
                "/api/products/photo-export/" + prepared.ticket().token(),
                ProductPhotoExport.fileName(prepared.ticket().exportDate()),
                prepared.ticket().expiresAt(),
                prepared.plan().productCount(),
                prepared.plan().photoCount(),
                prepared.totalBytes());
    }

    /**
     * Streams the prepared ZIP. The token is the authorization, so a plain
     * browser download works without an Authorization header; it stays
     * valid for 15 minutes and may be used again to retry.
     */
    @GET
    @Path("/photo-export/{token}")
    @PermitAll
    @Produces(MediaType.WILDCARD)
    public Response downloadPhotoExport(@PathParam("token") String token) {
        var ticket = photoExport.ticket(token).orElse(null);
        if (ticket == null) {
            return Response.status(Response.Status.NOT_FOUND)
                    .type("text/plain; charset=UTF-8")
                    .entity("Deze downloadlink is verlopen of ongeldig. "
                            + "Bereid de ZIP opnieuw voor via Foto’s exporteren in het ERP.")
                    .header("Cache-Control", "no-store")
                    .build();
        }
        ProductPhotoExport.Plan plan = photoExport.plan(ticket.request());
        var exportedAt = photoExport.now();
        StreamingOutput body = output -> photoExport.write(plan, ticket.exportDate(), exportedAt, output);
        return Response.ok(body)
                .type("application/zip")
                .header("Content-Disposition", "attachment; filename=\""
                        + ProductPhotoExport.fileName(ticket.exportDate()) + "\"")
                .header("Cache-Control", "private, no-store")
                .header("X-Content-Type-Options", "nosniff")
                .header("Referrer-Policy", "no-referrer")
                .build();
    }

    /* ------------------------------------------------------------ fotos */

    /**
     * Uploads a photo. No count limit and no rescaling: the file is kept
     * exactly as it arrives.
     */
    @POST
    @Path("/{id}/photos")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public ProductDto uploadPhoto(@PathParam("id") long id, @RestForm("file") FileUpload file)
            throws IOException {
        if (file == null) {
            throw new BadRequestException("Geen bestand meegestuurd");
        }
        try (InputStream data = Files.newInputStream(file.uploadedFile())) {
            return ProductDto.from(products.addPhoto(id, file.fileName(), data));
        }
    }

    /** Shows the photo in the browser, in original quality. */
    @GET
    @Path("/{id}/photos/{photoId}")
    @Produces(MediaType.WILDCARD)
    public Response viewPhoto(@PathParam("id") long id, @PathParam("photoId") long photoId) {
        Photo photo = products.photo(id, photoId);
        return PhotoResponses.inline(
                products.photoData(photo.storageKey()),
                        photo.contentType(), photo.originalFilename())
                .header("Cache-Control", "private, max-age=60")
                .build();
    }

    /** Reports exact sizes of read-only copies while retaining the original upload. */
    @GET @Path("/{id}/photos/{photoId}/renditions")
    public be.enrosed.catalog.application.PhotoDeliveryService.Images photoRenditions(
            @PathParam("id") long id, @PathParam("photoId") long photoId,
            @QueryParam("width") Integer width, @QueryParam("quality") Integer quality) {
        Photo photo = products.photo(id, photoId);
        String base = "/api/products/" + id + "/photos/" + photoId;
        return photoDelivery.metadata(photoSource(photo), base + "/renditions", base, width, quality);
    }

    @GET @Path("/{id}/photos/{photoId}/renditions/{profile}") @Produces(MediaType.WILDCARD)
    public Response photoRendition(@PathParam("id") long id, @PathParam("photoId") long photoId,
                                  @PathParam("profile") String profile,
                                  @QueryParam("width") Integer width, @QueryParam("quality") Integer quality,
                                  @QueryParam("thumbnail") boolean thumbnail,
                                  @HeaderParam("If-None-Match") String ifNoneMatch) {
        Photo photo = products.photo(id, photoId);
        if ("original".equals(profile) || "large".equals(profile)) return viewPhoto(id, photoId);
        var rendition = thumbnail && "small".equals(profile)
                ? photoDelivery.thumbnail(photoSource(photo))
                : photoDelivery.render(photoSource(photo), profile, width, quality);
        String etag = "\"" + rendition.sha256() + "\"";
        /* The browser's copy is still this one: no body (2026-12-15). */
        if (be.enrosed.shared.http.EntityTags.matches(ifNoneMatch, etag)) {
            return Response.notModified().header("Cache-Control", "private, max-age=86400").header("ETag", etag).build();
        }
        return PhotoResponses.inline(new java.io.ByteArrayInputStream(rendition.bytes()),
                        rendition.contentType(), rendition.filename())
                .header("Cache-Control", "private, max-age=86400")
                .header("ETag", etag).build();
    }

    private be.enrosed.catalog.application.PhotoDeliveryService.Source photoSource(Photo photo) {
        return new be.enrosed.catalog.application.PhotoDeliveryService.Source(
                photo.storageKey(), photo.originalFilename(), photo.contentType(), photo.sizeBytes(),
                photo.widthPx(), photo.heightPx(), () -> products.photoData(photo.storageKey()));
    }

    /** Downloads the photo under its original file name. */
    @GET
    @Path("/{id}/photos/{photoId}/download")
    @Produces(MediaType.WILDCARD)
    public Response downloadPhoto(@PathParam("id") long id, @PathParam("photoId") long photoId) {
        Photo photo = products.photo(id, photoId);
        return PhotoResponses.attachment(
                        products.photoData(photo.storageKey()),
                        photo.contentType(), photo.originalFilename())
                .build();
    }

    @DELETE
    @Path("/{id}/photos/{photoId}")
    public ProductDto deletePhoto(@PathParam("id") long id, @PathParam("photoId") long photoId) {
        return ProductDto.from(products.removePhoto(id, photoId));
    }

    /** Orders the photo series as given; the first becomes the primary photo. */
    @PUT
    @Path("/{id}/photos/order")
    public ProductDto reorderPhotos(@PathParam("id") long id, List<Long> photoIdsInOrder) {
        return ProductDto.from(products.reorderPhotos(id, photoIdsInOrder));
    }

    /* ------------------------------------------------------ fotorollen */

    /** Own photos, the family's series photos and which photo fills which role. */
    @GET
    @Path("/{id}/photo-overview")
    public ProductPhotoOverviewDto photoOverview(@PathParam("id") long id) {
        return photoOverviews.overview(id);
    }

    /** {@code photoKey} "F221" (series) or "P5501" (own); null gives the role back to automatic. */
    public record PhotoRoleRequest(ProductPhotoOverviewDto.Role role, String photoKey) {}

    @PUT
    @Path("/{id}/photo-roles")
    public ProductPhotoOverviewDto setPhotoRole(@PathParam("id") long id, PhotoRoleRequest request) {
        if (request == null || request.role() == null) {
            throw new BadRequestException("Kies waarvoor de foto gebruikt wordt");
        }
        return photoCommands.setRole(id, request.role(), request.photoKey());
    }

    public record PhotoPromoteRequest(String photoKey, ProductPhotoOverviewDto.Scope scope) {}

    /** Moves an own photo into the product's series ("Zet in de reeks"), or clears a duplicate. */
    @POST
    @Path("/{id}/photos/promote")
    public ProductPhotoOverviewDto promotePhoto(@PathParam("id") long id, PhotoPromoteRequest request) {
        if (request == null || request.photoKey() == null || request.photoKey().isBlank()) {
            throw new BadRequestException("Kies welke foto in de reeks komt");
        }
        return photoCommands.promote(id, request.photoKey(), request.scope());
    }

    public record PhotoLeadRequest(be.enrosed.catalog.domain.PhotoRole role, boolean lead) {}

    /** Lets this photo open the website or the printed catalogue, or takes that role away. */
    @PUT
    @Path("/{id}/photos/{photoId}/lead")
    public ProductDto setPhotoLead(@PathParam("id") long id, @PathParam("photoId") long photoId,
                                   PhotoLeadRequest request) {
        if (request == null) throw new BadRequestException("Geen keuze meegestuurd");
        return ProductDto.from(products.setPhotoLead(id, photoId, request.role(), request.lead()));
    }
}
