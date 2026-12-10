package be.enrosed.catalog.adapter.in.rest;

import be.enrosed.catalog.application.ProductChannelPriceService;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriInfo;
import java.util.List;

@Path("/api/products/{id}/channel-prices")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
public class ProductChannelPriceResource {
    @Inject ProductChannelPriceService prices;
    @Context UriInfo uri;

    @GET public List<ProductChannelPriceService.Price> list(@PathParam("id") long id) {
        return prices.prices(id);
    }

    @PUT @Path("/TICA")
    public ProductChannelPriceService.Price update(@PathParam("id") long id, @QueryParam("location") String location,
                                                   @QueryParam("stockLocationId") Long pointId,
                                                   ProductChannelPriceService.Change change) {
        validateSelector(pointId, location);
        return prices.update(id, pointId, location, change);
    }

    @GET @Path("/TICA/history")
    public List<ProductChannelPriceService.History> history(@PathParam("id") long id,
                                                         @QueryParam("location") String location,
                                                         @QueryParam("stockLocationId") Long pointId) {
        validateSelector(pointId, location);
        return prices.history(id, pointId, location);
    }

    private void validateSelector(Long pointId, String name) {
        // RESTEasy converts an explicitly empty numeric parameter to null. Only an absent selector means general.
        var params = uri.getQueryParameters();
        var ids = params.get("stockLocationId");
        var names = params.get("location");
        if ((ids != null && (ids.size() != 1 || pointId == null || pointId < 1))
                || (names != null && (names.size() != 1 || name == null || name.isBlank()))
                || (ids != null && names != null))
            throw new BadRequestException("Geef precies één geldig verkooppunt op.");
    }
}
