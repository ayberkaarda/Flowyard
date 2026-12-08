package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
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
