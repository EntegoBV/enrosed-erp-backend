package be.enrosed.media.share;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/** One file of a share: its place in the request, the library asset that holds the bytes, and the item it went to. */
@Entity
@Table(name = "shared_file",
        uniqueConstraints = @UniqueConstraint(name = "uk_shared_file_drop_position", columnNames = {"drop_id", "position"}),
        indexes = {
                @Index(name = "idx_shared_file_item", columnList = "item_id"),
                @Index(name = "idx_shared_file_asset", columnList = "asset_id")
        })
public class SharedFileEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;
    @Column(name = "drop_id", nullable = false) public Long dropId;
    @Column(name = "item_id") public Long itemId;
    @Column(name = "position", nullable = false) public short position;
    @Column(name = "content_sha256", nullable = false, length = 64) public String contentSha256;
    @Column(name = "asset_id", nullable = false) public Long assetId;
    /** The library already had these bytes before this share. */
    @Column(name = "reused", nullable = false) public boolean reused;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
}
