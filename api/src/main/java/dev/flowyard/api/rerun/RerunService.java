package dev.flowyard.api.rerun;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.history.CreationHistory;
import dev.flowyard.api.history.HistoryMetrics;
import dev.flowyard.api.history.HistoryMetrics.RerunResult;
import dev.flowyard.api.run.RunCreator;
import dev.flowyard.api.run.RunRepository;
import dev.flowyard.api.run.RunRepository.NewTask;
import dev.flowyard.api.run.RunService;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.ConflictException;
import dev.flowyard.api.web.HttpProblemException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.web.NotFoundException;
import dev.flowyard.api.workflow.LimitsProperties;
import dev.flowyard.common.workflow.FanOut;
import dev.flowyard.common.workflow.IdempotencyKeys;
import dev.flowyard.common.workflow.TaskDefinition;
import dev.flowyard.common.workflow.WorkflowDefinition;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Re-run from a node (ADR 0009): the plan preview and the creation of a new run of the source run's exact workflow
 * version, reusing the outputs of the rows outside the selection that succeeded. The source must be at rest; while
 * the creating transaction holds the source run row {@code FOR SHARE} nothing can change it. Idempotent with an
 * {@code Idempotency-Key}: looked up before the lock, again under the lock before the rest check, and once more after
 * a unique conflict.
 */
public class RerunService {

    public static final String PARAMS_NOTE = "outputs of copied tasks were computed with the source run's params";
    public static final String NOT_AT_REST = "source run is not at rest";

    public record WorkflowView(UUID id, String name, int version, int latestVersion) {
    }

    public record FromTask(UUID taskId, String key, FanOutRef fanOut) {
    }

    public record FanOutRef(String key, int index) {
    }

    public record Size(long tasks, long edges, int maxRunTasks, int maxEdges) {
    }

    public record PlannedTask(String key, UUID sourceTaskId, String sourceState, String plan, String initialState) {
    }

    public record Preview(UUID sourceRunId, String sourceState, boolean allowed, String reason, FromTask fromTask,
            WorkflowView workflow, String paramsNote, Map<String, Long> counts, Size size, List<PlannedTask> tasks) {
    }

    /** Result of a POST: the new (or the earlier, duplicate) run. */
    public record Created(UUID runId, boolean duplicate) {
    }

    /** One snapshot of the source run. */
    record Source(UUID id, String state, UUID workflowDefId, String workflowName, int version, int latestVersion,
            WorkflowDefinition definition, List<RerunPlanner.SourceRow> rows, List<RerunPlanner.Edge> edges,
            boolean atRest) {
    }

    record Planned(Source source, RerunPlanner.Result result, List<RerunPlanner.SourceRow> ordered,
            RerunPlanner.SourceRow from, Size size, String limitError) {
    }

    /** Class of the per-(source run, Idempotency-Key) transaction lock: "FLYR" in ASCII. */
    static final int KEY_LOCK_CLASS = 1179408722;

    static final String SOURCE = """
            SELECT r.id, r.state, r.workflow_def_id, d.name AS workflow_name, d.version, d.definition::text AS definition,
                   (SELECT max(w.version) FROM workflow_def w WHERE w.name = d.name) AS latest_version,
                   (r.state IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
                    AND NOT EXISTS (SELECT 1 FROM task_instance t
                                    WHERE t.run_id = r.id AND t.state IN ('PENDING', 'READY', 'RUNNING'))) AS at_rest,
                   (SELECT coalesce(json_agg(json_build_object('id', t.id, 'key', t.task_key, 'state', t.state,
                                                               'fanOutKey', t.fan_out_key,
                                                               'fanOutIndex', t.fan_out_index)), '[]')::text
                    FROM task_instance t WHERE t.run_id = r.id) AS rows,
                   (SELECT coalesce(json_agg(json_build_object('parent', e.parent_key, 'child', e.child_key)),
                                    '[]')::text
                    FROM task_edge e WHERE e.run_id = r.id) AS edges
            FROM run r JOIN workflow_def d ON d.id = r.workflow_def_id WHERE r.id = :runId""";

