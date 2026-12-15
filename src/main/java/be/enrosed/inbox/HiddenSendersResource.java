package be.enrosed.inbox;

import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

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
        InboxSettingEntity row = MailUserSetting.lock(em, key);
        TreeSet<String> emails = new TreeSet<>(senders(row).emails());
        if (input.hidden()) emails.add(email);
        else emails.remove(email);
        row.value = String.join("\n", emails);
        return InboxResource.noStore(new Senders(List.copyOf(emails)));
    }

    private static Senders senders(InboxSettingEntity row) {
        return new Senders(row == null || row.value == null ? List.of() : row.value.lines().toList());
    }

    /** 2026-12-15, categories: one person's hidden senders, lower case (MailBoard, MailBills). */
    static java.util.Set<String> of(EntityManager em, String username) {
        return new TreeSet<>(senders(em.find(InboxSettingEntity.class, key(username))).emails());
    }

    static String key(String username) {
        return MailUserSetting.key("hidden-senders", username);
    }
}
