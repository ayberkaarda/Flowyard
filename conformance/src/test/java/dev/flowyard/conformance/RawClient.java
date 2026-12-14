package dev.flowyard.conformance;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

/**
 * A raw worker API client for faults a well-behaved worker never produces (ADR 0012): duplicate completions, repeated
 * log batches and failures, a worker that keeps heartbeating without reporting.
 */
final class RawClient {

    record Response(int status, JsonNode body) {
    }

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private final int port;
    private UUID session;

    RawClient(int port) {
        this.port = port;
    }

    Response post(String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + Stack.WORKER_TOKEN)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (session != null) {
            request.header("Flowyard-Session", session.toString());
        }
        HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(),
                response.body().isEmpty() ? null : Stack.MAPPER.readTree(response.body()));
    }

    RawClient register(String instance) throws Exception {
        Response r = post("/worker/v1/sessions", "{\"protocol\":1,\"instance\":\"" + instance + "\",\"incarnation\":\""
                + UUID.randomUUID() + "\",\"kind\":\"raw\",\"handlers\":[\"echo\",\"sleep\",\"fail.randomly\","
                + "\"collect\"],\"concurrency\":4}");
        if (r.status() != 201) {
            throw new IllegalStateException("registration: " + r.status() + " " + r.body());
        }
        session = UUID.fromString(r.body().path("sessionId").asText());
        return this;
    }

    /** Claims until a task of {@code run} arrives. */
    JsonNode claimOf(UUID run, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Response r = post("/worker/v1/claims", "{\"max\":1}");
            for (JsonNode task : r.body().path("tasks")) {
                if (task.path("runId").asText().equals(run.toString())) {
                    return task;
                }
                complete(task, "null");
            }
            Thread.sleep(100);
        }
        throw new AssertionError("no task of run " + run);
    }

    Response complete(JsonNode task, String output) throws Exception {
        return post("/worker/v1/tasks/" + task.path("taskId").asText() + "/complete", "{\"leaseToken\":\""
                + task.path("leaseToken").asText() + "\",\"attempt\":" + task.path("attempt").asInt()
                + ",\"output\":" + output + "}");
    }

    Response logs(JsonNode task, int seq, String message) throws Exception {
        return post("/worker/v1/tasks/" + task.path("taskId").asText() + "/logs", "{\"leaseToken\":\""
                + task.path("leaseToken").asText() + "\",\"attempt\":" + task.path("attempt").asInt()
                + ",\"seq\":" + seq + ",\"lines\":[{\"level\":\"INFO\",\"message\":\"" + message + "\"}]}");
    }

    Response fail(JsonNode task, String error) throws Exception {
        return post("/worker/v1/tasks/" + task.path("taskId").asText() + "/fail", "{\"leaseToken\":\""
                + task.path("leaseToken").asText() + "\",\"attempt\":" + task.path("attempt").asInt()
                + ",\"kind\":\"handler_error\",\"error\":\"" + error + "\"}");
    }

    Response heartbeat(JsonNode task) throws Exception {
        return post("/worker/v1/heartbeats", "{\"leases\":[{\"taskId\":\"" + task.path("taskId").asText()
                + "\",\"leaseToken\":\"" + task.path("leaseToken").asText() + "\"}]}");
    }
}
