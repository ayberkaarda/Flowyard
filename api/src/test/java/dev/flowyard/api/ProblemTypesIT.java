package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** Errors raised by the framework (conversion, routing, media types) use the same problem types as our own. */
class ProblemTypesIT extends PostgresIT {

    private void assertProblem(ResponseEntity<String> response, int status, String type) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(json(response).path("type").asText()).isEqualTo(type);
        assertThat(json(response).path("status").asInt()).isEqualTo(status);
        assertThat(json(response).path("title").asText()).isNotBlank();
        assertThat(response.getBody()).doesNotContain("java.", "Failed to convert");
    }

    @Test
    void typeMismatchIsABadRequestProblem() {
        assertProblem(get("/runs/not-a-uuid"), 400, "urn:flowyard:problem:bad-request");
        assertProblem(get("/runs?page=abc"), 400, "urn:flowyard:problem:bad-request");
        assertProblem(get("/workflows/demo/versions/abc"), 400, "urn:flowyard:problem:bad-request");
        assertProblem(http.postForEntity("/dlq/x/requeue", null, String.class), 400,
                "urn:flowyard:problem:bad-request");
    }

    @Test
    void unknownRouteIsANotFoundProblem() {
        assertProblem(get("/no-such-route"), 404, "urn:flowyard:problem:not-found");
    }

    @Test
    void wrongVerbIsAMethodNotAllowedProblem() {
        assertProblem(http.exchange("/runs", HttpMethod.DELETE, null, String.class), 405,
                "urn:flowyard:problem:method-not-allowed");
    }

    @Test
    void wrongMediaTypeIsAnUnsupportedMediaTypeProblem() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.TEXT_PLAIN);
        assertProblem(http.postForEntity("/workflows", new HttpEntity<>("name: x", headers), String.class), 415,
                "urn:flowyard:problem:unsupported-media-type");
    }
}
