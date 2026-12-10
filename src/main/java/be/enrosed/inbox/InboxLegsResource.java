package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * Round 9, legs (be-contract.md 7): "Toon hele gesprek". A resource class of its own beside the other four of
 * /api/inbox; its one path is new (no other class has /threads/{id}/whole).
 */
@Path("/api/inbox")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class InboxLegsResource {
    private final InboxChats chats;

    public InboxLegsResource(InboxChats chats) {
        this.chats = chats;
    }

    /** Every mail of the Gmail conversation conversation id belongs to, across its chats, oldest first, as shells. */
    @GET
    @Path("/threads/{id}/whole")
    public Response whole(@PathParam("id") long id) {
        return Response.ok(chats.whole(id)).header("Cache-Control", "no-store").build();
    }
}
