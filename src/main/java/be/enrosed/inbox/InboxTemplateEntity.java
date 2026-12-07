package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * An answer staff send often, per language: the text with {naam}, {bedrijf}, {nummer} and {ik} to fill in. topic (an
 * InboxInsights code) says which kind of mail it answers, so the conversation can offer it by itself.
 */
@Entity
@Table(name = "inbox_template")
public class InboxTemplateEntity extends PanacheEntityBase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "title", nullable = false, length = 120) public String title;
    @Column(name = "language", length = 8) public String language;
    @Column(name = "topic", length = 24) public String topic;
    @Column(name = "body", nullable = false, columnDefinition = "text") public String body;
    @Column(name = "position", nullable = false) public int position;
    @Column(name = "created_by", length = 100) public String createdBy;
    @Column(name = "updated_at", nullable = false) public Instant updatedAt;
    /** JSON object language -> text: this template in other languages, made on first use and kept. */
    @Column(name = "translations", columnDefinition = "text") public String translations;
}
