package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Round 9 (package be-fast; docs/migrations/2026-12-10/inbox-round9-fast-postgresql.sql): what someone chose for a
 * sender address, for the whole team: NOTICE ("Naar Meldingen": automatic mail from now on) or PERSON ("Dit is een
 * persoon"). No row: the store judges by itself. email is lower case.
 */
@Entity
@Table(name = "inbox_sender_rule")
public class InboxSenderRuleEntity extends PanacheEntityBase {
    public static final String PERSON = "PERSON";
    public static final String NOTICE = "NOTICE";

    @Id @Column(name = "email", length = 254) public String email;
    @Column(name = "rule", nullable = false, length = 16) public String rule;
    @Column(name = "created_by", nullable = false, length = 100) public String createdBy;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
}
