package be.enrosed.contact;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Someone the company deals with who is no customer, supplier or prospect: the accountant, a carrier, a bank, a
 * customs agent (Emre, 2026-12-07: "Email boekhouder enzo moet ik ook kunnen toevoegen en ook op mijn erp systeem").
 * The mail app reads these as a fourth kind of relation, CONTACT. email may hold several addresses separated by a
 * comma, semicolon or space, like customer.email.
 */
@Entity
@Table(name = "business_contact")
public class BusinessContactEntity extends PanacheEntityBase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    /** The company, or the person when there is no company. */
    @Column(name = "name", nullable = false, length = 200) public String name;
    /** The person to address there. */
    @Column(name = "person", length = 160) public String person;
    /** What they are to us in a word or two: Boekhouder, Transport, Douane, Bank ... (free text). */
    @Column(name = "role", length = 40) public String role;
    @Column(name = "email", length = 1000) public String email;
    @Column(name = "phone", length = 80) public String phone;
    /** Two letters, lower case (nl, fr, en ...); null when not known. */
    @Column(name = "language", length = 8) public String language;
    @Column(name = "notes", columnDefinition = "text") public String notes;
    @Column(name = "created_by", length = 100) public String createdBy;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
    @Column(name = "updated_at", nullable = false) public Instant updatedAt;
}
