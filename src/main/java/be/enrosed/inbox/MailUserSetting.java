package be.enrosed.inbox;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.ws.rs.ForbiddenException;
import org.hibernate.Session;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** A setting belongs to the authenticated user. Never take the owner from the request body. */
final class MailUserSetting {
    private MailUserSetting() {}

    static String key(String prefix, String user) {
        if (user == null || user.isBlank()) throw new ForbiddenException();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(user.getBytes(StandardCharsets.UTF_8));
            return prefix + ":" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Serialize simultaneous edits from two devices, including creation of the first preference. */
    static InboxSettingEntity lock(EntityManager em, String key) {
        InboxSettingEntity row = em.find(InboxSettingEntity.class, key, LockModeType.PESSIMISTIC_WRITE);
        if (row == null) {
            em.unwrap(Session.class).createMutationQuery("""
                    insert into InboxSettingEntity (name, value) values (:name, '')
                    on conflict do nothing
                    """).setParameter("name", key).executeUpdate();
            row = em.find(InboxSettingEntity.class, key, LockModeType.PESSIMISTIC_WRITE);
        }
        return row;
    }
}
