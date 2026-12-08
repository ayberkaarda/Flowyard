package dev.flowyard.worker.exec;

import dev.flowyard.common.execution.ExecutionSql;
import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Database side of task execution: claim, fenced completion and task logs. Every state change after the claim is
 * fenced with {@code id AND lease_token AND state = 'RUNNING'}; a {@code false} result means the lease was lost
 * and nothing was written.
 */
public class TaskStore {

    static final int MAX_ERROR_CHARS = 4000;
    private static final int WRITE_ATTEMPTS = 3;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    public TaskStore(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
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

    /**
     * Stores the output, promotes children whose parents have all succeeded and finishes the run when every task
     * succeeded, all in one transaction.
     */
    public boolean succeed(ClaimedTask task, String outputJson) {
        return inRunTransaction(task, () -> {
            int updated = jdbc.sql(ExecutionSql.COMPLETE_SUCCEEDED)
                    .param("id", task.id())
                    .param("leaseToken", task.leaseToken())
                    .param("output", outputJson)
                    .update();
            if (updated == 0) {
                return false;
            }
            jdbc.sql(ExecutionSql.PROMOTE_CHILDREN)
                    .param("runId", task.runId())
                    .param("taskKey", task.taskKey())
                    .update();
            jdbc.sql(ExecutionSql.FINISH_RUN_IF_SUCCEEDED).param("runId", task.runId()).update();
            return true;
        });
    }

    /**
     * Marks the task DEAD, every transitive descendant that has not started UPSTREAM_FAILED and the run FAILED,
     * in one transaction.
     */
    public boolean markDead(ClaimedTask task, String error) {
        return inRunTransaction(task, () -> {
            int updated = jdbc.sql(ExecutionSql.COMPLETE_DEAD)
                    .param("id", task.id())
                    .param("leaseToken", task.leaseToken())
                    .param("error", truncate(error))
                    .update();
            if (updated == 0) {
                return false;
            }
            jdbc.sql(ExecutionSql.MARK_DESCENDANTS_UPSTREAM_FAILED)
                    .param("runId", task.runId())
                    .param("taskKey", task.taskKey())
                    .update();
            jdbc.sql(ExecutionSql.FAIL_RUN).param("runId", task.runId()).update();
            return true;
        });
    }

    /** Hands the task back as READY (used when shutdown abandons it). */
    public boolean release(ClaimedTask task) {
        return withRetry(() -> jdbc.sql(ExecutionSql.RELEASE)
                .param("id", task.id())
                .param("leaseToken", task.leaseToken())
                .update() == 1);
    }

    /** Appends a line to the task log of the given attempt. */
    public void log(ClaimedTask task, String level, String message) {
        withRetry(() -> jdbc.sql(ExecutionSql.INSERT_LOG)
                .param("taskId", task.id())
                .param("attempt", task.attempt())
                .param("level", level)
                .param("message", truncate(message))
                .update() == 1);
    }

    /** Runs the work under the run lock so completions of one run are serialized. */
    private boolean inRunTransaction(ClaimedTask task, BooleanSupplier work) {
        return withRetry(() -> Boolean.TRUE.equals(tx.execute(status -> {
            jdbc.sql(ExecutionSql.LOCK_RUN).param("runId", task.runId()).query().listOfRows();
            boolean applied = work.getAsBoolean();
            if (!applied) {
                status.setRollbackOnly();
            }
            return applied;
        })));
    }

    /**
     * Retries transient failures (deadlock, serialization, connection loss). Safe because writes are fenced: a
     * retry after an unseen commit finds the lease gone and reports {@code false}.
     */
    private static boolean withRetry(BooleanSupplier write) {
        for (int attempt = 1; ; attempt++) {
            try {
                return write.getAsBoolean();
            } catch (TransientDataAccessException e) {
                if (attempt >= WRITE_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    static String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= MAX_ERROR_CHARS ? text : text.substring(0, MAX_ERROR_CHARS);
    }
}
