package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.HandlerRegistry;
import dev.flowyard.worker.handler.builtin.EchoHandler;
import dev.flowyard.worker.handler.builtin.FailRandomlyHandler;
import dev.flowyard.worker.handler.builtin.SleepHandler;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class ClaimAndExecutionIT extends ExecutionIT {

    private HandlerRegistry builtIns() {
        return HandlerRegistry.of(Map.of(
                BuiltInHandlers.ECHO, counting(new EchoHandler()),
                BuiltInHandlers.SLEEP, counting(new SleepHandler()),
                BuiltInHandlers.FAIL_RANDOMLY, counting(new FailRandomlyHandler(new Random(42)))));
    }

    @Test
    @Timeout(30)
    void diamondDagCompletesWithThreeWorkersAndEveryTaskRunsOnce() throws Exception {
        //        a
        //      / | \
        //     b  c  d
        //      \/ \/
        //      e   f
        //       \ /
        //        g
        //       / \
        //      h   i
        //       \ /
        //        j
        String sleep = "{\"millis\": 30}";
        UUID runId = createRun(List.of(
                Spec.of("a", "echo", "{\"message\": \"start\"}"),
                Spec.of("b", "sleep", sleep, "a"),
                Spec.of("c", "sleep", sleep, "a"),
                Spec.of("d", "sleep", sleep, "a"),
                Spec.of("e", "echo", "{}", "b", "c"),
                Spec.of("f", "echo", "{}", "c", "d"),
                Spec.of("g", "sleep", sleep, "e", "f"),
                Spec.of("h", "sleep", sleep, "g"),
                Spec.of("i", "sleep", sleep, "g"),
                Spec.of("j", "echo", "{\"message\": \"done\"}", "h", "i")));

        startWorkers(3, 2, builtIns());

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(20))).isEqualTo("SUCCEEDED");
        assertThat(taskStates(runId).values()).hasSize(10).containsOnly("SUCCEEDED");
        assertThat(executions).hasSize(10);
        assertThat(executions.values()).allMatch(count -> count.get() == 1);
        assertThat(startedLogLines(runId).values()).hasSize(10).containsOnly(1);
        assertThat(jdbc.queryForList("SELECT DISTINCT attempt FROM task_instance WHERE run_id = ?", Integer.class,
                runId)).containsExactly(1);
        assertThat(jdbc.queryForObject("SELECT finished_at IS NOT NULL FROM run WHERE id = ?", Boolean.class,
                runId)).isTrue();
        assertThat(jdbc.queryForObject("SELECT output::text FROM task_instance WHERE run_id = ? AND task_key = 'j'",
                String.class, runId)).isEqualTo("{\"message\": \"done\"}");

        // A child never starts before all of its parents have finished.
        Map<String, List<String>> parents = Map.of("e", List.of("b", "c"), "f", List.of("c", "d"),
                "g", List.of("e", "f"), "h", List.of("g"), "i", List.of("g"), "j", List.of("h", "i"));
        List<String> events = new ArrayList<>(timeline);
        parents.forEach((child, ps) -> ps.forEach(parent ->
                assertThat(events.indexOf("end:" + parent)).isLessThan(events.indexOf("start:" + child))));
    }

    @Test
    @Timeout(60)
    void thousandIndependentTasksWithEightWorkersRunExactlyOnce() throws Exception {
        List<Spec> specs = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            specs.add(Spec.of("t" + i, "echo", "{\"i\": " + i + "}"));
        }
        UUID runId = createRun(specs);

        startWorkers(8, 4, builtIns());

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(45))).isEqualTo("SUCCEEDED");
        Map<String, String> states = taskStates(runId);
        assertThat(states).hasSize(1000);
        assertThat(states.values()).containsOnly("SUCCEEDED");
        assertThat(executions).hasSize(1000);
        assertThat(executions.values()).allMatch(count -> count.get() == 1);
        assertThat(startedLogLines(runId).values()).hasSize(1000).containsOnly(1);
        List<String> workers = jdbc.queryForList(
                "SELECT DISTINCT worker_id FROM task_instance WHERE run_id = ?", String.class, runId);
        assertThat(workers).hasSizeGreaterThan(1).allMatch(w -> w.startsWith("worker-"));
    }

    @Test
    @Timeout(30)
    void failedTaskMarksDescendantsUpstreamFailedAndRunFailed() throws Exception {
        // a (always fails) -> b -> c, a -> e, and an independent branch d -> f that still completes.
        UUID runId = createRun(List.of(
                Spec.of("a", "fail.randomly", "{\"p\": 1.0}"),
                Spec.of("b", "echo", "{}", "a"),
                Spec.of("c", "echo", "{}", "b"),
                Spec.of("e", "echo", "{}", "a"),
                Spec.of("d", "sleep", "{\"millis\": 200}"),
                Spec.of("f", "echo", "{}", "d")));

        startWorkers(2, 2, builtIns());

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(20))).isEqualTo("FAILED");
        Map<String, String> states = taskStates(runId);
        assertThat(states).containsEntry("a", "DEAD").containsEntry("b", "UPSTREAM_FAILED")
                .containsEntry("c", "UPSTREAM_FAILED").containsEntry("e", "UPSTREAM_FAILED");
        assertThat(jdbc.queryForObject("SELECT error FROM task_instance WHERE run_id = ? AND task_key = 'a'",
                String.class, runId)).startsWith("RandomFailureException: random failure (p=1.0");
        assertThat(jdbc.queryForObject("SELECT finished_at IS NOT NULL FROM run WHERE id = ?", Boolean.class,
                runId)).isTrue();

        // The independent branch drains; downstream of the failure nothing ran.
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!"SUCCEEDED".equals(taskStates(runId).get("f")) && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        assertThat(taskStates(runId)).containsEntry("d", "SUCCEEDED").containsEntry("f", "SUCCEEDED");
        assertThat(runState(runId)).isEqualTo("FAILED");
        for (String key : List.of("b", "c", "e")) {
            assertThat(executions).doesNotContainKey(taskId(runId, key));
        }
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM task_log l JOIN task_instance t ON t.id = l.task_instance_id
                WHERE t.run_id = ? AND t.task_key = 'a' AND l.level = 'ERROR'""", Integer.class, runId))
                .isEqualTo(1);
    }

    @Test
    @Timeout(30)
    void unknownHandlerFailsTheTask() throws Exception {
        UUID runId = createRun(List.of(Spec.of("x", "teleport", "{}")));

        startWorkers(1, 1, builtIns());

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(10))).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT error FROM task_instance WHERE run_id = ?", String.class, runId))
                .contains("no handler 'teleport' is registered on worker worker-1");
    }

    @Test
    @Timeout(30)
    void shutdownLetsInFlightTasksFinishWithinGrace() throws Exception {
        UUID runId = createRun(List.of(Spec.of("slow", "sleep", "{\"millis\": 400}")));
        ClaimLoop loop = startWorker("graceful", settings(1, Duration.ofSeconds(5)), builtIns());
        awaitState(runId, "slow", "RUNNING");

        loop.stop();

        assertThat(taskStates(runId)).containsEntry("slow", "SUCCEEDED");
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    @Test
    @Timeout(30)
    void shutdownReleasesTasksThatOutliveTheGracePeriod() throws Exception {
        UUID runId = createRun(List.of(Spec.of("stuck", "sleep", "{\"millis\": 20000}")));
        ClaimLoop loop = startWorker("impatient", settings(1, Duration.ofMillis(200)), builtIns());
        awaitState(runId, "stuck", "RUNNING");

        loop.stop();

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT state, lease_token, worker_id, attempt FROM task_instance WHERE run_id = ?", runId);
        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("lease_token")).isNull();
        assertThat(row.get("worker_id")).isNull();
        // A release is not a failure: the claim's attempt is taken back.
        assertThat(row.get("attempt")).isEqualTo(0);
        assertThat(runState(runId)).isEqualTo("RUNNING");
    }

    @Test
    @Timeout(30)
    void idleWorkersClaimNothingAndConcurrencyIsBounded() throws Exception {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        Handler tracking = context -> {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(50);
                return null;
            } finally {
                inFlight.decrementAndGet();
            }
        };
        List<Spec> specs = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            specs.add(Spec.of("t" + i, "track", "{}"));
        }
        UUID runId = createRun(specs);

        startWorker("bounded", settings(3, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of("track", tracking)));

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(20))).isEqualTo("SUCCEEDED");
        assertThat(maxInFlight.get()).isBetween(1, 3);
        Set<Object> outputs = new HashSet<>(jdbc.queryForList(
                "SELECT output FROM task_instance WHERE run_id = ?", Object.class, runId));
        assertThat(outputs).containsOnlyNulls();
    }

    private void awaitState(UUID runId, String key, String state) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!state.equals(taskStates(runId).get(key))) {
            assertThat(System.nanoTime()).as("task %s reaches %s", key, state).isLessThan(deadline);
            Thread.sleep(10);
        }
    }
}
