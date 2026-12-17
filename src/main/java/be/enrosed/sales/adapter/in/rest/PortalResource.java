package be.enrosed.sales.adapter.in.rest;

import be.enrosed.catalog.application.ProductService;
import be.enrosed.catalog.adapter.in.rest.PhotoResponses;
import be.enrosed.catalog.adapter.in.rest.UnitDto;
import be.enrosed.catalog.domain.OrderSteps;
import be.enrosed.catalog.domain.Photo;
import be.enrosed.catalog.domain.PackagingKind;
import be.enrosed.catalog.domain.Product;
import be.enrosed.sales.application.CustomerService;
import be.enrosed.sales.application.QuoteService;
import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.application.port.out.QuoteDocumentRenderer;
import be.enrosed.sales.domain.*;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.Language;
import be.enrosed.shared.adapter.in.rest.BusinessRuleMapper;
import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.math.BigDecimal;
import java.util.List;

/**
 * The customer side of the quote.
 *
 * Reachable with only a portal token, no account: whoever has the link from
 * the mail may view the quote and respond to it.
 *
 * Mind what does <b>not</b> leave through here: cost price, margin and the
 * difference between strict and mixed pallets stay inside. The customer gets
 * their own view, not ours with a filter on top.
 */
@Path("/api/portal")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@PermitAll
public class PortalResource {

    private final QuoteService quotes;
    private final SalesOrderService salesOrders;
    private final CustomerService customers;
    private final ProductService products;
    private final CustomerQuoteMapper customerQuotes;

    public PortalResource(QuoteService quotes, SalesOrderService salesOrders,
                          CustomerService customers, ProductService products,
                          CustomerQuoteMapper customerQuotes) {
        this.quotes = quotes;
        this.salesOrders = salesOrders;
        this.customers = customers;
        this.products = products;
        this.customerQuotes = customerQuotes;
    }

    /* ------------------------------------------------------------ DTOs */

    /** Product the customer can add; without cost price, obviously. */
    public record CatalogItem(Long productId, String sku, String description, String photoUrl,
                              int piecesPerCarton, BigDecimal unitPrice,
                              /* Available from stock, or do we need to order it first? */
                              boolean inventoryKnown, boolean inStock,
                              String salesUnit, Integer piecesPerDisplay,
                              /* What one piece is called, in the portal's language ("per bowl"). */
                              UnitDto unit,
                              /* The product's "Verkocht per" (CARTON, PACKAGE or UNIT), for wording. */
                              String orderStep,
                              /* The multiple this quote rounds a new line to; 1 where it keeps exact pieces. */
                              int unitsPerOrderStep) {
        public CatalogItem(Long productId, String sku, String description, String photoUrl,
                           int piecesPerCarton, BigDecimal unitPrice, boolean inventoryKnown, boolean inStock,
                           String salesUnit, Integer piecesPerDisplay) {
            this(productId, sku, description, photoUrl, piecesPerCarton, unitPrice,
                    inventoryKnown, inStock, salesUnit, piecesPerDisplay, null, "CARTON", Math.max(1, piecesPerCarton));
        }

        public CatalogItem(Long productId, String sku, String description, String photoUrl,
                           int piecesPerCarton, BigDecimal unitPrice, boolean inventoryKnown, boolean inStock) {
            this(productId, sku, description, photoUrl, piecesPerCarton, unitPrice,
                    inventoryKnown, inStock, "PIECE", null);
        }
    }

    public record AcceptRequest(String signedByName, String message) {}
    public record RejectRequest(String message) {}
    public record ProposalLine(Long productId, int quantity, String note) {}
    public record ProposeRequest(String proposedBy, String message, List<ProposalLine> lines) {}

    /**
     * What the customer can still add.
     *
     * The token is the key here: only whoever has the quote link sees this
     * list, and even then without cost price or margin.
     */
    @GET
    @Path("/{token}/products")
    public Response catalog(@PathParam("token") String token,
                            @QueryParam("language") String preferredLanguage) {
        SalesOrder order = quotes.byToken(token);
        if (salesOrders.hasAdvanceAgreement(order)) return privateAnswer(List.of());
        Customer customer = order.customerId() == null ? null : customers.get(order.customerId());
        Language language = preferredLanguage != null && !preferredLanguage.isBlank()
                ? Language.of(preferredLanguage)
                : customer == null ? Language.NL : customer.language();
        /* The same multiple the proposal will round to: none on a quote that keeps exact pieces, and
           none for a product whose line on this quote staff set to per piece. */
        boolean exact = salesOrders.keepsExactQuantities(order);
        java.util.Set<Long> perPiece = exact ? java.util.Set.of() : order.lines().stream()
                .filter(line -> line.productId() != null && line.countsPerPiece())
                .map(SalesOrderLine::productId).collect(java.util.stream.Collectors.toSet());
        List<Product> offered = products.list().stream().filter(Product::active).toList();
        /* The customer's own agreed price where the quote takes it: what an adopted line will cost. */
        java.util.Map<Long, BigDecimal> agreed = salesOrders.customerPricesFor(order, offered);
        /* When the quote left concept, read once: a product added to it costs what its own lines cost. */
        java.time.Instant leftConcept = salesOrders.leftConcept(order);
        return privateAnswer(offered.stream()
                .map(product -> new CatalogItem(
                        product.id(),
                        product.sku(),
                        product.describeIn(language),
                        product.photoForSalesDocument() == null ? null
                                : "/api/portal/" + token + "/products/" + product.id() + "/photo",
                        product.carton() == null ? 1 : product.carton().piecesPerCarton(),
                        agreed.getOrDefault(product.id(), salesOrders.unitPriceFor(product, order, leftConcept)),
                        product.inventoryKnown(),
                        product.stockQuantity() > 0,
                        product.packaging() != null && product.packaging().soldAsDisplay() ? "DISPLAY" : "PIECE",
                        product.packaging() != null && product.packaging().kind() == PackagingKind.DISPLAY
                                && product.packaging().piecesPerUnit() != null && product.packaging().piecesPerUnit() > 1
                                ? product.packaging().piecesPerUnit() : null,
                        UnitDto.of(product.packaging() == null ? null : product.packaging().unitKey(), language),
                        (perPiece.contains(product.id()) ? be.enrosed.catalog.domain.OrderStep.UNIT
                                : product.packaging().orderStep()).name(),
                        exact || perPiece.contains(product.id()) ? 1 : OrderSteps.unitsPerStep(product)))
                .toList());
    }

