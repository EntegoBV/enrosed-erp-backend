package be.enrosed.inbox;

/**
 * Round 9, capability "clean" (package be-clean fills these; be-contract.md section 3): what the cleaner adds to the
 * shapes of the chats. A part record is wired into its shape with @JsonUnwrapped, so its components stand flat in the
 * JSON beside the shape's own fields. be-base made the records empty; a null part writes nothing, so once be-clean is
 * in, ChatClean answers a part for every mail it is asked about (the contract says every field is present).
 */
public final class ChatCleanDtos {
    private ChatCleanDtos() {}

    /** ChatMessage's own text, signature, footer, chain and the fields around them (be-contract.md 3.1). */
    public record MessageClean() {}

    /** One earlier mail carried inside a mail (be-contract.md 3.1, ChainPart). */
    public record ChainPart() {}

    /** A row's second line and its kind: ChatRow.preview and ChatRow.previewKind (be-contract.md 3.7). */
    public record RowPreview(String text, String kind) {}
}
