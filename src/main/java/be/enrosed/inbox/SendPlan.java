package be.enrosed.inbox;

import java.util.List;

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
 */
public record SendPlan(long mailboxId, String fromEmail, String fromName, List<RemoteMail.Address> to,
                       List<RemoteMail.Address> cc, List<RemoteMail.Address> bcc, String subject, Long threadId,
                       Long replyToMessageId, boolean quote, String signature, String body, String partyType,
                       Long partyId) {
    public static final String FULL = "FULL";
    public static final String NAME = "NAME";
    public static final String NONE = "NONE";
    public static final String AUTO = "AUTO";

    public SendPlan {
        to = to == null ? List.of() : List.copyOf(to);
        cc = cc == null ? List.of() : List.copyOf(cc);
        bcc = bcc == null ? List.of() : List.copyOf(bcc);
        signature = signature == null ? FULL : signature;
    }

    /** The same plan answering in another conversation, another mail (the one the item's mail stands in now). */
    SendPlan answering(Long thread, Long mail) {
        return new SendPlan(mailboxId, fromEmail, fromName, to, cc, bcc, subject, thread, mail, quote, signature, body,
                partyType, partyId);
    }
}
