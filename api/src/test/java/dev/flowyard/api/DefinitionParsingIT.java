package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * How {@code POST /workflows} parses a definition body (ADR 0011, tests 0 and 1). Test 0 pinned the lenient behaviour
 * before the definition reader; these are the same cases under strict parsing.
 */
class DefinitionParsingIT extends PostgresIT {

    @Autowired
    private JdbcTemplate jdbc;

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

    // ---- Duplicate member names: every one is a 400 naming the path ----

    @Test
    void aDuplicateRootMemberIsRefused() {
        assertProblem(register("{\"name\": \"%name\", \"name\": \"%name-b\", \"tasks\": [" + TASK + "]}"), 400,
                "name: duplicate field");
    }

    @Test
    void aDuplicateTaskMemberBeforeEveryComponentWasSeenIsRefused() {
        assertProblem(register(withTask("{\"key\": \"a\", \"key\": \"b\", \"handler\": \"echo\"}")), 400,
                "tasks[0].key: duplicate field");
    }

    @Test
    void aDuplicateTaskMemberAfterEveryComponentWasSeenIsRefused() {
        ResponseEntity<String> response = register(withTask("{\"key\": \"a\", \"handler\": \"echo\", \"dependsOn\": [], "
                + "\"input\": 1, \"maxAttempts\": 2, \"idempotencyKey\": \"{runId}:{taskKey}\", \"backoffMillis\": 1, "
                + "\"maxBackoffMillis\": 2, \"timeoutMillis\": 3, \"fanOut\": null, \"maxAttempts\": 4}"));
        assertProblem(response, 400, "tasks[0].maxAttempts: duplicate field");
    }

    @Test
    void aDuplicateFanOutMemberAfterEveryComponentWasSeenIsRefused() {
        ResponseEntity<String> response = register("{\"name\": \"%name\", \"tasks\": [{\"key\": \"l\", \"handler\": "
                + "\"echo\"}, {\"key\": \"f\", \"handler\": \"echo\", \"fanOut\": {\"from\": \"l\", \"path\": \"$\", "
                + "\"maxItems\": 5, \"maxItems\": 7}}]}");
        assertProblem(response, 400, "tasks[1].fanOut.maxItems: duplicate field");
    }

    @Test
    void aDuplicateSchedulingMemberIsRefused() {
        assertProblem(register("{\"name\": \"%name\", \"tasks\": [" + TASK + "], "
                + "\"scheduling\": {\"tenant\": \"x\", \"tenant\": \"y\"}}"), 400, "scheduling.tenant: duplicate field");
    }

    @Test
    void aDuplicateInputMemberIsRefused() {
        assertProblem(register(withTask("{\"key\": \"a\", \"handler\": \"echo\", \"input\": {\"a\": [{\"m\": 1, "
                + "\"m\": 2}]}}")), 400, "tasks[0].input.a[0].m: duplicate field");
    }

    // ---- Scalar coercion: refused in the definition's own fields, input untouched ----

    @Test
    void numbersAndBooleansAreNotStrings() {
        assertProblem(register(withTask("{\"key\": 5, \"handler\": \"echo\"}")), 400,
                "tasks[0].key: invalid value for this field");
        assertProblem(register(withTask("{\"key\": 1.5, \"handler\": \"echo\"}")), 400,
                "tasks[0].key: invalid value for this field");
        assertProblem(register(withTask("{\"key\": \"a\", \"handler\": true}")), 400,
                "tasks[0].handler: invalid value for this field");
        assertProblem(register(withTask("{\"key\": \"a\", \"handler\": \"echo\", \"dependsOn\": [1]}")), 400,
                "tasks[0].dependsOn[0]: invalid value for this field");
    }

    @Test
    void stringsAreNotIntegers() {
        for (String value : new String[] {"\"4\"", "\"\""}) {
            ResponseEntity<String> response = register(withTask(
                    "{\"key\": \"a\", \"handler\": \"echo\", \"maxAttempts\": " + value + "}"));
            assertThat(response.getStatusCode().value()).as(value).isEqualTo(400);
            assertThat(json(response).path("detail").asText()).as(value).startsWith("tasks[0].maxAttempts: ");
        }
    }

    @Test
    void aFloatForAnIntegerIsRefused() {
        assertProblem(register(withTask("{\"key\": \"a\", \"handler\": \"echo\", \"maxAttempts\": 3.0}")), 400,
                "tasks[0].maxAttempts: invalid value for this field");
    }

    @Test
    void nullStillMeansAbsentForEveryOptionalMember() {
        JsonNode definition = stored(register("{\"name\": \"%name\", \"scheduling\": null, \"tasks\": [{\"key\": "
                + "\"a\", \"handler\": \"echo\", \"dependsOn\": null, \"input\": null, \"maxAttempts\": null, "
                + "\"idempotencyKey\": null, \"backoffMillis\": null, \"maxBackoffMillis\": null, \"timeoutMillis\": null, "
                + "\"fanOut\": null}, {\"key\": \"f\", \"handler\": \"echo\", \"fanOut\": {\"from\": \"a\", "
                + "\"path\": null, \"maxItems\": null}}]}"));
        assertThat(definition.path("tasks").get(0).path("maxAttempts").asInt()).isEqualTo(3);
        assertThat(definition.path("tasks").get(1).path("fanOut").path("path").asText()).isEqualTo("$");
        stored(register("{\"name\": \"%name\", \"scheduling\": {\"tenant\": null, \"priority\": null}, "
                + "\"tasks\": [" + TASK + "]}"));
    }

