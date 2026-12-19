package be.enrosed.sales.adapter.in.rest;

import be.enrosed.sales.application.PickSessions;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

@Path("/api/sales-orders/pick-sessions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
public class PickSessionResource {
    @Inject PickSessions sessions;
    private Response fresh(Object value) { return Response.ok(value).header("Cache-Control", "no-store").build(); }

    @GET public Response list() { return fresh(sessions.list()); }
    @GET @Path("/article") public Response article(@QueryParam("sku") String sku) { return fresh(sessions.article(sku)); }
    @GET @Path("/{id}") public Response get(@PathParam("id") String id) { return fresh(sessions.get(id)); }
    @POST @Path("/{id}") public Response apply(@PathParam("id") String id, PickSessions.Input input) {
        return fresh(sessions.apply(id, input));
    }
}
