package be.enrosed.push;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** Web-push plumbing: registered devices and our own VAPID key pair. */
public final class PushEntities {

    private PushEntities() {}

    /** One row per device/browser that asked for notifications. */
    @Entity
    @Table(name = "push_subscription")
    public static class PushSubscriptionEntity
            extends io.quarkus.hibernate.orm.panache.PanacheEntityBase {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        @Column(nullable = false, length = 1000, unique = true)
        public String endpoint;
        @Column(nullable = false, length = 200)
        public String p256dh;
        @Column(nullable = false, length = 100)
        public String auth;
        @Column(length = 300)
        public String userAgent;
        /** Who registered the device; a creator does not need a push about their own action. */
        @Column(length = 80)
        public String username;
        public Instant createdAt = Instant.now();
        /** HTTP status of the most recent delivery attempt; null before the first. */
        public Integer lastStatus;
        public Instant lastAt;
        /**
         * Which app asked: null for the ERP, MAIL for the mail app (/mail), whose phones get the mail app's news and
         * not the ERP's. prefs: what that app wants to hear (words separated by commas). environment: where the
         * phone asked; the mail app only sends to phones that asked on this very environment, so a copy of
         * production's rows on test never rings a real phone.
         */
        @Column(name = "app", length = 16)
        public String app;
        @Column(name = "prefs", length = 200)
        public String prefs;
        @Column(name = "environment", length = 64)
        public String environment;
    }

    /**
     * The VAPID key pair, generated once at first use and kept in the
     * database: the repository stays free of secrets and every deploy of
     * the same database keeps the same identity, so subscriptions survive.
     */
    @Entity
    @Table(name = "push_keys")
    public static class PushKeysEntity
            extends io.quarkus.hibernate.orm.panache.PanacheEntityBase {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        @Column(nullable = false, length = 200)
        public String publicKey;
        @Column(nullable = false, length = 100)
        public String privateKey;
    }
}
