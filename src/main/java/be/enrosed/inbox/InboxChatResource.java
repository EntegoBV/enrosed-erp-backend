package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.io.IOException;
import java.util.List;

import static be.enrosed.inbox.ChatDtos.*;

/**
 * The chats for staff (round 7): the list, one chat with its mails a page at a time, what a chat can do, sending from
 * a chat and the people a new chat can start with. The frontend contract is core/api/chat-api.ts. The conversation
 * endpoints of InboxResource stay beside it for the CRM screens and the ERP.
 */
@Path("/api/inbox")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class InboxChatResource {
    private final InboxChats chats;
    private final ObjectMapper json;

    public InboxChatResource(InboxChats chats, ObjectMapper json) {
        this.chats = chats;
        this.json = json;
    }

    /** withNotices=true (round 8): a people search's first page also answers the Meldingen chats it finds (notices). */
    @GET
    @Path("/chats")
    public Response list(@QueryParam("scope") String scope, @QueryParam("filter") String filter, @QueryParam("kind") String kind,
                         @QueryParam("mailboxId") Long mailboxId, @QueryParam("q") String q, @QueryParam("cursor") String cursor,
                         @QueryParam("limit") Integer limit, @QueryParam("withNotices") Boolean withNotices) {
        return InboxResource.noStore(chats.list(scope, filter, kind, mailboxId, q, cursor, limit, withNotices));
    }

    @GET
    @Path("/chat")
    public Response detail(@QueryParam("key") String key, @QueryParam("before") String before,
                           @QueryParam("through") Long through, @QueryParam("limit") Integer limit) {
        return InboxResource.noStore(chats.detail(key, before, through, limit));
    }

    @POST
    @Path("/chat/bodies")
    public ChatBodies bodies(ChatBodiesInput input) {
        return chats.bodies(input);
    }

    @POST
    @Path("/chat/read")
    public ChatRow read(ChatReadInput input) {
        return chats.setRead(input);
    }

    @POST
    @Path("/chat/archive")
    public ChatArchived archive(ChatArchiveInput input) {
        return chats.setArchived(input);
    }

    @POST
    @Path("/chat/star")
    public ChatRow star(ChatStarInput input) {
        return chats.setStarred(input);
    }

    @POST
    @Path("/chat/reminder")
    public ChatRow reminder(ChatReminderInput input) {
        return chats.setReminder(input);
    }

    @POST
    @Path("/chat/assignee")
    public ChatRow assignee(ChatAssigneeInput input) {
        return chats.assign(input);
    }

    @POST
    @Path("/chat/party")
    public ChatKeyAnswer link(ChatPartyInput input) {
        return chats.link(input);
    }

    @POST
    @Path("/chat/unlink")
    public ChatKeyAnswer unlink(ChatUnlinkInput input) {
        return chats.unlink(input);
    }

    @POST
    @Path("/chat/auto-translate")
    public ChatAutoTranslate autoTranslate(ChatTranslateInput input) {
        return chats.setAutoTranslate(input);
    }

    @POST
    @Path("/chat/messages")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public ChatSendResult send(@RestForm("payload") String payload, @RestForm("files") List<FileUpload> files)
            throws IOException {
        return chats.send(InboxResource.parse(json, payload, ChatSendInput.class), InboxResource.uploads(files));
    }

    @GET
    @Path("/recipients")
    public Response recipients(@QueryParam("q") String q) {
        return InboxResource.noStore(chats.recipients(q));
    }
}
