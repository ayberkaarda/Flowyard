package dev.flowyard.api.run;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Access to {@code run}, {@code task_instance} and {@code task_edge}. Single statements go through
 * {@link JdbcClient}; the per-task inserts use JDBC batching.
 */
@Repository
public class RunRepository {

    public record RunRow(UUID id, UUID workflowDefId, String workflowName, int workflowVersion, String definition,
            String state, String params, OffsetDateTime createdAt, OffsetDateTime finishedAt) {
    }

    public record RunSummaryRow(UUID id, String workflowName, int workflowVersion, String state,
            OffsetDateTime createdAt, OffsetDateTime finishedAt, String taskCounts) {
    }

    public record TaskRow(UUID id, String taskKey, String handler, String state, int attempt, int maxAttempts,
            OffsetDateTime availableAt, OffsetDateTime leaseUntil, String workerId, String idempotencyKey,
            boolean hasOutput, String error, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            OffsetDateTime startedAt, OffsetDateTime finishedAt) {
    }

    public record EdgeRow(String parentKey, String childKey) {
    }

    /** A task row to insert. */
    public record NewTask(String key, String handler, String state, int maxAttempts, String idempotencyKey,
            String inputJson, int backoffMillis, int maxBackoffMillis, int timeoutMillis) {
    }

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;

    public RunRepository(JdbcClient jdbc, JdbcTemplate batch) {
        this.jdbc = jdbc;
        this.batch = batch;
    }

    public void insertRun(UUID id, UUID workflowDefId, String state, String paramsJson) {
        jdbc.sql("INSERT INTO run (id, workflow_def_id, state, params) "
                        + "VALUES (:id, :defId, :state, CAST(:params AS jsonb))")
                .param("id", id)
                .param("defId", workflowDefId)
                .param("state", state)
                .param("params", paramsJson)
                .update();
    }

    /** {@code traceParent}: W3C trace context the workers continue (null when the request is not traced). */
    public void insertTasks(UUID runId, List<NewTask> tasks, String traceParent) {
        batch.batchUpdate("""
                        INSERT INTO task_instance
                            (run_id, task_key, handler, state, attempt, max_attempts, available_at,
                             idempotency_key, input, backoff_base_ms, backoff_cap_ms, timeout_ms, trace_parent)
                        VALUES (?, ?, ?, ?, 0, ?, now(), ?, CAST(? AS jsonb), ?, ?, ?, ?)""",
                tasks, 500, (ps, task) -> {
                    ps.setObject(1, runId);
                    ps.setString(2, task.key());
                    ps.setString(3, task.handler());
                    ps.setString(4, task.state());
                    ps.setInt(5, task.maxAttempts());
                    ps.setString(6, task.idempotencyKey());
                    ps.setString(7, task.inputJson());
                    ps.setInt(8, task.backoffMillis());
                    ps.setInt(9, task.maxBackoffMillis());
                    ps.setInt(10, task.timeoutMillis());
                    ps.setString(11, traceParent);
                });
    }

    /** Must run after {@link #insertTasks}: edges reference task_instance (run_id, task_key). */
    public void insertEdges(UUID runId, List<EdgeRow> edges) {
        batch.batchUpdate("INSERT INTO task_edge (run_id, parent_key, child_key) VALUES (?, ?, ?)",
                edges, 500, (ps, edge) -> {
                    ps.setObject(1, runId);
                    ps.setString(2, edge.parentKey());
                    ps.setString(3, edge.childKey());
                });
    }

    public Optional<RunRow> findRun(UUID id) {
        return jdbc.sql("""
                        SELECT r.id, r.workflow_def_id, d.name AS workflow_name, d.version AS workflow_version,
                               d.definition::text AS definition, r.state, r.params::text AS params,
                               r.created_at, r.finished_at
                        FROM run r JOIN workflow_def d ON d.id = r.workflow_def_id
                        WHERE r.id = :id""")
                .param("id", id)
                .query(RunRow.class)
                .optional();
    }

    /** The tasks of a run without their input and output, which can be large (see GET /tasks/{id}). */
    public List<TaskRow> findTasks(UUID runId) {
        return jdbc.sql("""
                        SELECT id, task_key, handler, state, attempt, max_attempts, available_at, lease_until,
                               worker_id, idempotency_key, output IS NOT NULL AS has_output, error,
                               created_at, updated_at, started_at, finished_at
                        FROM task_instance WHERE run_id = :runId""")
                .param("runId", runId)
                .query(TaskRow.class)
                .list();
    }

    public List<EdgeRow> findEdges(UUID runId) {
        return jdbc.sql("SELECT parent_key, child_key FROM task_edge WHERE run_id = :runId")
                .param("runId", runId)
                .query(EdgeRow.class)
                .list();
    }

    /** Most recent runs first, optionally for one workflow name. */
    public List<RunSummaryRow> listRuns(String workflowName, int limit, long offset) {
        return jdbc.sql("""
                        SELECT r.id, d.name AS workflow_name, d.version AS workflow_version, r.state,
                               r.created_at, r.finished_at,
                               (SELECT jsonb_object_agg(c.state, c.n)::text
                                FROM (SELECT state, count(*) AS n FROM task_instance
                                      WHERE run_id = r.id GROUP BY state) c) AS task_counts
                        FROM run r JOIN workflow_def d ON d.id = r.workflow_def_id
                        WHERE CAST(:name AS text) IS NULL OR d.name = :name
                        ORDER BY r.created_at DESC, r.id
                        LIMIT :limit OFFSET :offset""")
                .param("name", workflowName)
                .param("limit", limit)
                .param("offset", offset)
                .query(RunSummaryRow.class)
                .list();
    }

    public long countRuns(String workflowName) {
        return jdbc.sql("""
                        SELECT count(*) FROM run r JOIN workflow_def d ON d.id = r.workflow_def_id
                        WHERE CAST(:name AS text) IS NULL OR d.name = :name""")
                .param("name", workflowName)
                .query(Long.class)
                .single();
    }
}
