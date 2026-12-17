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

    /** The issuer as printed; each field null when not printed or not readable. The fields after `email` came 2026-12-17. */
    public record Supplier(String name, String vatNumber, String iban, String country, String email, String knownAs,
                           String companyNumber, String bic, String street, String postalCode, String city, String phone,
                           String website) {}

    /** One rate of the VAT summary; all three always set. */
    public record VatLine(BigDecimal rate, BigDecimal base, BigDecimal vat) {}

    /** One printed line; `description` always set, a figure that is not printed is null. */
    public record Line(String description, BigDecimal quantity, String unit, BigDecimal unitPrice, BigDecimal total,
                       BigDecimal vatRate) {}

    /**
     * The reading, checked: `kind` and `confidence` are always one of their values, `description` is a string,
     * `references`, `vatLines`, `lines`, `doubtful` and `checks` are lists (possibly empty), `dueDateComputed` a boolean;
     * every other field may be null. Amounts have two decimals, rates at most two, dates are yyyy-MM-dd. The fields
     * from `purpose` on came 2026-12-17 (the phone app reads the older ones: never rename or retype them).
     * `checks` holds short Dutch sentences for the server checks that still fail; `doubtful` the field names the
     * model was unsure of or a check disputes.
     */
    public record Result(String model, String kind, Supplier supplier, String invoiceNumber, String invoiceDate,
                         String dueDate, String currency, BigDecimal totalIncl, BigDecimal totalExcl, BigDecimal vatAmount,
                         BigDecimal vatPct, String vatRegime, String vatRegimeReason, String paymentReference,
                         List<String> references, String description, String category, boolean paid, String confidence,
                         String notes,
                         String purpose, String costKind, String expenseType, String paymentTerm, boolean dueDateComputed,
                         String deliveryDate, String periodFrom, String periodTo, String customerNumber, String orderNumber,
                         String creditedInvoice, List<VatLine> vatLines, List<Line> lines, BigDecimal prepaid,
                         BigDecimal amountDue, BigDecimal totalEur, BigDecimal exchangeRate, String paymentMethod,
                         String paidOn, List<String> doubtful, List<String> checks) {

        /** The same reading with another supplier block. */
        Result withSupplier(Supplier other) {
            return new Result(model, kind, other, invoiceNumber, invoiceDate, dueDate, currency, totalIncl, totalExcl,
                    vatAmount, vatPct, vatRegime, vatRegimeReason, paymentReference, references, description, category, paid,
                    confidence, notes, purpose, costKind, expenseType, paymentTerm, dueDateComputed, deliveryDate,
                    periodFrom, periodTo, customerNumber, orderNumber, creditedInvoice, vatLines, lines, prepaid, amountDue,
                    totalEur, exchangeRate, paymentMethod, paidOn, doubtful, checks);
        }

        /** The same reading with other doubtful fields and checks. */
        Result withChecks(List<String> doubtfulNow, List<String> checksNow) {
            return new Result(model, kind, supplier, invoiceNumber, invoiceDate, dueDate, currency, totalIncl, totalExcl,
                    vatAmount, vatPct, vatRegime, vatRegimeReason, paymentReference, references, description, category, paid,
                    confidence, notes, purpose, costKind, expenseType, paymentTerm, dueDateComputed, deliveryDate,
                    periodFrom, periodTo, customerNumber, orderNumber, creditedInvoice, vatLines, lines, prepaid, amountDue,
                    totalEur, exchangeRate, paymentMethod, paidOn, List.copyOf(doubtfulNow), List.copyOf(checksNow));
        }
    }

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
