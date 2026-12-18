package be.enrosed.inbox;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * What a chat carries of its own. A chat is every conversation with one correspondent: the party the conversations are
 * linked to, else the address of someone nobody linked yet. It is a view over inbox_thread, so most chats have no row
 * here; a row appears when someone marks the chat Afgehandeld or asks to always translate it.
 *
 * chatKey: the party type in lower case with its id ("customer-12", "supplier-3", "prospect-9", "contact-4"), or
 * "e-" + the lower-case address ("e-rick@esta.nl"). archivedAt: the newest incoming mail (else the newest mail) the chat held when someone marked it
 * Afgehandeld, never later than the newest mail the app showed him then (seenAt); the chat stays Afgehandeld until a mail comes in that is newer than that.
 */
@Entity
@Table(name = "inbox_chat")
/* Round 9: only changed columns are written, so Afgehandeld, "Altijd vertalen" and the pin, set by different people
   in the same moment, cannot write an older value of one another back. */
@org.hibernate.annotations.DynamicUpdate
public class InboxChatEntity extends PanacheEntityBase {
    @Id @Column(name = "chat_key", length = 300) public String chatKey;
    @Column(name = "archived_at") public Instant archivedAt;
    @Column(name = "archived_by", length = 100) public String archivedBy;
    @Column(name = "auto_translate", nullable = false) public boolean autoTranslate;
    @Column(name = "updated_at", nullable = false) public Instant updatedAt;
    /* Round 9, fast (docs/migrations/2026-12-10/inbox-round9-fast-postgresql.sql): Vastmaken, for the whole team. */
    @Column(name = "pinned_at") public Instant pinnedAt;
    @Column(name = "pinned_by", length = 100) public String pinnedBy;
}
