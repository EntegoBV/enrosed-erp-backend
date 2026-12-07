package be.enrosed.inbox;

import be.enrosed.inbox.demo.DemoSeeder;
import be.enrosed.inbox.gmail.GmailClient;
import be.enrosed.inbox.gmail.GmailException;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.audit.ActivityLogService;
import be.enrosed.shared.security.AdminIdentityProvider;
import be.enrosed.shared.security.CurrentActor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static be.enrosed.inbox.InboxDtos.*;

/**
 * Connecting, setting up and removing mailboxes. A mailbox is changed or removed only by the staff member who
 * connected it (TEAM visibility shares the mail, not the mailbox); the example mailbox may be removed by anyone.
 */
@ApplicationScoped
public class InboxMailboxService {
    private static final Logger LOG = Logger.getLogger(InboxMailboxService.class);
    private static final String ENTITY = "INBOX_MAILBOX";

    @Inject CurrentActor actor;
    @Inject AdminIdentityProvider names;
    @Inject InboxConfig config;
    @Inject InboxCrypto crypto;
    @Inject GmailClient gmail;
    @Inject InboxProviders providers;
    @Inject InboxSyncJob sync;
    @Inject InboxService inbox;
    @Inject DemoSeeder demo;
    @Inject Instance<ActivityLogService> activity;
    @Inject ObjectMapper json;
    @Inject EntityManager em;

    private String me() {
        return actor.current().username();
    }

