package dev.flowyard.api.history;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The history side of run creation (ADR 0009), in the creating transaction: {@link #begin} before the rows are
 * inserted (the children trigger then writes no {@code FAN_OUT_EXPANDED} for them), {@link #record} after the tasks and
 * edges: the run's {@code run_history_meta} row, which makes the run eligible, with the cap in force now, and the
 * {@code RUN_CREATED} entry listing every created row in the given order.
 */
@Component
public class CreationHistory {

    static final String BEGIN = "SELECT set_config('flowyard.history_creating', '1', true)";
    static final String END = "SELECT set_config('flowyard.history_creating', '', true)";

    static final String INSERT_META = "INSERT INTO run_history_meta (run_id, max_entries) VALUES (:runId, :maxEntries)";

    /** {@code :keys}: the created rows' task keys in definition order; {@code :origin}: JSON object text. */
    static final String RUN_CREATED = """
            SELECT flowyard_history_append(r.id, 'RUN_CREATED', NULL, NULL, r.created_at, jsonb_build_object(
                'state', r.state,
                'workflow', jsonb_build_object('id', d.id, 'name', d.name, 'version', d.version),
                'params', r.params,
                'origin', CAST(:origin AS jsonb),
                'scheduling', jsonb_build_object('tenant', r.tenant, 'priority', r.priority),
                'tasks', (SELECT coalesce(jsonb_agg(jsonb_build_object(
                                     'taskId', t.id, 'key', t.task_key, 'state', t.state,
                                     'fanOut', CASE WHEN t.fan_out_key IS NULL THEN NULL
                                                    ELSE jsonb_build_object('key', t.fan_out_key,
                                                                            'index', t.fan_out_index) END,
                                     'copiedFromTaskId', t.copied_from_task_id) ORDER BY o.ord), '[]'::jsonb)
                          FROM unnest(CAST(:keys AS text[])) WITH ORDINALITY AS o(key, ord)
                          JOIN task_instance t ON t.run_id = r.id AND t.task_key = o.key)))::text AS appended
            FROM run r JOIN workflow_def d ON d.id = r.workflow_def_id
            WHERE r.id = :runId""";

    private final JdbcClient jdbc;
    private final HistoryProperties properties;

    public CreationHistory(JdbcClient jdbc, HistoryProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /** Marks the rest of the transaction as run creation until {@link #record}. */
    public void begin() {
        jdbc.sql(BEGIN).query().listOfRows();
    }

    /** Makes the run eligible and appends its {@code RUN_CREATED} entry; ends the creation mark. */
    public void record(UUID runId, List<String> orderedKeys, String originJson) {
        jdbc.sql(INSERT_META).param("runId", runId).param("maxEntries", properties.maxEntriesPerRun()).update();
        jdbc.sql(RUN_CREATED)
                .param("runId", runId)
                .param("origin", originJson)
                .param("keys", textArray(orderedKeys))
                .query().listOfRows();
        jdbc.sql(END).query().listOfRows();
    }

    /** A PostgreSQL text array literal; task keys are validated ({@code [A-Za-z0-9_.\-\[\]]}), quoted anyway. */
    static String textArray(List<String> values) {
        StringBuilder out = new StringBuilder("{");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append('"').append(values.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return out.append('}').toString();
    }
}
