package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.common.execution.Backoff;
import dev.flowyard.common.execution.DeadLetters;
import dev.flowyard.common.execution.DeadLetters.Requeue;
import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.HandlerRegistry;
import dev.flowyard.worker.handler.builtin.EchoHandler;
import dev.flowyard.worker.handler.builtin.FailRandomlyHandler;
import dev.flowyard.worker.handler.builtin.SleepHandler;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Retries with full-jitter backoff, dead-lettering after the last attempt, and requeue. */
class RetryAndDeadLetterIT extends ExecutionIT {

    private static final Pattern RETRY_DELAY = Pattern.compile("retry in (\\d+) ms");

    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE));
    private final DeadLetters deadLetters = new DeadLetters(JdbcClient.create(DATA_SOURCE));

    private Requeue requeue(UUID taskId) {
        return tx.execute(status -> deadLetters.requeue(taskId));
    }

    private Map<String, Object> deadLetter(UUID taskId) {
        return jdbc.queryForMap("SELECT reason, last_error, attempts FROM dead_letter WHERE task_instance_id = ?",
                taskId);
    }

    private int deadLetterCount(UUID taskId) {
        return jdbc.queryForObject("SELECT count(*) FROM dead_letter WHERE task_instance_id = ?", Integer.class,
                taskId);
    }

    private void awaitTaskState(UUID runId, String key, String state, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!state.equals(taskStates(runId).get(key))) {
            assertThat(System.nanoTime()).as("task %s reaches %s", key, state).isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    @Test
    @Timeout(60)
    void alwaysFailingTaskIsDeadLetteredAfterMaxAttemptsWithJitteredBackoffAndRequeueRunsItAgain()
            throws Exception {
        int base = 200;
        int cap = 5_000;
        AtomicBoolean failing = new AtomicBoolean(true);
        List<Long> starts = new CopyOnWriteArrayList<>();
        Handler flaky = context -> {
            starts.add(System.nanoTime());
            if (failing.get()) {
                throw new IllegalStateException("planned failure in attempt " + context.attempt());
            }
            return null;
        };
        // a (flaky) -> b -> c; d is independent.
        UUID runId = createRun(List.of(
                Spec.of("a", "flaky", "{}"),
                Spec.of("b", "echo", "{}", "a"),
                Spec.of("c", "echo", "{}", "b"),
                Spec.of("d", "echo", "{}")), new Retry(3, base, cap, 60_000));
        UUID a = taskId(runId, "a");
        startWorker("retrier", settings(2, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of(
                "flaky", counting(flaky), BuiltInHandlers.ECHO, counting(new EchoHandler()))));

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(20))).isEqualTo("FAILED");

        // Exactly maxAttempts executions, then DEAD with a dead letter carrying reason and last error.
        assertThat(executions.get(a).get()).isEqualTo(3);
        assertThat(starts).hasSize(3);
        assertThat(jdbc.queryForObject("SELECT attempt FROM task_instance WHERE id = ?", Integer.class, a))
                .isEqualTo(3);
        assertThat(taskStates(runId)).containsEntry("a", "DEAD").containsEntry("b", "UPSTREAM_FAILED")
                .containsEntry("c", "UPSTREAM_FAILED");
        assertThat(deadLetter(a)).containsEntry("reason", "HANDLER_ERROR").containsEntry("attempts", 3)
                .containsEntry("last_error", "IllegalStateException: planned failure in attempt 3");

        // Each retry waited a delay drawn from [0, min(cap, base * 2^attempt)], so the window grows per attempt.
        List<Long> delays = new ArrayList<>();
        for (String line : jdbc.queryForList(
                "SELECT message FROM task_log WHERE task_instance_id = ? AND message LIKE '%retry in%' ORDER BY id",
                String.class, a)) {
            Matcher m = RETRY_DELAY.matcher(line);
            assertThat(m.find()).isTrue();
            delays.add(Long.parseLong(m.group(1)));
        }
        assertThat(delays).hasSize(2);
        for (int attempt = 1; attempt <= 2; attempt++) {
            long ceiling = Backoff.ceilingMillis(attempt, base, cap);
            assertThat(ceiling).isEqualTo(base * (1L << attempt));
            long delay = delays.get(attempt - 1);
            assertThat(delay).as("delay after attempt %d", attempt).isBetween(0L, ceiling);
            long gapMillis = (starts.get(attempt) - starts.get(attempt - 1)) / 1_000_000;
            assertThat(gapMillis).as("gap before attempt %d", attempt + 1).isGreaterThanOrEqualTo(delay - 20);
        }
        assertThat(Backoff.ceilingMillis(2, base, cap)).isGreaterThan(Backoff.ceilingMillis(1, base, cap));

        // Requeue: fresh attempt counter, descendants back to PENDING, run re-opened; this time it succeeds.
        failing.set(false);
        Requeue requeued = requeue(a);
        assertThat(requeued.status()).isEqualTo(DeadLetters.Status.REQUEUED);
        assertThat(requeued.runState()).isEqualTo("RUNNING");
        assertThat(deadLetterCount(a)).isZero();

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(20))).isEqualTo("SUCCEEDED");
        assertThat(taskStates(runId).values()).containsOnly("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT attempt FROM task_instance WHERE id = ?", Integer.class, a))
                .isEqualTo(1);
        assertThat(executions.get(a).get()).isEqualTo(4);

        // Requeue of a task that is not dead-lettered is refused; unknown tasks are reported as such.
        assertThat(requeue(a).status()).isEqualTo(DeadLetters.Status.NOT_DEAD_LETTERED);
        assertThat(requeue(UUID.randomUUID()).status()).isEqualTo(DeadLetters.Status.NOT_FOUND);
    }

    @Test
    @Timeout(60)
    void failRandomlyWithCertainFailureEndsInTheDeadLetterQueue() throws Exception {
        UUID runId = createRun(List.of(Spec.of("doomed", "fail.randomly", "{\"p\": 1.0}")),
                new Retry(4, 10, 50, 60_000));
        startWorker("doom", settings(1, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of(
                BuiltInHandlers.FAIL_RANDOMLY, counting(new FailRandomlyHandler(new Random(7))))));

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(20))).isEqualTo("FAILED");
        UUID doomed = taskId(runId, "doomed");
        assertThat(executions.get(doomed).get()).isEqualTo(4);
        assertThat(deadLetter(doomed)).containsEntry("attempts", 4).containsEntry("reason", "HANDLER_ERROR");
        assertThat((String) deadLetter(doomed).get("last_error")).startsWith("RandomFailureException");
    }

    @Test
    @Timeout(60)
    void requeueKeepsDescendantsBlockedByAnotherDeadTaskAndTheRunFailed() throws Exception {
        // x and y both fail once (single attempt); z depends on both.
        AtomicBoolean failing = new AtomicBoolean(true);
        Handler flaky = context -> {
            if (failing.get()) {
                throw new IllegalStateException("down");
            }
            return null;
        };
        UUID runId = createRun(List.of(
                Spec.of("x", "flaky", "{}"), Spec.of("y", "flaky", "{}"), Spec.of("z", "echo", "{}", "x", "y")));
        startWorker("blocked", settings(2, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of(
                "flaky", flaky, BuiltInHandlers.ECHO, new EchoHandler())));
        assertThat(awaitRunFinished(runId, Duration.ofSeconds(20))).isEqualTo("FAILED");
        awaitTaskState(runId, "y", "DEAD", Duration.ofSeconds(10));
        awaitTaskState(runId, "x", "DEAD", Duration.ofSeconds(10));

        failing.set(false);
        Requeue first = requeue(taskId(runId, "x"));
        assertThat(first.runState()).as("y is still dead").isEqualTo("FAILED");
        awaitTaskState(runId, "x", "SUCCEEDED", Duration.ofSeconds(10));
        assertThat(taskStates(runId)).containsEntry("z", "UPSTREAM_FAILED");

        Requeue second = requeue(taskId(runId, "y"));
        assertThat(second.runState()).isEqualTo("RUNNING");
        assertThat(awaitRunFinished(runId, Duration.ofSeconds(20))).isEqualTo("SUCCEEDED");
        assertThat(taskStates(runId).values()).containsOnly("SUCCEEDED");
    }

    @Test
    @Timeout(60)
    void attemptThatOutlivesItsTimeoutIsInterruptedAndCountsAsAFailure() throws Exception {
        UUID runId = createRun(List.of(Spec.of("slow", "sleep", "{\"millis\": 20000}")),
                new Retry(2, 0, 0, 300));
        startWorker("timer", settings(1, Duration.ofSeconds(5)), HandlerRegistry.of(Map.of(
                BuiltInHandlers.SLEEP, counting(new SleepHandler()))));

        assertThat(awaitRunFinished(runId, Duration.ofSeconds(15))).isEqualTo("FAILED");
        UUID slow = taskId(runId, "slow");
        assertThat(executions.get(slow).get()).isEqualTo(2);
        assertThat(deadLetter(slow)).containsEntry("reason", "ATTEMPT_TIMEOUT")
                .containsEntry("last_error", "attempt timed out after 300 ms");
        // The interrupted handler ended without writing an output.
        assertThat(jdbc.queryForObject("SELECT output FROM task_instance WHERE id = ?", String.class, slow)).isNull();
    }
}
