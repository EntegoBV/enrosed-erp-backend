package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.*;

/** What a mail carries; the bytes stay in the mailbox and are read on request (Gmail attachment ids are not stable). */
@Entity
@Table(name = "inbox_attachment", indexes = @Index(name = "idx_inbox_attachment_message", columnList = "message_id"))
public class InboxAttachmentEntity extends PanacheEntityBase {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "message_id", nullable = false) public Long messageId;
    @Column(name = "part_id", nullable = false, length = 40) public String partId;
    @Column(name = "file_name", nullable = false, length = 300) public String fileName;
    @Column(name = "mime_type", nullable = false, length = 150) public String mimeType;
    @Column(name = "size_bytes", nullable = false) public long sizeBytes;
    @Column(name = "content_id", length = 300) public String contentId;
    @Column(name = "inline_part", nullable = false) public boolean inlinePart;
}
