package be.enrosed.shared.security;

import be.enrosed.publicform.ClientIdentityResolver;
import be.enrosed.publicform.PublicFormAction;
import be.enrosed.publicform.PublicFormRateLimitException;
import be.enrosed.publicform.PublicFormRateLimiter;
import be.enrosed.publicform.PublicFormServiceUnavailableException;
import io.quarkus.elytron.security.common.BcryptUtil;
import io.quarkus.security.AuthenticationFailedException;
import io.quarkus.security.identity.AuthenticationRequestContext;
import io.quarkus.security.identity.IdentityProvider;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.security.identity.request.UsernamePasswordAuthenticationRequest;
import io.quarkus.security.runtime.QuarkusSecurityIdentity;
import io.quarkus.vertx.http.runtime.security.HttpSecurityUtils;
import io.smallrye.mutiny.Uni;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;

/**
 * Checks staff sign-in.
 *
 * The configured bcrypt verifier is for password checks only. Session signing
 * requires its own independent deployment secret.
 * Make a new hash with {@code BcryptUtil.bcryptHash("newpassword")}.
 *
 * The fixed staff accounts deliberately share one verifier: this is the
 * owner's requested transitional setup. Their canonical usernames still
 * become distinct principals, so operational actions can name who did them.
 * A shared password is not non-repudiation; separate credentials or OIDC are
 * the next step when stronger attribution or different permissions are needed.
 */
@ApplicationScoped
public class AdminIdentityProvider implements IdentityProvider<UsernamePasswordAuthenticationRequest> {

    public static final String ADMIN_ROLE = "admin";
    public static final String DISPLAY_NAME_ATTRIBUTE = "displayName";

    @ConfigProperty(name = "enrosed.admin.accounts")
    String configuredAccounts;

    @ConfigProperty(name = "enrosed.admin.password-hash")
    String adminPasswordHash;

    static final String PASSWORD_AUTH = "staffPasswordVerified";
    private final AdminSessionTokenService sessionTokens;
    private final Semaphore passwordWorkers = new Semaphore(2);
    @Inject PublicFormRateLimiter limit;
    @Inject ClientIdentityResolver clients;

    public AdminIdentityProvider(AdminSessionTokenService sessionTokens) {
        this.sessionTokens = sessionTokens;
    }

    @Override
    public Class<UsernamePasswordAuthenticationRequest> getRequestType() {
        return UsernamePasswordAuthenticationRequest.class;
    }

    @Override
    public Uni<SecurityIdentity> authenticate(UsernamePasswordAuthenticationRequest request,
                                              AuthenticationRequestContext context) {
        String username = ActorRef.canonicalUsername(request.getUsername());
        ConfiguredAccount matchedAccount = null;

        /* Check every configured username rather than returning at the first
           match. The password check below also always runs, including for an
           unknown username, so the response does not reveal account existence. */
        for (ConfiguredAccount account : parseAccounts(configuredAccounts)) {
            boolean matches = MessageDigest.isEqual(
                    account.username().getBytes(StandardCharsets.UTF_8),
                    username.getBytes(StandardCharsets.UTF_8));
            if (matches) matchedAccount = account;
        }

        char[] supplied = request.getPassword() == null
                ? new char[0] : request.getPassword().getPassword();
        String credential = new String(supplied);
        Arrays.fill(supplied, '\0');
        ConfiguredAccount account = matchedAccount;
        if (sessionTokens.isSessionToken(credential)) {
            return Uni.createFrom().item(() -> identity(account, sessionTokens.verify(username, credential), false));
        }
        RoutingContext routing = HttpSecurityUtils.getRoutingContextAttribute(request);
        String client = clients.resolve(routing == null ? null : routing.request());
        // Both database activity and password hashing belong on a worker, never the HTTP event loop.
        return context.runBlocking(() -> passwordIdentity(username, credential, client, account));
    }

