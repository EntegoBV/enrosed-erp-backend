package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Factuur zoeken in je mail (2026-12-10), for staff: a Gmail search of the mailboxes the caller can see for a merchant's
 * invoice around a day, and one found file's bytes (MailInvoiceSearch). Refusals carry {status, message, timestamp}:
 * 400 bad input, 404 a file that is not there or not visible, 429 when Gmail asks every mailbox to wait, 502 another
 * Gmail failure.
 */
@Path("/api/mail-invoices")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
public class MailInvoiceResource {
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

    /** words: 1 to 4; day: yyyy-MM-dd; before (0-120, default 60) and after (0-60, default 15): days around it. */
    @GET
    @Path("/search")
    public MailInvoiceSearch.Result search(@QueryParam("words") List<String> words, @QueryParam("day") String day,
                                           @QueryParam("before") String before, @QueryParam("after") String after) {
        return search.search(words, day, before, after);
    }

    /** Headers as the inbox attachment download: the type, an attachment disposition with a safe name, nosniff, no-store. */
    @GET
    @Path("/file")
    @Produces(MediaType.WILDCARD)
    public Response file(@QueryParam("mailboxId") String mailboxId, @QueryParam("messageId") String messageId,
                         @QueryParam("partId") String partId) {
        InboxService.Download file = search.file(mailboxId, messageId, partId);
        String ascii = file.fileName().replaceAll("[^A-Za-z0-9._ ()-]", "_");
        String encoded = URLEncoder.encode(file.fileName(), StandardCharsets.UTF_8).replace("+", "%20");
        return Response.ok(file.bytes(), file.mimeType())
                .header("Content-Disposition", "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded)
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "no-store")
                .build();
    }
}
