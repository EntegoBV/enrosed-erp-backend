package be.enrosed.inbox.gmail;

/**
 * A Gmail or Google OAuth call that did not succeed, with a stable code only. The upstream answer is never copied in:
 * it can hold addresses, subjects or token fragments.
 */
public class GmailException extends RuntimeException {
    /**
     * FORBIDDEN = the grant itself is refused (needs a new connection); DENIED = Google refused this one call (a 403
     * about one attachment or label). KEY_MISMATCH = the stored token cannot be decrypted here (another environment or
     * token key): nothing is sent to Google for it.
     */
    public enum Code { AUTH_EXPIRED, FORBIDDEN, DENIED, RATE_LIMITED, UNAVAILABLE, NOT_FOUND, NO_REFRESH_TOKEN, KEY_MISMATCH,
        NOT_CONFIGURED, FAILED }

    private final Code code;
    /** True when Google may have received and acted on the request (a timeout or IO error after sending, a 5xx). */
    private final boolean maybeDelivered;

    public GmailException(Code code) {
        this(code, false);
    }

    public GmailException(Code code, boolean maybeDelivered) {
        super(code.name(), null, false, false);
        this.code = code;
        this.maybeDelivered = maybeDelivered;
    }

    public boolean maybeDelivered() {
        return maybeDelivered;
    }

    public Code code() {
        return code;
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
