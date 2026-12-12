package be.enrosed.inbox;

import java.util.List;

/**
 * Round 9, capability "legs" (be-contract.md section 7): filing per correspondent. MessageLegs is wired into ChatMessage
 * with @JsonUnwrapped, so its component stands flat in the JSON; every ChatMessage carries it (spansChats false when
 * nothing of its Gmail conversation stands in another chat, and always with the switch off unless legs are left over).
 */
public final class ChatLegsDtos {
    private ChatLegsDtos() {}

    /** ChatMessage: spansChats, true when mails of the same Gmail conversation stand in another chat ("Toon hele gesprek"). */
    public record MessageLegs(boolean spansChats) {
        static final MessageLegs NONE = new MessageLegs(false);
    }

    /** One mail of GET /threads/{id}/whole: the chat it stands in (key and name as the list shows it) and the mail, a shell. */
    public record WholeItem(String chatKey, String chatName, ChatDtos.ChatMessage message) {}

    /** GET /threads/{id}/whole: every mail of the Gmail conversation across its chats, oldest first. */
    public record Whole(List<WholeItem> items) {}
}
