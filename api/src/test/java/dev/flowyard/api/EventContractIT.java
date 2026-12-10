package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.events.OutboxEventReader;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The event contract after the move from {@code NOTIFY} to the outbox (ADR 0005): for every event type the published
 * name and the JSON fields equal the documented ones (golden payloads, {@code docs/api.md}), including the cut error
 * and the {@code truncated} log line; and no {@code NOTIFY} is left in the schema.
 */
class EventContractIT extends PostgresIT {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private OutboxEventReader reader;

    @LocalServerPort
    private int port;

    @BeforeEach
    void awaitReader() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!reader.isListening() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(reader.isListening()).isTrue();
    }

    private static List<String> fields(JsonNode data) {
        List<String> fields = new ArrayList<>();
        data.fieldNames().forEachRemaining(fields::add);
        return fields;
    }

    @Test
    void everyEventTypeCarriesItsDocumentedFields() throws Exception {
        String name = uniqueName("contract");
        assertThat(postJson("/workflows", """
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo"}]}""".formatted(name)).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);

        try (SseTestClient stream = new SseTestClient(port, "/events", mapper)) {
            stream.awaitConnected();
            UUID runId = UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
            UUID a = jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = 'a'",
                    UUID.class, runId);
            String longError = "e".repeat(1_500);
            String longLine = "l".repeat(3_000);

            jdbc.update("UPDATE task_instance SET state = 'RUNNING', attempt = 1, worker_id = 'w1', "
                    + "lease_until = now() + interval '30 seconds' WHERE id = ?", a);
            jdbc.update("UPDATE task_instance SET lease_until = now() + interval '40 seconds' WHERE id = ?", a);
            jdbc.update("INSERT INTO task_log (task_instance_id, attempt, level, message) VALUES (?, 1, 'INFO', ?)",
                    a, "short line");
            jdbc.update("INSERT INTO task_log (task_instance_id, attempt, level, message) VALUES (?, 1, 'WARN', ?)",
                    a, longLine);
            jdbc.update("UPDATE task_instance SET state = 'READY', worker_id = NULL, lease_until = NULL, "
                    + "error = ? WHERE id = ?", longError, a);
            jdbc.update("UPDATE run SET state = 'CANCELLED', finished_at = now() WHERE id = ?", runId);

            stream.await(Duration.ofSeconds(10), e -> e.name().equals("run.finished")
                    && e.data().path("runId").asText().equals(runId.toString()));
            List<SseTestClient.Event> mine = stream.events().stream()
                    .filter(e -> e.data().path("runId").asText().equals(runId.toString())).toList();
            assertThat(mine).extracting(SseTestClient.Event::name).containsExactly("run.state_changed",
                    "task.state_changed", "task.lease_renewed", "task.log", "task.log", "task.state_changed",
                    "run.state_changed", "run.finished");

            JsonNode created = mine.get(0).data();
            assertThat(fields(created)).containsExactly("runId", "state", "previousState", "ts");
            assertThat(created.path("previousState").isNull()).isTrue();

            JsonNode running = mine.get(1).data();
            assertThat(fields(running)).containsExactly("runId", "taskId", "taskKey", "state", "previousState",
                    "attempt", "workerId", "leaseUntil", "availableAt", "error", "ts");
            assertThat(running.path("taskId").asText()).isEqualTo(a.toString());
            assertThat(running.path("taskKey").asText()).isEqualTo("a");
            assertThat(running.path("state").asText()).isEqualTo("RUNNING");
            assertThat(running.path("previousState").asText()).isEqualTo("READY");
            assertThat(running.path("attempt").asInt()).isEqualTo(1);
            assertThat(running.path("workerId").asText()).isEqualTo("w1");
            assertThat(running.path("leaseUntil").asText()).matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z");
            assertThat(running.path("error").isNull()).isTrue();
            assertThat(running.path("ts").asText()).matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z");

            assertThat(fields(mine.get(2).data())).containsExactly("runId", "taskId", "taskKey", "workerId",
                    "leaseUntil", "ts");

            JsonNode shortLog = mine.get(3).data();
            assertThat(fields(shortLog)).containsExactly("runId", "taskId", "taskKey", "id", "attempt", "ts",
                    "level", "message", "truncated");
            assertThat(shortLog.path("message").asText()).isEqualTo("short line");
            assertThat(shortLog.path("level").asText()).isEqualTo("INFO");
            assertThat(shortLog.path("truncated").asBoolean()).isFalse();
            JsonNode longLog = mine.get(4).data();
            assertThat(longLog.path("message").asText()).isEqualTo("l".repeat(2_000));
            assertThat(longLog.path("truncated").asBoolean()).isTrue();
            assertThat(longLog.path("id").asLong()).isGreaterThan(shortLog.path("id").asLong());

            JsonNode retry = mine.get(5).data();
            assertThat(retry.path("state").asText()).isEqualTo("READY");
            assertThat(retry.path("previousState").asText()).isEqualTo("RUNNING");
            assertThat(retry.path("error").asText()).isEqualTo("e".repeat(1_000));

            JsonNode cancelled = mine.get(6).data();
            assertThat(fields(cancelled)).containsExactly("runId", "state", "previousState", "ts");
            assertThat(cancelled.path("state").asText()).isEqualTo("CANCELLED");
            JsonNode finished = mine.get(7).data();
            assertThat(fields(finished)).containsExactly("runId", "state", "ts");
            assertThat(finished.path("ts").asText()).isEqualTo(cancelled.path("ts").asText());

            // Every event of the run came through the outbox; the hub numbers them in delivery order.
            for (int i = 1; i < mine.size(); i++) {
                assertThat(mine.get(i).id()).isGreaterThan(mine.get(i - 1).id());
            }
        }
    }

    @Test
    void noNotifyIsLeftInTheSchema() {
        Integer notifying = jdbc.queryForObject("""
                SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = current_schema() AND p.prosrc ILIKE '%pg_notify%'""", Integer.class);
        assertThat(notifying).isZero();
        Integer outboxWriters = jdbc.queryForObject("""
                SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = current_schema() AND p.prosrc ILIKE '%INSERT INTO event_outbox%'""", Integer.class);
        // task, run and log events (V9), chaos events (V10), leader.changed (V12), trigger.changed and
        // trigger.fired (V13), tenant.changed (V15).
        assertThat(outboxWriters).isEqualTo(8);

        String name = uniqueName("no-notify");
        postJson("/workflows", """
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo"}]}""".formatted(name));
        UUID runId = UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
        jdbc.update("UPDATE run SET state = 'CANCELLED', finished_at = now() WHERE id = ?", runId);
        assertThat(jdbc.queryForObject("SELECT pg_notification_queue_usage()", Double.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT relpersistence::text FROM pg_class WHERE relname = 'event_outbox'",
                String.class)).isEqualTo("u");
    }

    @Autowired
    private javax.sql.DataSource dataSource;

    /** Golden payloads of {@code run.graph_extended} (ADR 0006, docs/api.md): two children, and none. */
    @Test
    void graphExtendedCarriesItsDocumentedFields() throws Exception {
        String name = uniqueName("contract-fan-out");
        assertThat(postJson("/workflows", """
                {"name": "%s", "tasks": [
                  {"key": "list", "handler": "echo"},
                  {"key": "resize", "handler": "sleep", "fanOut": {"from": "list", "path": "$.items"},
                   "input": {"millis": "${item}"}, "maxAttempts": 4},
                  {"key": "collect", "handler": "collect", "dependsOn": ["resize"]}
                ]}""".formatted(name)).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        try (SseTestClient stream = new SseTestClient(port, "/events", mapper)) {
            stream.awaitConnected();
            UUID two = UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
            UUID none = UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
            assertThat(FanOutSupport.complete(dataSource, two, "list", "{\"items\": [300, 120]}")).isTrue();
            assertThat(FanOutSupport.complete(dataSource, none, "list", "{\"items\": []}")).isTrue();

            stream.await(Duration.ofSeconds(10), e -> e.name().equals("task.state_changed")
                    && e.data().path("runId").asText().equals(none.toString())
                    && e.data().path("taskKey").asText().equals("collect"));
            SseTestClient.Event extended = only(stream, two, "run.graph_extended");
            JsonNode data = extended.data();
            assertThat(fields(data)).containsExactly("runId", "fanOut", "source", "joins", "count", "handler",
                    "maxAttempts", "tasks", "ts");
            assertThat(data.path("runId").asText()).isEqualTo(two.toString());
            assertThat(data.path("fanOut").asText()).isEqualTo("resize");
            assertThat(data.path("source").asText()).isEqualTo("list");
            assertThat(data.path("joins")).isEqualTo(mapper.readTree("[\"collect\"]"));
            assertThat(data.path("count").asInt()).isEqualTo(2);
            assertThat(data.path("handler").asText()).isEqualTo("sleep");
            assertThat(data.path("maxAttempts").asInt()).isEqualTo(4);
            assertThat(data.path("ts").asText()).matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z");
            assertThat(data.path("tasks")).hasSize(2);
            for (int i = 0; i < 2; i++) {
                JsonNode task = data.path("tasks").get(i);
                assertThat(fields(task)).containsExactly("id", "key", "index", "idempotencyKey");
                UUID id = jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = ?",
                        UUID.class, two, "resize[" + i + "]");
                assertThat(task.path("id").asText()).isEqualTo(id.toString());
                assertThat(task.path("key").asText()).isEqualTo("resize[" + i + "]");
                assertThat(task.path("index").asInt()).isEqualTo(i);
                assertThat(task.path("idempotencyKey").asText()).isEqualTo(two + ":resize[" + i + "]");
            }
            // ts is not earlier than any child's updatedAt.
            assertThat(jdbc.queryForObject("SELECT max(flowyard_iso(updated_at)) <= ? FROM task_instance "
                    + "WHERE run_id = ? AND fan_out_key IS NOT NULL", Boolean.class, data.path("ts").asText(), two))
                    .isTrue();
            // Order: the source's success, then the extension; the children's creation has no event of its own.
            List<String> order = stream.events().stream().filter(e -> e.data().path("runId").asText()
                    .equals(two.toString())).filter(e -> !TaskApiIT.isRunCreation(e))
                    .map(e -> e.name() + ":" + e.data().path("taskKey").asText("")).toList();
            assertThat(order).containsSubsequence("task.state_changed:list", "run.graph_extended:");
            assertThat(order).noneMatch(e -> e.contains("resize["));

            JsonNode empty = only(stream, none, "run.graph_extended").data();
            assertThat(fields(empty)).containsExactly("runId", "fanOut", "source", "joins", "count", "handler",
                    "maxAttempts", "tasks", "ts");
            assertThat(empty.path("count").asInt()).isZero();
            assertThat(empty.path("tasks").isArray()).isTrue();
            assertThat(empty.path("tasks")).isEmpty();
            List<String> emptyOrder = stream.events().stream().filter(e -> e.data().path("runId").asText()
                    .equals(none.toString())).filter(e -> !TaskApiIT.isRunCreation(e))
                    .map(e -> e.name() + ":" + e.data().path("taskKey").asText("") + ":"
                            + e.data().path("state").asText("")).toList();
            assertThat(emptyOrder).containsSubsequence("task.state_changed:list:SUCCEEDED", "run.graph_extended::",
                    "task.state_changed:collect:READY");
        }
    }

    /**
     * Golden payload of {@code leader.changed} (ADR 0007, docs/api.md): written when a term starts, without
     * {@code runId}, so a stream filtered on one run receives it too. The term is restarted by terminating this
     * replica's election session; the elector reconnects and starts the next epoch.
     */
    @Test
    void leaderChangedCarriesItsDocumentedFields() throws Exception {
        long before = jdbc.queryForObject("SELECT epoch FROM control_plane_leader WHERE id = 1", Long.class);
        assertThat(before).isPositive();
        UUID someRun = UUID.randomUUID();
        try (SseTestClient all = new SseTestClient(port, "/events", mapper);
                SseTestClient filtered = new SseTestClient(port, "/events?runId=" + someRun, mapper)) {
            all.awaitConnected();
            filtered.awaitConnected();
            assertThat(jdbc.queryForObject("SELECT count(*) FILTER (WHERE pg_terminate_backend(pid))::int "
                    + "FROM pg_stat_activity WHERE datname = current_database() "
                    + "AND starts_with(application_name, 'flowyard-control/')", Integer.class)).isEqualTo(1);

            for (SseTestClient stream : List.of(all, filtered)) {
                SseTestClient.Event event = stream.await(Duration.ofSeconds(10),
                        e -> e.name().equals("leader.changed"));
                JsonNode data = event.data();
                assertThat(fields(data)).containsExactly("epoch", "instanceId", "ts");
                Map<String, Object> row = jdbc.queryForMap("SELECT epoch, instance_id, flowyard_iso(acquired_at) AS ts "
                        + "FROM control_plane_leader WHERE id = 1");
                assertThat(data.path("epoch").asLong()).isEqualTo(before + 1).isEqualTo(row.get("epoch"));
                assertThat(data.path("instanceId").asText()).isEqualTo(row.get("instance_id"));
                assertThat(data.path("ts").asText()).isEqualTo(row.get("ts"))
                        .matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z");
            }
        }
    }

    private static SseTestClient.Event only(SseTestClient stream, UUID runId, String name) {
        List<SseTestClient.Event> found = stream.events().stream().filter(e -> e.name().equals(name)
                && e.data().path("runId").asText().equals(runId.toString())).toList();
        assertThat(found).hasSize(1);
        return found.getFirst();
    }

    /**
     * Golden payloads of {@code trigger.changed} and {@code trigger.fired} (ADR 0008, docs/api.md): written by the
     * changing transaction, no secret material, {@code trigger.fired} after its run's {@code run.state_changed}.
     */
    @Test
    void triggerEventsCarryTheirDocumentedFields() throws Exception {
        String workflow = uniqueName("contract-trigger");
        postJson("/workflows", """
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo"}]}""".formatted(workflow));
        try (SseTestClient stream = new SseTestClient(port, "/events", mapper)) {
            stream.awaitConnected();
            String name = uniqueName("golden");
            JsonNode trigger = json(postJson("/triggers", """
                    {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"},
                     "cron": {"expression": "0 2 * * *", "timezone": "UTC"}}""".formatted(name, workflow)));
            String id = trigger.path("id").asText();
            JsonNode fired = json(postJson("/triggers/" + id + "/fire", "{}"));
            String runId = fired.path("run").path("id").asText();
            postJson("/triggers/" + id + "/pause", "");

            SseTestClient.Event firedEvent = stream.await(Duration.ofSeconds(10), e -> e.name().equals("trigger.fired")
                    && e.data().path("triggerId").asText().equals(id));
            JsonNode data = firedEvent.data();
            assertThat(fields(data)).containsExactly("triggerId", "triggerName", "kind", "firingId", "source",
                    "scheduledFor", "outcome", "reason", "runId", "missedCount", "missedCountCapped", "leaderEpoch",
                    "nextFireAt", "ts");
            assertThat(data.path("triggerName").asText()).isEqualTo(name);
            assertThat(data.path("kind").asText()).isEqualTo("CRON");
            assertThat(data.path("firingId").asLong()).isEqualTo(fired.path("firing").path("id").asLong());
            assertThat(data.path("source").asText()).isEqualTo("MANUAL");
            assertThat(data.path("outcome").asText()).isEqualTo("STARTED");
            assertThat(data.path("runId").asText()).isEqualTo(runId);
            assertThat(data.path("leaderEpoch").isNull()).isTrue();
            assertThat(data.path("missedCountCapped").asBoolean()).isFalse();
            assertThat(data.path("nextFireAt").asText()).isEqualTo(trigger.path("cron").path("nextFireAt").asText());
            assertThat(data.path("ts").asText()).isEqualTo(fired.path("firing").path("firedAt").asText())
                    .matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z");
            long runCreated = stream.events().stream().filter(e -> e.name().equals("run.state_changed")
                    && e.data().path("runId").asText().equals(runId)).findFirst().orElseThrow().id();
            assertThat(firedEvent.id()).isGreaterThan(runCreated);

            SseTestClient.Event paused = stream.await(Duration.ofSeconds(10), e -> e.name().equals("trigger.changed")
                    && e.data().path("triggerId").asText().equals(id) && e.data().path("change").asText()
                    .equals("paused"));
            assertThat(fields(paused.data())).containsExactly("triggerId", "name", "kind", "change", "enabled",
                    "nextFireAt", "tenant", "priority", "ts");
            assertThat(paused.data().path("enabled").asBoolean()).isFalse();
            List<String> changes = stream.events().stream().filter(e -> e.name().equals("trigger.changed")
                    && e.data().path("triggerId").asText().equals(id)).map(e -> e.data().path("change").asText())
                    .toList();
            assertThat(changes).containsExactly("created", "paused");
            assertThat(stream.events()).allSatisfy(e -> assertThat(e.data().toString()).doesNotContain("fys_"));
        }
    }

    /**
     * Golden payload of {@code run.rerun_created} (ADR 0009, docs/api.md): written in the re-run transaction after
     * the new run's {@code run.state_changed}, routed to unfiltered streams, streams filtered on the new run and
     * streams filtered on the source run; not to a stream filtered on another run.
     */
    @Test
    void rerunCreatedCarriesItsDocumentedFieldsAndReachesTheSourceStream() throws Exception {
        String name = uniqueName("contract-rerun");
        postJson("/workflows", """
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo"},
                                          {"key": "b", "handler": "echo", "dependsOn": ["a"]}]}""".formatted(name));
        UUID source = UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
        assertThat(FanOutSupport.complete(dataSource, source, "a", "{}")).isTrue();
        assertThat(FanOutSupport.complete(dataSource, source, "b", "{}")).isTrue();
        try (SseTestClient all = new SseTestClient(port, "/events", mapper);
                SseTestClient bySource = new SseTestClient(port, "/events?runId=" + source, mapper);
                SseTestClient other = new SseTestClient(port, "/events?runId=" + UUID.randomUUID(), mapper)) {
            all.awaitConnected();
            bySource.awaitConnected();
            other.awaitConnected();
            JsonNode created = json(postJson("/runs/" + source + "/rerun", "{\"fromTask\": \"b\"}"));
            String runId = created.path("run").path("id").asText();

            for (SseTestClient stream : List.of(all, bySource)) {
                SseTestClient.Event event = stream.await(Duration.ofSeconds(10),
                        e -> e.name().equals("run.rerun_created") && e.data().path("runId").asText().equals(runId));
                JsonNode data = event.data();
                assertThat(fields(data)).containsExactly("runId", "sourceRunId", "fromTaskKey", "copied", "rerun",
                        "run", "dropped", "ts");
                Map<String, Object> row = jdbc.queryForMap("SELECT copied_count, rerun_count, run_count, "
                        + "dropped_count, flowyard_iso(created_at) AS ts FROM run_rerun WHERE run_id = ?::uuid", runId);
                assertThat(data.path("sourceRunId").asText()).isEqualTo(source.toString());
                assertThat(data.path("fromTaskKey").asText()).isEqualTo("b");
                assertThat(data.path("copied").asInt()).isEqualTo(1).isEqualTo(row.get("copied_count"));
                assertThat(data.path("rerun").asInt()).isEqualTo(1).isEqualTo(row.get("rerun_count"));
                assertThat(data.path("run").asInt()).isZero().isEqualTo(row.get("run_count"));
                assertThat(data.path("dropped").asInt()).isZero().isEqualTo(row.get("dropped_count"));
                assertThat(data.path("ts").asText()).isEqualTo(row.get("ts"))
                        .matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z");
            }
            long stateChanged = all.events().stream().filter(e -> e.name().equals("run.state_changed")
                    && e.data().path("runId").asText().equals(runId)).findFirst().orElseThrow().id();
            long rerunEvent = all.events().stream().filter(e -> e.name().equals("run.rerun_created")
                    && e.data().path("runId").asText().equals(runId)).findFirst().orElseThrow().id();
            assertThat(rerunEvent).isGreaterThan(stateChanged);
            // The new run's own events do not reach the source's stream; nothing reaches an unrelated one.
            assertThat(bySource.events()).noneMatch(e -> e.name().equals("run.state_changed")
                    && e.data().path("runId").asText().equals(runId));
            all.await(Duration.ofSeconds(5), e -> e.name().equals("run.rerun_created"));
            assertThat(other.events()).noneMatch(e -> e.name().equals("run.rerun_created"));
        }
    }
}
