package be.enrosed.shared.http;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.ext.Provider;

/** Keep private responses out of shared caches. Preserve explicit image and ETag policies. */
@Provider
public class PrivateResponseHeaders implements ContainerResponseFilter {
    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        var headers = response.getHeaders();
        headers.putSingle("X-Content-Type-Options", "nosniff");
        String path = request.getUriInfo().getPath();
        if (!path.startsWith("/")) path = "/" + path;
        if (path.startsWith("/api/auth/") || path.startsWith("/api/portal/")) {
            headers.putSingle(HttpHeaders.CACHE_CONTROL, "private, no-store");
        } else if (request.getHeaderString(HttpHeaders.AUTHORIZATION) != null
                && response.getHeaderString(HttpHeaders.CACHE_CONTROL) == null) {
            headers.putSingle(HttpHeaders.CACHE_CONTROL, "private, no-store");
        }
    }
}
