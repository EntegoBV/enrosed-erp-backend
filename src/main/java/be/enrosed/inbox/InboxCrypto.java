package be.enrosed.inbox;

import jakarta.enterprise.context.ApplicationScoped;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

/**
 * The two secrets derived from INBOX_TOKEN_KEY: an AES-256-GCM key for the stored refresh tokens and an HMAC key for
 * the OAuth state. Different derivation labels, so one can never be used as the other. Nothing here logs or puts a
 * value in an exception message.
 */
@ApplicationScoped
public class InboxCrypto {
    private static final String PREFIX = "v1.";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final long STATE_SECONDS = 600;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();

    private final InboxConfig config;
    /* Nonces of states already used, until they expire: a state works once (this backend runs as one instance). */
    private final java.util.Map<String, Long> usedNonces = new java.util.concurrent.ConcurrentHashMap<>();

    public InboxCrypto(InboxConfig config) {
        this.config = config;
    }

    public String encrypt(String plain) {
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(cipherKey(), "AES"), new GCMParameterSpec(TAG_BITS, iv));
            byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return PREFIX + B64.encodeToString(ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array());
        } catch (GeneralSecurityException failure) {
            throw new CryptoFailure();
        }
    }

    public String decrypt(String stored) {
        if (stored == null || !stored.startsWith(PREFIX)) throw new CryptoFailure();
        try {
            byte[] all = B64D.decode(stored.substring(PREFIX.length()));
            if (all.length <= IV_BYTES) throw new CryptoFailure();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cipherKey(), "AES"),
                    new GCMParameterSpec(TAG_BITS, all, 0, IV_BYTES));
            return new String(cipher.doFinal(all, IV_BYTES, all.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            throw new CryptoFailure();
        }
    }

    /** base64url(username|expiry|nonce).base64url(HMAC-SHA256), valid ten minutes. */
    public String newState(String username) {
        byte[] nonce = new byte[18];
        RANDOM.nextBytes(nonce);
        String payload = username + "|" + (Instant.now().getEpochSecond() + STATE_SECONDS) + "|" + B64.encodeToString(nonce);
        byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);
        return B64.encodeToString(payloadBytes) + "." + B64.encodeToString(hmac(payloadBytes));
    }

    /** The username the state was made for, or null when it is forged, damaged, expired or used before. */
    public String consumeState(String state) {
        if (state == null || state.length() > 600 || !config.tokenKeyPresent()) return null;
        int dot = state.indexOf('.');
        if (dot <= 0 || dot != state.lastIndexOf('.')) return null;
        try {
            byte[] payload = B64D.decode(state.substring(0, dot));
            byte[] signature = B64D.decode(state.substring(dot + 1));
            if (!MessageDigest.isEqual(hmac(payload), signature)) return null;
            String[] parts = new String(payload, StandardCharsets.UTF_8).split("\\|", -1);
            if (parts.length != 3 || parts[0].isBlank()) return null;
            long expiry = Long.parseLong(parts[1]);
            long now = Instant.now().getEpochSecond();
            if (now > expiry) return null;
            usedNonces.values().removeIf(until -> until < now);
            if (usedNonces.putIfAbsent(parts[2], expiry) != null) return null;
            return parts[0];
        } catch (IllegalArgumentException damaged) {
            return null;
        }
    }

    /**
     * Bound to the environment as well as the key: a copy of the production database on test cannot decrypt the
     * production tokens there, even with the same key, so it can never act on the real mailboxes.
     */
    private byte[] cipherKey() {
        return sha256("token:" + environment() + ":" + config.tokenKey());
    }

    static String environment() {
        String name = System.getenv("RAILWAY_ENVIRONMENT_NAME");
        return name == null || name.isBlank() ? "local" : name.strip().toLowerCase(java.util.Locale.ROOT);
    }

    private byte[] hmac(byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(sha256("state:" + config.tokenKey()), "HmacSHA256"));
            return mac.doFinal(payload);
        } catch (GeneralSecurityException failure) {
            throw new CryptoFailure();
        }
    }

    private byte[] sha256(String value) {
        if (!config.tokenKeyPresent()) throw new CryptoFailure();
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException failure) {
            throw new CryptoFailure();
        }
    }

    /** No detail on purpose: the cause could carry key material. */
    public static class CryptoFailure extends RuntimeException {
        CryptoFailure() {
            super("CRYPTO_FAILURE", null, false, false);
        }
    }
}
