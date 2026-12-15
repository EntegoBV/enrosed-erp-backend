package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * 2026-12-15, categories: "Afgehandeld" of one bill (MailBills), for the whole team. A table of its own: the mail's
 * bill columns are derived and written again by a later MailSort.VERSION, what a person decided never is. doneAt null:
 * the tick was taken away. A mail of the bill newer than doneAt opens it again.
 */
@Entity
@Table(name = "inbox_bill")
public class InboxBillEntity extends PanacheEntityBase {
    @Id @Column(name = "bill_key", length = 160) public String billKey;
    @Column(name = "done_at") public Instant doneAt;
    @Column(name = "done_by", length = 100) public String doneBy;
    @Column(name = "updated_at", nullable = false) public Instant updatedAt;
}
