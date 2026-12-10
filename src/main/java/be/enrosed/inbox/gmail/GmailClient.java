package be.enrosed.inbox.gmail;

import be.enrosed.inbox.InboxConfig;
import be.enrosed.inbox.InboxCrypto;
import be.enrosed.inbox.InboxMailboxEntity;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Gmail REST API and Google's OAuth endpoints over plain HTTP. Access tokens live only in this object's memory
 * (until a minute before they expire); refresh tokens arrive encrypted from the mailbox row and are decrypted only
 * for the token call. The only thing logged here is a call that is tried again, by code, status and Google's reason
 * word: never tokens, answers or addresses.
 *
 * Google's limits (round 7): every call of a mailbox passes its gate (GmailGate: a few at the same time, the sync and
 * the screens together). A call that may be repeated without harm (a GET, the labels of a thread) is tried again when
 * Google asks to wait (429, a 403 about a limit) or stumbles (5xx, a broken connection): after the time Google names,
 * else after 1, 2 and 4 seconds. A send is never tried again: it may have left.
 *
 * Gmail's answers are read with a mapper of this class (forGmail): a file travels in them as one base64url string, which
 * the application's own mapper refuses above Jackson's 20,000,000 characters (a file over about 15 MB could not be
 * downloaded, forwarded or given a thumbnail). The application's mapper, the one of the REST answers, keeps its limits.
 */
@ApplicationScoped
public class GmailClient {
    private static final Logger LOG = Logger.getLogger(GmailClient.class);
    public static final String SCOPE = "https://www.googleapis.com/auth/gmail.modify";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(120);
    /** Added to every wait, so calls that were refused together do not come back together. */
    private static final long JITTER_MILLIS = 250;
    private static final Duration LONGEST_ASKED = Duration.ofDays(1);
    /** Gmail sometimes names the moment in the sentence of its answer instead of in a Retry-After header. */
    private static final Pattern RETRY_AT = Pattern.compile(
            "Retry after (\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?Z)");
    /**
     * The longest string a Gmail answer may hold: the base64url of a file of about 28 MB (Gmail sends at most 25 MB of
     * files in one mail; a received mail may be up to 50 MB, and a single file over 28 MB in one still cannot be read).
     */
    static final int MAX_STRING_CHARS = 40_000_000;

    /** Who waits for the answer: the sync job, which has time, or a person looking at a screen, who has not. */
    public enum Caller { TICK, PERSON }

    /**
     * How long a call may wait. retries: tries after the first; longestWait: a longer wait than this between two
     * tries is not sat out (the call fails and its caller decides); inAll: counted from the start of the call, after
     * this it waits for nothing any more, neither in line at the gate nor for a new try. So a person's call begins no
     * wait that would end later than six seconds after it started.
     */
    private record Patience(int retries, Duration longestWait, Duration inAll) {
        static final Patience TICK = new Patience(3, Duration.ofSeconds(20), Duration.ofSeconds(60));
        static final Patience PERSON = new Patience(2, Duration.ofSeconds(4), Duration.ofSeconds(6));
        /** A send: one try, and only the line at the gate to wait in. */
        static final Patience ONCE = new Patience(0, Duration.ZERO, Duration.ofSeconds(15));

        static Patience of(Caller caller) {
            return caller == Caller.TICK ? TICK : PERSON;
        }
    }

    /** One try: the answer, or the failure and whether trying again can help. */
    private record Attempt(JsonNode answer, GmailException failure, boolean again) {}

    private record CachedToken(String value, Instant validUntil) {}

    public record Tokens(String accessToken, long expiresInSeconds, String refreshToken) {}

    private final InboxConfig config;
    private final InboxCrypto crypto;
    private final ObjectMapper json;
    private final HttpClient http;
    private final GmailGate gate;
    private final Map<Long, CachedToken> accessTokens = new ConcurrentHashMap<>();

    public GmailClient(InboxConfig config, InboxCrypto crypto, ObjectMapper json) {
        this.config = config;
        this.crypto = crypto;
        this.json = forGmail(json);
        this.gate = new GmailGate(config.gmailMaxConcurrent());
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /**
     * The mapper for Gmail's answers: a copy of the application's (the same settings and modules), with strings of up to
     * MAX_STRING_CHARS. A copy has a factory of its own, so the application's mapper keeps Jackson's limits.
     */
    static ObjectMapper forGmail(ObjectMapper shared) {
        ObjectMapper own = shared.copy();
        JsonFactory factory = own.getFactory();
        factory.setStreamReadConstraints(factory.streamReadConstraints().rebuild().maxStringLength(MAX_STRING_CHARS).build());
        return own;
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
            throw new GmailException(status >= 500 ? GmailException.Code.UNAVAILABLE : GmailException.Code.FAILED,
                    false, status, null, null);
        } catch (IOException unreachable) {
            throw new GmailException(GmailException.Code.UNAVAILABLE);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new GmailException(GmailException.Code.UNAVAILABLE);
        } catch (InboxConfig.GmailConfigurationException | IllegalArgumentException invalid) {
            throw new GmailException(GmailException.Code.NOT_CONFIGURED);
        }
    }

