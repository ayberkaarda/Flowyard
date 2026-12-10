package dev.flowyard.worker.exec;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.AttemptFailures.Outcome;
import dev.flowyard.common.execution.Backoff;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.common.execution.LogText;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.HandlerRegistry;
import dev.flowyard.worker.handler.TaskContext;
import dev.flowyard.worker.handler.TaskLogger;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;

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
 * <p>The first lease window is measured from the claim ({@code claimedAt}), not from the handler start: the lease the
 * claim wrote runs from then. The "attempt started" task log line is written asynchronously, so a slow database
 * cannot hold the handler back past its lease; later task log lines of the attempt wait for it, so the order of the
 * task log is kept.
 *
 * <p>Attempt accounting: handler errors, timeouts and outcomes the database rejects go through the shared retry policy
 * ({@link AttemptFailures}) and spend an attempt. A release that is not a failure (shutdown, the database unreachable
 * while recording the outcome, a claim that is already too old to run) takes the attempt back.
 *
 * <p>A handler that ignores interrupts keeps its virtual thread, and the worker slot, until it returns; it can no
 * longer change anything: its task log writes are fenced by lease token and attempt, and its result is never
 * recorded.
 */
public class TaskRunner {

    private static final Logger log = LoggerFactory.getLogger(TaskRunner.class);
    private static final Duration HANDLER_STOP_WAIT = Duration.ofSeconds(1);
    /**
     * How often a task may be handed back because its success could not be recorded (database failing) before the
     * attempt counts as failed. With the retry policy on top, a task runs at most
     * {@code (MAX_UNRECORDED_RELEASES + 1) * maxAttempts} times.
     */
    static final int MAX_UNRECORDED_RELEASES = 3;
    /** Upper bound of how often the supervisor checks an in-flight heartbeat. */
    private static final Duration MAX_HEARTBEAT_POLL = Duration.ofMillis(50);

    private final TaskStore store;
    private final HandlerRegistry handlers;
    private final ObjectMapper mapper;
    private final String workerId;
    private final Duration leaseDuration;
    private final Duration heartbeatInterval;
    private final WorkerTelemetry telemetry;

    public TaskRunner(TaskStore store, HandlerRegistry handlers, ObjectMapper mapper, String workerId,
            Duration leaseDuration, Duration heartbeatInterval) {
        this(store, handlers, mapper, workerId, leaseDuration, heartbeatInterval, WorkerTelemetry.noop());
    }

    public TaskRunner(TaskStore store, HandlerRegistry handlers, ObjectMapper mapper, String workerId,
            Duration leaseDuration, Duration heartbeatInterval, WorkerTelemetry telemetry) {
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
        this.telemetry = telemetry;
    }

    WorkerTelemetry telemetry() {
        return telemetry;
    }

    /** Runs a task claimed just now; see {@link #run(ClaimedTask, long, BooleanSupplier)}. */
    public void run(ClaimedTask task, BooleanSupplier abandoning) {
        run(task, System.nanoTime(), abandoning);
    }

    /**
     * Runs the task and records its outcome. {@code claimedAt} is the {@link System#nanoTime()} taken just before the
     * claim was sent: the lease the claim wrote can be no older. A task never stays RUNNING because of this worker
     * while it is alive: if the outcome cannot be recorded because the database is unreachable the lease is released
     * with a fenced update so the task becomes READY again and runs once more (at-least-once). Only when the release
     * fails too does the task stay RUNNING until the reaper finds its lease expired. An outcome the database rejects
     * (for example an output it cannot store) is a failed attempt under the retry policy, so it cannot loop.
     *
     * <p>An interrupt of the calling thread means shutdown gave up waiting ({@code abandoning} is then true): the
     * handler is interrupted and the task released without spending an attempt.
     */
    public void run(ClaimedTask task, long claimedAt, BooleanSupplier abandoning) {
        run(task, claimedAt, 0, abandoning);
    }

