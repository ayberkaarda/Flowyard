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
            String state, String params, OffsetDateTime createdAt, OffsetDateTime finishedAt, String tenant,
            int priority) {
    }

    public record RunSummaryRow(UUID id, String workflowName, int workflowVersion, String state,
            OffsetDateTime createdAt, OffsetDateTime finishedAt, String taskCounts, String tenant, int priority) {
    }

    /**
     * {@code fanOutKey} and {@code fanOutIndex} are set on fan-out children (ADR 0006); {@code fanOutExpanded} on a
     * source whose fan-outs were materialised.
     */
    public record TaskRow(UUID id, String taskKey, String handler, String state, int attempt, int maxAttempts,
            OffsetDateTime availableAt, OffsetDateTime leaseUntil, String workerId, String idempotencyKey,
            boolean hasOutput, String error, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            OffsetDateTime startedAt, OffsetDateTime finishedAt, String fanOutKey, Integer fanOutIndex,
            boolean fanOutExpanded, UUID copiedFromTaskId, UUID copiedFromRunId) {
    }

    /** The re-run origin of a run (ADR 0009). */
    public record RerunRow(UUID sourceRunId, String fromTaskKey, UUID fromTaskId, int copied, int rerun, int run,
            int dropped, OffsetDateTime createdAt) {
    }

    /** A re-run of a run, for its {@code reruns} list. */
    public record RerunRef(UUID runId, String fromTaskKey, String state, OffsetDateTime createdAt) {
    }

    /** The stored fan-outs ({@code fan_out}, a FanOutSpec array) of one source row. */
    public record FanOutRow(String taskKey, String fanOut) {
    }

    public record EdgeRow(String parentKey, String childKey) {
    }

    /** The trigger that started a run (ADR 0008), read through the unique {@code run_id} of its firing. */
    public record RunTriggerRow(UUID id, String name, String kind, long firingId, String source,
            OffsetDateTime scheduledFor) {
    }

    /**
     * A task row to insert. {@code fanOutJson}: the fan-outs a source materialises when it succeeds;
     * {@code fanInJson}: the fan-outs a join collects (ADR 0006). Both null for other tasks.
     */
    public record NewTask(String key, String handler, String state, int maxAttempts, String idempotencyKey,
            String inputJson, int backoffMillis, int maxBackoffMillis, int timeoutMillis, String fanOutJson,
            String fanInJson) {
    }

    private final JdbcClient jdbc;
    private final JdbcTemplate batch;

    public RunRepository(JdbcClient jdbc, JdbcTemplate batch) {
        this.jdbc = jdbc;
        this.batch = batch;
    }

    /** {@code tenant} and {@code priority}: the resolved scheduling keys of the run (ADR 0010). */
    public void insertRun(UUID id, UUID workflowDefId, String state, String paramsJson, String tenant, int priority) {
        jdbc.sql("INSERT INTO run (id, workflow_def_id, state, params, tenant, priority) "
                        + "VALUES (:id, :defId, :state, CAST(:params AS jsonb), :tenant, :priority)")
                .param("id", id)
                .param("defId", workflowDefId)
                .param("state", state)
                .param("params", paramsJson)
                .param("tenant", tenant)
                .param("priority", priority)
                .update();
    }

    /**
     * {@code traceParent}: W3C trace context the workers continue (null when the request is not traced);
     * {@code tenant} and {@code priority}: the run's, copied onto every task row (ADR 0010).
     */
    public void insertTasks(UUID runId, List<NewTask> tasks, String traceParent, String tenant, int priority) {
        batch.batchUpdate("""
                        INSERT INTO task_instance
                            (run_id, task_key, handler, state, attempt, max_attempts, available_at,
                             idempotency_key, input, backoff_base_ms, backoff_cap_ms, timeout_ms, trace_parent,
                             fan_out, fan_in, tenant, priority)
                        VALUES (?, ?, ?, ?, 0, ?, now(), ?, CAST(? AS jsonb), ?, ?, ?, ?, CAST(? AS jsonb),
                                CAST(? AS jsonb), ?, ?)""",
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
                    ps.setString(12, task.fanOutJson());
                    ps.setString(13, task.fanInJson());
                    ps.setString(14, tenant);
                    ps.setShort(15, (short) priority);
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
                               r.created_at, r.finished_at, r.tenant, r.priority
                        FROM run r JOIN workflow_def d ON d.id = r.workflow_def_id
                        WHERE r.id = :id""")
                .param("id", id)
                .query(RunRow.class)
                .optional();
    }

    public Optional<RunTriggerRow> findTrigger(UUID runId) {
        return jdbc.sql("""
                        SELECT d.id, d.name, d.kind, f.id AS firing_id, f.source, f.scheduled_for
                        FROM trigger_firing f JOIN trigger_def d ON d.id = f.trigger_id WHERE f.run_id = :runId""")
                .param("runId", runId)
                .query(RunTriggerRow.class)
                .optional();
    }

    /** The tasks of a run without their input and output, which can be large (see GET /tasks/{id}). */
    public List<TaskRow> findTasks(UUID runId) {
        return jdbc.sql("""
                        SELECT id, task_key, handler, state, attempt, max_attempts, available_at, lease_until,
                               worker_id, idempotency_key, output IS NOT NULL AS has_output, error,
                               created_at, updated_at, started_at, finished_at, fan_out_key, fan_out_index,
                               fan_out_expanded_at IS NOT NULL AS fan_out_expanded, copied_from_task_id,
                               CASE WHEN copied_from_task_id IS NOT NULL THEN coalesce(
                                   (SELECT s.run_id FROM task_instance s WHERE s.id = t.copied_from_task_id),
                                   (SELECT x.source_run_id FROM run_rerun x WHERE x.run_id = t.run_id)) END
                                   AS copied_from_run_id
                        FROM task_instance t WHERE run_id = :runId""")
                .param("runId", runId)
                .query(TaskRow.class)
                .list();
    }

    public Optional<RerunRow> findRerun(UUID runId) {
        return jdbc.sql("""
                        SELECT source_run_id, from_task_key, from_task_id, copied_count AS copied, rerun_count AS rerun,
                               run_count AS run, dropped_count AS dropped, created_at
                        FROM run_rerun WHERE run_id = :runId""")
                .param("runId", runId)
                .query(RerunRow.class)
                .optional();
    }

    /** The newest {@code limit} re-runs of a run. */
    public List<RerunRef> findReruns(UUID sourceRunId, int limit) {
        return jdbc.sql("""
                        SELECT x.run_id, x.from_task_key, r.state, x.created_at
                        FROM run_rerun x JOIN run r ON r.id = x.run_id
                        WHERE x.source_run_id = :sourceRunId ORDER BY x.created_at DESC, x.run_id LIMIT :limit""")
                .param("sourceRunId", sourceRunId)
                .param("limit", limit)
                .query(RerunRef.class)
                .list();
    }

    /** Source rows of a run with their stored fan-outs. */
    public List<FanOutRow> findFanOuts(UUID runId) {
        return jdbc.sql("""
                        SELECT task_key, fan_out::text AS fan_out FROM task_instance
                        WHERE run_id = :runId AND fan_out IS NOT NULL""")
                .param("runId", runId)
                .query(FanOutRow.class)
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
        return listRuns(workflowName, null, limit, offset);
    }

    /** Most recent runs first, optionally for one workflow name and one trigger (runs it started). */
    public List<RunSummaryRow> listRuns(String workflowName, UUID triggerId, int limit, long offset) {
        return listRuns(workflowName, triggerId, null, limit, offset);
    }

    /**
     * Most recent runs first, optionally for one workflow name, one trigger (runs it started) and one source run (its
     * re-runs).
     */
    public List<RunSummaryRow> listRuns(String workflowName, UUID triggerId, UUID rerunOf, int limit, long offset) {
        return listRuns(workflowName, triggerId, rerunOf, null, limit, offset);
    }

    /** As above, optionally for one tenant (ADR 0010, served by {@code ix_run_tenant}). */
    public List<RunSummaryRow> listRuns(String workflowName, UUID triggerId, UUID rerunOf, String tenant, int limit,
            long offset) {
        return jdbc.sql("""
                        SELECT r.id, d.name AS workflow_name, d.version AS workflow_version, r.state,
                               r.created_at, r.finished_at,
                               (SELECT jsonb_object_agg(c.state, c.n)::text
                                FROM (SELECT state, count(*) AS n FROM task_instance
                                      WHERE run_id = r.id GROUP BY state) c) AS task_counts,
                               r.tenant, r.priority
                        FROM run r JOIN workflow_def d ON d.id = r.workflow_def_id
                        WHERE (CAST(:name AS text) IS NULL OR d.name = :name)
                          AND (CAST(:tenant AS text) IS NULL OR r.tenant = :tenant)
                          AND (CAST(:trigger AS uuid) IS NULL OR r.id IN (
                               SELECT f.run_id FROM trigger_firing f WHERE f.trigger_id = :trigger
                                                                         AND f.run_id IS NOT NULL))
                          AND (CAST(:rerunOf AS uuid) IS NULL OR r.id IN (
                               SELECT x.run_id FROM run_rerun x WHERE x.source_run_id = :rerunOf))
                        ORDER BY r.created_at DESC, r.id
                        LIMIT :limit OFFSET :offset""")
                .param("name", workflowName)
                .param("tenant", tenant)
                .param("trigger", triggerId)
                .param("rerunOf", rerunOf)
                .param("limit", limit)
                .param("offset", offset)
                .query(RunSummaryRow.class)
                .list();
    }

    public long countRuns(String workflowName) {
        return countRuns(workflowName, null);
    }

    public long countRuns(String workflowName, UUID triggerId) {
        return countRuns(workflowName, triggerId, null);
    }

    public long countRuns(String workflowName, UUID triggerId, UUID rerunOf) {
        return countRuns(workflowName, triggerId, rerunOf, null);
    }

    public long countRuns(String workflowName, UUID triggerId, UUID rerunOf, String tenant) {
        return jdbc.sql("""
                        SELECT count(*) FROM run r JOIN workflow_def d ON d.id = r.workflow_def_id
                        WHERE (CAST(:name AS text) IS NULL OR d.name = :name)
                          AND (CAST(:tenant AS text) IS NULL OR r.tenant = :tenant)
                          AND (CAST(:trigger AS uuid) IS NULL OR r.id IN (
                               SELECT f.run_id FROM trigger_firing f WHERE f.trigger_id = :trigger
                                                                         AND f.run_id IS NOT NULL))
                          AND (CAST(:rerunOf AS uuid) IS NULL OR r.id IN (
                               SELECT x.run_id FROM run_rerun x WHERE x.source_run_id = :rerunOf))""")
                .param("name", workflowName)
                .param("trigger", triggerId)
                .param("rerunOf", rerunOf)
                .param("tenant", tenant)
                .query(Long.class)
                .single();
    }
}
