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
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Personal sorting only. A label never changes the shared mailbox, a customer record or a payment. */
@Path("/api/inbox/categories")
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class ChatCategoryResource {
    private static final Set<String> CHOICES = Set.of("sales", "payments", "tica", "esta", "containers", "other");
    public record Input(List<String> keys, String category) {}
    public record Categories(Map<String, String> categories) {}
    @Inject InboxService inbox;
    @Inject EntityManager em;

    @GET
    @Transactional
    public Response get() {
        return InboxResource.noStore(new Categories(read(em.find(InboxSettingEntity.class, key()))));
    }

    @POST
    @Transactional
    public Response change(Input input) {
        if (input == null || input.keys() == null || input.keys().isEmpty() || input.keys().size() > 200
                || input.category() == null || !("auto".equals(input.category()) || CHOICES.contains(input.category()))) {
            throw new BadRequestException("Kies een categorie en maximaal 200 gesprekken.");
        }
        TreeSet<String> targets = new TreeSet<>();
        for (String id : input.keys()) {
            if (id == null || id.length() > 300 || id.chars().anyMatch(Character::isISOControl)) {
                throw new BadRequestException("Ongeldig gesprek.");
            }
            targets.add(InboxChats.Key.parse(id).text());
        }
        InboxSettingEntity row = MailUserSetting.lock(em, key());
        Map<String, String> labels = read(row);
        for (String id : targets) {
            if ("auto".equals(input.category())) labels.remove(id);
            else labels.put(id, input.category());
        }
        row.value = labels.entrySet().stream().map(e -> e.getKey() + "\t" + e.getValue()).collect(Collectors.joining("\n"));
        return InboxResource.noStore(new Categories(labels));
    }

    private String key() {
        return MailUserSetting.key("chat-categories", inbox.me());
    }

    /** 2026-12-15, categories: one person's choices, chat key to category (MailBoard, MailBills). */
    static Map<String, String> of(EntityManager em, String username) {
        return read(em.find(InboxSettingEntity.class, MailUserSetting.key("chat-categories", username)));
    }

    /**
     * 2026-12-15: every person's choice for a chat goes along when the chat's key changes (linked to a relation or
     * taken off it); a choice already made for the new key stays.
     */
    static void move(EntityManager em, String from, String to) {
        List<InboxSettingEntity> rows = em.createQuery("select s from InboxSettingEntity s where s.name like 'chat-categories:%'"
                        + " and s.value like :line", InboxSettingEntity.class)
                .setParameter("line", "%" + from.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "\t%")
                .setLockMode(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE).getResultList();
        for (InboxSettingEntity row : rows) {
            Map<String, String> labels = read(row);
            String category = labels.remove(from);
            if (category == null) continue;
            labels.putIfAbsent(to, category);
            row.value = labels.entrySet().stream().map(e -> e.getKey() + "\t" + e.getValue()).collect(Collectors.joining("\n"));
        }
    }

    /** The stored value, for the change token. */
    static String mark(EntityManager em, String username) {
        InboxSettingEntity row = em.find(InboxSettingEntity.class, MailUserSetting.key("chat-categories", username));
        return row == null || row.value == null ? "" : row.value;
    }

    private static Map<String,String> read(InboxSettingEntity row) {
        Map<String,String> labels = new TreeMap<>();
        if (row != null && row.value != null) {
            row.value.lines().forEach(line -> {
                int pos = line.indexOf('\t');
                if (pos > 0 && CHOICES.contains(line.substring(pos + 1))) {
                    labels.put(line.substring(0, pos), line.substring(pos + 1));
                }
            });
        }
        return labels;
    }
}
