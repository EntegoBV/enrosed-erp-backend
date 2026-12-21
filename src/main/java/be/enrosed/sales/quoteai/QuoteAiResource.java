package be.enrosed.sales.quoteai;

import be.enrosed.sales.application.QuoteService;
import be.enrosed.sales.application.port.out.QuoteMailer;
import be.enrosed.shared.Language;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * "Versturen met AI" on a quote's send sheet, for staff (2026-12-11). Facts: what a customer may want to hear with this
 * quote (stock per line with what is on its way, how full the last carrier is and what would fill it, prices seen
 * before, the website login, the request, a new version, validity, delivery), read-only, only this quote's customer.
 * Message: Claude writes the extra words from the ticked facts in the chosen language, with the staff wish; only on this
 * click. Preview: the customer mail as the send would build it, with the extra words, without sending. The send itself
 * stays {@code POST /api/sales-orders/{id}/send}, which takes the edited words as {@code extraMessage}. Refusals carry
 * {status, message, timestamp}: 400 outside the limits, 409 when the AI is off, the quote cannot leave or the answer is
 * unusable, 429 above the hour or day cap.
 */
@Path("/api/quote-send-ai")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class QuoteAiResource {

    /** `available` is false without the key or with the feature off. */
    public record Status(boolean available) {}

    /** The extra words and optional language of the mail, as on the final send. */
    public record PreviewRequest(String extraMessage, String mailLanguage) {
        public PreviewRequest(String extraMessage) {
            this(extraMessage, null);
        }
    }

    /** Preview and send accept the same languages as the writer. Older clients omit the override. */
    public static Language mailLanguage(String code) {
        try {
            return Language.requireSupported(code, null);
        } catch (IllegalArgumentException unknown) {
            throw QuoteAiService.refusal(400, QuoteAiService.BAD_LANGUAGE);
        }
    }

    @Inject QuoteAiService service;
    @Inject QuoteService quotes;
    @Inject QuoteAiContext context;

    @GET
    @Path("/status")
    public Status status() {
        return service.status();
    }

    @GET
    @Path("/{id}/facts")
    public QuoteAiFacts.View facts(@PathParam("id") long id) {
        return service.facts(id);
    }

    /** History is user-specific, never cache it across staff accounts or send it to AI on open. */
    @GET
    @Path("/{id}/context")
    public jakarta.ws.rs.core.Response context(@PathParam("id") long id) {
        return jakarta.ws.rs.core.Response.ok(context.read(id)).header("Cache-Control", "private, no-store").build();
    }

    @POST
    @Path("/{id}/advice")
    @Consumes(MediaType.APPLICATION_JSON)
    public QuoteAiService.Plan advice(@PathParam("id") long id, QuoteAiContext.Options options) {
        return service.advice(id, options);
    }

    @POST
    @Path("/{id}/message")
    @Consumes(MediaType.APPLICATION_JSON)
    public QuoteAiService.Written message(@PathParam("id") long id, QuoteAiService.WriteRequest request) {
        return service.write(id, request);
    }

    @POST
    @Path("/{id}/preview")
    @Consumes(MediaType.APPLICATION_JSON)
    public QuoteMailer.Preview preview(@PathParam("id") long id, PreviewRequest request) {
        String extra = request == null ? null : request.extraMessage();
        if (extra != null && extra.length() > QuoteAiService.MAX_TEXT) throw new BadRequestException("Het extra bericht is te lang (maximaal 4000 tekens)");
        return quotes.previewQuoteMail(id, extra, request == null ? null : mailLanguage(request.mailLanguage()));
    }
}
