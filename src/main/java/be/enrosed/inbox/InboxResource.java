package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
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
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static be.enrosed.inbox.InboxDtos.*;

/**
 * The Inbox for staff: conversations, their state and party, replies and new mail, attachments. Since round 7 the mail
 * app itself works with chats (InboxChatResource); these conversation endpoints stay for the CRM screens, the ERP and
 * old links, and behave as they did.
 */
@Path("/api/inbox")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class InboxResource {
    private static final long MAX_UPLOAD_BYTES = 25L * 1024 * 1024;

    private final InboxService inbox;
    private final InboxChats chats;
    private final InboxMoments moments;
    private final ObjectMapper json;
    /* Round 9 (be-fast): thumbnails of attachments. */
    private final MailThumbs thumbs;
    @jakarta.inject.Inject DocumentMails documentMails;
    @jakarta.inject.Inject SalesMailRecovery salesMailRecovery;

    public InboxResource(InboxService inbox, InboxChats chats, InboxMoments moments, ObjectMapper json, MailThumbs thumbs) {
        this.inbox = inbox;
        this.chats = chats;
        this.moments = moments;
        this.json = json;
        this.thumbs = thumbs;
    }

    /**
     * Round 9 (be-fast, be-contract.md 5.2): token = the change token the caller holds; while it is still that one the
     * answer is 204 without a body, and the expensive counting is skipped. Without token: the summary as always.
     */
    @GET
    @Path("/summary")
    public Response summary(@QueryParam("token") String token) {
        Summary summary = inbox.summary(token == null || token.isBlank() ? null : token.strip());
        if (summary == null) return Response.noContent().header("Cache-Control", "no-store").build();
        return noStore(summary);
    }

    @GET
    @Path("/threads")
    public Response threads(@QueryParam("state") String state, @QueryParam("owner") String owner,
                            @QueryParam("filter") String filter, @QueryParam("partyType") String partyType,
                            @QueryParam("partyId") Long partyId, @QueryParam("mailboxId") Long mailboxId,
                            @QueryParam("q") String q, @QueryParam("cursor") String cursor,
                            @QueryParam("limit") Integer limit, @QueryParam("starred") Boolean starred) {
        return noStore(inbox.threads(state, owner, filter, partyType, partyId, mailboxId, q, cursor, limit,
                Boolean.TRUE.equals(starred)));
    }

    @GET
    @Path("/threads/{id}")
    public Response thread(@PathParam("id") long id) {
        return noStore(inbox.detail(id));
    }

    /** The chat a conversation belongs to, with its newest mail: where a link to /mail/<id> lands since round 7. */
    @GET
    @Path("/threads/{id}/chat")
    public Response chat(@PathParam("id") long id) {
        return noStore(chats.ofThread(id));
    }

    /** Apps round (2026-12-18): the chat a mail stands in; 404 when the mail is not the caller's to see. */
    @GET
    @Path("/mails/{id}/chat")
    public Response chatOfMail(@PathParam("id") long id) {
        return noStore(chats.ofMail(id));
    }

    /**
     * Apps round (2026-12-18): the mails of one ERP document (SALES, PURCHASE or COST and its id), newest first, at most
     * 20, exact matches only (DocumentMails); 404 for a document that does not exist.
     */
    @GET
    @Path("/documents/{type}/{id}/mails")
    public Response documentMails(@PathParam("type") String type, @PathParam("id") long id) {
        return noStore(documentMails.of(type, id));
    }

    /** Fetch a missing sent copy for one verified team receipt. No arbitrary address or provider id is accepted. */
    @POST
    @Path("/documents/SALES/{id}/mails/{receipt}/restore")
    public Response restoreSalesMail(@PathParam("id") long id, @PathParam("receipt") long receipt) {
        return noStore(salesMailRecovery.restore(id, receipt));
    }

    @POST
    @Path("/threads/{id}/read")
    public ThreadRow read(@PathParam("id") long id, ReadInput input) {
        return inbox.setRead(id, input == null ? null : input.read());
    }

    @POST
    @Path("/threads/{id}/star")
    public ThreadRow star(@PathParam("id") long id, StarInput input) {
        return inbox.setStarred(id, input == null ? null : input.starred());
    }

    @POST
    @Path("/threads/{id}/state")
    public ThreadRow state(@PathParam("id") long id, StateInput input) {
        return inbox.setState(id, input);
    }

    @POST
    @Path("/threads/{id}/assignee")
    public ThreadRow assignee(@PathParam("id") long id, AssigneeInput input) {
        return inbox.assign(id, input);
    }

    @POST
    @Path("/threads/{id}/party")
    public ThreadDetail link(@PathParam("id") long id, PartyInput input) {
        return inbox.link(id, input);
    }

    @DELETE
    @Path("/threads/{id}/party")
    public ThreadDetail unlink(@PathParam("id") long id) {
        return inbox.unlink(id);
    }

    @POST
    @Path("/threads/{id}/reply")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public ThreadDetail reply(@PathParam("id") long id, @RestForm("payload") String payload,
                              @RestForm("files") List<FileUpload> files) throws IOException {
        return inbox.reply(id, parse(json, payload, ReplyInput.class), uploads(files));
    }

    @POST
    @Path("/messages")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public ThreadDetail compose(@RestForm("payload") String payload, @RestForm("files") List<FileUpload> files)
            throws IOException {
        return inbox.compose(parse(json, payload, ComposeInput.class), uploads(files));
    }

    /**
     * Round 9 (be-fast, be-contract.md 6.2): cache=1 lets the client keep the bytes (an id never changes its bytes);
     * inline=1 shows a png, jpeg, gif, webp or pdf in place. Every other type stays an attachment of type
     * application/octet-stream whatever the flag: an HTML or SVG file must never open in the app's origin.
     */
    @GET
    @Path("/attachments/{id}")
    @Produces(MediaType.WILDCARD)
    public Response attachment(@PathParam("id") long id, @QueryParam("cache") String cache, @QueryParam("inline") String inline) {
        boolean keep = InboxChatResource.flag(cache, false);
        boolean inPlace = InboxChatResource.flag(inline, false);
        InboxService.Download file = inbox.attachment(id);
        String ascii = file.fileName().replaceAll("[^A-Za-z0-9._ ()-]", "_");
        String encoded = URLEncoder.encode(file.fileName(), StandardCharsets.UTF_8).replace("+", "%20");
        boolean shown = inPlace && !"application/octet-stream".equals(file.mimeType());
        Response.ResponseBuilder answer = Response.ok(file.bytes(), file.mimeType())
                .header("Content-Disposition", (shown ? "inline" : "attachment") + "; filename=\"" + ascii
                        + "\"; filename*=UTF-8''" + encoded)
                .header("X-Content-Type-Options", "nosniff");
        if (keep) answer.header("Cache-Control", "private, max-age=31536000, immutable").header("Vary", "Authorization");
        else answer.header("Cache-Control", "no-store");
        return answer.build();
    }

    /**
     * Round 9 (be-fast, be-contract.md 6.3): a JPEG of an attachment, size s (the long edge at most 320 px, default)
     * or m (960 px). 404 NO_THUMB when the file gets none (final), 409 BUSY when the mailbox cannot give the file now,
     * 409 THUMBS_OFF when the switch is off, 404 when the attachment is gone or not visible.
     */
    @GET
    @Path("/attachments/{id}/thumb")
    @Produces(MediaType.WILDCARD)
    public Response thumb(@PathParam("id") long id, @QueryParam("size") String size) {
        byte[] bytes = thumbs.thumb(id, size);
        return Response.ok(bytes, "image/jpeg")
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "private, max-age=31536000, immutable")
                .header("Vary", "Authorization")
                .build();
    }

    @GET
    @Path("/parties")
    public Response parties(@QueryParam("q") String q) {
        return noStore(inbox.parties(q));
    }

    /** What the ERP did with one party (documents sent, website requests and orders, contact forms), newest first. */
    @GET
    @Path("/moments")
    public Response moments(@QueryParam("partyType") String partyType, @QueryParam("partyId") Long partyId,
                            @QueryParam("before") String before, @QueryParam("limit") Integer limit) {
        return noStore(moments.forParty(partyType, partyId, before, limit));
    }

    /** The JSON part ("payload") of a multipart mail. */
    static <T> T parse(ObjectMapper json, String payload, Class<T> type) {
        if (payload == null || payload.isBlank()) throw new BadRequestException("Er ontbreekt een bericht.");
        try {
            return json.readValue(payload, type);
        } catch (IOException unreadable) {
            throw new BadRequestException("Het bericht kon niet gelezen worden.");
        }
    }

    /** The files of a multipart mail, 25 MB in all. */
    static List<Upload> uploads(List<FileUpload> files) throws IOException {
        List<Upload> uploads = new ArrayList<>();
        if (files == null) return uploads;
        long total = 0;
        for (FileUpload file : files) {
            if (file == null || file.uploadedFile() == null) continue;
            total += file.size();
            if (total > MAX_UPLOAD_BYTES) {
                throw new be.enrosed.shared.BusinessRuleException("Bijlagen mogen samen hoogstens 25 MB zijn.");
            }
            uploads.add(new Upload(file.fileName(), file.contentType(), Files.readAllBytes(file.uploadedFile())));
        }
        return uploads;
    }

    static Response noStore(Object body) {
        return Response.ok(body).header("Cache-Control", "no-store").build();
    }
}
