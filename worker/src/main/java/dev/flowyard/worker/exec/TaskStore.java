package dev.flowyard.worker.exec;

import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.AttemptFailures.FailedAttempt;
import dev.flowyard.common.execution.AttemptFailures.Outcome;
import dev.flowyard.common.execution.ExecutionSql;
import dev.flowyard.common.execution.FailureKind;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Database side of task execution: claim, heartbeat, fenced completion and task logs. Every write after the claim
 * is fenced with {@code id AND lease_token} (and {@code state = 'RUNNING'} for state changes); a {@code false}
 * result means the lease was lost and nothing was written.
 */
public class TaskStore {

    private static final int WRITE_ATTEMPTS = 3;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AttemptFailures failures;

    public TaskStore(JdbcClient jdbc, TransactionTemplate tx, AttemptFailures failures) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.failures = failures;
    }

    /** Store with an unseeded backoff jitter source. */
    public TaskStore(JdbcClient jdbc, TransactionTemplate tx) {
        this(jdbc, tx, new AttemptFailures(jdbc, new Random()));
    }

    /** Claims up to {@code limit} READY tasks for {@code workerId} with a lease of {@code lease}. */
    public List<ClaimedTask> claim(String workerId, int limit, Duration lease) {
        return jdbc.sql(ExecutionSql.CLAIM)
                .param("workerId", workerId)
                .param("leaseMillis", lease.toMillis())
                .param("limit", limit)
                .query(ClaimedTask.class)
                .list();
    }

    /** Extends the lease to {@code now() + lease}; {@code false} when the lease was lost. */
    public boolean heartbeat(ClaimedTask task, Duration lease) {
        return jdbc.sql(ExecutionSql.RENEW_LEASE)
                .param("id", task.id())
                .param("leaseToken", task.leaseToken())
                .param("leaseMillis", lease.toMillis())
                .update() == 1;
    }

    /**
     * Stores the output, promotes children whose parents have all succeeded and finishes the run when every task
     * succeeded, all in one transaction under the run lock.
     */
    public boolean succeed(ClaimedTask task, String outputJson) {
        return withRetry(() -> Boolean.TRUE.equals(tx.execute(status -> {
            jdbc.sql(ExecutionSql.LOCK_RUN).param("runId", task.runId()).query().listOfRows();
            int updated = jdbc.sql(ExecutionSql.COMPLETE_SUCCEEDED)
                    .param("id", task.id())
                    .param("leaseToken", task.leaseToken())
                    .param("output", outputJson)
                    .update();
            if (updated == 0) {
                status.setRollbackOnly();
                return false;
            }
            jdbc.sql(ExecutionSql.PROMOTE_CHILDREN)
                    .param("runId", task.runId())
                    .param("taskKey", task.taskKey())
                    .update();
            jdbc.sql(ExecutionSql.FINISH_RUN_IF_SUCCEEDED).param("runId", task.runId()).update();
            return true;
        })));
    }

    /**
     * Records a failed attempt with the shared retry policy ({@link AttemptFailures}): a retry after backoff, or
     * DEAD plus dead letter when no attempts are left. {@link AttemptFailures.Result#LEASE_LOST} means nothing was
     * written.
     */
    public Outcome fail(ClaimedTask task, FailureKind kind, String error) {
        return withRetry(() -> tx.execute(status -> failures.record(
                new FailedAttempt(task.runId(), task.id(), task.leaseToken()), kind, error, false)));
    }

    /**
     * Hands the task back as READY without spending an attempt (shutdown, a database outage while recording the
     * outcome, a claim that came back too late to run).
     */
    public boolean release(ClaimedTask task) {
        return withRetry(() -> jdbc.sql(ExecutionSql.RELEASE)
                .param("id", task.id())
                .param("leaseToken", task.leaseToken())
                .update() == 1);
    }

    /**
     * Hands the task back after its outcome could not be recorded because the database failed: the attempt is
     * taken back, {@code release_count} goes up and the task waits {@code delay} before it can run again.
     */
    public boolean releaseUnrecorded(ClaimedTask task, Duration delay) {
        return withRetry(() -> jdbc.sql(ExecutionSql.RELEASE_UNRECORDED)
                .param("id", task.id())
                .param("leaseToken", task.leaseToken())
                .param("delayMillis", delay.toMillis())
                .update() == 1);
    }

    /** Live leases held under {@code workerId}. */
    public long liveLeases(String workerId) {
        return jdbc.sql(ExecutionSql.LIVE_LEASES_OF_WORKER).param("workerId", workerId).query(Long.class).single();
    }

    /** Hands the task back as READY and keeps the attempt counted: it failed, but the failure could not be stored. */
    public boolean releaseCounted(ClaimedTask task) {
        return withRetry(() -> jdbc.sql(ExecutionSql.RELEASE_COUNTED)
                .param("id", task.id())
                .param("leaseToken", task.leaseToken())
                .update() == 1);
    }

    /**
     * Hands back every task leased to {@code workerId} that is not in {@code held}: claims that committed although
     * their reply never reached the worker. Returns the number of tasks handed back.
     */
    public int releaseUnknownClaims(String workerId, Collection<UUID> held) {
        String array = held.stream().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
        return jdbc.sql(ExecutionSql.RELEASE_UNKNOWN_CLAIMS)
                .param("workerId", workerId)
                .param("held", array)
                .update();
    }

    /**
     * Appends a line to the task log of the given attempt. Fenced by lease token and attempt; returns
     * {@code false} when the line was rejected because the lease is gone.
     */
    public boolean log(ClaimedTask task, String level, String message) {
        return withRetry(() -> jdbc.sql(ExecutionSql.INSERT_LOG)
                .param("taskId", task.id())
                .param("leaseToken", task.leaseToken())
                .param("attempt", task.attempt())
                .param("level", level)
                .param("message", AttemptFailures.storable(message))
                .update() == 1);
    }

    /** Whether the task was cancelled (its run was cancelled while the task was claimed or running). */
    public boolean isCancelled(ClaimedTask task) {
        return jdbc.sql("SELECT state = 'CANCELLED' FROM task_instance WHERE id = :id")
                .param("id", task.id())
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    /**
     * Retries transient failures (deadlock, serialization, connection loss). Safe because writes are fenced: a
     * retry after an unseen commit finds the lease gone and reports that nothing was written.
     */
    private static boolean withRetry(BooleanSupplier write) {
        return withRetry((Supplier<Boolean>) write::getAsBoolean);
    }

    private static <T> T withRetry(Supplier<T> write) {
        for (int attempt = 1; ; attempt++) {
            try {
                return write.get();
            } catch (TransientDataAccessException e) {
                if (attempt >= WRITE_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }
}
