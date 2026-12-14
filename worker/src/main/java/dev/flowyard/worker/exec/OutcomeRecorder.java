package dev.flowyard.worker.exec;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.AttemptFailures.Outcome;
import dev.flowyard.common.execution.Backoff;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.common.execution.LogText;
import dev.flowyard.worker.handler.TaskLogger;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.TransactionException;

/**
 * Records the outcome of an attempt with fenced writes and the shared rules: a success (output checks, the fan-out
 * plan, the completion transaction), a failed attempt under the retry policy, and the releases that hand a task back.
 * Every method returns the attempt's outcome ({@link WorkerTelemetry} outcome values) and never leaves a task
 * {@code RUNNING} because of a failure it can handle: when the outcome cannot be recorded the task is released, and
 * only when the release fails too does it stay {@code RUNNING} until the reaper finds its lease expired.
 *
 * <ul>
 *   <li>An outcome the database rejects (for example an output it cannot store) is a failed attempt under the retry
 *       policy, so it cannot loop.</li>
 *   <li>A success that cannot be recorded because the database is failing hands the task back without spending an
 *       attempt, after a growing delay ({@link #unrecordedReleaseDelay}), at most {@link #MAX_UNRECORDED_RELEASES}
 *       times; after that the attempt counts as failed.</li>
 *   <li>A failure that cannot be recorded hands the task back with the attempt still counted.</li>
 * </ul>
 *
 * <p>Extracted from {@link TaskRunner} so that every caller records outcomes the same way (ADR 0012). It does not
 * run handlers, renew leases or enforce timeouts.
 */
public final class OutcomeRecorder {

    // TaskRunner's logger on purpose: the outcome messages keep the logger name they had before the extraction.
    private static final Logger log = LoggerFactory.getLogger(TaskRunner.class);

    /**
     * How often a task may be handed back because its success could not be recorded (database failing) before the
     * attempt counts as failed. With the retry policy on top, a task runs at most
     * {@code (MAX_UNRECORDED_RELEASES + 1) * maxAttempts} times.
     */
    public static final int MAX_UNRECORDED_RELEASES = 3;

    /** Receives the database calls that record outcomes, to time and trace them. */
    public interface Listener {

        /** Runs a database call named {@code operation} (for example {@code complete}). */
        <T> T db(String operation, Supplier<T> call);

        /** Runs the store call that records a successful attempt, whatever its result. */
        <T> T completion(Supplier<T> call);

        /** The retry policy's answer to a failed attempt that reached the database (the worker API reports it). */
        default void failureRecorded(ClaimedTask task, Outcome outcome) {
        }
    }

    private final TaskStore store;
    private final ObjectMapper mapper;
    private final Listener listener;

    public OutcomeRecorder(TaskStore store, ObjectMapper mapper, Listener listener) {
        this.store = store;
        this.mapper = mapper;
        this.listener = listener;
    }

    /**
     * Records a successful attempt with its {@code output} (null, a null node or a missing node store no output);
     * {@code taskLog} receives "attempt N succeeded" once it is recorded.
     */
    public String success(ClaimedTask task, JsonNode output, TaskLogger taskLog) {
        String outputJson;
        try {
            outputJson = output == null || output.isNull() || output.isMissingNode()
                    ? null : mapper.writeValueAsString(output);
        } catch (JsonProcessingException e) {
            return failure(task, FailureKind.HANDLER_ERROR, AttemptFailures.describe(e));
        }
        if (outputJson != null && containsNul(output)) {
            return failure(task, FailureKind.HANDLER_ERROR, "output could not be stored: it contains a NUL "
                    + "character (U+0000), which the database cannot store; encode binary data (for example as "
                    + "base64)");
        }
        List<FanOutPlanner.Plan> plans;
        try {
            // A fan-out source: plan its children before any transaction; an invalid list fails the attempt.
            plans = store.plan(task, outputJson);
        } catch (FanOutPlanner.FanOutException e) {
            return failure(task, FailureKind.HANDLER_ERROR, e.getMessage());
        } catch (RuntimeException e) {
            return failure(task, FailureKind.HANDLER_ERROR,
                    "fan-out could not be planned: " + AttemptFailures.describe(e));
        }
        try {
            String json = outputJson;
            if (listener.db("complete", () -> listener.completion(() -> store.succeed(task, json, plans)))) {
                taskLog.info("attempt " + task.attempt() + " succeeded");
                return WorkerTelemetry.SUCCEEDED;
            }
            return lostLease(task, "success");
        } catch (TransientDataAccessException | DataAccessResourceFailureException | TransactionException e) {
            // A transaction that could not begin (no free connection) or end is no DataAccessException, but it says
            // as little about the outcome.
            log.error("Could not record success of task {} ({})", task.id(), task.taskKey(), e);
            if (task.releases() >= MAX_UNRECORDED_RELEASES) {
                // Handed back often enough: a write that keeps failing must not re-run the task without bound.
                return failure(task, FailureKind.HANDLER_ERROR, "outcome could not be recorded after "
                        + (task.releases() + 1) + " executions: " + AttemptFailures.describe(rootCause(e)));
            }
            // The database is failing, not the outcome at fault: hand the task back without spending an attempt,
            // after a growing delay.
            return releaseUnrecorded(task, unrecordedReleaseDelay(task.releases()));
        } catch (RuntimeException e) {
            // The database rejects this outcome; releasing would only run the task again and again with the same
            // result. It is a failed attempt under the retry policy.
            log.warn("Output of task {} ({}) was rejected by the database: {}", task.id(), task.taskKey(),
                    LogText.clean(AttemptFailures.describe(e)));
            return failure(task, FailureKind.HANDLER_ERROR,
                    "output could not be stored: " + AttemptFailures.describe(rootCause(e)));
        }
    }

