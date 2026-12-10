package dev.flowyard.common.execution;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Manual requeue of a dead-lettered task. In one transaction under the run lock, then the locks of every task of
 * the run that has not succeeded (ascending id, {@link ExecutionSql#LOCK_OPEN_TASKS}): the task restarts with
 * {@code attempt = 0} as {@code READY} now, its dead-letter row is removed, its {@code UPSTREAM_FAILED}
 * descendants become {@code PENDING} again (unless another failed task still blocks them) and the run is
 * re-opened ({@code RUNNING}) when no other task of it is {@code DEAD}.
 *
 * <p>{@link #requeue} must run inside a transaction.
 */
public final class DeadLetters {

    /** Outcome of a requeue. */
    public enum Status {
        REQUEUED,
        /** No task with that id. */
        NOT_FOUND,
        /** The task exists but is not in the dead-letter queue (never failed, or already requeued). */
        NOT_DEAD_LETTERED,
        /** The task's run was cancelled; it cannot be re-opened. */
        RUN_CANCELLED
    }

    /**
     * Result of a requeue: the task's and the run's state as stored after it. {@code runId}, {@code runState} and
     * {@code taskState} are null when the task does not exist.
     */
    public record Requeue(Status status, UUID runId, String runState, String taskState, Integer attempt) {
    }

    private final JdbcClient jdbc;

    public DeadLetters(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Requeue requeue(UUID taskId) {
        List<Map<String, Object>> task = jdbc.sql(ExecutionSql.TASK_RUN).param("taskId", taskId).query().listOfRows();
        if (task.isEmpty()) {
            return new Requeue(Status.NOT_FOUND, null, null, null, null);
        }
        UUID runId = (UUID) task.getFirst().get("run_id");
        jdbc.sql(ExecutionSql.SET_HISTORY_CAUSE).param("cause", "REQUEUE").query().listOfRows();
        jdbc.sql(ExecutionSql.LOCK_RUN).param("runId", runId).query().listOfRows();
        // Task rows second, all open ones in ascending id: the requeue changes several of them.
        jdbc.sql(ExecutionSql.LOCK_OPEN_TASKS).param("runId", runId).query().listOfRows();
        String runState = runState(runId);
        if ("CANCELLED".equals(runState)) {
            return new Requeue(Status.RUN_CANCELLED, runId, runState, null, null);
        }
        List<Map<String, Object>> dead = jdbc.sql(ExecutionSql.LOCK_DEAD_LETTERED)
                .param("taskId", taskId).query().listOfRows();
        if (dead.isEmpty()) {
            return new Requeue(Status.NOT_DEAD_LETTERED, runId, runState, null, null);
        }
        String taskKey = (String) dead.getFirst().get("task_key");
        int previousAttempts = ((Number) dead.getFirst().get("attempt")).intValue();

        jdbc.sql(ExecutionSql.REQUEUE_TASK).param("taskId", taskId).update();
        jdbc.sql(ExecutionSql.DELETE_DEAD_LETTER).param("taskId", taskId).update();
        jdbc.sql(ExecutionSql.RESET_UPSTREAM_FAILED_DESCENDANTS)
                .param("runId", runId)
                .param("taskKey", taskKey)
                .update();
        // Descendants that also hang below another failed task stay blocked.
        int level;
        do {
            level = jdbc.sql(ExecutionSql.UPSTREAM_FAILED_RUN).param("runId", runId).update();
        } while (level > 0);
        jdbc.sql(ExecutionSql.REOPEN_RUN).param("runId", runId).update();
        jdbc.sql(ExecutionSql.INSERT_LOG_LOCKED)
                .param("taskId", taskId)
                .param("attempt", 0)
                .param("level", "INFO")
                .param("message", "requeued from the dead-letter queue after " + previousAttempts
                        + " attempts; attempt counter reset")
                .update();
        Map<String, Object> after = jdbc.sql("SELECT state, attempt FROM task_instance WHERE id = :taskId")
                .param("taskId", taskId).query().singleRow();
        return new Requeue(Status.REQUEUED, runId, runState(runId), (String) after.get("state"),
                ((Number) after.get("attempt")).intValue());
    }

    private String runState(UUID runId) {
        return jdbc.sql("SELECT state FROM run WHERE id = :runId").param("runId", runId).query(String.class).single();
    }
}
