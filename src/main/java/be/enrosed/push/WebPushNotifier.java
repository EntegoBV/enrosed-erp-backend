package be.enrosed.push;

import be.enrosed.push.PushEntities.PushKeysEntity;
import be.enrosed.push.PushEntities.PushSubscriptionEntity;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;
import nl.martijndwars.webpush.Notification;
import nl.martijndwars.webpush.PushService;
import nl.martijndwars.webpush.Utils;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.jce.spec.ECNamedCurveParameterSpec;
import org.jboss.logging.Logger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Sends web-push notifications to every registered device.
 *
 * The phone shows them natively - Android directly, iOS once the app is on
 * the home screen. A {@code kind} travels in the payload so the service
 * worker can do more than show text: a new sale plays the cash register.
 *
 * Sending is fire-and-forget on a worker thread: a dead push endpoint or a
 * slow push service must never slow down or fail the actual work.
 */
@ApplicationScoped
@Startup
public class WebPushNotifier {

    private static final Logger LOG = Logger.getLogger(WebPushNotifier.class);

    private volatile String publicKey;
    private volatile String privateKey;

    @ConfigProperty(name = "enrosed.push.enabled", defaultValue = "true")
    boolean enabled = true;

    public WebPushNotifier() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    /** The base64url public key the browser needs to subscribe. */
    @Transactional
    public synchronized String vapidPublicKey() {
        if (publicKey != null) return publicKey;
        PushKeysEntity keys = PushKeysEntity.<PushKeysEntity>findAll().firstResult();
        if (keys == null) {
            keys = generateKeys();
        }
        publicKey = keys.publicKey;
        privateKey = keys.privateKey;
        return publicKey;
    }

