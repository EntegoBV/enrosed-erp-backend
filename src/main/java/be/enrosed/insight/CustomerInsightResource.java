package be.enrosed.insight;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/** A private staff view. A read or a refresh of the figures never calls the AI. */
@Path("/api/customers")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class CustomerInsightResource {
    private final CustomerInsightService insights;
    public CustomerInsightResource(CustomerInsightService insights) { this.insights = insights; }

    @GET
    @Path("/insight-overview")
    public Response directory() { return privateView(insights.directory()); }

    @GET
    @Path("/{id}/insight")
    public Response read(@PathParam("id") long id, @QueryParam("refresh") @DefaultValue("false") boolean refresh) {
        return privateView(insights.read(id, refresh));
    }

    @POST
    @Path("/{id}/insight/advice")
    public Response advise(@PathParam("id") long id, @QueryParam("regenerate") @DefaultValue("false") boolean regenerate) {
        return privateView(insights.advise(id, regenerate));
    }

    @GET
    @Path("/{id}/insight/history")
    public Response history(@PathParam("id") long id, @QueryParam("before") long before) {
        return privateView(insights.earlier(id, before));
    }

    private static Response privateView(Object value) {
        return Response.ok(value).header("Cache-Control", "private, no-store").build();
    }
}
