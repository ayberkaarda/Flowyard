package dev.flowyard.api.history;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.api.run.RunService;
import dev.flowyard.api.run.RunService.RunGraph;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.ConflictException;
import dev.flowyard.api.web.HttpProblemException;
import dev.flowyard.api.web.NotFoundException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reads of the run history (ADR 0009, "Contract"): a page of entries from one snapshot, and the run folded up to a
 * transaction. Reads never sequence and take no lock.
 */
public class HistoryService {

    /** The response of {@code GET /runs/{id}/history}; {@code entries} is a JSON array built by the database. */
    public record Page(UUID runId, boolean recorded, boolean replayable, String runState, boolean live,
            boolean caughtUp, boolean complete, long firstSeq, long lastSeq, long lastTx, Long truncatedAfterSeq,
            long droppedCount, String prunedAt, @JsonRawValue String entries, long nextAfterSeq, boolean hasMore,
            boolean gap) {
    }

    /** {@code history} of {@code GET /runs/{id}}, from {@code run_history_meta}. */
    public record Summary(boolean recorded, boolean replayable, long firstSeq, long lastSeq, long lastTx,
            Long truncatedAfterSeq) {

        static final Summary NONE = new Summary(false, false, 0, 0, 0, null);
    }

    public record WorkflowRef(UUID id, String name, int version) {
    }

    public record FanOutRef(String key, int index) {
    }

    public record SnapshotTask(UUID id, String key, String state, int attempt, String workerId, String error,
            FanOutRef fanOut, UUID copiedFromTaskId, long createdTx, long lastChangeTx) {
    }

    public record SnapshotEdge(String parent, String child, String fanOut) {
    }

    public record SnapshotFanOut(String key, boolean expanded, Integer count) {
    }

    public record Snapshot(UUID runId, long tx, long seq, String ts, String runState, WorkflowRef workflow,
            List<SnapshotTask> tasks, List<SnapshotEdge> edges, List<SnapshotFanOut> fanOuts) {
    }

    static final String PAGE = """
            SELECT r.state AS run_state,
                   (r.state IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
                    AND NOT EXISTS (SELECT 1 FROM task_instance t
                                    WHERE t.run_id = r.id AND t.state IN ('PENDING', 'READY', 'RUNNING'))) AS at_rest,
                   NOT EXISTS (SELECT 1 FROM run_history_inbox i WHERE i.run_id = r.id) AS caught_up,
                   m.run_id IS NOT NULL AS recorded, m.first_seq, m.next_seq, m.next_tx, m.truncated_after_seq,
                   m.dropped_count, flowyard_iso(m.pruned_at) AS pruned_at,
                   (SELECT coalesce(json_agg(json_build_object(
                               'seq', h.seq, 'tx', h.tx, 'txEnd', h.tx_end, 'kind', h.kind, 'ts', flowyard_iso(h.ts),
                               'cause', h.cause, 'taskId', h.task_id, 'taskKey', h.task_key,
                               'data', flowyard_history_entry_data(h))
                           ORDER BY h.seq), '[]')::text
                    FROM run_history h
                    WHERE h.run_id = r.id AND h.seq > greatest(:afterSeq, m.first_seq - 1)
                      AND h.seq <= least(greatest(:afterSeq, m.first_seq - 1),
                                       9223372036854775807 - :limit) + :limit) AS entries,
                   (SELECT count(*) FROM run_history h
                    WHERE h.run_id = r.id AND h.seq > greatest(:afterSeq, m.first_seq - 1)
                      AND h.seq <= least(greatest(:afterSeq, m.first_seq - 1),
                                       9223372036854775807 - :limit) + :limit) AS returned
            FROM run r LEFT JOIN run_history_meta m ON m.run_id = r.id
            WHERE r.id = :runId""";

    static final String SUMMARY = """
            SELECT first_seq, next_seq, next_tx, truncated_after_seq FROM run_history_meta WHERE run_id = :runId""";

    private final JdbcClient jdbc;
    private final JdbcTemplate streaming;
    private final TransactionTemplate readOnly;
    private final TransactionTemplate consistent;
    private final RunService runs;
    private final HistoryProperties properties;
    private final ObjectMapper mapper;