    /** GET with a token that was just handed out (the callback, before the mailbox row exists, so without a gate). */
    public JsonNode getWithToken(String accessToken, String pathAndQuery) {
        return execute(null, token -> get(token, pathAndQuery), () -> accessToken, null, Patience.PERSON);
    }

    public JsonNode get(InboxMailboxEntity mailbox, String pathAndQuery, Caller caller) {
        return call(mailbox, token -> get(token, pathAndQuery), Patience.of(caller));
    }

    /** A POST that changes nothing when it is done twice (the labels of a thread): tried again like a GET. */
    public JsonNode postRepeatable(InboxMailboxEntity mailbox, String path, Object body, Caller caller) {
        byte[] bytes = bytes(body);
        return call(mailbox, token -> post(token, path, "application/json; charset=UTF-8", bytes, REQUEST_TIMEOUT),
                Patience.of(caller));
    }

    /** A POST that must happen at most once (a send): one try, whatever Google answers. */
    public JsonNode postOnce(InboxMailboxEntity mailbox, String path, Object body) {
        byte[] bytes = bytes(body);
        return call(mailbox, token -> post(token, path, "application/json; charset=UTF-8", bytes, SEND_TIMEOUT),
                Patience.ONCE);
    }

    /** As postOnce, with a body that is no JSON (the upload endpoint of a large send). */
    public JsonNode postOnce(InboxMailboxEntity mailbox, String path, String contentType, byte[] body) {
        return call(mailbox, token -> post(token, path, contentType, body, SEND_TIMEOUT), Patience.ONCE);
    }

