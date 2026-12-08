package dev.flowyard.worker.exec;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.AttemptFailures.Outcome;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.HandlerRegistry;
import dev.flowyard.worker.handler.TaskContext;
import dev.flowyard.worker.handler.TaskLogger;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Executes one claimed task: runs its handler on a separate virtual thread and, while it runs, renews the lease
 * every heartbeat interval and enforces the attempt timeout. The outcome is recorded with fenced writes.
 *
 * <ul>
 *   <li>Heartbeat updates no row: another party owns the task now (the reaper reclaimed it) or its run was
 *       cancelled. The handler is interrupted and its result discarded.</li>
 *   <li>No heartbeat has succeeded for {@code lease - heartbeat interval} (database unreachable, a hung
 *       connection): the lease is given up before it can expire, the same way. This is judged on the
 *       supervisor's clock; heartbeats run on their own thread, so a call that never returns cannot stall it.</li>
 *   <li>The attempt runs longer than the task's {@code timeoutMillis}: the handler is interrupted and the attempt
 *       fails with {@link FailureKind#ATTEMPT_TIMEOUT} under the shared retry policy.</li>
 * </ul>
 *
 * <p>A handler that ignores interrupts keeps its virtual thread, and the worker slot, until it returns; it can no
 * longer change anything: its task log writes are fenced by lease token and attempt, and its result is never
 * recorded.
 */
public class TaskRunner {

    private static final Logger log = LoggerFactory.getLogger(TaskRunner.class);
    private static final Duration HANDLER_STOP_WAIT = Duration.ofSeconds(1);
    /** Upper bound of how often the supervisor checks an in-flight heartbeat. */
    private static final Duration MAX_HEARTBEAT_POLL = Duration.ofMillis(50);

    private final TaskStore store;
    private final HandlerRegistry handlers;
    private final ObjectMapper mapper;
    private final String workerId;
    private final Duration leaseDuration;
    private final Duration heartbeatInterval;

    public TaskRunner(TaskStore store, HandlerRegistry handlers, ObjectMapper mapper, String workerId,
            Duration leaseDuration, Duration heartbeatInterval) {
        if (heartbeatInterval.isNegative() || heartbeatInterval.isZero()
                || heartbeatInterval.multipliedBy(2).compareTo(leaseDuration) >= 0) {
            throw new IllegalArgumentException("heartbeat interval (" + heartbeatInterval
                    + ") must be positive and shorter than half the lease (" + leaseDuration + ")");
        }
        this.store = store;
        this.handlers = handlers;
        this.mapper = mapper;
        this.workerId = workerId;
        this.leaseDuration = leaseDuration;
        this.heartbeatInterval = heartbeatInterval;
    }

    /**
     * Runs the task and records its outcome. A task never stays RUNNING because of this worker while it is alive:
     * if the outcome cannot be recorded (the database keeps failing after retries) the lease is released with a
     * fenced update so the task becomes READY again and runs once more (at-least-once). Only when the release
     * fails too does the task stay RUNNING until the reaper finds its lease expired.
     *
     * <p>An interrupt of the calling thread means shutdown gave up waiting ({@code abandoning} is then true): the
     * handler is interrupted and the task released without counting a failure.
     */
    public void run(ClaimedTask task, BooleanSupplier abandoning) {
        TaskLogger taskLog = fencedLogger(task);
        taskLog.info("attempt " + task.attempt() + " started on worker " + workerId);
        Optional<Handler> handler = handlers.find(task.handler());
        if (handler.isEmpty()) {
            recordFailure(task, FailureKind.HANDLER_ERROR,
                    "no handler '" + task.handler() + "' is registered on worker " + workerId);
            return;
        }
        TaskContext context;
        try {
            context = new TaskContext(task.id(), task.runId(), task.taskKey(), task.attempt(),
                    task.idempotencyKey(), parse(task.input()), parseParams(task.params()), taskLog);
        } catch (JsonProcessingException e) {
            recordFailure(task, FailureKind.HANDLER_ERROR, AttemptFailures.describe(e));
            return;
        }
        Handler h = handler.get();
        FutureTask<JsonNode> work = new FutureTask<>(() -> h.handle(context));
        Thread handlerThread = Thread.ofVirtual().name("handler-" + workerId + "-" + task.taskKey()).start(work);
        supervise(task, work, handlerThread, taskLog, abandoning);
        if (!abandoning.getAsBoolean()) {
            awaitHandlerExit(task, handlerThread);
        }
    }

    private void supervise(ClaimedTask task, FutureTask<JsonNode> work, Thread handlerThread, TaskLogger taskLog,
            BooleanSupplier abandoning) {
        long start = System.nanoTime();
        long attemptDeadline = start + TimeUnit.MILLISECONDS.toNanos(task.timeoutMillis());
        long heartbeatNanos = heartbeatInterval.toNanos();
        // Give the lease up one heartbeat interval before it can expire, so the handler is stopped before the
        // reaper may hand the task to another worker.
        long giveUpNanos = leaseDuration.toNanos() - heartbeatNanos;
        long pollNanos = Math.min(heartbeatNanos / 10, MAX_HEARTBEAT_POLL.toNanos());
        long lastRenewal = start;
        long nextHeartbeat = start + heartbeatNanos;
        FutureTask<Boolean> heartbeat = null;
        long heartbeatStarted = 0;
        while (true) {
            long now = System.nanoTime();
            if (heartbeat != null && heartbeat.isDone()) {
                try {
                    if (!heartbeat.get()) {
                        stopHandler(task, handlerThread);
                        lostLease(task, "running");
                        return;
                    }
                    // Measured from the start of the call: the lease runs at least that long.
                    lastRenewal = heartbeatStarted;
                } catch (ExecutionException failure) {
                    Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                    log.warn("Heartbeat of task {} ({}) failed: {}", task.id(), task.taskKey(), cause.getMessage());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                heartbeat = null;
            }
            if (now - attemptDeadline >= 0) {
                stopHandler(task, handlerThread);
                recordFailure(task, FailureKind.ATTEMPT_TIMEOUT,
                        "attempt timed out after " + task.timeoutMillis() + " ms");
                return;
            }
            if (now - (lastRenewal + giveUpNanos) >= 0) {
                // Time-based, whether or not a heartbeat call ever returns (a hung connection cannot stall this).
                log.warn("Task {} ({}): lease not renewed for {} ms; giving it up before it expires", task.id(),
                        task.taskKey(), TimeUnit.NANOSECONDS.toMillis(now - lastRenewal));
                stopHandler(task, handlerThread);
                lostLease(task, "running");
                return;
            }
            if (heartbeat == null && now - nextHeartbeat >= 0) {
                heartbeatStarted = now;
                heartbeat = new FutureTask<>(() -> store.heartbeat(task, leaseDuration));
                Thread.ofVirtual().name("heartbeat-" + workerId + "-" + task.taskKey()).start(heartbeat);
                nextHeartbeat = now + heartbeatNanos;
            }
            long wakeAt = Math.min(attemptDeadline, lastRenewal + giveUpNanos);
            wakeAt = Math.min(wakeAt, heartbeat == null ? nextHeartbeat : now + pollNanos);
            long wait = Math.max(0, wakeAt - now);
            try {
                JsonNode output = work.get(wait, TimeUnit.NANOSECONDS);
                recordSuccess(task, output, taskLog);
                return;
            } catch (TimeoutException e) {
                // Loop: check the heartbeat, the deadlines and start the next heartbeat when due.
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (cause instanceof OutOfMemoryError fatal) {
                    // The JVM may be unusable: hand the task back if possible, then let the error propagate.
                    releaseQuietly(task, "out of memory");
                    throw fatal;
                }
                // Includes StackOverflowError and other errors raised by handler code: a failed attempt.
                recordFailure(task, FailureKind.HANDLER_ERROR, AttemptFailures.describe(cause));
                return;
            } catch (InterruptedException e) {
                // Shutdown gave up waiting for this task.
                stopHandler(task, handlerThread);
                Thread.interrupted();
                log.warn("Releasing task {} ({}) on shutdown{}", task.id(), task.taskKey(),
                        abandoning.getAsBoolean() ? "" : " (interrupted)");
                releaseQuietly(task, "shutdown");
                return;
            }
        }
    }

    /**
     * Keeps the caller (and so the worker's concurrency slot) until the handler thread has really exited. A
     * handler that ignores interrupts therefore cannot pile up threads beyond {@code concurrency}; it is logged
     * loudly instead. Its outcome was already recorded, so the task may run again elsewhere meanwhile; any
     * side effects it still has are duplicated (at-least-once), but its database writes are fenced.
     */
    private void awaitHandlerExit(ClaimedTask task, Thread handlerThread) {
        try {
            if (handlerThread.join(HANDLER_STOP_WAIT)) {
                return;
            }
            long since = System.nanoTime();
            log.error("Handler of task {} ({}, attempt {}) ignores interrupts; its slot stays taken until it returns",
                    task.id(), task.taskKey(), task.attempt());
            handlerThread.join();
            log.warn("Handler of task {} ({}, attempt {}) finally returned after {} ms; slot freed", task.id(),
                    task.taskKey(), task.attempt(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since));
        } catch (InterruptedException e) {
            // Shutdown: stop waiting for it.
            Thread.currentThread().interrupt();
        }
    }

    private void recordSuccess(ClaimedTask task, JsonNode output, TaskLogger taskLog) {
        String outputJson;
        try {
            outputJson = output == null || output.isNull() || output.isMissingNode()
                    ? null : mapper.writeValueAsString(output);
        } catch (JsonProcessingException e) {
            recordFailure(task, FailureKind.HANDLER_ERROR, AttemptFailures.describe(e));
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

    private void recordFailure(ClaimedTask task, FailureKind kind, String error) {
        // Clear a pending interrupt so the database writes below are not aborted.
        Thread.interrupted();
        try {
            Outcome outcome = store.fail(task, kind, error);
            switch (outcome.result()) {
                case RETRY_SCHEDULED -> log.info("Task {} ({}) attempt {}/{} failed ({}): {}; retry in {} ms",
                        task.id(), task.taskKey(), outcome.attempt(), outcome.maxAttempts(), kind, error,
                        outcome.delayMillis());
                case DEAD -> log.warn("Task {} ({}) attempt {}/{} failed ({}): {}; moved to the dead-letter queue",
                        task.id(), task.taskKey(), outcome.attempt(), outcome.maxAttempts(), kind, error);
                case LEASE_LOST -> lostLease(task, "failure");
            }
        } catch (RuntimeException e) {
            log.error("Could not record failure of task {} ({})", task.id(), task.taskKey(), e);
            releaseQuietly(task, "failure could not be recorded");
        }
    }

    /** Interrupts the handler and waits briefly for it; a handler that ignores interrupts is left behind. */
    private void stopHandler(ClaimedTask task, Thread handlerThread) {
        handlerThread.interrupt();
        try {
            handlerThread.join(HANDLER_STOP_WAIT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Fenced release that never throws; logs when the task stays RUNNING until its lease expires. */
    private void releaseQuietly(ClaimedTask task, String reason) {
        Thread.interrupted();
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

    /**
     * Task log writes are best effort and fenced: a failing write is dropped with a warning and never fails the
     * task; a write rejected because the lease is gone is dropped silently (debug log).
     */
    private TaskLogger fencedLogger(ClaimedTask task) {
        return (level, message) -> {
            try {
                if (!store.log(task, level, message)) {
                    log.debug("Rejected log line of task {} ({}, attempt {}): lease no longer held", task.id(),
                            task.taskKey(), task.attempt());
                }
            } catch (RuntimeException e) {
                log.warn("Dropped task log line of task {} ({}): {}", task.id(), task.taskKey(), e.getMessage());
            }
        };
    }

    private void lostLease(ClaimedTask task, String outcome) {
        if (cancelled(task)) {
            log.info("Task {} ({}, attempt {}) was cancelled; discarding {} result", task.id(), task.taskKey(),
                    task.attempt(), outcome);
            return;
        }
        log.warn("Lease lost for task {} ({}, attempt {}); discarding {} result", task.id(), task.taskKey(),
                task.attempt(), outcome);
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

    private JsonNode parse(String json) throws JsonProcessingException {
        return json == null ? mapper.nullNode() : mapper.readTree(json);
    }

    private JsonNode parseParams(String json) throws JsonProcessingException {
        return json == null ? mapper.createObjectNode() : mapper.readTree(json);
    }
}
