package be.enrosed.shared.adapter.in.rest;

import be.enrosed.catalog.application.CatalogPriceIssuesException;
import be.enrosed.sales.application.CustomerPriceBasisChangedException;
import be.enrosed.sales.application.MinimumOrderNotMetException;
import be.enrosed.sales.application.PortalRefusal;
import be.enrosed.sales.application.ShipmentCorrectionRequired;
import be.enrosed.sales.application.WebOrderChangedException;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.LocalizationIncompleteException;
import be.enrosed.shared.UnprocessableBusinessRuleException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Provider
public class BusinessRuleMapper implements ExceptionMapper<BusinessRuleException> {
    @Override
    public Response toResponse(BusinessRuleException exception) {
        if (exception instanceof LocalizationIncompleteException localized) {
            return Response.status(409)
                    .type(MediaType.APPLICATION_JSON_TYPE)
                    .entity(Map.of("status", 409,
                            "code", "LOCALIZATION_INCOMPLETE",
                            "message", localized.getMessage(),
                            "missingPaths", localized.missingPaths()))
                    .build();
        }
        /* Prices asked for a catalogue PDF that cannot be printed: the studio lists them per product. */
        if (exception instanceof CatalogPriceIssuesException prices) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", 409);
            body.put("code", "CATALOG_PRICES_INVALID");
            body.put("message", prices.getMessage());
            body.put("priceIssues", prices.issues());
            body.put("timestamp", Instant.now().toString());
            return Response.status(409).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build();
        }
        /* Klantprijzen typed on a sales unit the product has since left: the screen reloads these products. */
        if (exception instanceof CustomerPriceBasisChangedException basis) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", 409);
            body.put("code", CustomerPriceBasisChangedException.CODE);
            body.put("message", basis.getMessage());
            body.put("productIds", basis.productIds());
            body.put("timestamp", Instant.now().toString());
            return Response.status(409).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build();
        }
        if (exception instanceof ShipmentCorrectionRequired correction) {
            return Response.status(409).type(MediaType.APPLICATION_JSON_TYPE)
                    .entity(Map.of("status", 409, "code", "SHIPMENT_CORRECTION_REQUIRED",
                            "message", correction.getMessage(), "confirmation", correction.confirmation(),
                            "changes", correction.changes()))
                    .build();
        }
        /* A quote or invoice under the minimum order: the screen asks "Toch versturen?" with these figures and sends again. */
        if (exception instanceof MinimumOrderNotMetException minimum) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", 409);
            body.put("code", MinimumOrderNotMetException.CODE);
            body.put("message", minimum.getMessage());
            body.put("minimumEur", minimum.minimumEur());
            body.put("shortfallEur", minimum.shortfallEur());
            body.put("timestamp", Instant.now().toString());
            return Response.status(409).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build();
        }
        /* The staff screen worked from a version of a website order the customer has since changed. */
        if (exception instanceof WebOrderChangedException changed) {
            return Response.status(409)
                    .type(MediaType.APPLICATION_JSON_TYPE)
                    .entity(Map.of("status", 409,
                            "code", "WEB_ORDER_CHANGED",
                            "message", changed.getMessage(),
                            "webOrderRevision", changed.currentRevision(),
                            "timestamp", Instant.now().toString()))
                    .build();
        }
        /* The customer's quotation link: the page words these two in the customer's language by their code. */
        if (exception instanceof PortalRefusal portal) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", 409);
            body.put("code", portal.code());
            body.put("message", portal.getMessage());
            /* Only when staff wrote one: the sentence as typed, apart from the notice in the message. */
            if (portal.cancellationMessage() != null) body.put("cancellationMessage", portal.cancellationMessage());
            /* The page shows nothing of the quotation: the language of the customer's file is all it can go by. */
            if (portal.language() != null) body.put("language", portal.language());
            body.put("timestamp", Instant.now().toString());
            return Response.status(409).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build();
        }
        if (exception instanceof UnprocessableBusinessRuleException) {
            return Response.status(422)
                    .entity(Map.of("status", 422,
                                   "message", exception.getMessage(),
                                   "timestamp", Instant.now().toString()))
                    .build();
        }
        /* JSON by name: a refused PDF would otherwise print this map as text. */
        return Response.status(409)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(Map.of("status", 409,
                               "message", exception.getMessage(),
                               "timestamp", Instant.now().toString()))
                .build();
    }
}
