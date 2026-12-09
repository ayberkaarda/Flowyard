package dev.flowyard.common.execution;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Cancels a run. In one transaction under the run lock (run row first, task rows second, the order every multi-row
 * change of a run uses): every unfinished task ({@code PENDING}, {@code READY}, {@code RUNNING}) becomes
 * {@code CANCELLED}, and the run becomes {@code CANCELLED} with its {@code finished_at}.
 *
 * <p>A running task also loses its lease token. The worker executing it is fenced out: its next heartbeat, log line
 * or completion updates no row, so it interrupts the handler and discards the result. A side effect the handler has
 * already started (an HTTP call in flight) may still complete; cancel stops the workflow, it does not undo work.
 *
 * <p>A claim racing with the cancel cannot slip through: the claim locks the task row and the cancel waits for it,
 * then re-reads the row (now {@code RUNNING}) and cancels it too. Tasks that already finished keep their state.
 *
 * <p>A run whose tasks have all succeeded but whose worker has not yet run the post-commit finish check (ADR 0004)
 * is finished as {@code SUCCEEDED} by the cancel itself, which then reports {@link Status#ALREADY_FINISHED}: a
 * cancelled run always has at least one task that did not succeed.
 *
 * <p>{@link #cancel} must run inside a transaction.
 */
public final class RunCancellation {

    /** Outcome of a cancel. */
    public enum Status {
        CANCELLED,
        /** No run with that id. */
        NOT_FOUND,
        /** The run had already finished (SUCCEEDED, FAILED or CANCELLED); nothing was changed. */
        ALREADY_FINISHED
    }

    /** Result of a cancel; {@code runState} is the state found under the lock (null when not found). */
    public record Result(Status status, String runState, int cancelledTasks) {
    }

    /** Locks the unfinished tasks of a run and returns the running ones' attempt and worker. */
    public static final String LOCK_UNFINISHED_TASKS = """
            SELECT id, state, attempt, worker_id FROM task_instance
            WHERE run_id = :runId AND state IN ('PENDING', 'READY', 'RUNNING', 'FAILED_RETRYABLE')
            ORDER BY id
            FOR UPDATE""";

    /** Cancels the unfinished tasks of a run and clears their lease, fencing out a worker still running one. */
    public static final String CANCEL_TASKS = """
            UPDATE task_instance
            SET state = 'CANCELLED', lease_token = NULL, lease_until = NULL, updated_at = now()
            WHERE run_id = :runId AND state IN ('PENDING', 'READY', 'RUNNING', 'FAILED_RETRYABLE')""";

    public static final String CANCEL_RUN = """
            UPDATE run SET state = 'CANCELLED', finished_at = now()
            WHERE id = :runId AND state IN ('PENDING', 'RUNNING')""";

    private final JdbcClient jdbc;

    public RunCancellation(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Result cancel(UUID runId) {
        jdbc.sql(ExecutionSql.SET_HISTORY_CAUSE).param("cause", "CANCEL").query().listOfRows();
        if (jdbc.sql(ExecutionSql.LOCK_RUN).param("runId", runId).query().listOfRows().isEmpty()) {
            return new Result(Status.NOT_FOUND, null, 0);
        }
        String state = jdbc.sql("SELECT state FROM run WHERE id = :runId").param("runId", runId)
                .query(String.class).single();
        if (!"PENDING".equals(state) && !"RUNNING".equals(state)) {
            return new Result(Status.ALREADY_FINISHED, state, 0);
        }
        List<Map<String, Object>> unfinished = jdbc.sql(LOCK_UNFINISHED_TASKS).param("runId", runId)
                .query().listOfRows();
        // Every unfinished task is locked now, so none can still succeed. A run whose last task committed its
        // success before the worker's post-commit finish check ran is finished here instead of cancelled.
        if (jdbc.sql(ExecutionSql.FINISH_RUN_IF_SUCCEEDED).param("runId", runId).update() > 0) {
            return new Result(Status.ALREADY_FINISHED, "SUCCEEDED", 0);
        }
        int cancelled = jdbc.sql(CANCEL_TASKS).param("runId", runId).update();
        for (Map<String, Object> task : unfinished) {
            if ("RUNNING".equals(task.get("state"))) {
                int attempt = ((Number) task.get("attempt")).intValue();
                jdbc.sql(ExecutionSql.INSERT_LOG_LOCKED)
                        .param("taskId", task.get("id"))
                        .param("attempt", attempt)
                        .param("level", "WARN")
                        .param("message", "attempt " + attempt + " cancelled while running on worker "
                                + task.get("worker_id") + "; the worker stops the handler at its next heartbeat and "
                                + "discards its result, but a side effect already under way may still complete")
                        .update();
            }
        }
        jdbc.sql(CANCEL_RUN).param("runId", runId).update();
        return new Result(Status.CANCELLED, state, cancelled);
    }
}
