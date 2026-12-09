package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Round 9 seam of package be-clean (be-build.md 4.1 B2): what InboxChats asks the cleaner while it builds a page of
 * mails or a row. be-base answers "nothing", and for the row today's line; be-clean fills the bodies.
 *
 * InboxChats calls these inside its own read transaction. A statement that fails here ends that whole answer (the
 * database aborts the transaction), so reads only, by key or by a list of ids. Anything else that throws is caught
 * there and logged with the class name; the part is then left out and the clients fall back to the older fields
 * (bodyText, the round-8 preview), which hide nothing.
 */
@ApplicationScoped
public class ChatClean {
    /**
     * What the cleaner knows of each mail of a page, by mail id. shells: the page, in the order it is drawn; withBody:
     * the mails whose stored body goes along (the others are shells); boxes: the mailboxes the caller may see (a part
     * names other mails only within these). Once be-clean is in: a part for every shell.
     */
    Map<Long, ChatCleanDtos.MessageClean> messages(List<InboxChats.Shell> shells, Collection<Long> withBody,
                                                    Collection<Long> boxes) {
        return Map.of();
    }

    /**
     * A row's second line and its kind (be-contract.md 3.7). newest: the chat's newest conversation, null for a chat
     * nobody wrote in yet (its row says nothing: "" and, once be-clean is in, EMPTY); summary: its reading's line when
     * the row may show it, else null; language: the row's language (a two-letter code or null). be-base: the round-8
     * rule (InboxChats.preview) and no kind. Never null; text never null.
     */
    ChatCleanDtos.RowPreview preview(InboxThreadEntity newest, String summary, String language) {
        if (newest == null) return new ChatCleanDtos.RowPreview("", null);
        return new ChatCleanDtos.RowPreview(InboxChats.preview(summary, newest.subject, newest.snippet), null);
    }
}
