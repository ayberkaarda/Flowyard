package dev.flowyard.common.execution;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.random.RandomGenerator;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The retry policy, applied identically by workers (handler failures, attempt timeouts) and by the lease reaper
 * (expired leases). The single place that decides what a failed attempt means:
 *
 * <ul>
 *   <li>attempts left ({@code attempt < max_attempts}): the task goes back to {@code READY} with
 *       {@code available_at = now() + Backoff.fullJitterMillis(attempt, base, cap)}, its lease cleared and the
 *       error kept as the last error;</li>
 *   <li>last attempt: the task becomes {@code DEAD}, a {@code dead_letter} row records the reason and the last
 *       error, every not-started descendant becomes {@code UPSTREAM_FAILED} and the run {@code FAILED}.</li>
 * </ul>
 *
 * <p>No {@code FAILED_RETRYABLE} row state is written: the task moves from {@code RUNNING} to {@code READY} in one
 * statement, and the failure is visible in {@code error} and in the task log line written by this class.
 *
 * <p>{@link #record} must run inside a transaction. A retry locks only the task row and never touches the run
 * row. The last attempt changes several rows: it takes the run lock first, then the task and all of its transitive
 * descendants in ascending id in one statement, the order of every multi-row change of a run (ADR 0004).
 */
public final class AttemptFailures {

    /** Maximum stored length of an error message. */
    public static final int MAX_ERROR_CHARS = 4000;

    /** What happened to the failed attempt. */
    public enum Result {
        /** Another attempt was scheduled after a backoff delay. */
        RETRY_SCHEDULED,
        /** The attempts are exhausted: the task is DEAD and in the dead-letter queue. */
        DEAD,
        /** The caller no longer held the lease (or, for the reaper, the lease was renewed); nothing was written. */
        LEASE_LOST
    }

    /** Outcome of {@link #record}; {@code delayMillis} is the backoff of a scheduled retry, otherwise 0. */
    public record Outcome(Result result, int attempt, int maxAttempts, long delayMillis) {

        static final Outcome LOST = new Outcome(Result.LEASE_LOST, 0, 0, 0);
    }

    /** The failed attempt as known to the caller. */
    public record FailedAttempt(UUID runId, UUID taskId, UUID leaseToken) {
    }

    /**
     * Told about every retry the policy schedules (metrics). Called after the surrounding transaction commits, so a
     * rolled-back or retried transaction is not counted; called at once when there is no transaction.
     */
    @FunctionalInterface
    public interface Listener {

        Listener NONE = kind -> { };

        void retryScheduled(FailureKind kind);
    }

    private final JdbcClient jdbc;
    private final RandomGenerator random;
    private final Listener listener;

    /**
     * @param random source of the backoff jitter; accessed under its own monitor, so a plain {@link java.util.Random}
     *               may be shared
     */
    public AttemptFailures(JdbcClient jdbc, RandomGenerator random) {
        this(jdbc, random, Listener.NONE);
    }

    public AttemptFailures(JdbcClient jdbc, RandomGenerator random, Listener listener) {
        this.jdbc = jdbc;
        this.random = random;
        this.listener = listener;
    }

    /**
     * Records a failed attempt held with {@code attempt.leaseToken()}. With {@code onlyIfLeaseExpired} (the
     * reaper) nothing happens unless the lease is still expired under the lock, so a heartbeat that won the race
     * keeps its task.
     */
    public Outcome record(FailedAttempt attempt, FailureKind kind, String error, boolean onlyIfLeaseExpired) {
        // For one lease token the attempt number never changes, so an unlocked read picks the path.
        Optional<Map<String, Object>> peek = jdbc.sql(ExecutionSql.PEEK_FAILED_ATTEMPT)
                .param("id", attempt.taskId())
                .param("leaseToken", attempt.leaseToken())
                .query().listOfRows().stream().findFirst();
        if (peek.isEmpty()) {
            return Outcome.LOST;
        }
        int peekedAttempt = ((Number) peek.get().get("attempt")).intValue();
        int peekedMax = ((Number) peek.get().get("max_attempts")).intValue();
        String message = storable(error == null || error.isBlank() ? kind.name() : error);
        if (peekedAttempt < peekedMax) {
            return scheduleRetry(attempt, kind, message, onlyIfLeaseExpired);
        }
        return markDead(attempt, (String) peek.get().get("task_key"), kind, message, onlyIfLeaseExpired);
    }

    /** Attempts left: only the task row is locked, the run row is not touched. */
    private Outcome scheduleRetry(FailedAttempt attempt, FailureKind kind, String message,
            boolean onlyIfLeaseExpired) {
        Optional<Map<String, Object>> row = jdbc.sql(ExecutionSql.LOCK_FAILED_ATTEMPT)
                .param("id", attempt.taskId())
                .param("leaseToken", attempt.leaseToken())
                .param("onlyExpired", onlyIfLeaseExpired)
                .param("reason", kind.name())
                .query().listOfRows().stream().findFirst();
        if (row.isEmpty()) {
            return Outcome.LOST;
        }
        int number = ((Number) row.get().get("attempt")).intValue();
        int maxAttempts = ((Number) row.get().get("max_attempts")).intValue();
        long base = ((Number) row.get().get("backoff_base_ms")).longValue();
        long cap = ((Number) row.get().get("backoff_cap_ms")).longValue();
        long delay;
        synchronized (random) {
            delay = Backoff.fullJitterMillis(number, base, cap, random);
        }
        jdbc.sql(ExecutionSql.SCHEDULE_RETRY)
                .param("id", attempt.taskId())
                .param("leaseToken", attempt.leaseToken())
                .param("delayMillis", delay)
                .param("error", message)
                .update();
        log(attempt.taskId(), number, "WARN", "attempt " + number + " of " + maxAttempts + " failed ("
                + kind + "): " + message + "; retry in " + delay + " ms");
        afterCommit(() -> listener.retryScheduled(kind));
        return new Outcome(Result.RETRY_SCHEDULED, number, maxAttempts, delay);
    }

    /**
     * {@link #record} for many attempts that failed for the same reason, in three statements however many there are.
     * Only attempts whose task is still held with their token and has attempts left are recorded, as scheduled
     * retries; the others are left alone (a last attempt needs the run lock before any task row, so it goes through
     * {@link #record} in a transaction of its own). Must run inside a transaction, which may hold locks on these task
     * rows already if it took them in ascending id. Returns the tasks whose retry was scheduled.
     */
    public List<UUID> recordRetries(List<FailedAttempt> attempts, FailureKind kind, String error) {
        if (attempts.isEmpty()) {
            return List.of();
        }
        String message = storable(error == null || error.isBlank() ? kind.name() : error);
        List<Map<String, Object>> rows = jdbc.sql(ExecutionSql.LOCK_FAILED_ATTEMPTS)
                .param("ids", array(attempts, FailedAttempt::taskId))
                .param("leaseTokens", array(attempts, FailedAttempt::leaseToken))
                .param("reason", kind.name())
                .query().listOfRows();
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> delays = new ArrayList<>();
        synchronized (random) {
            for (Map<String, Object> row : rows) {
                delays.add(Backoff.fullJitterMillis(((Number) row.get("attempt")).intValue(),
                        ((Number) row.get("backoff_base_ms")).longValue(),
                        ((Number) row.get("backoff_cap_ms")).longValue(), random));
            }
        }
        jdbc.sql(ExecutionSql.SCHEDULE_RETRIES)
                .param("ids", array(rows, row -> row.get("id")))
                .param("leaseTokens", array(rows, row -> row.get("lease_token")))
                .param("delays", array(delays, delay -> delay))
                .param("error", message)
                .update();
        jdbc.sql(ExecutionSql.INSERT_RETRY_LOGS)
                .param("ids", array(rows, row -> row.get("id")))
                .param("attempts", array(rows, row -> row.get("attempt")))
                .param("maxAttempts", array(rows, row -> row.get("max_attempts")))
                .param("delays", array(delays, delay -> delay))
                .param("reason", kind.name())
                .param("error", message)
                .update();
        afterCommit(() -> rows.forEach(row -> listener.retryScheduled(kind)));
        return rows.stream().map(row -> (UUID) row.get("id")).toList();
    }

    /** A PostgreSQL array literal of uuids or numbers, which need no quoting. */
    private static <T> String array(List<T> items, Function<T, Object> value) {
        return items.stream().map(item -> value.apply(item).toString()).collect(Collectors.joining(",", "{", "}"));
    }

    /**
     * Last attempt: run row first, then the task and all of its transitive descendants in ascending id, then the
     * fence is re-checked with a plain read before anything is written.
     */
    private Outcome markDead(FailedAttempt attempt, String taskKey, FailureKind kind, String message,
            boolean onlyIfLeaseExpired) {
        jdbc.sql(ExecutionSql.LOCK_RUN).param("runId", attempt.runId()).query().listOfRows();
        jdbc.sql(ExecutionSql.LOCK_TASK_AND_DESCENDANTS)
                .param("runId", attempt.runId())
                .param("id", attempt.taskId())
                .param("taskKey", taskKey)
                .query().listOfRows();
        Optional<Map<String, Object>> row = jdbc.sql(ExecutionSql.CHECK_FAILED_ATTEMPT)
                .param("id", attempt.taskId())
                .param("leaseToken", attempt.leaseToken())
                .param("onlyExpired", onlyIfLeaseExpired)
                .param("reason", kind.name())
                .query().listOfRows().stream().findFirst();
        if (row.isEmpty()) {
            return Outcome.LOST;
        }
        int number = ((Number) row.get().get("attempt")).intValue();
        int maxAttempts = ((Number) row.get().get("max_attempts")).intValue();

        jdbc.sql(ExecutionSql.MARK_DEAD)
                .param("id", attempt.taskId())
                .param("leaseToken", attempt.leaseToken())
                .param("error", message)
                .update();
        jdbc.sql(ExecutionSql.INSERT_DEAD_LETTER)
                .param("taskId", attempt.taskId())
                .param("reason", kind.name())
                .param("lastError", message)
                .param("attempts", number)
                .update();
        jdbc.sql(ExecutionSql.MARK_DESCENDANTS_UPSTREAM_FAILED)
                .param("runId", attempt.runId())
                .param("taskKey", taskKey)
                .update();
        jdbc.sql(ExecutionSql.FAIL_RUN).param("runId", attempt.runId()).update();
        log(attempt.taskId(), number, "ERROR", "attempt " + number + " of " + maxAttempts + " failed (" + kind
                + "): " + message + "; no attempts left, moved to the dead-letter queue");
        return new Outcome(Result.DEAD, number, maxAttempts, 0);
    }

    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    private void log(UUID taskId, int attempt, String level, String message) {
        jdbc.sql(ExecutionSql.INSERT_LOG_LOCKED)
                .param("taskId", taskId)
                .param("attempt", attempt)
                .param("level", level)
                .param("message", storable(message))
                .update();
    }

    /**
     * Text as it may be stored in {@code error}, {@code dead_letter.last_error} and {@code task_log}: control
     * characters escaped ({@link LogText#clean}), so it can neither forge log lines nor contain a NUL that the
     * database rejects, then cut to {@link #MAX_ERROR_CHARS}.
     */
    public static String storable(String text) {
        return truncate(LogText.clean(text));
    }

    public static String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= MAX_ERROR_CHARS ? text : text.substring(0, MAX_ERROR_CHARS);
    }

    /** {@code Type: message}, or just the type when there is no message. */
    public static String describe(Throwable error) {
        String message = error.getMessage();
        String type = error.getClass().getSimpleName();
        return message == null || message.isBlank() ? type : type + ": " + message;
    }
}
