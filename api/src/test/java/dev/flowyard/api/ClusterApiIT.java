package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.leader.InstanceHeaderFilter;
import dev.flowyard.api.leader.Leadership;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@code GET /cluster} and {@code X-Flowyard-Instance} on a single replica (ADR 0007, Contract): the replica leads
 * within its first attempt, lists itself as leader, and stamps every authenticated response, never a rejected one.
 */
class ClusterApiIT extends PostgresIT {

    @Autowired
    private Leadership leadership;

    @Autowired
    private JdbcTemplate jdbc;

    @LocalServerPort
    private int port;

    private static List<String> fields(JsonNode data) {
        List<String> fields = new ArrayList<>();
        data.fieldNames().forEachRemaining(fields::add);
        return fields;
    }

    @Test
    void aSingleReplicaListsItselfAsLeader() {
        assertThat(leadership.isLeader()).isTrue();
        ResponseEntity<String> response = get("/cluster");
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode cluster = json(response);
        String me = leadership.instanceId();

        assertThat(fields(cluster)).containsExactly("servedBy", "leaderInstanceId", "term", "instances", "timing");
        assertThat(cluster.path("servedBy").asText()).isEqualTo(me);
        assertThat(cluster.path("leaderInstanceId").asText()).isEqualTo(me);
        JsonNode term = cluster.path("term");
        assertThat(fields(term)).containsExactly("epoch", "instanceId", "since");
        assertThat(term.path("epoch").asLong()).isEqualTo(
                jdbc.queryForObject("SELECT epoch FROM control_plane_leader", Long.class))
                .isEqualTo(leadership.term().epoch());
        assertThat(term.path("instanceId").asText()).isEqualTo(me);
        assertThat(term.path("since").asText()).isNotBlank();
        assertThat(cluster.path("instances")).singleElement().satisfies(instance -> {
            assertThat(fields(instance)).containsExactly("instanceId", "role", "connectedAt");
            assertThat(instance.path("instanceId").asText()).isEqualTo(me);
            assertThat(instance.path("role").asText()).isEqualTo("leader");
            assertThat(instance.path("connectedAt").asText()).isNotBlank();
        });
        JsonNode timing = cluster.path("timing");
        assertThat(fields(timing)).containsExactly("acquireIntervalMillis", "demoteAfterMillis",
                "sessionTimeoutMillis");
        assertThat(timing.path("acquireIntervalMillis").asLong()).isEqualTo(1000);
        assertThat(timing.path("demoteAfterMillis").asLong()).isEqualTo(4000);
        assertThat(timing.path("sessionTimeoutMillis").asLong()).isEqualTo(6000);
    }

    @Test
    void theInstanceHeaderIsOnAuthenticatedResponsesOnly() throws Exception {
        String me = leadership.instanceId();
        assertThat(get("/runs?size=1").getHeaders().getFirst(InstanceHeaderFilter.HEADER)).isEqualTo(me);
        assertThat(get("/runs/not-a-uuid").getHeaders().getFirst(InstanceHeaderFilter.HEADER)).isEqualTo(me);

        HttpClient client = HttpClient.newHttpClient();
        HttpResponse<String> rejected = client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/cluster")).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(rejected.statusCode()).isEqualTo(401);
        assertThat(rejected.headers().firstValue(InstanceHeaderFilter.HEADER)).isEmpty();
        HttpResponse<String> badTicket = client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/events?ticket=" + "A".repeat(43))).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(badTicket.statusCode()).isEqualTo(401);
        assertThat(badTicket.headers().firstValue(InstanceHeaderFilter.HEADER)).isEmpty();
        // The open health probe passes without authentication: it must not reveal the instance (container) id.
        HttpResponse<String> health = client.send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/actuator/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.headers().firstValue(InstanceHeaderFilter.HEADER)).isEmpty();
        // A stream opened with a ticket passed authentication: it carries the header.
        try (SseTestClient stream = new SseTestClient(port, "/events", mapper)) {
            assertThat(stream.response.headers().firstValue(InstanceHeaderFilter.HEADER)).hasValue(me);
        }
    }
}
