package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;

import java.io.IOException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;

import static be.enrosed.inbox.ChatDtos.*;

/**
 * The chats for staff (round 7): the list, one chat with its mails a page at a time, what a chat can do, sending from
 * a chat and the people a new chat can start with. The frontend contract is core/api/chat-api.ts. The conversation
 * endpoints of InboxResource stay beside it for the CRM screens and the ERP.
 */
@Path("/api/inbox")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class InboxChatResource {
    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(InboxChatResource.class);

    private final InboxChats chats;
    private final InboxAddressSuggestions addresses;
    private final ObjectMapper json;
    /* Round 9 (be-fast): search in one chat, the files of one chat. */
    private final ChatSearch search;
    private final ChatFiles files;
    /* UX round (2026-12-10): the files of every chat the caller sees. */
    private final FileSearch allFiles;
    /* UX round 3 (2026-12-11): chats selected and moved to Gmail's Trash or Spam. */
    private final ChatBulk bulk;
    /* 2026-12-15, categories: the bills (Betalingen). */
    private final MailBills bills;

    public InboxChatResource(InboxChats chats, ObjectMapper json, ChatSearch search, ChatFiles files, FileSearch allFiles,
                             ChatBulk bulk, MailBills bills, InboxAddressSuggestions addresses) {
        this.addresses = addresses;
        this.chats = chats;
        this.json = json;
        this.search = search;
        this.files = files;
        this.allFiles = allFiles;
        this.bulk = bulk;
        this.bills = bills;
    }

    /**
     * UX round 3 (2026-12-11, be-contract.md 14, capability "bulk"): chats selected in the list go to Gmail's Trash
     * (TRASH) or Spam (SPAM), whole; dryRun only counts. Answers what went, what did not and why, and an undoToken.
     * A malformed body (no keys, more than 200, an unknown key or action) is a 400; Google refusing the grant itself
     * when nothing moved, a 409 RECONNECT.
     */
    @POST
    @Path("/chats/bulk")
    public Response bulk(ChatBulkDtos.BulkInput input) {
        return InboxResource.noStore(bulk.bulk(input));
    }

    /** UX round 3: "Ongedaan maken" of one POST /chats/bulk (its undoToken, ten minutes); 410 UNDO_EXPIRED after that. */
    @POST
    @Path("/chats/bulk/undo")
    public Response bulkUndo(ChatBulkDtos.BulkUndoInput input) {
        return InboxResource.noStore(bulk.undo(input));
    }

    /**
     * UX round (2026-12-10, be-contract.md 13.3, capability "files"): the real files of every chat the caller sees,
     * newest first. q (2+ characters, up to five words: each in the file's name, or the mail's subject or sender),
     * kind PDF|IMAGE|DOC|SHEET|OTHER, chat (a key), person (the sender's name or address, or the chat's name), direction
     * IN|OUT, after / before (yyyy-mm-dd, both days in), cursor, limit 1..100 (40). A bad parameter: 400 with a sentence.
     * Fix round: mailboxId and chatKind (GET /chats' kind) narrow as the list does.
     */
    @GET
    @Path("/files")
    public Response allFiles(@QueryParam("q") String q, @QueryParam("kind") String kind, @QueryParam("chat") String chat,
                             @QueryParam("person") String person, @QueryParam("direction") String direction,
                             @QueryParam("after") String after, @QueryParam("before") String before,
                             @QueryParam("cursor") String cursor, @QueryParam("limit") Integer limit,
                             @QueryParam("mailboxId") Long mailboxId, @QueryParam("chatKind") String chatKind) {
        return InboxResource.noStore(allFiles.files(q, kind, chat, person, direction, after, before, cursor, limit, mailboxId, chatKind));
    }

    /**
     * withNotices=true (round 8): a people search's first page also answers the Meldingen chats it finds (notices).
     * Round 9 (be-fast): withPinned=true fills pinned (be-contract.md 8.2); stamp (5.2): see stamped().
     */
    @GET
    @Path("/chats")
    public Response list(@QueryParam("scope") String scope, @QueryParam("filter") String filter, @QueryParam("kind") String kind,
                         @QueryParam("mailboxId") Long mailboxId, @QueryParam("q") String q, @QueryParam("cursor") String cursor,
                         @QueryParam("limit") Integer limit, @QueryParam("withNotices") Boolean withNotices,
                         @QueryParam("withPinned") Boolean withPinned, @QueryParam("stamp") String stamp,
                         @QueryParam("after") String after, @QueryParam("before") String before,
                         @QueryParam("direction") String direction, @QueryParam("category") String category,
                         @QueryParam("state") String state, @Context UriInfo uri) {
        /* UX round (be-contract.md 13.4): after / before limit the mails found by q to that period, nothing else. */
        /* Fix round: direction (IN, OUT) limits them to what they sent us or what we sent them. */
        /* 2026-12-15 (CONTRACT-MAIL.md 3): category and state, with the capability "categories". */
        ChatPage page = chats.list(scope, filter, kind, mailboxId, q, cursor, limit, withNotices, withPinned, after, before, direction,
                category, state);
        return stamped(page, asked(stamp, uri), digest -> new ChatPage(page.items(), page.nextCursor(), page.hits(), page.notices(),
                page.pinned(), digest));
    }

    /**
     * 2026-12-15 (capability "categories", CONTRACT-MAIL.md 4): the bills, one row per bill, newest first. state open
     * (default) or done; stamp as on /chats.
     */
    @GET
    @Path("/bills")
    public Response bills(@QueryParam("state") String state, @QueryParam("cursor") String cursor,
                          @QueryParam("limit") Integer limit, @QueryParam("stamp") String stamp, @Context UriInfo uri) {
        ChatSortDtos.BillPage page = bills.page(state, cursor, limit);
        return stamped(page, asked(stamp, uri), digest -> new ChatSortDtos.BillPage(page.items(), page.nextCursor(), page.open(), page.olderThan30(), digest));
    }

    /** Ticks bills off or back on, by mails or by age (CONTRACT-MAIL.md 4). */
    @POST
    @Path("/bills/done")
    public Response billsDone(ChatSortDtos.BillsDoneInput input) {
        return InboxResource.noStore(bills.done(input));
    }

    /**
     * Round 9 (be-fast, be-contract.md 5.1): bodies (0..100, default 12, at most 12 while html=1), html=0 (no bodyHtml,
     * hasHtml says whether there is one), files=1 (the attachments of every mail whose body is stored), thread (one
     * conversation of the chat), stamp (5.2). Without them the answer is today's.
     */
    @GET
    @Path("/chat")
    public Response detail(@QueryParam("key") String key, @QueryParam("before") String before,
                           @QueryParam("through") Long through, @QueryParam("limit") Integer limit,
                           @QueryParam("bodies") Integer bodies, @QueryParam("html") String html,
                           @QueryParam("files") String files, @QueryParam("thread") Long thread,
                           @QueryParam("stamp") String stamp, @Context UriInfo uri) {
        ChatDetail detail = chats.detail(key, before, through, limit, bodies, flag(html, true), flag(files, false), thread);
        return stamped(detail, asked(stamp, uri), digest -> new ChatDetail(detail.chat(), detail.messages(), detail.olderCursor(),
                detail.moments(), detail.notes(), detail.tasks(), detail.emails(), detail.insight(), detail.linkSource(),
                detail.partyContact(), detail.canSend(), detail.senders(), detail.defaultFrom(), detail.subjects(),
                detail.autoTranslate(), detail.outbox(), digest));
    }

    /** Round 9 (be-fast): html=0 leaves bodyHtml out, as on GET /chat. */
    @POST
    @Path("/chat/bodies")
    public ChatBodies bodies(@QueryParam("html") String html, ChatBodiesInput input) {
        return chats.bodies(input, flag(html, true));
    }

    @POST
    @Path("/chat/read")
    public ChatRow read(ChatReadInput input) {
        return chats.setRead(input);
    }

    @POST
    @Path("/chat/archive")
    public ChatArchived archive(ChatArchiveInput input) {
        return chats.setArchived(input);
    }

    @POST
    @Path("/chat/star")
    public ChatRow star(ChatStarInput input) {
        return chats.setStarred(input);
    }

    @POST
    @Path("/chat/reminder")
    public ChatRow reminder(ChatReminderInput input) {
        return chats.setReminder(input);
    }

    @POST
    @Path("/chat/assignee")
    public ChatRow assignee(ChatAssigneeInput input) {
        return chats.assign(input);
    }

    @POST
    @Path("/chat/party")
    public ChatKeyAnswer link(ChatPartyInput input) {
        return chats.link(input);
    }

    @POST
    @Path("/chat/unlink")
    public ChatKeyAnswer unlink(ChatUnlinkInput input) {
        return chats.unlink(input);
    }

    @POST
    @Path("/chat/auto-translate")
    public ChatAutoTranslate autoTranslate(ChatTranslateInput input) {
        return chats.setAutoTranslate(input);
    }

    @POST
    @Path("/chat/messages")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    public ChatSendResult send(@RestForm("payload") String payload, @RestForm("files") List<FileUpload> files)
            throws IOException {
        return chats.send(InboxResource.parse(json, payload, ChatSendInput.class), InboxResource.uploads(files));
    }

    @GET
    @Path("/recipients")
    public Response recipients(@QueryParam("q") String q, @QueryParam("addresses") boolean byAddress,
                               @QueryParam("threadId") Long threadId, @QueryParam("to") String primary) {
        if (byAddress) return InboxResource.noStore(addresses.find(q, threadId, primary));
        return InboxResource.noStore(chats.recipients(q));
    }

    /* ---------------------------------------------------------------- round 9 (be-fast) */

    /** Vastmaken, for the whole team; at most three (409 PIN_LIMIT). */
    @POST
    @Path("/chat/pin")
    public ChatRow pin(ChatFastDtos.ChatPinInput input) {
        return chats.setPinned(input);
    }

    /** "Naar Meldingen" / "Dit is een persoon" / null, for the sender of an address chat (409 LINKED for a relation). */
    @POST
    @Path("/chat/scope")
    public ChatRow scope(ChatFastDtos.ChatScopeInput input) {
        return chats.setScope(input);
    }

    /** Search inside one chat (be-contract.md 8.3). */
    @GET
    @Path("/chat/search")
    public Response search(@QueryParam("key") String key, @QueryParam("q") String q, @QueryParam("limit") Integer limit) {
        return InboxResource.noStore(search.search(key, q, limit));
    }

    /** The files of one chat, newest first (be-contract.md 6.4). */
    @GET
    @Path("/chat/files")
    public Response files(@QueryParam("key") String key, @QueryParam("before") String before,
                          @QueryParam("limit") Integer limit) {
        return InboxResource.noStore(files.files(key, before, limit));
    }

    /**
     * be-contract.md 5.2: without the stamp flag the answer as always (stamp null). With it (an empty value is fine):
     * the first 8 bytes of the SHA-256 of the answer as the server would send it, in hex; the same as the one sent
     * back: 204 without a body; else the answer with its stamp. A digest of the whole answer, so a changed answer can
     * never be a 204. When the digest cannot be made the answer goes out whole, without a stamp.
     */
    private Response stamped(Object answer, String stamp, Function<String, Object> withStamp) {
        if (stamp == null) return InboxResource.noStore(answer);
        String digest;
        try {
            digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(answer)), 0, 8);
        } catch (IOException | java.security.NoSuchAlgorithmException | RuntimeException failure) {
            LOG.warnf("Inbox: no stamp for an answer (%s); it goes out whole", failure.getClass().getSimpleName());
            return InboxResource.noStore(answer);
        }
        if (digest.equals(stamp.strip())) return Response.noContent().header("Cache-Control", "no-store").build();
        return InboxResource.noStore(withStamp.apply(digest));
    }

    /**
     * The stamp sent: "" for the flag without a value (the first call; Quarkus REST hands an empty query value over as
     * null), null when the call does not carry the flag at all.
     */
    private static String asked(String stamp, UriInfo uri) {
        if (stamp != null) return stamp;
        return uri != null && uri.getQueryParameters().containsKey("stamp") ? "" : null;
    }

    /** A 1/0 flag (true/false too); absent or empty: the default. Anything else is a 400. */
    static boolean flag(String value, boolean fallback) {
        if (value == null || value.isBlank()) return fallback;
        return switch (value.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "1", "true" -> true;
            case "0", "false" -> false;
            default -> throw new jakarta.ws.rs.BadRequestException("Onbekende waarde.");
        };
    }
}
