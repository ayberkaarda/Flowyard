package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;

/** {@code GET /workers} over HTTP with the worker API on: the answer's shape, real sessions, token and port. */
class WorkersApiIT extends WorkerApiITBase {

    @LocalServerPort
    private int port;

    private List<JsonNode> workers(String workerId) {
        ResponseEntity<String> response = http.getForEntity("/workers", String.class);
        assertThat(response.getStatusCode().value()).as(response.getBody()).isEqualTo(200);
        List<JsonNode> found = new ArrayList<>();
        json(response).path("workers").forEach(worker -> {
            if (worker.path("workerId").asText().equals(workerId)) {
                found.add(worker);
            }
        });
        return found;
    }

    private static List<String> fields(JsonNode node) {
        List<String> fields = new ArrayList<>();
        node.fieldNames().forEachRemaining(fields::add);
        return fields;
    }

    @Test
    void aSessionIsListedFromRegistrationToItsEnd() {
        WorkerClient client = registered("listed", 4);
        UUID run = startEchoTasks(2);
        JsonNode task = claimTaskOf(client, run);

        JsonNode answer = json(http.getForEntity("/workers", String.class));
        assertThat(fields(answer)).containsExactly("sampledAt", "truncated", "workers");
        assertThat(answer.path("truncated").isBoolean()).isTrue();
        assertThat(workers(client.workerId)).singleElement().satisfies(worker -> {
            assertThat(fields(worker)).containsExactly("workerId", "connection", "kind", "version", "credential",
                    "state", "duplicateId", "concurrency", "runningTasks", "handlers", "handlerCount", "startedAt", "lastSeenAt",
                    "lastSeenAgoMillis", "expiresAfterMillis", "endedAt");
            assertThat(worker.path("connection").asText()).isEqualTo("worker-api");
            assertThat(worker.path("kind").asText()).isEqualTo("test");
            assertThat(worker.path("version").asText()).isEqualTo("0.0.1");
            assertThat(worker.path("credential").asText()).isEqualTo(client.workerId.split(":")[0]);
            assertThat(worker.path("state").asText()).isEqualTo("live");
            assertThat(worker.path("duplicateId").asBoolean(true)).isFalse();
            assertThat(worker.path("concurrency").asInt()).isEqualTo(4);
            assertThat(worker.path("runningTasks").asInt(-1)).isEqualTo(1);
            assertThat(worker.path("handlers")).extracting(JsonNode::asText)
                    .containsExactly("collect", "echo", "fail.randomly", "sleep");
            assertThat(worker.path("startedAt").asText()).matches("\\d{4}-\\d\\d-\\d\\dT.*");
            assertThat(worker.path("expiresAfterMillis").asLong()).as("3 heartbeats of 2 s").isEqualTo(6000);
            assertThat(worker.get("endedAt").isNull()).isTrue();
        });

        assertThat(client.complete(task, "1").status()).isEqualTo(200);
        assertThat(workers(client.workerId).get(0).path("runningTasks").asInt(-1)).isZero();
        assertThat(client.post("/worker/v1/sessions/end", "{}").status()).isEqualTo(204);
        assertThat(workers(client.workerId)).singleElement().satisfies(worker -> {
            assertThat(worker.path("state").asText()).isEqualTo("ended");
            assertThat(worker.get("endedAt").isNull()).isFalse();
        });
    }

    @Test
    void aSilentSessionIsLostAndItsSuccessorReplacesIt() {
        WorkerClient client = registered("silent", 1);
        jdbc.update("UPDATE worker_session SET last_seen = now() - interval '1 minute' WHERE session_id = ?",
                client.session);
        assertThat(workers(client.workerId)).singleElement()
                .satisfies(worker -> assertThat(worker.path("state").asText()).isEqualTo("lost"));

        assertThat(new WorkerClient(workerPort.port(), client.token).register("w1", UUID.randomUUID(), 2).status())
                .isEqualTo(201);
        assertThat(workers(client.workerId)).singleElement().satisfies(worker -> {
            assertThat(worker.path("state").asText()).isEqualTo("live");
            assertThat(worker.path("concurrency").asInt()).isEqualTo(2);
        });
    }

    @Test
    void onlyTheOperatorPortWithTheOperatorTokenAnswers() throws Exception {
        String credential = newCredential("nosy");
        assertThat(status(port, null)).isEqualTo(401);
        assertThat(status(port, credential)).isEqualTo(401);
        assertThat(status(port, TestAuth.TOKEN)).isEqualTo(200);
        assertThat(status(workerPort.port(), credential)).isEqualTo(404);
        assertThat(status(workerPort.port(), TestAuth.TOKEN)).isEqualTo(404);
    }

    private static int status(int port, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/workers")).GET();
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