    /**
     * As {@link #run(ClaimedTask, long, BooleanSupplier)}; {@code claimNanos} is how long the claim statement took
     * (traced as the attempt's claim span, 0 when unknown). The attempt's span and duration end with its outcome.
     */
    public void run(ClaimedTask task, long claimedAt, long claimNanos, BooleanSupplier abandoning) {
        WorkerTelemetry.Attempt attempt = telemetry.start(task, claimedAt, claimNanos);
        String outcome = WorkerTelemetry.FAILED;
        try {
            outcome = execute(task, claimedAt, abandoning);
        } finally {
            attempt.end(outcome);
        }
    }

    /** Runs the attempt and returns its outcome ({@link WorkerTelemetry} outcome values). */
    private String execute(ClaimedTask task, long claimedAt, BooleanSupplier abandoning) {
        TaskLogger fenced = fencedLogger(task);
        String startLine = "attempt " + task.attempt() + " started on worker " + workerId;
        FutureTask<Void> startLogged = new FutureTask<>(() -> fenced.info(startLine), null);
        Thread.ofVirtual().name("task-log-" + workerId + "-" + task.taskKey()).start(startLogged);
        TaskLogger taskLog = (level, message) -> {
            awaitQuietly(startLogged);
            fenced.log(level, message);
        };
        Optional<Handler> handler = handlers.find(task.handler());
        if (handler.isEmpty()) {
            awaitQuietly(startLogged);
            return recordFailure(task, FailureKind.HANDLER_ERROR,
                    "no handler '" + task.handler() + "' is registered on worker " + workerId);
        }
        JsonNode fanIn = mapper.createObjectNode();
        if (task.fanIn() != null) {
            // A join: the outputs of its fan-outs' children (ADR 0006). Loaded before the handler starts.
            try {
                fanIn = store.loadFanIn(task);
            } catch (TransientDataAccessException | DataAccessResourceFailureException e) {
                awaitQuietly(startLogged);
                log.warn("Could not load the fan-in of task {} ({}): {}", task.id(), task.taskKey(),
                        LogText.clean(e.getMessage()));
                return releaseQuietly(task, "fan-in could not be loaded");
            } catch (RuntimeException e) {
                awaitQuietly(startLogged);
                return recordFailure(task, FailureKind.HANDLER_ERROR,
                        "fan-in could not be loaded: " + AttemptFailures.describe(e));
            }
        }
        TaskContext context;
        try {
            context = new TaskContext(task.id(), task.runId(), task.taskKey(), task.attempt(),
                    task.idempotencyKey(), parse(task.input()), parseParams(task.params()), fanIn, taskLog);
        } catch (JsonProcessingException e) {
            awaitQuietly(startLogged);
            return recordFailure(task, FailureKind.HANDLER_ERROR, AttemptFailures.describe(e));
        }
        if (System.nanoTime() - (claimedAt + giveUpNanos()) >= 0) {
            // The claim is already as old as the lease allows (a stalled thread, a slow claim reply): running the
            // handler now could overlap with another worker once the reaper hands the task on.
            log.warn("Task {} ({}) was claimed {} ms ago; handing it back instead of starting it", task.id(),
                    task.taskKey(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - claimedAt));
            return releaseQuietly(task, "claim too old to start");
        }
        Handler h = handler.get();
        FutureTask<JsonNode> work = new FutureTask<>(() -> h.handle(context));
        Thread handlerThread = Thread.ofVirtual().name("handler-" + workerId + "-" + task.taskKey()).start(work);
        String outcome = supervise(task, claimedAt, work, handlerThread, taskLog, startLogged, abandoning);
        if (!abandoning.getAsBoolean()) {
            awaitHandlerExit(task, handlerThread);
        }
        return outcome;
    }

    /** Give the lease up one heartbeat interval before it can expire. */
    private long giveUpNanos() {
        return leaseDuration.toNanos() - heartbeatInterval.toNanos();
    }

    /** Waits for the start line so the task log keeps its order; a dropped line or an interrupt does not matter. */
    private static void awaitQuietly(FutureTask<Void> write) {
        try {
            write.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            // The fenced logger never throws; nothing to do.
        }
    }

