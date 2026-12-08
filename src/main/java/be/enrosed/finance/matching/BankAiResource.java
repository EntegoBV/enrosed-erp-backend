package be.enrosed.finance.matching;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Bank matching with Claude, for staff: what Claude answered per open bank transaction, a question for one
 * transaction, and "Niet juist". Nothing here links, books or pays: accepting a pick goes through the transaction's own
 * Koppelen, by a person's click. Refusals are the usual 409 {status, message, timestamp}; an unknown line is a 404.
 */
@Path("/api/bank-ai")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class BankAiResource {

    /**
     * A document the screen built for this line. `key` reads cost:, costpay:, sales:, salespay:, container:, purchase:
     * or odoo: and an id; `kind` is one of BankAiPrompt.KIND_WORDS; `amountEur` is compared on the server and never sent
     * on; `date` is YYYY-MM-DD or null; `earlier` (0..999) counts the earlier links of this counterparty to its party.
     */
    public record Candidate(String key, String kind, String title, String party, String number, BigDecimal amountEur,
                            String date, Integer earlier) {}

    /** One to twenty-five candidates, each key once. */
    public record AskRequest(List<Candidate> candidates) {}

    /**
     * What Claude answered for one line. `pickKey` is one of `candidateKeys` and set only when `outcome` is PICKED, as
     * are `confidence` (HIGH or MEDIUM) and `signal` (NAME, NUMBER, TEXT, HISTORY, or null when the model named none).
     */
    public record Answer(long lineId, List<String> candidateKeys, String pickKey, String confidence, String signal,
                         String outcome, boolean dismissed, Instant askedAt) {}

    /** `available` is false without a key or with the feature off; the answers are then empty. */
    public record Overview(boolean available, List<Answer> answers) {}

    @Inject BankAiMatchService matches;

    /** Read-only: every stored answer whose line still reads as it did when asked, "Niet juist" ones included. */
    @GET
    public Overview overview() {
        return matches.overview();
    }

    @POST
    @Path("/lines/{lineId}")
    public Answer ask(@PathParam("lineId") long lineId, AskRequest request) {
        return matches.ask(lineId, request);
    }

    /** "Niet juist": the pick stays hidden for good for this content of the line. Idempotent. */
    @POST
    @Path("/lines/{lineId}/dismiss")
    public Answer dismiss(@PathParam("lineId") long lineId) {
        return matches.dismiss(lineId);
    }
}
