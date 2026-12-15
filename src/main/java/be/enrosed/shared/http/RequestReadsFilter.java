package be.enrosed.shared.http;

import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.ext.Provider;

import java.util.List;

/** Turns {@link RequestReads} on for the staff reads of the ERP lists and sheets; they answer at once and write nothing of it. */
@Provider
public class RequestReadsFilter implements ContainerRequestFilter {
    private static final List<String> READS = List.of("/api/purchase-orders", "/api/purchase-payments", "/api/sales-orders",
            "/api/partner-financing", "/api/incoming-payments", "/api/notifications", "/api/products",
            "/api/product-families", "/api/stock/", "/api/stock-batches", "/api/suppliers", "/api/customers",
            "/api/partner-sales");

    @Inject RequestReads reads;

    @Override
    public void filter(ContainerRequestContext request) {
        if (!"GET".equals(request.getMethod())) return;
        String path = request.getUriInfo().getPath();
        String full = path.startsWith("/") ? path : "/" + path;
        if (READS.stream().anyMatch(full::startsWith)) reads.start();
    }
}