    /** It may carry the customer's own agreed prices: never kept by a browser or a shared cache. */
    private static Response privateAnswer(List<CatalogItem> items) {
        return Response.ok(items).header("Cache-Control", "no-store, private").build();
    }

    /** Product photo for the portal; reachable with the token instead of a login. */
    @GET
    @Path("/{token}/products/{productId}/photo")
    @Produces(MediaType.WILDCARD)
    public Response photo(@PathParam("token") String token, @PathParam("productId") long productId) {
        try {
            quotes.byToken(token);
        } catch (BusinessRuleException refusal) {
            return refusalAsJson(refusal);
        }
        Product product = products.get(productId);
        if (!product.active()) return Response.status(Response.Status.NOT_FOUND).build();
        Photo photo = product.photoForSalesDocument();
        if (photo == null) return Response.status(Response.Status.NOT_FOUND).build();
        return PhotoResponses.inline(products.photoData(photo.storageKey()), photo.contentType())
                .header("Cache-Control", "public, max-age=86400")
                .build();
    }

    /* ---------------------------------------------------------- lezen */

    @GET
    @Path("/{token}")
    public CustomerQuoteView open(@PathParam("token") String token,
                                  @QueryParam("language") String language) {
        SalesOrder order = quotes.openByToken(token);
        return customerQuotes.portal(order, language);
    }

    @GET
    @Path("/{token}/pdf")
    @Produces("application/pdf")
    public Response pdf(@PathParam("token") String token) {
        SalesOrder order;
        try {
            order = quotes.byToken(token);
        } catch (BusinessRuleException refusal) {
            return refusalAsJson(refusal);
        }
        QuoteDocumentRenderer.Document document = quotes.document(order.id());
        return Response.ok(document.content())
                .header("Content-Disposition", "attachment; filename=\"" + document.filename() + "\"")
                .build();
    }

    /**
     * The PDF and photo routes produce no JSON, so the mapper's refusal went
     * out as a printed map under the type of the file. A link that only says
     * "being updated" or "cancelled" answers the usual JSON error here too.
     */
    private static Response refusalAsJson(BusinessRuleException refusal) {
        return Response.fromResponse(new BusinessRuleMapper().toResponse(refusal))
                .type(MediaType.APPLICATION_JSON_TYPE).build();
    }

    /* -------------------------------------------------------- reageren */

    /** The customer signs for approval; the typed name is the signature. */
    @POST
    @Path("/{token}/accept")
    public CustomerQuoteView accept(@PathParam("token") String token, AcceptRequest request) {
        return customerQuotes.portal(quotes.acceptByCustomer(token,
                request == null ? null : request.signedByName(),
                request == null ? null : request.message()), null);
    }

    @POST
    @Path("/{token}/reject")
    public CustomerQuoteView reject(@PathParam("token") String token, RejectRequest request) {
        return customerQuotes.portal(
                quotes.rejectByCustomer(token, request == null ? null : request.message()), null);
    }

    /**
     * The customer withdraws their proposal.
     *
     * The proposal stays in the history; the quote simply lies with them
     * again instead of with us.
     */
    @POST
    @Path("/{token}/withdraw")
    public CustomerQuoteView withdraw(@PathParam("token") String token) {
        return customerQuotes.portal(quotes.withdrawRevision(token), null);
    }

    /**
     * The customer proposes changes. This does not alter the quote - it is a
     * proposal that comes to us for approval.
     */
    @POST
    @Path("/{token}/propose")
    public CustomerQuoteView propose(@PathParam("token") String token, ProposeRequest request) {
        List<QuoteRevision.Line> lines = request == null || request.lines() == null
                ? List.of()
                : request.lines().stream()
                        .map(line -> new QuoteRevision.Line(null, line.productId(), line.quantity(), line.note()))
                        .toList();

        quotes.proposeRevision(token, lines,
                request == null ? null : request.proposedBy(),
                request == null ? null : request.message());

        return customerQuotes.portal(quotes.byToken(token), null);
    }
}
