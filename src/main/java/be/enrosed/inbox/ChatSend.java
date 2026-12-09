package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Round 9 seam of package be-send (be-build.md 4.1 B2): what InboxChats and InboxService.summary ask about the outbox
 * while they build a page, a row, a chat or the summary. be-base answers "nothing"; be-send fills the bodies.
 *
 * The callers run these inside their own read transaction: reads only, by key or by a list of ids (a failed statement
 * ends the whole answer). Anything else that throws is caught by the caller and logged with the class name; the part
 * is then left out (or the list empty), and the clients read the item itself through GET /outbox.
 */
@ApplicationScoped
public class ChatSend {
    /** clientId and bcc of stored mails, by mail id. Once be-send is in: a part for every id asked. */
    Map<Long, OutboxDtos.MessageSend> messages(Collection<Long> mailIds) {
        return Map.of();
    }

    /**
     * pending of the rows asked for, by chat key (keys: the rows of one answer; boxes: the mailboxes the caller may see).
     * Once be-send is in: a part for every key asked, with pending null where nothing waits, so the field is present
     * on every row.
     */
    Map<String, OutboxDtos.RowSend> rows(List<Long> boxes, Collection<String> keys) {
        return Map.of();
    }

    /** The open items of one chat, oldest first, each with "now" null (ChatDetail.outbox; asked on the first page only). */
    List<OutboxDtos.OutboxItem> outbox(InboxChats.Key chat, List<Long> boxes, String me) {
        return List.of();
    }

    /** The caller's own open items (Summary.outbox). Once be-send is in: never null. */
    OutboxDtos.SummarySend summary(String me) {
        return null;
    }

    /**
     * A part of the summary's change token: something that moves with every change of an open item of these mailboxes
     * (be-build.md 7.2 S7: their count and newest updated_at). "" adds nothing, so the token stays what it was.
     */
    String mark(List<Long> boxes) {
        return "";
    }
}
