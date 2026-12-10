package dev.flowyard.api.history;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.DeadLetters;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.common.execution.RunCancellation;
import dev.flowyard.worker.exec.ClaimedTask;
import dev.flowyard.worker.exec.TaskStore;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The two task-state writers (the row trigger for the non-bulk kinds plus the statement trigger for the bulk kinds)
 * record the same history as the former single row trigger: a bulk promotion, a bulk cancel and a requeue with two
 * entries per descendant run identically on two databases, one with the previous row trigger installed; per
 * transaction the entries are equal (compared by task key and data key set; the lease and availability timestamps only
 * by being null or not), and the statement trigger writes a transaction's task entries in ascending task id.
 */
@Timeout(300)
class HistoryBulkEquivalenceIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void bulkPathsRecordTheSameHistoryAsTheRowTrigger() throws Exception {
        try (HistoryDb statement = HistoryDb.create(); HistoryDb row = HistoryDb.create()) {
            String legacy = new String(getClass().getResourceAsStream("/history/row-trigger-task-states.sql")
                    .readAllBytes(), StandardCharsets.UTF_8);
            row.admin().execute("DROP TRIGGER task_instance_history_states ON task_instance");
            row.admin().execute("DROP TRIGGER task_instance_history_state ON task_instance");
            row.admin().execute(legacy);
            Map<String, List<List<String>>> a = scenario(statement);
            Map<String, List<List<String>>> b = scenario(row);
            assertThat(a.keySet()).containsExactly("cancel", "promotion", "requeue");
            for (String name : a.keySet()) {
                assertThat(a.get(name)).as(name).isEqualTo(b.get(name));
            }
            assertThat(a.get("promotion").stream().mapToInt(List::size).max().orElse(0)).isGreaterThan(300);
            // The entries of one bulk statement (the promotion of the 400 children) are in ascending task id.
            List<String> promoted = statement.jdbc.queryForList("""
                    SELECT h.task_id::text FROM run_history h JOIN task_instance t ON t.id = h.task_id
                    WHERE t.task_key LIKE 'c%' AND flowyard_history_entry_data(h) ->> 'previousState' = 'PENDING' ORDER BY h.seq""",
                    String.class);
            assertThat(promoted).hasSize(400);
            assertThat(promoted).isSorted();   // uuid order is the unsigned byte order: the order of the text
        }
    }

    /** Runs the three bulk paths; per scenario its transactions, each a sorted list of normalized entries. */
    private Map<String, List<List<String>>> scenario(HistoryDb db) throws Exception {
        TaskStore store = new TaskStore(db.client, db.tx, new AttemptFailures(db.client, new Random(1)));
        Map<String, UUID> runs = new TreeMap<>();
        // Every claim takes all READY tasks at once (sorted by key), so the same tasks change in both databases.
        // Bulk cancel: two running roots and 298 pending tasks.
        StringBuilder roots = new StringBuilder("{\"key\": \"r0\", \"handler\": \"echo\"}, "
                + "{\"key\": \"r1\", \"handler\": \"echo\"}");
        for (int i = 2; i < 300; i++) {
            roots.append(", {\"key\": \"r").append(i).append("\", \"handler\": \"echo\", \"dependsOn\": [\"r0\"]}");
        }
        UUID cancel = db.start(db.register("{\"name\": \"roots\", \"tasks\": [" + roots + "]}"));
        runs.put("cancel", cancel);
        assertThat(claimAll(store, 2)).hasSize(2);
        db.tx.execute(s -> new RunCancellation(db.client).cancel(cancel));
        // Requeue: two dead roots, 200 descendants of both (reset and marked again: two entries each).
        StringBuilder deps = new StringBuilder("{\"key\": \"x\", \"handler\": \"echo\", \"maxAttempts\": 1}, "
                + "{\"key\": \"y\", \"handler\": \"echo\", \"maxAttempts\": 1}");
        for (int i = 0; i < 200; i++) {
            deps.append(", {\"key\": \"d").append(i).append("\", \"handler\": \"echo\", \"dependsOn\": [\"x\", \"y\"]}");
        }
        UUID requeue = db.start(db.register("{\"name\": \"deps\", \"tasks\": [" + deps + "]}"));
        runs.put("requeue", requeue);
        for (ClaimedTask task : claimAll(store, 2)) {
            store.fail(task, FailureKind.HANDLER_ERROR, task.taskKey() + " failed");
        }
        UUID x = db.jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = 'x'",
                UUID.class, requeue);
        db.tx.execute(s -> new DeadLetters(db.client).requeue(x));
        // Bulk promotion: one parent, 400 children promoted in the parent's completion (x of the requeue is READY
        // too: it is claimed with the parent and released, the same in both databases).
        StringBuilder wide = new StringBuilder("{\"key\": \"p\", \"handler\": \"echo\"}");
        for (int i = 0; i < 400; i++) {
            wide.append(", {\"key\": \"c").append(i).append("\", \"handler\": \"echo\", \"dependsOn\": [\"p\"]}");
        }
        runs.put("promotion", db.start(db.register("{\"name\": \"wide\", \"tasks\": [" + wide + "]}")));
        for (ClaimedTask task : claimAll(store, 2)) {
            if (task.taskKey().equals("p")) {
                store.succeed(task, "{}");
            } else {
                store.release(task);
            }
        }
        db.settle();
        Map<String, List<List<String>>> out = new TreeMap<>();
        for (Map.Entry<String, UUID> e : runs.entrySet()) {
            Map<Long, List<String>> byTx = new TreeMap<>();
            for (Map<String, Object> r : db.jdbc.queryForList("SELECT tx, kind, task_key, cause, "
                    + "flowyard_history_entry_data(h)::text AS data FROM run_history h WHERE run_id = ? ORDER BY seq", e.getValue())) {
                byTx.computeIfAbsent((Long) r.get("tx"), k -> new ArrayList<>()).add(normalize(r));
            }
            out.put(e.getKey(), byTx.values().stream().map(l -> l.stream().sorted().toList()).toList());
        }
        return out;
    }

    private static String normalize(Map<String, Object> r) {
        try {
            JsonNode data = MAPPER.readTree((String) r.get("data"));
            Function<String, String> f = k -> data.path(k).isMissingNode() ? "-" : data.path(k).toString();
            String kind = (String) r.get("kind");
            if (!kind.equals("TASK_STATE")) {
                return kind + "|" + f.apply("state") + "|" + f.apply("previousState") + "|" + r.get("cause");
            }
            return kind + "|" + r.get("task_key") + "|" + r.get("cause") + "|" + f.apply("state") + "|"
                    + f.apply("previousState") + "|" + f.apply("attempt") + "|" + f.apply("workerId") + "|"
                    + f.apply("error") + "|" + f.apply("errorTruncated") + "|" + f.apply("attemptEnded") + "|"
                    + keys(data) + "|" + data.path("leaseUntil").isNull() + "|" + data.path("availableAt").isNull();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String keys(JsonNode data) {
        List<String> names = new ArrayList<>();
        data.fieldNames().forEachRemaining(names::add);
        return String.join(",", names.stream().sorted().toList());
    }

    /** Claims the {@code n} READY tasks there are, sorted by key. */
    private static List<ClaimedTask> claimAll(TaskStore store, int n) {
        List<ClaimedTask> claimed = new ArrayList<>(store.claim("w1", n + 5, Duration.ofSeconds(30)));
        assertThat(claimed).hasSize(n);
        claimed.sort(java.util.Comparator.comparing(ClaimedTask::taskKey));
        return claimed;
    }
}
