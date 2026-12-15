package be.enrosed.inventory.adapter.in.rest;

import be.enrosed.inventory.application.SalesStockGuide;
import be.enrosed.inventory.application.SalesStockGuide.Snapshot;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.security.AdminIdentityProvider;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.jboss.resteasy.reactive.NoCache;

import java.util.HashMap;

@Path("/api/sales-stock-guide")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class SalesStockGuideResource {
    private final SalesStockGuide guide;

    public SalesStockGuideResource(SalesStockGuide guide) {
        this.guide = guide;
    }

    @GET
    @NoCache
    public Snapshot read() {
        return guide.read();
    }

    @PUT
    public Snapshot replace(JsonNode body) {
        if (body == null || !body.path("revision").isIntegralNumber() || !body.path("revision").canConvertToLong()
                || !body.path("enabled").isBoolean() || !body.path("quantities").isObject()) {
            throw new BusinessRuleException("Controleer de tijdelijke verkoopvoorraad.");
        }
        // Never coerce a blank, fraction or null to a valid zero.
        var values = new HashMap<Long, Integer>();
        for (var entry : body.path("quantities").properties()) {
            long id;
            try {
                id = Long.parseLong(entry.getKey());
            } catch (NumberFormatException e) {
                throw new BusinessRuleException("Ongeldig artikelnummer.");
            }
            var value = entry.getValue();
            if (id <= 0 || !Long.toString(id).equals(entry.getKey()) || !value.isIntegralNumber()
                    || !value.canConvertToInt() || value.intValue() < 0) {
                throw new BusinessRuleException("Gebruik per artikel een geheel aantal vanaf nul.");
            }
            values.put(id, value.intValue());
        }
        return guide.replace(new Snapshot(body.get("revision").longValue(), body.get("enabled").booleanValue(), values));
    }
}
