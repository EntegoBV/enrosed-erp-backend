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

@Path("/api/company-research")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class CompanyResearchResource {
    private final CompanyResearchService research;

    public CompanyResearchResource(CompanyResearchService research) { this.research = research; }

    @GET
    @Path("customers")
    public Response customers() {
        return result(research.customerStatuses());
    }

    /** The same quota and persistent evidence as the saved form, without receiving contact or address fields. */
    @POST
    @Path("draft")
    @jakarta.ws.rs.Consumes(MediaType.APPLICATION_JSON)
    public Response draft(VatPreviewResource.Draft draft, @QueryParam("poll") boolean poll,
                          @QueryParam("refresh") boolean refresh) {
        if (draft == null || draft.company() != null && draft.company().length() > 110
                || draft.countryCode() == null || !draft.countryCode().matches("[A-Za-z]{2}")
                || draft.vatNumber() != null && draft.vatNumber().length() > 32) throw new jakarta.ws.rs.BadRequestException();
        CompanyInput input = CompanyInput.create(draft.company(), draft.countryCode(), draft.vatNumber(), null, false);
        if (input.vat().countryMismatch() || !input.canSearchName() && !input.company().isBlank()
                || !input.canSearchName() && input.vat().problem() != null) return result(View.empty("SKIPPED"));
        return result(research.draft(input, poll, refresh));
    }

    /** Polling never starts a lookup. */
    @GET
    @Path("{kind}/{id}")
    public Response get(@PathParam("kind") Kind kind, @PathParam("id") long id) {
        return result(research.get(kind, id));
    }

    /** A completed report is reused until staff explicitly request an update. */
    @POST
    @Path("{kind}/{id}")
    public Response open(@PathParam("kind") Kind kind, @PathParam("id") long id,
                         @QueryParam("refresh") @DefaultValue("false") boolean refresh) {
        return result(research.start(kind, id, refresh));
    }

    @GET
    @Path("{kind}/{id}/previous")
    public Response previous(@PathParam("kind") Kind kind, @PathParam("id") long id) {
        if (kind != Kind.CUSTOMER) throw new jakarta.ws.rs.NotFoundException();
        return result(research.previous(id));
    }

    private static Response result(Object view) {
        return Response.ok(view).header("Cache-Control", "private, no-store").build();
    }
}
