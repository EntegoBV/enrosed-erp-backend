package be.enrosed.media.share;

import be.enrosed.media.MediaUploadPolicy;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.http.ListETag;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Gedeeld (2026-12-18): files shared into ENROSED from the phone (the share sheet, "Open in", the Files folder) or the
 * web, the AI's proposal, and his one tap. Staff only: every endpoint is admin, never the partner role. Refusals are
 * {status, message, timestamp} with one Dutch sentence; a changed retry also has a code. SHARE-API.md (apps-r11/next)
 * holds the shapes with real examples. Thumbnails and bytes come from /api/media-assets/{id}/thumbnail and /file.
 */
@Path("/api/shared-files")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
public class SharedFileResource {
    private static final int MAX_FILES = 10;
    private static final int MAX_NOTE = 300;

    @Inject SharedFileService shared;
    @Inject SharedReader reader;

    @GET
    @Path("/summary")
    @ListETag
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.Summary summary() {
        return shared.summary();
    }

    @GET
    @ListETag
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.ListView list(@QueryParam("view") String view) {
        return shared.list(view);
    }

    /**
     * One share: one document (PDF, Office, CSV, TXT, a picture), or 2 to 10 pictures. The same requestId on every
     * retry; 202 the share being read, 200 a retry or a file that is already somewhere, 400 one sentence, 409 the same
     * requestId with other bytes, 429 above 200 files a day.
     */
    @POST
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public Response upload(@RestForm("file") List<FileUpload> uploads, @RestForm("requestId") String requestId,
                           @RestForm("source") String source, @RestForm("sharedAt") String sharedAt, @RestForm("note") String note,
                           @RestForm("read") String read) throws IOException {
        if (!reader.enabled()) throw SharedFileService.refusal(409, null, "Delen naar ENROSED staat uit.");
        String id = requestId == null ? "" : requestId.strip();
        try {
            if (!UUID.fromString(id).toString().equals(id.toLowerCase(Locale.ROOT)) || id.length() != 36) throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) {
            throw bad("De deelcode ontbreekt of is ongeldig. Deel het opnieuw.");
        }
        id = id.toLowerCase(Locale.ROOT);
        if (uploads == null || uploads.isEmpty()) throw bad("Geen bestand meegestuurd");
        if (uploads.size() > MAX_FILES) throw bad("Hoogstens 10 foto's per keer.");
        String origin = source == null || source.isBlank() ? "SHARE" : source.strip().toUpperCase(Locale.ROOT);
        if (!SharedFileService.SOURCES.contains(origin)) throw bad("Onbekende bron van het bestand.");
        Instant at = null;
        if (sharedAt != null && !sharedAt.isBlank()) {
            try {
                at = Instant.parse(sharedAt.strip());
            } catch (DateTimeParseException unreadable) {
                throw bad("Het tijdstip van delen is ongeldig.");
            }
            Instant now = Instant.now();
            if (at.isBefore(now.minus(Duration.ofDays(30))) || at.isAfter(now.plus(Duration.ofMinutes(5)))) throw bad("Het tijdstip van delen is ongeldig.");
        }
        String cleanNote = note == null || note.isBlank() ? null : note.strip();
        if (cleanNote != null && cleanNote.codePointCount(0, cleanNote.length()) > MAX_NOTE) throw bad("Een notitie mag hoogstens 300 tekens hebben.");
        boolean wanted = read == null || read.isBlank() || !"false".equalsIgnoreCase(read.strip());
        List<SharedFileService.NamedFile> files = new ArrayList<>();
        for (FileUpload upload : uploads) {
            MediaUploadPolicy.ValidatedFile file;
            try (InputStream input = Files.newInputStream(upload.uploadedFile())) {
                file = MediaUploadPolicy.validate(upload.fileName(), upload.contentType(), input);
            } catch (BusinessRuleException refused) {
                throw bad(refused.getMessage());
            }
            files.add(new SharedFileService.NamedFile(upload.fileName(), file));
        }
        if (files.size() > 1 && files.stream().anyMatch(file -> !file.file().contentType().startsWith("image/"))) {
            throw bad("Een document gaat apart.");
        }
        SharedFileService.Outcome outcome = shared.upload(new SharedFileService.Upload(id, origin, at, cleanNote, wanted, files));
        return Response.status(outcome.status()).entity(outcome.drop()).build();
    }

    @GET
    @Path("/drops/{requestId}")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.Drop drop(@PathParam("requestId") String requestId) {
        return shared.drop(requestId == null ? "" : requestId.strip().toLowerCase(Locale.ROOT));
    }

    @GET
    @Path("/{id}")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.Item item(@PathParam("id") long id) {
        return shared.item(id);
    }

    /** The stored invoice reading, exactly the JSON of POST /api/invoice-reading; 404 when there is none. */
    @GET
    @Path("/{id}/reading")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public Response reading(@PathParam("id") long id) {
        return Response.ok(shared.reading(id), MediaType.APPLICATION_JSON_TYPE).header("Cache-Control", "private, no-store").build();
    }

    /** The server's own text of an order that is not a PDF or picture (XLSX, DOCX, CSV, TXT); 404 when it has none. */
    @GET
    @Path("/{id}/text")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public Response text(@PathParam("id") long id) {
        return Response.ok(shared.text(id), MediaType.APPLICATION_JSON_TYPE).header("Cache-Control", "private, no-store").build();
    }

    @POST
    @Path("/{id}/pdf")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.PdfView pdf(@PathParam("id") long id) {
        return shared.pdf(id);
    }

    @POST
    @Path("/{id}/accept")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.Item accept(@PathParam("id") long id, SharedDtos.AcceptRequest request) {
        return shared.accept(id, request);
    }

    @POST
    @Path("/{id}/file")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.Item file(@PathParam("id") long id, SharedDtos.FileRequest request) {
        return shared.file(id, request);
    }

    @POST
    @Path("/{id}/done")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.Item done(@PathParam("id") long id, SharedDtos.DoneRequest request) {
        return shared.done(id, request);
    }

    @POST
    @Path("/{id}/split")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.Split split(@PathParam("id") long id) {
        return shared.split(id);
    }

    @POST
    @Path("/{id}/set-aside")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.Item setAside(@PathParam("id") long id) {
        return shared.setAside(id);
    }

    @POST
    @Path("/{id}/reopen")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.Item reopen(@PathParam("id") long id) {
        return shared.reopen(id);
    }

    @POST
    @Path("/{id}/undo")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.Item undo(@PathParam("id") long id) {
        return shared.undo(id);
    }

    @POST
    @Path("/{id}/read-again")
    @io.quarkus.vertx.http.Uncompressed // carries a session: never compressed (BREACH)
    public SharedDtos.Item readAgain(@PathParam("id") long id) {
        return shared.readAgain(id);
    }

    private static jakarta.ws.rs.WebApplicationException bad(String message) {
        return SharedFileService.refusal(400, null, message);
    }
}
