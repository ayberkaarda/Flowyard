package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.worker.handler.HandlerRegistry;
import dev.flowyard.worker.handler.builtin.EchoHandler;
import dev.flowyard.worker.handler.builtin.SleepHandler;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Claim loops under load with several tenants (ADR 0010, tests 5, 8, 9 and 10): no starvation behind a large backlog
 * (and the plain policy shows the difference), weighted shares, and exactly-once delivery with fair and plain workers
 * mixed while weights change.
 */
class FairSchedulingLoadIT extends ExecutionIT {

    @BeforeEach
    void cleanSlate() {
        jdbc.update("UPDATE task_instance SET state = 'CANCELLED' WHERE state IN ('PENDING', 'READY', 'RUNNING')");
        jdbc.update("DELETE FROM scheduling_tenant");
    }

    private HandlerRegistry handlers() {
        return HandlerRegistry.of(Map.of(
                BuiltInHandlers.ECHO, counting(new EchoHandler()),
                BuiltInHandlers.SLEEP, counting(new SleepHandler())));
    }

    private UUID sleepRun(String prefix, int tasks, int millis) {
        List<Spec> specs = new ArrayList<>();
        for (int i = 0; i < tasks; i++) {
            specs.add(Spec.of(prefix + i, "sleep", "{\"millis\": " + millis + "}"));
        }
        return createRun(specs);
    }

    private String tenantOf(UUID runId) {
        return jdbc.queryForObject("SELECT tenant FROM run WHERE id = ?", String.class, runId);
    }

    private long count(UUID runId, String condition) {
        return jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ? AND " + condition,
                Long.class, runId);
    }

    private void startPolicyWorkers(ClaimPolicy policy) {
        for (int i = 1; i <= 2; i++) {
            startWorker(policy + "-" + i, settings(4, Duration.ofSeconds(5)).withPolicy(policy), handlers());
        }
    }

    // ---- 9. Starvation ----

    @Test
    @Timeout(60)
    void aSmallRunIsNotStarvedBehindALargeBacklog() throws Exception {
        UUID a = sleepRun("a", 5000, 50);
        startPolicyWorkers(ClaimPolicy.FAIR);
        awaitStarted(a);
        UUID b = sleepRun("b", 50, 50);
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (count(b, "state = 'SUCCEEDED'") < 50 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        long aLeft = count(a, "state <> 'SUCCEEDED'");
        assertThat(count(b, "state = 'SUCCEEDED'")).as("B finished").isEqualTo(50);
        assertThat(aLeft).as("A's tasks left when B finished").isGreaterThan(4000);
        double firstStart = jdbc.queryForObject("""
                SELECT EXTRACT(EPOCH FROM (min(t.started_at) - r.created_at))
                FROM task_instance t JOIN run r ON r.id = t.run_id WHERE t.run_id = ? GROUP BY r.created_at""",
                Double.class, b);
        assertThat(firstStart).as("seconds from B's creation to its first task").isLessThan(1.0);
    }

    @Test
    @Timeout(60)
    void thePlainPolicyMakesTheSmallRunWait() throws Exception {
        UUID a = sleepRun("a", 5000, 50);
        startPolicyWorkers(ClaimPolicy.FIFO);
        awaitStarted(a);
        UUID b = sleepRun("b", 50, 50);
        Thread.sleep(2000);
        assertThat(count(b, "started_at IS NOT NULL")).as("B tasks started behind A's backlog").isZero();
    }

    private void awaitStarted(UUID runId) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (count(runId, "started_at IS NOT NULL") == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    // ---- 10. Weighted share ----

    @Test
    @Timeout(90)
    void weightsSplitTheSlots() throws Exception {
        UUID a = sleepRun("a", 600, 50);
        UUID b = sleepRun("b", 600, 50);
        jdbc.update("INSERT INTO scheduling_tenant (tenant, weight) VALUES (?, 3)", tenantOf(a));
        startPolicyWorkers(ClaimPolicy.FAIR);
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (count(a, "state = 'SUCCEEDED'") < 600 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(count(a, "state = 'SUCCEEDED'")).isEqualTo(600);
        // The window in which both are backlogged: from 0.5 s after the first start to A's last start.
        Double share = jdbc.queryForObject("""
                WITH w AS (
                    SELECT (SELECT min(started_at) FROM task_instance WHERE run_id IN (?, ?)) + interval '500 ms' AS lo,
                           (SELECT max(started_at) FROM task_instance WHERE run_id = ?) AS hi),
                s AS (
                    SELECT t.run_id, sum(EXTRACT(EPOCH FROM (least(t.finished_at, w.hi) - greatest(t.started_at, w.lo))))
                               AS secs
                    FROM task_instance t, w
                    WHERE t.run_id IN (?, ?) AND t.started_at < w.hi AND t.finished_at > w.lo
                    GROUP BY t.run_id)
                SELECT (SELECT secs FROM s WHERE run_id = ?) / (SELECT sum(secs) FROM s)""",
                Double.class, a, b, a, a, b, a);
        assertThat(share).as("A's share of slot-seconds at weight 3 against 1").isBetween(0.68, 0.82);
    }

    // ---- 5 and 8. Exactly once, fair and plain workers mixed, weights changing ----

    @Test
    @Timeout(120)
    void everyTaskRunsOnceAcrossTenantsAndPoliciesWhileWeightsChange() throws Exception {
        long deadlocksBefore = deadlocks();
        Random random = new Random(10);
        List<UUID> runs = new ArrayList<>();
        List<String> tenants = new ArrayList<>();
        for (int r = 0; r < 10; r++) {
            List<Spec> specs = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                specs.add(Spec.of("t" + i, "echo", "{}"));
            }
            UUID runId = createRun(specs);
            runs.add(runId);
            tenants.add(tenantOf(runId));
            jdbc.update("INSERT INTO scheduling_tenant (tenant, weight) VALUES (?, ?)", tenants.get(r),
                    1 + random.nextInt(10));
        }
        AtomicBoolean changing = new AtomicBoolean(true);
        Thread changer = Thread.ofVirtual().start(() -> {
            Random r = new Random(11);
            while (changing.get()) {
                jdbc.update("UPDATE scheduling_tenant SET weight = ?, updated_at = clock_timestamp() WHERE tenant = ?",
                        1 + r.nextInt(100), tenants.get(r.nextInt(tenants.size())));
                try {
                    Thread.sleep(3);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        for (int i = 1; i <= 8; i++) {
            ClaimPolicy policy = i % 2 == 0 ? ClaimPolicy.FIFO : ClaimPolicy.FAIR;
            startWorker("mix-" + i, settings(4, Duration.ofSeconds(5)).withPolicy(policy), handlers());
        }
        try {
            for (UUID runId : runs) {
                assertThat(awaitRunFinished(runId, Duration.ofSeconds(60))).isEqualTo("SUCCEEDED");
            }
        } finally {
            changing.set(false);
            changer.join();
        }
        assertThat(executions).hasSize(1000);
        assertThat(executions.values()).allMatch(n -> n.get() == 1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ANY (?) AND attempt <> 1",
                Long.class, (Object) runs.toArray(new UUID[0]))).isZero();
        assertThat(deadlocks()).isEqualTo(deadlocksBefore);
    }

    private long deadlocks() {
        return jdbc.queryForObject("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()",
                Long.class);
    }
}
