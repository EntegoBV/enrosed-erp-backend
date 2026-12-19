package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.*;

/** Provider files stay in the mailbox. Only ERP mail sent outside Gmail keeps the exact outgoing file here. */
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
    /* Round 9, fast (docs/migrations/2026-12-10/inbox-round9-fast-postgresql.sql): the picture's size in pixels once its
       first thumbnail was made (a PDF: its first page at 72 dpi); thumbState NONE when no thumbnail can be made. */
    @Column(name = "width") public Integer width;
    @Column(name = "height") public Integer height;
    @Column(name = "thumb_state", length = 8) public String thumbState;
    @Basic(fetch = FetchType.LAZY)
    @Column(name = "erp_content", length = 33554432) public byte[] erpContent;
}
