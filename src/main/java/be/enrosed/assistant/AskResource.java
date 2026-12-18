package be.enrosed.assistant;

import be.enrosed.inbox.AskTools;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import java.util.List;

/**
 * "Vraag Enrosed" for staff (apps round 2026-12-18): one question in Dutch, answered over the ERP and the mail with
 * sources the apps open. Reads only; nothing is sent, booked or linked. Refusals carry the usual JSON body {status,
 * message, timestamp} with one Dutch sentence: 400 for a question over 400 characters or more than one page, 404 for a
 * page that does not exist or a mail this person may not see, 409 when it is off or gave no usable answer, 429 above
 * the caps or when Claude is too busy.
 */
@Path("/api/assistant")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class AskResource {

    public record Status(boolean available) {}

    /** The page the question is asked from: at most one id, or none. */
    public record About(Long customerId, Long supplierId, Long salesOrderId, Long purchaseOrderId, Long mailId) {}

    /** question: at most 400 characters; about may be null. */
    public record AskRequest(String question, About about) {}

    /**
     * answer: Dutch, at most 900 characters; points at most 5; sources at most 6, each a record a tool returned;
     * figures: true when the figures page (Vraag het je cijfers) answers this better; followUps at most 3.
     */
    public record Answer(String answer, List<String> points, List<AskTools.Source> sources, boolean figures, List<String> followUps) {}

    @Inject AskService assistant;

    @GET
    @Path("/status")
    public Status status() {
        return assistant.status();
    }

    @POST
    @Path("/ask")
    @Consumes(MediaType.APPLICATION_JSON)
    public Answer ask(AskRequest request) {
        return assistant.ask(request);
    }
}
