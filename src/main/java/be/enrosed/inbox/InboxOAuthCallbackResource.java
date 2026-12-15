package be.enrosed.inbox;

import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;

import java.net.URI;

/**
 * Where Google sends the browser after consent. Public on purpose (Google cannot sign in): it trusts nothing but a
 * valid signed state, needs no session, and always ends with a redirect to the mail app's settings (/mail/instellingen) that says only
 * ok, geweigerd or fout.
 */
@Path("/api/inbox/oauth/google")
@PermitAll
public class InboxOAuthCallbackResource {
    private final InboxMailboxService mailboxes;
    private final InboxConfig config;

    public InboxOAuthCallbackResource(InboxMailboxService mailboxes, InboxConfig config) {
        this.mailboxes = mailboxes;
        this.config = config;
    }

    @io.quarkus.vertx.http.Uncompressed // carries a token or session: never compressed (BREACH)
    @GET
    @Path("/callback")
    public Response callback(@QueryParam("code") String code, @QueryParam("state") String state,
                             @QueryParam("error") String error) {
        String outcome;
        try {
            outcome = mailboxes.callback(code, state, error);
        } catch (RuntimeException failure) {
            outcome = "fout";
        }
        return Response.seeOther(URI.create(config.settingsUrl(outcome)))
                .header("Cache-Control", "no-store")
                .header("Referrer-Policy", "no-referrer")
                .build();
    }
}
