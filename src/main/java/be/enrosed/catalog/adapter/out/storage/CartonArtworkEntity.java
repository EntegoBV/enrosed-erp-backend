package be.enrosed.catalog.adapter.out.storage;

import be.enrosed.catalog.adapter.out.persistence.ProductEntity;
import jakarta.persistence.*;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import java.time.Instant;

/** One replaceable set per product. Product lists never fetch these images. */
@Entity
@Table(name = "carton_artwork")
public class CartonArtworkEntity {
    @Id @Column(name = "product_id") public Long productId;
    @MapsId @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "product_id", foreignKey = @ForeignKey(name = "fk_carton_artwork_product"))
    @OnDelete(action = OnDeleteAction.CASCADE)
    public ProductEntity product;

    @Column(name = "fingerprint", nullable = false, length = 128) public String fingerprint;
    @Column(name = "box_png", nullable = false, length = 16777216) public byte[] boxPng;
    @Column(name = "photo_jpeg", length = 16777216) public byte[] photoJpeg;
    @Column(name = "sketch_png", length = 16777216) public byte[] sketchPng;
    @Column(name = "updated_at", nullable = false) public Instant updatedAt;
}