    public HistoryService(JdbcClient jdbc, JdbcTemplate streaming, TransactionTemplate readOnly, RunService runs,
            HistoryProperties properties, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.streaming = streaming;
        this.readOnly = readOnly;
        this.consistent = new TransactionTemplate(readOnly.getTransactionManager());
        this.consistent.setReadOnly(true);
        // Read-only and only for this read: the execution paths keep READ COMMITTED (IsolationGuard).
        this.consistent.setIsolationLevel(TransactionTemplate.ISOLATION_REPEATABLE_READ);
        this.runs = runs;
        this.properties = properties;
        this.mapper = mapper;
    }

    public Page page(UUID runId, long afterSeq, int limit) {
        if (afterSeq < 0) {
            throw new BadRequestException("afterSeq must be >= 0");
        }
        if (limit < 1 || limit > properties.pageMax()) {
            throw new BadRequestException("limit must be between 1 and " + properties.pageMax());
        }
        Map<String, Object> row = timed(() -> readOnly.execute(status -> {
            jdbc.sql("SET LOCAL statement_timeout = '10s'").update();
            return jdbc.sql(PAGE).param("runId", runId).param("afterSeq", afterSeq).param("limit", limit)
                    .query().listOfRows().stream().findFirst().orElse(null);
        }));
        if (row == null) {
            throw new NotFoundException("run " + runId + " not found");
        }
        String runState = (String) row.get("run_state");
        boolean live = !Boolean.TRUE.equals(row.get("at_rest"));
        boolean caughtUp = Boolean.TRUE.equals(row.get("caught_up"));
        if (!Boolean.TRUE.equals(row.get("recorded"))) {
            return new Page(runId, false, false, runState, live, caughtUp, !live && caughtUp, 0, 0, 0, null, 0, null,
                    "[]", 0, false, false);
        }
        long firstSeq = num(row.get("first_seq"));
        long lastSeq = num(row.get("next_seq")) - 1;
        long lastTx = num(row.get("next_tx")) - 1;
        long start = Math.max(afterSeq, firstSeq - 1);
        long returned = num(row.get("returned"));
        long nextAfterSeq = start + returned;
        boolean hasMore = nextAfterSeq < lastSeq;
        boolean gap = afterSeq < firstSeq - 1;
        boolean replayable = firstSeq == 1 && lastSeq >= 1;
        return new Page(runId, true, replayable, runState, live, caughtUp, !live && caughtUp && !hasMore, firstSeq,
                lastSeq, lastTx, row.get("truncated_after_seq") == null ? null : num(row.get("truncated_after_seq")),
                num(row.get("dropped_count")), (String) row.get("pruned_at"), (String) row.get("entries"),
                nextAfterSeq, hasMore, gap);
    }

    /** {@code history} of {@code GET /runs/{id}}. */
    public Summary summary(UUID runId) {
        return jdbc.sql(SUMMARY).param("runId", runId).query().listOfRows().stream().findFirst().map(r -> {
            long firstSeq = num(r.get("first_seq"));
            long lastSeq = num(r.get("next_seq")) - 1;
            return new Summary(true, firstSeq == 1 && lastSeq >= 1, firstSeq, lastSeq, num(r.get("next_tx")) - 1,
                    r.get("truncated_after_seq") == null ? null : num(r.get("truncated_after_seq")));
        }).orElse(Summary.NONE);
    }

