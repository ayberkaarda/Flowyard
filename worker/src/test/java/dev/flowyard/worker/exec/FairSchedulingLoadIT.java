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

    /**
     * Gate F3 in small: weights 1, 1, 2 and 4 on 4 workers x 4 slots; every tenant within 15 % of its fair share and
     * Jain's index at least 0.98. With the quota spanning only the claim's limit, concurrent claims that found the
     * chosen tenant's first rows held took more rows of the same tenant (its slack) instead of the next tenant in
     * fair order, which favoured the light tenants (w1 up to 1.7 of its share, w4 0.73).
     */
    @Test
    @Timeout(120)
    void fourTenantsShareTheSlotsByWeight() throws Exception {
        int[] weights = {1, 1, 2, 4};
        List<UUID> runs = new ArrayList<>();
        for (int i = 0; i < weights.length; i++) {
            UUID run = sleepRun("f" + i + "-", 900, 50);
            runs.add(run);
            jdbc.update("INSERT INTO scheduling_tenant (tenant, weight) VALUES (?, ?)", tenantOf(run), weights[i]);
        }
        for (int i = 1; i <= 4; i++) {
            startWorker("f3-" + i, settings(4, Duration.ofSeconds(5)), handlers());
        }
        UUID heaviest = runs.get(3);
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (count(heaviest, "state = 'SUCCEEDED'") < 900 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        // Window: 0.5 s after the first claim to 0.3 s before the heaviest tenant's last claim (all backlogged).
        List<Double> secs = new ArrayList<>();
        for (UUID run : runs) {
            secs.add(jdbc.queryForObject("""
                    WITH w AS (
                        SELECT (SELECT min(started_at) FROM task_instance WHERE run_id = ANY (?)) + interval '500 ms' AS lo,
                               (SELECT max(started_at) FROM task_instance WHERE run_id = ?) - interval '300 ms' AS hi)
                    SELECT coalesce(sum(EXTRACT(EPOCH FROM (least(coalesce(t.finished_at, w.hi), w.hi)
                                                           - greatest(t.started_at, w.lo)))), 0)
                    FROM task_instance t, w
                    WHERE t.run_id = ? AND t.started_at < w.hi AND coalesce(t.finished_at, w.hi) > w.lo""",
                    Double.class, (Object) runs.toArray(new UUID[0]), heaviest, run));
        }
        double total = secs.stream().mapToDouble(Double::doubleValue).sum();
        double sumX = 0;
        double sumX2 = 0;
        double worst = 0;
        StringBuilder shares = new StringBuilder();
        for (int i = 0; i < weights.length; i++) {
            double x = (secs.get(i) / total) / (weights[i] / 8.0);
            sumX += x;
            sumX2 += x * x;
            worst = Math.max(worst, Math.abs(x - 1));
            shares.append(String.format("w%d: %.3f of fair; ", weights[i], x));
        }
        double jain = sumX * sumX / (weights.length * sumX2);
        System.out.println("F3 in small: " + shares + "Jain " + jain);
        assertThat(jain).as(shares.toString()).isGreaterThanOrEqualTo(0.98);
        assertThat(worst).as(shares.toString()).isLessThanOrEqualTo(0.15);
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
