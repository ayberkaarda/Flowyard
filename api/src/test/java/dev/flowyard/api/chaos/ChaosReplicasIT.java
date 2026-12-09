package dev.flowyard.api.chaos;

import static dev.flowyard.api.leader.TestDatabases.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.flowyard.api.chaos.ChaosRepository.ChaosEvent;
import dev.flowyard.api.leader.LeaderElector;
import dev.flowyard.api.leader.LeaderListener;
import dev.flowyard.api.leader.LeaderProperties;
import dev.flowyard.api.leader.TestDatabases;
import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.leader.Term;
import dev.flowyard.api.security.SecurityProperties;
import dev.flowyard.api.web.ConflictException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Chaos across replicas (ADR 0007, test 13): two chaos services on one database are two API replicas. The rate limit
 * and the stall slot live in the database, so they hold for the deployment, not per replica; and a stall does not
 * cost the control-plane leadership.
 */
@Timeout(120)
class ChaosReplicasIT {

    private static final Duration MIN_INTERVAL = Duration.ofSeconds(2);
    private static final String TOKEN = "chaos-replicas-operator-token-0123456789";

    private Db db;
    private final List<LeaderElector> electors = new ArrayList<>();

    @BeforeEach
    void database() {
        db = TestDatabases.create();
    }

    @AfterEach
    void close() {
        electors.forEach(LeaderElector::stop);
        // Ends a stall that is still running, then the pool.
        db.jdbc().queryForList("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = ? "
                + "AND application_name = 'flowyard-chaos'", db.name());
        db.close();
    }

    private ChaosService replica() {
        ChaosProperties properties = new ChaosProperties(true, MIN_INTERVAL, Duration.ofSeconds(30),
                Duration.ofSeconds(15));
        SecurityProperties security = new SecurityProperties(TOKEN, false, Duration.ofSeconds(30));
        return new ChaosService(properties, security, new ChaosRepository(db.client(), db.tx()),
                new DatabaseStaller(db.details(), db.client()));
    }

    private void liveWorker(String id) {
        db.jdbc().update("INSERT INTO chaos_worker (worker_id, incarnation, last_seen) VALUES (?, ?, now())",
                id, UUID.randomUUID());
    }

    private long events() {
        return db.jdbc().queryForObject("SELECT count(*) FROM chaos_event", Long.class);
    }

    @Test
    void anActionOnOneReplicaRateLimitsTheOther() {
        ChaosService a = replica();
        ChaosService b = replica();
        liveWorker("w1");
        liveWorker("w2");

        ChaosEvent accepted = a.killWorker("w1", null);
        assertThat(accepted.kind()).isEqualTo("worker.kill");
        assertThatThrownBy(() -> b.killWorker("w2", null))
                .isInstanceOfSatisfying(ChaosService.RateLimitedException.class,
                        e -> assertThat(e.retryAfterSeconds()).isBetween(1L, 2L));
        assertThatThrownBy(() -> b.stallDatabase(1)).isInstanceOf(ChaosService.RateLimitedException.class);
        // The refused kill rolled back: w2 is still a target, and no event or command was written.
        assertThat(events()).isEqualTo(1);
        assertThat(db.jdbc().queryForObject("SELECT count(*) FROM chaos_worker WHERE worker_id = 'w2'", Long.class))
                .isEqualTo(1);
        assertThat(db.jdbc().queryForObject("SELECT count(*) FROM chaos_command", Long.class)).isEqualTo(1);
    }

    @RepeatedTest(3)
    void concurrentKillsOnTwoReplicasAcceptExactlyOne() {
        ChaosService a = replica();
        ChaosService b = replica();
        liveWorker("w1");
        liveWorker("w2");
        CountDownLatch go = new CountDownLatch(1);
        List<Object> outcomes = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> one = CompletableFuture.runAsync(() -> outcomes.add(attempt(go, a, "w1")));
        CompletableFuture<Void> two = CompletableFuture.runAsync(() -> outcomes.add(attempt(go, b, "w2")));
        go.countDown();
        CompletableFuture.allOf(one, two).join();

        assertThat(outcomes).hasSize(2);
        assertThat(outcomes).filteredOn(ChaosEvent.class::isInstance).hasSize(1);
        assertThat(outcomes).filteredOn(ChaosService.RateLimitedException.class::isInstance).hasSize(1);
        assertThat(events()).isEqualTo(1);
    }

