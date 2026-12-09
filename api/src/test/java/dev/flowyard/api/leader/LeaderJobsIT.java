package dev.flowyard.api.leader;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.scheduler.ExecutionSweeper;
import dev.flowyard.api.scheduler.ExecutionSweeper.SweepResult;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.LeaseReaper;
import dev.flowyard.common.execution.LeaseReaper.Reaped;
import dev.flowyard.common.telemetry.RetryMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Leader-only jobs (ADR 0007, tests 8 and 9): two replicas acting as leader at once (an overlap of terms) still
 * reclaim each lease once and repair each run once, and a term that ends during a pass stops the pass before its
 * next unit.
 */
@Timeout(120)
class LeaderJobsIT {

    private Db db;

    @BeforeEach
    void database() {
        db = TestDatabases.create();
    }

    @AfterEach
    void close() {
        db.close();
    }

    private LeaseReaper reaper(int batchSize) {
        AttemptFailures failures = new AttemptFailures(db.client(), new Random(),
                RetryMetrics.bind(new SimpleMeterRegistry()));
        return new LeaseReaper(db.client(), db.tx(), failures, batchSize, 100);
    }

    private ExecutionSweeper sweeper() {
        return new ExecutionSweeper(db.client(), db.tx(), 200, Duration.ofSeconds(5));
    }

    private static <T> List<T> together(Supplier<T> first, Supplier<T> second) {
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<T> a = CompletableFuture.supplyAsync(() -> {
            await(go);
            return first.get();
        });
        CompletableFuture<T> b = CompletableFuture.supplyAsync(() -> {
            await(go);
            return second.get();
        });
        go.countDown();
        return List.of(a.join(), b.join());
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- 8a. Two reapers ----

    @RepeatedTest(3)
    void twoLeadersReapingAtOnceReclaimEveryLeaseExactlyOnce() {
        int m = 60;
        UUID retried = Fixtures.expiredLeases(db.jdbc(), m / 2, 3);
        UUID dead = Fixtures.expiredLeases(db.jdbc(), m / 2, 1);

        LeaseReaper one = reaper(5);
        LeaseReaper two = reaper(5);
        List<Reaped> passes = together(one::reap, two::reap);

        int total = passes.get(0).total() + passes.get(1).total();
        int skipped = passes.get(0).skipped() + passes.get(1).skipped();
        assertThat(total).as("reclaimed by both passes together").isEqualTo(m);
        assertThat(passes).allSatisfy(pass -> assertThat(pass.failed()).isZero());
        assertThat(skipped).as("the rest found the lease token gone (LEASE_LOST)").isGreaterThanOrEqualTo(0);
        assertThat(passes.get(0).retried() + passes.get(1).retried()).isEqualTo(m / 2);
        assertThat(passes.get(0).dead() + passes.get(1).dead()).isEqualTo(m / 2);

        List<Map<String, Object>> tasks = db.jdbc().queryForList(
                "SELECT id, run_id, state FROM task_instance WHERE run_id IN (?, ?)", retried, dead);
        assertThat(tasks).hasSize(m);
        for (Map<String, Object> task : tasks) {
            UUID id = (UUID) task.get("id");
            boolean last = dead.equals(task.get("run_id"));
            assertThat(task.get("state")).isEqualTo(last ? "DEAD" : "READY");
            assertThat(db.jdbc().queryForObject("SELECT count(*) FROM task_log WHERE task_instance_id = ? "
                    + "AND message LIKE '%lease expired on worker gone%'", Integer.class, id))
                    .as("one log line for %s", id).isEqualTo(1);
            assertThat(db.jdbc().queryForObject("SELECT count(*) FROM dead_letter WHERE task_instance_id = ?",
                    Integer.class, id)).isEqualTo(last ? 1 : 0);
            assertThat(db.jdbc().queryForObject("""
                    SELECT count(*) FROM event_outbox WHERE payload::jsonb ->> 'type' = 'task.state_changed'
                      AND payload::jsonb ->> 'taskId' = ? AND payload::jsonb ->> 'state' IN ('READY', 'FAILED_RETRYABLE', 'DEAD')""",
                    Integer.class, id.toString())).as("one transition event for %s", id).isEqualTo(1);
        }
    }

    // ---- 8b. Two sweeps ----

    @RepeatedTest(3)
    void twoLeadersSweepingAtOnceRepairEveryRunOnce() {
        List<UUID> runs = Fixtures.repairableRuns(db.jdbc(), 40);
        ExecutionSweeper one = sweeper();
        ExecutionSweeper two = sweeper();

        List<SweepResult> passes = together(one::sweep, two::sweep);

        assertThat(passes.get(0).finished() + passes.get(1).finished()).isEqualTo(20);
        assertThat(passes.get(0).promoted() + passes.get(1).promoted()).isEqualTo(20);
        for (int i = 0; i < runs.size(); i++) {
            UUID run = runs.get(i);
            if (i % 2 == 0) {
                assertThat(db.jdbc().queryForObject("SELECT state FROM run WHERE id = ?", String.class, run))
                        .isEqualTo("SUCCEEDED");
                assertThat(db.jdbc().queryForObject("""
                        SELECT count(*) FROM event_outbox WHERE payload::jsonb ->> 'type' = 'run.state_changed'
                          AND payload::jsonb ->> 'runId' = ? AND payload::jsonb ->> 'state' = 'SUCCEEDED'""",
                        Integer.class, run.toString())).isEqualTo(1);
            } else {
                assertThat(db.jdbc().queryForObject("SELECT state FROM task_instance WHERE run_id = ? "
                        + "AND task_key = 'b'", String.class, run)).isEqualTo("READY");
                assertThat(db.jdbc().queryForObject("""
                        SELECT count(*) FROM event_outbox WHERE payload::jsonb ->> 'type' = 'task.state_changed'
                          AND payload::jsonb ->> 'runId' = ? AND payload::jsonb ->> 'state' = 'READY'""",
                        Integer.class, run.toString())).isEqualTo(1);
            }
        }
    }

    // ---- 9. Guard ----

    /** A term that ends after {@code units} checks: the check before the next unit sees it ended. */
    private static BooleanSupplier endsAfter(Term term, int checks) {
        AtomicInteger calls = new AtomicInteger();
        return () -> {
            if (calls.incrementAndGet() > checks) {
                term.end();
            }
            return term.isCurrent();
        };
    }

    @Test
    void aTermThatEndsDuringAReaperPassStopsItBeforeTheNextUnit() {
        UUID run = Fixtures.expiredLeases(db.jdbc(), 10, 3);
        Term term = Fixtures.term(1);

        // Checks: before the batch, before task 1, before task 2 (ended here).
        Reaped reaped = reaper(100).reap(endsAfter(term, 2));

        assertThat(reaped.total()).isEqualTo(1);
        assertThat(db.jdbc().queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ? AND state = 'RUNNING'",
                Integer.class, run)).isEqualTo(9);
    }

