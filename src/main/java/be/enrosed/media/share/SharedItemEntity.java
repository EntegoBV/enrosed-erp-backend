package be.enrosed.media.share;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * One document the reading found in a share: what it is, the server's proposal and, once he tapped, where it went.
 * States READY, UNREAD (no AI reading; the server's own match may still propose), READING (split or read again),
 * DONE and SET_ASIDE; plain text, never an enum column. The proposal, its alternatives and the reason it was not read
 * are one JSON text the server wrote (SharedPlaces); `undo_json` holds exactly what filing made, for Terugzetten.
 */
@Entity
@Table(name = "shared_item", indexes = {
        @Index(name = "idx_shared_item_state", columnList = "state,created_at"),
        @Index(name = "idx_shared_item_owner_state", columnList = "created_by,state,created_at"),
        @Index(name = "idx_shared_item_drop", columnList = "drop_id")
})
public class SharedItemEntity {
    public static final String READY = "READY";
    public static final String UNREAD = "UNREAD";
    public static final String READING = "READING";
    public static final String DONE = "DONE";
    public static final String SET_ASIDE = "SET_ASIDE";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;
    @Column(name = "drop_id", nullable = false) public Long dropId;
    @Column(name = "created_by", nullable = false, length = 64) public String createdBy;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
    @Column(name = "updated_at", nullable = false) public Instant updatedAt;
    @Column(name = "state", nullable = false, length = 12) public String state;
    @Column(name = "kind", length = 24) public String kind;
    @Column(name = "title", length = 120) public String title;
    @Column(name = "certainty", length = 8) public String certainty;
    @Column(name = "proposal_json", columnDefinition = "text") public String proposalJson;
    @Column(name = "facts_json", columnDefinition = "text") public String factsJson;
    @Column(name = "notes", length = 200) public String notes;
    /** NONE, BUSY or READY: the invoice reading done when it was shared. */
    @Column(name = "reading_state", nullable = false, length = 8) public String readingState;
    @Column(name = "reading_json", columnDefinition = "text") public String readingJson;
    @Column(name = "read_again", nullable = false) public short readAgain;
    @Column(name = "pdf_asset_id") public Long pdfAssetId;
    @Column(name = "split_from") public Long splitFrom;
    @Column(name = "done_how", length = 12) public String doneHow;
    @Column(name = "done_type", length = 24) public String doneType;
    @Column(name = "done_id") public Long doneId;
    @Column(name = "done_ref") public Long doneRef;
    @Column(name = "done_label", length = 120) public String doneLabel;
    @Column(name = "done_at") public Instant doneAt;
    @Column(name = "done_by", length = 64) public String doneBy;
    @Column(name = "undo_json", columnDefinition = "text") public String undoJson;
    /**
     * True when the reading of these files took the process down or failed twice (SharedReading's spent rule): its bytes
     * are never read again, not by Opnieuw lezen, not by Apart sorteren (its parts are spent too), not by GET /text.
     */
    @Column(name = "spent") public Boolean spent;
}
