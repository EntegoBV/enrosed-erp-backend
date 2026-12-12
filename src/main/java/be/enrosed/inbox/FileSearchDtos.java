package be.enrosed.inbox;

import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** UX round (2026-12-10, be-contract.md 13.3): the answer of GET /files, and the 400 of the UX round's calls. */
public final class FileSearchDtos {
    private FileSearchDtos() {}

    /**
     * One real file of a mail the caller sees: ChatFile (be-contract.md 6.4) and the chat it stands in (chatKey, chatName
     * as its row names it), who sent the mail (fromName: the name, else the address; for our own mail the sender's name
     * as the mail has it) and the mail's own subject (else its conversation's).
     */
    public record FileHit(long id, String fileName, String mimeType, long sizeBytes, Integer width, Integer height,
                          boolean thumb, long messageId, long threadId, Instant at, String direction, String chatKey,
                          String chatName, String fromName, String subject) {}

    /** total counts up to 500; items newest first; nextCursor null on the last page. */
    public record FilePage(long total, List<FileHit> items, String nextCursor) {}

    /**
     * A 400 with a Dutch sentence the screen may show: {status: 400, code: "INVALID", message, timestamp}, the shape of
     * the mail app's refusals (be-contract.md 9). The older 400s of round 9 keep having no body.
     */
    static BadRequestException invalid(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", 400);
        body.put("code", InboxCodes.INVALID);
        body.put("message", message);
        body.put("timestamp", Instant.now().toString());
        return new BadRequestException(message,
                Response.status(400).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build());
    }
}