    private String supervise(ClaimedTask task, long claimedAt, FutureTask<JsonNode> work, Thread handlerThread,
            TaskLogger taskLog, FutureTask<Void> startLogged, BooleanSupplier abandoning) {
        // Every clock starts at the claim: the lease the claim wrote, and the attempt, are that old already.
        long start = claimedAt;
        long attemptDeadline = start + TimeUnit.MILLISECONDS.toNanos(task.timeoutMillis());
        long heartbeatNanos = heartbeatInterval.toNanos();
        // Give the lease up one heartbeat interval before it can expire, so the handler is stopped before the
        // reaper may hand the task to another worker.
        long giveUpNanos = giveUpNanos();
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
                        telemetry.heartbeat("lost");
                        stopHandler(task, handlerThread);
                        return lostLease(task, "running");
                    }
                    telemetry.heartbeat("ok");
                    // Measured from the start of the call: the lease runs at least that long.
                    lastRenewal = heartbeatStarted;
                } catch (ExecutionException failure) {
                    telemetry.heartbeat("error");
                    Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                    log.warn("Heartbeat of task {} ({}) failed: {}", task.id(), task.taskKey(),
                            LogText.clean(cause.getMessage()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                heartbeat = null;
            }
            if (now - attemptDeadline >= 0) {
                stopHandler(task, handlerThread);
                awaitQuietly(startLogged);
                return recordFailure(task, FailureKind.ATTEMPT_TIMEOUT,
                        "attempt timed out after " + task.timeoutMillis() + " ms");
            }
            if (now - (lastRenewal + giveUpNanos) >= 0) {
                // Time-based, whether or not a heartbeat call ever returns (a hung connection cannot stall this).
                log.warn("Task {} ({}): lease not renewed for {} ms; giving it up before it expires", task.id(),
                        task.taskKey(), TimeUnit.NANOSECONDS.toMillis(now - lastRenewal));
                stopHandler(task, handlerThread);
                return lostLease(task, "running");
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
                // Outcome lines follow the start line in the task log.
                awaitQuietly(startLogged);
                return recordSuccess(task, output, taskLog);
            } catch (TimeoutException e) {
                // Loop: check the heartbeat, the deadlines and start the next heartbeat when due.
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                awaitQuietly(startLogged);
                if (cause instanceof OutOfMemoryError fatal) {
                    // The JVM may be unusable: count the attempt if possible (a handler that always exhausts the
                    // heap must end in the dead-letter queue), then let the error propagate.
                    recordFailure(task, FailureKind.HANDLER_ERROR, AttemptFailures.describe(fatal));
                    throw fatal;
                }
                // Includes StackOverflowError and other errors raised by handler code: a failed attempt.
                return recordFailure(task, FailureKind.HANDLER_ERROR, AttemptFailures.describe(cause));
            } catch (InterruptedException e) {
                // Shutdown gave up waiting for this task.
                stopHandler(task, handlerThread);
                Thread.interrupted();
                log.warn("Releasing task {} ({}) on shutdown{}", task.id(), task.taskKey(),
                        abandoning.getAsBoolean() ? "" : " (interrupted)");
                return releaseQuietly(task, "shutdown");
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

    private String recordSuccess(ClaimedTask task, JsonNode output, TaskLogger taskLog) {
        String outputJson;
        try {
            outputJson = output == null || output.isNull() || output.isMissingNode()
                    ? null : mapper.writeValueAsString(output);
        } catch (JsonProcessingException e) {
            return recordFailure(task, FailureKind.HANDLER_ERROR, AttemptFailures.describe(e));
        }
        if (outputJson != null && containsNul(output)) {
            return recordFailure(task, FailureKind.HANDLER_ERROR, "output could not be stored: it contains a NUL "
                    + "character (U+0000), which the database cannot store; encode binary data (for example as "
                    + "base64)");
        }
        List<FanOutPlanner.Plan> plans;
        try {
            // A fan-out source: plan its children before any transaction; an invalid list fails the attempt.
            plans = store.plan(task, outputJson);
        } catch (FanOutPlanner.FanOutException e) {
            return recordFailure(task, FailureKind.HANDLER_ERROR, e.getMessage());
        } catch (RuntimeException e) {
            return recordFailure(task, FailureKind.HANDLER_ERROR,
                    "fan-out could not be planned: " + AttemptFailures.describe(e));
        }
        try {
            String json = outputJson;
            if (telemetry.db("complete", () -> telemetry.completion(() -> store.succeed(task, json, plans)))) {
                taskLog.info("attempt " + task.attempt() + " succeeded");
                return WorkerTelemetry.SUCCEEDED;
            }
            return lostLease(task, "success");
        } catch (TransientDataAccessException | DataAccessResourceFailureException e) {
            log.error("Could not record success of task {} ({})", task.id(), task.taskKey(), e);
            if (task.releases() >= MAX_UNRECORDED_RELEASES) {
                // Handed back often enough: a write that keeps failing must not re-run the task without bound.
                return recordFailure(task, FailureKind.HANDLER_ERROR, "outcome could not be recorded after "
                        + (task.releases() + 1) + " executions: " + AttemptFailures.describe(rootCause(e)));
            }
            // The database is failing, not the outcome at fault: hand the task back without spending an attempt,
            // after a growing delay.
            return releaseUnrecordedQuietly(task, unrecordedReleaseDelay(task.releases()));
        } catch (RuntimeException e) {
            // The database rejects this outcome; releasing would only run the task again and again with the same
            // result. It is a failed attempt under the retry policy.
            log.warn("Output of task {} ({}) was rejected by the database: {}", task.id(), task.taskKey(),
                    LogText.clean(AttemptFailures.describe(e)));
            return recordFailure(task, FailureKind.HANDLER_ERROR,
                    "output could not be stored: " + AttemptFailures.describe(rootCause(e)));
        }
    }

    private static Throwable rootCause(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause;
    }

    /** Whether any string or field name of the tree contains U+0000, which PostgreSQL cannot store in jsonb. */
    static boolean containsNul(JsonNode node) {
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

    private String recordFailure(ClaimedTask task, FailureKind kind, String error) {
        // Clear a pending interrupt so the database writes below are not aborted.
        Thread.interrupted();
        String text = LogText.clean(error);
        String failed = kind == FailureKind.ATTEMPT_TIMEOUT ? WorkerTelemetry.TIMEOUT : WorkerTelemetry.FAILED;
        try {
            Outcome outcome = telemetry.db("complete", () -> store.fail(task, kind, error));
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
            releaseQuietly(task, "failure could not be recorded", true);
            return failed;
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

    /** Delay before a task whose outcome could not be recorded may run again: 500 ms, 1 s, 2 s, ... up to 30 s. */
    static Duration unrecordedReleaseDelay(int releases) {
        return Duration.ofMillis(Backoff.ceilingMillis(releases + 1, 250, 30_000));
    }

    private String releaseUnrecordedQuietly(ClaimedTask task, Duration delay) {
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

    /** Fenced release that never throws and takes the attempt back; see {@link #releaseQuietly(ClaimedTask, String, boolean)}. */
    private String releaseQuietly(ClaimedTask task, String reason) {
        return releaseQuietly(task, reason, false);
    }

    /**
     * Fenced release that never throws; logs when the task stays RUNNING until its lease expires. With
     * {@code counted} the attempt keeps counting (it failed); otherwise it is taken back.
     */
    private String releaseQuietly(ClaimedTask task, String reason, boolean counted) {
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
                log.warn("Dropped task log line of task {} ({}): {}", task.id(), task.taskKey(),
                        LogText.clean(e.getMessage()));
            }
        };
    }

    /** Logs a lost lease and returns the outcome: {@code cancelled} when the run was cancelled, else {@code lost_lease}. */
    private String lostLease(ClaimedTask task, String outcome) {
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

    private JsonNode parse(String json) throws JsonProcessingException {
        return json == null ? mapper.nullNode() : mapper.readTree(json);
    }

    private JsonNode parseParams(String json) throws JsonProcessingException {
        return json == null ? mapper.createObjectNode() : mapper.readTree(json);
    }
}
