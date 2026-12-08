package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.common.execution.LeaseReaper;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/** Lease reaper with the retry policy, the dead-letter listing and requeue over HTTP. */
class DlqApiIT extends PostgresIT {

    @Autowired
    private LeaseReaper reaper;

    @Autowired
    private JdbcTemplate jdbc;

    private UUID startRun(String name, String tasks) {
        assertThat(postJson("/workflows", "{\"name\": \"" + name + "\", \"tasks\": [" + tasks + "]}")
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
    }

    private UUID taskId(UUID runId, String key) {
        return jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = ?", UUID.class,
                runId, key);
    }

    /** Simulates a worker that claimed the task and died: RUNNING with a lease that has already expired. */
    private void expiredClaim(UUID taskId) {
        jdbc.update("""
                UPDATE task_instance SET state = 'RUNNING', attempt = attempt + 1, worker_id = 'gone',
                    lease_token = gen_random_uuid(), lease_until = now() - interval '1 second'
                WHERE id = ?""", taskId);
    }

    private String state(UUID taskId) {
        return jdbc.queryForObject("SELECT state FROM task_instance WHERE id = ?", String.class, taskId);
    }

    private JsonNode dlqItem(UUID taskId) {
        JsonNode body = json(get("/dlq?size=100"));
        for (JsonNode item : body.path("items")) {
            if (item.path("task").path("id").asText().equals(taskId.toString())) {
                return item;
            }
        }
        return null;
    }

    @Test
    void expiredLeaseWithAttemptsLeftIsRetriedAfterBackoff() {
        UUID runId = startRun(uniqueName("reap"), """
                {"key": "r", "handler": "echo", "maxAttempts": 2, "backoffMillis": 60000,
                 "maxBackoffMillis": 60000, "timeoutMillis": 5000}""");
        UUID r = taskId(runId, "r");
        assertThat(jdbc.queryForMap("SELECT backoff_base_ms, backoff_cap_ms, timeout_ms FROM task_instance "
                + "WHERE id = ?", r)).containsEntry("backoff_base_ms", 60000).containsEntry("backoff_cap_ms", 60000)
                .containsEntry("timeout_ms", 5000);
        expiredClaim(r);

        reaper.reap();

        assertThat(jdbc.queryForMap("""
                SELECT state, lease_token, worker_id, error,
                       available_at >= updated_at AND available_at <= updated_at + interval '60 seconds' AS in_window
                FROM task_instance WHERE id = ?""", r))
                .containsEntry("state", "READY").containsEntry("lease_token", null).containsEntry("worker_id", null)
                .containsEntry("error", "lease expired on worker gone during attempt 1")
                .containsEntry("in_window", true);
        assertThat(dlqItem(r)).isNull();
    }

    @Test
    void exhaustedTaskIsListedInTheDlqAndRequeueReopensTheRun() {
        String name = uniqueName("dlq");
        UUID runId = startRun(name, """
                {"key": "a", "handler": "echo", "maxAttempts": 1},
                {"key": "b", "handler": "echo", "dependsOn": ["a"]},
                {"key": "c", "handler": "echo", "dependsOn": ["b"]}""");
        UUID a = taskId(runId, "a");
        expiredClaim(a);

        reaper.reap();

        assertThat(state(a)).isEqualTo("DEAD");
        JsonNode run = json(get("/runs/" + runId));
        assertThat(run.path("state").asText()).isEqualTo("FAILED");
        assertThat(run.path("taskCounts").path("UPSTREAM_FAILED").asInt()).isEqualTo(2);

        JsonNode item = dlqItem(a);
        assertThat(item).isNotNull();
        assertThat(item.path("task").path("key").asText()).isEqualTo("a");
        assertThat(item.path("task").path("handler").asText()).isEqualTo("echo");
        assertThat(item.path("run").path("id").asText()).isEqualTo(runId.toString());
        assertThat(item.path("run").path("state").asText()).isEqualTo("FAILED");
        assertThat(item.path("workflow").path("name").asText()).isEqualTo(name);
        assertThat(item.path("workflow").path("version").asInt()).isEqualTo(1);
        assertThat(item.path("reason").asText()).isEqualTo("LEASE_EXPIRED");
        assertThat(item.path("lastError").asText()).isEqualTo("lease expired on worker gone during attempt 1");
        assertThat(item.path("attempts").asInt()).isEqualTo(1);
        assertThat(item.path("maxAttempts").asInt()).isEqualTo(1);
        assertThat(item.path("movedAt").isTextual()).isTrue();
        JsonNode page = json(get("/dlq?page=0&size=1"));
        assertThat(page.path("size").asInt()).isEqualTo(1);
        assertThat(page.path("items")).hasSize(1);
        assertThat(page.path("total").asLong()).isGreaterThanOrEqualTo(1);

        ResponseEntity<String> requeued = postJson("/dlq/" + a + "/requeue", "");
        assertThat(requeued.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(requeued).path("runState").asText()).isEqualTo("RUNNING");
        assertThat(json(requeued).path("state").asText()).isEqualTo("READY");

        run = json(get("/runs/" + runId));
        assertThat(run.path("state").asText()).isEqualTo("RUNNING");
        assertThat(run.path("finishedAt").isNull()).isTrue();
        for (JsonNode task : run.path("tasks")) {
            switch (task.path("key").asText()) {
                case "a" -> {
                    assertThat(task.path("state").asText()).isEqualTo("READY");
                    assertThat(task.path("attempt").asInt()).isZero();
                    assertThat(task.path("error").isNull()).isTrue();
                }
                default -> assertThat(task.path("state").asText()).isEqualTo("PENDING");
            }
        }
        assertThat(dlqItem(a)).isNull();

        ResponseEntity<String> again = postJson("/dlq/" + a + "/requeue", "");
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(json(again).path("type").asText()).isEqualTo("urn:flowyard:problem:conflict");
        assertThat(json(again).path("detail").asText()).isEqualTo("task " + a + " is not in the dead-letter queue");
    }

    @Test
    void requeueOfUnknownTaskIs404AndBadPagingIs400() {
        ResponseEntity<String> missing = postJson("/dlq/" + UUID.randomUUID() + "/requeue", "");
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(get("/dlq?size=0").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/dlq?size=101").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/dlq?page=-1").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void retrySettingsOutOfRangeAreRejected() {
        ResponseEntity<String> bad = postJson("/workflows", """
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo", "timeoutMillis": 0,
                                          "backoffMillis": -1}]}""".formatted(uniqueName("bad")));
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(bad).path("violations").findValuesAsText("path"))
                .containsExactly("tasks[0].backoffMillis", "tasks[0].timeoutMillis");
    }
}
