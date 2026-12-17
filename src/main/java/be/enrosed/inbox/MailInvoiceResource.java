package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Factuur zoeken in je mail (2026-12-10, second round 2026-12-17), for staff: a search of the mail the caller can see
 * (stored first, Gmail when deep) for a payment's invoice around a day, the certain invoices of many transactions at
 * once, and one found file's bytes (MailInvoiceSearch). Refusals carry {status, message, timestamp}: 400 bad input,
 * 404 a file that is not there or not visible, 429 when Gmail asks to wait for a file, 502 another Gmail failure.
 */
@Path("/api/mail-invoices")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class MailInvoiceResource {
    private static final Logger LOG = Logger.getLogger(MailInvoiceResource.class);
    private final MailInvoiceSearch search;

    public MailInvoiceResource(MailInvoiceSearch search) {
        this.search = search;
    }

    /** Whether the caller sees a connected Gmail mailbox; no call to Google. */
    @GET
    @Path("/status")
    public MailInvoiceSearch.Status status() {
        return search.status();
    }

    /**
     * name (repeat, at most 8, raw as the bank writes it), ref (repeat, at most 8), amount (euro, dot), day yyyy-MM-dd,
     * before (0-200, default 120) and after (0-60, default 45) days around it, deep (default true: Gmail too). The old
     * words (1 to 4) keep working and count as names.
     */
    @GET
    @Path("/search")
    public MailInvoiceSearch.Result search(@QueryParam("words") List<String> words, @QueryParam("name") List<String> names,
                                           @QueryParam("ref") List<String> refs, @QueryParam("amount") String amount,
                                           @QueryParam("day") String day, @QueryParam("before") String before,
                                           @QueryParam("after") String after, @QueryParam("deep") String deep) {
        try {
            return search.search(new MailInvoiceSearch.Query(words, names, refs, amount, day, before, after, deep));
        } catch (WebApplicationException refusal) {
            throw refusal;
        } catch (RuntimeException | StackOverflowError failure) {
            /* The address holds names, the bank text and the amount: only the failure's class is logged. */
            LOG.warnf("Mail invoices: a search failed (%s)", failure.getClass().getSimpleName());
            throw MailInvoiceSearch.refusal(502, MailInvoiceSearch.FAILED);
        }
    }

    /** {lines:[{id, day, amount, names, refs}]} (at most 150): stored mail only, certain hits only, one invoice per line. */
    @POST
    @Path("/match")
    @Consumes(MediaType.APPLICATION_JSON)
    public MailInvoiceSearch.Matches match(MailInvoiceSearch.MatchRequest request) {
        try {
            return search.match(request);
        } catch (WebApplicationException refusal) {
            throw refusal;
        } catch (RuntimeException | StackOverflowError failure) {
            LOG.warnf("Mail invoices: a match failed (%s)", failure.getClass().getSimpleName());
            throw MailInvoiceSearch.refusal(502, MailInvoiceSearch.FAILED);
        }
    }

    /** Headers as the inbox attachment download: the type, an attachment disposition with a safe name, nosniff, no-store. */
    @GET
    @Path("/file")
    @Produces(MediaType.WILDCARD)
    public Response file(@QueryParam("mailboxId") String mailboxId, @QueryParam("messageId") String messageId,
                         @QueryParam("partId") String partId, @QueryParam("attachmentId") String attachmentId) {
        InboxService.Download file = search.file(mailboxId, messageId, partId, attachmentId);
        String ascii = file.fileName().replaceAll("[^A-Za-z0-9._ ()-]", "_");
        String encoded = URLEncoder.encode(file.fileName(), StandardCharsets.UTF_8).replace("+", "%20");
        return Response.ok(file.bytes(), file.mimeType())
                .header("Content-Disposition", "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded)
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "no-store")
                .build();
    }
}
