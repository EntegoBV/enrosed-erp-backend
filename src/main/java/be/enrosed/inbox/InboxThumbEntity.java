package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Round 9 (package be-fast; docs/migrations/2026-12-10/inbox-round9-fast-postgresql.sql): a thumbnail made once of an
 * attachment (a JPEG), so a later request costs no Gmail call. thumbKey is "<attachment id>:<size>"; thumbSize is s
 * (the long edge at most 320 px) or m (960 px). bytes is bytea (no @Lob).
 */
@Entity
@Table(name = "inbox_thumb", indexes = @Index(name = "idx_inbox_thumb_attachment", columnList = "attachment_id"))
public class InboxThumbEntity extends PanacheEntityBase {
    public static final String SMALL = "s";
    public static final String MEDIUM = "m";

    @Id @Column(name = "thumb_key", length = 40) public String thumbKey;
    @Column(name = "attachment_id", nullable = false) public Long attachmentId;
    @Column(name = "thumb_size", nullable = false, length = 2) public String thumbSize;
    @Column(name = "width", nullable = false) public int width;
    @Column(name = "height", nullable = false) public int height;
    @Column(name = "bytes", nullable = false, length = 16777216) public byte[] bytes;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
}
