package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;

/**
 * Round 9 seam of package be-fast (be-build.md 4.1 B2): "Naar Meldingen" and "Dit is een persoon", a rule per sender
 * address (inbox_sender_rule). ThreadStore asks it for every new incoming mail, inside the store's transaction, before
 * its own judgement: a read by key only (a failed statement would end the store). Anything else that throws is caught
 * there and counts as "no rule". be-base: never a rule.
 */
@ApplicationScoped
public class SenderRules {
    /** true: this sender's mail is automatic mail; false: it is a person; null: no rule (the store judges by itself). */
    Boolean automated(String fromEmail) {
        return null;
    }
}
