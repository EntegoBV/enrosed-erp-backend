package be.enrosed.inbox.gmail;

import be.enrosed.inbox.InboxSenders;
import be.enrosed.inbox.MailHtml;
import be.enrosed.inbox.RemoteMail;
import be.enrosed.inbox.ThreadStore;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Gmail's answer to users/me/settings/sendAs, read once: the addresses the mailbox can send from, and the name and
 * signature of the identity Gmail itself writes from (used only when a mailbox is connected for the first time).
 *
 * A mail may leave from the primary address and from every address whose verificationStatus is "accepted"; Gmail
 * puts the primary address in place of any other From without saying so. Every listed address, verified or not,
 * still counts as one of ours for the direction of mail, as before this round.
 */
public record GmailSendAs(RemoteMail.SendAs list, String displayName, String signature) {

    public static GmailSendAs of(JsonNode answer) {
        List<InboxSenders.Sender> identities = new ArrayList<>();
        List<String> aliases = new ArrayList<>();
        String displayName = null;
        String signature = null;
        if (answer == null) return new GmailSendAs(new RemoteMail.SendAs(identities, aliases), null, null);
        for (JsonNode item : answer.path("sendAs")) {
            String email = item.path("sendAsEmail").asText("").strip().toLowerCase(Locale.ROOT);
            if (email.isEmpty()) continue;
            boolean primary = item.path("isPrimary").asBoolean(false);
            boolean standard = item.path("isDefault").asBoolean(false);
            String name = name(item.path("displayName").asText(""));
            if (!aliases.contains(email)) {
                aliases.add(email);
                boolean verified = "accepted".equals(item.path("verificationStatus").asText(""));
                if ((primary || verified) && email.contains("@") && email.length() <= 254) {
                    identities.add(new InboxSenders.Sender(email, name, primary, standard));
                }
            }
            if (primary || standard) {
                if (signature == null) signature = MailHtml.plainTextOf(item.path("signature").asText(""));
                if (displayName == null) displayName = name;
            }
        }
        return new GmailSendAs(new RemoteMail.SendAs(identities, aliases), displayName, signature);
    }

    /** A display name goes into the From header: one line, no control characters, never longer than the column of the mailbox name. */
    private static String name(String value) {
        String text = ThreadStore.safe(value).replaceAll("[\\p{Cntrl}\\s]+", " ").strip();
        if (text.length() > 160) text = ThreadStore.safe(text.substring(0, 160)).strip();
        return text.isEmpty() ? null : text;
    }
}
