package be.enrosed.inbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The addresses a mailbox may send from (Emre, 2026-12-07: "emre@enrosed.com en berat@enrosed.com als alias dit moet
 * ook kunnen geselecteerd worden"): Gmail's "send mail as" identities as kept in inbox_mailbox.send_as, else the
 * mailbox address with the plain alias list of older rows. Gmail only honours a From it knows as a send-as identity
 * and silently puts the primary address in place of any other, so a sender is only ever taken from this list.
 */
public final class InboxSenders {
    private InboxSenders() {}

    /** primary: the mailbox's own address; isDefault: what Gmail itself sends from when nothing is chosen. */
    public record Sender(String email, String name, boolean primary, boolean isDefault) {}

    /** Never empty: the mailbox's own address is always in it, first. Addresses are lower case, each once. */
    public static List<Sender> of(InboxMailboxEntity mailbox, ObjectMapper json) {
        Map<String, Sender> found = new LinkedHashMap<>();
        String own = mailbox.email == null ? "" : mailbox.email.strip().toLowerCase(Locale.ROOT);
        if (mailbox.sendAs != null && !mailbox.sendAs.isBlank()) {
            try {
                JsonNode list = json.readTree(mailbox.sendAs);
                if (list != null && list.isArray()) {
                    for (JsonNode item : list) {
                        String email = item.path("email").asText("").strip().toLowerCase(Locale.ROOT);
                        if (email.isEmpty() || !email.contains("@")) continue;
                        String name = item.path("name").asText("").strip();
                        found.putIfAbsent(email, new Sender(email, name.isEmpty() ? null : name,
                                email.equals(own) || item.path("primary").asBoolean(false), item.path("isDefault").asBoolean(false)));
                    }
                }
            } catch (java.io.IOException | RuntimeException unreadable) {
                found.clear();
            }
        }
        if (found.isEmpty()) {
            for (String alias : MailAddresses.stringList(json, mailbox.aliases)) {
                String email = alias == null ? "" : alias.strip().toLowerCase(Locale.ROOT);
                if (!email.isEmpty() && email.contains("@")) found.putIfAbsent(email, new Sender(email, null, email.equals(own), false));
            }
        }
        List<Sender> senders = new ArrayList<>();
        Sender primary = found.remove(own);
        if (!own.isEmpty()) senders.add(primary == null ? new Sender(own, null, true, found.values().stream().noneMatch(Sender::isDefault)) : primary);
        senders.addAll(found.values());
        return senders;
    }

    /** The identity for an address, or null when this mailbox cannot send as it. */
    public static Sender find(InboxMailboxEntity mailbox, ObjectMapper json, String email) {
        if (email == null || email.isBlank()) return null;
        String wanted = email.strip().toLowerCase(Locale.ROOT);
        for (Sender sender : of(mailbox, json)) if (sender.email().equals(wanted)) return sender;
        return null;
    }

    /** The JSON kept in inbox_mailbox.send_as. */
    public static String toJson(ObjectMapper json, List<Sender> senders) {
        try {
            return json.writeValueAsString(senders);
        } catch (java.io.IOException impossible) {
            return "[]";
        }
    }
}
