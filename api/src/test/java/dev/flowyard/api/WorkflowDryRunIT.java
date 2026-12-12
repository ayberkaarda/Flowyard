package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestTemplate;

/** {@code POST /workflows?dryRun=true} (ADR 0011, test 2). */
class WorkflowDryRunIT extends PostgresIT {

    @Autowired
    private JdbcTemplate jdbc;

    private static String definition(String name, String handler) {
        return "{\"name\": \"" + name + "\", \"tasks\": [{\"key\": \"a\", \"handler\": \"" + handler + "\"}]}";
    }

    private long rows() {
        return jdbc.queryForObject("SELECT count(*) FROM workflow_def", Long.class);
    }

    @Test
    void reportsTheOutcomeWithoutWriting() {
        String name = uniqueName("dry");
        long before = rows();
        JsonNode fresh = json(postJson("/workflows?dryRun=true", definition(name, "echo")));
        assertThat(fresh.path("outcome").asText()).isEqualTo("new-workflow");
        assertThat(fresh.path("version").asInt()).isEqualTo(1);
        assertThat(fresh.path("name").asText()).isEqualTo(name);
        assertThat(rows()).isEqualTo(before);

        JsonNode registered = json(postJson("/workflows", definition(name, "echo")));
        assertThat(fresh.path("definition")).isEqualTo(registered.path("definition"));

        long after = rows();
        JsonNode same = json(postJson("/workflows?dryRun=true", definition(name, "echo")));
        assertThat(same.path("outcome").asText()).isEqualTo("unchanged");
        assertThat(same.path("version").asInt()).isEqualTo(1);
        JsonNode changed = json(postJson("/workflows?dryRun=true", definition(name, "sleep")));
        assertThat(changed.path("outcome").asText()).isEqualTo("new-version");
        assertThat(changed.path("version").asInt()).isEqualTo(2);
        assertThat(rows()).isEqualTo(after);
    }

    @Test
    void theDefinitionIsTheStoredFormExactly() {
        String name = uniqueName("dry");
        String body = "{\"name\": \"" + name + "\", \"tasks\": [{\"key\": \"a\", \"handler\": \"echo\", "
                + "\"input\": {\"big\": 1.0E20, \"small\": 0.5}}]}";
        JsonNode dry = json(postJson("/workflows?dryRun=true", body)).path("definition");
        JsonNode stored = json(postJson("/workflows", body)).path("definition");
        assertThat(dry).isEqualTo(stored);
    }

    @Test
    void anInvalidDefinitionGetsTheSameProblemAsARegistration() {
        String body = definition(uniqueName("dry"), "teleport");
        ResponseEntity<String> dry = postJson("/workflows?dryRun=true", body);
        ResponseEntity<String> real = postJson("/workflows", body);
        assertThat(dry.getStatusCode().value()).isEqualTo(400);
        JsonNode dryProblem = json(dry);
        JsonNode realProblem = json(real);
        assertThat(dryProblem.path("violations")).isEqualTo(realProblem.path("violations"));
        assertThat(dryProblem.path("detail")).isEqualTo(realProblem.path("detail"));
    }

    @Test
    void anythingButTrueOrFalseIsRefusedAndWritesNothing() {
        for (String query : List.of("dryRun", "dryRun=", "dryRun=1", "dryRun=yes", "dryRun=TRUE",
                "dryRun=true&dryRun=true")) {
            String name = uniqueName("dry");
            long before = rows();
            ResponseEntity<String> response = postJson("/workflows?" + query, definition(name, "echo"));
            assertThat(response.getStatusCode().value()).as(query).isEqualTo(400);
            assertThat(json(response).path("detail").asText()).isEqualTo("dryRun must be true or false");
            assertThat(rows()).as(query).isEqualTo(before);
        }
        assertThat(postJson("/workflows?dryRun=false", definition(uniqueName("dry"), "echo"))
                .getStatusCode().value()).isEqualTo(201);
    }

    @Test
    void theTokenIsRequired() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        RestTemplate anonymous = new RestTemplate();
        anonymous.setErrorHandler(response -> false);
        ResponseEntity<String> response = anonymous.postForEntity(http.getRootUri() + "/workflows?dryRun=true",
                new HttpEntity<>(definition(uniqueName("dry"), "echo"), headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(401);
    }
}
