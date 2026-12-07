package be.enrosed.inbox;

import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.shared.BusinessRuleException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The addresses a mailbox can send from, kept true (Emre, 2026-12-07: "emre@enrosed.com en berat@enrosed.com als
 * alias dit moet ook kunnen geselecteerd worden"). Gmail's "send mail as" list is read when a mailbox is connected,
 * on "Nu bijwerken" and, after a sync tick, when the stored list is older than
 * enrosed.inbox.gmail.send-as-refresh-hours. It is kept in inbox_mailbox.send_as (read through InboxSenders) and, as
 * the plain list of addresses it always was, in aliases. Which address a mail leaves from is decided where it is
 * sent (InboxSenders.find); this class makes the list true and keeps each staff member's own choice, "Mijn afzender".
 *
 * Reading the list is never worth a mailbox: a failure is logged by its code and tried again later. It never goes
 * the way of a failed sync: no NEEDS_RECONNECT, no count on the mailbox.
 */
@ApplicationScoped
public class InboxSendAs {
    private static final Logger LOG = Logger.getLogger(InboxSendAs.class);
    /** inbox_setting name of a staff member's own sender: this prefix and the username; the value is the address. */
    public static final String PREFERRED_PREFIX = "sender:";
    private static final Duration AFTER_FAILURE = Duration.ofHours(1);

    /** An address the caller may send from and the mailbox it belongs to (chat-api.ts, ChatSender). */
    public record Item(long mailboxId, String email, String name) {}

    /** chat-api.ts, ChatSenders. preferred: the caller's own choice; null = no choice, or one that no mailbox offers now. */
    public record Senders(List<Item> items, String preferred) {}

    public record PreferredInput(String email) {}

    @Inject InboxService inbox;
    @Inject InboxProviders providers;
    @Inject InboxConfig config;
    @Inject ObjectMapper json;

    /** After a read that failed: not again in a tick before this moment. In memory; a restart simply tries once more. */
    private final Map<Long, Instant> notBefore = new ConcurrentHashMap<>();

    public static String preferredKey(String username) {
        return PREFERRED_PREFIX + username;
    }

    /* ------------------------------------------------------------ the list */

    /** After a sync tick that worked: reads the list again when the stored one has grown old. readAt: when it was read last. */
    public void refreshIfDue(long mailboxId, Instant readAt) {
        Instant now = Instant.now();
        if (readAt != null && readAt.plus(config.sendAsRefresh()).isAfter(now)) return;
        Instant wait = notBefore.get(mailboxId);
        if (wait != null && wait.isAfter(now)) return;
        refresh(mailboxId);
    }

    /**
     * Reads the list from the mailbox's provider and stores it. Never throws, and never marks the mailbox: whatever
     * Google answers here, the mailbox stays connected and its sync goes on. A mailbox that waits out a failed tick
     * is left alone: Google asked for quiet, and this list can wait.
     * The provider is called outside any transaction; callers must not be in one.
     */
    public void refresh(long mailboxId) {
        try {
            InboxMailboxEntity mailbox = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity.findById(mailboxId));
            if (mailbox == null || !InboxMailboxEntity.CONNECTED.equals(mailbox.status)
                    || SyncBackoff.waiting(mailbox.syncRetryAt, Instant.now())) {
                return;
            }
            RemoteMail.SendAs found = providers.of(mailbox).sendAs(mailbox);
            if (found == null) return;
            Instant now = Instant.now();
            /* On the copy that was read: it says what to write. */
            boolean changed = keep(mailbox, found, now);
            QuarkusTransaction.requiringNew().run(() -> {
                /* Only these columns, never the row as it was read a moment ago: a sync tick of this mailbox may be
                   moving its history position at this very moment, and a whole-row write would put the old one back. */
                if (changed) {
                    InboxMailboxEntity.update("sendAs = ?1, aliases = ?2, sendAsAt = ?3, updatedAt = ?4 where id = ?5",
                            mailbox.sendAs, mailbox.aliases, now, now, mailboxId);
                } else {
                    InboxMailboxEntity.update("sendAsAt = ?1 where id = ?2", now, mailboxId);
                }
            });
            notBefore.remove(mailboxId);
        } catch (GmailException failure) {
            notBefore.put(mailboxId, Instant.now().plus(AFTER_FAILURE));
            LOG.warnf("Inbox: afzenders van mailbox %d niet gelezen (%s)", mailboxId, failure.describe());
        } catch (RuntimeException failure) {
            notBefore.put(mailboxId, Instant.now().plus(AFTER_FAILURE));
            LOG.warnf("Inbox: afzenders van mailbox %d niet gelezen (%s)", mailboxId, failure.getClass().getSimpleName());
        }
    }

    /**
     * Puts a list that was just read on a mailbox (the row being connected, or a copy that only says what to write).
     * True when the list is another one than the mailbox had. A list without one address a mail may leave from
     * changes nothing but the moment: the mailbox's own address always is one, so such an answer says more about the
     * answer than about the mailbox.
     */
    boolean keep(InboxMailboxEntity row, RemoteMail.SendAs found, Instant now) {
        row.sendAsAt = now;
        if (found.identities().isEmpty()) return false;
        String identities = InboxSenders.toJson(json, found.identities());
        String aliases;
        try {
            aliases = json.writeValueAsString(found.aliases());
        } catch (java.io.IOException impossible) {
            aliases = "[]";
        }
        if (identities.equals(row.sendAs) && aliases.equals(row.aliases)) return false;
        row.sendAs = identities;
        row.aliases = aliases;
        row.updatedAt = now;
        return true;
    }

    /* ------------------------------------------------------- for the screens */

    /** Every address the caller can send from: the identities of the connected mailboxes they may see. */
    @Transactional
    public Senders senders() {
        return senders(inbox.me());
    }

    /**
     * "Mijn afzender": the address this staff member's mail leaves from when the other side did not write to another
     * one of ours. Null clears the choice; an address none of their connected mailboxes can send as is refused.
     */
    @Transactional
    public Senders setPreferred(PreferredInput input) {
        if (input == null) throw new BadRequestException("Er ontbreekt een adres.");
        String me = inbox.me();
        String email = input.email() == null || input.email().isBlank() ? null
                : input.email().strip().toLowerCase(Locale.ROOT);
        InboxSettingEntity choice = InboxSettingEntity.findById(preferredKey(me));
        if (email == null) {
            if (choice != null) choice.delete();
            return senders(me);
        }
        if (senders(me).items().stream().noneMatch(item -> item.email().equals(email))) {
            throw new BusinessRuleException("Vanaf dit adres kan geen van je mailboxen versturen.");
        }
        if (choice == null) {
            choice = new InboxSettingEntity();
            choice.name = preferredKey(me);
        }
        choice.value = email;
        choice.persist();
        return senders(me);
    }

    private Senders senders(String me) {
        List<Item> items = new ArrayList<>();
        for (InboxMailboxEntity box : inbox.visibleMailboxes(me)) {
            if (!InboxMailboxEntity.CONNECTED.equals(box.status)) continue;
            for (InboxSenders.Sender sender : InboxSenders.of(box, json)) {
                items.add(new Item(box.id, sender.email(), sender.name()));
            }
        }
        InboxSettingEntity choice = InboxSettingEntity.findById(preferredKey(me));
        String preferred = choice == null || choice.value == null ? null : choice.value.strip().toLowerCase(Locale.ROOT);
        boolean offered = preferred != null && items.stream().anyMatch(item -> item.email().equals(preferred));
        return new Senders(items, offered ? preferred : null);
    }
}
