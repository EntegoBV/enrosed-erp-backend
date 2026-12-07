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

import java.util.Map;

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
 * tasks and proposals, answer templates, and the test of this phone's notifications.
 */
@Path("/api/inbox")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class InboxCrmResource {
    private final InboxRelations relations;
    private final InboxNotes notes;
    private final InboxTasks tasks;
    private final InboxFollowUps followUps;
    private final InboxTemplates templates;
    private final InboxPush push;

    public InboxCrmResource(InboxRelations relations, InboxNotes notes, InboxTasks tasks, InboxFollowUps followUps,
                            InboxTemplates templates, InboxPush push) {
        this.relations = relations;
        this.notes = notes;
        this.tasks = tasks;
        this.followUps = followUps;
        this.templates = templates;
        this.push = push;
    }

    /* ---- relations ---- */

    @GET
    @Path("/relations")
    public Response relations(@QueryParam("type") String type, @QueryParam("segment") String segment, @QueryParam("q") String q,
                              @QueryParam("sort") String sort, @QueryParam("limit") Integer limit,
                              @QueryParam("cursor") String cursor) {
        return InboxResource.noStore(relations.list(type, segment, q, sort, limit, cursor));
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

    /* ---- notifications ---- */

    @POST
    @Path("/push/test")
    public Response testPush(PushTestInput input) {
        push.test(input == null || input.endpoint() == null ? "" : input.endpoint());
        return Response.noContent().build();
    }
}