    /**
     * The request hash. {@code tenant} and {@code priority} (ADR 0010) are part of the hashed object only when the
     * request sets them, so a key stored before they existed still matches a retry of the same body.
     */
    static final String HASH = """
            SELECT sha256(convert_to((jsonb_build_object('fromTask', CAST(:fromTask AS text),
                                                         'params', CAST(:params AS jsonb))
                                      || jsonb_strip_nulls(jsonb_build_object('tenant', CAST(:tenant AS text),
                                                                              'priority', CAST(:priority AS int)))
                                     )::text, 'UTF8'))""";

    static final String LOOKUP = """
            SELECT run_id, request_hash FROM run_rerun WHERE source_run_id = :sourceRunId AND request_key = :key""";

    static final String INSERT_RUN = """
            INSERT INTO run (id, workflow_def_id, state, params, tenant, priority)
            SELECT :runId, s.workflow_def_id, 'RUNNING',
                   CASE WHEN CAST(:override AS jsonb) IS NULL THEN s.params ELSE s.params || CAST(:override AS jsonb) END,
                   coalesce(CAST(:tenant AS text), s.tenant), coalesce(CAST(:priority AS smallint), s.priority)
            FROM run s WHERE s.id = :sourceRunId
            RETURNING tenant, priority""";

    /** Copied rows and recreated fan-out children, from their source rows. */
    static final String INSERT_FROM_SOURCE = """
            INSERT INTO task_instance
                (run_id, task_key, handler, state, attempt, max_attempts, available_at, idempotency_key, input, output,
                 backoff_base_ms, backoff_cap_ms, timeout_ms, trace_parent, fan_out, fan_out_expanded_at, fan_in,
                 fan_out_key, fan_out_index, copied_from_task_id, tenant, priority)
            SELECT :runId, s.task_key, s.handler, p.state, 0, s.max_attempts, now(), p.idem, s.input,
                   CASE WHEN p.copy THEN s.output END, s.backoff_base_ms, s.backoff_cap_ms, s.timeout_ms,
                   CAST(:traceParent AS text), s.fan_out, CASE WHEN p.copy THEN s.fan_out_expanded_at END, s.fan_in,
                   s.fan_out_key, s.fan_out_index, CASE WHEN p.copy THEN s.id END, :tenant, :priority
            FROM jsonb_to_recordset(CAST(:rows AS jsonb)) AS p(id uuid, state text, copy boolean, idem text)
            JOIN task_instance s ON s.id = p.id""";

    static final String INSERT_EDGES = """
            INSERT INTO task_edge (run_id, parent_key, child_key)
            SELECT :runId, e.parent_key, e.child_key FROM task_edge e
            WHERE e.run_id = :sourceRunId AND e.parent_key = ANY (CAST(:keys AS text[]))
              AND e.child_key = ANY (CAST(:keys AS text[]))""";

    static final String INSERT_RERUN = """
            INSERT INTO run_rerun (run_id, source_run_id, from_task_key, from_task_id, request_key, request_hash,
                                   params_override, copied_count, rerun_count, run_count, dropped_count)
            VALUES (:runId, :sourceRunId, :fromKey, :fromId, :key, (""" + HASH + """
            ), CAST(:params AS jsonb), :copied, :rerun, :run, :dropped)""";

    static final String INSERT_EVENT = """
            INSERT INTO event_outbox (payload)
            SELECT json_build_object('type', 'run.rerun_created', 'runId', x.run_id, 'sourceRunId', x.source_run_id,
                                     'fromTaskKey', x.from_task_key, 'copied', x.copied_count,
                                     'rerun', x.rerun_count, 'run', x.run_count, 'dropped', x.dropped_count,
                                     'ts', flowyard_iso(x.created_at))::text
            FROM run_rerun x WHERE x.run_id = :runId""";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final RunCreator creator;
    private final RunRepository runs;
    private final CreationHistory history;
    private final LimitsProperties limits;
    private final RerunProperties properties;
    private final HistoryMetrics metrics;
    private final JsonSupport json;
    private volatile Hooks hooks = Hooks.NONE;

    /** Test hooks; no-ops in production. */
    public interface Hooks {

        Hooks NONE = new Hooks() {
        };

        /** A request with a key whose first lookup found nothing, before its transaction starts. */
        default void afterFirstLookup(UUID sourceRunId, String key) {
        }
    }

