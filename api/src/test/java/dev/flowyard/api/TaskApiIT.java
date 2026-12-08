package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.events.OutboxEventReader;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Task detail and log endpoints, and the log events of the live stream (filtering, payload truncation). */
class TaskApiIT extends PostgresIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private OutboxEventReader listener;

    @Autowired
    private PlatformTransactionManager transactions;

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

    private UUID createRun() {
        String name = uniqueName("tasks");
        assertThat(postJson("/workflows", """
                {"name": "%s", "tasks": [
                  {"key": "a", "handler": "echo", "input": {"n": 1}},
                  {"key": "b", "handler": "echo", "dependsOn": ["a"]}
                ]}""".formatted(name)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
    }

    private UUID taskId(UUID runId, String key) {
        return jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = ?", UUID.class,
                runId, key);
    }

    private void log(UUID taskId, int attempt, String level, String message) {
        jdbc.update("INSERT INTO task_log (task_instance_id, attempt, level, message) VALUES (?, ?, ?, ?)", taskId,
                attempt, level, message);
    }

    @Test
    void taskDetailSummarisesAttemptsFromTheLog() {
        UUID runId = createRun();
        UUID a = taskId(runId, "a");
        // Attempt 1 fails on w1 and is retried; attempt 2 succeeds on w2.
        jdbc.update("UPDATE task_instance SET state = 'RUNNING', attempt = 1, worker_id = 'w1' WHERE id = ?", a);
        log(a, 1, "INFO", "attempt 1 started on worker w1");
        log(a, 1, "WARN", "attempt 1 of 3 failed (HANDLER_ERROR): IllegalStateException: boom; retry in 5 ms");
        jdbc.update("UPDATE task_instance SET state = 'READY', error = 'IllegalStateException: boom' WHERE id = ?", a);
        jdbc.update("UPDATE task_instance SET state = 'RUNNING', attempt = 2, worker_id = 'w2' WHERE id = ?", a);
        log(a, 2, "INFO", "attempt 2 started on worker w2");
        log(a, 2, "INFO", "echo");
        jdbc.update("UPDATE task_instance SET state = 'SUCCEEDED', output = '{\"n\": 1}', error = NULL WHERE id = ?", a);
        log(a, 2, "INFO", "attempt 2 succeeded");

        JsonNode task = json(get("/tasks/" + a));

        assertThat(task.path("id").asText()).isEqualTo(a.toString());
        assertThat(task.path("runId").asText()).isEqualTo(runId.toString());
        assertThat(task.path("taskKey").asText()).isEqualTo("a");
        assertThat(task.path("handler").asText()).isEqualTo("echo");
        assertThat(task.path("state").asText()).isEqualTo("SUCCEEDED");
        assertThat(task.path("attempt").asInt()).isEqualTo(2);
        assertThat(task.path("maxAttempts").asInt()).isEqualTo(3);
        assertThat(task.path("workerId").asText()).isEqualTo("w2");
        assertThat(task.path("idempotencyKey").asText()).isEqualTo(runId + ":a");
        assertThat(task.path("input").path("n").asInt()).isEqualTo(1);
        assertThat(task.path("output").path("n").asInt()).isEqualTo(1);
        assertThat(task.path("createdAt").isTextual()).isTrue();
        assertThat(task.path("startedAt").isTextual()).isTrue();
        assertThat(task.path("finishedAt").isTextual()).isTrue();

        JsonNode attempts = task.path("attempts");
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).path("attempt").asInt()).isEqualTo(1);
        assertThat(attempts.get(0).path("workerId").asText()).isEqualTo("w1");
        assertThat(attempts.get(0).path("outcome").asText()).isEqualTo("FAILED");
        assertThat(attempts.get(0).path("reason").asText()).isEqualTo("HANDLER_ERROR");
        assertThat(attempts.get(0).path("logLines").asInt()).isEqualTo(2);
        assertThat(attempts.get(1).path("workerId").asText()).isEqualTo("w2");
        assertThat(attempts.get(1).path("outcome").asText()).isEqualTo("SUCCEEDED");
        assertThat(attempts.get(1).path("reason").isNull()).isTrue();
        assertThat(attempts.get(1).path("logLines").asInt()).isEqualTo(3);
        assertThat(attempts.get(1).path("firstTs").isTextual()).isTrue();
        assertThat(attempts.get(1).path("lastTs").isTextual()).isTrue();

        // The run view carries the same timestamps and the taskKey alias.
        JsonNode runTask = json(get("/runs/" + runId)).path("tasks").get(0);
        assertThat(runTask.path("taskKey").asText()).isEqualTo("a");
        assertThat(runTask.path("key").asText()).isEqualTo("a");
        assertThat(runTask.path("startedAt").asText()).isEqualTo(task.path("startedAt").asText());
        assertThat(runTask.path("finishedAt").asText()).isEqualTo(task.path("finishedAt").asText());
        assertThat(json(get("/runs/" + runId)).path("tasks").get(1).path("startedAt").isNull()).isTrue();
    }

    @Test
    void runningTaskReportsItsCurrentAttemptAsRunning() {
        UUID runId = createRun();
        UUID a = taskId(runId, "a");
        jdbc.update("UPDATE task_instance SET state = 'RUNNING', attempt = 1, worker_id = 'w9' WHERE id = ?", a);
        log(a, 1, "INFO", "attempt 1 started on worker w9");

        JsonNode attempt = json(get("/tasks/" + a)).path("attempts").get(0);

        assertThat(attempt.path("outcome").asText()).isEqualTo("RUNNING");
        assertThat(attempt.path("workerId").asText()).isEqualTo("w9");
    }

    @Test
    void logsArePagedByIdOldestFirst() {
        UUID a = taskId(createRun(), "a");
        for (int i = 1; i <= 5; i++) {
            log(a, 1, i == 5 ? "ERROR" : "INFO", "line " + i);
        }

        JsonNode first = json(get("/tasks/" + a + "/logs?limit=2"));
        assertThat(first.path("items")).hasSize(2);
        assertThat(first.path("items").get(0).path("message").asText()).isEqualTo("line 1");
        assertThat(first.path("items").get(0).path("attempt").asInt()).isEqualTo(1);
        assertThat(first.path("items").get(0).path("level").asText()).isEqualTo("INFO");
        assertThat(first.path("items").get(0).path("ts").isTextual()).isTrue();
        long next = first.path("nextAfterId").asLong();
        assertThat(next).isEqualTo(first.path("items").get(1).path("id").asLong());

        JsonNode rest = json(get("/tasks/" + a + "/logs?afterId=" + next));
        assertThat(rest.path("items")).hasSize(3);
        assertThat(rest.path("items").get(2).path("level").asText()).isEqualTo("ERROR");
        long last = rest.path("nextAfterId").asLong();

        JsonNode empty = json(get("/tasks/" + a + "/logs?afterId=" + last));
        assertThat(empty.path("items")).isEmpty();
        assertThat(empty.path("nextAfterId").asLong()).isEqualTo(last);
        JsonNode none = json(get("/tasks/" + taskId(createRun(), "b") + "/logs"));
        assertThat(none.path("items")).isEmpty();
        assertThat(none.path("nextAfterId").isNull()).isTrue();
    }

    @Test
    void unknownTasksAndBadParametersAreProblems() {
        UUID unknown = UUID.randomUUID();
        assertThat(get("/tasks/" + unknown).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("/tasks/" + unknown + "/logs").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        UUID a = taskId(createRun(), "a");
        assertThat(get("/tasks/" + a + "/logs?limit=0").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/tasks/" + a + "/logs?limit=1001").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/tasks/" + a + "/logs?afterId=-1").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/tasks/not-a-uuid").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/events?runId=not-a-uuid").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void oversizedLogLinesAreTruncatedInTheEventButKeptWhole() throws Exception {
        UUID runId = createRun();
        UUID a = taskId(runId, "a");
        // 3,000 three-byte characters: 9,000 bytes, above the 8,000-byte NOTIFY limit on their own.
        String wide = "€".repeat(3_000);
        // Control characters are escaped to six bytes each in JSON.
        String escaped = "\u0001".repeat(2_000);

        try (SseTestClient stream = new SseTestClient(port, "/events?runId=" + runId, mapper)) {
            stream.awaitConnected();
            log(a, 1, "INFO", wide);
            log(a, 1, "INFO", escaped);
            log(a, 1, "INFO", "short");

            SseTestClient.Event shortLine = stream.await(Duration.ofSeconds(10),
                    e -> e.name().equals("task.log") && e.data().path("message").asText().equals("short"));
            assertThat(shortLine.data().path("truncated").asBoolean()).isFalse();
            assertThat(shortLine.data().path("taskKey").asText()).isEqualTo("a");
            assertThat(shortLine.data().path("taskId").asText()).isEqualTo(a.toString());
            assertThat(shortLine.data().path("attempt").asInt()).isEqualTo(1);
            assertThat(shortLine.data().path("level").asText()).isEqualTo("INFO");
            assertThat(shortLine.data().path("id").asLong()).isPositive();

            var logs = stream.events().stream().filter(e -> e.name().equals("task.log")).toList();
            assertThat(logs).hasSize(3);
            for (int i = 0; i < 2; i++) {
                String original = i == 0 ? wide : escaped;
                JsonNode data = logs.get(i).data();
                assertThat(data.path("truncated").asBoolean()).isTrue();
                assertThat(data.path("message").asText()).isNotEmpty().hasSizeLessThan(original.length());
                assertThat(original).startsWith(data.path("message").asText());
            }
        }

        JsonNode items = json(get("/tasks/" + a + "/logs")).path("items");
        assertThat(items.get(0).path("message").asText()).isEqualTo(wide);
        assertThat(items.get(1).path("message").asText()).isEqualTo(escaped);
    }

    @Test
    void streamsAreFilteredByRun() throws Exception {
        UUID runId = createRun();
        UUID a = taskId(runId, "a");
        try (SseTestClient all = new SseTestClient(port, "/events", mapper);
                SseTestClient other = new SseTestClient(port, "/events?runId=" + UUID.randomUUID(), mapper)) {
            all.awaitConnected();
            other.awaitConnected();

            jdbc.update("UPDATE task_instance SET state = 'RUNNING', attempt = 1, worker_id = 'w1', "
                    + "lease_until = now() + interval '30 seconds' WHERE id = ?", a);
            jdbc.update("UPDATE task_instance SET lease_until = now() + interval '40 seconds' WHERE id = ?", a);
            jdbc.update("UPDATE run SET state = 'CANCELLED', finished_at = now() WHERE id = ?", runId);

            all.await(Duration.ofSeconds(10), e -> e.name().equals("run.finished")
                    && e.data().path("runId").asText().equals(runId.toString()));
            // The run's creation event was committed before the streams opened, but its notification may still
            // reach the hub after they subscribed (delivery is asynchronous); it is ordered before every change
            // made here, so leaving it out keeps the sequence exact either way.
            var mine = all.events().stream()
                    .filter(e -> e.data().path("runId").asText().equals(runId.toString()))
                    .filter(e -> !isRunCreation(e)).toList();
            assertThat(mine).extracting(SseTestClient.Event::name).containsExactly("task.state_changed",
                    "task.lease_renewed", "run.state_changed", "run.finished");
            assertThat(mine.get(2).data().path("state").asText()).isEqualTo("CANCELLED");
            assertThat(mine.get(3).data().path("state").asText()).isEqualTo("CANCELLED");
            // Give the filtered stream the same time to (not) receive anything.
            Thread.sleep(200);
            assertThat(other.events()).isEmpty();
        }
    }

    /** {@code run.state_changed} of a run being created ({@code previousState} null). */
    static boolean isRunCreation(SseTestClient.Event e) {
        return e.name().equals("run.state_changed") && e.data().path("previousState").isNull();
    }

    private String iso(String sql, Object... args) {
        return jdbc.queryForObject("SELECT flowyard_iso(" + sql, String.class, args);
    }

    @Test
    void eventTimestampsAreTheTimestampsWrittenToTheRows() throws Exception {
        UUID runId = createRun();
        UUID a = taskId(runId, "a");
        try (SseTestClient stream = new SseTestClient(port, "/events?runId=" + runId, mapper)) {
            stream.awaitConnected();
            // A transaction that starts well before its changes: now() would be the start, not the change.
            String started = new TransactionTemplate(transactions).execute(status -> {
                String txStart = jdbc.queryForObject("SELECT flowyard_iso(now())", String.class);
                jdbc.execute("SELECT pg_sleep(0.3)");
                jdbc.update("UPDATE task_instance SET state = 'RUNNING', attempt = 1, worker_id = 'w1', "
                        + "updated_at = now() WHERE id = ?", a);
                jdbc.update("INSERT INTO task_log (task_instance_id, attempt, level, message) "
                        + "VALUES (?, 1, 'INFO', 'clock')", a);
                jdbc.update("UPDATE run SET state = 'CANCELLED', finished_at = now() WHERE id = ?", runId);
                return txStart;
            });

            stream.await(Duration.ofSeconds(10), e -> e.name().equals("run.finished"));
            var events = stream.events();
            JsonNode state = events.stream().filter(e -> e.name().equals("task.state_changed")
                    && e.data().path("state").asText().equals("RUNNING")).findFirst()
                    .orElseThrow().data();
            JsonNode logLine = events.stream().filter(e -> e.name().equals("task.log")).findFirst()
                    .orElseThrow().data();
            JsonNode run = events.stream().filter(e -> e.name().equals("run.state_changed")
                    && e.data().path("state").asText().equals("CANCELLED")).findFirst()
                    .orElseThrow().data();

            assertThat(state.path("ts").asText()).isEqualTo(iso("updated_at) FROM task_instance WHERE id = ?", a))
                    .isEqualTo(iso("started_at) FROM task_instance WHERE id = ?", a))
                    .isGreaterThan(started);
            assertThat(logLine.path("ts").asText()).isEqualTo(iso("ts) FROM task_log WHERE task_instance_id = ?", a))
                    .isGreaterThan(started);
            assertThat(run.path("ts").asText()).isEqualTo(iso("finished_at) FROM run WHERE id = ?", runId))
                    .isGreaterThan(started);
            JsonNode logItem = json(get("/tasks/" + a + "/logs")).path("items").get(0);
            // The REST view has the full precision; the event the same instant in milliseconds.
            assertThat(Instant.parse(logItem.path("ts").asText()).truncatedTo(ChronoUnit.MILLIS))
                    .isEqualTo(Instant.parse(logLine.path("ts").asText()));
        }
    }

    @Test
    void listenerReconnectsAfterItsConnectionIsKilledAndStreamsAreToldToResync() throws Exception {
        UUID runId = createRun();
        UUID a = taskId(runId, "a");
        try (SseTestClient stream = new SseTestClient(port, "/events?runId=" + runId, mapper)) {
            stream.awaitConnected();

            Integer killed = jdbc.queryForObject("SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity "
                    + "WHERE application_name = 'flowyard-events'", Integer.class);
            // Other cached test contexts on the same database have their own listener; all of them reconnect.
            assertThat(killed).isPositive();

            SseTestClient.Event resync = stream.await(Duration.ofSeconds(10), e -> e.name().equals("stream.resync"));
            assertThat(resync.data().path("ts").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
            awaitListener();

            // Changes after the reconnect reach the same, still open stream.
            jdbc.update("UPDATE task_instance SET state = 'RUNNING', attempt = 1, worker_id = 'w1' WHERE id = ?", a);
            SseTestClient.Event state = stream.await(Duration.ofSeconds(10),
                    e -> e.name().equals("task.state_changed"));
            assertThat(state.id()).isGreaterThan(resync.id());
            assertThat(state.data().path("taskId").asText()).isEqualTo(a.toString());
        }
    }
}
