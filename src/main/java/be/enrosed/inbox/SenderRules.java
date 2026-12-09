package be.enrosed.inbox;

import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Round 9 (be-fast; be-contract.md 8.5, be-build.md 8.2 F8): "Naar Meldingen" and "Dit is een persoon", a rule per
 * sender address for the whole team (inbox_sender_rule: NOTICE or PERSON). ThreadStore asks automated() for every new
 * incoming mail and kind() asks notice() for the senders of a conversation, inside the store's transaction, so the
 * rules are answered from memory: the table is a handful of rows, read at most every 30 seconds in a transaction of
 * its own (a failed read can never end the store's transaction; it keeps the rules read before and logs the class
 * name). A change made here (POST /chat/scope) is read at once; another instance reads it within 30 seconds.
 */
@ApplicationScoped
public class SenderRules {
    private static final Logger LOG = Logger.getLogger(SenderRules.class);
    private static final long FRESH_MILLIS = 30_000;
    /** The two words of ChatRow.scopeRule and POST /chat/scope. */
    static final String PEOPLE = "people";
    static final String NOTIFICATIONS = "notifications";

    /* ThreadStore.automated() without the headers, which are not stored: Gmail's bulk categories and a noreply-like
       local part (the same pattern as ThreadStore.AUTOMATED_LOCAL). What the headers said (List-Unsubscribe, List-Id,
       Precedence, Auto-Submitted) cannot be judged again later: such a mail then counts as a person's, the side on
       which nothing is hidden. */
    private static final Set<String> BULK_CATEGORIES = Set.of("CATEGORY_PROMOTIONS", "CATEGORY_SOCIAL",
            "CATEGORY_FORUMS", "CATEGORY_UPDATES");
    private static final Pattern AUTOMATED_LOCAL = Pattern.compile(
            "^(no[-_.]?reply|do[-_.]?not[-_.]?reply|mailer[-_.]?daemon|postmaster|notifications?|newsletters?|bounces?"
                    + "|noreply[-_.].*|no-reply[-_.].*|bounce[-_.+].*|notification[-_.].*|newsletter[-_.].*|news|info-noreply)$");

    private volatile Map<String, String> rules;
    private volatile long readAt;
    /**
     * A rule this thread is storing right now (not committed yet, so not in what rules() reads): POST /chat/scope
     * judges the sender's conversations again inside its own transaction. "" = no rule.
     */
    private final ThreadLocal<Map<String, String>> storing = new ThreadLocal<>();

    /** Runs work with this rule (null: none) counted for this address, in this thread only. */
    <T> T storing(String email, String rule, java.util.function.Supplier<T> work) {
        Map<String, String> before = storing.get();
        storing.set(Map.of(email.strip().toLowerCase(Locale.ROOT), rule == null ? "" : rule));
        try {
            return work.get();
        } finally {
            if (before == null) storing.remove();
            else storing.set(before);
        }
    }

    /** true: this sender's mail is automatic mail; false: it is a person; null: no rule (the store judges by itself). */
    Boolean automated(String fromEmail) {
        String rule = rule(fromEmail);
        return rule == null ? null : InboxSenderRuleEntity.NOTICE.equals(rule);
    }

    /** Someone sent this sender's mail "Naar Meldingen". */
    boolean notice(String email) {
        return InboxSenderRuleEntity.NOTICE.equals(rule(email));
    }

    /** NOTICE, PERSON or null for an address (any case). */
    String rule(String email) {
        if (email == null || email.isBlank()) return null;
        String address = email.strip().toLowerCase(Locale.ROOT);
        Map<String, String> now = storing.get();
        if (now != null && now.containsKey(address)) {
            String rule = now.get(address);
            return rule.isEmpty() ? null : rule;
        }
        return rules().get(address);
    }

    /** ChatRow.scopeRule of an address: "notifications", "people" or null. */
    String scopeRule(String email) {
        String rule = rule(email);
        if (rule == null) return null;
        return InboxSenderRuleEntity.NOTICE.equals(rule) ? NOTIFICATIONS : PEOPLE;
    }

    /** A rule was stored or removed here: the next question reads the table again. */
    void changed() {
        readAt = 0;
    }

    /**
     * Whether a stored incoming mail counts as automatic mail by our own judgement, from what is kept of it: its
     * Gmail labels and its sender's address (used when a rule is taken away).
     */
    static boolean judged(String labels, String fromEmail) {
        if (labels != null && !labels.isEmpty()) {
            for (String label : labels.split(",")) if (BULK_CATEGORIES.contains(label)) return true;
        }
        int at = fromEmail == null ? -1 : fromEmail.indexOf('@');
        return at > 0 && AUTOMATED_LOCAL.matcher(fromEmail.substring(0, at).toLowerCase(Locale.ROOT)).matches();
    }

    private Map<String, String> rules() {
        Map<String, String> known = rules;
        long now = System.currentTimeMillis();
        if (known != null && now - readAt < FRESH_MILLIS) return known;
        try {
            Map<String, String> read = QuarkusTransaction.requiringNew().call(() -> {
                Map<String, String> found = new HashMap<>();
                for (InboxSenderRuleEntity row : InboxSenderRuleEntity.<InboxSenderRuleEntity>listAll()) {
                    if (row.email != null && row.rule != null) found.put(row.email.strip().toLowerCase(Locale.ROOT), row.rule);
                }
                return Map.copyOf(found);
            });
            rules = read;
            readAt = now;
            return read;
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: the sender rules could not be read (%s); the ones read before count", failure.getClass().getSimpleName());
            if (known == null) known = Map.of();
            rules = known;
            /* Try again in a few seconds, not at every mail of a backfill. */
            readAt = now - FRESH_MILLIS + 5_000;
            return known;
        }
    }
}
