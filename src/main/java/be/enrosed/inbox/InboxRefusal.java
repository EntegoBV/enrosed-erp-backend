package be.enrosed.inbox;

import be.enrosed.shared.BusinessRuleException;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Round 9 (be-build.md 4.1 B5, be-contract.md 9): a refusal of the mail app with a machine code. InboxRefusalMapper
 * answers it as {status, code, message, timestamp, ...extra}: the shape of every 409 before round 9 with one more
 * field, so a client that reads only "message" keeps working. status is 409 or 404; code one of InboxCodes; message
 * the Dutch sentence for the user; extra rides along where the contract says so (the item on TOO_LATE).
 * It is a BusinessRuleException, so code that catches those still catches it; JAX-RS takes the mapper of the nearest
 * class, so the shared BusinessRuleMapper never sees one.
 */
public class InboxRefusal extends BusinessRuleException {
    private static final Set<String> OWN_FIELDS = Set.of("status", "code", "message", "timestamp");

    private final int status;
    private final String code;
    private final Map<String, Object> extra;

    /** A 409 with this code and sentence. */
    public InboxRefusal(String code, String message) {
        this(409, code, message, Map.of());
    }

    /** status 409, 404 or (UX round 3) 410; anything else is a programming error. */
    public InboxRefusal(int status, String code, String message) {
        this(status, code, message, Map.of());
    }

    /** extra: further fields of the answer in this order; status, code, message and timestamp cannot be among them. */
    public InboxRefusal(int status, String code, String message, Map<String, Object> extra) {
        super(message);
        /* UX round 3: 410 for an undo whose time is over (POST /chats/bulk/undo, UNDO_EXPIRED). */
        if (status != 409 && status != 404 && status != 410) throw new IllegalArgumentException("an inbox refusal is a 409, 404 or 410");
        if (code == null || code.isBlank()) throw new IllegalArgumentException("an inbox refusal needs a code");
        this.status = status;
        this.code = code;
        Map<String, Object> fields = new LinkedHashMap<>();
        if (extra != null) {
            extra.forEach((name, value) -> {
                if (name != null && !OWN_FIELDS.contains(name)) fields.put(name, value);
            });
        }
        this.extra = Collections.unmodifiableMap(fields);
    }

    /** A 404 with this code and sentence (THREAD_GONE, REPLY_TARGET_GONE, CHAT_GONE, OUTBOX_GONE, NO_THUMB). */
    public static InboxRefusal gone(String code, String message) {
        return new InboxRefusal(404, code, message, Map.of());
    }

    /** The same refusal with one more field (the answer keeps the order in which they were added). */
    public InboxRefusal with(String name, Object value) {
        Map<String, Object> fields = new LinkedHashMap<>(extra);
        fields.put(name, value);
        return new InboxRefusal(status, code, getMessage(), fields);
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> extra() {
        return extra;
    }
}
