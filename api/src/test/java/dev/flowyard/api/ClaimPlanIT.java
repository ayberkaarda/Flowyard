package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.common.execution.ExecutionSql;
import java.util.ArrayList;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/** GET /internals/claim-plan: the plan of the claim's row selection, captured without claiming or keeping a lock. */
class ClaimPlanIT extends PostgresIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    @Test
    void planUsesThePartialReadyIndexOnARealisticQueueAndLeavesNothingClaimedOrLocked() throws Exception {
        UUID defId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        jdbc.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, ?, 1, '{}'::jsonb)",
                defId, uniqueName("plan"));
        jdbc.update("INSERT INTO run (id, workflow_def_id, state) VALUES (?, ?, 'RUNNING')", runId, defId);
        try {
            // A history of finished work, a few thousand claimable tasks and some waiting ones.
            jdbc.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state)
                    SELECT ?, 'done-' || g, 'echo', 'SUCCEEDED' FROM generate_series(1, 20000) g""", runId);
            jdbc.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state, available_at)
                    SELECT ?, 'ready-' || g, 'echo', 'READY', now() - g * interval '1 millisecond'
                    FROM generate_series(1, 5000) g""", runId);
            jdbc.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state)
                    SELECT ?, 'pending-' || g, 'echo', 'PENDING' FROM generate_series(1, 2000) g""", runId);
            jdbc.execute("ANALYZE task_instance");
            long readyBefore = jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE state = 'READY'",
                    Long.class);
            long outboxBefore = jdbc.queryForObject("SELECT coalesce(max(id), 0) FROM event_outbox", Long.class);

            ResponseEntity<String> response = get("/internals/claim-plan");
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode body = json(response);
            System.out.println("claim plan: " + body.toPrettyString());

            assertThat(body.path("usesPartialIndex").asBoolean()).isTrue();
            assertThat(body.path("partialIndexes")).extracting(JsonNode::asText).contains("ix_task_instance_ready");
            assertThat(body.path("indexesUsed")).extracting(JsonNode::asText).contains("ix_task_instance_ready");
            assertThat(body.path("readyCount").asLong()).isEqualTo(readyBefore).isGreaterThanOrEqualTo(5000);
            assertThat(body.path("query").asText()).contains("FOR UPDATE SKIP LOCKED").contains("LIMIT 1");
            JsonNode plan = body.path("plan");
            assertThat(plan.path("Plan").path("Node Type").asText()).isEqualTo("Limit");
            assertThat(plan.has("Execution Time")).isTrue();
            assertThat(plan.path("Planning").has("Shared Hit Blocks")).isTrue();
            assertThat(body.path("executionTimeMs").asDouble()).isPositive();
            // ANALYZE really executed the locking selection: one row went through LockRows.
            JsonNode lockRows = plan.path("Plan").path("Plans").path(0);
            assertThat(lockRows.path("Node Type").asText()).isEqualTo("LockRows");
            assertThat(lockRows.path("Actual Rows").asInt()).isEqualTo(1);

            // Nothing was claimed: every task is where it was, and no event was written.
            assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE state = 'READY'", Long.class))
                    .isEqualTo(readyBefore);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ? AND "
                    + "(worker_id IS NOT NULL OR lease_token IS NOT NULL OR attempt <> 0)", Long.class, runId))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT coalesce(max(id), 0) FROM event_outbox", Long.class))
                    .isEqualTo(outboxBefore);
            // Nothing stays locked: the oldest READY row (the one the selection locked) can be locked at once.
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                try (Statement s = c.createStatement()) {
                    s.execute("SET LOCAL lock_timeout = '100ms'");
                    try (ResultSet rs = s.executeQuery("SELECT id FROM task_instance WHERE state = 'READY' "
                            + "ORDER BY available_at LIMIT 50 FOR UPDATE NOWAIT")) {
                        int rows = 0;
                        while (rs.next()) {
                            rows++;
                        }
                        assertThat(rows).isEqualTo(50);
                    }
                } finally {
                    c.rollback();
                }
            }
            // No transaction of the API is left open (the capture was rolled back, not leaked).
            List<Map<String, Object>> open = jdbc.queryForList("""
                    SELECT pid, state FROM pg_stat_activity
                    WHERE datname = current_database() AND pid <> pg_backend_pid()
                      AND state LIKE 'idle in transaction%'""");
            assertThat(open).isEmpty();
        } finally {
            jdbc.update("DELETE FROM run WHERE id = ?", runId);
            jdbc.update("DELETE FROM workflow_def WHERE id = ?", defId);
            jdbc.execute("ANALYZE task_instance");
        }
    }

    /** The fair claim's selection as a prepared statement: workerId, limit, slack, maxTenants, startKey. */
    private static final String FAIR_PREPARED = ExecutionSql.CLAIM_FAIR_CANDIDATES
            .replace(":workerId", "$1").replace(":limit", "$2").replace(":slack", "$3")
            .replace(":maxTenants", "$4").replace(":startKey", "$5");

    /**
     * {@code EXPLAIN (ANALYZE, BUFFERS)} of the generic plan of the fair selection with {@code :limit} = 8 and the
     * worker's default slack (16) and walk (32 tenants), in a transaction that is rolled back.
     */
    private JsonNode explainFair(DataSource ds, int limit) throws Exception {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                // The settings of the function the worker calls (V16): a generic plan without sorts.
                s.execute("SET LOCAL plan_cache_mode = force_generic_plan");
                s.execute("SET LOCAL enable_sort = off");
                s.execute("SET LOCAL jit = off");
                s.execute("PREPARE fair_sel(text, int, int, int, text) AS " + FAIR_PREPARED);
                try (ResultSet rs = s.executeQuery("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE fair_sel("
                        + "'plan-worker', " + limit + ", 16, 32, '')")) {
                    rs.next();
                    return mapper.readTree(rs.getString(1)).path(0);
                } finally {
                    s.execute("DEALLOCATE fair_sel");
                }
            } finally {
                c.rollback();
            }
        }
    }

    private static void nodes(JsonNode node, List<JsonNode> out) {
        if (node == null || !node.isObject()) {
            return;
        }
        out.add(node);
        for (JsonNode child : node.path("Plans")) {
            nodes(child, out);
        }
    }

    private static boolean scansTaskInstance(JsonNode node) {
        List<JsonNode> all = new ArrayList<>();
        nodes(node, all);
        return all.stream().anyMatch(n -> "task_instance".equals(n.path("Relation Name").asText())
                && !n.path("Node Type").asText().contains("Index"));
    }

    private static long buffers(JsonNode root) {
        JsonNode plan = root.path("Plan");
        return plan.path("Shared Hit Blocks").asLong() + plan.path("Shared Read Blocks").asLong();
    }

    private void assertFairShape(JsonNode root, boolean oneTenant) {
        List<JsonNode> all = new ArrayList<>();
        nodes(root.path("Plan"), all);
        String text = root.toString();
        assertThat(all).noneMatch(n -> n.path("Node Type").asText().equals("Seq Scan")
                && "task_instance".equals(n.path("Relation Name").asText()));
        assertThat(all).as("no hash built over task_instance")
                .noneMatch(n -> n.path("Node Type").asText().equals("Hash") && scansTaskInstance(n));
        assertThat(all).anyMatch(n -> "ix_task_instance_ready_fair".equals(n.path("Index Name").asText())
                && n.path("Index Cond").asText().contains("ROW(") && n.path("Index Cond").asText()
                .contains("available_at"));
        assertThat(all).anyMatch(n -> "ix_task_instance_ready_fair".equals(n.path("Index Name").asText())
                && n.path("Index Cond").asText().contains("ROW(") && !n.path("Index Cond").asText()
                .contains("available_at"));
        assertThat(text).contains("= ANY");
        assertThat(all).anyMatch(n -> n.path("Node Type").asText().equals("LockRows"));
        // The running counts: a Result with a One-Time Filter on the count of open tenants; its outer child (the
        // aggregate over the RUNNING rows) is never executed with one open tenant.
        JsonNode filtered = all.stream().filter(n -> n.path("One-Time Filter").asText().endsWith("> 1)"))
                .findFirst().orElseThrow();
        boolean runningScanned = false;
        for (JsonNode child : filtered.path("Plans")) {
            if ("Outer".equals(child.path("Parent Relationship").asText())) {
                runningScanned = child.path("Actual Loops").asLong() > 0;
            }
        }
        assertThat(runningScanned).as("running counts read").isEqualTo(!oneTenant);
    }

    @Test
    void fairPlanKeepsItsShapeAndABoundedCostOverALargeBacklog() throws Exception {
        // A database of its own: the shared one holds READY rows of other tests (other tenants).
        try (dev.flowyard.api.leader.TestDatabases.Db db = dev.flowyard.api.leader.TestDatabases.create()) {
            JdbcTemplate own = db.jdbc();
            UUID defId = UUID.randomUUID();
            UUID runId = UUID.randomUUID();
            own.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, 'fairplan', 1, "
                    + "'{}'::jsonb)", defId);
            own.update("INSERT INTO run (id, workflow_def_id, state, tenant, priority) VALUES (?, ?, 'RUNNING', "
                    + "'fp-big', 5)", runId, defId);
            own.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority)
                    SELECT ?, 'done-' || g, 'echo', 'SUCCEEDED', 'fp-big', 5 FROM generate_series(1, 300000) g""",
                    runId);
            own.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at)
                    SELECT ?, 'r-' || g, 'echo', 'READY', 'fp-big', CASE WHEN g % 10 = 0 THEN 9 ELSE 5 END,
                           now() - g * interval '1 millisecond'
                    FROM generate_series(1, 1000) g""", runId);
            own.execute("VACUUM ANALYZE task_instance");
            JsonNode small = explainFair(db.dataSource(), 8);
            assertFairShape(small, true);

            own.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at)
                    SELECT ?, 'r-' || g, 'echo', 'READY', 'fp-big', CASE WHEN g % 10 = 0 THEN 9 ELSE 5 END,
                           now() - g * interval '1 millisecond'
                    FROM generate_series(1001, 100000) g""", runId);
            own.execute("VACUUM ANALYZE task_instance");
            JsonNode big = explainFair(db.dataSource(), 8);
            System.out.println("fair claim plan, 100,000 READY: " + big.toPrettyString());
            assertFairShape(big, true);
            assertThat(buffers(big)).as("buffers with 100,000 READY against %d with 1,000", buffers(small))
                    .isLessThanOrEqualTo(2 * buffers(small) + 100);

            // 64 tenants and running tasks: the running counts are read and the plan keeps its shape.
            own.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at)
                    SELECT ?, 'm-' || g, 'echo', 'READY', 'fp-t' || lpad(g::text, 2, '0'), 5, now() - interval '1 s'
                    FROM generate_series(1, 63) g""", runId);
            own.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, worker_id,
                                               lease_token, lease_until, attempt)
                    SELECT ?, 'run-' || g, 'echo', 'RUNNING', 'fp-big', 5, 'w', gen_random_uuid(),
                           now() + interval '1 hour', 1 FROM generate_series(1, 30) g""", runId);
            own.execute("ANALYZE task_instance");
            assertFairShape(explainFair(db.dataSource(), 8), false);
        }
    }

    @Test
    void theClaimPlanEndpointExplainsTheFairClaimAndCountsTheLanesWalked() {
        UUID defId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        jdbc.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, ?, 1, '{}'::jsonb)",
                defId, uniqueName("lanes"));
        jdbc.update("INSERT INTO run (id, workflow_def_id, state, tenant, priority) VALUES (?, ?, 'RUNNING', "
                + "'lanes-00', 5)", runId, defId);
        try {
            jdbc.update("""
                    INSERT INTO task_instance (run_id, task_key, handler, state, tenant, priority, available_at)
                    SELECT ?, 'm-' || g, 'echo', 'READY', 'lanes-' || lpad(g::text, 2, '0'), 5,
                           now() - interval '1 s'
                    FROM generate_series(1, 70) g""", runId);
            JsonNode endpoint = json(get("/internals/claim-plan?policy=fair"));
            assertThat(endpoint.path("policy").asText()).isEqualTo("fair");
            // The walk stops after 32 tenants, the default cap (one lane of the 33rd is read to see it).
            assertThat(endpoint.path("lanesWalked").asLong()).isBetween(32L, 200L);
            assertThat(endpoint.path("indexesUsed")).extracting(JsonNode::asText)
                    .contains("ix_task_instance_ready_fair");
            assertThat(endpoint.path("query").asText()).contains("FOR UPDATE OF t SKIP LOCKED");
            assertThat(json(get("/internals/claim-plan")).path("policy").asText()).isEqualTo("fifo");
            assertThat(get("/internals/claim-plan?policy=other").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        } finally {
            jdbc.update("DELETE FROM run WHERE id = ?", runId);
            jdbc.update("DELETE FROM workflow_def WHERE id = ?", defId);
        }
    }

    @Test
    void claimPlanAndChaosNeedTheOperatorToken() {
        for (String path : List.of("/internals/claim-plan", "/chaos")) {
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth("wrong-token-wrong-token-wrong");
            ResponseEntity<String> response = http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers),
                    String.class);
            assertThat(response.getStatusCode()).as(path).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        for (String path : List.of("/chaos/workers/w1/kill", "/chaos/database/stall?seconds=5")) {
            HttpHeaders headers = new HttpHeaders();
            headers.setBearerAuth("wrong-token-wrong-token-wrong");
            ResponseEntity<String> response = http.exchange(path, HttpMethod.POST, new HttpEntity<>(headers),
                    String.class);
            assertThat(response.getStatusCode()).as(path).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    @Test
    void chaosIsOffByDefaultEvenForAWorkerThatReportsItself() {
        // A worker started with chaos on reports itself, although the API has chaos off: still no action.
        jdbc.update("INSERT INTO chaos_worker (worker_id, incarnation, last_seen) VALUES ('w1', gen_random_uuid(), "
                + "now()) ON CONFLICT (worker_id) DO UPDATE SET last_seen = now()");
        try {
            JsonNode status = json(get("/chaos"));
            assertThat(status.path("enabled").asBoolean()).isFalse();
            assertThat(status.path("stallInProgress").asBoolean()).isFalse();
            assertThat(status.path("workers")).isEmpty();
            assertThat(postJson("/chaos/workers/w1/kill", "").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(postJson("/chaos/database/stall?seconds=5", "").getStatusCode())
                    .isEqualTo(HttpStatus.NOT_FOUND);
            // Every chaos route is 404 before anything else is checked: verb, parameters, ids.
            for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.PUT, HttpMethod.DELETE, HttpMethod.POST)) {
                for (String path : List.of("/chaos/workers/w1/kill", "/chaos/database/stall?seconds=abc",
                        "/chaos/database/stall?seconds=99", "/chaos/workers/" + "x".repeat(300) + "/kill",
                        "/chaos/anything")) {
                    ResponseEntity<String> response = http.exchange(path, method, HttpEntity.EMPTY, String.class);
                    assertThat(response.getStatusCode()).as(method + " " + path).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(json(response).path("type").asText()).isEqualTo("urn:flowyard:problem:not-found");
                }
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_event", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_command", Long.class)).isZero();
        } finally {
            jdbc.update("DELETE FROM chaos_worker WHERE worker_id = 'w1'");
        }
    }
}
