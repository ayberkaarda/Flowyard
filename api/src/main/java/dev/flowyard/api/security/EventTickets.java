package dev.flowyard.api.security;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-use tickets for {@code GET /events}: a browser's EventSource cannot send an Authorization header, so the
 * client trades its token for a short-lived random ticket and puts that in the query string. Tickets live in memory
 * of this API instance, open one stream each and expire after {@code ttl}.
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

    static final int MAX_OUTSTANDING = 10_000;

    private final SecureRandom random = new SecureRandom();
    private final Map<String, Instant> outstanding = new ConcurrentHashMap<>();
    private final Duration ttl;
    private final Clock clock;

    public EventTickets(Duration ttl, Clock clock) {
        this.ttl = ttl;
        this.clock = clock;
    }

    public Ticket issue() {
        Instant now = clock.instant();
        outstanding.values().removeIf(expiry -> !now.isBefore(expiry));
        if (outstanding.size() >= MAX_OUTSTANDING) {
            throw new TooManyTicketsException();
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant expiresAt = now.plus(ttl);
        outstanding.put(ticket, expiresAt);
        return new Ticket(ticket, expiresAt);
    }

    /** Uses up a ticket: true once for a ticket that was issued and has not expired, false otherwise. */
    public boolean redeem(String ticket) {
        if (ticket == null || ticket.isEmpty()) {
            return false;
        }
        Instant expiry = outstanding.remove(ticket);
        return expiry != null && clock.instant().isBefore(expiry);
    }
}
