package be.enrosed.shared.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.Provider;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Hash ETag on the big ERP lists (BESLUITEN-ERP.md, 2026-12-15). The answer is serialised here once, with the
 * application's own ObjectMapper; its SHA-256 (first 32 hex) is the weak ETag, and the same bytes go out as the
 * body, so the tag always describes exactly what was sent. A matching If-None-Match gets 304 without a body. The
 * query parameters change the body, so a hash of the body is always right. Money data never lands on the
 * browser's disk: Cache-Control private, no-store; the web keeps the body itself, in memory.
 */
@Provider
@ListETag
public class ListETagFilter implements ContainerResponseFilter {
    private final ObjectMapper json;

    public ListETagFilter(ObjectMapper json) { this.json = json; }

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) throws IOException {
        if (!"GET".equals(request.getMethod()) || response.getStatus() != 200 || !response.hasEntity()) return;
        Object entity = response.getEntity();
        byte[] body = entity instanceof byte[] bytes ? bytes : json.writeValueAsBytes(entity);
        String etag = "W/\"" + sha256(body).substring(0, 32) + "\"";
        response.getHeaders().putSingle("ETag", etag);
        response.getHeaders().putSingle("Cache-Control", "private, no-store");
        if (EntityTags.matches(request.getHeaderString("If-None-Match"), etag)) {
            response.setStatus(304);
            response.setEntity(null);
            return;
        }
        /* The same header the JSON writer sends: Jackson writes UTF-8. */
        response.setEntity(body, response.getEntityAnnotations(), MediaType.APPLICATION_JSON_TYPE.withCharset("UTF-8"));
    }

    private static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
