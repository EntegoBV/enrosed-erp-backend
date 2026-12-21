package be.enrosed.research;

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

import static be.enrosed.research.CompanyResearch.*;

@Path("/api/company-research/{kind}/{id}")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class CompanyResearchResource {
    private final CompanyResearchService research;

    public CompanyResearchResource(CompanyResearchService research) { this.research = research; }

    /** Polling never starts a lookup. */
    @GET
    public Response get(@PathParam("kind") Kind kind, @PathParam("id") long id) {
        return result(research.get(kind, id));
    }

    /** Opening a request reuses the result prepared at intake. Only an explicit refresh bypasses the day cache. */
    @POST
    public Response open(@PathParam("kind") Kind kind, @PathParam("id") long id,
                         @QueryParam("refresh") @DefaultValue("false") boolean refresh) {
        return result(research.start(kind, id, refresh));
    }

    @GET
    @Path("previous")
    public Response previous(@PathParam("kind") Kind kind, @PathParam("id") long id) {
        if (kind != Kind.CUSTOMER) throw new jakarta.ws.rs.NotFoundException();
        return result(research.previous(id));
    }

    private static Response result(Object view) {
        return Response.ok(view).header("Cache-Control", "private, no-store").build();
    }
}