    private SecurityIdentity passwordIdentity(String username, String credential, String client, ConfiguredAccount account) {
        if (!passwordWorkers.tryAcquire()) throw new PublicFormServiceUnavailableException();
        try {
            // The network budget is checked first and also bounds creation of new username buckets.
            limit.checkIp(PublicFormAction.STAFF_LOGIN, client);
            limit.checkKey(PublicFormAction.STAFF_LOGIN, "USERNAME", username, 20);
            return identity(account, BcryptUtil.matches(credential, adminPasswordHash), true);
        } catch (AuthenticationFailedException | PublicFormRateLimitException failure) {
            throw failure;
        } catch (RuntimeException unavailable) {
            throw new PublicFormServiceUnavailableException();
        } finally {
            passwordWorkers.release();
        }
    }

    private SecurityIdentity identity(ConfiguredAccount account, boolean verified, boolean password) {
        if (account == null || !verified) throw new AuthenticationFailedException("Onjuiste aanmeldgegevens");
        return QuarkusSecurityIdentity.builder()
                .setPrincipal(account::username)
                .addAttribute(DISPLAY_NAME_ATTRIBUTE, account.displayName())
                .addAttribute(PASSWORD_AUTH, password)
                .addRole(ADMIN_ROLE)
                .build();
    }

    /* The configured staff usernames, parsed once on first use (the account list is fixed per start). */
    private volatile Set<String> staffUsernames;

    /**
     * Whether this name (any case, surrounding spaces ignored) is a configured staff account.
     * The partner sign-in asks this first and steps aside for staff without touching the
     * database; the partner login screen refuses such a name.
     */
    public boolean isStaffUsername(String username) {
        String canonical = ActorRef.canonicalUsername(username);
        if (canonical.isEmpty()) return false;
        Set<String> known = staffUsernames;
        if (known == null) {
            Set<String> parsed = new HashSet<>();
            for (ConfiguredAccount account : parseAccounts(configuredAccounts)) parsed.add(account.username());
            known = Set.copyOf(parsed);
            staffUsernames = known;
        }
        return known.contains(canonical);
    }

    /** The display name behind a staff username: "emre" reads as Emre; an unknown name comes back as typed. */
    public String displayNameFor(String username) {
        if (username == null || username.isBlank()) return null;
        /* Both spellings: older audit rows say "system", rows stamped through ActorRef.SYSTEM say "systeem". */
        if ("system".equalsIgnoreCase(username) || ActorRef.SYSTEM.username().equalsIgnoreCase(username)) {
            return ActorRef.SYSTEM.displayName();
        }
        try {
            for (ConfiguredAccount account : parseAccounts(configuredAccounts)) {
                if (account.username().equalsIgnoreCase(username)) return account.displayName();
            }
        } catch (RuntimeException ignored) {
            /* Misconfigured accounts are reported at login, not while reading a file list. */
        }
        return username;
    }

    /** Every configured staff account, in configured order (the Inbox offers them to assign a conversation to). */
    public List<ActorRef> staffAccounts() {
        return parseAccounts(configuredAccounts).stream()
                .map(account -> new ActorRef(account.username(), account.displayName())).toList();
    }

    /** Parses {@code username|Display name,username|Display name}. */
    static List<ConfiguredAccount> parseAccounts(String configured) {
        if (configured == null || configured.isBlank()) {
            throw new IllegalStateException("At least one staff account must be configured");
        }
        List<ConfiguredAccount> accounts = new ArrayList<>();
        Set<String> usernames = new HashSet<>();
        for (String item : configured.split(",", -1)) {
            String[] parts = item.strip().split("\\|", 2);
            String username = ActorRef.canonicalUsername(parts.length == 0 ? null : parts[0]);
            String displayName = parts.length < 2 ? "" : parts[1].strip();
            if (!username.matches("[a-z0-9._-]{1,64}")) {
                throw new IllegalStateException("Invalid staff username in enrosed.admin.accounts");
            }
            if (displayName.isBlank() || displayName.length() > 100) {
                throw new IllegalStateException("Invalid staff display name in enrosed.admin.accounts");
            }
            if (!usernames.add(username)) {
                throw new IllegalStateException("Duplicate staff username in enrosed.admin.accounts");
            }
            accounts.add(new ConfiguredAccount(username, displayName));
        }
        return List.copyOf(accounts);
    }

    record ConfiguredAccount(String username, String displayName) {}
}
