package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import static be.enrosed.inbox.InboxDtos.*;

/** Instellingen › Mailboxen: connect Gmail, the example mailbox, visibility, signature, sync and removal. */
@Path("/api/inbox/mailboxes")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class InboxMailboxResource {
    private final InboxMailboxService mailboxes;

    public InboxMailboxResource(InboxMailboxService mailboxes) {
        this.mailboxes = mailboxes;
    }

    @GET
    public Response list() {
        return InboxResource.noStore(mailboxes.list());
    }

    @POST
    @Path("/google/start")
    public StartAnswer startGoogle() {
        return mailboxes.startGoogle();
    }

    @PATCH
    @Path("/{id}")
    public Mailbox update(@PathParam("id") long id, JsonNode change) {
        return mailboxes.update(id, change);
    }

    @POST
    @Path("/{id}/sync")
    public Mailbox sync(@PathParam("id") long id) {
        return mailboxes.syncNow(id);
    }

    @DELETE
    @Path("/{id}")
    public Response remove(@PathParam("id") long id) {
        mailboxes.remove(id);
        return Response.noContent().build();
    }

    @POST
    @Path("/demo")
    public Mailbox demo() {
        return mailboxes.createDemo();
    }

    @POST
    @Path("/{id}/demo-mail")
    public Response demoMail(@PathParam("id") long id) {
        mailboxes.demoMail(id);
        return Response.noContent().build();
    }
}
