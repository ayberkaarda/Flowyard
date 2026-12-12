package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * How {@code POST /workflows} parses a definition body (ADR 0011, test 0): the behaviour before the definition reader,
 * pinned so that the change to strict parsing is visible case by case.
 */
class DefinitionParsingIT extends PostgresIT {

    private static final String TASK = "{\"key\": \"a\", \"handler\": \"echo\"}";

    private ResponseEntity<String> register(String body) {
        return postJson("/workflows", body.replace("%name", uniqueName("parse")));
    }

    private static String withTask(String task) {
        return "{\"name\": \"%name\", \"tasks\": [" + task + "]}";
    }

    private JsonNode stored(ResponseEntity<String> response) {
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
        return json(response).path("definition");
    }

    private void assertProblem(ResponseEntity<String> response, int status, String detail) {
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(status);
        assertThat(json(response).path("detail").asText()).isEqualTo(detail);
    }

    // ---- Duplicate member names ----

    @Test
    void aDuplicateRootMemberKeepsTheLastValue() {
        JsonNode definition = stored(register(
                "{\"name\": \"%name\", \"name\": \"%name-b\", \"tasks\": [" + TASK + "]}"));
        assertThat(definition.path("name").asText()).endsWith("-b");
    }

    @Test
    void aDuplicateTaskMemberBeforeEveryComponentWasSeenKeepsTheLastValue() {
        JsonNode definition = stored(register(withTask("{\"key\": \"a\", \"key\": \"b\", \"handler\": \"echo\"}")));
        assertThat(definition.path("tasks").get(0).path("key").asText()).isEqualTo("b");
    }

    @Test
    void aDuplicateTaskMemberAfterEveryComponentWasSeenIsAServerError() {
        ResponseEntity<String> response = register(withTask("{\"key\": \"a\", \"handler\": \"echo\", \"dependsOn\": [], "
                + "\"input\": 1, \"maxAttempts\": 2, \"idempotencyKey\": \"{runId}:{taskKey}\", \"backoffMillis\": 1, "
                + "\"maxBackoffMillis\": 2, \"timeoutMillis\": 3, \"fanOut\": null, \"maxAttempts\": 4}"));
        assertProblem(response, 500, "the request could not be processed");
    }

    @Test
    void aDuplicateFanOutMemberAfterEveryComponentWasSeenIsAServerError() {
        ResponseEntity<String> response = register("{\"name\": \"%name\", \"tasks\": [{\"key\": \"l\", \"handler\": "
                + "\"echo\"}, {\"key\": \"f\", \"handler\": \"echo\", \"fanOut\": {\"from\": \"l\", \"path\": \"$\", "
                + "\"maxItems\": 5, \"maxItems\": 7}}]}");
        assertProblem(response, 500, "the request could not be processed");
    }

    @Test
    void aDuplicateSchedulingMemberKeepsTheLastValue() {
        JsonNode definition = stored(register("{\"name\": \"%name\", \"tasks\": [" + TASK + "], "
                + "\"scheduling\": {\"tenant\": \"x\", \"tenant\": \"y\"}}"));
        assertThat(definition.path("scheduling").path("tenant").asText()).isEqualTo("y");
    }

    @Test
    void aDuplicateInputMemberKeepsTheLastValue() {
        JsonNode definition = stored(register(withTask(
                "{\"key\": \"a\", \"handler\": \"echo\", \"input\": {\"m\": 1, \"m\": 2}}")));
        assertThat(definition.path("tasks").get(0).path("input").toString()).isEqualTo("{\"m\":2}");
    }

    // ---- Scalar coercion ----

    @Test
    void numbersAndBooleansAreCoercedToStrings() {
        assertThat(stored(register(withTask("{\"key\": 5, \"handler\": \"echo\"}")))
                .path("tasks").get(0).path("key").asText()).isEqualTo("5");
        assertThat(stored(register(withTask("{\"key\": 1.5, \"handler\": \"echo\"}")))
                .path("tasks").get(0).path("key").asText()).isEqualTo("1.5");
        assertProblem(register(withTask("{\"key\": \"a\", \"handler\": true}")), 400,
                "tasks[0].handler: unknown handler 'true'; known handlers: [collect, echo, fail.randomly, http.call, sleep]");
    }

    @Test
    void stringsAreCoercedToIntegers() {
        assertThat(stored(register(withTask("{\"key\": \"a\", \"handler\": \"echo\", \"maxAttempts\": \"4\"}")))
                .path("tasks").get(0).path("maxAttempts").asInt()).isEqualTo(4);
        // The empty string binds as null, so the default applies.
        assertThat(stored(register(withTask("{\"key\": \"a\", \"handler\": \"echo\", \"maxAttempts\": \"\"}")))
                .path("tasks").get(0).path("maxAttempts").asInt()).isEqualTo(3);
    }

    @Test
    void aFloatForAnIntegerIsRefused() {
        assertProblem(register(withTask("{\"key\": \"a\", \"handler\": \"echo\", \"maxAttempts\": 3.0}")), 400,
                "tasks[0].maxAttempts: invalid value for this field");
    }

    // ---- scheduling, $schema, media types ----

    @Test
    void anUnknownSchedulingMemberIsIgnored() {
        JsonNode definition = stored(register("{\"name\": \"%name\", \"tasks\": [" + TASK + "], "
                + "\"scheduling\": {\"tenent\": \"x\"}}"));
        assertThat(definition.path("scheduling").toString()).isEqualTo("{}");
    }

    @Test
    void aSchemaMemberIsAnUnknownField() {
        assertProblem(register("{\"$schema\": \"x\", \"name\": \"%name\", \"tasks\": [" + TASK + "]}"), 400,
                "$schema: unknown field");
    }

    @Test
    void yamlIsAnUnsupportedMediaType() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/yaml"));
        ResponseEntity<String> response = http.postForEntity("/workflows", new HttpEntity<>("name: x", headers),
                String.class);
        assertProblem(response, 415, "Content-Type 'application/yaml;charset=UTF-8' is not supported.");
    }
}