    private PushKeysEntity generateKeys() {
        try {
            ECNamedCurveParameterSpec spec = ECNamedCurveTable.getParameterSpec("prime256v1");
            KeyPairGenerator generator =
                    KeyPairGenerator.getInstance("ECDH", BouncyCastleProvider.PROVIDER_NAME);
            generator.initialize(spec);
            KeyPair pair = generator.generateKeyPair();
            PushKeysEntity keys = new PushKeysEntity();
            keys.publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    Utils.encode((org.bouncycastle.jce.interfaces.ECPublicKey) pair.getPublic()));
            keys.privateKey = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    Utils.encode((org.bouncycastle.jce.interfaces.ECPrivateKey) pair.getPrivate()));
            keys.persist();
            LOG.info("VAPID-sleutels aangemaakt voor pushmeldingen");
            return keys;
        } catch (Exception e) {
            throw new IllegalStateException("VAPID-sleutels aanmaken mislukt", e);
        }
    }

    /** Registers or refreshes one device. */
    @Transactional
    public void subscribe(String endpoint, String p256dh, String auth, String userAgent) {
        subscribe(endpoint, p256dh, auth, userAgent, null);
    }

    @Transactional
    public void subscribe(String endpoint, String p256dh, String auth, String userAgent, String username) {
        subscribe(endpoint, p256dh, auth, userAgent, username, null, null);
    }

    /** The mail app's own registration (/mail-sw.js): app MAIL, with what it wants to hear, bound to this environment. */
    public static final String APP_MAIL = "MAIL";

    /** The environment a phone asks its notifications on: Railway's name for it, or "local". */
    public static String environment() {
        String name = System.getenv("RAILWAY_ENVIRONMENT_NAME");
        return name == null || name.isBlank() ? "local" : name.strip();
    }

    @Transactional
    public void subscribe(String endpoint, String p256dh, String auth, String userAgent, String username, String app,
                          String prefs) {
        PushSubscriptionEntity existing = PushSubscriptionEntity
                .<PushSubscriptionEntity>find("endpoint", endpoint).firstResult();
        if (existing == null) {
            existing = new PushSubscriptionEntity();
            existing.endpoint = endpoint;
        }
        existing.p256dh = p256dh;
        existing.auth = auth;
        existing.userAgent = userAgent;
        existing.username = username == null || username.isBlank() ? existing.username : username;
        if (APP_MAIL.equalsIgnoreCase(app == null ? "" : app.strip())) {
            existing.app = APP_MAIL;
            existing.prefs = prefs == null ? null : prefs.strip().length() > 200 ? prefs.strip().substring(0, 200) : prefs.strip();
            existing.environment = environment();
        }
        existing.persist();
    }

    @Transactional
    public void unsubscribe(String endpoint) {
        PushSubscriptionEntity.delete("endpoint", endpoint);
    }

    public long subscriptionCount() {
        return PushSubscriptionEntity.count();
    }

    /** Fire-and-forget to every device; dead endpoints clean themselves up. */
    public void notifyAll(String kind, String title, String body, String url) {
        notifyAll(kind, title, body, url, null);
    }

    /** Every device except the ones of the person who just did it: they saw it happen. */
    public void notifyAll(String kind, String title, String body, String url, String exceptUsername) {
        if (!enabled) return;
        /* The mail app's phones get the mail app's news (InboxPush), not every sale, purchase and agenda of the ERP. */
        List<PushSubscriptionEntity> subscriptions =
                PushSubscriptionEntity.<PushSubscriptionEntity>listAll().stream()
                        .filter(subscription -> !APP_MAIL.equals(subscription.app))
                        .filter(subscription -> exceptUsername == null || subscription.username == null
                                || !exceptUsername.equalsIgnoreCase(subscription.username))
                        .toList();
        if (subscriptions.isEmpty()) return;
        vapidPublicKey();
        String payload = """
                {"kind":"%s","title":"%s","body":"%s","url":"%s"}"""
                .formatted(escape(kind), escape(title), escape(body), escape(url));
        CompletableFuture.runAsync(() -> deliver(subscriptions, payload));
    }

    /**
     * The mail app's news, to exactly the given phones. Not held back by enrosed.push.enabled: that switch keeps a
     * test environment from ringing production's phones, and the caller (InboxPush) only passes phones that asked
     * for notifications on this very environment. tag: one banner per subject (a newer one replaces it).
     */
    public void notifyDevices(List<PushSubscriptionEntity> subscriptions, String kind, String title, String body,
                              String url, String tag) {
        if (subscriptions == null || subscriptions.isEmpty()) return;
        vapidPublicKey();
        String payload = """
                {"kind":"%s","title":"%s","body":"%s","url":"%s","tag":"%s"}"""
                .formatted(escape(kind), escape(title), escape(body), escape(url), escape(tag));
        CompletableFuture.runAsync(() -> deliver(List.copyOf(subscriptions), payload));
    }

    private void deliver(List<PushSubscriptionEntity> subscriptions, String payload) {
        try {
            PushService sender = new PushService(publicKey, privateKey, "mailto:hello@enrosed.com");
            for (PushSubscriptionEntity subscription : subscriptions) {
                try {
                    var response = sender.send(new Notification(subscription.endpoint,
                            subscription.p256dh, subscription.auth,
                            payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    int status = response.getStatusLine().getStatusCode();
                    record(subscription.endpoint, status);
                    if (status >= 400 && status != 404 && status != 410) {
                        LOG.warnf("Pushmelding geweigerd (%d) voor %s", status,
                                subscription.endpoint.substring(0,
                                        Math.min(48, subscription.endpoint.length())));
                    }
                } catch (Exception e) {
                    record(subscription.endpoint, -1);
                    LOG.warnf("Pushmelding niet afgeleverd: %s", e.getMessage());
                }
            }
        } catch (Exception e) {
            LOG.warnf("Pushdienst niet beschikbaar: %s", e.getMessage());
        }
    }

    /**
     * Bookkeeping from the worker thread: a programmatic transaction,
     * because the interceptor of {@code @Transactional} never sees a
     * self-invocation. Gone endpoints (404/410) leave the table.
     */
    private void record(String endpoint, int status) {
        try {
            io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().run(() -> {
                if (status == 404 || status == 410) {
                    PushSubscriptionEntity.delete("endpoint", endpoint);
                    return;
                }
                PushSubscriptionEntity row = PushSubscriptionEntity
                        .<PushSubscriptionEntity>find("endpoint", endpoint).firstResult();
                if (row != null) {
                    row.lastStatus = status;
                    row.lastAt = java.time.Instant.now();
                    row.persist();
                }
            });
        } catch (Exception e) {
            LOG.debugf("Pushboekhouding niet bijgewerkt: %s", e.getMessage());
        }
    }

    /** The devices as the settings screen lists them. */
    public List<PushSubscriptionEntity> subscriptions() {
        return PushSubscriptionEntity.<PushSubscriptionEntity>listAll();
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ");
    }
}
