package be.enrosed.catalog.adapter.in.rest;

import be.enrosed.catalog.adapter.out.persistence.CanonicalCatalogDaos;
import be.enrosed.catalog.domain.Product;
import be.enrosed.shared.http.ListETag;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.persistence.EntityManager;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import java.math.BigDecimal;
import java.util.List;

/** Read-only staff projections. No photos, translations or supplier terms in the home response. */
@Path("/api/dashboard")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
public class CatalogDashboardResource {
    private final EntityManager em;
    private final CanonicalCatalogDaos.Families families;
    private final ProductFamilyDtoFactory familyDtos;

    public CatalogDashboardResource(EntityManager em, CanonicalCatalogDaos.Families families,
                                    ProductFamilyDtoFactory familyDtos) {
        this.em = em;
        this.families = families;
        this.familyDtos = familyDtos;
    }

    public record StockRow(Long id, String name, boolean demo, boolean inventoryKnown, int stockQuantity,
                           BigDecimal landedCostEur, BigDecimal computedSalesPriceEur) {}

    /** Use the product's exact pricing rule, including fixed prices and rounding. All SKUs count for stock. */
    @GET @Path("/products") @ListETag
    public List<StockRow> products() {
        return em.createQuery("""
                select p.id, p.name, p.demo, p.inventoryKnown, p.stockQuantity, p.landedCostEur,
                       p.fixedSalesPriceEur, p.markupPct from ProductEntity p order by p.id
                """, Object[].class).getResultList().stream()
                .map(row -> new StockRow((Long) row[0], (String) row[1], (Boolean) row[2],
                        (Boolean) row[3], (Integer) row[4], (BigDecimal) row[5],
                        Product.calculateSalesPriceEur((BigDecimal) row[6], (BigDecimal) row[5], (BigDecimal) row[7])))
                .toList();
    }

    public record Attention(long count) {}

    @GET @Path("/catalog-attention") @ListETag
    public Attention attention() {
        return new Attention(familyDtos.countActiveWithIssues(families.list("active = true")));
    }
}
