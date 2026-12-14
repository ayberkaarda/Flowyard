package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.common.execution.ExecutionSql;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The statements of the failure path, the requeue and the sweep (ADR 0004, "Amendment: statement forms") against the
 * forms they replaced: the same rows in the same order with the same effects, at a cost that follows the tasks reached
 * and neither the run nor the number of levels, whatever the table statistics say. UPSTREAM_FAILED_RUN and PROMOTE_RUN,
 * which look for the tasks themselves, also read the open tasks of the run, once.
 */
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class FailurePlanIT extends StatementPlans {

    private static final String OLD_WALK = """
            WITH RECURSIVE descendants(task_key) AS (
                SELECT e.child_key FROM task_edge e WHERE e.run_id = :runId AND e.parent_key = :taskKey
                UNION
                SELECT e.child_key FROM task_edge e JOIN descendants d ON e.parent_key = d.task_key
                WHERE e.run_id = :runId)
            """;
    /** LOCK_TASK_AND_DESCENDANTS before the rewrite. */
    private static final String OLD_LOCK = OLD_WALK + """
            SELECT id FROM task_instance
            WHERE run_id = :runId AND (id = :id OR task_key IN (SELECT task_key FROM descendants))
            ORDER BY id
            FOR NO KEY UPDATE""";
    /** MARK_DESCENDANTS_UPSTREAM_FAILED before the rewrite. */
    private static final String OLD_MARK = OLD_WALK + """
            UPDATE task_instance t
            SET state = 'UPSTREAM_FAILED', updated_at = now()
            WHERE t.run_id = :runId AND t.state IN ('PENDING', 'READY')
              AND t.task_key IN (SELECT task_key FROM descendants)""";
    /** RESET_UPSTREAM_FAILED_DESCENDANTS before the rewrite. */
    private static final String OLD_RESET = OLD_WALK + """
            UPDATE task_instance t
            SET state = 'PENDING', updated_at = now()
            WHERE t.run_id = :runId AND t.state = 'UPSTREAM_FAILED'
              AND t.task_key IN (SELECT task_key FROM descendants)""";
    /** UPSTREAM_FAILED_RUN before the rewrite: one level of the graph per execution, repeated until it changed nothing. */
    private static final String OLD_BLOCK = """
            UPDATE task_instance c
            SET state = 'UPSTREAM_FAILED', updated_at = now()
            WHERE c.run_id = :runId AND c.state IN ('PENDING', 'READY')
              AND EXISTS (SELECT 1 FROM task_edge e
                          JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                          WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                            AND p.state IN ('DEAD', 'UPSTREAM_FAILED'))""";

    /** PROMOTE_RUN before the rewrite. */
    private static final String OLD_PROMOTE = """
            UPDATE task_instance c
            SET state = 'READY', available_at = now(), updated_at = now()
            WHERE c.run_id = :runId AND c.state = 'PENDING'
              AND EXISTS (SELECT 1 FROM task_edge e WHERE e.run_id = c.run_id AND e.child_key = c.task_key)
              AND NOT EXISTS (SELECT 1 FROM task_edge e
                              JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                              WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                                AND p.state <> 'SUCCEEDED')""";

    /** Buffers besides those of the tasks reached. */
    private static final int BASE = 60;
    /** Per task reached: one probe of the edges, one lookup of the id, one of the row. */
    private static final int READ = 20;
    /** Per task changed: the row version and its index entries on top. */
    private static final int CHANGE = 60;

    private static final String CHAIN = "SELECT g, g + 1 FROM generate_series(0, 3998) g";
    private static final String LAYERS = "SELECT (a - 1) * 50 + (b + k) % 50, a * 50 + b FROM generate_series(1, 19) a, "
            + "generate_series(0, 49) b, unnest(ARRAY[0, 7, 19]) k";

    private static void state(UUID runId, String key, String state) {
        jdbc.update("UPDATE task_instance SET state = ? WHERE run_id = ? AND task_key = ?", state, runId, key);
    }

    // ---- cost ----

    /** A run of so many tasks, the task that fails or is requeued, and how many tasks it reaches, itself included. */
    private record Case(UUID runId, int tasks, String key, int reached) {
    }

    private Map<String, Case> cases(String others) {
        Map<String, Case> cases = new LinkedHashMap<>();
        cases.put("leaf of 8,000 tasks", new Case(run(8000, others, null), 8000, "t4000", 1));
        cases.put("root of a chain of 4,000", new Case(run(4000, others, CHAIN), 4000, "t0", 4000));
        cases.put("end of a chain of 4,000", new Case(run(4000, others, CHAIN), 4000, "t3990", 10));
        cases.put("one of 5,000 co-parents", new Case(run(5001, others, "SELECT g, 5000 FROM generate_series(0, 4999) g"),
                5001, "t2500", 2));
        cases.put("parent of 2,000", new Case(run(8000, others, "SELECT 0, g FROM generate_series(1, 2000) g"), 8000,
                "t0", 2001));
        cases.put("a source of 1,000 tasks in layers", new Case(run(1000, others, LAYERS), 1000, "t7", 951));
        return cases;
    }

    private void assertCostFollowsTheTasksReached(String statistics, Runnable prepare) throws Exception {
        Map<String, Case> open = cases("PENDING");
        // One more case each for the promotion: the sweep of a run whose first task has succeeded.
        Case chain = new Case(run(4000, "PENDING", CHAIN), 4000, "t0", 4000);
        Case layers = new Case(run(1000, "PENDING", LAYERS), 1000, "t0", 1000);
        state(chain.runId(), "t0", "SUCCEEDED");
        state(layers.runId(), "t0", "SUCCEEDED");
        Map<String, Case> blocked = cases("UPSTREAM_FAILED");
        open.values().forEach(c -> state(c.runId(), c.key(), "DEAD"));
        blocked.values().forEach(c -> state(c.runId(), c.key(), "READY"));
        prepare.run();
        for (String mode : List.of("custom", "generic")) {
            for (Map.Entry<String, Case> e : open.entrySet()) {
                String what = statistics + ", " + mode + " plan, " + e.getKey();
                Case c = e.getValue();
                assertCost(what, ExecutionSql.LOCK_TASK_AND_DESCENDANTS, mode, c, BASE + (long) c.reached() * READ, 0);
                assertCost(what, ExecutionSql.MARK_DESCENDANTS_UPSTREAM_FAILED, mode, c,
                        BASE + (long) c.reached() * CHANGE, 0);
            }
            for (Case c : List.of(chain, layers)) {
                assertCost(statistics + ", " + mode + " plan, promotion in a run of " + c.tasks(), ExecutionSql.PROMOTE_RUN,
                        mode, c, BASE + (long) c.tasks() * READ, c.tasks());
            }
            for (Map.Entry<String, Case> e : blocked.entrySet()) {
                Case c = e.getValue();
                assertCost(statistics + ", " + mode + " plan, " + e.getKey(),
                        ExecutionSql.RESET_UPSTREAM_FAILED_DESCENDANTS, mode, c, BASE + (long) c.reached() * CHANGE, 0);
            }
            for (String name : List.of("root of a chain of 4,000", "a source of 1,000 tasks in layers", "parent of 2,000")) {
                Case c = open.get(name);
                assertCost(statistics + ", " + mode + " plan, every level below " + name,
                        ExecutionSql.UPSTREAM_FAILED_RUN, mode, c, BASE + (long) c.reached() * CHANGE, c.tasks());
            }
        }
    }

    /** {@code read}: rows the statement may read and not use, besides a few per task reached. */
    private void assertCost(String what, String sql, String mode, Case c, long limit, int read) throws Exception {
        JsonNode plan = explain(sql, mode, c.runId(), c.key());
        assertThat(buffers(plan)).as("%s: %s%n%s", what, sql, plan).isLessThan(limit);
        // From this estimate on PostgreSQL compiles the query first (jit_above_cost), which takes 100 ms and more.
        assertThat(plan.path("Total Cost").asDouble()).as("%s: estimated cost%n%s", what, plan).isLessThan(100_000);
        // Buffers do not show everything: a join of two lists in memory compares rows without reading a page.
        List<JsonNode> nodes = new ArrayList<>();
        collect(plan, nodes);
        for (JsonNode node : nodes) {
            assertThat((node.path("Rows Removed by Join Filter").asLong() + node.path("Rows Removed by Filter").asLong())
                    * node.path("Actual Loops").asLong()).as("%s: rows read and thrown away, %s", what, node)
                    .isLessThan(BASE + 2L * c.reached() + read);
        }
    }

    @Test
    void costFollowsTheTasksReachedWithFreshStatistics() throws Exception {
        smallRuns(20000);
        assertCostFollowsTheTasksReached("fresh statistics", FailurePlanIT::analyze);
    }

    @Test
    void costFollowsTheTasksReachedWhenTheStatisticsKnowOnlySmallRuns() throws Exception {
        smallRuns(5000);
        analyze();
        assertCostFollowsTheTasksReached("stale statistics", () -> { });
    }

    @Test
    void costFollowsTheTasksReachedWithoutStatistics() throws Exception {
        smallRuns(5000);
        assertCostFollowsTheTasksReached("no statistics", FailurePlanIT::forgetStatistics);
    }

    private static void forgetStatistics() {
        jdbc.update("DELETE FROM pg_statistic WHERE starelid IN ('task_instance'::regclass, 'task_edge'::regclass)");
    }

    /**
     * The defect behind the rewrite, with V18 in place and the statistics of a table of small runs: the old forms read
     * the edges of a chain, or compare its tasks with one another, once per level.
     */
    @Test
    void theOldFormsFailTheSameBounds() throws Exception {
        smallRuns(5000);
        analyze();
        UUID flat = run(8000, "PENDING", null);
        assertThat(buffers(explain(OLD_LOCK, "generic", flat, "t4000"))).isGreaterThan(BASE + READ);
        UUID chain = run(4000, "PENDING", CHAIN);
        state(chain, "t0", "DEAD");
        long limit = BASE + 4000L * CHANGE;
        assertThat(buffers(explain(OLD_LOCK, "custom", chain, "t0"))).isGreaterThan(limit);
        assertThat(buffers(explain(OLD_MARK, "custom", chain, "t0"))).isGreaterThan(limit);
        UUID blocked = run(4000, "UPSTREAM_FAILED", CHAIN);
        state(blocked, "t0", "READY");
        assertThat(buffers(explain(OLD_RESET, "custom", blocked, "t0"))).isGreaterThan(limit);
        // One level per execution, so a chain took as many executions as it has tasks.
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            for (int level = 0; level < 5; level++) {
                assertThat(s.executeUpdate(literal(OLD_BLOCK, chain, null, null))).isEqualTo(1);
            }
            c.rollback();
            assertThat(s.executeUpdate(literal(ExecutionSql.UPSTREAM_FAILED_RUN, chain, null, null))).isEqualTo(3999);
            assertThat(s.executeUpdate(literal(ExecutionSql.UPSTREAM_FAILED_RUN, chain, null, null))).isZero();
            c.rollback();
        }
    }

    // ---- the same rows, effects, history and events ----

    /** What a statement did: the rows as they are now, and the events and history entries it wrote. */
    private record Effect(List<String> tasks, List<String> events, List<String> history) {
    }

    private static List<String> strings(Statement s, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    /** Every column but the clock's: whether a timestamp is set, not its value. */
    private static Effect effect(Statement s, UUID runId) throws SQLException {
        return new Effect(
                strings(s, "SELECT (to_jsonb(t) - 'updated_at' - 'finished_at' - 'available_at' || jsonb_build_object("
                        + "'finished', t.finished_at IS NOT NULL, 'touched', t.updated_at = now(), 'available', "
                        + "t.available_at = now()))::text FROM task_instance t "
                        + "WHERE run_id = '" + runId + "' ORDER BY id"),
                strings(s, "SELECT (payload::jsonb - 'ts' - 'availableAt' || jsonb_build_object('available', "
                        + "payload::jsonb ->> 'availableAt' IS NOT NULL))::text FROM event_outbox "
                        + "WHERE xid = pg_current_xact_id() ORDER BY 1"),
                strings(s, "SELECT (to_jsonb(h) - 'id' - 'xid' - 'ts' - 't_available_at' || jsonb_build_object("
                        + "'available', h.t_available_at = now()))::text FROM run_history_inbox h "
                        + "WHERE xid = pg_current_xact_id() ORDER BY 1"));
    }

    private Effect effectOf(Connection c, Statement s, UUID runId, String before, String sql, boolean repeat)
            throws SQLException {
        try {
            s.execute("SELECT set_config('flowyard.history_cause', 'REQUEUE', true)");
            if (before != null) {
                s.executeUpdate(before);
            }
            while (s.executeUpdate(sql) > 0 && repeat) {
                // The next level of the graph.
            }
            return effect(s, runId);
        } finally {
            c.rollback();
        }
    }

    /** Random graphs, then the shapes a random graph rarely has: diamonds in a row, fan-out with a join, layers. */
    private List<UUID> graphs(Random random) {
        List<UUID> runs = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            runs.add(randomGraph(random, 2 + random.nextInt(29), random.nextDouble() * 0.5));
        }
        String diamonds = "SELECT g * 3 + a, g * 3 + b FROM generate_series(0, 9) g, "
                + "(VALUES (0, 1), (0, 2), (1, 3), (2, 3)) v (a, b)";
        String fanOut = "SELECT 0, g FROM generate_series(1, 28) g UNION ALL SELECT g, 29 FROM generate_series(1, 28) g "
                + "UNION ALL SELECT 29, 30";
        String layers = "SELECT (a - 1) * 5 + (b + k) % 5, a * 5 + b FROM generate_series(1, 5) a, "
                + "generate_series(0, 4) b, unnest(ARRAY[0, 2]) k";
        for (String edges : List.of(diamonds, fanOut, layers)) {
            for (String others : List.of("PENDING", "UPSTREAM_FAILED")) {
                UUID runId = run(31, others, edges);
                state(runId, "t0", "DEAD");
                runs.add(runId);
                UUID mixed = run(31, others, edges);
                for (int i = 0; i < 8; i++) {
                    state(mixed, "t" + random.nextInt(31), List.of("DEAD", "SUCCEEDED", "RUNNING", "CANCELLED", "READY")
                            .get(random.nextInt(5)));
                }
                runs.add(mixed);
            }
        }
        return runs;
    }

    @Test
    void locksMarksAndResetsTheSameTasksWithTheSameHistoryAndEvents() throws Exception {
        long seed = new Random().nextLong();
        List<UUID> runs = graphs(new Random(seed));
        int changed = 0;
        for (int graph = 0; graph < runs.size(); graph++) {
            UUID runId = runs.get(graph);
            if (graph % 20 == 10) {
                analyze();
            }
            int tasks = jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ?", Integer.class, runId);
            try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                for (int i = 0; i < tasks; i++) {
                    String key = "t" + i;
                    UUID id = id(runId, key);
                    String what = "seed " + seed + ", graph " + graph + ", task " + key;
                    List<UUID> now = ids(s, literal(ExecutionSql.LOCK_TASK_AND_DESCENDANTS, runId, id, key));
                    c.rollback();
                    assertThat(now).as(what).isEqualTo(ids(s, literal(OLD_LOCK, runId, id, key))).contains(id);
                    c.rollback();
                    // As in the transactions that issue them: the task itself has just become DEAD, or READY again.
                    String dead = "UPDATE task_instance SET state = 'DEAD', error = 'boom' WHERE id = '" + id + "'";
                    Effect marked = effectOf(c, s, runId, dead,
                            literal(ExecutionSql.MARK_DESCENDANTS_UPSTREAM_FAILED, runId, id, key), false);
                    assertThat(marked).as(what).isEqualTo(
                            effectOf(c, s, runId, dead, literal(OLD_MARK, runId, id, key), false));
                    String ready = "UPDATE task_instance SET state = 'READY' WHERE id = '" + id + "'";
                    Effect reset = effectOf(c, s, runId, ready,
                            literal(ExecutionSql.RESET_UPSTREAM_FAILED_DESCENDANTS, runId, id, key), false);
                    assertThat(reset).as(what).isEqualTo(
                            effectOf(c, s, runId, ready, literal(OLD_RESET, runId, id, key), false));
                    changed += marked.history().size() + reset.history().size();
                }
            }
        }
        assertThat(changed).as("history entries compared").isGreaterThan(1000);
    }

    @Test
    void blocksInOneExecutionWhatTheOldFormBlockedLevelByLevel() throws Exception {
        long seed = new Random().nextLong();
        List<UUID> runs = graphs(new Random(seed));
        int changed = 0;
        for (int graph = 0; graph < runs.size(); graph++) {
            UUID runId = runs.get(graph);
            String what = "seed " + seed + ", graph " + graph;
            try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                Effect now = effectOf(c, s, runId, null, literal(ExecutionSql.UPSTREAM_FAILED_RUN, runId, null, null), false);
                Effect before = effectOf(c, s, runId, null, literal(OLD_BLOCK, runId, null, null), true);
                assertThat(now).as(what).isEqualTo(before);
                changed += now.history().size();
            }
        }
        assertThat(changed).as("history entries compared").isGreaterThan(50);
    }

    @Test
    void promotesTheSameTasksOfARun() throws Exception {
        long seed = new Random().nextLong();
        List<UUID> runs = graphs(new Random(seed));
        int changed = 0;
        for (int graph = 0; graph < runs.size(); graph++) {
            UUID runId = runs.get(graph);
            try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
                c.setAutoCommit(false);
                // Most parents succeed, so that a good part of the tasks can be promoted.
                String parents = "UPDATE task_instance SET state = 'SUCCEEDED' WHERE run_id = '" + runId
                        + "' AND substr(task_key, 2)::int % 4 <> 0";
                String rest = "UPDATE task_instance SET state = 'PENDING' WHERE run_id = '" + runId
                        + "' AND substr(task_key, 2)::int % 3 = 0";
                Effect now = effectOf(c, s, runId, parents + "; " + rest, literal(ExecutionSql.PROMOTE_RUN, runId, null,
                        null), false);
                Effect before = effectOf(c, s, runId, parents + "; " + rest, literal(OLD_PROMOTE, runId, null, null),
                        false);
                assertThat(now).as("seed %d, graph %d", seed, graph).isEqualTo(before);
                changed += (int) now.tasks().stream().filter(t -> t.contains("\"READY\"")).count();
            }
        }
        assertThat(changed).as("tasks promoted").isGreaterThan(50);
    }

    // ---- lock order ----

    /**
     * While another transaction holds one row of the set, the statement holds every lower id and no higher one. The
     * expected rows come from an independent query in the database's uuid order.
     */
    @Test
    void acquiresTheLocksInAscendingIdOrder() throws Exception {
        // t5 and below it two diamonds in a row and a tail; the other tasks are not its descendants.
        UUID runId = run(16, "PENDING", "VALUES (5, 1), (5, 2), (1, 3), (2, 3), (3, 4), (3, 6), (4, 7), (6, 7), (7, 8), "
                + "(0, 5), (0, 9), (9, 10), (10, 3)");
        List<UUID> rows = jdbc.queryForList("SELECT id FROM task_instance WHERE run_id = ? AND task_key IN ('t5', 't1', "
                + "'t2', 't3', 't4', 't6', 't7', 't8') ORDER BY id", UUID.class, runId);
        assertThat(rows).hasSize(8);
        UUID id = id(runId, "t5");
        ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (String sql : List.of(ExecutionSql.LOCK_TASK_AND_DESCENDANTS, OLD_LOCK)) {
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
}
