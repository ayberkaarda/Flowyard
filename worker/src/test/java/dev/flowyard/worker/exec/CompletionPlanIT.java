package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.common.execution.ExecutionSql;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The statements of the success path (ADR 0004, "Amendment: statement forms") against the forms they replaced: the same rows,
 * locked in the same order, at a cost that does not follow the size of the run, whatever the table statistics say.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class CompletionPlanIT extends StatementPlans {

    /** LOCK_COMPLETION before the rewrite. */
    private static final String OLD_LOCK = """
            SELECT id FROM task_instance
            WHERE run_id = :runId
              AND (id = :id OR task_key IN (SELECT e.child_key FROM task_edge e
                                            WHERE e.run_id = :runId AND e.parent_key = :taskKey))
            ORDER BY id
            FOR NO KEY UPDATE""";
    /** PROMOTE_CHILDREN before the rewrite. */
    private static final String OLD_PROMOTE = """
            UPDATE task_instance c
            SET state = 'READY', available_at = now(), updated_at = now()
            WHERE c.run_id = :runId AND c.state = 'PENDING'
              AND c.task_key IN (SELECT e.child_key FROM task_edge e
                                 WHERE e.run_id = :runId AND e.parent_key = :taskKey)
              AND NOT EXISTS (SELECT 1 FROM task_edge e
                              JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                              WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                                AND p.state <> 'SUCCEEDED')""";

    /** More than any completion with few neighbours needs, far less than the edges or tasks of a large run. */
    private static final int BUFFER_LIMIT = 120;

    // ---- cost ----

    /** Every case: a task with at most three children in a large run, by custom and by generic plan. */
    private void assertCostsAFewBuffers(String statistics) throws Exception {
        Map<String, Map.Entry<UUID, String>> cases = new TreeMap<>();
        cases.put("leaf of 8,000 tasks", Map.entry(run(8000, "READY", null), "t4000"));
        cases.put("middle of a chain of 8,000", Map.entry(
                run(8000, "PENDING", "SELECT g, g + 1 FROM generate_series(0, 7998) g"), "t4000"));
        cases.put("last of a chain of 8,000", Map.entry(
                run(8000, "PENDING", "SELECT g, g + 1 FROM generate_series(0, 7998) g"), "t7999"));
        cases.put("one of 5,000 co-parents", Map.entry(
                run(5001, "PENDING", "SELECT g, 5000 FROM generate_series(0, 4999) g"), "t2500"));
        cases.put("one of 5,000 parents with 3 children", Map.entry(run(6000, "PENDING",
                "SELECT DISTINCT g, 5000 + (g * 7 + k * 131) % 1000 FROM generate_series(0, 4999) g, "
                        + "generate_series(0, 2) k"), "t2500"));
        if (statistics.equals("fresh")) {
            analyze();
        }
        for (Map.Entry<String, Map.Entry<UUID, String>> c : cases.entrySet()) {
            for (String mode : List.of("custom", "generic")) {
                for (String sql : List.of(ExecutionSql.LOCK_COMPLETION, ExecutionSql.PROMOTE_CHILDREN)) {
                    JsonNode plan = explain(sql, mode, c.getValue().getKey(), c.getValue().getValue());
                    assertThat(buffers(plan)).as("%s statistics, %s, %s plan, %s: %s", statistics, c.getKey(), mode,
                            sql.startsWith("SELECT") ? "lock" : "promote", plan).isLessThan(BUFFER_LIMIT);
                }
            }
        }
    }

    @Test
    void completionCostsAFewBuffersWhenTheStatisticsKnowOnlySmallRuns() throws Exception {
        smallRuns(5000);
        analyze();
        assertCostsAFewBuffers("stale");
        // The condition is real: the statement this replaced reads the run, on the same data and statistics.
        UUID flat = run(8000, "READY", null);
        assertThat(buffers(explain(OLD_LOCK, "generic", flat, "t4000"))).isGreaterThan(BUFFER_LIMIT);
    }

    @Test
    void completionCostsAFewBuffersWithFreshStatistics() throws Exception {
        smallRuns(20000);
        assertCostsAFewBuffers("fresh");
        UUID flat = run(8000, "READY", null);
        assertThat(buffers(explain(OLD_LOCK, "generic", flat, "t4000"))).isGreaterThan(BUFFER_LIMIT);
    }

    @Test
    void completionCostsAFewBuffersWithoutStatistics() throws Exception {
        jdbc.update("DELETE FROM pg_statistic WHERE starelid IN ('task_instance'::regclass, 'task_edge'::regclass)");
        assertCostsAFewBuffers("no");
    }

    /**
     * The defect behind the rewrite of the promotion: with up-to-date statistics of a table of small runs, its generic
     * plan compared the PENDING tasks of the run with one another for each completion (seconds for a chain of 500).
     * The old statement is measured without the settings of V18, as it ran before.
     */
    @Test
    void promotionInAChainDoesNotDependOnItsLength() throws Exception {
        smallRuns(20000);
        UUID chain = run(250, "PENDING", "SELECT g, g + 1 FROM generate_series(0, 248) g");
        analyze();
        assertThat(buffers(explain(ExecutionSql.PROMOTE_CHILDREN, "generic", chain, "t125")))
                .isLessThan(BUFFER_LIMIT);
        jdbc.execute("ALTER TABLE task_edge ALTER COLUMN run_id RESET (n_distinct), "
                + "ALTER COLUMN parent_key RESET (n_distinct), ALTER COLUMN child_key RESET (n_distinct)");
        try {
            analyze();
            assertThat(buffers(explain(OLD_PROMOTE, "generic", chain, "t125"))).isGreaterThan(20_000);
        } finally {
            jdbc.execute("ALTER TABLE task_edge ALTER COLUMN run_id SET (n_distinct = -0.0001), "
                    + "ALTER COLUMN parent_key SET (n_distinct = -0.5), ALTER COLUMN child_key SET (n_distinct = -0.5)");
            analyze();
        }
    }

    /** A wide parent touches each child a fixed number of times, not the run once per child. */
    @Test
    void aWideParentCostsAFixedNumberOfBuffersPerChild() throws Exception {
        smallRuns(5000);
        analyze();
        UUID wide = run(8001, "PENDING", "SELECT 0, g FROM generate_series(1, 2000) g");
        for (String mode : List.of("custom", "generic")) {
            assertThat(buffers(explain(ExecutionSql.LOCK_COMPLETION, mode, wide, "t0"))).as(mode)
                    .isLessThan(2000 * 15);
            assertThat(buffers(explain(ExecutionSql.PROMOTE_CHILDREN, mode, wide, "t0")))
                    .as("every child is updated, its index entries included").isLessThan(2000 * 35);
        }
    }

    // ---- the same rows in the same order ----

    @Test
    void locksTheSameRowsInTheSameOrderAndPromotesTheSameTasksOnRandomGraphs() throws Exception {
        long seed = new Random().nextLong();
        Random random = new Random(seed);
        for (int graph = 0; graph < 60; graph++) {
            int tasks = 2 + random.nextInt(39);
            UUID runId = randomGraph(random, tasks, random.nextDouble() * 0.5);
            if (graph % 20 == 10) {
                analyze();
            }
            try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                for (int i = 0; i < tasks; i++) {
                    String key = "t" + i;
                    String what = "seed " + seed + ", graph " + graph + ", task " + key;
                    UUID id = id(runId, key);
                    Set<UUID> expected = new HashSet<>(jdbc.queryForList("SELECT c.id FROM task_edge e JOIN task_instance c "
                            + "ON c.run_id = e.run_id AND c.task_key = e.child_key WHERE e.run_id = ? AND e.parent_key = ?",
                            UUID.class, runId, key));
                    expected.add(id);
                    List<UUID> now = ids(s, literal(ExecutionSql.LOCK_COMPLETION, runId, id, key));
                    List<UUID> before = ids(s, literal(OLD_LOCK, runId, id, key));
                    c.rollback();
                    assertThat(now).as(what).isEqualTo(before).containsExactlyInAnyOrderElementsOf(expected);

                    // As in the completion: the task has just succeeded in this transaction.
                    String succeeded = "UPDATE task_instance SET state = 'SUCCEEDED' WHERE id = '" + id + "'";
                    s.executeUpdate(succeeded);
                    Set<UUID> promoted = new HashSet<>(ids(s, literal(ExecutionSql.PROMOTE_CHILDREN, runId, id, key)
                            + " RETURNING c.id"));
                    c.rollback();
                    s.executeUpdate(succeeded);
                    Set<UUID> promotedBefore = new HashSet<>(ids(s, literal(OLD_PROMOTE, runId, id, key)
                            + " RETURNING c.id"));
                    c.rollback();
                    assertThat(promoted).as(what).isEqualTo(promotedBefore);
                }
            }
        }
    }

    /**
     * The order in which the rows are locked, not only returned: while another transaction holds one of them, the
     * statement holds every lower id and no higher one. Checked for each row of a set, for the new and the old
     * statement.
     */
    @Test
    void acquiresTheLocksInAscendingIdOrder() throws Exception {
        UUID runId = run(12, "PENDING", "SELECT 5, g FROM generate_series(0, 11) g WHERE g <> 5 AND g % 2 = 1 OR g = 0");
        UUID id = id(runId, "t5");
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (String sql : List.of(ExecutionSql.LOCK_COMPLETION, OLD_LOCK)) {
                // The database's uuid order, read independently: UUID.compareTo orders differently.
                List<UUID> rows = jdbc.queryForList("SELECT id FROM task_instance WHERE run_id = ? AND (id = ? OR task_key "
                        + "IN (SELECT child_key FROM task_edge WHERE run_id = ? AND parent_key = 't5')) ORDER BY id",
                        UUID.class, runId, id, runId);
                assertThat(rows).hasSize(7);
                for (int held = 0; held < rows.size(); held++) {
                    try (Connection holder = dataSource.getConnection(); Statement hs = holder.createStatement();
                            Connection locker = dataSource.getConnection(); Statement ls = locker.createStatement();
                            Connection probe = dataSource.getConnection(); Statement ps = probe.createStatement()) {
                        holder.setAutoCommit(false);
                        locker.setAutoCommit(false);
                        probe.setAutoCommit(false);
                        ids(hs, "SELECT id FROM task_instance WHERE id = '" + rows.get(held) + "' FOR NO KEY UPDATE");
                        int pid = locker.unwrap(org.postgresql.PGConnection.class).getBackendPID();
                        Future<List<UUID>> locked = threads.submit(() -> ids(ls, literal(sql, runId, id, "t5")));
                        awaitLockWait(pid);
                        Set<UUID> free = new HashSet<>(ids(ps, "SELECT id FROM task_instance WHERE run_id = '" + runId
                                + "' FOR NO KEY UPDATE SKIP LOCKED"));
                        probe.rollback();
                        assertThat(free).as("lower ids are locked").doesNotContainAnyElementsOf(rows.subList(0, held + 1));
                        assertThat(free).as("higher ids are not").containsAll(rows.subList(held + 1, rows.size()));
                        // The held row changes state meanwhile: it still belongs to the set.
                        hs.executeUpdate("UPDATE task_instance SET state = 'CANCELLED' WHERE id = '" + rows.get(held) + "'");
                        holder.commit();
                        assertThat(locked.get(20, TimeUnit.SECONDS)).isEqualTo(rows);
                        locker.rollback();
                    }
                }
            }
        } finally {
            threads.shutdownNow();
        }
    }

    /** One locking node, over the sorted ids: the plan property behind the order, in every plan above. */
    @Test
    void thePlanLocksAboveTheSort() throws Exception {
        smallRuns(5000);
        UUID wide = run(3000, "PENDING", "SELECT 0, g FROM generate_series(1, 500) g");
        for (boolean analyzed : new boolean[] {false, true}) {
            if (analyzed) {
                analyze();
            }
            for (String mode : List.of("custom", "generic")) {
                for (String key : List.of("t0", "t7")) {
                    JsonNode plan = explain(ExecutionSql.LOCK_COMPLETION, mode, wide, key);
                    assertThat(plan.path("Node Type").asText()).isEqualTo("LockRows");
                    List<JsonNode> all = new ArrayList<>();
                    collect(plan, all);
                    assertThat(Collections.frequency(all.stream().map(n -> n.path("Node Type").asText()).toList(),
                            "LockRows")).isEqualTo(1);
                    JsonNode below = null;
                    for (JsonNode child : plan.path("Plans")) {
                        if ("Outer".equals(child.path("Parent Relationship").asText())) {
                            below = child;
                        }
                    }
                    assertThat(below).isNotNull();
                    boolean sorted = "Sort".equals(below.path("Node Type").asText())
                            && below.path("Sort Key").toString().matches("\\[\"([a-z_]+\\.)?id\"]");
                    boolean ordered = "Index Scan".equals(below.path("Node Type").asText())
                            && "task_instance_pkey".equals(below.path("Index Name").asText())
                            && "Forward".equals(below.path("Scan Direction").asText());
                    assertThat(sorted || ordered).as(below.toString()).isTrue();
                }
            }
        }
    }
}
