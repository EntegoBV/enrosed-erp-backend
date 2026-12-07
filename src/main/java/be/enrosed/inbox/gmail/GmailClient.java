package be.enrosed.inbox.gmail;

import be.enrosed.inbox.InboxConfig;
import be.enrosed.inbox.InboxCrypto;
import be.enrosed.inbox.InboxMailboxEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * The Gmail REST API and Google's OAuth endpoints over plain HTTP. Access tokens live only in this object's memory
 * (until a minute before they expire); refresh tokens arrive encrypted from the mailbox row and are decrypted only
 * for the token call. Nothing here logs: not the tokens, not the answers, not the addresses.
 */
@ApplicationScoped
public class GmailClient {
    public static final String SCOPE = "https://www.googleapis.com/auth/gmail.modify";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(120);

    private record CachedToken(String value, Instant validUntil) {}

    public record Tokens(String accessToken, long expiresInSeconds, String refreshToken) {}

    private final InboxConfig config;
    private final InboxCrypto crypto;
    private final ObjectMapper json;
    private final HttpClient http;
    private final Map<Long, CachedToken> accessTokens = new ConcurrentHashMap<>();

    public GmailClient(InboxConfig config, InboxCrypto crypto, ObjectMapper json) {
        this.config = config;
        this.crypto = crypto;
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** The Google consent page for one staff member; state carries who asked. */
    public String authorisationUrl(String state) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("client_id", config.clientId());
        query.put("redirect_uri", config.redirectUri());
        query.put("response_type", "code");
        query.put("scope", SCOPE);
        query.put("access_type", "offline");
        query.put("prompt", "consent");
        query.put("include_granted_scopes", "true");
        query.put("state", state);
        String base = config.authUri();
        return base + (base.contains("?") ? "&" : "?") + form(query);
    }

