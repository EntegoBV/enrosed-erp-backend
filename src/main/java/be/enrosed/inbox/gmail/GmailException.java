package be.enrosed.inbox.gmail;

import java.time.Duration;

/**
 * A Gmail or Google OAuth call that did not succeed, with a stable code only. The upstream answer is never copied in:
 * it can hold addresses, subjects or token fragments. What is kept of it tells which limit was hit and nothing about
 * mail: the HTTP status, Google's one machine word for the refusal and how long it asked to wait.
 */
public class GmailException extends RuntimeException {
    /**
     * FORBIDDEN = the grant itself is refused (needs a new connection); DENIED = Google refused this one call (a 403
     * about one attachment or label). KEY_MISMATCH = the stored token cannot be decrypted here (another environment or
     * token key): nothing is sent to Google for it.
     */
    public enum Code { AUTH_EXPIRED, FORBIDDEN, DENIED, RATE_LIMITED, UNAVAILABLE, NOT_FOUND, NO_REFRESH_TOKEN, KEY_MISMATCH,
        NOT_CONFIGURED, FAILED }

    /**
     * The words kept when a call never reached Google (GmailGate): no slot came free in time, or Google's wait for
     * this mailbox, named in an earlier answer, was not over yet.
     */
    public static final String REASON_BUSY = "busyHere";
    public static final String REASON_PAUSED = "pausedHere";

    private final Code code;
    /** True when Google may have received and acted on the request (a timeout or IO error after sending, a 5xx). */
    private final boolean maybeDelivered;
    /** The HTTP status of Google's answer; 0 when there was none (no connection, a timeout, a failure of our own). */
    private final int status;
    /** Google's machine word for the refusal ("rateLimitExceeded", "userRateLimitExceeded", "backendError"), or null. */
    private final String reason;
    /** How long Google asked to wait before a new try (Retry-After), or null when it did not say. */
    private final Duration retryAfter;

    public GmailException(Code code) {
        this(code, false);
    }

    public GmailException(Code code, boolean maybeDelivered) {
        this(code, maybeDelivered, 0, null, null);
    }

    public GmailException(Code code, boolean maybeDelivered, int status, String reason, Duration retryAfter) {
        super(code.name(), null, false, false);
        this.code = code;
        this.maybeDelivered = maybeDelivered;
        this.status = status;
        this.reason = word(reason);
        this.retryAfter = retryAfter == null || retryAfter.isNegative() ? null : retryAfter;
    }

    public boolean maybeDelivered() {
        return maybeDelivered;
    }

    public Code code() {
        return code;
    }

    public int status() {
        return status;
    }

    public String reason() {
        return reason;
    }

    public Duration retryAfter() {
        return retryAfter;
    }

    /** For the log: the code, the status, the reason word and the wait Google asked for. Never anything of the answer's text. */
    public String describe() {
        StringBuilder text = new StringBuilder(code.name());
        if (status > 0) text.append(", status ").append(status);
        if (reason != null) text.append(", reden ").append(reason);
        if (retryAfter != null) text.append(", Retry-After ").append(retryAfter.toSeconds()).append(" s");
        return text.toString();
    }

    /**
     * Only a short machine word passes (letters, digits and underscore, 48 at most): whatever else stood in that
     * place of the answer is dropped whole, so no sentence and no address can travel along into a log line.
     */
    private static String word(String value) {
        if (value == null) return null;
        String text = value.strip();
        return text.matches("[A-Za-z][A-Za-z0-9_]{0,47}") ? text : null;
    }

    /** One short Dutch sentence for the mailbox status, without upstream text. */
    public String dutch() {
        return switch (code) {
            case AUTH_EXPIRED, NO_REFRESH_TOKEN -> "De koppeling met Google is verlopen. Koppel de mailbox opnieuw.";
            case FORBIDDEN -> "Google gaf geen toegang tot deze mailbox. Koppel de mailbox opnieuw en sta de toegang toe.";
            case KEY_MISMATCH -> "De opgeslagen koppeling hoort bij een andere omgeving of sleutel. Koppel de mailbox hier opnieuw.";
            case DENIED -> "Google weigerde een deel van de mailbox te lezen; de volgende poging volgt vanzelf.";
            case RATE_LIMITED -> "Gmail vroeg om even te wachten; de volgende poging volgt vanzelf.";
            case UNAVAILABLE -> "Gmail was even niet bereikbaar; de volgende poging volgt vanzelf.";
            case NOT_CONFIGURED -> "De Google-koppeling is op de server niet (volledig) ingesteld.";
            case NOT_FOUND, FAILED -> "Synchroniseren is mislukt; de volgende poging volgt vanzelf.";
        };
    }

    /** Whether the mailbox has to be connected again before anything works. */
    public boolean needsReconnect() {
        return code == Code.AUTH_EXPIRED || code == Code.NO_REFRESH_TOKEN || code == Code.FORBIDDEN
                || code == Code.KEY_MISMATCH;
    }

    /** Problems of the whole mailbox (connection, quota, Google down): the tick stops. Anything else is one thread's. */
    public boolean stopsTick() {
        return needsReconnect() || code == Code.RATE_LIMITED || code == Code.UNAVAILABLE || code == Code.NOT_CONFIGURED;
    }
}
