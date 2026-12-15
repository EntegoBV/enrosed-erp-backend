package be.enrosed.catalog.adapter.out.storage;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * A stored small copy of a photo for the ERP's own screens (2026-12-15,
 * docs/migrations/2026-12-15/photo-rendition-postgresql.sql), so a photo grid after a restart costs one read
 * instead of a decode. renditionKey is "<policy>:<source storage key>". sameAsSource: the copy is the original
 * itself (already small, animated, not smaller), so no bytes are kept twice. bytes is bytea (no @Lob).
 * Deleting the source blob deletes its copies (DatabasePhotoStorage.delete).
 */
@Entity
@Table(name = "photo_rendition", indexes = @Index(name = "idx_photo_rendition_source", columnList = "source_key"))
public class PhotoRenditionEntity {
    @Id @Column(name = "rendition_key", length = 120) public String renditionKey;
    @Column(name = "source_key", nullable = false, length = 80) public String sourceKey;
    @Column(name = "source_size", nullable = false) public long sourceSize;
    @Column(name = "filename", length = 255) public String filename;
    @Column(name = "content_type", nullable = false, length = 100) public String contentType;
    @Column(name = "sha256", nullable = false, length = 64) public String sha256;
    @Column(name = "width_px", nullable = false) public int widthPx;
    @Column(name = "height_px", nullable = false) public int heightPx;
    @Column(name = "size_bytes", nullable = false) public long sizeBytes;
    @Column(name = "resized", nullable = false) public boolean resized;
    @Column(name = "reuse_reason", length = 24) public String reuseReason;
    @Column(name = "same_as_source", nullable = false) public boolean sameAsSource;
    @Column(name = "bytes", length = 16777216) public byte[] bytes;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
}