    @Transactional
    public Mailboxes list() {
        String me = me();
        List<InboxMailboxEntity> boxes = inbox.visibleMailboxes(me);
        Map<Long, Long> counts = threadCounts(boxes.stream().map(box -> box.id).toList());
        List<Mailbox> items = boxes.stream().map(box -> dto(box, me, counts.getOrDefault(box.id, 0L))).toList();
        return new Mailboxes(config.googleConfigured(), config.redirectUri(), config.demoAvailable(), items);
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Long> threadCounts(List<Long> ids) {
        Map<Long, Long> counts = new HashMap<>();
        if (ids.isEmpty()) return counts;
        for (Object[] row : (List<Object[]>) em.createQuery(
                "select t.mailboxId, count(t) from InboxThreadEntity t where t.mailboxId in :ids group by t.mailboxId")
                .setParameter("ids", ids).getResultList()) {
            counts.put((Long) row[0], (Long) row[1]);
        }
        return counts;
    }

    private Mailbox dto(InboxMailboxEntity box, String me, long threadCount) {
        return new Mailbox(box.id, box.email, box.displayName, box.provider, box.status, box.statusDetail,
                box.ownerUsername, names.displayNameFor(box.ownerUsername), box.visibility, box.ownerUsername.equals(me),
                box.lastSyncAt, box.backfillDone, threadCount, box.signatureText, box.erpSender);
    }

    private Mailbox dto(long id, String me) {
        InboxMailboxEntity box = inbox.visibleMailbox(id, me);
        return dto(box, me, threadCounts(List.of(id)).getOrDefault(id, 0L));
    }

    /* --------------------------------------------------------------- Google */

    public StartAnswer startGoogle() {
        if (!config.googleConfigured()) {
            throw new BusinessRuleException("Google is op de server nog niet ingesteld. Volg eerst de uitleg bij Mailboxen.");
        }
        return new StartAnswer(gmail.authorisationUrl(crypto.newState(me())));
    }

    /**
     * Google sends the browser back here. Only a valid state is trusted (it names the staff member who started); the
     * outcome travels back as one word, never with token or error detail.
     */
    public String callback(String code, String state, String error) {
        String username = crypto.consumeState(state);
        if (username == null) return "fout";
        if (error != null && !error.isBlank()) return "access_denied".equals(error.strip()) ? "geweigerd" : "fout";
        if (code == null || code.isBlank() || code.length() > 2000 || !config.googleConfigured()) return "fout";
        try {
            GmailClient.Tokens tokens = gmail.exchangeCode(code.strip());
            JsonNode profile = gmail.getWithToken(tokens.accessToken(), "/gmail/v1/users/me/profile");
            String email = profile.path("emailAddress").asText("").strip().toLowerCase(Locale.ROOT);
            if (email.isEmpty() || email.length() > 254 || !email.contains("@")) return "fout";
            List<String> aliases = new ArrayList<>();
            String signature = null;
            String sendAsName = null;
            try {
                JsonNode sendAs = gmail.getWithToken(tokens.accessToken(), "/gmail/v1/users/me/settings/sendAs");
                for (JsonNode alias : sendAs.path("sendAs")) {
                    String address = alias.path("sendAsEmail").asText("").strip().toLowerCase(Locale.ROOT);
                    if (!address.isEmpty() && !aliases.contains(address)) aliases.add(address);
                    if (alias.path("isPrimary").asBoolean(false) || alias.path("isDefault").asBoolean(false)) {
                        if (signature == null) signature = MailHtml.plainTextOf(alias.path("signature").asText(""));
                        if (sendAsName == null && !alias.path("displayName").asText("").isBlank()) {
                            sendAsName = alias.path("displayName").asText().strip();
                        }
                    }
                }
            } catch (GmailException ignored) {
                /* Aliases and signature are a convenience; the connection itself works without them. */
            }
            String refreshEnc = tokens.refreshToken() == null ? null : crypto.encrypt(tokens.refreshToken());
            String aliasesJson = json.writeValueAsString(aliases);
            String finalSignature = signature;
            String finalName = sendAsName;
            Long id = QuarkusTransaction.requiringNew().call(() ->
                    connect(email, username, refreshEnc, aliasesJson, finalSignature, finalName));
            if (id == null) return "fout";
            gmail.remember(id, tokens);
            return "ok";
        } catch (GmailException failure) {
            LOG.warnf("Inbox: koppelen met Google mislukt (%s)", failure.code());
            return "fout";
        } catch (Exception failure) {
            LOG.warnf("Inbox: koppelen met Google mislukt (%s)", failure.getClass().getSimpleName());
            return "fout";
        }
    }

    /** Creates the mailbox, or reconnects the one with this address and keeps its mail. Null when it failed. */
    private Long connect(String email, String username, String refreshEnc, String aliasesJson, String signature,
                         String sendAsName) {
        Instant now = Instant.now();
        InboxMailboxEntity mailbox = InboxMailboxEntity.find("email", email).firstResult();
        if (mailbox != null && mailbox.isDemo()) return null;
        if (refreshEnc == null) {
            /* Google gave no lasting access (the grant existed already and consent was skipped). */
            if (mailbox != null) {
                mailbox.status = InboxMailboxEntity.NEEDS_RECONNECT;
                mailbox.statusDetail = "Google gaf geen blijvende toegang. Verwijder de toegang van het ERP in het "
                        + "Google-account en koppel de mailbox opnieuw.";
                mailbox.updatedAt = now;
            }
            return null;
        }
        boolean created = mailbox == null;
        if (created) {
            mailbox = new InboxMailboxEntity();
            mailbox.provider = InboxMailboxEntity.GMAIL;
            mailbox.email = email;
            mailbox.displayName = ThreadStore.cut(sendAsName, 160);
            mailbox.ownerUsername = username;
            mailbox.visibility = InboxMailboxEntity.TEAM;
            mailbox.backfillDone = false;
            mailbox.createdAt = now;
        }
        if (!created) {
            /* Mail may have arrived while it was disconnected: start from Google's current position and let the
               backfill read the conversations again (also the ones we have). */
            mailbox.historyId = null;
        }
        mailbox.refreshTokenEnc = refreshEnc;
        mailbox.status = InboxMailboxEntity.CONNECTED;
        mailbox.statusDetail = null;
        mailbox.lastSyncError = null;
        mailbox.aliases = aliasesJson;
        if ((mailbox.signatureText == null || mailbox.signatureText.isBlank()) && signature != null) {
            mailbox.signatureText = ThreadStore.cut(signature, 2000);
        }
        mailbox.updatedAt = now;
        mailbox.persist();
        if (activity != null && activity.isResolvable()) {
            activity.get().record(created ? ActivityLogService.ACTION_CREATED : ActivityLogService.ACTION_UPDATED, ENTITY,
                    String.valueOf(mailbox.id), "Mailbox " + mailbox.id,
                    (created ? "Mailbox gekoppeld door " : "Mailbox opnieuw gekoppeld door ") + names.displayNameFor(username));
        }
        return mailbox.id;
    }

    /* -------------------------------------------------------------- changes */

    @Transactional
    public Mailbox update(long id, JsonNode change) {
        String me = me();
        InboxMailboxEntity mailbox = inbox.visibleMailbox(id, me);
        if (!mailbox.ownerUsername.equals(me)) {
            throw new BusinessRuleException("Alleen wie de mailbox koppelde kan de instellingen ervan wijzigen.");
        }
        if (change == null || !change.isObject()) throw new BadRequestException("Er ontbreken wijzigingen.");
        if (change.has("visibility")) {
            String visibility = change.path("visibility").asText("").strip().toUpperCase(Locale.ROOT);
            if (!InboxMailboxEntity.TEAM.equals(visibility) && !InboxMailboxEntity.OWNER.equals(visibility)) {
                throw new BadRequestException("Onbekende zichtbaarheid.");
            }
            mailbox.visibility = visibility;
            /* A private mailbox does not carry the company's customer mail. */
            if (InboxMailboxEntity.OWNER.equals(visibility)) mailbox.erpSender = false;
        }
        if (change.has("erpSender")) {
            boolean on = change.get("erpSender").asBoolean(false);
            if (on) {
                if (!InboxMailboxEntity.TEAM.equals(mailbox.visibility)) {
                    throw new BusinessRuleException("Alleen een mailbox die iedereen ziet kan offertes en facturen versturen.");
                }
                if (!InboxMailboxEntity.CONNECTED.equals(mailbox.status)) {
                    throw new BusinessRuleException("Koppel de mailbox eerst opnieuw.");
                }
                /* One mailbox at a time: the choice moves here. */
                InboxMailboxEntity.update("erpSender = false where erpSender = true and id <> ?1", mailbox.id);
                InboxMailboxEntity.flush();
            }
            mailbox.erpSender = on;
            if (activity != null && activity.isResolvable()) {
                activity.get().record(ActivityLogService.ACTION_UPDATED, ENTITY, String.valueOf(mailbox.id), "Mailbox " + mailbox.id,
                        on ? "Verstuurt voortaan de klantmail van het ERP" : "Verstuurt de klantmail van het ERP niet meer");
            }
        }
        if (change.has("signature")) {
            String signature = change.get("signature").isNull() ? null : change.get("signature").asText().replace("\r\n", "\n").strip();
            if (signature != null && signature.length() > 2000) throw new BadRequestException("De handtekening is te lang.");
            mailbox.signatureText = signature == null || signature.isEmpty() ? null : signature;
        }
        if (change.has("displayName")) {
            String name = change.get("displayName").isNull() ? null : change.get("displayName").asText().strip();
            if (name != null && name.length() > 160) throw new BadRequestException("De naam is te lang.");
            if (name != null && name.matches(".*[\\r\\n\"<>].*")) throw new BadRequestException("De naam bevat ongeldige tekens.");
            mailbox.displayName = name == null || name.isEmpty() ? null : name;
        }
        mailbox.updatedAt = Instant.now();
        return dto(mailbox, me, threadCounts(List.of(id)).getOrDefault(id, 0L));
    }

    /** Runs one tick at once, synchronously; the answer shows the mailbox after it. */
    public Mailbox syncNow(long id) {
        String me = me();
        InboxMailboxEntity mailbox = QuarkusTransaction.requiringNew().call(() -> inbox.visibleMailbox(id, me));
        if (InboxMailboxEntity.GMAIL.equals(mailbox.provider) && !config.googleConfigured()) {
            throw new BusinessRuleException("Google is op de server nog niet ingesteld.");
        }
        if (!InboxMailboxEntity.CONNECTED.equals(mailbox.status)) {
            throw new BusinessRuleException("Koppel de mailbox eerst opnieuw.");
        }
        sync.runOnce(id, mailbox.provider);
        return QuarkusTransaction.requiringNew().call(() -> dto(id, me));
    }

    public void remove(long id) {
        String me = me();
        InboxMailboxEntity mailbox = QuarkusTransaction.requiringNew().call(() -> inbox.visibleMailbox(id, me));
        if (!mailbox.isDemo() && !mailbox.ownerUsername.equals(me)) {
            throw new BusinessRuleException("Alleen wie de mailbox koppelde kan ze verwijderen.");
        }
        /* Give Google the access back first (best effort, outside the transaction); the rows go regardless. */
        providers.of(mailbox).disconnect(mailbox);
        QuarkusTransaction.requiringNew().run(() -> {
            deleteRows(id);
            /* Links made in the example mailbox's conversations go with it; links made in a real mailbox stay
               (they are about real people), only the reference to the mailbox is cleared. */
            if (mailbox.isDemo()) InboxContactEntity.delete("sourceMailboxId", id);
            else InboxContactEntity.update("sourceMailboxId = null where sourceMailboxId = ?1", id);
            if (activity != null && activity.isResolvable()) {
                activity.get().record(ActivityLogService.ACTION_DELETED, ENTITY, String.valueOf(id), "Mailbox " + id,
                        mailbox.isDemo() ? "Voorbeeldmailbox verwijderd" : "Mailbox verwijderd");
            }
        });
    }

    /** Attachments, messages, threads, then the mailbox: explicit, in that order, the same on H2 and PostgreSQL. */
    static void deleteRows(long mailboxId) {
        /* Waits for a store that is running for this mailbox (it holds a shared lock) and keeps new ones out. */
        InboxMailboxEntity.findById(mailboxId, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        InboxAttachmentEntity.delete("messageId in (select m.id from InboxMessageEntity m where m.mailboxId = ?1)", mailboxId);
        /* Notes and tasks made in these conversations: the ones about a party stay with the party, the others go. */
        InboxNoteEntity.delete("partyId is null and threadId in (select t.id from InboxThreadEntity t where t.mailboxId = ?1)", mailboxId);
        InboxNoteEntity.update("threadId = null where threadId in (select t.id from InboxThreadEntity t where t.mailboxId = ?1)", mailboxId);
        InboxTaskEntity.update("threadId = null where threadId in (select t.id from InboxThreadEntity t where t.mailboxId = ?1)", mailboxId);
        InboxMessageEntity.delete("mailboxId", mailboxId);
        InboxThreadEntity.delete("mailboxId", mailboxId);
        InboxMailboxEntity.delete("id", mailboxId);
    }

    /* ----------------------------------------------------------------- demo */

    /**
     * The example mailbox lives only where it is offered (a developer's machine, or INBOX_DEMO=true). Anywhere else one
     * that was made earlier goes at start-up, with its made-up conversations and the links made in them, exactly as
     * "Verwijderen" on the Mailboxen screen does. Never stops the start: a failure is one log line.
     */
    void removeExampleWhereNotOffered(@jakarta.enterprise.event.Observes io.quarkus.runtime.StartupEvent start) {
        if (config.demoAvailable()) return;
        try {
            List<Long> ids = QuarkusTransaction.requiringNew().call(() -> InboxMailboxEntity
                    .<InboxMailboxEntity>list("provider", InboxMailboxEntity.DEMO).stream().map(box -> box.id).toList());
            for (Long id : ids) {
                QuarkusTransaction.requiringNew().run(() -> {
                    deleteRows(id);
                    InboxContactEntity.delete("sourceMailboxId", id);
                });
                LOG.infof("Inbox: de voorbeeldmailbox %d is verwijderd (ze wordt hier niet aangeboden)", id);
            }
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: de voorbeeldmailbox kon niet worden verwijderd (%s)", failure.getClass().getSimpleName());
        }
    }

    @Transactional
    public Mailbox createDemo() {
        if (!config.demoAvailable()) throw new BusinessRuleException("De voorbeeldmailbox is hier niet beschikbaar.");
        if (InboxMailboxEntity.count("provider = ?1 or email = ?2", InboxMailboxEntity.DEMO, DemoSeeder.ADDRESS) > 0) {
            throw new BusinessRuleException("Er is al een voorbeeldmailbox.");
        }
        String me = me();
        InboxMailboxEntity mailbox = demo.create(me);
        if (activity != null && activity.isResolvable()) {
            activity.get().record(ActivityLogService.ACTION_CREATED, ENTITY, String.valueOf(mailbox.id), "Mailbox " + mailbox.id,
                    "Voorbeeldmailbox aangemaakt");
        }
        InboxThreadEntity.flush();
        return dto(mailbox, me, threadCounts(List.of(mailbox.id)).getOrDefault(mailbox.id, 0L));
    }

    @Transactional
    public void demoMail(long id) {
        InboxMailboxEntity mailbox = inbox.visibleMailbox(id, me());
        if (!mailbox.isDemo()) throw new BusinessRuleException("Dit kan alleen in de voorbeeldmailbox.");
        demo.newMail(mailbox);
    }
}
