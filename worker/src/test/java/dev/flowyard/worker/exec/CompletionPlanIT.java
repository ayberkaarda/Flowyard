package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.flowyard.common.execution.ExecutionSql;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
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
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The statements of the success path (ADR 0004, "Amendment: statement forms") against the forms they replaced: the same rows,
 * locked in the same order, at a cost that does not follow the size of the run, whatever the table statistics say.
 * Uses a database of its own, because the statistics are part of each case.
 */
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class CompletionPlanIT {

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

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static final UUID DEFINITION = UUID.randomUUID();

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeAll
    static void createDatabase() {
        new JdbcTemplate(ExecutionIT.DATA_SOURCE).execute("CREATE DATABASE completion_plan");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(ExecutionIT.POSTGRES.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/completion_plan$1"));
        config.setUsername(ExecutionIT.POSTGRES.getUsername());
        config.setPassword(ExecutionIT.POSTGRES.getPassword());
        config.setMaximumPoolSize(6);
        // A bad plan must fail the test, not hang it.
        config.setConnectionInitSql("SET statement_timeout = '60s'");
        dataSource = new HikariDataSource(config);
        Flyway.configure().dataSource(dataSource)
                .locations("filesystem:" + System.getProperty("flowyard.migrations")).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        // Statistics change only where a test says so.
        jdbc.execute("ALTER TABLE task_instance SET (autovacuum_enabled = false)");
        jdbc.execute("ALTER TABLE task_edge SET (autovacuum_enabled = false)");
    }

    @AfterAll
    static void dropDatabase() {
        dataSource.close();
        new JdbcTemplate(ExecutionIT.DATA_SOURCE).execute("DROP DATABASE completion_plan");
    }

    @BeforeEach
    void emptyTables() {
        jdbc.execute("TRUNCATE run, workflow_def CASCADE");
        jdbc.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, 'plans', 1, '{}')",
                DEFINITION);
    }

    // ---- fixtures ----

    /** {@code count} finished runs of two tasks and one edge each: what most tables consist of. */
    private void smallRuns(int count) {
        jdbc.update("""
                WITH r AS (INSERT INTO run (id, workflow_def_id, state, tenant, priority)
                           SELECT gen_random_uuid(), ?, 'SUCCEEDED', 't', 5 FROM generate_series(1, ?) RETURNING id),
                     t AS (INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority)
                           SELECT r.id, k, 'echo', 'SUCCEEDED', 't', 5 FROM r, (VALUES ('t0'), ('t1')) v (k)
                           RETURNING run_id)
                INSERT INTO task_edge (run_id, parent_key, child_key) SELECT DISTINCT run_id, 't0', 't1' FROM t""",
                DEFINITION, count);
    }

    /**
     * A run of tasks {@code t0..} in the given state with the edges a query of {@code (parent, child)} numbers
     * yields.
     */
    private UUID run(int tasks, String state, String edges) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO run (id, workflow_def_id, state, tenant, priority) VALUES (?, ?, 'RUNNING', 't', 5)",
                id, DEFINITION);
        jdbc.update("""
                INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority)
                SELECT ?, 't' || g, 'echo', ?, 't', 5 FROM generate_series(0, ?) g""", id, state, tasks - 1);
        if (edges != null) {
            jdbc.update("INSERT INTO task_edge (run_id, parent_key, child_key) SELECT ?, 't' || p, 't' || c FROM ("
                    + edges + ") e (p, c)", id);
        }
        return id;
    }

    private UUID id(UUID runId, String key) {
        return jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = ?", UUID.class,
                runId, key);
    }

    private static void analyze() {
        jdbc.execute("ANALYZE task_instance");
        jdbc.execute("ANALYZE task_edge");
    }

    private static String literal(String sql, UUID runId, UUID id, String key) {
        return sql.replace(":runId", "'" + runId + "'::uuid").replace(":id", "'" + id + "'::uuid")
                .replace(":taskKey", "'" + key + "'::text");
    }

    private static String prepared(String sql) {
        return "PREPARE p(uuid, uuid, text) AS " + sql.replace(":runId", "$1").replace(":id", "$2")
                .replace(":taskKey", "$3");
    }

    /** The plan of one execution, rolled back; {@code mode}: {@code custom} or {@code generic}. */
    private JsonNode explain(String sql, String mode, UUID runId, String key) throws Exception {
        UUID id = id(runId, key);
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            try {
                s.execute("SET LOCAL plan_cache_mode = force_" + mode + "_plan");
                s.execute("SET LOCAL session_replication_role = replica");
                // Every statement takes the same three parameters, used or not.
                s.execute(prepared(sql.contains(":id") ? sql : sql + " AND CAST(:id AS uuid) IS NOT NULL"));
                try (ResultSet rs = s.executeQuery("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE p('" + runId + "', '"
                        + id + "', '" + key + "')")) {
                    rs.next();
                    return mapper.readTree(rs.getString(1)).path(0).path("Plan");
                }
            } finally {
                c.rollback();
                s.execute("DEALLOCATE ALL");
                c.commit();
            }
        }
    }

    private static long buffers(JsonNode plan) {
        return plan.path("Shared Hit Blocks").asLong() + plan.path("Shared Read Blocks").asLong();
    }

    private static void collect(JsonNode node, List<JsonNode> into) {
        into.add(node);
        node.path("Plans").forEach(child -> collect(child, into));
    }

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

    /** A random DAG: an edge from a lower to a higher number with probability {@code p}. */
    private UUID randomGraph(Random random, int tasks, double p) {
        UUID runId = run(tasks, "PENDING", null);
        List<Object[]> edges = new ArrayList<>();
        for (int a = 0; a < tasks; a++) {
            for (int b = a + 1; b < tasks; b++) {
                if (random.nextDouble() < p) {
                    edges.add(new Object[] {runId, "t" + a, "t" + b});
                }
            }
        }
        jdbc.batchUpdate("INSERT INTO task_edge (run_id, parent_key, child_key) VALUES (?, ?, ?)", edges);
        String[] states = {"PENDING", "PENDING", "READY", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "DEAD",
            "UPSTREAM_FAILED", "CANCELLED"};
        List<Object[]> updates = new ArrayList<>();
        for (int i = 0; i < tasks; i++) {
            updates.add(new Object[] {states[random.nextInt(states.length)], runId, "t" + i});
        }
        jdbc.batchUpdate("UPDATE task_instance SET state = ? WHERE run_id = ? AND task_key = ?", updates);
        return runId;
    }

    private static List<UUID> ids(Statement s, String sql) throws SQLException {
        List<UUID> out = new ArrayList<>();
        try (ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getObject(1, UUID.class));
            }
        }
        return out;
    }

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

    private static void awaitLockWait(int pid) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT coalesce(bool_or(wait_event_type = 'Lock'), false) "
                + "FROM pg_stat_activity WHERE pid = ?", Boolean.class, pid))) {
            assertThat(System.nanoTime()).as("backend %d waits for a row lock", pid).isLessThan(deadline);
            Thread.sleep(5);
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
