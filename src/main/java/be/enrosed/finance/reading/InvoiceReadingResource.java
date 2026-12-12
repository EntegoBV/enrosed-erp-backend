package be.enrosed.finance.reading;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.math.BigDecimal;
import java.util.List;

/**
 * Factuur lezen, for staff: Claude reads one dropped invoice and the printed fields come back for a popup to prefill.
 * Nothing is stored, linked or booked; the person checks and presses the popup's own save. Refusals carry the usual
 * JSON body {status, message, timestamp}: 400 for a file that cannot be read (type sniffed from the bytes, at most
 * 20 MB), 409 when the reading failed or the feature is off, 429 above the hour or day cap.
 */
@Path("/api/invoice-reading")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class InvoiceReadingResource {

    /** `available` is false without the key or with the feature off. */
    public record Status(boolean available) {}

    /** The issuer as printed; each field null when not printed or not readable. */
    public record Supplier(String name, String vatNumber, String iban, String country, String email) {}

    /**
     * The reading, checked: `kind` and `confidence` are always one of their values, `description` is a string and
     * `references` a list (both possibly empty); every other field may be null. Amounts have two decimals, `vatPct` at
     * most two, dates are yyyy-MM-dd.
     */
    public record Result(String model, String kind, Supplier supplier, String invoiceNumber, String invoiceDate,
                         String dueDate, String currency, BigDecimal totalIncl, BigDecimal totalExcl, BigDecimal vatAmount,
                         BigDecimal vatPct, String vatRegime, String vatRegimeReason, String paymentReference,
                         List<String> references, String description, String category, boolean paid, String confidence,
                         String notes) {}

    @Inject InvoiceReadingService reading;

    @GET
    @Path("/status")
    public Status status() {
        return reading.status();
    }

    @POST
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public Result read(@RestForm("file") FileUpload upload) {
        return reading.read(upload == null ? null : upload.uploadedFile(),
                upload == null ? null : upload.fileName(),
                upload == null ? null : upload.contentType());
    }
}
