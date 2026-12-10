package be.enrosed.finance.assist;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import java.math.BigDecimal;
import java.util.List;

/**
 * Extra AI on Bank and Transacties, for staff (2026-12-10). Proposals: Claude reads the bank text of up to 25 lines
 * and proposes Aan wie, category, description, country, VAT regime and deductibility kind, plus one Dutch line on what
 * each transaction is. Question: Claude turns a question in Dutch into a filter; the screen computes the answer from
 * its own data. Nothing is stored, linked or booked here. Refusals carry the usual JSON body {status, message,
 * timestamp}: 400 for a request outside the limits, 409 when the AI is off or gave no usable answer, 429 above the
 * hour or day cap.
 */
@Path("/api/bank-assist")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class BankAssistResource {

    /** `available` is false without the key or with the feature off. */
    public record Status(boolean available) {}

    /** One Aan wie name; category and vatRegime may be null. */
    public record Party(String name, String category, String vatRegime) {}

    /** 1 to 25 bank line ids (unknown ones are skipped) and at most 400 parties. */
    public record ProposalsRequest(List<Long> lineIds, List<Party> parties) {}

    /**
     * One proposal, checked: `lineId` is one asked for, at most once; `merchant`, `description` and `explanation` are
     * strings (possibly empty); `confidence` is always HIGH, MEDIUM or LOW; `party`, `category`, `country`, `vatRegime`
     * and `expenseType` may be null.
     */
    public record Proposal(long lineId, String merchant, String party, String category, String description,
                           String explanation, String country, String vatRegime, String expenseType, boolean bankFee,
                           boolean personal, String confidence) {}

    /** `proposals` in the order of the lines asked; a line Claude skipped has none. */
    public record Proposals(String model, List<Proposal> proposals) {}

    /** A question of at most 300 characters, today as yyyy-MM-dd (the server's day when empty), at most 400 names. */
    public record QuestionRequest(String question, String today, List<String> parties) {}

    /**
     * The filter, checked. Always: `model`, `understood`, `title` and the three lists (possibly empty). With
     * `understood` true, `direction`, `status`, `show` and `limit` are set and `from`, `to`, `minAmount`, `maxAmount`
     * may be null; with `understood` false every field but `title` is null or empty.
     */
    public record Answer(String model, boolean understood, String title, String direction, String from, String to,
                         List<String> words, List<String> parties, List<String> categories, BigDecimal minAmount,
                         BigDecimal maxAmount, String status, String show, Integer limit) {}

    @Inject BankAssistService assist;

    @GET
    @Path("/status")
    public Status status() {
        return assist.status();
    }

    @POST
    @Path("/proposals")
    @Consumes(MediaType.APPLICATION_JSON)
    public Proposals proposals(ProposalsRequest request) {
        return assist.proposals(request);
    }

    @POST
    @Path("/question")
    @Consumes(MediaType.APPLICATION_JSON)
    public Answer question(QuestionRequest request) {
        return assist.question(request);
    }
}
