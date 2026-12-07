package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/** A label staff put on a relation ("VIP", "Bloemist", "Beurs 2026") to find a group of them again. */
@Entity
@Table(name = "inbox_tag", indexes = @Index(name = "idx_inbox_tag_tag", columnList = "tag"),
        uniqueConstraints = @UniqueConstraint(name = "uk_inbox_tag", columnNames = {"party_type", "party_id", "tag"}))
public class InboxTagEntity extends PanacheEntityBase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "party_type", nullable = false, length = 16) public String partyType;
    @Column(name = "party_id", nullable = false) public Long partyId;
    @Column(name = "tag", nullable = false, length = 40) public String tag;
    @Column(name = "created_by", nullable = false, length = 100) public String createdBy;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
}
