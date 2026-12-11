package be.enrosed.assistant;

import be.enrosed.shared.security.AdminIdentityProvider;
import com.fasterxml.jackson.databind.JsonNode;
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

import java.util.List;

/**
 * AI in the ERP, for staff (2026-12-11). Question: Claude turns a Dutch question about his figures into a structured
 * query; the ERP computes the answer itself (only the question, today's date and the name lists go out). Explain: a few
 * Dutch bullets on the aggregated figures of a screen or a customer (those aggregates go out). Order lines: a customer's
 * order text or file read into lines matched to the active catalogue, which the server adds itself. Nothing is stored,
 * sent or booked here; the quote is made by the screen, as a concept, on his click. Refusals carry the usual JSON body
 * {status, message, timestamp}: 400 for a request outside the limits, 409 when the AI is off or gave no usable answer
 * ("De AI kon dit niet verwerken."), 413 for facts over 30 KB or a file over 20 MB, 429 above the hour or day cap.
 */
@Path("/api/erp-ai")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class ErpAiResource {

    /** `available` is false without the key or with the feature off. */
    public record Status(boolean available) {}

    /**
     * A question of at most 300 characters; today as yyyy-MM-dd (the server's day in Brussels when empty); at most 600
     * customers, 400 products ("SKU · name"), 100 families, 100 suppliers and 100 cost category codes.
     */
    public record QuestionRequest(String question, String today, List<String> customers, List<String> products,
                                  List<String> families, List<String> suppliers, List<String> costCategories) {}

    /**
     * The query, checked. Always: `model`, `understood`, `title` and the six lists (possibly empty). With `understood`
     * true, `metric`, `groupBy`, `compare`, `sort` and `limit` (1-50) are set and `from`/`to` may be null (the metric's
     * default period); names are only ones sent (products as SKU). With `understood` false the lists are empty and
     * every other field is null.
     */
    public record QuestionAnswer(String model, boolean understood, String title, String metric, String groupBy, String from,
                                 String to, List<String> customers, List<String> products, List<String> families,
                                 List<String> channels, List<String> countries, List<String> costCategories,
                                 String compare, String sort, Integer limit) {}

    /** Both days yyyy-MM-dd. */
    public record Period(String from, String to) {}

    /** `facts` is a JSON object of at most 30 KB as sent; `title` at most 120 characters; `period` may be null. */
    public record ExplainRequest(String screen, String title, Period period, JsonNode facts) {}

    /** `tone` is GOOD, WARN or INFO; `text` at most 160 characters. */
    public record Bullet(String tone, String text) {}

    /** 1 to 5 bullets; `suggestion` at most 200 characters or null. */
    public record ExplainAnswer(String model, List<Bullet> bullets, String suggestion) {}

    /**
     * One line, checked: `text` always a string (at most 160), `unit` and `confidence` always one of their values;
     * `productId` only an id of the catalogue sent (with its `sku`), else both null and confidence LOW; `quantity` a
     * whole number 1-100,000 or null; `note` at most 120 or null.
     */
    public record OrderLine(String text, Long productId, String sku, Integer quantity, String unit, String confidence,
                            String note) {}

    /** At most 80 lines in the order written; `customerName`, `language` (ISO 639-1) and `notes` may be null. */
    public record OrderLines(String model, String customerName, String language, List<OrderLine> lines, String notes) {}

    @Inject ErpAiService assistant;

    @GET
    @Path("/status")
    public Status status() {
        return assistant.status();
    }

    @POST
    @Path("/question")
    @Consumes(MediaType.APPLICATION_JSON)
    public QuestionAnswer question(QuestionRequest request) {
        return assistant.question(request);
    }

    @POST
    @Path("/explain")
    @Consumes(MediaType.APPLICATION_JSON)
    public ExplainAnswer explain(ExplainRequest request) {
        return assistant.explain(request);
    }

    @POST
    @Path("/order-lines")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public OrderLines orderLines(@RestForm("text") String text, @RestForm("file") FileUpload upload) {
        return assistant.orderLines(text,
                upload == null ? null : upload.uploadedFile(),
                upload == null ? null : upload.fileName(),
                upload == null ? null : upload.contentType());
    }
}
