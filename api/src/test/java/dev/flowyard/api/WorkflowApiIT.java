package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

class WorkflowApiIT extends PostgresIT {

    private static String diamond(String name, String extra) {
        return """
                {"name": "%s", "tasks": [
                  {"key": "a", "handler": "echo", "input": {"message": "hi"}},
                  {"key": "b", "handler": "sleep", "dependsOn": ["a"], "input": {"millis": 10}%s},
                  {"key": "c", "handler": "echo", "dependsOn": ["a"]},
                  {"key": "d", "handler": "echo", "dependsOn": ["b", "c"], "maxAttempts": 5}
                ]}""".formatted(name, extra);
    }

    @Test
    void cyclicWorkflowIsRejectedWithTheCycleNamed() {
        String name = uniqueName("cyclic");
        ResponseEntity<String> response = postJson("/workflows", """
                {"name": "%s", "tasks": [
                  {"key": "start", "handler": "echo"},
                  {"key": "a", "handler": "echo", "dependsOn": ["start", "c"]},
                  {"key": "b", "handler": "echo", "dependsOn": ["a"]},
                  {"key": "c", "handler": "echo", "dependsOn": ["b"]}
                ]}""".formatted(name));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        JsonNode problem = json(response);
        assertThat(problem.path("type").asText()).isEqualTo("urn:flowyard:problem:invalid-workflow");
        assertThat(problem.path("status").asInt()).isEqualTo(400);
        assertThat(problem.path("instance").asText()).isEqualTo("/workflows");
        assertThat(problem.path("detail").asText()).contains("a -> b -> c -> a");
        JsonNode violations = problem.path("violations");
        assertThat(violations).hasSize(1);
        assertThat(violations.get(0).path("code").asText()).isEqualTo("CYCLE");
        assertThat(violations.get(0).path("message").asText()).isEqualTo("dependency cycle: a -> b -> c -> a");

        assertThat(get("/workflows/" + name).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void everyViolationIsListed() {
        ResponseEntity<String> response = postJson("/workflows", """
                {"name": "broken", "tasks": [
                  {"key": "a", "handler": "teleport"},
                  {"key": "a", "handler": "echo"},
                  {"key": "b", "handler": "echo", "dependsOn": ["b", "ghost"]}
                ]}""");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        List<String> codes = new ArrayList<>();
        json(response).path("violations").forEach(v -> codes.add(v.path("code").asText()));
        assertThat(codes).containsExactly("UNKNOWN_HANDLER", "DUPLICATE_KEY", "SELF_DEPENDENCY", "MISSING_DEPENDENCY");
    }

    @Test
    void malformedBodyIsAProblemNamingTheField() {
        ResponseEntity<String> response = postJson("/workflows",
                "{\"name\": \"x\", \"tasks\": [{\"key\": \"a\", \"handler\": \"echo\", \"depends_on\": []}]}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(json(response).path("detail").asText()).isEqualTo("tasks[0].depends_on: unknown field");

        ResponseEntity<String> wrongType = postJson("/workflows",
                "{\"name\": \"x\", \"tasks\": [{\"key\": \"a\", \"handler\": \"echo\", \"maxAttempts\": [1]}]}");
        assertThat(json(wrongType).path("detail").asText()).isEqualTo("tasks[0].maxAttempts: value has the wrong JSON type");

        ResponseEntity<String> broken = postJson("/workflows", "{\"name\": ");
        assertThat(broken.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(broken).path("detail").asText()).doesNotContain("java", "jackson", "Exception");
    }

    @Test
    void samePostedNameCreatesNextVersionAndIdenticalDefinitionIsReused() {
        String name = uniqueName("versioned");

        ResponseEntity<String> first = postJson("/workflows", diamond(name, ""));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(first.getHeaders().getLocation()).hasToString("/workflows/" + name + "/versions/1");
        JsonNode v1 = json(first);
        assertThat(v1.path("version").asInt()).isEqualTo(1);
        assertThat(v1.path("definition").path("tasks").get(0).path("maxAttempts").asInt()).isEqualTo(3);
        assertThat(v1.path("definition").path("tasks").get(0).path("dependsOn")).isEmpty();

        ResponseEntity<String> again = postJson("/workflows", diamond(name, ""));
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(again).path("version").asInt()).isEqualTo(1);
        assertThat(json(again).path("id")).isEqualTo(v1.path("id"));

        ResponseEntity<String> changed = postJson("/workflows", diamond(name, ", \"maxAttempts\": 7"));
        assertThat(changed.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(json(changed).path("version").asInt()).isEqualTo(2);

        JsonNode workflow = json(get("/workflows/" + name));
        assertThat(workflow.path("latest").path("version").asInt()).isEqualTo(2);
        assertThat(workflow.path("latest").path("definition").path("tasks").get(1).path("maxAttempts").asInt())
                .isEqualTo(7);
        List<Integer> versions = new ArrayList<>();
        workflow.path("versions").forEach(v -> versions.add(v.path("version").asInt()));
        assertThat(versions).containsExactly(2, 1);

        JsonNode oldVersion = json(get("/workflows/" + name + "/versions/1"));
        assertThat(oldVersion.path("definition").path("tasks").get(1).path("maxAttempts").asInt()).isEqualTo(3);

        JsonNode list = json(get("/workflows"));
        JsonNode summary = null;
        for (JsonNode item : list.path("items")) {
            if (item.path("name").asText().equals(name)) {
                summary = item;
            }
        }
        assertThat(summary).isNotNull();
        assertThat(summary.path("latestVersion").asInt()).isEqualTo(2);
        assertThat(summary.path("versionCount").asInt()).isEqualTo(2);
    }

    @Test
    void unknownWorkflowIsNotFound() {
        ResponseEntity<String> response = get("/workflows/" + uniqueName("missing"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    }

    @Test
    void oversizedInputIsRejected() {
        String bigInput = "x".repeat(70_000);
        StringBuilder deps = new StringBuilder();
        StringBuilder tasks = new StringBuilder();
        for (int i = 0; i < 101; i++) {
            tasks.append("{\"key\": \"t").append(i).append("\", \"handler\": \"echo\"},");
            deps.append(i == 0 ? "" : ",").append("\"t").append(i).append('"');
        }
        ResponseEntity<String> response = postJson("/workflows", "{\"name\": \"big\", \"tasks\": [" + tasks
                + "{\"key\": \"fan-in\", \"handler\": \"echo\", \"dependsOn\": [" + deps + "]},"
                + "{\"key\": \"heavy\", \"handler\": \"echo\", \"input\": {\"blob\": \"" + bigInput + "\"}}]}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        List<String> paths = new ArrayList<>();
        json(response).path("violations").forEach(v -> {
            assertThat(v.path("code").asText()).isEqualTo("LIMIT_EXCEEDED");
            paths.add(v.path("path").asText());
        });
        assertThat(paths).containsExactly("tasks[101].dependsOn", "tasks[102].input");

        ResponseEntity<String> tooLarge = postJson("/workflows",
                "{\"name\": \"huge\", \"pad\": \"" + "y".repeat(1_100_000) + "\"}");
        assertThat(tooLarge.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(tooLarge.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(json(tooLarge).path("type").asText()).isEqualTo("urn:flowyard:problem:payload-too-large");
    }

    @Test
    void concurrentRegistrationsOfOneNameGetConsecutiveVersions() throws Exception {
        String name = uniqueName("race");
        int threads = 8;
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            List<java.util.concurrent.Future<ResponseEntity<String>>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int attempts = i + 1;
                results.add(pool.submit(() -> {
                    start.await();
                    return postJson("/workflows", """
                            {"name": "%s", "tasks": [{"key": "a", "handler": "echo", "maxAttempts": %d}]}"""
                            .formatted(name, attempts));
                }));
            }
            start.countDown();
            List<Integer> versions = new ArrayList<>();
            for (var result : results) {
                ResponseEntity<String> response = result.get(60, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.CREATED);
                versions.add(json(response).path("version").asInt());
            }
            assertThat(versions).containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6, 7, 8);
        } finally {
            pool.shutdownNow();
        }
    }
}
