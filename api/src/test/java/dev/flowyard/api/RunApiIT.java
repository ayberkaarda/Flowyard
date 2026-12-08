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
}
