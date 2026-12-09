package dev.flowyard.api.trigger;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Webhook secrets at rest (ADR 0008, "Secrets"): AES-256-GCM under {@code FLOWYARD_TRIGGERS_SECRET_KEY}, a 12-byte
 * random nonce, associated data {@code trigger id || revision} (a ciphertext copied to another row or revision does
 * not decrypt), stored as {@code nonce || ciphertext || tag} next to the key id (the first 8 bytes of
 * {@code HMAC-SHA256(key, "flowyard-webhook-key-id")}). {@code FLOWYARD_TRIGGERS_SECRET_KEY_PREVIOUS} is accepted for
 * decryption during a key rotation.
 */
public final class SecretBox {

    /** Example keys from the documentation: refused, they are public. */
    public static final Set<String> DOCUMENTED_EXAMPLES = Set.of("Zmxvd3lhcmQtZXhhbXBsZS1rZXktZG8tbm90LXVzZSE=");

    public static final String SECRET_PREFIX = "fys_";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A ciphertext and the id of the key that wrote it. */
    public record Sealed(byte[] ciphertext, byte[] keyId) {
    }

    private final byte[] currentKey;
    private final byte[] currentKeyId;
    private final byte[] previousKey;
    private final byte[] previousKeyId;

    public SecretBox(String currentKey, String previousKey) {
        this.currentKey = parseKey(currentKey, "FLOWYARD_TRIGGERS_SECRET_KEY");
        this.previousKey = parseKey(previousKey, "FLOWYARD_TRIGGERS_SECRET_KEY_PREVIOUS");
        this.currentKeyId = this.currentKey == null ? null : keyId(this.currentKey);
        this.previousKeyId = this.previousKey == null ? null : keyId(this.previousKey);
    }

    /**
     * The 32 key bytes, or null for an unset (blank) value. Refuses anything that is not base64 of exactly 32 bytes
     * and the documented examples.
     */
    public static byte[] parseKey(String value, String setting) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.strip();
        byte[] key;
        try {
            key = Base64.getDecoder().decode(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(setting + " must be base64 of exactly 32 random bytes "
                    + "(`openssl rand -base64 32`)");
        }
        if (key.length != 32) {
            throw new IllegalStateException(setting + " must be base64 of exactly 32 random bytes "
                    + "(`openssl rand -base64 32`); it decodes to " + key.length + " bytes");
        }
        // Compared as bytes: the same public key spelled with or without padding is the same key.
        for (String example : DOCUMENTED_EXAMPLES) {
            if (MessageDigest.isEqual(Base64.getDecoder().decode(example), key)) {
                throw new IllegalStateException(setting + " is an example from the documentation; generate a key "
                        + "with `openssl rand -base64 32`");
            }
        }
        return key;
    }

    public boolean available() {
        return currentKey != null;
    }

    /** The id of the current key (null without one). */
    public byte[] currentKeyId() {
        return currentKeyId == null ? null : currentKeyId.clone();
    }

    /** True when {@code keyId} names the current key. */
    public boolean isCurrent(byte[] keyId) {
        return currentKeyId != null && keyId != null && MessageDigest.isEqual(currentKeyId, keyId);
    }

    /** A new secret: {@code fys_} and 43 base64url characters (32 random bytes). */
    public static String generateSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return SECRET_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public Sealed seal(UUID triggerId, int revision, String secret) {
        if (currentKey == null) {
            throw new IllegalStateException("no secret key configured");
        }
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            RANDOM.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(currentKey, "AES"),
                    new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad(triggerId, revision));
            byte[] sealed = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            return new Sealed(ByteBuffer.allocate(NONCE_BYTES + sealed.length).put(nonce).put(sealed).array(),
                    currentKeyId.clone());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("could not encrypt a webhook secret", e);
        }
    }

    /** The secret, or null when the key id is unknown or the ciphertext does not belong to this row and revision. */
    public String open(UUID triggerId, int revision, byte[] ciphertext, byte[] keyId) {
        if (ciphertext == null || keyId == null || ciphertext.length <= NONCE_BYTES) {
            return null;
        }
        byte[] key = null;
        if (currentKeyId != null && MessageDigest.isEqual(currentKeyId, keyId)) {
            key = currentKey;
        } else if (previousKeyId != null && MessageDigest.isEqual(previousKeyId, keyId)) {
            key = previousKey;
        }
        if (key == null) {
            return null;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(TAG_BITS, Arrays.copyOfRange(ciphertext, 0, NONCE_BYTES)));
            cipher.updateAAD(aad(triggerId, revision));
            return new String(cipher.doFinal(ciphertext, NONCE_BYTES, ciphertext.length - NONCE_BYTES),
                    StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    private static byte[] aad(UUID triggerId, int revision) {
        return ByteBuffer.allocate(20).putLong(triggerId.getMostSignificantBits())
                .putLong(triggerId.getLeastSignificantBits()).putInt(revision).array();
    }

    static byte[] keyId(byte[] key) {
        return Arrays.copyOf(hmac(key, "flowyard-webhook-key-id".getBytes(StandardCharsets.UTF_8)), 8);
    }

    static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
