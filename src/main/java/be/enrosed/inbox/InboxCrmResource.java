package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

import org.jboss.resteasy.reactive.server.core.CurrentRequestManager;
import org.jboss.resteasy.reactive.server.spi.ServerHttpResponse;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static be.enrosed.inbox.CrmDtos.DismissInput;
import static be.enrosed.inbox.CrmDtos.Note;
import static be.enrosed.inbox.CrmDtos.NoteInput;
import static be.enrosed.inbox.CrmDtos.PushTestInput;
import static be.enrosed.inbox.CrmDtos.Task;
import static be.enrosed.inbox.CrmDtos.TaskInput;
import static be.enrosed.inbox.CrmDtos.Template;
import static be.enrosed.inbox.CrmDtos.TemplateInput;

/**
 * The CRM side of the mail app, for staff: the relations with their card and timeline, internal notes, follow-up
 * tasks and proposals, answer templates, Claude (concept answers, translations, the automatic reading's switch), and
 * the test of this phone's notifications.
 */
@Path("/api/inbox")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class InboxCrmResource {
    /** A streamed answer: one JSON object per line (ChatApi.stream in the frontend). */
    private static final String JSON_LINES = "application/x-ndjson";
    /** R6: how often a screen that is being written to is checked for having left. */
    private static final long WATCH_MS = 250;

    private final InboxRelations relations;
    private final InboxNotes notes;
    private final InboxTasks tasks;
    private final InboxFollowUps followUps;
    private final InboxTemplates templates;
    private final InboxPush push;
    private final InboxPipeline pipeline;
    private final InboxAi ai;
    private final InboxAnalysis analysis;
    /* Apps round (2026-12-18). */
    @jakarta.inject.Inject PaymentReminders reminders;
    @jakarta.inject.Inject InboxWritingFields writingFields;

    /** Read-only. No prompt, draft body, model call or mail write. */
    @POST
    @Path("/ai/fields")
    public Response fields(InboxWritingFields.Request request) {
        return InboxResource.noStore(writingFields.lookup(request));
    }

    public InboxCrmResource(InboxRelations relations, InboxNotes notes, InboxTasks tasks, InboxFollowUps followUps,
                            InboxTemplates templates, InboxPush push, InboxPipeline pipeline, InboxAi ai,
                            InboxAnalysis analysis) {
        this.relations = relations;
        this.notes = notes;
        this.tasks = tasks;
        this.followUps = followUps;
        this.templates = templates;
        this.push = push;
        this.pipeline = pipeline;
        this.ai = ai;
        this.analysis = analysis;
    }

    /** Minimal identifiers for opt-in device alerts. A first read with no cursor is a silent baseline. */
    @GET
    @Path("/push/recent")
    public Response recent(@QueryParam("after") Long after) {
        return InboxResource.noStore(push.recent(after));
    }

    /* ---- relations ---- */

    @GET
    @Path("/relations")
    public Response relations(@QueryParam("type") String type, @QueryParam("segment") String segment, @QueryParam("q") String q,
                              @QueryParam("sort") String sort, @QueryParam("limit") Integer limit,
                              @QueryParam("cursor") String cursor, @QueryParam("tag") String tag) {
        return InboxResource.noStore(relations.list(type, segment, q, sort, limit, cursor, tag));
    }

    /** The shown selection as a file for a spreadsheet. */
    @GET
    @Path("/relations/export")
    @Produces("text/csv")
    public Response export(@QueryParam("type") String type, @QueryParam("segment") String segment, @QueryParam("q") String q,
                           @QueryParam("tag") String tag) {
        String name = "relaties-" + java.time.LocalDate.now(InboxService.ZONE) + ".csv";
        return Response.ok(relations.csv(type, segment, q, tag).getBytes(java.nio.charset.StandardCharsets.UTF_8), "text/csv; charset=utf-8")
                .header("Content-Disposition", "attachment; filename=\"" + name + "\"")
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "no-store")
                .build();
    }

    @GET
    @Path("/relations/tags")
    public Response tags() {
        return InboxResource.noStore(relations.tags());
    }

    @GET
    @Path("/relations/{type}/{id}/files")
    public Response files(@PathParam("type") String type, @PathParam("id") long id) {
        return InboxResource.noStore(relations.files(type, id));
    }

    @jakarta.ws.rs.PUT
    @Path("/relations/{type}/{id}/tags")
    public java.util.List<String> setTags(@PathParam("type") String type, @PathParam("id") long id, CrmDtos.TagsInput input) {
        return relations.setTags(type, id, input == null ? null : input.tags());
    }

    /** A prospect that was made a customer in the ERP: what the CRM kept on it moves to that customer. */
    @POST
    @Path("/relations/PROSPECT/{id}/convert")
    public CrmDtos.RelationCard convert(@PathParam("id") long id, CrmDtos.ConvertInput input) {
        return relations.convert(id, input == null ? null : input.customerId());
    }

    @GET
    @Path("/pipeline")
    public Response pipeline() {
        return InboxResource.noStore(pipeline.pipeline());
    }

    /* ---- Claude on a click ---- */

    /**
     * {hint} alone is the draft of before. UX round (be-contract.md 13.2): task, language, languageCode, formal,
     * useHistory, useErp, useNotes and text, all optional; the answer keeps its shape.
     */
    @POST
    @Path("/threads/{id}/ai/draft")
    public CrmDtos.AiDraft draft(@PathParam("id") long id, CrmDtos.AiDraftInput input) {
        return ai.draft(id, input);
    }

    /** B2 (CONTRACT-MAIL "Claude" C5, capability "ai-draft-stream"): the same draft, as JSON lines while it is written. */
    @POST
    @Path("/threads/{id}/ai/draft/stream")
    @Produces(JSON_LINES)
    public Response draftStream(@PathParam("id") long id, CrmDtos.AiDraftInput input) {
        /* Claude panel round (R6): Stop closes the connection; from then on nothing is held for this screen, also while
           Claude still thinks (before lines() below hangs its own close handler). */
        InboxAi.Leave leave = new InboxAi.Leave();
        ServerHttpResponse response = CurrentRequestManager.get().serverResponse();
        response.addCloseHandler(leave::leave);
        if (response.closed()) leave.leave();
        return lines(ai.draftStreamed(id, input, leave), leave::leave);
    }

    /** UX round (be-contract.md 13.1, capability "ai-options"): what the Claude sheet offers for this conversation. */
    @GET
    @Path("/threads/{id}/ai/options")
    public Response aiOptions(@PathParam("id") long id) {
        return InboxResource.noStore(ai.options(id));
    }

    /** UX round (be-contract.md 13.5, capability "ai-search"): a question in plain words, read as search filters. */
    @POST
    @Path("/ai/search")
    public Response aiSearch(CrmDtos.AiSearchInput input) {
        return InboxResource.noStore(ai.search(input));
    }

    /** An explicit preview. The planner's own resource still handles every write. */
    @POST
    @Path("/ai/agenda")
    public Response agendaPreview(CrmDtos.AgendaInput input) {
        return InboxResource.noStore(ai.agendaPreview(input));
    }

    @POST
    @Path("/threads/{id}/ai/summary")
    public CrmDtos.AiText summary(@PathParam("id") long id) {
        return ai.summarize(id);
    }

    @POST
    @Path("/relations/{type}/{id}/ai/brief")
    public CrmDtos.AiText brief(@PathParam("type") String type, @PathParam("id") long id) {
        return ai.brief(type, id);
    }

    /* ---- Claude: translations, in one piece or as they are written ---- */

    /** A mail in Dutch: the translation kept earlier, else a new one that is kept from now on. */
    @POST
    @Path("/mails/{id}/ai/translate")
    public CrmDtos.AiTranslation translate(@PathParam("id") long id) {
        return ai.translate(id);
    }

    @POST
    @Path("/mails/{id}/ai/translate/stream")
    @Produces(JSON_LINES)
    public Response translateStream(@PathParam("id") long id) {
        return lines(ai.translateStreamed(id));
    }

    /** A preview of the current draft. Does not read or save any mail. */
    @POST
    @Path("/ai/rewrite-text")
    public CrmDtos.AiText rewriteText(CrmDtos.AiRewriteTextInput input) {
        return ai.rewriteText(input);
    }

    /** The writer's own text in the other side's language, before it is sent. */
    @POST
    @Path("/ai/translate-text")
    public CrmDtos.AiTranslation translateText(CrmDtos.AiTranslateTextInput input) {
        return ai.translateText(input);
    }

    @POST
    @Path("/ai/translate-text/stream")
    @Produces(JSON_LINES)
    public Response translateTextStream(CrmDtos.AiTranslateTextInput input) {
        return lines(ai.translateTextStreamed(input));
    }

    /**
     * The answer was opened before this point, so every refusal up to the model's first words left as an ordinary
     * error. From here each line goes out as it is written; nothing on the way may hold it back or keep it. A screen
     * that left while Claude was still thinking never gets its body written, so the close of the connection lets
     * the answer (and the strong route's one-at-a-time) go instead; one that leaves while the lines are written
     * closes the answer they read (R6), so the writing ends at once.
     */
    private static Response lines(InboxAi.Lines lines) {
        return lines(lines, () -> { });
    }

    /**
     * R6 (second pass): the close handlers above only hold until the first line goes out. Quarkus' output stream then
     * puts its own handler on the connection's close (VertxOutputStream, response.closeHandler at the first write), so
     * neither leave nor abandon would run again, and writes to a closed connection do not fail either. While the lines
     * are written a small virtual thread therefore looks every WATCH_MS whether the connection closed, and lets go the
     * same way: the busy mark at once, the answer from Claude closed, so the writing ends and no more tokens come.
     */
    private static Response lines(InboxAi.Lines lines, Runnable leave) {
        ServerHttpResponse response = CurrentRequestManager.get().serverResponse();
        AtomicBoolean gone = new AtomicBoolean();
        Runnable away = () -> {
            if (!gone.compareAndSet(false, true)) return;
            leave.run();
            lines.abandon();
        };
        response.addCloseHandler(away);
        if (response.closed()) away.run();
        StreamingOutput body = out -> {
            Thread watch = Thread.ofVirtual().name("inbox-ai-watch").start(() -> {
                try {
                    while (!gone.get()) {
                        Thread.sleep(WATCH_MS);
                        if (response.closed()) {
                            away.run();
                            return;
                        }
                    }
                } catch (InterruptedException written) {
                    /* the lines ended first */
                }
            });
            try {
                lines.write(out);
            } finally {
                watch.interrupt();
            }
        };
        return Response.ok(body).type(JSON_LINES)
                .header("Cache-Control", "no-store, no-transform")
                .header("X-Accel-Buffering", "no")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }

    /* ---- Claude: the automatic reading of new mail ---- */

    @GET
    @Path("/ai/settings")
    public Response aiSettings() {
        return InboxResource.noStore(analysis.settings());
    }

    @jakarta.ws.rs.PUT
    @Path("/ai/settings")
    public CrmDtos.AiSettings changeAiSettings(CrmDtos.AiSettingsInput input) {
        return analysis.change(input);
    }

    @GET
    @Path("/relations/{type}/{id}")
    public Response relation(@PathParam("type") String type, @PathParam("id") long id) {
        return InboxResource.noStore(relations.card(type, id));
    }

    @GET
    @Path("/relations/{type}/{id}/timeline")
    public Response timeline(@PathParam("type") String type, @PathParam("id") long id, @QueryParam("before") String before,
                             @QueryParam("limit") Integer limit) {
        return InboxResource.noStore(relations.timeline(type, id, before, limit));
    }

    /* ---- notes ---- */

    @POST
    @Path("/notes")
    public Note addNote(NoteInput input) {
        return notes.create(input);
    }

    @PATCH
    @Path("/notes/{id}")
    public Note changeNote(@PathParam("id") long id, NoteInput input) {
        return notes.update(id, input);
    }

    @DELETE
    @Path("/notes/{id}")
    public Response removeNote(@PathParam("id") long id) {
        notes.delete(id);
        return Response.noContent().build();
    }

    /**
     * Apps round (2026-12-18): a payment reminder for one overdue sales invoice, in the customer's language, ready for
     * the writer; nothing is sent. 409 with one Dutch sentence when there is nothing to remind (PaymentReminders).
     */
    @GET
    @Path("/reminders/{salesOrderId}")
    public Response reminder(@PathParam("salesOrderId") long salesOrderId) {
        return InboxResource.noStore(reminders.of(salesOrderId));
    }

    /* ---- tasks and proposals ---- */

    @GET
    @Path("/tasks")
    public Response tasks(@QueryParam("view") String view, @QueryParam("owner") String owner,
                          @QueryParam("partyType") String partyType, @QueryParam("partyId") Long partyId,
                          @QueryParam("threadId") Long threadId) {
        return InboxResource.noStore(tasks.list(view, owner, partyType, partyId, threadId));
    }

    @POST
    @Path("/tasks")
    public Task addTask(TaskInput input) {
        return tasks.create(input);
    }

    @PATCH
    @Path("/tasks/{id}")
    public Task changeTask(@PathParam("id") long id, Map<String, Object> patch) {
        return tasks.update(id, patch);
    }

    @DELETE
    @Path("/tasks/{id}")
    public Response removeTask(@PathParam("id") long id) {
        tasks.delete(id);
        return Response.noContent().build();
    }

    @GET
    @Path("/followups")
    public Response followUps() {
        return InboxResource.noStore(followUps.list());
    }

    @POST
    @Path("/followups/dismiss")
    public Response dismiss(DismissInput input) {
        followUps.dismiss(input == null ? null : input.key());
        return Response.noContent().build();
    }

    /* ---- templates ---- */

    @GET
    @Path("/templates")
    public Response templates() {
        return InboxResource.noStore(templates.list());
    }

    @POST
    @Path("/templates")
    public Template addTemplate(TemplateInput input) {
        return templates.create(input);
    }

    @PATCH
    @Path("/templates/{id}")
    public Template changeTemplate(@PathParam("id") long id, TemplateInput input) {
        return templates.update(id, input);
    }

    @DELETE
    @Path("/templates/{id}")
    public Response removeTemplate(@PathParam("id") long id) {
        templates.delete(id);
        return Response.noContent().build();
    }

    /** The template's text in the other side's language, its blanks still in place. */
    @POST
    @Path("/templates/{id}/render")
    public CrmDtos.RenderedTemplate renderTemplate(@PathParam("id") long id, CrmDtos.TemplateRenderInput input) {
        return templates.render(id, input == null ? null : input.language());
    }

    /* ---- notifications ---- */

    @POST
    @Path("/push/test")
    public Response testPush(PushTestInput input) {
        push.test(input == null || input.endpoint() == null ? "" : input.endpoint());
        return Response.noContent().build();
    }
}
