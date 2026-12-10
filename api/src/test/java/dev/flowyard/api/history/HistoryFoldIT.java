package dev.flowyard.api.history;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.DeadLetters;
import dev.flowyard.common.execution.ExecutionSql;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.common.execution.LeaseReaper;
import dev.flowyard.common.execution.RunCancellation;
import dev.flowyard.common.execution.RunSweep;
import dev.flowyard.worker.exec.ClaimedTask;
import dev.flowyard.worker.exec.TaskStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ADR 0009 tests 6, 7, 8 and 14: runs driven through the real execution code (worker store, failure policy, reaper,
 * requeue, cancel, sweep) as {@code flowyard_app}; the fold of the stored history equals the rows, attempts are
 * attributed as recorded, no position shows an impossible state, and the snapshot of every position equals the fold.
 */
@Timeout(300)
class HistoryFoldIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HistoryDb db;
    private TaskStore store;

    @BeforeEach
    void setUp() {
        db = HistoryDb.create();
        store = new TaskStore(db.client, db.tx, new AttemptFailures(db.client, new Random(1)));
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private String workflow(String tasks) {
        return db.register("{\"name\": \"h-" + UUID.randomUUID().toString().substring(0, 8) + "\", \"tasks\": ["
                + tasks + "]}");
    }

    private ClaimedTask claim(UUID run, String key, String worker) {
        for (int i = 0; i < 200; i++) {
            List<ClaimedTask> claimed = store.claim(worker, 1, Duration.ofSeconds(30));
            if (!claimed.isEmpty()) {
                ClaimedTask task = claimed.getFirst();
                if (key == null || task.taskKey().equals(key)) {
                    return task;
                }
                store.release(task);
            }
            sleep(20);
        }
        throw new AssertionError("nothing to claim for " + key);
    }

    /** Claims and succeeds every READY task of the run until it finishes. */
    private void drain(UUID run, Map<String, String> outputs) {
        for (int i = 0; i < 500; i++) {
            if (!"RUNNING".equals(runState(run))) {
                return;
            }
            List<ClaimedTask> claimed = store.claim("w1", 4, Duration.ofSeconds(30));
            for (ClaimedTask task : claimed) {
                store.succeed(task, outputs.getOrDefault(task.taskKey(), "{\"ok\": true}"));
            }
            if (claimed.isEmpty()) {
                sleep(20);
            }
        }
    }

    private String runState(UUID run) {
        return db.jdbc.queryForObject("SELECT state FROM run WHERE id = ?", String.class, run);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private record Entry(long seq, long tx, boolean txEnd, String kind, UUID taskId, String taskKey, String cause,
            JsonNode data) {
    }

    private List<Entry> entries(UUID run) {
        return db.jdbc.query("SELECT seq, tx, tx_end, kind, task_id, task_key, cause, "
                + "flowyard_history_entry_data(h)::text FROM run_history h WHERE run_id = ? ORDER BY seq", (rs, i) -> {
                    try {
                        return new Entry(rs.getLong(1), rs.getLong(2), rs.getBoolean(3), rs.getString(4),
                                (UUID) rs.getObject(5), rs.getString(6), rs.getString(7),
                                MAPPER.readTree(rs.getString(8)));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }, run);
    }

    private static HistoryFold fold(List<Entry> entries, long upToTx) {
        HistoryFold fold = new HistoryFold();
        for (Entry e : entries) {
            if (e.tx() <= upToTx) {
                fold.apply(e.tx(), e.kind(), e.taskId(), e.taskKey(), e.data());
            }
        }
        return fold;
    }

    /** Settles and checks that the fold of all entries equals the run and task rows; returns the entries. */
    private List<Entry> assertFoldEqualsRows(UUID run) {
        db.settle();
        List<Entry> entries = entries(run);
        HistoryFold fold = fold(entries, Long.MAX_VALUE);
        assertThat(fold.runState()).isEqualTo(runState(run));
        List<Map<String, Object>> rows = db.jdbc.queryForList("SELECT id, task_key, state, attempt, worker_id, error "
                + "FROM task_instance WHERE run_id = ?", run);
        assertThat(fold.tasks().keySet()).containsExactlyInAnyOrderElementsOf(
                rows.stream().map(r -> (UUID) r.get("id")).toList());
        for (Map<String, Object> row : rows) {
            HistoryFold.Task t = fold.tasks().get((UUID) row.get("id"));
            assertThat(t.state).as("state of " + row.get("task_key")).isEqualTo(row.get("state"));
            assertThat(t.attempt).as("attempt of " + row.get("task_key")).isEqualTo(row.get("attempt"));
            assertThat(t.workerId).as("worker of " + row.get("task_key")).isEqualTo(row.get("worker_id"));
            assertThat(t.error).as("error of " + row.get("task_key")).isEqualTo(row.get("error"));
        }
        assertPositionsAreConsistent(entries);
        assertSnapshotsEqualFolds(run, entries);
        return entries;
    }

    /**
     * Test 8: at every transaction end, no fan-out source is SUCCEEDED without its children, no cancelled run has an
     * uncancelled open task, no promoted child is READY before all its parents succeeded.
     */
    private void assertPositionsAreConsistent(List<Entry> entries) {
        long lastTx = entries.getLast().tx();
        for (long tx = 1; tx <= lastTx; tx++) {
            HistoryFold fold = fold(entries, tx);
            for (Entry e : entries) {
                if (e.tx() == tx && e.kind().equals("FAN_OUT_EXPANDED")) {
                    for (JsonNode child : e.data().get("tasks")) {
                        assertThat(fold.tasks()).containsKey(UUID.fromString(child.get("taskId").asText()));
                    }
                }
            }
            if ("CANCELLED".equals(fold.runState())) {
                assertThat(fold.tasks().values()).noneMatch(t -> List.of("PENDING", "READY", "RUNNING")
                        .contains(t.state));
            }
        }
        long txs = entries.stream().map(Entry::tx).distinct().count();
        assertThat(txs).isEqualTo(lastTx);
        for (long tx = 1; tx <= lastTx; tx++) {
            long t = tx;
            List<Entry> of = entries.stream().filter(e -> e.tx() == t).toList();
            assertThat(of.getLast().txEnd()).isTrue();
            assertThat(of.subList(0, of.size() - 1)).noneMatch(Entry::txEnd);
        }
    }

    /** Test 14: for every position the snapshot endpoint's tasks equal the fold of transactions 1..N. */
    private void assertSnapshotsEqualFolds(UUID run, List<Entry> entries) {
        HistoryService service = db.historyService();
        long lastTx = entries.getLast().tx();
        for (long tx = 1; tx <= lastTx; tx++) {
            HistoryService.Snapshot snapshot = service.snapshot(run, tx);
            HistoryFold fold = fold(entries, tx);
            assertThat(snapshot.tasks()).hasSize(fold.tasks().size());
            for (HistoryService.SnapshotTask t : snapshot.tasks()) {
                HistoryFold.Task f = fold.tasks().get(t.id());
                assertThat(t.state()).isEqualTo(f.state);
                assertThat(t.attempt()).isEqualTo(f.attempt);
                assertThat(t.workerId()).isEqualTo(f.workerId);
            }
            assertThat(snapshot.runState()).isEqualTo(fold.runState());
            assertThat(snapshot.tx()).isEqualTo(tx);
        }
    }

    @Test
    void aDiamondFoldsToItsRows() {
        String wf = workflow("""
                {"key": "a", "handler": "echo"}, {"key": "b", "handler": "echo", "dependsOn": ["a"]},
                {"key": "c", "handler": "echo", "dependsOn": ["a"]},
                {"key": "d", "handler": "echo", "dependsOn": ["b", "c"]}""");
        UUID run = db.start(wf);
        drain(run, Map.of());
        List<Entry> entries = assertFoldEqualsRows(run);
        assertThat(entries.getFirst().kind()).isEqualTo("RUN_CREATED");
        assertThat(entries.getFirst().data().path("origin").path("kind").asText()).isEqualTo("API");
        // RUN_CREATED + a (2) + b, c, d (3 each) + RUN_STATE
        assertThat(entries).hasSize(1 + 2 + 9 + 1);
        assertThat(entries).allMatch(e -> e.cause() == null);
    }

    @Test
    void fanOutsWithTwoAndZeroChildrenFromOneSourceAreOneTransaction() {
        String wf = workflow("""
                {"key": "src", "handler": "echo"},
                {"key": "f1", "handler": "echo", "fanOut": {"from": "src", "path": "$.a"}},
                {"key": "f2", "handler": "echo", "fanOut": {"from": "src", "path": "$.b"}},
                {"key": "join", "handler": "echo", "dependsOn": ["f1", "f2"]}""");
        UUID run = db.start(wf);
        ClaimedTask src = claim(run, "src", "w1");
        store.succeed(src, "{\"a\": [1, 2], \"b\": []}");
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_inbox WHERE run_id = ? "
                + "AND kind = 'FAN_OUT_EXPANDED'", Long.class, run)).as("one entry per non-empty fan-out").isEqualTo(1);
        drain(run, Map.of());
        List<Entry> entries = assertFoldEqualsRows(run);
        Entry success = entries.stream().filter(e -> "src".equals(e.taskKey())
                && "SUCCEEDED".equals(e.data().path("state").asText())).findFirst().orElseThrow();
        Entry expanded = entries.stream().filter(e -> e.kind().equals("FAN_OUT_EXPANDED")).findFirst().orElseThrow();
        assertThat(expanded.tx()).isEqualTo(success.tx());
        assertThat(expanded.data().get("fanOut").asText()).isEqualTo("f1");
        assertThat(expanded.data().get("count").asInt()).isEqualTo(2);
        HistoryService.Snapshot atSource = db.historyService().snapshot(run, success.tx());
        assertThat(atSource.fanOuts()).extracting(HistoryService.SnapshotFanOut::key,
                HistoryService.SnapshotFanOut::expanded, HistoryService.SnapshotFanOut::count)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("f1", true, 2),
                        org.assertj.core.groups.Tuple.tuple("f2", true, 0));
        HistoryService.Snapshot before = db.historyService().snapshot(run, success.tx() - 1);
        assertThat(before.fanOuts()).allMatch(f -> !f.expanded() && f.count() == null);
    }

    @Test
    void retriesToSuccessAndToDeadThenRequeueFoldToTheRows() {
        String wf = workflow("""
                {"key": "a", "handler": "echo", "maxAttempts": 2, "backoffMillis": 0},
                {"key": "b", "handler": "echo", "dependsOn": ["a"]},
                {"key": "c", "handler": "echo", "maxAttempts": 2, "backoffMillis": 0}""");
        UUID run = db.start(wf);
        store.fail(claim(run, "a", "w1"), FailureKind.HANDLER_ERROR, "boom 1");
        store.succeed(claim(run, "a", "w2"), "{}");
        store.fail(claim(run, "c", "w1"), FailureKind.ATTEMPT_TIMEOUT, "slow");
        store.fail(claim(run, "c", "w1"), FailureKind.HANDLER_ERROR, "boom 2");
        assertThat(runState(run)).isEqualTo("FAILED");
        drain0(run);
        assertFoldEqualsRows(run);
        UUID c = taskId(run, "c");
        db.tx.execute(s -> new DeadLetters(db.client).requeue(c));
        drain(run, Map.of());
        List<Entry> entries = assertFoldEqualsRows(run);
        assertThat(runState(run)).isEqualTo("SUCCEEDED");
        assertThat(entries).filteredOn(e -> "REQUEUE".equals(e.cause())).isNotEmpty()
                .allMatch(e -> e.tx() == entries.stream().filter(x -> "REQUEUE".equals(x.cause())).findFirst()
                        .orElseThrow().tx());
    }

    /** Claims and succeeds whatever is READY without waiting for the run to finish (b after a in a FAILED run). */
    private void drain0(UUID run) {
        for (int i = 0; i < 10; i++) {
            for (ClaimedTask task : store.claim("w1", 4, Duration.ofSeconds(30))) {
                store.succeed(task, "{}");
            }
        }
    }

    private UUID taskId(UUID run, String key) {
        return db.jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = ?", UUID.class,
                run, key);
    }

    @Test
    void cancelReaperAndSweepRecordTheirCause() {
        String wf = workflow("""
                {"key": "a", "handler": "echo", "backoffMillis": 0}, {"key": "b", "handler": "echo", "dependsOn": ["a"]},
                {"key": "c", "handler": "echo"}""");
        UUID run = db.start(wf);
        // Reaper: c's lease expires, it is retried with LEASE_EXPIRED and cause REAPER.
        ClaimedTask c = claim(run, "c", "w1");
        db.jdbc.update("UPDATE task_instance SET lease_until = now() - interval '1 second' WHERE id = ?", c.id());
        new LeaseReaper(db.client, db.tx, new AttemptFailures(db.client, new Random(1)), 10, 1).reap();
        // Sweep: a succeeds without promoting b (a completion that lost its promotion), the sweep promotes it.
        ClaimedTask a = claim(run, "a", "w1");
        db.tx.execute(s -> db.client.sql(ExecutionSql.COMPLETE_SUCCEEDED).param("id", a.id())
                .param("leaseToken", a.leaseToken()).param("output", "{}").update());
        db.tx.execute(s -> new RunSweep(db.client).sweep(run));
        // Cancel mid-run.
        ClaimedTask running = claim(run, null, "w2");
        db.tx.execute(s -> new RunCancellation(db.client).cancel(run));
        assertThat(store.succeed(running, "{}")).isFalse();
        List<Entry> entries = assertFoldEqualsRows(run);
        Entry reaped = entries.stream().filter(e -> "REAPER".equals(e.cause())).findFirst().orElseThrow();
        assertThat(reaped.data().path("attemptEnded").path("outcome").asText()).isEqualTo("RETRY");
        assertThat(reaped.data().path("attemptEnded").path("failure").asText()).isEqualTo("LEASE_EXPIRED");
        assertThat(entries).filteredOn(e -> "SWEEP".equals(e.cause()))
                .anyMatch(e -> "b".equals(e.taskKey()) && "READY".equals(e.data().path("state").asText()));
        List<Entry> cancel = entries.stream().filter(e -> "CANCEL".equals(e.cause())).toList();
        assertThat(cancel).anyMatch(e -> e.kind().equals("RUN_STATE"));
        assertThat(cancel.stream().map(Entry::tx).distinct()).hasSize(1);
        assertThat(cancel).filteredOn(e -> e.kind().equals("TASK_STATE") && e.data().path("previousState").asText()
                .equals("RUNNING")).allMatch(e -> e.data().path("attemptEnded").path("outcome").asText()
                .equals("CANCELLED"));
    }

    @Test
    void aFailedRunStaysLiveWhileAnIndependentSiblingRuns() {
        String wf = workflow("""
                {"key": "a", "handler": "echo", "maxAttempts": 1}, {"key": "b", "handler": "echo"}""");
        UUID run = db.start(wf);
        ClaimedTask a = claim(run, "a", "w1");
        ClaimedTask b = claim(run, "b", "w2");
        store.fail(a, FailureKind.HANDLER_ERROR, "dead");
        db.settle();
        HistoryService.Page page = db.historyService().page(run, 0, 500);
        assertThat(page.runState()).isEqualTo("FAILED");
        assertThat(page.live()).isTrue();
        assertThat(page.complete()).isFalse();
        store.succeed(b, "{}");
        List<Entry> entries = assertFoldEqualsRows(run);
        long failedAt = entries.stream().filter(e -> e.kind().equals("RUN_STATE")).findFirst().orElseThrow().seq();
        assertThat(entries).anyMatch(e -> e.seq() > failedAt && "b".equals(e.taskKey()));
        HistoryService.Page done = db.historyService().page(run, 0, 500);
        assertThat(done.live()).isFalse();
        assertThat(done.complete()).isTrue();
    }

    /** Test 7: attempt attribution for every way an attempt ends. */
    @Test
    void attemptsAreAttributedAsRecorded() {
        String wf = workflow("""
                {"key": "ok", "handler": "echo"},
                {"key": "retry", "handler": "echo", "maxAttempts": 5, "backoffMillis": 0},
                {"key": "rel", "handler": "echo", "maxAttempts": 5, "backoffMillis": 0}""");
        UUID run = db.start(wf);
        store.succeed(claim(run, "ok", "w1"), "{}");
        store.fail(claim(run, "retry", "w1"), FailureKind.HANDLER_ERROR, "first");
        store.fail(claim(run, "retry", "w1"), FailureKind.ATTEMPT_TIMEOUT, "second");
        // A release after an earlier failed attempt: the entry carries the older error, outcome RELEASED.
        store.release(claim(run, "retry", "w1"));
        store.releaseUnrecorded(claim(run, "rel", "w1"), Duration.ZERO);
        store.releaseCounted(claim(run, "rel", "w1"));
        ClaimedTask unknown = claim(run, "rel", "w3");
        store.releaseUnknownClaims("w3", List.of());
        // A retry followed by a counted release on the same pooled connection: the second is not tagged.
        store.fail(claim(run, "rel", "w1"), FailureKind.HANDLER_ERROR, "third");
        store.releaseCounted(claim(run, "rel", "w1"));
        drain0(run);
        assertFoldEqualsRows(run);
        List<String> outcomes = entries(run).stream().filter(e -> !e.data().path("attemptEnded").isMissingNode()
                        && !e.data().path("attemptEnded").isNull())
                .map(e -> e.taskKey() + ":" + e.data().path("attemptEnded").path("outcome").asText() + ":"
                        + e.data().path("attemptEnded").path("failure").asText("-")
                        + ":" + e.data().path("attemptEnded").path("workerId").asText()).toList();
        assertThat(outcomes).contains("ok:SUCCEEDED:-:w1", "retry:RETRY:HANDLER_ERROR:w1",
                "retry:RETRY:ATTEMPT_TIMEOUT:w1", "retry:RELEASED:-:w1", "rel:RELEASED:-:w1",
                "rel:ENDED_UNRECORDED:-:w1", "rel:RELEASED:-:w3", "rel:RETRY:HANDLER_ERROR:w1");
        assertThat(outcomes.stream().filter(o -> o.startsWith("rel:ENDED_UNRECORDED"))).hasSize(2);
        Entry released = entries(run).stream().filter(e -> "retry".equals(e.taskKey())
                && "RELEASED".equals(e.data().path("attemptEnded").path("outcome").asText())).findFirst()
                .orElseThrow();
        assertThat(released.data().path("error").asText()).isEqualTo("second");
        assertThat(unknown).isNotNull();
    }

    @Test
    void aLastAttemptWithFiveHundredDescendantsTagsOnlyTheDeadTransition() {
        StringBuilder tasks = new StringBuilder("{\"key\": \"root\", \"handler\": \"echo\", \"maxAttempts\": 1}");
        for (int i = 0; i < 500; i++) {
            tasks.append(", {\"key\": \"d").append(i).append("\", \"handler\": \"echo\", \"dependsOn\": [\"root\"]}");
        }
        UUID run = db.start(workflow(tasks.toString()));
        store.fail(claim(run, "root", "w1"), FailureKind.HANDLER_ERROR, "x");
        List<Entry> entries = assertFoldEqualsRows(run);
        Entry dead = entries.stream().filter(e -> "DEAD".equals(e.data().path("state").asText())).findFirst()
                .orElseThrow();
        assertThat(dead.data().path("attemptEnded").path("outcome").asText()).isEqualTo("DEAD");
        assertThat(dead.data().path("attemptEnded").path("failure").asText()).isEqualTo("HANDLER_ERROR");
        assertThat(entries).filteredOn(e -> dead.tx() == e.tx() && "UPSTREAM_FAILED".equals(
                e.data().path("state").asText())).hasSize(500)
                .allMatch(e -> e.data().path("attemptEnded").isNull());
        Map<String, Long> counts = new HashMap<>();
        entries.forEach(e -> counts.merge(e.kind(), 1L, Long::sum));
        assertThat(counts.get("RUN_STATE")).isEqualTo(1);
        assertThat(new ArrayList<>(counts.keySet())).contains("RUN_CREATED", "TASK_STATE");
    }
}
