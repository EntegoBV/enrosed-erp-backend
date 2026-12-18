package be.enrosed.media.share;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** The answers and requests of /api/shared-files (Gedeeld, 2026-12-18); SHARE-API.md has them with real examples. */
public final class SharedDtos {
    private SharedDtos() {}

    public record FileView(int position, long assetId, String name, String contentType, long sizeBytes) {}

    /** A known file that already hangs somewhere: "Staat al bij PO-2026-014 · Packing list". */
    public record Already(int position, String line) {}

    /** How an item left the list; undoUntil only for what Terugzetten can take back. */
    public record Done(String how, String type, Long id, String label, Instant at, String by, Instant undoUntil) {}

    public record Item(long id, String requestId, String state, Instant sharedAt, String sharedBy, boolean mine, String source,
                       List<FileView> files, Long pdfAssetId, String kind, String kindLabel, String title, Map<String, String> facts,
                       String certainty, SharedPlaces.Choice proposal, List<SharedPlaces.Choice> alternatives,
                       SharedPlaces.CustomerHint customer, String reading, String notes, String unread, Done done, Long splitFrom) {}

    public record Drop(String requestId, String state, Instant sharedAt, String source, String sharedBy, boolean mine,
                       List<FileView> files, List<Already> already, List<Item> items) {}

    public record ListView(List<Drop> reading, List<Item> items, long openCount) {}

    public record Summary(long open, long ready, long reading, long invoices, boolean available) {}

    public record PdfView(long assetId, int pages) {}

    /** GET /{id}/text: the server's own text of the item's file, for Offerte uit tekst. */
    public record TextView(String name, String text) {}

    public record Split(List<Item> items) {}

    public record AcceptRequest(Integer choice, String documentKind) {}

    public record FileRequest(String targetType, Long targetId, List<Long> productIds, Long folderId, String documentKind,
                              String label, Boolean asPdf) {}

    public record DoneRequest(String how, String type, Long id) {}

    /** What the server wrote as its decision, kept in shared_item.proposal_json. */
    record Stored(SharedPlaces.Choice proposal, List<SharedPlaces.Choice> alternatives, SharedPlaces.CustomerHint customer, String unread) {}

    /**
     * What filing made, kept in shared_item.undo_json, so Terugzetten takes back exactly that and nothing else: the
     * dossier document as it was made (kind, label), and per file its folder before (`folders`) and after (`placed`).
     */
    record Undo(Long orderId, Long documentId, List<Long> links, List<Long> archived, Map<Long, Long> folders, List<Long> restored,
                String documentKind, String documentLabel, Map<Long, Long> placed) {}
}
