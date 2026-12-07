package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.*;
import java.time.Instant;
import java.time.LocalDate;

/** One connected mailbox (a Gmail account, or the example mailbox). The refresh token is only ever stored encrypted. */
@Entity
@Table(name = "inbox_mailbox", uniqueConstraints = @UniqueConstraint(name = "uk_inbox_mailbox_email", columnNames = "email"))
public class InboxMailboxEntity extends PanacheEntityBase {
    public static final String GMAIL = "GMAIL";
    public static final String DEMO = "DEMO";
    public static final String TEAM = "TEAM";
    public static final String OWNER = "OWNER";
    public static final String CONNECTED = "CONNECTED";
    public static final String NEEDS_RECONNECT = "NEEDS_RECONNECT";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) public Long id;
    @Column(name = "provider", nullable = false, length = 16) public String provider;
    @Column(name = "email", nullable = false, length = 254) public String email;
    @Column(name = "display_name", length = 160) public String displayName;
    @Column(name = "owner_username", nullable = false, length = 100) public String ownerUsername;
    @Column(name = "visibility", nullable = false, length = 16) public String visibility;
    @Column(name = "status", nullable = false, length = 24) public String status;
    @Column(name = "status_detail", length = 500) public String statusDetail;
    @Column(name = "refresh_token_enc", columnDefinition = "text") public String refreshTokenEnc;
    /** JSON array of the mailbox's own send-as addresses, lower case. */
    @Column(name = "aliases", columnDefinition = "text") public String aliases;
    @Column(name = "signature_text", columnDefinition = "text") public String signatureText;
    /** Gmail's "send mail as" identities: JSON array of {email, name, primary, isDefault}; read through InboxSenders. */
    @Column(name = "send_as", columnDefinition = "text") public String sendAs;
    @Column(name = "send_as_at") public Instant sendAsAt;
    /** Sync ticks that failed in a row (null = none) and the moment before which no new tick is tried. */
    @Column(name = "sync_failures") public Integer syncFailures;
    @Column(name = "sync_retry_at") public Instant syncRetryAt;
    /** The one mailbox the ERP's customer mail leaves through (MailboxRoute); a team mailbox, chosen by its owner. */
    @Column(name = "erp_sender", nullable = false) public boolean erpSender;
    @Column(name = "history_id", length = 40) public String historyId;
    @Column(name = "backfill_page_token", length = 400) public String backfillPageToken;
    @Column(name = "backfill_done", nullable = false) public boolean backfillDone;
    @Column(name = "backfill_after") public LocalDate backfillAfter;
    @Column(name = "last_sync_at") public Instant lastSyncAt;
    @Column(name = "last_sync_error", length = 500) public String lastSyncError;
    @Column(name = "created_at", nullable = false) public Instant createdAt;
    @Column(name = "updated_at", nullable = false) public Instant updatedAt;

    public boolean isDemo() {
        return DEMO.equals(provider);
    }
}
