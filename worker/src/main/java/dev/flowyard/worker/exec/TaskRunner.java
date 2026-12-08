package dev.flowyard.worker.exec;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.HandlerRegistry;
import dev.flowyard.worker.handler.TaskContext;
import dev.flowyard.worker.handler.TaskLogger;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Executes one claimed task: runs its handler and records the outcome with fenced writes. */
public class TaskRunner {

    private static final Logger log = LoggerFactory.getLogger(TaskRunner.class);

    private final TaskStore store;
    private final HandlerRegistry handlers;
    private final FailurePolicy failures;
    private final ObjectMapper mapper;
    private final String workerId;

    public TaskRunner(TaskStore store, HandlerRegistry handlers, FailurePolicy failures, ObjectMapper mapper,
            String workerId) {
        this.store = store;
        this.handlers = handlers;
        this.failures = failures;
        this.mapper = mapper;
        this.workerId = workerId;
    }

    /**
     * Runs the task and records its outcome. A task never stays RUNNING because of this worker while it is alive:
     * if the outcome cannot be recorded (the database keeps failing after retries) the lease is released with a
     * fenced update so the task becomes READY again and runs once more (at-least-once). Only when the release
     * fails too does the task stay RUNNING until its lease expires.
     *
     * <p>{@code abandoning} turns true when shutdown gave up waiting: a handler that fails after that point
     * (typically interrupted) gets its task released instead of failed.
     */
    public void run(ClaimedTask task, BooleanSupplier abandoning) {
        TaskLogger taskLog = bestEffortLogger(task);
        taskLog.info("attempt " + task.attempt() + " started on worker " + workerId);
        String outputJson;
        try {
            Handler handler = handlers.find(task.handler()).orElseThrow(() -> new IllegalStateException(
                    "no handler '" + task.handler() + "' is registered on worker " + workerId));
            TaskContext context = new TaskContext(task.id(), task.runId(), task.taskKey(), task.attempt(),
                    task.idempotencyKey(), parse(task.input()), parseParams(task.params()), taskLog);
            JsonNode output = handler.handle(context);
            outputJson = output == null || output.isNull() || output.isMissingNode()
                    ? null : mapper.writeValueAsString(output);
        } catch (OutOfMemoryError fatal) {
            // The JVM may be unusable: hand the task back if possible, then let the error propagate.
            Thread.interrupted();
            releaseQuietly(task, "out of memory");
            throw fatal;
        } catch (Throwable error) {
            // Includes StackOverflowError and other errors raised by handler code: a failed attempt.
            handleFailure(task, error, taskLog, abandoning);
            return;
        }
        try {
            if (store.succeed(task, outputJson)) {
                taskLog.info("attempt " + task.attempt() + " succeeded");
            } else {
                lostLease(task, "success");
            }
        } catch (RuntimeException e) {
            log.error("Could not record success of task {} ({})", task.id(), task.taskKey(), e);
            releaseQuietly(task, "success could not be recorded");
        }
    }

    private void handleFailure(ClaimedTask task, Throwable error, TaskLogger taskLog, BooleanSupplier abandoning) {
        // Clear a pending interrupt so the database writes below are not aborted.
        Thread.interrupted();
        if (abandoning.getAsBoolean()) {
            log.warn("Releasing task {} ({}) on shutdown", task.id(), task.taskKey());
            releaseQuietly(task, "shutdown");
            return;
        }
        taskLog.error("attempt " + task.attempt() + " failed: " + FailurePolicy.describe(error));
        try {
            if (!failures.onFailure(task, error)) {
                lostLease(task, "failure");
            }
        } catch (RuntimeException e) {
            log.error("Could not record failure of task {} ({})", task.id(), task.taskKey(), e);
            releaseQuietly(task, "failure could not be recorded");
        }
    }

    /** Fenced release that never throws; logs when the task stays RUNNING until its lease expires. */
    private void releaseQuietly(ClaimedTask task, String reason) {
        try {
            if (store.release(task)) {
                log.warn("Released task {} ({}, attempt {}) back to READY: {}", task.id(), task.taskKey(),
                        task.attempt(), reason);
            } else {
                lostLease(task, "release");
            }
        } catch (RuntimeException e) {
            log.error("Could not release task {} ({}); it stays RUNNING until its lease expires", task.id(),
                    task.taskKey(), e);
        }
    }

    /** Task log writes are best effort: a failing write is dropped with a warning and never fails the task. */
    private TaskLogger bestEffortLogger(ClaimedTask task) {
        return (level, message) -> {
            try {
                store.log(task, level, message);
            } catch (RuntimeException e) {
                log.warn("Dropped task log line of task {} ({}): {}", task.id(), task.taskKey(), e.getMessage());
            }
        };
    }

    private void lostLease(ClaimedTask task, String outcome) {
        log.warn("Lease lost for task {} ({}, attempt {}); discarding {} result", task.id(), task.taskKey(),
                task.attempt(), outcome);
    }

    private JsonNode parse(String json) throws JsonProcessingException {
        return json == null ? mapper.nullNode() : mapper.readTree(json);
    }

    private JsonNode parseParams(String json) throws JsonProcessingException {
        return json == null ? mapper.createObjectNode() : mapper.readTree(json);
    }
}
