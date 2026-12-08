package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.events.OutboxEventReader;
import dev.flowyard.common.execution.ExecutionSql;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/** {@code POST /runs/{id}/cancel}: the run and every unfinished task end CANCELLED; running attempts are fenced out. */
class RunCancelIT extends PostgresIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private OutboxEventReader listener;

    @LocalServerPort
    private int port;

    @BeforeEach
    void awaitListener() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!listener.isListening() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(listener.isListening()).isTrue();
    }

    /** a -> b -> c with a RUNNING (leased by worker w1), b PENDING, c PENDING; plus d READY without parents. */
    private UUID runWithRunningTask() {
        String name = uniqueName("cancel");
        assertThat(postJson("/workflows", """
                {"name": "%s", "tasks": [
                  {"key": "a", "handler": "sleep", "input": {"millis": 60000}},
                  {"key": "b", "handler": "echo", "dependsOn": ["a"]},
                  {"key": "c", "handler": "echo", "dependsOn": ["b"]},
                  {"key": "d", "handler": "echo"}
                ]}""".formatted(name)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID runId = UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
        jdbc.update("UPDATE task_instance SET state = 'RUNNING', attempt = 1, worker_id = 'w1', "
                + "lease_token = gen_random_uuid(), lease_until = now() + interval '30 seconds' "
                + "WHERE run_id = ? AND task_key = 'a'", runId);
        return runId;
    }

    private Map<String, String> taskStates(UUID runId) {
        Map<String, String> states = new HashMap<>();
        jdbc.query("SELECT task_key, state FROM task_instance WHERE run_id = ?",
                rs -> {
                    states.put(rs.getString(1), rs.getString(2));
                }, runId);
        return states;
    }

    @Test
    void cancelEndsTheRunAndEveryUnfinishedTask() throws Exception {
        UUID runId = runWithRunningTask();
        UUID a = jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = 'a'", UUID.class,
                runId);
        UUID token = jdbc.queryForObject("SELECT lease_token FROM task_instance WHERE id = ?", UUID.class, a);

        try (SseTestClient stream = new SseTestClient(port, "/events?runId=" + runId, mapper)) {
            stream.awaitConnected();

            ResponseEntity<String> response = http.postForEntity("/runs/" + runId + "/cancel", null, String.class);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode run = json(response);
            assertThat(run.path("id").asText()).isEqualTo(runId.toString());
            assertThat(run.path("state").asText()).isEqualTo("CANCELLED");
            assertThat(run.path("finishedAt").isNull()).isFalse();
            run.path("tasks").forEach(t -> assertThat(t.path("state").asText()).isEqualTo("CANCELLED"));
            assertThat(run.path("taskCounts").path("CANCELLED").asInt()).isEqualTo(4);

            stream.await(Duration.ofSeconds(10), e -> e.name().equals("run.finished")
                    && e.data().path("state").asText().equals("CANCELLED"));
            stream.await(Duration.ofSeconds(10), e -> e.name().equals("task.state_changed")
                    && e.data().path("taskKey").asText().equals("a")
                    && e.data().path("previousState").asText().equals("RUNNING")
                    && e.data().path("state").asText().equals("CANCELLED"));
        }

        assertThat(taskStates(runId)).containsOnly(Map.entry("a", "CANCELLED"), Map.entry("b", "CANCELLED"),
                Map.entry("c", "CANCELLED"), Map.entry("d", "CANCELLED"));
        Map<String, Object> row = jdbc.queryForMap("SELECT lease_token, lease_until, finished_at, worker_id "
                + "FROM task_instance WHERE id = ?", a);
        assertThat(row.get("lease_token")).isNull();
        assertThat(row.get("lease_until")).isNull();
        assertThat(row.get("finished_at")).isNotNull();
        assertThat(row.get("worker_id")).isEqualTo("w1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_log WHERE task_instance_id = ? AND attempt = 1 "
                + "AND message LIKE 'attempt 1 cancelled%'", Integer.class, a)).isEqualTo(1);

        // The worker still holding the old lease token can no longer write anything.
        JdbcClient worker = JdbcClient.create(dataSource);
        assertThat(worker.sql(ExecutionSql.RENEW_LEASE).param("id", a).param("leaseToken", token)
                .param("leaseMillis", 30_000).update()).isZero();
        assertThat(worker.sql(ExecutionSql.COMPLETE_SUCCEEDED).param("id", a).param("leaseToken", token)
                .param("output", "{}").update()).isZero();
        assertThat(jdbc.queryForObject("SELECT state FROM run WHERE id = ?", String.class, runId))
                .isEqualTo("CANCELLED");
    }

    @Test
    void cancellingATerminalRunIsAConflict() {
        UUID runId = runWithRunningTask();
        assertThat(http.postForEntity("/runs/" + runId + "/cancel", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        ResponseEntity<String> again = http.postForEntity("/runs/" + runId + "/cancel", null, String.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(again.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(json(again).path("type").asText()).isEqualTo("urn:flowyard:problem:conflict");

        jdbc.update("UPDATE run SET state = 'SUCCEEDED', finished_at = now() WHERE id = ?", runId);
        assertThat(http.postForEntity("/runs/" + runId + "/cancel", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void cancellingAnUnknownRunIsNotFound() {
        ResponseEntity<String> response = http.postForEntity("/runs/" + UUID.randomUUID() + "/cancel", null,
                String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(json(response).path("type").asText()).isEqualTo("urn:flowyard:problem:not-found");
    }

    @Test
    void finishedTasksKeepTheirState() {
        UUID runId = runWithRunningTask();
        jdbc.update("UPDATE task_instance SET state = 'SUCCEEDED', lease_token = NULL, lease_until = NULL "
                + "WHERE run_id = ? AND task_key = 'd'", runId);

        assertThat(http.postForEntity("/runs/" + runId + "/cancel", null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        assertThat(taskStates(runId)).containsEntry("d", "SUCCEEDED").containsEntry("a", "CANCELLED");
    }
}
