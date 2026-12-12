package be.enrosed.inbox;

import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.configuration.ConfigUtils;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** The inbox settings in one place, with the derived answers (Google configured, redirect URI, demo offered). */
@ApplicationScoped
public class InboxConfig {
    public static final String CALLBACK_PATH = "/api/inbox/oauth/google/callback";
    public static final int MIN_TOKEN_KEY_LENGTH = 32;
    private static final java.util.Set<String> GOOGLE_HOSTS = java.util.Set.of("accounts.google.com",
            "oauth2.googleapis.com", "gmail.googleapis.com", "www.googleapis.com");

    @ConfigProperty(name = "enrosed.inbox.google.client-id") Optional<String> clientId;
    @ConfigProperty(name = "enrosed.inbox.google.client-secret") Optional<String> clientSecret;
    @ConfigProperty(name = "enrosed.inbox.token-key") Optional<String> tokenKey;
    @ConfigProperty(name = "enrosed.inbox.google.redirect-uri") Optional<String> redirectUri;
    @ConfigProperty(name = "enrosed.inbox.google.auth-uri") String authUri;
    @ConfigProperty(name = "enrosed.inbox.google.token-uri") String tokenUri;
    @ConfigProperty(name = "enrosed.inbox.google.revoke-uri") String revokeUri;
    @ConfigProperty(name = "enrosed.inbox.google.api-base") String apiBase;
    @ConfigProperty(name = "enrosed.inbox.own-domains") Optional<String> ownDomains;
    @ConfigProperty(name = "enrosed.inbox.backfill-days", defaultValue = "180") int backfillDays;
    @ConfigProperty(name = "enrosed.inbox.demo", defaultValue = "auto") String demo;
    @ConfigProperty(name = "enrosed.inbox.sync.enabled", defaultValue = "true") boolean syncEnabled;
    @ConfigProperty(name = "enrosed.inbox.gmail.max-concurrent", defaultValue = "3") int gmailMaxConcurrent;
    @ConfigProperty(name = "enrosed.inbox.gmail.tick-pause-ms", defaultValue = "40") int gmailTickPauseMs;
    @ConfigProperty(name = "enrosed.inbox.gmail.send-as-refresh-hours", defaultValue = "12") int sendAsRefreshHours;
    @ConfigProperty(name = "quarkus.http.port", defaultValue = "8080") int httpPort;
    @ConfigProperty(name = "enrosed.portal.base-url") String portalBaseUrl;
    /* Round 9 switches (be-build.md section 11); the defaults are those of a variable that is absent. */
    @ConfigProperty(name = "enrosed.inbox.clean.enabled", defaultValue = "true") boolean cleanEnabled;
    @ConfigProperty(name = "enrosed.inbox.clean.backfill", defaultValue = "true") boolean cleanBackfill;
    @ConfigProperty(name = "enrosed.inbox.clean.backfill-batch", defaultValue = "200") int cleanBackfillBatch;
    @ConfigProperty(name = "enrosed.inbox.outbox.enabled", defaultValue = "true") boolean outboxEnabled;
    @ConfigProperty(name = "enrosed.inbox.outbox.max-late-minutes", defaultValue = "15") int outboxMaxLateMinutes;
    @ConfigProperty(name = "enrosed.inbox.outbox.stale-seconds", defaultValue = "180") int outboxStaleSeconds;
    @ConfigProperty(name = "enrosed.inbox.thumbs.enabled", defaultValue = "true") boolean thumbsEnabled;
    @ConfigProperty(name = "enrosed.inbox.legs.enabled", defaultValue = "false") boolean legsEnabled;
    @ConfigProperty(name = "enrosed.inbox.legs.refile", defaultValue = "false") boolean legsRefile;
    @ConfigProperty(name = "enrosed.inbox.legs.refile-batch", defaultValue = "100") int legsRefileBatch;

    public String clientId() {
        return clientId.map(String::strip).orElse("");
    }

    public String clientSecret() {
        return clientSecret.map(String::strip).orElse("");
    }

    /** The raw key string; only InboxCrypto derives keys from it. */
    String tokenKey() {
        return tokenKey.map(String::strip).orElse("");
    }

    public boolean tokenKeyPresent() {
        return tokenKey().length() >= MIN_TOKEN_KEY_LENGTH;
    }

    /** Client id, secret and a long enough token key, and endpoints that pass the https rule. */
    public boolean googleConfigured() {
        return !clientId().isEmpty() && !clientSecret().isEmpty() && tokenKeyPresent()
                && safeEndpoint(authUri) && safeEndpoint(tokenUri) && safeEndpoint(revokeUri) && safeEndpoint(apiBase);
    }

    public String authUri() { return checked(authUri); }
    public String tokenUri() { return checked(tokenUri); }
    public String revokeUri() { return checked(revokeUri); }

