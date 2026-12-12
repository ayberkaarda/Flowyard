package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

class RunApiIT extends PostgresIT {

    @Autowired
    private JdbcTemplate jdbc;

    private String registerDiamond() {
        String name = uniqueName("diamond");
        ResponseEntity<String> response = postJson("/workflows", """
                {"name": "%s", "tasks": [
                  {"key": "a", "handler": "echo", "input": {"message": "hi"}},
                  {"key": "b", "handler": "sleep", "dependsOn": ["a"], "input": {"millis": 10}},
                  {"key": "c", "handler": "echo", "dependsOn": ["a"], "idempotencyKey": "{workflow}/{taskKey}"},
                  {"key": "d", "handler": "echo", "dependsOn": ["b", "c"], "maxAttempts": 5}
                ]}""".formatted(name));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return name;
    }

    private static Map<String, JsonNode> tasksByKey(JsonNode run) {
        Map<String, JsonNode> tasks = new HashMap<>();
        run.path("tasks").forEach(t -> tasks.put(t.path("key").asText(), t));
        return tasks;
    }

    private static List<String> edges(JsonNode run) {
        List<String> edges = new ArrayList<>();
        run.path("edges").forEach(e -> edges.add(e.path("parent").asText() + "->" + e.path("child").asText()));
        return edges;
    }

    @Test
    void diamondRunStartsWithRootReadyAndTheRestPending() {
        String name = registerDiamond();

        ResponseEntity<String> created = postJson("/workflows/" + name + "/runs", "{\"params\": {\"day\": \"2026-12-08\"}}");

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String location = created.getHeaders().getLocation().toString();
        assertThat(location).matches("/runs/[0-9a-f-]{36}");
        UUID runId = UUID.fromString(json(created).path("id").asText());
        assertThat(location).isEqualTo("/runs/" + runId);

        JsonNode run = json(get(location));
        assertThat(run.path("state").asText()).isEqualTo("RUNNING");
        assertThat(run.path("workflow").path("name").asText()).isEqualTo(name);
        assertThat(run.path("workflow").path("version").asInt()).isEqualTo(1);
        assertThat(run.path("params").path("day").asText()).isEqualTo("2026-12-08");
        assertThat(run.path("finishedAt").isNull()).isTrue();

        List<String> order = new ArrayList<>();
        run.path("tasks").forEach(t -> order.add(t.path("key").asText()));
        assertThat(order).containsExactly("a", "b", "c", "d");

        Map<String, JsonNode> tasks = tasksByKey(run);
        assertThat(tasks.get("a").path("state").asText()).isEqualTo("READY");
        assertThat(tasks.get("b").path("state").asText()).isEqualTo("PENDING");
        assertThat(tasks.get("c").path("state").asText()).isEqualTo("PENDING");
        assertThat(tasks.get("d").path("state").asText()).isEqualTo("PENDING");
        tasks.values().forEach(t -> assertThat(t.path("attempt").asInt()).isZero());
        assertThat(tasks.get("a").path("maxAttempts").asInt()).isEqualTo(3);
        assertThat(tasks.get("d").path("maxAttempts").asInt()).isEqualTo(5);
        assertThat(tasks.get("a").path("handler").asText()).isEqualTo("echo");
        // Inputs and outputs are read per task (GET /tasks/{id}), not with the whole run.
        assertThat(tasks.get("b").has("input")).isFalse();
        assertThat(tasks.get("a").path("idempotencyKey").asText()).isEqualTo(runId + ":a");
        assertThat(tasks.get("c").path("idempotencyKey").asText()).isEqualTo(name + "/c");

        assertThat(edges(run)).containsExactly("a->b", "a->c", "b->d", "c->d");
        assertThat(run.path("taskCounts").path("READY").asInt()).isEqualTo(1);
        assertThat(run.path("taskCounts").path("PENDING").asInt()).isEqualTo(3);

        // Root is immediately claimable.
        Boolean claimable = jdbc.queryForObject(
                "SELECT available_at <= now() FROM task_instance WHERE run_id = ? AND task_key = 'a'",
                Boolean.class, runId);
        assertThat(claimable).isTrue();
    }

    @Test
    void runWithoutBodyUsesLatestVersionAndEmptyParams() {
        String name = registerDiamond();

        ResponseEntity<String> created = http.postForEntity("/workflows/" + name + "/runs", null, String.class);

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode run = json(created);
        assertThat(run.path("params").isObject()).isTrue();
        assertThat(run.path("params")).isEmpty();
        assertThat(run.path("tasks")).hasSize(4);
    }

