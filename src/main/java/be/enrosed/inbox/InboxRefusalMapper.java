package be.enrosed.inbox;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Round 9 (be-build.md 4.1 B5): answers an InboxRefusal as {status, code, message, timestamp, ...extra}
 * (be-contract.md 9). JAX-RS picks the mapper whose type is nearest to the exception's class, so this one, not the
 * shared BusinessRuleMapper, answers every InboxRefusal; the shared mapper stays as it is.
 */
@Provider
public class InboxRefusalMapper implements ExceptionMapper<InboxRefusal> {
    @Override
    public Response toResponse(InboxRefusal refusal) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", refusal.status());
        body.put("code", refusal.code());
        body.put("message", refusal.getMessage());
        body.put("timestamp", Instant.now().toString());
        refusal.extra().forEach(body::putIfAbsent);
        return Response.status(refusal.status()).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build();
    }
}