    private static Object attempt(CountDownLatch go, ChaosService replica, String worker) {
        try {
            go.await();
            return replica.killWorker(worker, null);
        } catch (RuntimeException e) {
            return e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return e;
        }
    }

    @Test
    void aRefusedRequestDoesNotMoveTheWindowOnEitherReplica() throws Exception {
        ChaosService a = replica();
        ChaosService b = replica();
        liveWorker("w1");
        liveWorker("w2");
        liveWorker("w3");
        long start = System.nanoTime();
        a.killWorker("w1", null);

        Thread.sleep(1_200);
        assertThatThrownBy(() -> b.killWorker("w2", null)).isInstanceOf(ChaosService.RateLimitedException.class);
        assertThatThrownBy(() -> a.killWorker("w2", null)).isInstanceOf(ChaosService.RateLimitedException.class);

        // The window ends 2 s after the accepted action, not 2 s after the refused ones.
        long waitMillis = MIN_INTERVAL.toMillis() + 150 - Duration.ofNanos(System.nanoTime() - start).toMillis();
        Thread.sleep(Math.max(0, waitMillis));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(MIN_INTERVAL.plusMillis(1_000));
        assertThat(b.killWorker("w2", null).target()).isEqualTo("w2");
        assertThatThrownBy(() -> a.killWorker("w3", null)).isInstanceOf(ChaosService.RateLimitedException.class);
    }

    @Test
    void aStallOnOneReplicaIsSeenAndRefusedOnTheOtherAndDoesNotCostTheLeadership() throws Exception {
        LeaderProperties fast = new LeaderProperties(true, Duration.ofMillis(200), Duration.ofMillis(200),
                Duration.ofMillis(1400), Duration.ofMillis(2400));
        List<String> losses = new CopyOnWriteArrayList<>();
        LeaderElector leader = new LeaderElector(db.details(), fast, "replica-a", List.of(new LeaderListener() {
            @Override
            public void onAcquired(Term term) {
            }

            @Override
            public void onLost(Term term, LossReason reason) {
                losses.add(reason.label());
            }
        }), new SimpleMeterRegistry());
        electors.add(leader);
        leader.start();
        await("the leader", Duration.ofSeconds(5), leader::isLeader);
        long epoch = leader.term().epoch();

        ChaosService a = replica();
        ChaosService b = replica();
        assertThat(b.status().stallInProgress()).isFalse();
        a.stallDatabase(4);

        await("the stall to hold the task table", Duration.ofSeconds(5), () -> db.jdbc().queryForObject(
                "SELECT count(*) FROM pg_locks l JOIN pg_class c ON c.oid = l.relation "
                        + "WHERE c.relname = 'task_instance' AND l.mode = 'AccessExclusiveLock' AND l.granted",
                Long.class) == 1);
        assertThat(a.status().stallInProgress()).isTrue();
        assertThat(b.status().stallInProgress()).isTrue();
        // Past the rate limit, the stall slot answers: another stall is a conflict on either replica.
        Thread.sleep(MIN_INTERVAL.toMillis() + 100);
        assertThatThrownBy(() -> b.stallDatabase(1)).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> a.stallDatabase(1)).isInstanceOf(ConflictException.class);
        assertThat(leader.isLeader()).as("the leader's probe does not touch the stalled table").isTrue();

        // Terminating the stall's session clears the slot for everyone.
        db.jdbc().queryForList("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = ? "
                + "AND application_name = 'flowyard-chaos'", db.name());
        await("the slot to clear", Duration.ofSeconds(5),
                () -> !a.status().stallInProgress() && !b.status().stallInProgress());
        assertThat(leader.isLeader()).isTrue();
        assertThat(leader.term().epoch()).isEqualTo(epoch);
        assertThat(losses).isEmpty();
        assertThat(events()).isEqualTo(1);
    }
}