    /** The run after transaction {@code tx}: the fold of transactions {@code 1..tx}. */
    public Snapshot snapshot(UUID runId, long tx) {
        HistoryFold fold = new HistoryFold();
        long[] last = {0, 0};   // expected next seq - 1, last tx seen
        String[] lastTs = {null};
        boolean[] broken = {false};
        // The graph, the summary and the entries come from one snapshot, under a statement timeout.
        RunGraph graph = timed(() -> consistent.execute(status -> {
            jdbc.sql("SET LOCAL statement_timeout = '10s'").update();
            RunGraph g = runs.get(runId);   // 404 for an unknown run; definition order and current edges
            Summary summary = summary(runId);
            if (!summary.replayable()) {
                throw new ConflictException("the history of run " + runId + " is not replayable");
            }
            if (tx < 1 || tx > summary.lastTx()) {
                throw new BadRequestException("tx must be between 1 and " + summary.lastTx());
            }
            streaming.query("""
                            SELECT seq, tx, tx_end, kind, task_id, task_key, flowyard_iso(ts) AS ts,
                                   flowyard_history_entry_data(h)::text AS data
                            FROM run_history h WHERE run_id = ? AND tx <= ? ORDER BY seq""",
                    rs -> {
                        long seq = rs.getLong("seq");
                        if (seq != last[0] + 1) {
                            broken[0] = true;   // pruned since the summary was read
                        }
                        last[0] = seq;
                        last[1] = rs.getLong("tx");
                        lastTs[0] = rs.getString("ts");
                        try {
                            fold.apply(last[1], rs.getString("kind"), (UUID) rs.getObject("task_id"),
                                    rs.getString("task_key"), mapper.readTree(rs.getString("data")));
                        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                            throw new IllegalStateException("unreadable history entry " + seq, e);
                        }
                    }, runId, tx);
            return g;
        }));
        if (broken[0] || last[1] != tx) {
            throw new ConflictException("the history of run " + runId + " is not replayable");
        }
        Map<String, Integer> position = new HashMap<>();
        for (int i = 0; i < graph.tasks().size(); i++) {
            position.put(graph.tasks().get(i).taskKey(), i);
        }
        Map<String, Integer> fanOutPosition = new HashMap<>();
        for (int i = 0; i < graph.fanOuts().size(); i++) {
            fanOutPosition.put(graph.fanOuts().get(i).key(), i);
        }
        List<HistoryFold.Task> folded = new ArrayList<>(fold.tasks().values());
        folded.sort(java.util.Comparator
                .comparing((HistoryFold.Task t) -> position.getOrDefault(t.key, Integer.MAX_VALUE))
                .thenComparing(t -> t.key));
        Set<String> present = new HashSet<>();
        List<SnapshotTask> tasks = new ArrayList<>();
        Map<String, Integer> children = new LinkedHashMap<>();
        Map<String, String> stateByKey = new HashMap<>();
        for (HistoryFold.Task t : folded) {
            present.add(t.key);
            stateByKey.put(t.key, t.state);
            if (t.fanOutKey != null) {
                children.merge(t.fanOutKey, 1, Integer::sum);
            }
            tasks.add(new SnapshotTask(t.id, t.key, t.state, t.attempt, t.workerId, t.error,
                    t.fanOutKey == null ? null : new FanOutRef(t.fanOutKey, t.fanOutIndex), t.copiedFromTaskId,
                    t.createdTx, t.lastChangeTx));
        }
        List<SnapshotEdge> edges = graph.edges().stream()
                .filter(e -> present.contains(e.parentKey()) && present.contains(e.childKey()))
                .map(e -> new SnapshotEdge(e.parentKey(), e.childKey(), e.fanOut())).toList();
        List<SnapshotFanOut> fanOuts = graph.fanOuts().stream().map(f -> {
            boolean expanded = "SUCCEEDED".equals(stateByKey.get(f.from()));
            return new SnapshotFanOut(f.key(), expanded, expanded ? children.getOrDefault(f.key(), 0) : null);
        }).toList();
        JsonNode wf = fold.workflow();
        WorkflowRef workflow = wf == null ? null : new WorkflowRef(UUID.fromString(wf.get("id").asText()),
                wf.get("name").asText(), wf.get("version").asInt());
        return new Snapshot(runId, tx, last[0], lastTs[0], fold.runState(), workflow, tasks, edges, fanOuts);
    }

    private static <T> T timed(java.util.function.Supplier<T> read) {
        try {
            return read.get();
        } catch (DataAccessException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof SQLException sql && "57014".equals(sql.getSQLState())) {
                    throw new HttpProblemException(HttpStatus.SERVICE_UNAVAILABLE, "Service unavailable",
                            "the history read timed out; retry the request", Map.of("Retry-After", "1"));
                }
            }
            throw e;
        }
    }

    static long num(Object value) {
        return ((Number) value).longValue();
    }
}
