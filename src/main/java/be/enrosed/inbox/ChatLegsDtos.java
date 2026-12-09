package be.enrosed.inbox;

/**
 * Round 9, capability "legs" (package be-legs fills this; be-contract.md section 7): filing per correspondent. The part
 * is wired into ChatMessage with @JsonUnwrapped, so its components stand flat in the JSON. be-base made it empty and
 * passes a null part (which writes nothing).
 */
public final class ChatLegsDtos {
    private ChatLegsDtos() {}

    /** ChatMessage: spansChats. */
    public record MessageLegs() {}
}