    @Test
    void runCanTargetAnOlderVersion() {
        String name = registerDiamond();
        ResponseEntity<String> v2 = postJson("/workflows", """
                {"name": "%s", "tasks": [{"key": "only", "handler": "echo"}]}""".formatted(name));
        assertThat(json(v2).path("version").asInt()).isEqualTo(2);

        JsonNode latest = json(postJson("/workflows/" + name + "/runs", "{}"));
        assertThat(latest.path("workflow").path("version").asInt()).isEqualTo(2);
        assertThat(latest.path("tasks")).hasSize(1);

        JsonNode old = json(postJson("/workflows/" + name + "/runs", "{\"version\": 1}"));
        assertThat(old.path("workflow").path("version").asInt()).isEqualTo(1);
        assertThat(old.path("tasks")).hasSize(4);

        // ADR 0011, test 1a: strict definition parsing does not reach run requests; a numeric string still binds.
        JsonNode coerced = json(postJson("/workflows/" + name + "/runs", "{\"version\": \"1\"}"));
        assertThat(coerced.path("workflow").path("version").asInt()).isEqualTo(1);
    }

    @Test
    void exampleEtlWorkflowExpandsIntoFifteenTasks() throws IOException {
        String example = Files.readString(Path.of("..", "examples", "etl-15.json"));
        String name = uniqueName("etl");
        JsonNode definition = mapper.readTree(example);
        ((com.fasterxml.jackson.databind.node.ObjectNode) definition).put("name", name);
        assertThat(postJson("/workflows", definition.toString()).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        JsonNode run = json(postJson("/workflows/" + name + "/runs", "{}"));

        assertThat(run.path("tasks")).hasSize(15);
        assertThat(run.path("edges")).hasSize(16);
        assertThat(run.path("taskCounts").path("READY").asInt()).isEqualTo(3);
        assertThat(run.path("taskCounts").path("PENDING").asInt()).isEqualTo(12);
        Map<String, JsonNode> tasks = tasksByKey(run);
        assertThat(tasks.get("extract-orders").path("state").asText()).isEqualTo("READY");
        assertThat(tasks.get("extract-orders").path("maxAttempts").asInt()).isEqualTo(5);
        assertThat(tasks.get("load-warehouse").path("idempotencyKey").asText())
                .isEqualTo(name + ":" + run.path("id").asText() + ":load-warehouse");
        assertThat(edges(run)).contains("join-orders-customers->enrich-products", "refresh-dashboard->notify");
    }

    @Test
    void missingWorkflowOrVersionIsNotFound() {
        ResponseEntity<String> noWorkflow = postJson("/workflows/" + uniqueName("nope") + "/runs", "{}");
        assertThat(noWorkflow.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(noWorkflow.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);

        String name = registerDiamond();
        ResponseEntity<String> noVersion = postJson("/workflows/" + name + "/runs", "{\"version\": 9}");
        assertThat(noVersion.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(json(noVersion).path("detail").asText()).contains("has no version 9");

        assertThat(get("/runs/" + UUID.randomUUID()).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void nonObjectParamsAreRejected() {
        String name = registerDiamond();
        ResponseEntity<String> response = postJson("/workflows/" + name + "/runs", "{\"params\": [1, 2]}");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).path("detail").asText()).isEqualTo("params must be a JSON object");
    }

    @Test
    void recentRunsAreListedNewestFirstWithPaging() {
        String name = registerDiamond();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            ids.add(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
        }

        JsonNode page0 = json(get("/runs?workflow=" + name + "&size=2"));
        assertThat(page0.path("total").asLong()).isEqualTo(3);
        assertThat(page0.path("items")).hasSize(2);
        assertThat(page0.path("items").get(0).path("id").asText()).isEqualTo(ids.get(2));
        assertThat(page0.path("items").get(0).path("taskCounts").path("PENDING").asInt()).isEqualTo(3);

        JsonNode page1 = json(get("/runs?workflow=" + name + "&size=2&page=1"));
        assertThat(page1.path("items")).hasSize(1);
        assertThat(page1.path("items").get(0).path("id").asText()).isEqualTo(ids.get(0));

        assertThat(json(get("/runs")).path("items").size()).isPositive();
        assertThat(get("/runs?size=1000").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    /** The run payload stays small however large task outputs are: they are only served by GET /tasks/{id}. */
    @Test
    void runPayloadCarriesNoTaskInputOrOutput() {
        String name = registerDiamond();
        UUID runId = UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
        String big = "x".repeat(200_000);
        jdbc.update("UPDATE task_instance SET state = 'SUCCEEDED', output = jsonb_build_object('blob', ?::text) "
                + "WHERE run_id = ? AND task_key = 'a'", big, runId);

        JsonNode run = json(get("/runs/" + runId));
        Map<String, JsonNode> tasks = tasksByKey(run);
        tasks.values().forEach(t -> {
            assertThat(t.has("input")).as("input of " + t.path("key")).isFalse();
            assertThat(t.has("output")).as("output of " + t.path("key")).isFalse();
        });
        assertThat(tasks.get("a").path("hasOutput").asBoolean()).isTrue();
        assertThat(tasks.get("b").path("hasOutput").asBoolean()).isFalse();
        assertThat(run.toString()).doesNotContain("xxxxxxxxxx");

        JsonNode task = json(get("/tasks/" + tasks.get("a").path("id").asText()));
        assertThat(task.path("output").path("blob").asText()).isEqualTo(big);
        assertThat(task.path("input").path("message").asText()).isEqualTo("hi");
    }

    // ---- Fan-out (ADR 0006). ----

    @Autowired
    private javax.sql.DataSource dataSource;

    private String registerThumbnails() {
        String name = uniqueName("thumbs");
        ResponseEntity<String> response = postJson("/workflows", """
                {"name": "%s", "tasks": [
                  {"key": "list", "handler": "echo"},
                  {"key": "resize", "handler": "sleep", "fanOut": {"from": "list", "path": "$.items", "maxItems": 50},
                   "input": {"millis": "${item.millis}"}, "maxAttempts": 3},
                  {"key": "collect", "handler": "collect", "dependsOn": ["resize"]},
                  {"key": "audit", "handler": "echo", "dependsOn": ["resize", "list"]},
                  {"key": "publish", "handler": "echo", "dependsOn": ["collect"]}
                ]}""".formatted(name));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return name;
    }

    private static List<String> edgesWithFanOut(JsonNode run) {
        List<String> edges = new ArrayList<>();
        run.path("edges").forEach(e -> edges.add(e.path("parent").asText() + "->" + e.path("child").asText()
                + (e.path("fanOut").isNull() ? "" : " (" + e.path("fanOut").asText() + ")")));
        return edges;
    }

    @Test
    void aFanOutRunShowsItsTemplateBeforeAndItsChildrenAfterExpansion() throws Exception {
        String name = registerThumbnails();
        JsonNode created = json(postJson("/workflows/" + name + "/runs", "{}"));
        UUID runId = UUID.fromString(created.path("id").asText());

        List<String> keys = new ArrayList<>();
        created.path("tasks").forEach(t -> keys.add(t.path("key").asText()));
        assertThat(keys).containsExactly("list", "collect", "audit", "publish");
        created.path("tasks").forEach(t -> {
            assertThat(t.has("fanOut")).isTrue();
            assertThat(t.path("fanOut").isNull()).isTrue();
        });
        assertThat(tasksByKey(created).get("collect").path("state").asText()).isEqualTo("PENDING");
        assertThat(edgesWithFanOut(created)).containsExactly("list->collect (resize)", "list->audit",
                "collect->publish");
        assertThat(created.path("fanOuts")).hasSize(1);
        assertThat(created.path("fanOuts").get(0)).isEqualTo(mapper.readTree("""
                {"key": "resize", "from": "list", "path": "$.items", "handler": "sleep", "maxAttempts": 3,
                 "maxItems": 50, "joins": ["collect", "audit"], "expanded": false, "count": null}"""));

        assertThat(FanOutSupport.complete(dataSource, runId, "list",
                "{\"items\": [{\"millis\": 300}, {\"millis\": 120}]}")).isTrue();

        JsonNode run = json(get("/runs/" + runId));
        keys.clear();
        run.path("tasks").forEach(t -> keys.add(t.path("key").asText()));
        assertThat(keys).containsExactly("list", "resize[0]", "resize[1]", "collect", "audit", "publish");
        Map<String, JsonNode> tasks = tasksByKey(run);
        assertThat(tasks.get("resize[1]").path("fanOut")).isEqualTo(mapper.readTree("{\"key\": \"resize\", \"index\": 1}"));
        assertThat(tasks.get("resize[1]").path("taskKey").asText()).isEqualTo("resize[1]");
        assertThat(tasks.get("resize[1]").path("handler").asText()).isEqualTo("sleep");
        assertThat(tasks.get("resize[1]").path("state").asText()).isEqualTo("READY");
        assertThat(tasks.get("resize[1]").path("maxAttempts").asInt()).isEqualTo(3);
        assertThat(tasks.get("resize[1]").path("idempotencyKey").asText()).isEqualTo(runId + ":resize[1]");
        assertThat(tasks.get("list").path("fanOut").isNull()).isTrue();
        assertThat(edgesWithFanOut(run)).containsExactly("list->resize[0]", "list->resize[1]",
                "list->collect (resize)", "resize[0]->collect", "resize[1]->collect", "list->audit",
                "resize[0]->audit", "resize[1]->audit", "collect->publish");
        assertThat(run.path("fanOuts").get(0).path("expanded").asBoolean()).isTrue();
        assertThat(run.path("fanOuts").get(0).path("count").asInt()).isEqualTo(2);
        assertThat(run.path("taskCounts")).isEqualTo(mapper.readTree(
                "{\"SUCCEEDED\": 1, \"READY\": 2, \"PENDING\": 3}"));

        JsonNode child = json(get("/tasks/" + tasks.get("resize[0]").path("id").asText()));
        assertThat(child.path("fanOut")).isEqualTo(mapper.readTree("{\"key\": \"resize\", \"index\": 0}"));
        assertThat(child.path("input")).isEqualTo(mapper.readTree("{\"millis\": 300}"));
        assertThat(json(get("/tasks/" + tasks.get("list").path("id").asText())).path("fanOut").isNull()).isTrue();

        JsonNode listed = json(get("/runs?workflow=" + name));
        assertThat(listed.path("items").get(0).path("taskCounts").path("READY").asInt()).isEqualTo(2);
    }

    @Test
    void anEmptyFanOutIsExpandedWithCountZero() {
        String name = registerThumbnails();
        UUID runId = UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).path("id").asText());
        assertThat(FanOutSupport.complete(dataSource, runId, "list", "{\"items\": []}")).isTrue();
        JsonNode run = json(get("/runs/" + runId));
        assertThat(run.path("fanOuts").get(0).path("expanded").asBoolean()).isTrue();
        assertThat(run.path("fanOuts").get(0).path("count").asInt()).isZero();
        assertThat(tasksByKey(run).get("collect").path("state").asText()).isEqualTo("READY");
        assertThat(run.path("tasks")).hasSize(4);
    }

    @Test
    void runCreationAppliesTheLimitsInForceNow() throws Exception {
        // Definitions stored under looser limits than this server's (max-fan-out-items 1000, max-run-tasks 10000).
        String clampedName = uniqueName("clamped");
        jdbc.update("INSERT INTO workflow_def (name, version, definition) VALUES (?, 1, CAST(? AS jsonb))",
                clampedName, """
                {"name": "%s", "tasks": [{"key": "list", "handler": "echo", "dependsOn": []},
                  {"key": "many", "handler": "echo", "dependsOn": [],
                   "fanOut": {"from": "list", "path": "$", "maxItems": 5000}}]}""".formatted(clampedName));
        JsonNode run = json(postJson("/workflows/" + clampedName + "/runs", "{}"));
        assertThat(run.path("fanOuts").get(0).path("maxItems").asInt()).isEqualTo(1000);
        String stored = jdbc.queryForObject("SELECT fan_out::text FROM task_instance WHERE run_id = ?::uuid "
                + "AND task_key = 'list'", String.class, run.path("id").asText());
        assertThat(mapper.readTree(stored).get(0).path("maxItems").asInt()).isEqualTo(1000);
        assertThat(mapper.readTree(stored).get(0).path("maxInputBytes").asInt()).isEqualTo(65536);

        String tooBig = uniqueName("too-big");
        StringBuilder tasks = new StringBuilder("{\"key\": \"list\", \"handler\": \"echo\"}");
        for (int i = 0; i < 11; i++) {
            tasks.append(", {\"key\": \"f").append(i).append("\", \"handler\": \"echo\", "
                    + "\"fanOut\": {\"from\": \"list\", \"path\": \"$\", \"maxItems\": 1000}}");
        }
        jdbc.update("INSERT INTO workflow_def (name, version, definition) VALUES (?, 1, CAST(? AS jsonb))", tooBig,
                "{\"name\": \"" + tooBig + "\", \"tasks\": [" + tasks + "]}");
        ResponseEntity<String> refused = postJson("/workflows/" + tooBig + "/runs", "{}");
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(refused).path("detail").asText()).contains("11001 tasks").contains("max-run-tasks");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM run r JOIN workflow_def d ON d.id = r.workflow_def_id "
                + "WHERE d.name = ?", Integer.class, tooBig)).isZero();
    }
}
