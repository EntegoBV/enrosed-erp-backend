package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Basic;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

/**
 * Round 9 (package be-send; docs/migrations/2026-12-10/inbox-round9-send-postgresql.sql): one uploaded file of an
 * outbox item, kept until the item left; then its bytes are cleared. bytes is bytea, not a large object (no @Lob:
 * that would be an oid on PostgreSQL), and loaded only when read: a list of items never carries 25 MB along.
 */
@Entity
@Table(name = "inbox_outbox_file", indexes = @Index(name = "idx_inbox_outbox_file_outbox", columnList = "outbox_id"))
public class InboxOutboxFileEntity extends PanacheEntityBase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "outbox_id", nullable = false) public Long outboxId;
    /** The file's place among the item's files, from 0. */
    @Column(name = "position", nullable = false) public int position;
    @Column(name = "file_name", nullable = false, length = 300) public String fileName;
    @Column(name = "mime_type", nullable = false, length = 150) public String mimeType;
    @Column(name = "size_bytes", nullable = false) public long sizeBytes;
    @Basic(fetch = FetchType.LAZY)
    @Column(name = "bytes", length = 33554432) public byte[] bytes;
}
