package be.enrosed.contact;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import static be.enrosed.contact.BusinessContactDtos.Contact;
import static be.enrosed.contact.BusinessContactDtos.ContactInput;

/**
 * The ERP's contacts for staff (the page Contacten, and the mail app's "Nieuw contact"): the accountant, a carrier,
 * a bank. The website's contact form is ContactInquiryResource.
 */
@Path("/api/contacts")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class BusinessContactResource {
    private final BusinessContactService contacts;

    public BusinessContactResource(BusinessContactService contacts) {
        this.contacts = contacts;
    }

    @GET
    public Response list(@QueryParam("q") String q) {
        return Response.ok(contacts.list(q)).header("Cache-Control", "no-store").build();
    }

    @GET
    @Path("/{id}")
    public Response get(@PathParam("id") long id) {
        return Response.ok(contacts.get(id)).header("Cache-Control", "no-store").build();
    }

    @POST
    public Response create(ContactInput input) {
        return Response.status(Response.Status.CREATED).entity(contacts.create(input)).build();
    }

    @PUT
    @Path("/{id}")
    public Contact update(@PathParam("id") long id, ContactInput input) {
        return contacts.update(id, input);
    }

    @DELETE
    @Path("/{id}")
    public Response delete(@PathParam("id") long id) {
        contacts.delete(id);
        return Response.noContent().build();
    }
}
