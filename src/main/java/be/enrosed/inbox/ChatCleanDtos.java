package be.enrosed.inbox;

import java.time.Instant;
import java.util.List;

/**
 * Round 9, capability "clean" (be-contract.md section 3): what the cleaner adds to the shapes of the chats. A part record
 * is wired into its shape with @JsonUnwrapped, so its components stand flat in the JSON beside the shape's own fields
 * (Quarkus REST writes them in alphabetical order with the others). ChatClean answers a part for every mail it is
 * asked about, so every field below is present on every mail (a null part would write nothing).
 */
public final class ChatCleanDtos {
    private ChatCleanDtos() {}

    /**
     * ChatMessage's own text, signature, footer, chain and the fields around them (be-contract.md 3.1). On a shell
     * (bodyLoaded false) ownText, signatureText, footerText and chainState are null, chain is [] and rich false; a body
     * stored before the cleaner ran has ownText = bodyText, chainState null and chain []. hasHtml is not here: it is
     * be-fast's (its html=0 flag is the only case where it differs from bodyHtml != null).
     */
    public record MessageClean(String ownText, String signatureText, String footerText, String chainState,
                               List<ChainPart> chain, boolean rich, boolean automated, String ownSubject,
                               String subjectLine, boolean startsThread, Long inReplyToId) {}

    /**
     * One earlier mail carried inside a mail (be-contract.md 3.1, ChainPart). messageId and chatKey: the app has that
     * mail and the caller may see its mailbox (both null otherwise). repeat: an older mail of the same conversation
     * already carries this very part.
     */
    public record ChainPart(int index, String kind, PartFrom from, Instant sentAt, String sentText, String subject,
                            String text, boolean truncated, Long messageId, String chatKey, boolean repeat) {}

    /** Who wrote an earlier mail, as the carrying mail says it; either may be null (Outlook often gives only a name). */
    public record PartFrom(String name, String email) {}

    /**
     * A row's second line and its kind: ChatRow.preview and ChatRow.previewKind (be-contract.md 3.7). kind is TEXT,
     * SUMMARY, FILES, SUBJECT or EMPTY once be-clean is in.
     */
    public record RowPreview(String text, String kind) {}
}
