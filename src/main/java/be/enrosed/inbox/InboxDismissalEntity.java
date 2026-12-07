package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/** A follow-up proposal someone waved away ("niet nodig"): it does not come back, for anyone. */
@Entity
@Table(name = "inbox_dismissal", uniqueConstraints = @UniqueConstraint(name = "uk_inbox_dismissal_key", columnNames = "dismissal_key"))
public class InboxDismissalEntity extends PanacheEntityBase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "dismissal_key", nullable = false, length = 160) public String dismissalKey;
    @Column(name = "username", nullable = false, length = 100) public String username;
    @Column(name = "dismissed_at", nullable = false) public Instant dismissedAt;
}
