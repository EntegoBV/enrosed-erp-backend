package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.hibernate.Session;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/** A personal display preference. Neither the mailbox nor the shared chat is changed. */
@Path("/api/inbox/hidden-senders")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class HiddenSendersResource {
    public record Input(String email, Boolean hidden) {}
    public record Senders(List<String> emails) {}

    @Inject InboxService inbox;
    @Inject EntityManager em;

    @GET
    @Transactional
    public Response get() {
        return InboxResource.noStore(senders(em.find(InboxSettingEntity.class, key(inbox.me()))));
    }

    @POST
    @Transactional
    public Response change(Input input) {
        if (input == null || input.hidden() == null || input.email() == null || input.email().length() > 320
                || input.email().chars().anyMatch(Character::isISOControl)) {
            throw new BadRequestException("Geef een afzender en een zichtbaarheid op.");
        }
        String email = input.email().strip().toLowerCase(Locale.ROOT);
        if (email.contains("*") || !email.equals(MailAddresses.validRecipient(email))) {
            throw new BadRequestException("Geef één geldig e-mailadres op.");
        }
        String key = key(inbox.me());
        InboxSettingEntity row = em.find(InboxSettingEntity.class, key, LockModeType.PESSIMISTIC_WRITE);
        if (row == null) {
            if (!input.hidden()) return InboxResource.noStore(new Senders(List.of()));
            // Two devices may create the first preference concurrently.
            em.unwrap(Session.class).createMutationQuery("""
                    insert into InboxSettingEntity (name, value) values (:name, '')
                    on conflict do nothing
                    """).setParameter("name", key).executeUpdate();
            row = em.find(InboxSettingEntity.class, key, LockModeType.PESSIMISTIC_WRITE);
        }
        TreeSet<String> emails = new TreeSet<>(senders(row).emails());
        if (input.hidden()) emails.add(email);
        else emails.remove(email);
        row.value = String.join("\n", emails);
        return InboxResource.noStore(new Senders(List.copyOf(emails)));
    }

    private static Senders senders(InboxSettingEntity row) {
        return new Senders(row == null || row.value == null ? List.of() : row.value.lines().toList());
    }

    // Staff names can exceed the 80-character setting key. Never truncate an identity.
    private static String key(String username) {
        if (username == null || username.isBlank()) throw new jakarta.ws.rs.ForbiddenException();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(username.getBytes(StandardCharsets.UTF_8));
            return "hidden-senders:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
