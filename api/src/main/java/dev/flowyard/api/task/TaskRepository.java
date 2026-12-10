package dev.flowyard.api.task;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Read side of single tasks and their log lines. */
@Repository
public class TaskRepository {

    public record TaskDetailRow(UUID id, UUID runId, String taskKey, String handler, String state, int attempt,
            int maxAttempts, OffsetDateTime availableAt, OffsetDateTime leaseUntil, String workerId,
            String idempotencyKey, String input, String output, String error, OffsetDateTime createdAt,
            OffsetDateTime updatedAt, OffsetDateTime startedAt, OffsetDateTime finishedAt, String fanOutKey,
            Integer fanOutIndex, UUID copiedFromTaskId, UUID copiedFromRunId) {
    }

    /**
     * Log lines of one attempt number, summarised. {@code workerId} comes from the line the worker writes when the
     * attempt starts; {@code outcomeLine} is the last success or failure line of the attempt, if any.
     */
    public record AttemptRow(int attempt, OffsetDateTime firstTs, OffsetDateTime lastTs, int lines, String workerId,
            String outcomeLine) {
    }

    public record LogRow(long id, int attempt, OffsetDateTime ts, String level, String message) {
    }

    private final JdbcClient jdbc;

    public TaskRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<TaskDetailRow> find(UUID id) {
        return jdbc.sql("""
                        SELECT id, run_id, task_key, handler, state, attempt, max_attempts, available_at, lease_until,
                               worker_id, idempotency_key, input::text AS input, output::text AS output, error,
                               created_at, updated_at, started_at, finished_at, fan_out_key, fan_out_index,
                               copied_from_task_id,
                               CASE WHEN copied_from_task_id IS NOT NULL THEN coalesce(
                                   (SELECT s.run_id FROM task_instance s WHERE s.id = t.copied_from_task_id),
                                   (SELECT x.source_run_id FROM run_rerun x WHERE x.run_id = t.run_id)) END
                                   AS copied_from_run_id
                        FROM task_instance t WHERE id = :id""")
                .param("id", id)
                .query(TaskDetailRow.class)
                .optional();
    }

    public boolean exists(UUID id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM task_instance WHERE id = :id)")
                .param("id", id).query(Boolean.class).single();
    }

    /** One row per attempt number that wrote log lines (attempt 0, the requeue note, is left out). */
    public List<AttemptRow> attempts(UUID taskId) {
        return jdbc.sql("""
                        SELECT attempt, min(ts) AS first_ts, max(ts) AS last_ts, count(*) AS lines,
                               (array_agg(substring(message FROM '^attempt [0-9]+ started on worker (.+)$')
                                          ORDER BY id DESC)
                                    FILTER (WHERE message ~ '^attempt [0-9]+ started on worker '))[1] AS worker_id,
                               (array_agg(message ORDER BY id DESC)
                                    FILTER (WHERE message ~ '^attempt [0-9]+ (succeeded$|of [0-9]+ failed \\()'))[1]
                                   AS outcome_line
                        FROM task_log
                        WHERE task_instance_id = :taskId AND attempt > 0
                        GROUP BY attempt
                        ORDER BY attempt""")
                .param("taskId", taskId)
                .query(AttemptRow.class)
                .list();
    }

    /** Log lines after {@code afterId}, oldest first. */
    public List<LogRow> logs(UUID taskId, long afterId, int limit) {
        return jdbc.sql("""
                        SELECT id, attempt, ts, level, message FROM task_log
                        WHERE task_instance_id = :taskId AND id > :afterId
                        ORDER BY id
                        LIMIT :limit""")
                .param("taskId", taskId)
                .param("afterId", afterId)
                .param("limit", limit)
                .query(LogRow.class)
                .list();
    }
}
