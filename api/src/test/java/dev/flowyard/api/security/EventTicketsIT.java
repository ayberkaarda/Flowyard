package dev.flowyard.api.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.flowyard.api.leader.TestDatabases;
import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.security.EventTickets.Ticket;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Stream tickets shared by every replica (ADR 0007, test 12): two stores on one database are two replicas. A ticket
 * opens one stream wherever it arrives; forged and malformed tickets never reach the database.
 */
class EventTicketsIT {

    private static final String TOKEN = "ticket-test-operator-token-0123456789";
    private static final Duration TTL = Duration.ofSeconds(30);

    private Db db;
    private final AtomicInteger statements = new AtomicInteger();

    @BeforeEach
    void database() {
        db = TestDatabases.create();
    }

    @AfterEach
    void close() {
        db.close();
    }

    /** The database access of a store, counting every statement. */
    private JdbcOperations counting(JdbcOperations target) {
        return (JdbcOperations) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {JdbcOperations.class}, (proxy, method, args) -> {
                    statements.incrementAndGet();
                    try {
                        return method.invoke(target, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private EventTickets store(String token, Duration ttl) {
        return new EventTickets(token, ttl, counting(db.jdbc()));
    }

    private long stored() {
        return db.jdbc().queryForObject("SELECT count(*) FROM event_ticket", Long.class);
    }

    @Test
    void aTicketIssuedByOneReplicaIsRedeemedByAnotherOnce() {
        EventTickets a = store(TOKEN, TTL);
        EventTickets b = store(TOKEN, TTL);
        Ticket ticket = a.issue();

        assertThat(ticket.ticket()).hasSize(43).matches("[A-Za-z0-9_-]{43}");
        assertThat(ticket.expiresAt()).isAfter(Instant.now().plusSeconds(20));
        assertThat(stored()).isEqualTo(1);
        // Only the digest is stored, never the ticket.
        assertThat(db.jdbc().queryForObject("SELECT digest FROM event_ticket", byte[].class))
                .isEqualTo(EventTickets.sha256(ticket.ticket()))
                .isNotEqualTo(Base64.getUrlDecoder().decode(ticket.ticket()));

        assertThat(b.redeem(ticket.ticket())).isTrue();
        assertThat(b.redeem(ticket.ticket())).isFalse();
        assertThat(a.redeem(ticket.ticket())).isFalse();
        assertThat(stored()).isZero();
    }

    @RepeatedTest(3)
    void concurrentRedeemsOnTwoReplicasSucceedExactlyOnce() throws Exception {
        EventTickets a = store(TOKEN, TTL);
        EventTickets b = store(TOKEN, TTL);
        List<String> tickets = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tickets.add((i % 2 == 0 ? a : b).issue().ticket());
        }
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (String ticket : tickets) {
                for (int thread = 0; thread < 8; thread++) {
                    EventTickets replica = thread % 2 == 0 ? a : b;
                    results.add(pool.submit(() -> {
                        go.await();
                        return replica.redeem(ticket);
                    }));
                }
            }
            go.countDown();
            int successes = 0;
            for (Future<Boolean> result : results) {
                successes += result.get() ? 1 : 0;
            }
            assertThat(successes).isEqualTo(tickets.size());
        }
    }

    @Test
    void anExpiredTicketIsRefusedByTheDatabaseClock() throws Exception {
        EventTickets a = store(TOKEN, Duration.ofMillis(300));
        String ticket = a.issue().ticket();
        Thread.sleep(600);
        assertThat(store(TOKEN, TTL).redeem(ticket)).isFalse();
        assertThat(stored()).as("redeeming used it up anyway").isZero();
    }

    @Test
    void malformedAndForgedTicketsNeverReachTheDatabase() {
        EventTickets a = store(TOKEN, TTL);
        String ticket = a.issue().ticket();
        statements.set(0);

        char last = ticket.charAt(42);
        String wrongMac = ticket.substring(0, 42) + (last == 'A' ? 'Q' : 'A');
        List<String> refused = new ArrayList<>(List.of("", "short", ticket + "A", ticket.substring(1),
                ticket.substring(0, 42) + "=", ticket.substring(0, 42) + "+", ticket.replace(ticket.charAt(0), '/'),
                wrongMac));
        refused.add(null);
        for (String candidate : refused) {
            assertThat(a.redeem(candidate)).as("ticket %s", candidate).isFalse();
        }
        // Another operator token derives another key: its tickets fail the MAC here, and ours fail there.
        EventTickets otherToken = new EventTickets("another-operator-token-0123456789ab", TTL, counting(db.jdbc()));
        assertThat(otherToken.redeem(ticket)).isFalse();
        assertThat(statements.get()).as("statements on event_ticket").isZero();
        assertThat(stored()).as("the real ticket is still unused").isEqualTo(1);
        assertThat(a.redeem(ticket)).isTrue();
    }

    @Test
    void theCapOfUnexpiredTicketsAnswersTooManyRequests() {
        db.jdbc().update("""
                INSERT INTO event_ticket (digest, expires_at)
                SELECT sha256(g::text::bytea), now() + interval '1 minute' FROM generate_series(1, 10000) g""");
        EventTickets a = store(TOKEN, TTL);
        assertThatThrownBy(a::issue).isInstanceOf(EventTickets.TooManyTicketsException.class);
        db.jdbc().update("UPDATE event_ticket SET expires_at = now() - interval '1 second' WHERE ctid IN "
                + "(SELECT ctid FROM event_ticket LIMIT 1)");
        assertThat(a.issue().ticket()).hasSize(43);
    }

    @Test
    void expiredRowsAreDeletedByTheIssuingSide() {
        db.jdbc().update("INSERT INTO event_ticket (digest, expires_at) "
                + "SELECT sha256(g::text::bytea), now() - interval '1 second' FROM generate_series(1, 50) g");
        store(TOKEN, TTL).issue();
        assertThat(stored()).isEqualTo(1);
    }

    @Test
    void anUnreachableDatabaseIsUnavailableNotUnauthorized() {
        Db gone = TestDatabases.create();
        EventTickets a = new EventTickets(TOKEN, TTL, new JdbcTemplate(gone.dataSource()));
        String ticket = a.issue().ticket();
        gone.close();
        assertThatThrownBy(() -> a.redeem(ticket)).isInstanceOf(EventTickets.StoreUnavailableException.class);
        assertThatThrownBy(a::issue).isInstanceOf(EventTickets.StoreUnavailableException.class);
    }
}
