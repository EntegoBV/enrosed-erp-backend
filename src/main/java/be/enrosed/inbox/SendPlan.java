package be.enrosed.inbox;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Round 9 (be-build.md 7.2 S2): everything a send decided before it leaves. Every refusal happens while a plan is
 * made (InboxService.planAnswer, planStart); compose(plan) only reads the mail answered and the mailbox's signature as
 * they are stored at that moment, and deliver is the one Gmail call. The old endpoints plan, compose and deliver in one
 * go and send the mail they sent before; the outbox keeps a plan in its row and composes it when the hold is over, so
 * the recipients, the sender, the subject and the mail answered are the ones the user saw when he pressed Send.
 *
 * threadId: the conversation answered in (null: a new one). replyToMessageId: the mail answered (null: none, a new
 * conversation). quote: the mail answered is quoted under the text. signature: FULL (the mailbox's signature), NAME
 * (the sender's name on its own line) or NONE. partyType/partyId: the relation a new conversation is linked to at once.
 * forwardOfMessageId: the mail passed on under the text (a forward is always a new conversation); null otherwise.
 * mailLanguage: the language of the outgoing words when the writer knows it, otherwise null.
 */
public record SendPlan(long mailboxId, String fromEmail, String fromName, List<RemoteMail.Address> to,
                       List<RemoteMail.Address> cc, List<RemoteMail.Address> bcc, String subject, Long threadId,
                       Long replyToMessageId, boolean quote, String signature, String body, String partyType,
                       Long partyId, Long forwardOfMessageId, String mailLanguage) {
    public static final String FULL = "FULL";
    public static final String NAME = "NAME";
    public static final String NONE = "NONE";
    public static final String AUTO = "AUTO";
    private static final Set<String> MAIL_LANGUAGES = Set.of("nl", "fr", "en", "de", "es", "it", "pt", "tr", "pl", "el");
    private static final String FULL_PREFIX = FULL + ":";

    public SendPlan(long mailboxId, String fromEmail, String fromName, List<RemoteMail.Address> to,
                    List<RemoteMail.Address> cc, List<RemoteMail.Address> bcc, String subject, Long threadId,
                    Long replyToMessageId, boolean quote, String signature, String body, String partyType,
                    Long partyId, Long forwardOfMessageId) {
        this(mailboxId, fromEmail, fromName, to, cc, bcc, subject, threadId, replyToMessageId, quote, signature,
                body, partyType, partyId, forwardOfMessageId, null);
    }

    public SendPlan {
        to = to == null ? List.of() : List.copyOf(to);
        cc = cc == null ? List.of() : List.copyOf(cc);
        bcc = bcc == null ? List.of() : List.copyOf(bcc);
        signature = signature == null ? FULL : signature;
        mailLanguage = supportedMailLanguage(mailLanguage);
    }

    static String supportedMailLanguage(String value) {
        if (value == null) return null;
        String code = value.strip().toLowerCase(Locale.ROOT);
        return MAIL_LANGUAGES.contains(code) ? code : null;
    }

    public SendPlan withMailLanguage(String language) {
        return new SendPlan(mailboxId, fromEmail, fromName, to, cc, bcc, subject, threadId, replyToMessageId, quote,
                signature, body, partyType, partyId, forwardOfMessageId, language);
    }

    /** The hold keeps the language in the eight-character signature column. A previous worker must still
     * recognise NAME and NONE, so only a full signature ever has a language suffix. */
    String storedSignature() {
        return FULL.equals(signature) && mailLanguage != null ? FULL_PREFIX + mailLanguage : signature;
    }

    record StoredSignature(String mode, String mailLanguage) {}

    static StoredSignature readSignature(String stored) {
        if (stored != null && stored.startsWith(FULL_PREFIX)) {
            return new StoredSignature(FULL, supportedMailLanguage(stored.substring(FULL_PREFIX.length())));
        }
        return new StoredSignature(stored, null);
    }

    /** The same plan answering in another conversation, another mail (the one the item's mail stands in now). */
    SendPlan answering(Long thread, Long mail) {
        return new SendPlan(mailboxId, fromEmail, fromName, to, cc, bcc, subject, thread, mail, quote, signature, body,
                partyType, partyId, forwardOfMessageId, mailLanguage);
    }

    /** The same plan passing this mail on under the text. */
    SendPlan forwarding(Long mail) {
        return new SendPlan(mailboxId, fromEmail, fromName, to, cc, bcc, subject, threadId, replyToMessageId, quote, signature,
                body, partyType, partyId, mail, mailLanguage);
    }
}