    /** Records a failed attempt under the shared retry policy: a retry after backoff, or the dead-letter queue. */
    public String failure(ClaimedTask task, FailureKind kind, String error) {
        // Clear a pending interrupt so the database writes below are not aborted.
        Thread.interrupted();
        String text = LogText.clean(error);
        String failed = kind == FailureKind.ATTEMPT_TIMEOUT ? WorkerTelemetry.TIMEOUT : WorkerTelemetry.FAILED;
        try {
            Outcome outcome = listener.db("complete", () -> store.fail(task, kind, error));
            listener.failureRecorded(task, outcome);
            switch (outcome.result()) {
                case RETRY_SCHEDULED -> log.info("Task {} ({}) attempt {}/{} failed ({}): {}; retry in {} ms",
                        task.id(), task.taskKey(), outcome.attempt(), outcome.maxAttempts(), kind, text,
                        outcome.delayMillis());
                case DEAD -> log.warn("Task {} ({}) attempt {}/{} failed ({}): {}; moved to the dead-letter queue",
                        task.id(), task.taskKey(), outcome.attempt(), outcome.maxAttempts(), kind, text);
                case LEASE_LOST -> {
                    return lostLease(task, "failure");
                }
            }
            return failed;
        } catch (RuntimeException e) {
            log.error("Could not record failure of task {} ({}): {}", task.id(), task.taskKey(), text, e);
            // The attempt did fail: it stays counted.
            release(task, "failure could not be recorded", true);
            return failed;
        }
    }

    /**
     * Hands the task back after its outcome could not be recorded, without spending the attempt: {@code release_count}
     * goes up and the task waits {@code delay} before it can run again. Never throws.
     */
    public String releaseUnrecorded(ClaimedTask task, Duration delay) {
        Thread.interrupted();
        try {
            if (store.releaseUnrecorded(task, delay)) {
                log.warn("Released task {} ({}, attempt {}) back to READY in {} ms: success could not be recorded "
                        + "(release {} of {})", task.id(), task.taskKey(), task.attempt(), delay.toMillis(),
                        task.releases() + 1, MAX_UNRECORDED_RELEASES);
                return WorkerTelemetry.RELEASED;
            }
            return lostLease(task, "release");
        } catch (RuntimeException e) {
            log.error("Could not release task {} ({}); it stays RUNNING until its lease expires", task.id(),
                    task.taskKey(), e);
            return WorkerTelemetry.RELEASED;
        }
    }

    /** Fenced release that never throws and takes the attempt back; see {@link #release(ClaimedTask, String, boolean)}. */
    public String release(ClaimedTask task, String reason) {
        return release(task, reason, false);
    }

    /**
     * Fenced release that never throws; logs when the task stays RUNNING until its lease expires. With
     * {@code counted} the attempt keeps counting (it failed); otherwise it is taken back.
     */
    public String release(ClaimedTask task, String reason, boolean counted) {
        Thread.interrupted();
        try {
            if (counted ? store.releaseCounted(task) : store.release(task)) {
                log.warn("Released task {} ({}, attempt {}) back to READY: {}", task.id(), task.taskKey(),
                        task.attempt(), reason);
                return WorkerTelemetry.RELEASED;
            }
            return lostLease(task, "release");
        } catch (RuntimeException e) {
            log.error("Could not release task {} ({}); it stays RUNNING until its lease expires", task.id(),
                    task.taskKey(), e);
            return WorkerTelemetry.RELEASED;
        }
    }

    /** Logs a lost lease and returns the outcome: {@code cancelled} when the run was cancelled, else {@code lost_lease}. */
    public String lostLease(ClaimedTask task, String outcome) {
        if (cancelled(task)) {
            log.info("Task {} ({}, attempt {}) was cancelled; discarding {} result", task.id(), task.taskKey(),
                    task.attempt(), outcome);
            return WorkerTelemetry.CANCELLED;
        }
        log.warn("Lease lost for task {} ({}, attempt {}); discarding {} result", task.id(), task.taskKey(),
                task.attempt(), outcome);
        return WorkerTelemetry.LOST_LEASE;
    }

    /** Whether the fenced write failed because the run was cancelled (best effort: false when unknown). */
    private boolean cancelled(ClaimedTask task) {
        Thread.interrupted();
        try {
            return store.isCancelled(task);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Delay before a task whose outcome could not be recorded may run again: 500 ms, 1 s, 2 s, ... up to 30 s. */
    public static Duration unrecordedReleaseDelay(int releases) {
        return Duration.ofMillis(Backoff.ceilingMillis(releases + 1, 250, 30_000));
    }

    private static Throwable rootCause(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }

    /** Whether any string or field name of the tree contains U+0000, which PostgreSQL cannot store in jsonb. */
    public static boolean containsNul(JsonNode node) {
        if (node == null) {
            return false;
        }
        if (node.isTextual()) {
            return node.textValue().indexOf((char) 0) >= 0;
        }
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (field.getKey().indexOf((char) 0) >= 0 || containsNul(field.getValue())) {
                    return true;
                }
            }
            return false;
        }
        if (node.isArray()) {
            for (JsonNode element : node) {
                if (containsNul(element)) {
                    return true;
                }
            }
        }
        return false;
    }
}
