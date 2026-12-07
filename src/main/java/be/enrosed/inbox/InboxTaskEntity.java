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
import java.time.LocalDate;

/**
 * Something to follow up: call a customer back, send a sample, ask after a quote. It may hang on a party, on a
 * conversation and on a sales document; it has a day (and maybe an hour, 24-hour "HH:mm") and someone who does it.
 * source says where it came from: MANUAL, or the kind of proposal it was made from (InboxFollowUps).
 */
@Entity
@Table(name = "inbox_task", indexes = {
        @Index(name = "idx_inbox_task_party", columnList = "party_type,party_id"),
        @Index(name = "idx_inbox_task_thread", columnList = "thread_id")})
public class InboxTaskEntity extends PanacheEntityBase {
    public static final String MANUAL = "MANUAL";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "title", nullable = false, length = 300) public String title;
    @Column(name = "detail", columnDefinition = "text") public String detail;
    @Column(name = "due_on") public LocalDate dueOn;
    @Column(name = "due_time", length = 5) public String dueTime;
    @Column(name = "assignee", length = 100) public String assignee;
    @Column(name = "party_type", length = 16) public String partyType;
    @Column(name = "party_id") public Long partyId;
    @Column(name = "thread_id") public Long threadId;
    @Column(name = "document_id") public Long documentId;
    @Column(name = "source", nullable = false, length = 24) public String source;
    @Column(name = "created_by", nullable = false, length = 100) public String createdBy;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
    @Column(name = "updated_at", nullable = false) public Instant updatedAt;
    @Column(name = "done_at") public Instant doneAt;
    @Column(name = "done_by", length = 100) public String doneBy;
    /** When the reminder went to the phones; cleared when the day or hour changes. */
    @Column(name = "reminded_at") public Instant remindedAt;
}
