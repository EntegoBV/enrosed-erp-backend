package be.enrosed.inbox;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

import static be.enrosed.inbox.ChatDtos.ChatUndo;

/**
 * One short-lived undo per chat, like ChatBulk's in-process undo. The address, user and current mark must still
 * match. We never accept an archive time, a colleague's name or a replacement set of states from the client.
 * A restart or a superseding action invalidates the token, never the existing mark in the database.
 */
final class ChatArchiveUndo {
    private static final int LIMIT = 512;
    private static final int SECONDS = 120; // The bar lasts five seconds. Allow for slow connections.
    private final LinkedHashMap<String, Snapshot> latest = new LinkedHashMap<>();

    record Snapshot(String token, String user, Instant at, Instant mark, Instant previousAt, String previousBy,
                    List<ChatUndo> states) {
        Snapshot { states = List.copyOf(states); }
    }

    synchronized void remember(String key, Snapshot item) {
        latest.values().removeIf(old -> !old.at().plusSeconds(SECONDS).isAfter(item.at()));
        latest.putLast(key, item);
        if (latest.size() > LIMIT) latest.pollFirstEntry();
    }

    synchronized Snapshot current(InboxChatEntity chat, String user, String token, Instant now) {
        if (chat == null || chat.archivedAt == null || token == null) return null;
        Snapshot item = latest.get(chat.chatKey);
        if (item == null || !item.token().equals(token) || !item.user().equals(user)
                || !user.equals(chat.archivedBy) || !item.mark().equals(chat.archivedAt)
                || !item.at().plusSeconds(SECONDS).isAfter(now)) return null;
        return item;
    }

    synchronized void forget(String key) {
        latest.remove(key);
    }

    static String token(ChatDtos.ChatArchiveInput input) {
        if (input.undoToken() != null || input.restore() == null) return input.undoToken();
        return input.restore().stream().filter(Objects::nonNull).map(ChatUndo::undoToken)
                .filter(Objects::nonNull).findFirst().orElse(null);
    }
}
