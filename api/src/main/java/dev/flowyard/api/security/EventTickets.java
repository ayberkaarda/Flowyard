package dev.flowyard.api.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcOperations;

/**
 * Single-use tickets for {@code GET /events}: a browser's EventSource cannot send an Authorization header, so the
 * client trades its token for a short-lived ticket and puts that in the query string (ADR 0007, "Stream tickets").
 *
 * <ul>
 *   <li>A ticket is {@code base64url(nonce || mac)}, 43 characters: a 128-bit random nonce and the first 128 bits of
 *       {@code HMAC-SHA256(key, nonce)}, with {@code key = HMAC-SHA256(operator token, "flowyard-event-ticket-v1")}.
 *       Every replica has the token, so every replica can check the MAC; a forged or malformed ticket is refused
 *       without touching the database. Rotating the token invalidates outstanding tickets with it.</li>
 *   <li>Only the SHA-256 digest of an issued ticket is stored ({@code event_ticket}, shared by every replica).
 *       Redeeming deletes that row, so a ticket opens exactly one stream, on whichever replica it reaches. Expiry is
 *       judged by the database clock.</li>
 * </ul>
 */
public class EventTickets {

    /** A freshly issued ticket. */
    public record Ticket(String ticket, Instant expiresAt) {
    }

    /** Raised when too many unused tickets are outstanding. */
    public static class TooManyTicketsException extends RuntimeException {
        TooManyTicketsException() {
            super("too many unused event stream tickets; try again shortly");
        }
    }

    /** The ticket store (the database) could not be reached: {@code 503}, not {@code 401}. */
    public static class StoreUnavailableException extends RuntimeException {
        StoreUnavailableException(Throwable cause) {
            super("the event stream ticket could not be checked; try again shortly", cause);
        }
    }

    static final int MAX_OUTSTANDING = 10_000;
    static final int NONCE_BYTES = 16;
    static final int MAC_BYTES = 16;
    /** Length of a ticket: 32 bytes in unpadded base64url. */
    static final int TICKET_LENGTH = 43;
    static final String KEY_CONTEXT = "flowyard-event-ticket-v1";

    static final String ISSUE = """
            INSERT INTO event_ticket (digest, expires_at)
            SELECT ?, now() + ? * interval '1 millisecond'
            WHERE (SELECT count(*) FROM (SELECT 1 FROM event_ticket WHERE expires_at > now() LIMIT ?) unexpired) < ?
            RETURNING expires_at""";
    static final String REDEEM = "DELETE FROM event_ticket WHERE digest = ? RETURNING expires_at > now()";
    static final String DELETE_EXPIRED = "DELETE FROM event_ticket WHERE expires_at <= now()";

    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;
    private final JdbcOperations jdbc;
    private final Duration ttl;
    private final AtomicLong nextCleanup = new AtomicLong(System.nanoTime());

    /**
     * @param operatorToken the operator token the MAC key is derived from; without one (anonymous mode, where the
     *                      stream needs no ticket) a random per-process key is used
     */
    public EventTickets(String operatorToken, Duration ttl, JdbcOperations jdbc) {
        this.ttl = ttl;
        this.jdbc = jdbc;
        this.key = new SecretKeySpec(deriveKey(operatorToken), "HmacSHA256");
    }

    /** Issues a ticket: one statement, refused with {@link TooManyTicketsException} at 10,000 unexpired ones. */
    public Ticket issue() {
        try {
            return insert();
        } catch (DataAccessException e) {
            throw new StoreUnavailableException(e);
        }
    }

    private Ticket insert() {
        cleanupIfDue();
        String ticket = mint();
        List<OffsetDateTime> expiry = jdbc.query(ISSUE, (rs, row) -> rs.getObject(1, OffsetDateTime.class),
                sha256(ticket), ttl.toMillis(), MAX_OUTSTANDING, MAX_OUTSTANDING);
        if (expiry.isEmpty()) {
            throw new TooManyTicketsException();
        }
        return new Ticket(ticket, expiry.getFirst().toInstant());
    }

    /** A new ticket: random nonce and its MAC. Not stored yet. */
    String mint() {
        byte[] ticketBytes = new byte[NONCE_BYTES + MAC_BYTES];
        random.nextBytes(ticketBytes);
        byte[] mac = mac(Arrays.copyOf(ticketBytes, NONCE_BYTES));
        System.arraycopy(mac, 0, ticketBytes, NONCE_BYTES, MAC_BYTES);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(ticketBytes);
    }

    /**
     * Uses up a ticket: true once for a ticket that was issued (by any replica) and has not expired, false
     * otherwise. A ticket with the wrong length, alphabet or MAC is refused without a statement.
     *
     * @throws StoreUnavailableException when the database cannot be asked
     */
    public boolean redeem(String ticket) {
        if (!wellFormed(ticket)) {
            return false;
        }
        try {
            List<Boolean> valid = jdbc.query(REDEEM, (rs, row) -> rs.getBoolean(1), (Object) sha256(ticket));
            return !valid.isEmpty() && Boolean.TRUE.equals(valid.getFirst());
        } catch (DataAccessException e) {
            throw new StoreUnavailableException(e);
        }
    }

    /** Length, alphabet and MAC of a ticket, checked in memory. */
    boolean wellFormed(String ticket) {
        if (ticket == null || ticket.length() != TICKET_LENGTH) {
            return false;
        }
        for (int i = 0; i < ticket.length(); i++) {
            char c = ticket.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-'
                    || c == '_')) {
                return false;
            }
        }
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(ticket);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (bytes.length != NONCE_BYTES + MAC_BYTES
                || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(ticket)) {
            // Only the canonical spelling: the unused low bits of the last character must be zero.
            return false;
        }
        byte[] expected = Arrays.copyOf(mac(Arrays.copyOf(bytes, NONCE_BYTES)), MAC_BYTES);
        return MessageDigest.isEqual(expected, Arrays.copyOfRange(bytes, NONCE_BYTES, bytes.length));
    }

    /** Deletes expired rows at most once per ticket lifetime (from the issuing side). */
    private void cleanupIfDue() {
        long now = System.nanoTime();
        long due = nextCleanup.get();
        if (now - due >= 0 && nextCleanup.compareAndSet(due, now + ttl.toNanos())) {
            jdbc.update(DELETE_EXPIRED);
        }
    }

    private byte[] mac(byte[] nonce) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(key);
            return hmac.doFinal(nonce);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] deriveKey(String operatorToken) {
        if (operatorToken == null || operatorToken.isEmpty()) {
            byte[] randomKey = new byte[32];
            new SecureRandom().nextBytes(randomKey);
            return randomKey;
        }
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(operatorToken.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hmac.doFinal(KEY_CONTEXT.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] sha256(String ticket) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(ticket.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
