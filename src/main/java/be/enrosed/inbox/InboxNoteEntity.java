package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Something staff wrote down about a party or in a conversation: a note, a telephone call, a visit. Internal, never
 * sent. With a thread it stands among that conversation's mails; with a party it stands on the party's card.
 */
@Entity
@Table(name = "inbox_note", indexes = {
        @Index(name = "idx_inbox_note_party", columnList = "party_type,party_id,created_at"),
        @Index(name = "idx_inbox_note_thread", columnList = "thread_id")})
public class InboxNoteEntity extends PanacheEntityBase {
    public static final String NOTE = "NOTE";
    public static final String CALL = "CALL";
    public static final String MEETING = "MEETING";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "party_type", length = 16) public String partyType;
    @Column(name = "party_id") public Long partyId;
    @Column(name = "thread_id") public Long threadId;
    @Column(name = "kind", nullable = false, length = 16) public String kind;
    @Column(name = "body", nullable = false, columnDefinition = "text") public String body;
    @Column(name = "created_by", nullable = false, length = 100) public String createdBy;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
    @Column(name = "updated_at") public Instant updatedAt;
}
