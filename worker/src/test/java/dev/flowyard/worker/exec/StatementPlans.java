package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Plans, rows and lock order of single statements (ADR 0004, "Amendment: statement forms"), in a database of its own,
 * because the statistics are part of each case.
 */
abstract class StatementPlans {

    static HikariDataSource dataSource;
    static JdbcTemplate jdbc;
    static final UUID DEFINITION = UUID.randomUUID();

    final ObjectMapper mapper = new ObjectMapper();

    @BeforeAll
    static void createDatabase() {
        new JdbcTemplate(ExecutionIT.DATA_SOURCE).execute("CREATE DATABASE statement_plans");
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(ExecutionIT.POSTGRES.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/statement_plans$1"));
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
        new JdbcTemplate(ExecutionIT.DATA_SOURCE).execute("DROP DATABASE statement_plans");
    }

    @BeforeEach
    void emptyTables() {
        jdbc.execute("TRUNCATE run, workflow_def CASCADE");
        jdbc.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, 'plans', 1, '{}')",
                DEFINITION);
    }

    // ---- fixtures ----

    /** {@code count} finished runs of two tasks and one edge each: what most tables consist of. */
    void smallRuns(int count) {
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
    UUID run(int tasks, String state, String edges) {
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

    UUID id(UUID runId, String key) {
        return jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = ?", UUID.class,
                runId, key);
    }

    static void analyze() {
        jdbc.execute("ANALYZE task_instance");
        jdbc.execute("ANALYZE task_edge");
    }

    static String literal(String sql, UUID runId, UUID id, String key) {
        return sql.replace(":runId", "'" + runId + "'::uuid").replace(":id", "'" + id + "'::uuid")
                .replace(":taskKey", "'" + key + "'::text");
    }

    static String prepared(String sql) {
        return "PREPARE p(uuid, uuid, text) AS " + sql.replace(":runId", "$1").replace(":id", "$2")
                .replace(":taskKey", "$3");
    }

    /** The plan of one execution, rolled back; {@code mode}: {@code custom} or {@code generic}. */
    JsonNode explain(String sql, String mode, UUID runId, String key) throws Exception {
        UUID id = id(runId, key);
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            try {
                s.execute("SET LOCAL plan_cache_mode = force_" + mode + "_plan");
                s.execute("SET LOCAL session_replication_role = replica");
                // Every statement is prepared with the same three parameters, used or not.
                s.execute(prepared(sql));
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

    static long buffers(JsonNode plan) {
        return plan.path("Shared Hit Blocks").asLong() + plan.path("Shared Read Blocks").asLong();
    }

    static void collect(JsonNode node, List<JsonNode> into) {
        into.add(node);
        node.path("Plans").forEach(child -> collect(child, into));
    }

    /** A random DAG: an edge from a lower to a higher number with probability {@code p}. */
    UUID randomGraph(Random random, int tasks, double p) {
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

    static List<UUID> ids(Statement s, String sql) throws SQLException {
        List<UUID> out = new ArrayList<>();
        try (ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getObject(1, UUID.class));
            }
        }
        return out;
    }

    static void awaitLockWait(int pid) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT coalesce(bool_or(wait_event_type = 'Lock'), false) "
                + "FROM pg_stat_activity WHERE pid = ?", Boolean.class, pid))) {
            assertThat(System.nanoTime()).as("backend %d waits for a row lock", pid).isLessThan(deadline);
            Thread.sleep(5);
        }
    }
}