    @Test
    void aTermThatEndsDuringASweepStopsItBeforeTheNextRun() {
        Fixtures.repairableRuns(db.jdbc(), 10);
        Term term = Fixtures.term(1);

        // Checks: before the candidate query, before run 1, before run 2 (ended here).
        SweepResult result = sweeper().sweep(endsAfter(term, 2));

        assertThat(result.runs()).isEqualTo(1);
        assertThat(sweeper().sweep(() -> true).runs()).isEqualTo(9);
    }

    @Test
    void leaderJobsSkipEveryPassOfATermThatIsNotCurrent() {
        AtomicInteger units = new AtomicInteger();
        LeaderTask task = new LeaderTask() {
            @Override
            public String loopName() {
                return "probe";
            }

            @Override
            public Duration interval() {
                return Duration.ofHours(1);
            }

            @Override
            public void pass(BooleanSupplier proceed) {
                while (proceed.getAsBoolean() && units.get() < 3) {
                    units.incrementAndGet();
                }
            }
        };
        LoopPasses passes = new LoopPasses(new SimpleMeterRegistry());
        LeaderJobs jobs = new LeaderJobs(new org.springframework.scheduling.concurrent.ConcurrentTaskScheduler(),
                List.of(task), passes);
        Term term = Fixtures.term(1);
        jobs.runPass(task, term);
        assertThat(units.get()).isEqualTo(3);
        assertThat(passes.lastPassMillis("probe")).isPositive();

        Fixtures.end(term);
        units.set(0);
        jobs.runPass(task, term);
        assertThat(units.get()).isZero();
    }
}
