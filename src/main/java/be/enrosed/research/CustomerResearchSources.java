package be.enrosed.research;

import be.enrosed.sales.adapter.out.persistence.SalesEntities;
import be.enrosed.sales.application.CustomerDeletionListener;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.audit.ActivityLogService;
import be.enrosed.shared.security.AdminIdentityProvider;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Staff-checked public references are independent of provider snapshots. A refresh never overwrites
 * them. Never fetch a submitted URL, send staff text to the model, or use these fields for autofill.
 */
@ApplicationScoped
@Path("/api/company-research/CUSTOMER/{customerId}/sources")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class CustomerResearchSources implements CustomerDeletionListener {
    private final EntityManager em;
    private final ObjectMapper json;
    private final ActivityLogService activity;

    public CustomerResearchSources(EntityManager em, ObjectMapper json, ActivityLogService activity) {
        this.em = em;
        this.json = json;
        this.activity = activity;
    }

    public record Input(String company, String number, String scope, String url, String activity, String classification,
                        LocalDate registered, String legalForm, String office, String note) {}
    public record Source(long id, Instant checkedAt, String scope, String source, String url, String activity,
                         String classification, LocalDate registered, String legalForm, String office, String note,
                         CompanyResearch.Suggestion officeProposal) {}

    @GET
    @Transactional
    public Response all(@PathParam("customerId") long id) {
        return result(rows(id, identity(customer(id, false))));
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Transactional
    public Response add(@PathParam("customerId") long id, Input input) {
        if (input == null || input.url() == null || input.scope() == null
                || !Set.of("NUMBER", "COMPANY", "WEBSITE", "SHOP", "SOCIAL").contains(input.scope())) {
            throw new BadRequestException();
        }
        var customer = customer(id, true);
        var basis = identity(customer);
        if (!basis.company().equals(input.company()) || !Objects.equals(basis.vat().number(), input.number())) {
            throw new BusinessRuleException("De klantgegevens zijn veranderd. Open de bedrijfscheck opnieuw.");
        }
        boolean holder = "NUMBER".equals(input.scope());
        if (holder && (basis.vat().problem() != null || basis.vat().countryMismatch())) {
            throw new BusinessRuleException("Controleer het btw-nummer en land eerst.");
        }
        if (input.registered() != null && (input.registered().isAfter(LocalDate.now()) || input.registered().getYear() < 1500))
            throw new BusinessRuleException("Controleer de datum van inschrijving.");
        String key = basis.customerKey(id);
        var sources = rows(id, basis);
        if (sources.size() >= 12) throw new BusinessRuleException("Er zijn al twaalf bronnen. Verwijder eerst een oude bron.");
        String url = input.url().strip();
        String host = publicHost(url);
        if (sources.stream().anyMatch(row -> row.url().equals(url))) throw new BusinessRuleException("Deze bron is al bewaard.");
        var row = new CustomerResearchSource();
        row.customerId = id;
        row.identityKey = key;
        row.checkedAt = Instant.now();
        var entry = new Source(0, row.checkedAt, input.scope(), host, url, field(input.activity(), 300),
                field(input.classification(), 64), input.registered(), field(input.legalForm(), 80),
                field(input.office(), 200), field(input.note(), 500), null);
        if ((holder || "COMPANY".equals(input.scope())) && entry.activity() == null && entry.note() == null
                && entry.classification() == null && entry.registered() == null && entry.office() == null && entry.legalForm() == null)
            throw new BusinessRuleException("Vul bij de bron minstens één bedrijfsgegeven in.");
        try { row.sourceData = json.writeValueAsString(entry); }
        catch (JsonProcessingException impossible) { throw new IllegalStateException(impossible); }
        row.persistAndFlush();
        activity.record(ActivityLogService.ACTION_UPDATED, "CUSTOMER", Long.toString(id), customer.company,
                "Bron aan bedrijfscheck toegevoegd (" + host + ")");
        return result(rows(id, basis));
    }

    @DELETE
    @Path("{sourceId}")
    @Transactional
    public Response remove(@PathParam("customerId") long id, @PathParam("sourceId") long sourceId) {
        var customer = customer(id, true);
        var basis = identity(customer);
        String key = basis.customerKey(id);
        long removed = CustomerResearchSource.delete("id = ?1 and customerId = ?2 and identityKey = ?3", sourceId, id, key);
        if (removed != 1) throw new NotFoundException();
        activity.record(ActivityLogService.ACTION_UPDATED, "CUSTOMER", Long.toString(id), customer.company,
                "Aanvullende bron uit de bedrijfscheck verwijderd");
        return result(rows(id, basis));
    }

    @Override public void beforeDelete(long customerId) {
        CustomerResearchSource.delete("customerId", customerId);
    }

    private static CompanyInput identity(SalesEntities.CustomerEntity customer) {
        return CompanyInput.create(customer.company, customer.countryCode, customer.vatNumber, customer.contact, false);
    }

    private SalesEntities.CustomerEntity customer(long id, boolean lock) {
        var customer = em.find(SalesEntities.CustomerEntity.class, id, lock ? LockModeType.PESSIMISTIC_WRITE : LockModeType.NONE);
        if (customer == null) throw new NotFoundException();
        return customer;
    }

    private static String publicHost(String url) {
        try {
            var uri = URI.create(url);
            String host = uri.getHost();
            if (url.length() <= 600 && "https".equals(uri.getScheme()) && host != null && uri.getPort() < 0
                    && uri.getRawUserInfo() == null && uri.getRawFragment() == null && uri.getRawQuery() == null
                    && host.matches("(?i)[a-z0-9][a-z0-9.-]*\\.[a-z]{2,24}")
                    && !host.matches("(?i).*\\.(localhost|local|internal|test|invalid|lan|home|arpa)")
                    && !url.matches("(?i).*(?:/login|/activate|/account/|/password|/token|/reset|eci1_|ecs1_|%0[ad]).*"))
                return host.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "");
        } catch (IllegalArgumentException ignored) { /* Refuse malformed references. */ }
        throw new BusinessRuleException("Gebruik een publieke https-link zonder inloggegevens of zoekparameters.");
    }

    private static String field(String raw, int limit) {
        if (raw == null || raw.isBlank()) return null;
        String value = raw.strip().replaceAll("\\s+", " ");
        if (value.length() > limit || value.matches("(?isu).*(?:@|https?:|www\\.|eci1_|ecs1_|[<>\\p{Cf}\\p{Cc}]).*"))
            throw new BusinessRuleException("Gebruik alleen korte, openbare bedrijfsgegevens zonder links of contactgegevens.");
        return value;
    }

    /** Only split an explicitly reviewed VAT office. Never infer a name, country or VAT from a directory. */
    private static CompanyResearch.Suggestion address(CompanyInput basis, Source record, Instant date) {
        if (!"NUMBER".equals(record.scope()) || record.office() == null || basis.vat().problem() != null
                || basis.vat().countryMismatch() || basis.country().isEmpty()) return null;
        Address office = Address.parse(basis.country(), record.office(), null);
        return office == null ? null : new CompanyResearch.Suggestion(null, null, basis.country(),
                office.street(), office.postalCode(), office.city(), record.source(), record.url(), date, false, null);
    }

    private List<Source> rows(long id, CompanyInput basis) {
        String key = basis.customerKey(id);
        return CustomerResearchSource.<CustomerResearchSource>find(
                "customerId = ?1 and identityKey = ?2 order by id desc", id, key).page(0, 12).list().stream().map(row -> {
            try {
                Source data = json.readValue(row.sourceData, Source.class);
                return new Source(row.id, row.checkedAt, data.scope(), data.source(), data.url(), data.activity(),
                        data.classification(), data.registered(), data.legalForm(), data.office(), data.note(), address(basis, data, row.checkedAt));
            } catch (JsonProcessingException invalid) { throw new IllegalStateException(invalid); }
        }).toList();
    }

    private static Response result(List<Source> sources) {
        return Response.ok(sources).header("Cache-Control", "private, no-store").build();
    }
}
