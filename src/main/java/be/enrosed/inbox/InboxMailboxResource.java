package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import static be.enrosed.inbox.InboxDtos.*;

/**
 * Instellingen › Mailboxen: connect Gmail, the example mailbox, visibility, signature, sync and removal; and the
 * addresses the caller can send from (/senders), with their own choice among them.
 */
@Path("/api/inbox")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class InboxMailboxResource {
    private final InboxMailboxService mailboxes;
    private final InboxSendAs sendAs;

    public InboxMailboxResource(InboxMailboxService mailboxes, InboxSendAs sendAs) {
        this.mailboxes = mailboxes;
        this.sendAs = sendAs;
    }

    @GET
    @Path("/mailboxes")
    public Response list() {
        return InboxResource.noStore(mailboxes.list());
    }

    @POST
    @Path("/mailboxes/google/start")
    @io.quarkus.vertx.http.Uncompressed // carries a token or session: never compressed (BREACH)
    public StartAnswer startGoogle() {
        return mailboxes.startGoogle();
    }

    @PATCH
    @Path("/mailboxes/{id}")
    public Mailbox update(@PathParam("id") long id, JsonNode change) {
        return mailboxes.update(id, change);
    }

    @POST
    @Path("/mailboxes/{id}/sync")
    public Mailbox sync(@PathParam("id") long id) {
        return mailboxes.syncNow(id);
    }

    @DELETE
    @Path("/mailboxes/{id}")
    public Response remove(@PathParam("id") long id) {
        mailboxes.remove(id);
        return Response.noContent().build();
    }

    @POST
    @Path("/mailboxes/demo")
    public Mailbox demo() {
        return mailboxes.createDemo();
    }

    @POST
    @Path("/mailboxes/{id}/demo-mail")
    public Response demoMail(@PathParam("id") long id) {
        mailboxes.demoMail(id);
        return Response.noContent().build();
    }

    /** Every address the caller can send from (chat-api.ts, ChatSenders), with their own choice, "Mijn afzender". */
    @GET
    @Path("/senders")
    public Response senders() {
        return InboxResource.noStore(sendAs.senders());
    }

    /** {email}: the caller's own sender from now on; null clears it. Answers the list as it then is. */
    @PUT
    @Path("/senders/preferred")
    public InboxSendAs.Senders preferredSender(InboxSendAs.PreferredInput input) {
        return sendAs.setPreferred(input);
    }
}
