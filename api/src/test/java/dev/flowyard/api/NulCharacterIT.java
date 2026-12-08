package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * PostgreSQL jsonb cannot store U+0000. A definition or run params containing it are rejected up front with 400
 * and the offending path, instead of failing with 500 at the insert.
 */
class NulCharacterIT extends PostgresIT {

    /** The JSON escape for U+0000 (backslash, "u0000"), built without a Java escape sequence. */
    private static final String NUL = (char) 92 + "u0000";

    private static void assertInvalidCharacter(ResponseEntity<String> response, JsonNode body, String path) {
        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(body.path("type").asText()).as(response.getBody()).isEqualTo("urn:flowyard:problem:invalid-workflow");
        assertThat(body.path("violations").findValuesAsText("code")).contains("INVALID_CHARACTER");
        assertThat(body.path("violations").findValuesAsText("path")).contains(path);
    }

    @Test
    void nulInATaskInputIsRejected() {
        String name = uniqueName("nul");
        ResponseEntity<String> response = postJson("/workflows", """
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo", "input": {"msg": ["ok", "a%sb"]}}]}"""
                .formatted(name, NUL));
        assertInvalidCharacter(response, json(response), "tasks[0].input.msg[1]");
        assertThat(get("/workflows/" + name).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void nulInAnObjectKeyIsRejected() {
        ResponseEntity<String> response = postJson("/workflows", """
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo", "input": {"k%s": 1}}]}"""
                .formatted(uniqueName("nul"), NUL));
        assertInvalidCharacter(response, json(response), "tasks[0].input");
    }

    @Test
    void nulInRunParamsIsRejected() {
        String name = uniqueName("nul");
        assertThat(postJson("/workflows", """
                {"name": "%s", "tasks": [{"key": "a", "handler": "echo"}]}""".formatted(name)).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);

        ResponseEntity<String> response = postJson("/workflows/" + name + "/runs",
                "{\"params\": {\"day\": \"x" + NUL + "\"}}");

        assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).path("type").asText()).isEqualTo("urn:flowyard:problem:bad-request");
        assertThat(json(response).path("detail").asText()).contains("params.day");
    }
}
