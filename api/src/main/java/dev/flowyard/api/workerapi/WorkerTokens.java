package dev.flowyard.api.workerapi;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Worker credentials ({@code fyw_<name>_<secret>}, ADR 0012): parsing, generation and the digest that is stored.
 */
public final class WorkerTokens {

    public static final String PREFIX = "fyw_";
    public static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,39}");
    /** 32 to 128 characters of the unpadded base64url alphabet; a generated secret has 43. */
    public static final Pattern SECRET = Pattern.compile("[A-Za-z0-9_-]{32,128}");
    private static final Pattern TOKEN = Pattern.compile("fyw_([a-z0-9][a-z0-9-]{0,39})_([A-Za-z0-9_-]{32,128})");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A parsed token: the credential's name and the secret. */
    public record Parsed(String name, String secret) {

        @Override
        public String toString() {
            return "Parsed[name=" + name + "]";
        }
    }

    private WorkerTokens() {
    }

    /** The parts of {@code token}, or null when it is not a well-formed worker credential. */
    public static Parsed parse(String token) {
        if (token == null || token.length() > PREFIX.length() + 41 + 128) {
            return null;
        }
        var matcher = TOKEN.matcher(token);
        return matcher.matches() ? new Parsed(matcher.group(1), matcher.group(2)) : null;
    }

    /** A new token for credential {@code name}: 32 random bytes as the secret. */
    public static String generate(String name) {
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        return PREFIX + name + "_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    /** SHA-256 of the secret, the only form that is stored. */
    public static byte[] digest(String secret) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
