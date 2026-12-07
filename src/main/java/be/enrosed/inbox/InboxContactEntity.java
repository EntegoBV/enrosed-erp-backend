package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.*;
import java.time.Instant;

/** A link staff made by hand and asked to remember: one address, or "@domain.tld" for a whole company domain. */
@Entity
@Table(name = "inbox_contact", uniqueConstraints = @UniqueConstraint(name = "uk_inbox_contact_email", columnNames = "email"))
public class InboxContactEntity extends PanacheEntityBase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "email", nullable = false, length = 254) public String email;
    @Column(name = "party_type", nullable = false, length = 16) public String partyType;
    @Column(name = "party_id", nullable = false) public Long partyId;
    @Column(name = "name", length = 200) public String name;
    @Column(name = "created_by", nullable = false, length = 100) public String createdBy;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
    /** The mailbox whose conversation the link was made in; removing the example mailbox removes its links. */
    @Column(name = "source_mailbox_id") public Long sourceMailboxId;
}
