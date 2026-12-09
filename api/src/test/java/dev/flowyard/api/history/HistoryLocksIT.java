package dev.flowyard.api.history;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.worker.exec.ClaimedTask;
import dev.flowyard.worker.exec.TaskStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;

/** ADR 0009 test 10: no new waits on the hot path. */
@Timeout(300)
class HistoryLocksIT {

    private HistoryDb db;
    private TaskStore store;

    @BeforeEach
    void setUp() {
        db = HistoryDb.create();
        store = new TaskStore(db.client, db.tx, new AttemptFailures(db.client, new Random(1)));
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @Test
    void claimsCompletionsAndMaterialisationsProceedWhileASequencerUnitHoldsTheHistoryLock() throws Exception {
        String wf = db.register("""
                {"name": "held", "tasks": [{"key": "src", "handler": "echo"},
                 {"key": "f", "handler": "echo", "fanOut": {"from": "src", "path": "$.items"}},
                 {"key": "join", "handler": "echo", "dependsOn": ["f"]}]}""");
        UUID run = db.start(wf);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HistorySequencer sequencer = db.sequencer();
        sequencer.setHooks(new HistorySequencer.Hooks() {
            @Override
            public void afterLock(UUID runId) {
                locked.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        CompletableFuture<HistorySequencer.UnitResult> unit = CompletableFuture.supplyAsync(() -> sequencer.unit(run));
        assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
        long t0 = System.nanoTime();
        ClaimedTask src = store.claim("w1", 1, Duration.ofSeconds(30)).getFirst();
        assertThat(store.succeed(src, "{\"items\": [1, 2, 3]}")).isTrue();   // materialises three children
        for (int i = 0; i < 4; i++) {
            for (ClaimedTask t : store.claim("w1", 4, Duration.ofSeconds(30))) {
                assertThat(store.succeed(t, "{}")).isTrue();
            }
        }
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(10));
        assertThat(db.jdbc.queryForObject("SELECT state FROM run WHERE id = ?", String.class, run))
                .isEqualTo("SUCCEEDED");
        release.countDown();
        unit.get(10, TimeUnit.SECONDS);
        sequencer.setHooks(HistorySequencer.Hooks.NONE);
    }

    /**
     * The randomized mix of ADR 0004 (claims, completions with promotions, failures with retries and dead letters)
     * with a sequencer and a pruner looping: no deadlock, and no execution backend ever waits on an advisory lock.
     */
    @Test
    void aRandomizedMixWithSequencerAndPrunerHasNoDeadlockAndNoAdvisoryWait() throws Exception {
        JdbcTemplate admin = db.admin();
        long deadlocksBefore = admin.queryForObject("SELECT deadlocks FROM pg_stat_database "
                + "WHERE datname = current_database()", Long.class);
        String wf = db.register("""
                {"name": "mix", "tasks": [{"key": "a", "handler": "echo", "maxAttempts": 2, "backoffMillis": 0},
                 {"key": "b", "handler": "echo", "dependsOn": ["a"], "maxAttempts": 2, "backoffMillis": 0},
                 {"key": "c", "handler": "echo", "dependsOn": ["a"], "maxAttempts": 2, "backoffMillis": 0},
                 {"key": "d", "handler": "echo", "dependsOn": ["b", "c"], "maxAttempts": 2, "backoffMillis": 0}]}""");
        List<UUID> runs = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            runs.add(db.start(wf));
        }
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong advisoryWaits = new AtomicLong();
        List<CompletableFuture<Void>> loops = new ArrayList<>();
        for (int w = 0; w < 6; w++) {
            String worker = "w" + w;
            loops.add(CompletableFuture.runAsync(() -> {
                while (!stop.get()) {
                    for (ClaimedTask t : store.claim(worker, 2, Duration.ofSeconds(30))) {
                        if (ThreadLocalRandom.current().nextInt(4) == 0) {
                            store.fail(t, FailureKind.HANDLER_ERROR, "random");
                        } else {
                            store.succeed(t, "{}");
                        }
                    }
                }
            }));
        }
        HistorySequencer sequencer = db.sequencer();
        HistoryPruner pruner = new HistoryPruner(db.client, db.tx, HistoryProperties.defaults(),
                new HistoryMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()));
        loops.add(CompletableFuture.runAsync(() -> {
            while (!stop.get()) {
                sequencer.pass(() -> true);
                for (UUID run : runs.subList(0, 5)) {
                    pruner.batch(run, new long[1]);
                }
            }
        }));
        loops.add(CompletableFuture.runAsync(() -> {
            while (!stop.get()) {
                advisoryWaits.addAndGet(admin.queryForObject("""
                        SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid
                        WHERE l.locktype = 'advisory' AND NOT l.granted
                          AND a.application_name IS DISTINCT FROM 'flowyard-history'""", Long.class));
            }
        }));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline && admin.queryForObject("SELECT count(*) FROM run WHERE state = 'RUNNING'",
                Long.class) > 0) {
            Thread.sleep(200);
        }
        stop.set(true);
        CompletableFuture.allOf(loops.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
        db.settle();
        assertThat(admin.queryForObject("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()",
                Long.class)).isEqualTo(deadlocksBefore);
        assertThat(advisoryWaits.get()).isZero();
        assertThat(admin.queryForObject("SELECT count(*) FROM run WHERE state = 'RUNNING'", Long.class)).isZero();
        // At rest, every recorded run's history folds to its rows (the invariants of the execution model hold).
        for (UUID run : runs) {
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history WHERE run_id = ? AND kind = "
                    + "'RUN_STATE'", Long.class, run)).isPositive();
        }
    }
}