    @Test
    void inputKeepsAnyJsonValue() {
        JsonNode definition = stored(register(withTask("{\"key\": \"a\", \"handler\": \"echo\", \"input\": "
                + "{\"n\": \"4\", \"b\": true, \"x\": 9007199254740993, \"f\": 1.5}}")));
        JsonNode input = definition.path("tasks").get(0).path("input");
        assertThat(input.path("n").isTextual()).isTrue();
        assertThat(input.path("b").isBoolean()).isTrue();
        assertThat(input.path("x").toString()).isEqualTo("9007199254740993");
        assertThat(input.path("f").asDouble()).isEqualTo(1.5);
    }

    // ---- scheduling, $schema, media types ----

    @Test
    void anUnknownSchedulingMemberIsRefused() {
        assertProblem(register("{\"name\": \"%name\", \"tasks\": [" + TASK + "], "
                + "\"scheduling\": {\"tenent\": \"x\"}}"), 400, "scheduling.tenent: unknown field");
    }

    @Test
    void aStoredDefinitionWithAnUnknownSchedulingMemberStillReads() {
        String name = uniqueName("parse");
        stored(register("{\"name\": \"" + name + "\", \"tasks\": [" + TASK + "]}".replace("%name", name)));
        jdbc.update("UPDATE workflow_def SET definition = jsonb_set(definition, '{scheduling}', "
                + "'{\"tenant\": \"t\", \"later\": 1}') WHERE name = ?", name);
        ResponseEntity<String> run = postJson("/workflows/" + name + "/runs", "{}");
        assertThat(run.getStatusCode().value()).as(run.getBody()).isEqualTo(201);
    }

    @Test
    void aRootSchemaStringIsAcceptedAndNotStored() {
        String name = uniqueName("parse");
        ResponseEntity<String> first = postJson("/workflows", "{\"$schema\": \"../schema/x.json\", \"name\": \""
                + name + "\", \"tasks\": [" + TASK + "]}");
        assertThat(stored(first).has("$schema")).isFalse();
        ResponseEntity<String> again = postJson("/workflows", "{\"name\": \"" + name + "\", \"tasks\": [" + TASK + "]}");
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertProblem(register("{\"$schema\": 1, \"name\": \"%name\", \"tasks\": [" + TASK + "]}"), 400,
                "$schema: value has the wrong JSON type");
        assertProblem(register("{\"name\": \"%name\", \"tasks\": [{\"$schema\": \"x\", \"key\": \"a\", "
                + "\"handler\": \"echo\"}]}"), 400, "tasks[0].$schema: unknown field");
    }

    @Test
    void yamlIsAnUnsupportedMediaTypeWithAPointerToTheCompiler() {
        for (String type : new String[] {"application/yaml", "application/x-yaml", "text/yaml"}) {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(type));
            ResponseEntity<String> response = http.postForEntity("/workflows", new HttpEntity<>("name: x", headers),
                    String.class);
            assertProblem(response, 415, "POST /workflows takes application/json. Compile YAML with the flowyard CLI "
                    + "(flowyard compile or flowyard register), or paste it into the dashboard's Register page.");
        }
        HttpHeaders plain = new HttpHeaders();
        plain.setContentType(MediaType.TEXT_PLAIN);
        assertThat(json(http.postForEntity("/workflows", new HttpEntity<>("x", plain), String.class))
                .path("detail").asText()).startsWith("Content-Type 'text/plain");
    }

    @Test
    void aJsonSuffixMediaTypeIsStillAccepted() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.flowyard+json"));
        ResponseEntity<String> response = http.postForEntity("/workflows", new HttpEntity<>(
                withTask(TASK).replace("%name", uniqueName("parse")), headers), String.class);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(201);
    }

    @Test
    void contentAfterTheDefinitionIsRefused() {
        ResponseEntity<String> garbage = register(withTask(TASK) + " garbage");
        assertThat(garbage.getStatusCode().value()).isEqualTo(400);
        assertThat(json(garbage).path("detail").asText()).startsWith("body is not valid JSON (line 1, column ");
        assertProblem(register(withTask(TASK) + " {\"name\": \"x\"}"), 400, "unexpected content after the definition");
    }

    @Test
    void aDeclaredCharsetIsHonoured() {
        String name = uniqueName("parse");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/json;charset=ISO-8859-1"));
        byte[] latin1 = ("{\"name\": \"" + name + "\", \"tasks\": [{\"key\": \"a\", \"handler\": \"echo\", "
                + "\"input\": \"caf\u00e9\"}]}").getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        ResponseEntity<String> response = http.postForEntity("/workflows", new HttpEntity<>(latin1, headers),
                String.class);
        assertThat(stored(response).path("tasks").get(0).path("input").asText()).isEqualTo("caf\u00e9");
    }

    @Test
    void malformedBodiesKeepTheirDetails() {
        assertProblem(register("{\"name\": "), 400, "body is not valid JSON (line 1, column 10)");
        assertProblem(register(withTask("{\"key\": \"a\", \"handler\": \"echo\", \"depends_on\": []}")), 400,
                "tasks[0].depends_on: unknown field");
    }
}
