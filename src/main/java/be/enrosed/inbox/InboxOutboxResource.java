package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Round 9 (package be-send; be-contract.md 4.2, 4.3, 4.8): sending with a hold. POST /outbox stores a mail and answers
 * at once; the server sends it when its hold is over, whether or not the client is still there, and until then
 * /outbox/{id}/cancel takes it back. The old synchronous POST /chat/messages stays as it is beside it.
 */
@Path("/api/inbox")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class InboxOutboxResource {
    private static final long MAX_UPLOAD_BYTES = 25L * 1024 * 1024;

    private final InboxOutbox outbox;
    private final ObjectMapper json;

    public InboxOutboxResource(InboxOutbox outbox, ObjectMapper json) {
        this.outbox = outbox;
        this.json = json;
    }

    /** payload: the JSON OutboxInput (a text field, as for /chat/messages); files: zero or more, 25 MB in all. */
    @POST
    @Path("/outbox")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public OutboxDtos.OutboxAnswer send(@RestForm("payload") String payload, @RestForm("files") List<FileUpload> files)
            throws IOException {
        return outbox.accept(InboxResource.parse(json, payload, OutboxDtos.OutboxInput.class), uploads(files));
    }

    /** The open items of the mailboxes the caller sees (mine=true: only the caller's), or the caller's item of a clientId. */
    @GET
    @Path("/outbox")
    public Response list(@QueryParam("mine") Boolean mine, @QueryParam("clientId") String clientId) {
        return InboxResource.noStore(outbox.list(mine != null && mine, clientId));
    }

    @GET
    @Path("/outbox/{id}")
    public Response status(@PathParam("id") long id) {
        return InboxResource.noStore(outbox.status(id));
    }

    @POST
    @Path("/outbox/{id}/cancel")
    @Consumes(MediaType.WILDCARD)
    public OutboxDtos.OutboxItem cancel(@PathParam("id") long id) {
        return outbox.cancel(id);
    }

    @POST
    @Path("/outbox/{id}/retry")
    @Consumes(MediaType.WILDCARD)
    public OutboxDtos.OutboxItem retry(@PathParam("id") long id) {
        return outbox.retry(id);
    }

    @DELETE
    @Path("/outbox/{id}")
    @Consumes(MediaType.WILDCARD)
    public OutboxDtos.OutboxItem dismiss(@PathParam("id") long id) {
        return outbox.dismiss(id);
    }

    @GET
    @Path("/mails/{id}/reply-defaults")
    public Response replyDefaults(@PathParam("id") long id) {
        return InboxResource.noStore(outbox.replyDefaults(id));
    }

    /** The files of the multipart mail, 25 MB in all (FILES_TOO_LARGE before anything is stored). */
    private static List<InboxDtos.Upload> uploads(List<FileUpload> files) throws IOException {
        List<InboxDtos.Upload> uploads = new ArrayList<>();
        if (files == null) return uploads;
        long total = 0;
        for (FileUpload file : files) {
            if (file == null || file.uploadedFile() == null) continue;
            total += file.size();
            if (total > MAX_UPLOAD_BYTES) {
                throw InboxService.refused(InboxCodes.FILES_TOO_LARGE, "Bijlagen mogen samen hoogstens 25 MB zijn.");
            }
            uploads.add(new InboxDtos.Upload(file.fileName(), file.contentType(), Files.readAllBytes(file.uploadedFile())));
        }
        return uploads;
    }
}
