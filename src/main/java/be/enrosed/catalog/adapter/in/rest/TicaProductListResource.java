package be.enrosed.catalog.adapter.in.rest;

import be.enrosed.catalog.application.ProductListPdf;
import be.enrosed.catalog.application.TicaProductListExport;
import be.enrosed.shared.UnprocessableBusinessRuleException;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Set;

@Path("/api/stock/locations/{id}/tica-products.pdf")
@Produces("application/pdf")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
public class TicaProductListResource {
    @Inject TicaProductListExport export;

    public record Selection(Set<Long> productIds) {}

    @GET
    public Response assortment(@PathParam("id") long id) {
        return download(export.load(id, null));
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Response selected(@PathParam("id") long id, Selection selection) {
        if (selection == null || selection.productIds() == null)
            throw new UnprocessableBusinessRuleException("Kies minstens één product voor de productlijst.");
        return download(export.load(id, selection.productIds()));
    }

    private static Response download(TicaProductListExport.Data data) {
        byte[] pdf = ProductListPdf.render(data.locationName(), data.rows(), data.thumbnails());
        return Response.ok(pdf, "application/pdf")
                .header("Content-Disposition", "attachment; filename=\"" + data.filename() + "\"")
                .header("Cache-Control", "private, no-store").build();
    }
}
