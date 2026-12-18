package be.enrosed.inbox;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static be.enrosed.inbox.ChatDtos.ChatArchiveInput;
import static be.enrosed.inbox.ChatDtos.ChatUndo;

/** Synthetic checks, run like MailWritingCheck. Requires neither a database nor a mailbox. */
public final class ChatArchiveUndoCheck {
    public static void main(String[] args) {
        var actions = new ChatArchiveUndo();
        var chat = new InboxChatEntity();
        chat.chatKey = "e-both@example.invalid";
        chat.archivedBy = "alex";
        Instant now = Instant.parse("2026-12-18T19:00:00Z");
        Instant notice = now.minusSeconds(600);
        chat.archivedAt = now.minusSeconds(120);
        var original = new ArrayList<>(List.of(new ChatUndo(16, "WAITING", LocalDate.of(2026, 12, 21), "one")));
        var first = new ChatArchiveUndo.Snapshot("one", "alex", now, chat.archivedAt, notice, "sam", original);
        actions.remember(chat.chatKey, first);
        original.clear();
        var found = actions.current(chat, "alex", "one", now.plusSeconds(5));
        check(found != null && found.previousAt().equals(notice) && "sam".equals(found.previousBy()));
        check(found.states().size() == 1 && found.states().getFirst().followUpOn().equals(LocalDate.of(2026, 12, 21)));
        check(actions.current(chat, "sam", "one", now) == null);
        check(actions.current(chat, "alex", "wrong", now) == null);
        check(actions.current(chat, "alex", "one", now.plusSeconds(121)) == null);
        check("one".equals(ChatArchiveUndo.token(new ChatArchiveInput(chat.chatKey, false, found.states(), null, null))));
        check(ChatArchiveUndo.token(new ChatArchiveInput(chat.chatKey, false, List.of(), null, null)) == null);

        // Same address, user and instant. A second handle covering no new conversations still has its own undo.
        var second = new ChatArchiveUndo.Snapshot("two", "alex", now, chat.archivedAt, chat.archivedAt, "alex", List.of());
        actions.remember(chat.chatKey, second);
        check(actions.current(chat, "alex", "one", now) == null);
        check(actions.current(chat, "alex", "two", now) == second);
        check("two".equals(ChatArchiveUndo.token(new ChatArchiveInput(chat.chatKey, false, List.of(), null, "two"))));
        chat.archivedBy = "sam";
        check(actions.current(chat, "alex", "two", now) == null);
        chat.archivedBy = "alex";
        chat.archivedAt = notice;
        check(actions.current(chat, "alex", "two", now) == null);
        chat.archivedAt = second.mark();
        actions.forget(chat.chatKey);
        check(actions.current(chat, "alex", "two", now) == null);
        check(ChatSortDtos.RowSort.INTERNAL.tags().isEmpty() && ChatSortDtos.RowSort.INTERNAL.hit() == null);
        System.out.println("Chat archive undo checks passed");
    }

    private static void check(boolean passed) {
        if (!passed) throw new AssertionError();
    }
}
