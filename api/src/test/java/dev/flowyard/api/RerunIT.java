package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.rerun.RerunService;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.worker.exec.ClaimedTask;
import dev.flowyard.worker.exec.TaskStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Re-run from a node over HTTP (ADR 0009, tests 18 to 22): plans, eligibility, limits, idempotency, origin and
 * authentication. Tasks are driven with the worker's own store, leased directly (no claim loop), so tasks of other
 * tests in the shared database are never touched.
 */
class RerunIT extends PostgresIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private RerunService reruns;

    @LocalServerPort
    private int port;

    @AfterEach
    void clearHooks() {
        reruns.setHooks(RerunService.Hooks.NONE);
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private void register(String name, String tasks) {
        assertThat(postJson("/workflows", "{\"name\": \"" + name + "\", \"tasks\": [" + tasks + "]}")
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    private UUID start(String name) {
        ResponseEntity<String> created = postJson("/workflows/" + name + "/runs", "{\"params\": {\"p\": 1}}");
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(json(created).path("id").asText());
    }

    private TaskStore store() {
        JdbcClient client = JdbcClient.create(dataSource);
        return new TaskStore(client, new TransactionTemplate(new DataSourceTransactionManager(dataSource)));
    }

    /** Leases the READY task {@code key} like a claim would. */
    private ClaimedTask lease(UUID runId, String key) {
        Map<String, Object> row = JdbcClient.create(dataSource).sql("""
                        UPDATE task_instance
                        SET state = 'RUNNING', attempt = attempt + 1, lease_token = gen_random_uuid(),
                            lease_until = now() + interval '5 minutes', worker_id = 'rerun-test', updated_at = now()
                        WHERE run_id = :runId AND task_key = :key AND state = 'READY'
                        RETURNING id, task_key, handler, attempt, max_attempts, lease_token, idempotency_key,
                                  fan_out::text AS fan_out, fan_in::text AS fan_in""")
                .param("runId", runId).param("key", key).query().singleRow();
        return new ClaimedTask((UUID) row.get("id"), runId, key, (String) row.get("handler"),
                ((Number) row.get("attempt")).intValue(), ((Number) row.get("max_attempts")).intValue(),
                (UUID) row.get("lease_token"), (String) row.get("idempotency_key"), null, null, 60_000, 0, 0, null,
                (String) row.get("fan_out"), (String) row.get("fan_in"));
    }

    private void succeed(UUID runId, String key, String output) {
        assertThat(FanOutSupport.complete(dataSource, runId, key, output)).isTrue();
    }

    /** One failed attempt (the definitions use maxAttempts 1, so the task goes DEAD). */
    private void fail(UUID runId, String key) {
        store().fail(lease(runId, key), FailureKind.HANDLER_ERROR, "boom");
    }

    private String runState(UUID runId) {
        return jdbc.queryForObject("SELECT state FROM run WHERE id = ?", String.class, runId);
    }

    private String taskState(UUID runId, String key) {
        return jdbc.queryForObject("SELECT state FROM task_instance WHERE run_id = ? AND task_key = ?", String.class,
                runId, key);
    }

    private UUID taskId(UUID runId, String key) {
        return jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = ?", UUID.class,
                runId, key);
    }

    private ResponseEntity<String> rerun(UUID source, String body, String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        return http.postForEntity("/runs/" + source + "/rerun", new HttpEntity<>(body, headers), String.class);
    }

    private JsonNode preview(UUID source, String fromTask) {
        ResponseEntity<String> response = get("/runs/" + source + "/rerun-preview?fromTask=" + fromTask);
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
        return json(response);
    }

    /** All rows of a run with what a re-run must keep or copy, keyed by task key. */
    private Map<String, Map<String, Object>> rows(UUID runId) {
        Map<String, Map<String, Object>> rows = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("""
                SELECT task_key, id, state, attempt, worker_id, input::text AS input, output::text AS output,
                       copied_from_task_id, lease_token, updated_at
                FROM task_instance WHERE run_id = ?""", runId)) {
            rows.put((String) row.get("task_key"), row);
        }
        return rows;
    }

    private Map<String, String> plans(JsonNode preview) {
        Map<String, String> plans = new HashMap<>();
        preview.path("tasks").forEach(t -> plans.put(t.path("key").asText(), t.path("plan").asText()));
        return plans;
    }

    /**
     * The common checks of test 18: one plan per source row, preview counts = inserted rows = stored counts =
     * response, copied input/output byte-equal, copied rows never claimed, the source unchanged. Returns the new run.
     */
    private UUID rerunAndCheck(UUID source, String fromTask, Map<String, String> expectedPlans) {
        JsonNode preview = preview(source, fromTask);
        assertThat(preview.path("allowed").asBoolean()).as(preview.toString()).isTrue();
        Map<String, String> plans = plans(preview);
        assertThat(plans).isEqualTo(expectedPlans);
        Map<String, Map<String, Object>> before = rows(source);
        assertThat(plans.keySet()).isEqualTo(before.keySet());
        long sum = 0;
        for (String plan : List.of("COPY", "RERUN", "RUN", "DROP")) {
            sum += preview.path("counts").path(plan).asLong();
        }
        assertThat(sum).isEqualTo(before.size());

        ResponseEntity<String> created = rerun(source, "{\"fromTask\": \"" + fromTask + "\"}", null);
        assertThat(created.getStatusCode()).as(created.getBody()).isEqualTo(HttpStatus.CREATED);
        JsonNode body = json(created);
        assertThat(body.path("duplicate").asBoolean()).isFalse();
        UUID runId = UUID.fromString(body.path("run").path("id").asText());
        assertThat(created.getHeaders().getLocation()).isEqualTo(URI.create("/runs/" + runId));
        JsonNode counts = body.path("rerun");
        assertThat(counts.path("copied").asLong()).isEqualTo(preview.path("counts").path("COPY").asLong());
        assertThat(counts.path("rerun").asLong()).isEqualTo(preview.path("counts").path("RERUN").asLong());
        assertThat(counts.path("run").asLong()).isEqualTo(preview.path("counts").path("RUN").asLong());
        assertThat(counts.path("dropped").asLong()).isEqualTo(preview.path("counts").path("DROP").asLong());
        Map<String, Object> stored = jdbc.queryForMap("SELECT copied_count, rerun_count, run_count, dropped_count, "
                + "source_run_id, from_task_key FROM run_rerun WHERE run_id = ?", runId);
        assertThat(((Number) stored.get("copied_count")).longValue()).isEqualTo(counts.path("copied").asLong());
        assertThat(((Number) stored.get("rerun_count")).longValue()).isEqualTo(counts.path("rerun").asLong());
        assertThat(((Number) stored.get("run_count")).longValue()).isEqualTo(counts.path("run").asLong());
        assertThat(((Number) stored.get("dropped_count")).longValue()).isEqualTo(counts.path("dropped").asLong());

        Map<String, Map<String, Object>> created2 = rows(runId);
        long copies = plans.values().stream().filter("COPY"::equals).count();
        long notDropped = plans.values().stream().filter(p -> !p.equals("DROP")).count();
        assertThat((long) created2.size()).isEqualTo(notDropped);
        for (Map.Entry<String, String> plan : plans.entrySet()) {
            Map<String, Object> row = created2.get(plan.getKey());
            Map<String, Object> src = before.get(plan.getKey());
            String initial = null;
            for (JsonNode t : preview.path("tasks")) {
                if (t.path("key").asText().equals(plan.getKey())) {
                    initial = t.path("initialState").isNull() ? null : t.path("initialState").asText();
                }
            }
            switch (plan.getValue()) {
                case "DROP" -> assertThat(row).isNull();
                case "COPY" -> {
                    assertThat(row.get("state")).isEqualTo("SUCCEEDED");
                    assertThat(row.get("input")).isEqualTo(src.get("input"));
                    assertThat(row.get("output")).isEqualTo(src.get("output"));
                    assertThat(row.get("copied_from_task_id")).isEqualTo(src.get("id"));
                    assertThat(((Number) row.get("attempt")).intValue()).isZero();
                    assertThat(row.get("worker_id")).isNull();
                    assertThat(row.get("lease_token")).isNull();
                }
                default -> {
                    assertThat(row.get("state")).isEqualTo(initial);
                    assertThat(row.get("copied_from_task_id")).isNull();
                    assertThat(row.get("output")).isNull();
                }
            }
        }
        assertThat(copies).isEqualTo(counts.path("copied").asLong());
        // The source is unchanged.
        assertThat(rows(source)).isEqualTo(before);
        // GET /runs/{id} shows the copies and the origin.
        JsonNode run = json(get("/runs/" + runId));
        for (JsonNode t : run.path("tasks")) {
            if ("COPY".equals(plans.get(t.path("key").asText()))) {
                assertThat(t.path("copiedFrom").path("runId").asText()).isEqualTo(source.toString());
                assertThat(t.path("copiedFrom").path("taskId").asText())
                        .isEqualTo(before.get(t.path("key").asText()).get("id").toString());
            } else {
                assertThat(t.path("copiedFrom").isNull()).isTrue();
            }
        }
        assertThat(run.path("rerun").path("sourceRunId").asText()).isEqualTo(source.toString());
        assertThat(run.path("rerun").path("fromTaskKey").asText()).isEqualTo(fromTask);
        return runId;
    }

    /** Completes every READY task of the run (with the given outputs, default {}) until none is left. */
    private void drive(UUID runId, Map<String, String> outputs) {
        for (int round = 0; round < 50; round++) {
            List<String> ready = jdbc.queryForList("SELECT task_key FROM task_instance WHERE run_id = ? "
                    + "AND state = 'READY' ORDER BY task_key", String.class, runId);
            if (ready.isEmpty()) {
                return;
            }
            for (String key : ready) {
                succeed(runId, key, outputs.getOrDefault(key, "{}"));
            }
        }
    }

    private void assertCopiesNeverClaimed(UUID runId) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ? "
                + "AND copied_from_task_id IS NOT NULL AND (attempt <> 0 OR worker_id IS NOT NULL "
                + "OR state <> 'SUCCEEDED')", Long.class, runId)).isZero();
    }

    // ---- test 18: plans --------------------------------------------------------------------------------------

    @Test
    void linearChainFromTheMiddle() {
        String name = uniqueName("rerun-chain");
        register(name, """
                {"key": "a", "handler": "echo", "input": {"x": 1}},
                {"key": "b", "handler": "echo", "dependsOn": ["a"]},
                {"key": "c", "handler": "echo", "dependsOn": ["b"]}""");
        UUID source = start(name);
        succeed(source, "a", "{\"out\": 1.50, \"s\": \"a\"}");
        succeed(source, "b", "{}");
        succeed(source, "c", "{}");
        assertThat(runState(source)).isEqualTo("SUCCEEDED");

        UUID runId = rerunAndCheck(source, "b", Map.of("a", "COPY", "b", "RERUN", "c", "RERUN"));
        assertThat(taskState(runId, "b")).isEqualTo("READY");
        assertThat(taskState(runId, "c")).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT output::text FROM task_instance WHERE run_id = ? AND task_key = 'a'",
                String.class, runId)).isEqualTo("{\"s\": \"a\", \"out\": 1.50}");
        drive(runId, Map.of());
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
        assertCopiesNeverClaimed(runId);
        // Params are the source's (no override).
        assertThat(jdbc.queryForObject("SELECT params::text FROM run WHERE id = ?", String.class, runId))
                .isEqualTo("{\"p\": 1}");
    }

    @Test
    void diamondFromOneBranch() {
        String name = uniqueName("rerun-diamond");
        register(name, """
                {"key": "a", "handler": "echo"},
                {"key": "b", "handler": "echo", "dependsOn": ["a"]},
                {"key": "c", "handler": "echo", "dependsOn": ["a"]},
                {"key": "d", "handler": "echo", "dependsOn": ["b", "c"]}""");
        UUID source = start(name);
        drive(source, Map.of());
        assertThat(runState(source)).isEqualTo("SUCCEEDED");
        UUID runId = rerunAndCheck(source, "b", Map.of("a", "COPY", "b", "RERUN", "c", "COPY", "d", "RERUN"));
        drive(runId, Map.of());
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
        assertCopiesNeverClaimed(runId);
    }

    @Test
    void anUnrelatedFailedBranchRunsAgain() {
        String name = uniqueName("rerun-unrelated");
        register(name, """
                {"key": "a", "handler": "echo"},
                {"key": "b", "handler": "echo", "dependsOn": ["a"]},
                {"key": "x", "handler": "echo", "maxAttempts": 1},
                {"key": "y", "handler": "echo", "dependsOn": ["x"]}""");
        UUID source = start(name);
        succeed(source, "a", "{}");
        succeed(source, "b", "{}");
        fail(source, "x");
        assertThat(runState(source)).isEqualTo("FAILED");
        assertThat(taskState(source, "y")).isEqualTo("UPSTREAM_FAILED");
        UUID runId = rerunAndCheck(source, "b", Map.of("a", "COPY", "b", "RERUN", "x", "RUN", "y", "RUN"));
        assertThat(taskState(runId, "x")).isEqualTo("READY");
        assertThat(taskState(runId, "y")).isEqualTo("PENDING");
        drive(runId, Map.of());
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void deadAndCancelledAncestorsRunBeforeTheSelectedTask() {
        String name = uniqueName("rerun-ancestors");
        register(name, """
                {"key": "d1", "handler": "echo"},
                {"key": "c1", "handler": "echo"},
                {"key": "x", "handler": "echo", "dependsOn": ["d1", "c1"]}""");
        UUID source = start(name);
        // A fixture state no single path produces: one DEAD and one CANCELLED parent.
        jdbc.update("UPDATE task_instance SET state = 'DEAD', attempt = 1 WHERE run_id = ? AND task_key = 'd1'",
                source);
        jdbc.update("UPDATE task_instance SET state = 'CANCELLED' WHERE run_id = ? AND task_key = 'c1'", source);
        jdbc.update("UPDATE task_instance SET state = 'UPSTREAM_FAILED' WHERE run_id = ? AND task_key = 'x'",
                source);
        jdbc.update("UPDATE run SET state = 'FAILED', finished_at = now() WHERE id = ?", source);
        UUID runId = rerunAndCheck(source, "x", Map.of("d1", "RUN", "c1", "RUN", "x", "RERUN"));
        assertThat(taskState(runId, "d1")).isEqualTo("READY");
        assertThat(taskState(runId, "c1")).isEqualTo("READY");
        assertThat(taskState(runId, "x")).isEqualTo("PENDING");
        succeed(runId, "d1", "{}");
        assertThat(taskState(runId, "x")).isEqualTo("PENDING");
        succeed(runId, "c1", "{}");
        assertThat(taskState(runId, "x")).isEqualTo("READY");
        drive(runId, Map.of());
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    private static final String FAN_OUT = """
            {"key": "list", "handler": "echo"},
            {"key": "resize", "handler": "echo", "fanOut": {"from": "list", "path": "$.items"}, "maxAttempts": 1},
            {"key": "collect", "handler": "collect", "dependsOn": ["resize"]}""";

    @Test
    void fromAFanOutSourceTheChildrenAreDroppedAndMaterialisedAgain() {
        String name = uniqueName("rerun-fan-source");
        register(name, FAN_OUT);
        UUID source = start(name);
        drive(source, Map.of("list", "{\"items\": [1, 2]}"));
        assertThat(runState(source)).isEqualTo("SUCCEEDED");
        UUID runId = rerunAndCheck(source, "list", Map.of("list", "RERUN", "resize[0]", "DROP", "resize[1]", "DROP",
                "collect", "RERUN"));
        assertThat(taskState(runId, "list")).isEqualTo("READY");
        assertThat(taskState(runId, "collect")).isEqualTo("PENDING");
        drive(runId, Map.of("list", "{\"items\": [7, 8, 9]}"));
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ? AND fan_out_key = 'resize'",
                Long.class, runId)).isEqualTo(3);
        // Recorded as a fan-out expansion in the new run's history, not as part of its creation.
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM (SELECT kind, run_id FROM run_history_inbox UNION ALL
                                      SELECT kind, run_id FROM run_history) h
                WHERE h.run_id = ? AND h.kind = 'FAN_OUT_EXPANDED'""", Long.class, runId)).isEqualTo(1);
    }

    @Test
    void fromAJoinTheSourceAndChildrenAreCopied() {
        String name = uniqueName("rerun-fan-join");
        register(name, FAN_OUT);
        UUID source = start(name);
        drive(source, Map.of("list", "{\"items\": [1, 2]}"));
        UUID runId = rerunAndCheck(source, "collect", Map.of("list", "COPY", "resize[0]", "COPY",
                "resize[1]", "COPY", "collect", "RERUN"));
        assertThat(taskState(runId, "collect")).isEqualTo("READY");
        drive(runId, Map.of());
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
        assertCopiesNeverClaimed(runId);
        // The copied source keeps its expansion: no FAN_OUT_EXPANDED in the new run.
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM (SELECT kind, run_id FROM run_history_inbox UNION ALL
                                      SELECT kind, run_id FROM run_history) h
                WHERE h.run_id = ? AND h.kind = 'FAN_OUT_EXPANDED'""", Long.class, runId)).isZero();
    }

    @Test
    void fromOneChildWithADeadSiblingTheSiblingIsRecreatedOnce() {
        String name = uniqueName("rerun-fan-child");
        register(name, FAN_OUT);
        UUID source = start(name);
        succeed(source, "list", "{\"items\": [1, 2, 3]}");
        succeed(source, "resize[0]", "{\"r\": 0}");
        succeed(source, "resize[2]", "{\"r\": 2}");
        fail(source, "resize[1]");
        assertThat(runState(source)).isEqualTo("FAILED");
        UUID runId = rerunAndCheck(source, "resize[0]", Map.of("list", "COPY", "resize[0]", "RERUN",
                "resize[1]", "RUN", "resize[2]", "COPY", "collect", "RERUN"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_instance WHERE run_id = ? AND task_key = 'resize[1]'",
                Long.class, runId)).isEqualTo(1);
        assertThat(taskState(runId, "resize[0]")).isEqualTo("READY");
        assertThat(taskState(runId, "resize[1]")).isEqualTo("READY");
        assertThat(taskState(runId, "collect")).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT fan_out_index FROM task_instance WHERE run_id = ? "
                + "AND task_key = 'resize[1]'", Integer.class, runId)).isEqualTo(1);
        drive(runId, Map.of());
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void fromARootEverythingRunsAgain() {
        String name = uniqueName("rerun-root");
        register(name, """
                {"key": "a", "handler": "echo"},
                {"key": "b", "handler": "echo", "dependsOn": ["a"]}""");
        UUID source = start(name);
        drive(source, Map.of());
        UUID runId = rerunAndCheck(source, "a", Map.of("a", "RERUN", "b", "RERUN"));
        drive(runId, Map.of());
        assertThat(runState(runId)).isEqualTo("SUCCEEDED");
    }

    // ---- test 19: eligibility --------------------------------------------------------------------------------

    @Test
    void aRunningSourceIsRefused() {
        String name = uniqueName("rerun-running");
        register(name, """
                {"key": "a", "handler": "echo"}""");
        UUID source = start(name);
        JsonNode preview = preview(source, "a");
        assertThat(preview.path("allowed").asBoolean()).isFalse();
        assertThat(preview.path("reason").asText()).isEqualTo(RerunService.NOT_AT_REST);
        ResponseEntity<String> refused = rerun(source, "{\"fromTask\": \"a\"}", null);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(refused).path("detail").asText()).isEqualTo(RerunService.NOT_AT_REST);
    }

    @Test
    void aFailedSourceWithARunningSiblingIsRefusedUntilTheSiblingEnds() {
        String name = uniqueName("rerun-sibling");
        register(name, """
                {"key": "x", "handler": "echo", "maxAttempts": 1},
                {"key": "y", "handler": "echo"}""");
        UUID source = start(name);
        ClaimedTask y = lease(source, "y");
        fail(source, "x");
        assertThat(runState(source)).isEqualTo("FAILED");
        assertThat(rerun(source, "{\"fromTask\": \"x\"}", null).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(preview(source, "x").path("allowed").asBoolean()).isFalse();

        assertThat(store().succeed(y, "{\"y\": true}")).isTrue();
        ResponseEntity<String> created = rerun(source, "{\"fromTask\": \"x\"}", null);
        assertThat(created.getStatusCode()).as(created.getBody()).isEqualTo(HttpStatus.CREATED);
        UUID runId = UUID.fromString(json(created).path("run").path("id").asText());
        assertThat(taskState(runId, "y")).isEqualTo("SUCCEEDED");
        // The sibling is not executed twice: copied in the new run, one attempt in the source.
        assertThat(jdbc.queryForObject("SELECT attempt FROM task_instance WHERE run_id = ? AND task_key = 'y'",
                Integer.class, source)).isEqualTo(1);
        assertCopiesNeverClaimed(runId);
    }

    @Test
    void aRequeuedSourceIsLiveUntilItRestsAgain() {
        String name = uniqueName("rerun-requeued");
        register(name, """
                {"key": "x1", "handler": "echo", "maxAttempts": 1},
                {"key": "x2", "handler": "echo", "maxAttempts": 1}""");
        UUID source = start(name);
        fail(source, "x1");
        fail(source, "x2");
        assertThat(runState(source)).isEqualTo("FAILED");
        assertThat(postJson("/dlq/" + taskId(source, "x1") + "/requeue", "").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(runState(source)).isEqualTo("FAILED");
        assertThat(taskState(source, "x1")).isEqualTo("READY");
        assertThat(rerun(source, "{\"fromTask\": \"x2\"}", null).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        fail(source, "x1");
        assertThat(rerun(source, "{\"fromTask\": \"x2\"}", null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void aRequeueWaitsForTheRerunTransactionAndTheRerunWaitsForTheRequeue() throws Exception {
        String name = uniqueName("rerun-locks");
        register(name, """
                {"key": "x", "handler": "echo", "maxAttempts": 1}""");
        UUID source = start(name);
        fail(source, "x");
        UUID x = taskId(source, "x");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Order 1: the re-run's share lock is held; the requeue waits for it.
            try (Connection held = dataSource.getConnection()) {
                held.setAutoCommit(false);
                held.createStatement().execute("SELECT id FROM run WHERE id = '" + source + "' FOR SHARE");
                Future<ResponseEntity<String>> requeue = pool.submit(() -> postJson("/dlq/" + x + "/requeue", ""));
                Thread.sleep(700);
                assertThat(requeue.isDone()).isFalse();
                held.commit();
                assertThat(requeue.get(10, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
            }
            fail(source, "x");
            assertThat(runState(source)).isEqualTo("FAILED");
            // Order 2: a requeue holds the run lock; the re-run waits for it (within its lock timeout).
            try (Connection held = dataSource.getConnection()) {
                held.setAutoCommit(false);
                held.createStatement().execute("SELECT id FROM run WHERE id = '" + source + "' FOR NO KEY UPDATE");
                Future<ResponseEntity<String>> created = pool.submit(() -> rerun(source, "{\"fromTask\": \"x\"}",
                        null));
                Thread.sleep(700);
                assertThat(created.isDone()).isFalse();
                held.commit();
                assertThat(created.get(10, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.CREATED);
            }
            // Held past the lock timeout (2 s): 503 with Retry-After.
            try (Connection held = dataSource.getConnection()) {
                held.setAutoCommit(false);
                held.createStatement().execute("SELECT id FROM run WHERE id = '" + source + "' FOR NO KEY UPDATE");
                ResponseEntity<String> busy = rerun(source, "{\"fromTask\": \"x\"}", null);
                held.rollback();
                assertThat(busy.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(busy.getHeaders().getFirst("Retry-After")).isEqualTo("1");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- test 20: limits -------------------------------------------------------------------------------------

    /**
     * A source whose copied expansion is larger than today's {@code max-fan-out-items} (1000), written directly as if
     * created under a higher limit, and a second fan-out (source {@code collect}) that can still expand.
     */
    private UUID bigSource(String name, int children) {
        register(name, """
                {"key": "list", "handler": "echo"},
                {"key": "resize", "handler": "echo", "fanOut": {"from": "list", "path": "$.items"}},
                {"key": "collect", "handler": "collect", "dependsOn": ["resize"], "maxAttempts": 1},
                {"key": "more", "handler": "echo", "fanOut": {"from": "collect", "path": "$.items", "maxItems": 500}},
                {"key": "final", "handler": "collect", "dependsOn": ["more"]}""");
        UUID source = start(name);
        UUID list = taskId(source, "list");
        jdbc.update("UPDATE task_instance SET state = 'SUCCEEDED', attempt = 1, output = '{}', "
                + "fan_out_expanded_at = now() WHERE id = ?", list);
        jdbc.update("""
                INSERT INTO task_instance (run_id, task_key, handler, state, attempt, input, output, fan_out_key,
                                           fan_out_index)
                SELECT ?, 'resize[' || g || ']', 'echo', 'SUCCEEDED', 1, '{}', '{}', 'resize', g
                FROM generate_series(0, ? - 1) g""", source, children);
        jdbc.update("""
                INSERT INTO task_edge (run_id, parent_key, child_key)
                SELECT ?, 'list', 'resize[' || g || ']' FROM generate_series(0, ? - 1) g
                UNION ALL SELECT ?, 'resize[' || g || ']', 'collect' FROM generate_series(0, ? - 1) g""",
                source, children, source, children);
        jdbc.update("UPDATE task_instance SET state = 'DEAD', attempt = 1 WHERE run_id = ? AND task_key = 'collect'",
                source);
        jdbc.update("UPDATE task_instance SET state = 'UPSTREAM_FAILED' WHERE run_id = ? AND task_key = 'final'",
                source);
        jdbc.update("UPDATE run SET state = 'FAILED', finished_at = now() WHERE id = ?", source);
        return source;
    }

    @Test
    void aCopiedExpansionCountsAtItsRealSizeAndAFutureOneAtTodaysLimit() {
        UUID source = bigSource(uniqueName("rerun-limits"), 1200);
        JsonNode preview = preview(source, "collect");
        assertThat(preview.path("allowed").asBoolean()).as(preview.toString()).isTrue();
        // list + 1200 copied children + collect + final, plus 500 future children of "more".
        assertThat(preview.path("size").path("tasks").asLong()).isEqualTo(1 + 1200 + 1 + 1 + 500);
        long edges = jdbc.queryForObject("SELECT count(*) FROM task_edge WHERE run_id = ?", Long.class, source);
        // Every source edge is among created rows; each future child adds collect -> child and child -> final.
        assertThat(preview.path("size").path("edges").asLong()).isEqualTo(edges + 500 * 2);
        assertThat(preview.path("size").path("maxRunTasks").asInt()).isEqualTo(10000);
        ResponseEntity<String> created = rerun(source, "{\"fromTask\": \"collect\"}", null);
        assertThat(created.getStatusCode()).as(created.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(json(created).path("rerun").path("copied").asInt()).isEqualTo(1201);
    }

    @Test
    void aRerunAboveMaxRunTasksIsRefusedWithTheSameNumbersInPreviewAndPost() {
        UUID source = bigSource(uniqueName("rerun-too-big"), 9600);
        JsonNode preview = preview(source, "collect");
        assertThat(preview.path("allowed").asBoolean()).isFalse();
        String expected = "can have up to " + (1 + 9600 + 1 + 1 + 500) + " tasks; the limit (max-run-tasks) is 10000";
        assertThat(preview.path("reason").asText()).contains(expected);
        assertThat(preview.path("counts").path("COPY").asInt()).isEqualTo(9601);
        ResponseEntity<String> refused = rerun(source, "{\"fromTask\": \"collect\"}", null);
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(refused).path("detail").asText()).isEqualTo(preview.path("reason").asText());
    }

    // ---- test 21: idempotency --------------------------------------------------------------------------------

    /** A source at rest with a succeeded root {@code a} and a dead root {@code x} (so it can be requeued). */
    private UUID restingSource(String prefix) {
        String name = uniqueName(prefix);
        register(name, """
                {"key": "a", "handler": "echo"},
                {"key": "x", "handler": "echo", "maxAttempts": 1}""");
        UUID source = start(name);
        succeed(source, "a", "{}");
        fail(source, "x");
        assertThat(runState(source)).isEqualTo("FAILED");
        return source;
    }

    @Test
    void theSameKeyAndBodyAnswerTheFirstRunAlsoAfterTheSourceWasRequeued() {
        UUID source = restingSource("rerun-idem");
        ResponseEntity<String> first = rerun(source, "{\"fromTask\": \"x\", \"params\": {\"p\": 2}}", "key-1");
        assertThat(first.getStatusCode()).as(first.getBody()).isEqualTo(HttpStatus.CREATED);
        String runId = json(first).path("run").path("id").asText();
        ResponseEntity<String> again = rerun(source, "{\"fromTask\": \"x\", \"params\": {\"p\": 2}}", "key-1");
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(again).path("duplicate").asBoolean()).isTrue();
        assertThat(json(again).path("run").path("id").asText()).isEqualTo(runId);
        assertThat(again.getHeaders().getLocation()).isEqualTo(URI.create("/runs/" + runId));
        assertThat(jdbc.queryForObject("SELECT params::text FROM run WHERE id = ?::uuid", String.class, runId))
                .isEqualTo("{\"p\": 2}");

        assertThat(rerun(source, "{\"fromTask\": \"a\", \"params\": {\"p\": 2}}", "key-1").getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThat(rerun(source, "{\"fromTask\": \"x\", \"params\": {\"p\": 3}}", "key-1").getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        assertThat(postJson("/dlq/" + taskId(source, "x") + "/requeue", "").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        ResponseEntity<String> afterRequeue = rerun(source, "{\"fromTask\": \"x\", \"params\": {\"p\": 2}}", "key-1");
        assertThat(afterRequeue.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(afterRequeue).path("run").path("id").asText()).isEqualTo(runId);
    }

    @Test
    void twentyConcurrentRequestsWithOneKeyCreateOneRun() throws Exception {
        UUID source = restingSource("rerun-concurrent");
        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    return rerun(source, "{\"fromTask\": \"x\"}", "same");
                }));
            }
            go.countDown();
            int created = 0;
            int duplicates = 0;
            java.util.Set<String> runs = new java.util.HashSet<>();
            for (Future<ResponseEntity<String>> f : futures) {
                ResponseEntity<String> response = f.get(60, TimeUnit.SECONDS);
                if (response.getStatusCode() == HttpStatus.CREATED) {
                    created++;
                } else {
                    assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
                    duplicates++;
                }
                runs.add(json(response).path("run").path("id").asText());
            }
            assertThat(created).isEqualTo(1);
            assertThat(duplicates).isEqualTo(19);
            assertThat(runs).hasSize(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM run_rerun WHERE source_run_id = ?", Long.class,
                    source)).isEqualTo(1);

            CountDownLatch go2 = new CountDownLatch(1);
            Future<ResponseEntity<String>> one = pool.submit(() -> {
                go2.await();
                return rerun(source, "{\"fromTask\": \"x\", \"params\": {\"v\": 1}}", "pair");
            });
            Future<ResponseEntity<String>> two = pool.submit(() -> {
                go2.await();
                return rerun(source, "{\"fromTask\": \"x\", \"params\": {\"v\": 2}}", "pair");
            });
            go2.countDown();
            List<HttpStatus> statuses = new ArrayList<>(List.of(
                    (HttpStatus) one.get(60, TimeUnit.SECONDS).getStatusCode(),
                    (HttpStatus) two.get(60, TimeUnit.SECONDS).getStatusCode()));
            assertThat(statuses).containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.CONFLICT);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The three-way interleaving: the retry's first lookup misses, the winner commits, the source is requeued (so it
     * is live), then the retry takes the lock: its second lookup answers the winner's run.
     */
    @Test
    void aRetryThatMissedTheKeyBeforeTheWinnerCommittedIsADuplicateEvenAfterARequeue() throws Exception {
        UUID source = restingSource("rerun-three-way");
        CountDownLatch retryMissed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        reruns.setHooks(new RerunService.Hooks() {
            @Override
            public void afterFirstLookup(UUID sourceRunId, String key) {
                if (sourceRunId.equals(source) && first.compareAndSet(true, false)) {
                    retryMissed.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
        CompletableFuture<ResponseEntity<String>> retry = CompletableFuture.supplyAsync(
                () -> rerun(source, "{\"fromTask\": \"x\"}", "three-way"));
        assertThat(retryMissed.await(30, TimeUnit.SECONDS)).isTrue();
        ResponseEntity<String> winner = rerun(source, "{\"fromTask\": \"x\"}", "three-way");
        assertThat(winner.getStatusCode()).as(winner.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(postJson("/dlq/" + taskId(source, "x") + "/requeue", "").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(taskState(source, "x")).isEqualTo("READY");
        release.countDown();
        ResponseEntity<String> answer = retry.get(30, TimeUnit.SECONDS);
        assertThat(answer.getStatusCode()).as(answer.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(json(answer).path("duplicate").asBoolean()).isTrue();
        assertThat(json(answer).path("run").path("id").asText())
                .isEqualTo(json(winner).path("run").path("id").asText());
    }

    @Test
    void theHashIsTheStoredJsonbValue() {
        UUID source = restingSource("rerun-hash");
        assertThat(rerun(source, "{\"fromTask\": \"x\", \"params\": {\"a\": 1, \"b\": 2}}", "order")
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(rerun(source, "{\"params\": {\"b\": 2, \"a\": 1}, \"fromTask\": \"x\"}", "order")
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rerun(source, "{\"fromTask\": \"x\"}", "empty").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(rerun(source, "{\"fromTask\": \"x\", \"params\": null}", "empty").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rerun(source, "{\"fromTask\": \"x\", \"params\": {}}", "empty").getStatusCode())
                .isEqualTo(HttpStatus.OK);
        // 1 and 1.0 are different requests.
        assertThat(rerun(source, "{\"fromTask\": \"x\", \"params\": {\"n\": 1}}", "scale").getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(rerun(source, "{\"fromTask\": \"x\", \"params\": {\"n\": 1.0}}", "scale").getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        // Adjacent large integers are different requests, and each run stores the number it was asked for.
        ResponseEntity<String> low = rerun(source, "{\"fromTask\": \"x\", \"params\": {\"n\": 9007199254740992}}",
                "big");
        assertThat(low.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(rerun(source, "{\"fromTask\": \"x\", \"params\": {\"n\": 9007199254740993}}", "big")
                .getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        ResponseEntity<String> high = rerun(source, "{\"fromTask\": \"x\", \"params\": {\"n\": 9007199254740993}}",
                "big-2");
        assertThat(high.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(jdbc.queryForObject("SELECT params->>'n' FROM run WHERE id = ?::uuid", String.class,
                json(low).path("run").path("id").asText())).isEqualTo("9007199254740992");
        assertThat(jdbc.queryForObject("SELECT params->>'n' FROM run WHERE id = ?::uuid", String.class,
                json(high).path("run").path("id").asText())).isEqualTo("9007199254740993");
        assertThat(jdbc.queryForObject("SELECT params_override->>'n' FROM run_rerun WHERE run_id = ?::uuid",
                String.class, json(high).path("run").path("id").asText())).isEqualTo("9007199254740993");
    }

    @Test
    void malformedRequestsAreRefused() {
        UUID source = restingSource("rerun-bad");
        assertThat(rerun(source, "{\"fromTask\": \"x\"}", "bad key").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rerun(source, "{\"fromTask\": \"x\"}", "k".repeat(201)).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rerun(source, "{\"fromTask\": \"x\", \"extra\": 1}", null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rerun(source, "{\"fromTask\": \"x\", \"params\": [1]}", null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rerun(source, "{\"fromTask\": \"x\", \"params\": {\"a\": \"\\u0000\"}}", null).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rerun(source, "{\"fromTask\": \"nope\"}", null).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rerun(source, "{\"fromTask\": \"x\"}", null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(rerun(UUID.randomUUID(), "{\"fromTask\": \"x\"}", null).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("/runs/" + source + "/rerun-preview?fromTask=nope").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/runs/" + source + "/rerun-preview").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/runs/" + UUID.randomUUID() + "/rerun-preview?fromTask=x").getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ---- test 22: origin and auth ----------------------------------------------------------------------------

    private JsonNode origin(UUID runId) {
        String data = jdbc.queryForObject("""
                SELECT data::text FROM (SELECT run_id, kind, data FROM run_history_inbox UNION ALL
                                        SELECT run_id, kind, data FROM run_history) h
                WHERE h.run_id = ? AND h.kind = 'RUN_CREATED'""", String.class, runId);
        try {
            return mapper.readTree(data).path("origin");
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void theOriginIsRecordedAndListed() {
        UUID source = restingSource("rerun-origin");
        assertThat(origin(source).path("kind").asText()).isEqualTo("API");
        assertThat(origin(source).size()).isEqualTo(1);

        ResponseEntity<String> created = rerun(source, "{\"fromTask\": \"x\", \"params\": {\"q\": true}}", "o-1");
        UUID runId = UUID.fromString(json(created).path("run").path("id").asText());
        JsonNode origin = origin(runId);
        assertThat(origin.path("kind").asText()).isEqualTo("RERUN");
        assertThat(origin.path("sourceRunId").asText()).isEqualTo(source.toString());
        assertThat(origin.path("fromTaskKey").asText()).isEqualTo("x");

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM run_rerun WHERE run_id = ?", runId);
        assertThat(row.get("source_run_id")).isEqualTo(source);
        assertThat(row.get("from_task_key")).isEqualTo("x");
        assertThat(row.get("from_task_id")).isEqualTo(taskId(source, "x"));
        assertThat(row.get("request_key")).isEqualTo("o-1");
        assertThat(row.get("params_override").toString()).isEqualTo("{\"q\": true}");

        JsonNode run = json(get("/runs/" + runId));
        assertThat(run.path("rerun").path("sourceRunId").asText()).isEqualTo(source.toString());
        assertThat(run.path("rerun").path("fromTaskId").asText()).isEqualTo(taskId(source, "x").toString());
        assertThat(run.path("rerun").path("copied").asInt()).isEqualTo(1);
        assertThat(run.path("rerun").path("rerun").asInt()).isEqualTo(1);
        assertThat(run.path("rerun").path("createdAt").asText()).isNotEmpty();
        assertThat(run.path("history").path("recorded").asBoolean()).isTrue();
        assertThat(run.path("params").path("q").asBoolean()).isTrue();
        JsonNode src = json(get("/runs/" + source));
        assertThat(src.path("rerun").isNull()).isTrue();
        assertThat(src.path("reruns")).hasSize(1);
        assertThat(src.path("reruns").get(0).path("runId").asText()).isEqualTo(runId.toString());
        assertThat(src.path("reruns").get(0).path("fromTaskKey").asText()).isEqualTo("x");
        assertThat(src.path("reruns").get(0).path("state").asText()).isEqualTo("RUNNING");

        JsonNode list = json(get("/runs?rerunOf=" + source));
        assertThat(list.path("total").asLong()).isEqualTo(1);
        assertThat(list.path("items").get(0).path("id").asText()).isEqualTo(runId.toString());
        assertThat(json(get("/runs?rerunOf=" + UUID.randomUUID())).path("total").asLong()).isZero();

        // A copied row's task detail names where it came from.
        UUID copied = taskId(runId, "a");
        JsonNode task = json(get("/tasks/" + copied));
        assertThat(task.path("copiedFrom").path("runId").asText()).isEqualTo(source.toString());
        assertThat(task.path("copiedFrom").path("taskId").asText()).isEqualTo(taskId(source, "a").toString());
    }

    @Test
    void aTriggerRunRecordsItsTrigger() {
        String workflow = uniqueName("rerun-trigger-wf");
        register(workflow, "{\"key\": \"a\", \"handler\": \"echo\"}");
        JsonNode trigger = json(postJson("/triggers", """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"},
                 "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(uniqueName("origin"),
                workflow)));
        JsonNode fired = json(postJson("/triggers/" + trigger.path("id").asText() + "/fire", "{}"));
        UUID runId = UUID.fromString(fired.path("run").path("id").asText());
        JsonNode origin = origin(runId);
        assertThat(origin.path("kind").asText()).isEqualTo("TRIGGER");
        assertThat(origin.path("triggerId").asText()).isEqualTo(trigger.path("id").asText());
        assertThat(origin.path("triggerSource").asText()).isEqualTo("MANUAL");
    }

    @Test
    void everyNewRouteNeedsTheToken() throws Exception {
        UUID run = UUID.randomUUID();
        HttpClient client = HttpClient.newHttpClient();
        String base = "http://localhost:" + port;
        for (String path : List.of("/runs/" + run + "/history", "/runs/" + run + "/history/snapshot?tx=1",
                "/runs/" + run + "/rerun-preview?fromTask=a")) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(base + path)).GET()
                    .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(path).isEqualTo(401);
        }
        HttpResponse<String> post = client.send(HttpRequest.newBuilder(URI.create(base + "/runs/" + run + "/rerun"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"fromTask\": \"a\"}"))
                .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(post.statusCode()).isEqualTo(401);
    }
}