    public void setHooks(Hooks hooks) {
        this.hooks = hooks;
    }

    public RerunService(JdbcClient jdbc, TransactionTemplate tx, RunCreator creator, RunRepository runs,
            CreationHistory history, LimitsProperties limits, RerunProperties properties, HistoryMetrics metrics,
            JsonSupport json) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.creator = creator;
        this.runs = runs;
        this.history = history;
        this.limits = limits;
        this.properties = properties;
        this.metrics = metrics;
        this.json = json;
    }

    public boolean enabled() {
        return properties.enabled();
    }

    /** The plan of a re-run, read from one statement without a lock. */
    public Preview preview(UUID sourceRunId, String fromKey) {
        requireEnabled();
        if (fromKey == null || fromKey.isEmpty()) {
            throw new BadRequestException("fromTask is required");
        }
        Source source = source(sourceRunId).orElseThrow(() -> new NotFoundException("run " + sourceRunId
                + " not found"));
        Planned planned = plan(source, fromKey);
        String reason = !source.atRest() ? NOT_AT_REST : planned.limitError();
        Map<String, Long> counts = new LinkedHashMap<>();
        for (RerunPlanner.Plan p : RerunPlanner.Plan.values()) {
            counts.put(p.name(), planned.result().count(p));
        }
        List<PlannedTask> tasks = planned.ordered().stream().map(r -> new PlannedTask(r.key(), r.id(), r.state(),
                planned.result().plans().get(r.key()).name(), planned.result().initialStates().get(r.key())))
                .toList();
        RerunPlanner.SourceRow from = planned.from();
        return new Preview(source.id(), source.state(), reason == null, reason, new FromTask(from.id(), from.key(),
                from.fanOutKey() == null ? null : new FanOutRef(from.fanOutKey(), from.fanOutIndex())),
                new WorkflowView(source.workflowDefId(), source.workflowName(), source.version(),
                        source.latestVersion()), PARAMS_NOTE, counts, planned.size(), tasks);
    }

    /**
     * Creates the re-run (or answers the earlier one for the same key and body). {@code paramsJson}: the request's
     * {@code params} as exact JSON text, or null for absent, {@code null} and {@code {}}.
     */
    public Created create(UUID sourceRunId, String fromKey, String paramsJson, String key) {
        return create(sourceRunId, fromKey, paramsJson, key, null, null);
    }

    /**
     * As {@link #create(UUID, String, String, String)} with the request's {@code tenant} and {@code priority} (ADR
     * 0010; null: the source run's).
     */
    public Created create(UUID sourceRunId, String fromKey, String paramsJson, String key, String tenant,
            Integer priority) {
        requireEnabled();
        try {
            String params = paramsJson;
            if (key != null) {
                Created earlier = lookup(sourceRunId, key, fromKey, params, tenant, priority);
                if (earlier != null) {
                    return earlier;
                }
                hooks.afterFirstLookup(sourceRunId, key);
            }
            try {
                Created created = tx.execute(status -> createLocked(sourceRunId, fromKey, params, key, tenant, priority));
                metrics.rerun(created.duplicate() ? RerunResult.DUPLICATE : RerunResult.CREATED);
                return created;
            } catch (DuplicateKeyException e) {
                // The winner committed after the lookup under the lock: answer from its row.
                Created earlier = lookup(sourceRunId, key, fromKey, params, tenant, priority);
                if (earlier != null) {
                    return earlier;
                }
                throw e;
            }
        } catch (DataAccessException e) {
            if (isTimeout(e)) {
                metrics.rerun(RerunResult.BUSY);
                throw new HttpProblemException(HttpStatus.SERVICE_UNAVAILABLE, "Service unavailable",
                        "the source run is busy; retry the request", Map.of("Retry-After", "1"));
            }
            throw e;
        }
    }

    /** Step 1 (and 3): the key's earlier request; a duplicate, a 409 for another body, or null when unused. */
    private Created lookup(UUID sourceRunId, String key, String fromKey, String params, String tenant,
            Integer priority) {
        Map<String, Object> row = jdbc.sql(LOOKUP).param("sourceRunId", sourceRunId).param("key", key)
                .query().listOfRows().stream().findFirst().orElse(null);
        if (row == null) {
            return null;
        }
        byte[] hash = jdbc.sql(HASH).param("fromTask", fromKey).param("params", params).param("tenant", tenant)
                .param("priority", priority).query(byte[].class).single();
        if (Arrays.equals(hash, (byte[]) row.get("request_hash"))) {
            metrics.rerun(RerunResult.DUPLICATE);
            return new Created((UUID) row.get("run_id"), true);
        }
        metrics.rerun(RerunResult.CONFLICT);
        throw new ConflictException("the Idempotency-Key was used for a different re-run request");
    }

    private Created createLocked(UUID sourceRunId, String fromKey, String params, String key, String tenant,
            Integer priority) {
        jdbc.sql("SET LOCAL statement_timeout = '" + properties.statementTimeout().toMillis() + "ms'").update();
        if (key != null) {
            // Requests with one key queue here (up to the statement timeout) instead of all building the run and then
            // timing out on the unique index while the winner commits; the winner is found by the lookup below.
            jdbc.sql("SET LOCAL lock_timeout = 0").update();
            jdbc.sql("SELECT pg_advisory_xact_lock(" + KEY_LOCK_CLASS + ", hashtext(CAST(:s AS text) || '/' || :key))")
                    .param("s", sourceRunId).param("key", key).query().listOfRows();
        }
        jdbc.sql("SET LOCAL lock_timeout = '" + properties.lockTimeout().toMillis() + "ms'").update();
        if (jdbc.sql("SELECT id FROM run WHERE id = :id FOR SHARE").param("id", sourceRunId).query().listOfRows()
                .isEmpty()) {
            throw new NotFoundException("run " + sourceRunId + " not found");
        }
        if (key != null) {
            Map<String, Object> row = jdbc.sql(LOOKUP).param("sourceRunId", sourceRunId).param("key", key)
                    .query().listOfRows().stream().findFirst().orElse(null);
            if (row != null) {
                byte[] hash = jdbc.sql(HASH).param("fromTask", fromKey).param("params", params)
                        .param("tenant", tenant).param("priority", priority).query(byte[].class).single();
                if (Arrays.equals(hash, (byte[]) row.get("request_hash"))) {
                    return new Created((UUID) row.get("run_id"), true);
                }
                metrics.rerun(RerunResult.CONFLICT);
                throw new ConflictException("the Idempotency-Key was used for a different re-run request");
            }
        }
        Source source = source(sourceRunId).orElseThrow(() -> new NotFoundException("run " + sourceRunId
                + " not found"));
        Planned planned;
        try {
            planned = plan(source, fromKey);
        } catch (BadRequestException e) {
            metrics.rerun(RerunResult.INVALID);
            throw e;
        }
        if (!source.atRest()) {
            metrics.rerun(RerunResult.NOT_AT_REST);
            throw new ConflictException(NOT_AT_REST);
        }
        if (planned.limitError() != null) {
            metrics.rerun(RerunResult.INVALID);
            throw new BadRequestException(planned.limitError());
        }
        UUID runId = UUID.randomUUID();
        insert(runId, source, planned, params, tenant, priority);
        RerunPlanner.Result result = planned.result();
        jdbc.sql(INSERT_RERUN).param("runId", runId).param("sourceRunId", sourceRunId).param("fromKey", fromKey)
                .param("fromId", planned.from().id()).param("key", key).param("fromTask", fromKey)
                .param("params", params).param("tenant", tenant).param("priority", priority)
                .param("copied", (int) result.count(RerunPlanner.Plan.COPY))
                .param("rerun", (int) result.count(RerunPlanner.Plan.RERUN))
                .param("run", (int) result.count(RerunPlanner.Plan.RUN))
                .param("dropped", (int) result.count(RerunPlanner.Plan.DROP)).update();
        jdbc.sql(INSERT_EVENT).param("runId", runId).update();
        return new Created(runId, false);
    }

    /** The rows of the new run: definition rows built as for a new run, copies and recreated children from source. */
    private void insert(UUID runId, Source source, Planned planned, String params, String tenant, Integer priority) {
        history.begin();
        Map<String, Object> scheduling = jdbc.sql(INSERT_RUN).param("runId", runId).param("sourceRunId", source.id())
                .param("override", params).param("tenant", tenant).param("priority", priority).query().singleRow();
        String runTenant = (String) scheduling.get("tenant");
        int runPriority = ((Number) scheduling.get("priority")).intValue();
        RerunPlanner.Result result = planned.result();
        WorkflowDefinition definition = source.definition();
        RunCreator.Expansion expansion = creator.expand(definition, runId, source.workflowName());
        Map<String, NewTask> built = new HashMap<>();
        expansion.tasks().forEach(t -> built.put(t.key(), t));
        Map<String, TaskDefinition> fanOuts = RunService.fanOuts(definition);
        List<NewTask> fresh = new ArrayList<>();
        List<Map<String, Object>> fromSource = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        for (RerunPlanner.SourceRow row : planned.ordered()) {
            RerunPlanner.Plan plan = result.plans().get(row.key());
            if (plan == RerunPlanner.Plan.DROP) {
                continue;
            }
            keys.add(row.key());
            String state = result.initialStates().get(row.key());
            NewTask def = built.get(row.key());
            if (plan != RerunPlanner.Plan.COPY && row.fanOutKey() == null && def != null) {
                fresh.add(new NewTask(def.key(), def.handler(), state, def.maxAttempts(), def.idempotencyKey(),
                        def.inputJson(), def.backoffMillis(), def.maxBackoffMillis(), def.timeoutMillis(),
                        def.fanOutJson(), def.fanInJson()));
                continue;
            }
            String idem;
            if (row.fanOutKey() != null) {
                TaskDefinition fanOut = fanOuts.get(row.fanOutKey());
                String template = fanOut == null || fanOut.idempotencyKey() == null ? IdempotencyKeys.DEFAULT_TEMPLATE
                        : fanOut.idempotencyKey();
                idem = IdempotencyKeys.renderChild(IdempotencyKeys.renderFanOut(template, runId.toString(),
                        source.workflowName()), row.key(), row.fanOutIndex());
            } else {
                idem = def != null ? def.idempotencyKey() : null;
            }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", row.id());
            r.put("state", state);
            r.put("copy", plan == RerunPlanner.Plan.COPY);
            r.put("idem", idem);
            fromSource.add(r);
        }
        String trace = dev.flowyard.api.observability.Tracing.currentTraceParent();
        runs.insertTasks(runId, fresh, trace, runTenant, runPriority);
        if (!fromSource.isEmpty()) {
            jdbc.sql(INSERT_FROM_SOURCE).param("runId", runId).param("rows", json.write(fromSource))
                    .param("traceParent", trace).param("tenant", runTenant).param("priority", (short) runPriority)
                    .update();
        }
        jdbc.sql(INSERT_EDGES).param("runId", runId).param("sourceRunId", source.id())
                .param("keys", textArray(keys)).update();
        history.record(runId, keys, json.write(RunCreator.Origin.rerun(source.id(), planned.from().key()).toJson()));
    }

    Planned plan(Source source, String fromKey) {
        RerunPlanner.SourceRow from = source.rows().stream().filter(r -> r.key().equals(fromKey)).findFirst()
                .orElseThrow(() -> new BadRequestException("fromTask '" + fromKey + "' is not a task of run "
                        + source.id()));
        WorkflowDefinition definition = source.definition();
        Map<String, TaskDefinition> fanOuts = RunService.fanOuts(definition);
        Map<String, String> fanOutSources = new HashMap<>();
        fanOuts.forEach((k, f) -> fanOutSources.put(k, f.fanOut().from()));
        RerunPlanner.Result result = RerunPlanner.plan(source.rows(), source.edges(), fromKey, fanOutSources);
        // Order of GET /runs/{id}: definition position (children at their fan-out's), index, key.
        Map<String, Integer> order = new HashMap<>();
        for (int i = 0; i < definition.tasks().size(); i++) {
            order.put(definition.tasks().get(i).key(), i);
        }
        List<RerunPlanner.SourceRow> ordered = new ArrayList<>(source.rows());
        ordered.sort(Comparator
                .comparing((RerunPlanner.SourceRow r) -> order.getOrDefault(
                        r.fanOutKey() != null ? r.fanOutKey() : r.key(), Integer.MAX_VALUE))
                .thenComparing(r -> r.fanOutIndex() == null ? -1 : r.fanOutIndex())
                .thenComparing(RerunPlanner.SourceRow::key));
        // Limits: rows to insert and their edges, plus the worst case of every fan-out that can still expand.
        long tasks = source.rows().stream().filter(r -> result.created(r.key())).count();
        long edges = source.edges().stream().filter(e -> result.plans().containsKey(e.parent())
                && result.plans().containsKey(e.child()) && result.created(e.parent()) && result.created(e.child()))
                .count();
        Map<String, List<String>> joins = RunService.joins(definition, fanOuts);
        String limitError = null;
        for (TaskDefinition fanOut : fanOuts.values()) {
            RerunPlanner.Plan sourcePlan = result.plans().get(fanOut.fanOut().from());
            if (sourcePlan != RerunPlanner.Plan.RERUN && sourcePlan != RerunPlanner.Plan.RUN) {
                continue;
            }
            if (limits.maxFanOutItems() == 0) {
                limitError = "workflow '" + definition.name() + "' has a fan-out, but fan-out is disabled on this "
                        + "server (max-fan-out-items is 0)";
            }
            Integer maxItems = fanOut.fanOut().maxItems();
            long cap = Math.min(maxItems == null ? FanOut.DEFAULT_MAX_ITEMS : maxItems, limits.maxFanOutItems());
            tasks += cap;
            edges += cap * (1 + joins.getOrDefault(fanOut.key(), List.of()).size());
        }
        if (limitError == null && tasks > limits.maxRunTasks()) {
            limitError = "a run of workflow '" + definition.name() + "' can have up to " + tasks
                    + " tasks; the limit (max-run-tasks) is " + limits.maxRunTasks();
        } else if (limitError == null && edges > limits.maxEdges()) {
            limitError = "a run of workflow '" + definition.name() + "' can have up to " + edges
                    + " dependencies; the limit (max-edges) is " + limits.maxEdges();
        }
        return new Planned(source, result, ordered, from, new Size(tasks, edges, limits.maxRunTasks(),
                limits.maxEdges()), limitError);
    }

    java.util.Optional<Source> source(UUID runId) {
        return jdbc.sql(SOURCE).param("runId", runId).query().listOfRows().stream().findFirst().map(r -> {
            List<RerunPlanner.SourceRow> rows = new ArrayList<>();
            for (JsonNode t : json.tree((String) r.get("rows"))) {
                rows.add(new RerunPlanner.SourceRow(UUID.fromString(t.get("id").asText()), t.get("key").asText(),
                        t.get("state").asText(), t.get("fanOutKey").isNull() ? null : t.get("fanOutKey").asText(),
                        t.get("fanOutIndex").isNull() ? null : t.get("fanOutIndex").asInt()));
            }
            List<RerunPlanner.Edge> edges = new ArrayList<>();
            for (JsonNode e : json.tree((String) r.get("edges"))) {
                edges.add(new RerunPlanner.Edge(e.get("parent").asText(), e.get("child").asText()));
            }
            WorkflowDefinition definition;
            try {
                definition = creator.prepare((String) r.get("definition"));
            } catch (RuntimeException e) {
                throw new ConflictException("the workflow version of run " + runId + " cannot be read");
            }
            return new Source((UUID) r.get("id"), (String) r.get("state"), (UUID) r.get("workflow_def_id"),
                    (String) r.get("workflow_name"), ((Number) r.get("version")).intValue(),
                    ((Number) r.get("latest_version")).intValue(), definition, rows, edges,
                    Boolean.TRUE.equals(r.get("at_rest")));
        });
    }

    private void requireEnabled() {
        if (!properties.enabled()) {
            throw new NotFoundException("re-run is disabled on this server");
        }
    }

    static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && ("55P03".equals(sql.getSQLState())
                    || "57014".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    static String textArray(List<String> values) {
        StringBuilder out = new StringBuilder("{");
        for (int i = 0; i < values.size(); i++) {
            out.append(i > 0 ? "," : "").append('"')
                    .append(values.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return out.append('}').toString();
    }
}