    private HttpRequest get(String token, String pathAndQuery) {
        return HttpRequest.newBuilder(uri(pathAndQuery)).timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + token).header("Accept", "application/json").GET().build();
    }

    private HttpRequest post(String token, String path, String contentType, byte[] body, Duration timeout) {
        return HttpRequest.newBuilder(uri(path)).timeout(timeout)
                .header("Authorization", "Bearer " + token).header("Content-Type", contentType)
                .header("Accept", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
    }

    private byte[] bytes(Object body) {
        try {
            return json.writeValueAsBytes(body);
        } catch (IOException impossible) {
            throw new GmailException(GmailException.Code.FAILED);
        }
    }

    private JsonNode call(InboxMailboxEntity mailbox, Function<String, HttpRequest> request, Patience patience) {
        return execute(mailbox.id, request, () -> accessToken(mailbox, false), () -> accessToken(mailbox, true), patience);
    }

    /** The call, and the tries after it when it may be repeated and Google asked to wait or stumbled. */
    private JsonNode execute(Long mailboxId, Function<String, HttpRequest> request, Supplier<String> token,
                             Supplier<String> fresh, Patience patience) {
        long deadline = System.nanoTime() + patience.inAll().toNanos();
        /* What a read or a label change meets says how the mailbox is doing, and such a call holds back when Google
           asked the mailbox to wait. A send is apart: Gmail limits sending separately, so a refused send never makes
           the reads hold back, and a send is never refused here because a read was asked to wait. */
        boolean repeatable = patience != Patience.ONCE;
        boolean telling = mailboxId != null && repeatable;
        /* A call of this mailbox gave up on Google a moment ago: a person's call is tried once, not again and again. */
        boolean once = patience == Patience.PERSON && mailboxId != null && gate.refusedLately(mailboxId);
        for (int tries = 1; ; tries++) {
            Attempt attempt = attempt(mailboxId, request, token, fresh, deadline, repeatable);
            if (attempt.answer() != null) return attempt.answer();
            GmailException failure = attempt.failure();
            /* Google named a wait: the other calls of this mailbox hold back as well. */
            if (telling) gate.quiet(mailboxId, failure.retryAfter());
            if (!attempt.again()) throw failure;
            long wait = failure.retryAfter() != null ? failure.retryAfter().toMillis() : 1000L << (tries - 1);
            boolean givesUp = once || tries > patience.retries() || wait > patience.longestWait().toMillis();
            if (!givesUp) {
                wait += ThreadLocalRandom.current().nextLong(JITTER_MILLIS);
                givesUp = TimeUnit.MILLISECONDS.toNanos(wait) > deadline - System.nanoTime();
            }
            if (givesUp) {
                if (telling) gate.refused(mailboxId);
                throw failure;
            }
            LOG.infof("Inbox: Gmail-aanroep voor mailbox %s nog eens over %d ms (%s; poging %d)",
                    mailboxId == null ? "-" : mailboxId.toString(), wait, failure.describe(), tries);
            try {
                Thread.sleep(wait);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw failure;
            }
        }
    }

    /** One try, with a slot of the mailbox's gate for as long as Google takes; on 401 the access token is refreshed once. */
    private Attempt attempt(Long mailboxId, Function<String, HttpRequest> request, Supplier<String> token,
                            Supplier<String> fresh, long deadline, boolean repeatable) {
        String bearer = token.get();
        GmailGate.Slot slot = null;
        boolean out = false;
        try {
            if (mailboxId != null) slot = gate.enter(mailboxId, deadline - System.nanoTime(), repeatable);
            out = true;
            HttpResponse<byte[]> response = http.send(request.apply(bearer), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 401 && fresh != null) {
                response = http.send(request.apply(fresh.get()), HttpResponse.BodyHandlers.ofByteArray());
            }
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                if (mailboxId != null) gate.answered(mailboxId);
                JsonNode answer = parse(response.body());
                if (answer != null) return new Attempt(answer, null, false);
                return new Attempt(null, new GmailException(GmailException.Code.FAILED, true, status, null, null), false);
            }
            GmailException failure = failure(response);
            return new Attempt(null, failure, failure.code() == GmailException.Code.RATE_LIMITED || status >= 500);
        } catch (java.net.ConnectException | java.net.http.HttpConnectTimeoutException notConnected) {
            /* Nothing reached Google. */
            return new Attempt(null, new GmailException(GmailException.Code.UNAVAILABLE, false), true);
        } catch (java.net.http.HttpTimeoutException silent) {
            /* No answer in time: Google may have acted on it, and asking again at once would only double the wait. */
            return new Attempt(null, new GmailException(GmailException.Code.UNAVAILABLE, true), false);
        } catch (IOException unreachable) {
            /* A broken connection after the request went out: Google may have acted on it. */
            return new Attempt(null, new GmailException(GmailException.Code.UNAVAILABLE, true), true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Attempt(null, new GmailException(GmailException.Code.UNAVAILABLE, out), false);
        } catch (InboxConfig.GmailConfigurationException | IllegalArgumentException invalid) {
            return new Attempt(null, new GmailException(GmailException.Code.NOT_CONFIGURED), false);
        } finally {
            if (slot != null) slot.leave();
        }
    }

    /** What Google's refusal comes down to: a code, and of the answer only the status, one reason word and the wait. */
    private GmailException failure(HttpResponse<byte[]> response) {
        int status = response.statusCode();
        JsonNode answer = parse(response.body());
        JsonNode error = answer == null ? MissingNode.getInstance() : answer.path("error");
        Duration wait = retryAfter(response.headers().firstValue("Retry-After").orElse(null),
                error.path("message").asText(""), Instant.now());
        return new GmailException(codeFor(status, error), status >= 500, status, reason(error), wait);
    }

    private static GmailException.Code codeFor(int status, JsonNode error) {
        if (status == 401) return GmailException.Code.AUTH_EXPIRED;
        if (status == 404) return GmailException.Code.NOT_FOUND;
        if (status == 429) return GmailException.Code.RATE_LIMITED;
        if (status >= 500) return GmailException.Code.UNAVAILABLE;
        if (status == 403) {
            /* The error object is only searched for Google's machine words; nothing of it is kept. */
            String words = error.toString().toLowerCase(Locale.ROOT);
            if (words.contains("limitexceeded") || words.contains("limit_exceeded") || words.contains("quotaexceeded")
                    || words.contains("quota_exceeded") || words.contains("resource_exhausted")) {
                return GmailException.Code.RATE_LIMITED;
            }
            /* Only a refusal of the grant itself needs a new connection; anything else refused this one call. */
            if (words.contains("insufficientpermissions") || words.contains("autherror")
                    || words.contains("access_token_scope_insufficient")) {
                return GmailException.Code.FORBIDDEN;
            }
            return GmailException.Code.DENIED;
        }
        return GmailException.Code.FAILED;
    }

    /** Google's machine word for a refusal, in the three places its answers carry one. */
    private static String reason(JsonNode error) {
        String reason = text(error.path("errors").path(0), "reason");
        for (JsonNode detail : error.path("details")) {
            if (reason == null) reason = text(detail, "reason");
        }
        return reason != null ? reason : text(error, "status");
    }

    /**
     * How long Google asks to wait: the Retry-After header (seconds, or a date), else the moment its sentence names
     * ("... Retry after 2026-12-07T21:38:53.011Z"). Only that moment is read from the sentence. Null when it says nothing.
     */
    static Duration retryAfter(String header, String message, Instant now) {
        Duration asked = null;
        try {
            if (header != null && header.strip().matches("\\d{1,9}")) {
                asked = Duration.ofSeconds(Long.parseLong(header.strip()));
            } else if (header != null && !header.isBlank()) {
                asked = Duration.between(now,
                        ZonedDateTime.parse(header.strip(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
            }
        } catch (DateTimeException unreadable) {
            asked = null;
        }
        if (asked == null && message != null) {
            Matcher moment = RETRY_AT.matcher(message);
            try {
                if (moment.find()) asked = Duration.between(now, Instant.parse(moment.group(1)));
            } catch (DateTimeException unreadable) {
                asked = null;
            }
        }
        if (asked == null) return null;
        if (asked.isNegative()) return Duration.ZERO;
        return asked.compareTo(LONGEST_ASKED) > 0 ? LONGEST_ASKED : asked;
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