    public Tokens exchangeCode(String code) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("client_id", config.clientId());
        form.put("client_secret", config.clientSecret());
        form.put("redirect_uri", config.redirectUri());
        JsonNode answer = tokenCall(form);
        String access = text(answer, "access_token");
        if (access == null) throw new GmailException(GmailException.Code.FAILED);
        return new Tokens(access, answer.path("expires_in").asLong(3600), text(answer, "refresh_token"));
    }

    public void remember(long mailboxId, Tokens tokens) {
        accessTokens.put(mailboxId, new CachedToken(tokens.accessToken(),
                Instant.now().plusSeconds(Math.max(0, tokens.expiresInSeconds() - 60))));
    }

    public void forget(long mailboxId) {
        accessTokens.remove(mailboxId);
    }

    /** Best effort: Google forgets the grant. Never throws. */
    public void revoke(String refreshTokenEnc) {
        try {
            if (refreshTokenEnc == null || !config.googleConfigured()) return;
            String token = crypto.decrypt(refreshTokenEnc);
            HttpRequest request = HttpRequest.newBuilder(URI.create(config.revokeUri())).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form(Map.of("token", token)))).build();
            http.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (IOException | RuntimeException ignored) {
            /* The rows go regardless; a grant Google still holds can be removed in the Google account. */
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private String accessToken(InboxMailboxEntity mailbox, boolean fresh) {
        CachedToken cached = accessTokens.get(mailbox.id);
        if (!fresh && cached != null && Instant.now().isBefore(cached.validUntil())) return cached.value();
        if (!config.googleConfigured()) throw new GmailException(GmailException.Code.NOT_CONFIGURED);
        if (mailbox.refreshTokenEnc == null) throw new GmailException(GmailException.Code.NO_REFRESH_TOKEN);
        String refreshToken;
        try {
            refreshToken = crypto.decrypt(mailbox.refreshTokenEnc);
        } catch (InboxCrypto.CryptoFailure unreadable) {
            /* Another token key or environment than the one it was stored with: only a new connection helps. */
            throw new GmailException(GmailException.Code.KEY_MISMATCH);
        }
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", refreshToken);
        form.put("client_id", config.clientId());
        form.put("client_secret", config.clientSecret());
        JsonNode answer = tokenCall(form);
        String access = text(answer, "access_token");
        if (access == null) throw new GmailException(GmailException.Code.FAILED);
        remember(mailbox.id, new Tokens(access, answer.path("expires_in").asLong(3600), null));
        return access;
    }

    private JsonNode tokenCall(Map<String, String> form) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(config.tokenUri())).timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(form(form))).build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            JsonNode answer = parse(response.body());
            int status = response.statusCode();
            if (status >= 200 && status < 300 && answer != null) return answer;
            String error = answer == null ? "" : answer.path("error").asText("");
            if ("invalid_grant".equals(error)) throw new GmailException(GmailException.Code.AUTH_EXPIRED);
            if ("invalid_client".equals(error) || "unauthorized_client".equals(error)) {
                throw new GmailException(GmailException.Code.NOT_CONFIGURED);
            }
            throw new GmailException(status >= 500 ? GmailException.Code.UNAVAILABLE : GmailException.Code.FAILED);
        } catch (IOException unreachable) {
            throw new GmailException(GmailException.Code.UNAVAILABLE);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new GmailException(GmailException.Code.UNAVAILABLE);
        } catch (InboxConfig.GmailConfigurationException | IllegalArgumentException invalid) {
            throw new GmailException(GmailException.Code.NOT_CONFIGURED);
        }
    }

    /** GET with a token that was just handed out (the callback, before the mailbox row exists). */
    public JsonNode getWithToken(String accessToken, String pathAndQuery) {
        return execute(token -> HttpRequest.newBuilder(uri(pathAndQuery)).timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + token).header("Accept", "application/json").GET().build(),
                accessToken, null);
    }

    public JsonNode get(InboxMailboxEntity mailbox, String pathAndQuery) {
        return withMailbox(mailbox, token -> HttpRequest.newBuilder(uri(pathAndQuery)).timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + token).header("Accept", "application/json").GET().build());
    }

    public JsonNode postJson(InboxMailboxEntity mailbox, String path, Object body, Duration timeout) {
        byte[] bytes;
        try {
            bytes = json.writeValueAsBytes(body);
        } catch (IOException impossible) {
            throw new GmailException(GmailException.Code.FAILED);
        }
        return withMailbox(mailbox, token -> HttpRequest.newBuilder(uri(path)).timeout(timeout == null ? REQUEST_TIMEOUT : timeout)
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json; charset=UTF-8")
                .header("Accept", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build());
    }

    public JsonNode postBytes(InboxMailboxEntity mailbox, String path, String contentType, byte[] body) {
        return withMailbox(mailbox, token -> HttpRequest.newBuilder(uri(path)).timeout(SEND_TIMEOUT)
                .header("Authorization", "Bearer " + token).header("Content-Type", contentType)
                .header("Accept", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build());
    }

    /** One call; on 401 the access token is refreshed once and the call repeated. */
    private JsonNode withMailbox(InboxMailboxEntity mailbox, Function<String, HttpRequest> request) {
        String token = accessToken(mailbox, false);
        return execute(request, token, () -> accessToken(mailbox, true));
    }

    private JsonNode execute(Function<String, HttpRequest> request, String token, java.util.function.Supplier<String> refresh) {
        try {
            HttpResponse<byte[]> response = http.send(request.apply(token), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 401 && refresh != null) {
                response = http.send(request.apply(refresh.get()), HttpResponse.BodyHandlers.ofByteArray());
            }
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                JsonNode answer = parse(response.body());
                if (answer == null) throw new GmailException(GmailException.Code.FAILED, true);
                return answer;
            }
            throw new GmailException(codeFor(status, response.body()), status >= 500);
        } catch (java.net.ConnectException | java.net.http.HttpConnectTimeoutException notConnected) {
            /* Nothing reached Google. */
            throw new GmailException(GmailException.Code.UNAVAILABLE, false);
        } catch (IOException unreachable) {
            /* A timeout or a broken connection after the request went out: Google may have acted on it. */
            throw new GmailException(GmailException.Code.UNAVAILABLE, true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new GmailException(GmailException.Code.UNAVAILABLE, true);
        } catch (InboxConfig.GmailConfigurationException | IllegalArgumentException invalid) {
            throw new GmailException(GmailException.Code.NOT_CONFIGURED);
        }
    }

    private GmailException.Code codeFor(int status, byte[] body) {
        if (status == 401) return GmailException.Code.AUTH_EXPIRED;
        if (status == 404) return GmailException.Code.NOT_FOUND;
        if (status == 429) return GmailException.Code.RATE_LIMITED;
        if (status >= 500) return GmailException.Code.UNAVAILABLE;
        if (status == 403) {
            /* Only the machine-readable reason is looked at, never kept. */
            JsonNode answer = parse(body);
            String reasons = answer == null ? "" : answer.path("error").toString();
            if (reasons.contains("rateLimitExceeded") || reasons.contains("userRateLimitExceeded")
                    || reasons.contains("RESOURCE_EXHAUSTED") || reasons.contains("quotaExceeded")) {
                return GmailException.Code.RATE_LIMITED;
            }
            /* Only a refusal of the grant itself needs a new connection; anything else refused this one call. */
            if (reasons.contains("insufficientPermissions") || reasons.contains("authError")
                    || reasons.contains("ACCESS_TOKEN_SCOPE_INSUFFICIENT")) {
                return GmailException.Code.FORBIDDEN;
            }
            return GmailException.Code.DENIED;
        }
        return GmailException.Code.FAILED;
    }

    private URI uri(String pathAndQuery) {
        return URI.create(config.apiBase() + pathAndQuery);
    }

    private JsonNode parse(byte[] body) {
        if (body == null || body.length == 0) return json.createObjectNode();
        try {
            return json.readTree(body);
        } catch (IOException unreadable) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() || value.asText().isBlank() ? null : value.asText();
    }

    public static String form(Map<String, String> values) {
        StringJoiner joined = new StringJoiner("&");
        values.forEach((key, value) -> joined.add(enc(key) + "=" + enc(value == null ? "" : value)));
        return joined.toString();
    }

    public static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