    /** Without a trailing slash, so paths can be appended. */
    public String apiBase() {
        String base = checked(apiBase);
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    public String redirectUri() {
        String configured = redirectUri.map(String::strip).orElse("");
        if (!configured.isEmpty()) return configured;
        String railway = System.getenv("RAILWAY_PUBLIC_DOMAIN");
        if (railway != null && !railway.isBlank()) return "https://" + railway.strip() + CALLBACK_PATH;
        return "http://localhost:" + httpPort + CALLBACK_PATH;
    }

    public List<String> ownDomains() {
        return Arrays.stream(ownDomains.orElse("").split(","))
                .map(value -> value.strip().toLowerCase(Locale.ROOT)).filter(value -> !value.isEmpty()).toList();
    }

    public int backfillDays() {
        return Math.max(1, Math.min(backfillDays, 3650));
    }

    public boolean syncEnabled() {
        return syncEnabled;
    }

    /**
     * How many calls to Google may run at the same time for one mailbox, the sync and the screens together. Google
     * answers 429 "too many concurrent requests for user" well below its quota, so this stays small.
     */
    public int gmailMaxConcurrent() {
        return Math.max(1, Math.min(gmailMaxConcurrent, 10));
    }

    /** The breath between two conversation reads of one sync tick, so a tick is no burst and a screen gets in between. */
    public long gmailTickPauseMs() {
        return Math.max(0, Math.min(gmailTickPauseMs, 2000));
    }

    /** How old the stored "send mail as" list of a mailbox may get before a sync tick reads it again. */
    public Duration sendAsRefresh() {
        return Duration.ofHours(Math.max(1, Math.min(sendAsRefreshHours, 720)));
    }

    /* ---- round 9 (be-build.md section 11) ---- */

    /** New bodies go through MailChain; false: the two detectors of before, byte for byte (INBOX_CLEAN_ENABLED). */
    public boolean cleanEnabled() {
        return cleanEnabled;
    }

    /**
     * The pass that splits stored bodies again runs (INBOX_CLEAN_BACKFILL; on by default since the release; false stops
     * it where it is).
     */
    public boolean cleanBackfill() {
        return cleanBackfill;
    }

    /** Rows the clean pass takes a minute (INBOX_CLEAN_BACKFILL_BATCH), 1 to 2,000. */
    public int cleanBackfillBatch() {
        return Math.max(1, Math.min(cleanBackfillBatch, 2_000));
    }

    /** New outbox items are accepted (INBOX_OUTBOX_ENABLED); off, the worker still finishes what waits. */
    public boolean outboxEnabled() {
        return outboxEnabled;
    }

    /** A held mail more than this past its time is not sent, but FAILED with EXPIRED (INBOX_OUTBOX_MAX_LATE_MINUTES), 0 to 1,440. */
    public Duration outboxMaxLate() {
        return Duration.ofMinutes(Math.max(0, Math.min(outboxMaxLateMinutes, 1_440)));
    }

    /**
     * How long after its Gmail call began an item without an outcome becomes MAYBE_SENT (INBOX_OUTBOX_STALE_SECONDS),
     * 10 s to a day. Never set it under the 120 s the call itself may take, except in a local check: an item would read
     * "Mogelijk toch vertrokken" while its call still runs (it is never sent a second time either way).
     */
    public Duration outboxStale() {
        return Duration.ofSeconds(Math.max(10, Math.min(outboxStaleSeconds, 86_400)));
    }

    /** Thumbnails are made (INBOX_THUMBS_ENABLED). */
    public boolean thumbsEnabled() {
        return thumbsEnabled;
    }

    /** Filing per correspondent for mail stored from now on (INBOX_LEGS_ENABLED; off until Emre says so). */
    public boolean legsEnabled() {
        return legsEnabled;
    }

    /** The pass that makes stored conversations agree with legsEnabled() runs (INBOX_LEGS_REFILE). */
    public boolean legsRefile() {
        return legsRefile;
    }

    /** Conversations the refile pass takes a minute (INBOX_LEGS_REFILE_BATCH), 1 to 1,000. */
    public int legsRefileBatch() {
        return Math.max(1, Math.min(legsRefileBatch, 1_000));
    }

    /**
     * true / false as set; auto = the dev profile only. Railway's test environment no longer offers it by itself
     * (2026-12-07, Emre: "Doe die test email weg"): real mail and made-up mail never sit side by side.
     */
    public boolean demoAvailable() {
        String value = demo == null ? "auto" : demo.strip().toLowerCase(Locale.ROOT);
        if ("true".equals(value)) return true;
        if (!"auto".equals(value)) return false;
        return devProfile();
    }

    /** Where the OAuth callback sends the browser back to: the mail app's settings (/mail/instellingen) with the outcome. */
    public String settingsUrl(String outcome) {
        String base = portalBaseUrl == null ? "" : portalBaseUrl.strip();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + "/mail/instellingen?koppeling=" + outcome;
    }

    static boolean devProfile() {
        return LaunchMode.current() == LaunchMode.DEVELOPMENT || ConfigUtils.getProfiles().contains("dev");
    }

    private static String checked(String value) {
        if (!safeEndpoint(value)) throw new GmailConfigurationException();
        return value.strip();
    }

    /** https, or plain http to this machine only (a local stand-in for Google in a manual check). */
    static boolean safeEndpoint(String value) {
        if (value == null || value.isBlank()) return false;
        try {
            URI uri = URI.create(value.strip());
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null) return false;
            String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
            boolean local = "localhost".equals(host) || "127.0.0.1".equals(host);
            if (local) return "https".equals(uri.getScheme()) || "http".equals(uri.getScheme());
            if (!"https".equals(uri.getScheme())) return false;
            /* Outside the dev profile only Google's own hosts: an override can never send tokens elsewhere. */
            return GOOGLE_HOSTS.contains(host) || devProfile();
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    /** A Google endpoint broke the https rule; reported as "not configured", never with the value. */
    public static class GmailConfigurationException extends RuntimeException {
        GmailConfigurationException() {
            super("INVALID_CONFIGURATION", null, false, false);
        }
    }
}
