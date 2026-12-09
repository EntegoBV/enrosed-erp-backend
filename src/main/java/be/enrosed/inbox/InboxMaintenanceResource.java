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

/**
 * Round 9 (be-build.md 12): calls for staff that no client uses. The clean pass by hand and its dry run, which answers
 * numbers only, never text (be-legs adds the refile pass here).
 */
@Path("/api/inbox/maintenance")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class InboxMaintenanceResource {
    private static final int DEFAULT_DRY = 20;
    private static final int MAX_LIMIT = 10_000;

    private final InboxCleanBackfill clean;

    public InboxMaintenanceResource(InboxCleanBackfill clean) {
        this.clean = clean;
    }

    /** limit: how many stored bodies to split again now (default: one batch of INBOX_CLEAN_BACKFILL_BATCH). */
    public record CleanInput(Integer limit) {}

    /** The newest dry (at most 200) stored bodies the clean pass would split again, split without writing: numbers only. */
    @GET
    @Path("/clean")
    public InboxCleanBackfill.DryRun dry(@QueryParam("dry") Integer dry) {
        return clean.dry(dry == null ? DEFAULT_DRY : dry);
    }

    /** The clean pass by hand, whatever INBOX_CLEAN_BACKFILL says (not with INBOX_CLEAN_ENABLED=false: 409). */
    @POST
    @Path("/clean")
    public InboxCleanBackfill.Done clean(CleanInput input) {
        int limit = input == null || input.limit() == null ? 200 : Math.max(1, Math.min(input.limit(), MAX_LIMIT));
        return clean.run(limit);
    }
}
