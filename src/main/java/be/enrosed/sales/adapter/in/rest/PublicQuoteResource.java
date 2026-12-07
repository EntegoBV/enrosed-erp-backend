package be.enrosed.sales.adapter.in.rest;

import be.enrosed.publicform.ClientIdentityResolver;
import be.enrosed.publicform.PublicFormAction;
import be.enrosed.publicform.PublicFormIdempotencyService;
import be.enrosed.publicform.PublicFormBodyLimited;
import be.enrosed.publicform.PublicFormPurpose;
import be.enrosed.publicform.PublicFormRateLimiter;
import be.enrosed.publicform.PublicFormSecurityService;
import be.enrosed.publicform.PublicFormValidationException;
import be.enrosed.sales.application.PublicQuoteService;
import be.enrosed.sales.application.WebsiteQuoteSettingsService;
import be.enrosed.shared.BusinessRuleException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.vertx.core.http.HttpServerRequest;
import io.smallrye.common.annotation.Blocking;
import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Locale;
import java.util.UUID;

/** Anonymous website intake; it exposes no lookup route for submitted customer data. */
@Path("/api/v1/public/quotes")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@PermitAll
@Blocking
@PublicFormBodyLimited
public class PublicQuoteResource {
    private final PublicQuoteService quotes;
    private final PublicFormSecurityService security;
    private final PublicFormRateLimiter rateLimiter;
    private final PublicFormIdempotencyService idempotency;
    private final ClientIdentityResolver identities;
    private final ObjectMapper json;
    private final WebsiteQuoteSettingsService quoteSettings;

    @Context
    HttpServerRequest httpRequest;

    public PublicQuoteResource(PublicQuoteService quotes, PublicFormSecurityService security,
                               PublicFormRateLimiter rateLimiter,
                               PublicFormIdempotencyService idempotency,
                               ClientIdentityResolver identities, ObjectMapper json,
                               WebsiteQuoteSettingsService quoteSettings) {
        this.quotes = quotes;
        this.security = security;
        this.rateLimiter = rateLimiter;
        this.idempotency = idempotency;
        this.identities = identities;
        this.json = json;
        this.quoteSettings = quoteSettings;
    }

    @GET
    @Path("/configuration")
    public Response configuration(@QueryParam("language") @DefaultValue("EN") String language) {
        return Response.ok(PublicQuotePriceVisibility.apply(quotes.configuration(language), quoteSettings.pricesVisible()))
                .header("Cache-Control", "no-store")
                .build();
    }

    @POST
    @Path("/preview")
    public Response preview(PublicQuoteDtos.PreviewRequest request) {
        rateLimiter.checkIp(PublicFormAction.QUOTE_PREVIEW, identities.resolve(httpRequest));
        return Response.ok(PublicQuotePriceVisibility.apply(quotes.preview(request), quoteSettings.pricesVisible()))
                .header("Cache-Control", "no-store")
                .build();
    }

    /**
     * The load plan of a basket: the pallets or Deense karren it counts and the place of every outer
     * carton. It holds no price, so the price switch never touches it, and it creates nothing: no form
     * token, no challenge, no idempotency. Its rate budget is its own (QUOTE_LOAD): the quote page asks
     * on basket changes, and that must never eat the estimates' budget. The body annotation is the
     * method's own: the class-level one would pre-parse this body as a submission.
     */
    @POST
    @Path("/load")
    @PublicFormBodyLimited(maxBytes = 64 * 1024, body = PublicQuoteDtos.LoadRequest.class)
    public Response load(PublicQuoteDtos.LoadRequest request) {
        rateLimiter.checkIp(PublicFormAction.QUOTE_LOAD, identities.resolve(httpRequest));
        try {
            return Response.ok(quotes.load(request))
                    .header("Cache-Control", "no-store")
                    .build();
        } catch (BusinessRuleException exception) {
            /* A staff sentence about catalogue or order details does not belong in an anonymous response. */
            return Response.status(Response.Status.CONFLICT)
                    .entity(new PublicQuoteDtos.ErrorResponse(
                            "LOAD_UNAVAILABLE",
                            "The load plan is not available for this selection",
                            java.util.Map.of()))
                    .header("Cache-Control", "no-store")
                    .build();
        }
    }

    @POST
    @Path("/requests")
    public Response submit(PublicQuoteDtos.SubmitRequest request,
                           @HeaderParam("Idempotency-Key") String idempotencyKey) {
        String email = request == null || request.email() == null
                ? "" : request.email().trim().toLowerCase(Locale.ROOT);
        String fingerprint = fingerprint(request);
        PublicQuoteDtos.SubmissionResponse response;
        try {
            var replay = idempotency.replay(PublicFormPurpose.QUOTE, idempotencyKey,
                    fingerprint, PublicQuoteDtos.SubmissionResponse.class);
            if (replay.isPresent()) return created(replay.get());
            rateLimiter.checkIp(PublicFormAction.QUOTE_SUBMIT,
                    identities.resolve(httpRequest));
            if (request != null && request.website() != null && !request.website().isBlank()) {
                return created(new PublicQuoteDtos.SubmissionResponse(
                        "WEB-" + UUID.randomUUID().toString().replace("-", "")
                                .substring(0, 20).toUpperCase(Locale.ROOT),
                        "RECEIVED", "REQUEST_RECEIVED_NOT_BINDING",
                        "FINAL_QUOTE_FOLLOWS", null));
            }
            quotes.validateSubmission(request);
            security.verifySubmission(PublicFormPurpose.QUOTE,
                    request == null ? null : request.formToken(),
                    request == null ? null : request.challengeToken());
            response = idempotency.executeAccepted(PublicFormPurpose.QUOTE, idempotencyKey,
                    fingerprint, PublicFormAction.QUOTE_SUBMIT, email,
                    PublicQuoteDtos.SubmissionResponse.class,
                    () -> quotes.submit(request));
        } catch (BusinessRuleException exception) {
            /* Internal catalogue/order details do not belong in an anonymous response. */
            return Response.status(Response.Status.CONFLICT)
                    .entity(new PublicQuoteDtos.ErrorResponse(
                            "QUOTE_REVIEW_REQUIRED",
                            "The quote request could not be completed automatically",
                            java.util.Map.of()))
                    .header("Cache-Control", "no-store")
                    .build();
        }
        return created(response);
    }

    private Response created(PublicQuoteDtos.SubmissionResponse response) {
        return Response.status(Response.Status.CREATED)
                .entity(PublicQuotePriceVisibility.apply(response, quoteSettings.pricesVisible()))
                .header("Cache-Control", "no-store")
                .build();
    }

    private String fingerprint(PublicQuoteDtos.SubmitRequest request) {
        if (request == null) return "null";
        try {
            return json.writeValueAsString(new QuoteFingerprint(
                    request.language(), request.fulfillment(), request.vatNumber(),
                    request.destination(), request.items(), request.companyCountryCode(),
                    request.companyName(), request.contactName(), request.email(), request.phone(),
                    request.notes(), request.privacyAccepted(), request.website(),
                    request.pickupLocationId(), request.loginRequested()));
        } catch (Exception exception) {
            throw new IllegalStateException("Quote request could not be fingerprinted", exception);
        }
    }

    private record QuoteFingerprint(
            String language, String fulfillment, String vatNumber,
            PublicQuoteDtos.Destination destination,
            java.util.List<PublicQuoteDtos.ItemRequest> items,
            String companyCountryCode, String companyName, String contactName,
            String email, String phone, String notes, Boolean privacyAccepted,
            String website, Long pickupLocationId, Boolean loginRequested) {}
}
