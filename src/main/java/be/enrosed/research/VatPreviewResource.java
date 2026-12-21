package be.enrosed.research;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;

import static be.enrosed.research.CompanyResearch.*;

/**
 * On explicit action in a new or edited customer form only. The draft is never stored, searched on the web,
 * or used as a dossier. Only a well-formed number goes to VIES or a register. The name comparison stays local.
 */
@ApplicationScoped
@Path("/api/company-research/vat-preview")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class VatPreviewResource {
    public record Draft(String company, String countryCode, String vatNumber) {}
    private final CompanyRegisters registers;
    private final ArrayDeque<Instant> attempts = new ArrayDeque<>();
    @ConfigProperty(name = "enrosed.research.enabled", defaultValue = "true") boolean enabled;
    @ConfigProperty(name = "enrosed.research.per-hour", defaultValue = "15") int perHour;

    public VatPreviewResource(CompanyRegisters registers) { this.registers = registers; }

    @POST
    public Response check(Draft draft) {
        if (draft == null || tooLong(draft.company(), 220) || tooLong(draft.countryCode(), 2)
                || tooLong(draft.vatNumber(), 64)) throw new BadRequestException();
        CompanyInput input = CompanyInput.create(draft.company(), draft.countryCode(), draft.vatNumber(), null, false);
        if (!enabled) return Response.status(503).build();
        if (input.vat().problem() == null && !permit()) return Response.status(429).build();
        Vat vat = registers.check(input);
        Suggestion suggestion = Address.suggest(input, vat, null, null, null);
        // A Belgian CBE record may supply an address during a VIES outage. It cannot certify VAT validity.
        if (!input.vat().countryMismatch() && input.vat().problem() == null
                && ("BE".equals(input.vat().prefix()) || "FR".equals(input.vat().prefix()))
                && ("UNAVAILABLE".equals(vat.status()) || "VALID".equals(vat.status())
                && !"DIFFERENT".equals(vat.nameMatch()) && (suggestion == null || suggestion.address() == null))) {
            Registry registry = registers.filing(input, vat).registry();
            if (registry != null && "FOUND".equals(registry.state())) {
                suggestion = Address.suggest(input, vat, registry, null, null);
            }
        }
        return Response.ok(new Preview(vat, suggestion, Address.review(vat))).header("Cache-Control", "private, no-store").build();
    }

    private boolean tooLong(String value, int max) {
        return value != null && value.length() > max;
    }

    /** Separate from the research budget. A burst of draft previews must not starve automatic intake. */
    private synchronized boolean permit() {
        Instant now = Instant.now();
        while (!attempts.isEmpty() && attempts.peek().isBefore(now.minus(Duration.ofHours(1)))) attempts.remove();
        if (attempts.size() >= perHour) return false;
        attempts.add(now);
        return true;
    }
}
