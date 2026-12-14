package dev.flowyard.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * A raw client of the worker API for the tests (ADR 0012): sends exactly what it is given and validates every
 * request and response against the committed contract ({@link WorkerApiContract}), unless told not to (malformed
 * requests on purpose).
 */
final class WorkerClient {

    record Response(int status, JsonNode body, HttpHeaders headers) {

        String code() {
            return body == null ? null : body.path("code").asText(null);
        }

        String result() {
            return body == null ? null : body.path("result").asText(null);
        }
    }

    static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    final int port;
    final String token;
    UUID session;
    String workerId;
    boolean validate = true;

    WorkerClient(int port, String token) {
        this.port = port;
        this.token = token;
    }

    WorkerClient withSession(UUID session) {
        WorkerClient other = new WorkerClient(port, token);
        other.session = session;
        other.workerId = workerId;
        return other;
    }

    Response post(String path, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (session != null) {
            request.header("Flowyard-Session", session.toString());
        }
        try {
            if (validate && body != null && !body.isEmpty()) {
                WorkerApiContract.validateRequest(path, MAPPER.readTree(body));
            }
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode json = response.body() == null || response.body().isEmpty() ? null
                    : MAPPER.readTree(response.body());
            if (validate) {
                WorkerApiContract.validateResponse(path, response.statusCode(), json);
            }
            return new Response(response.statusCode(), json, response.headers());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    Response post(String path, JsonNode body) {
        return post(path, body.toString());
    }

    // ---- Protocol helpers ----

    /** Registers with the four handlers of the polyglot profile; keeps the session and worker id. */
    Response register(String instance, UUID incarnation, int concurrency) {
        return register(instance, incarnation, concurrency, List.of("collect", "echo", "fail.randomly", "sleep"));
    }

    Response register(String instance, UUID incarnation, int concurrency, List<String> handlers) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("protocol", 1);
        body.put("instance", instance);
        body.put("incarnation", incarnation.toString());
        body.put("kind", "test");
        body.put("version", "0.0.1");
        ArrayNode list = body.putArray("handlers");
        handlers.forEach(list::add);
        body.put("concurrency", concurrency);
        Response response = post("/worker/v1/sessions", body);
        if (response.status() == 201) {
            session = UUID.fromString(response.body().path("sessionId").asText());
            workerId = response.body().path("workerId").asText();
        }
        return response;
    }

    Response claim(int max) {
        return post("/worker/v1/claims", "{\"max\":" + max + "}");
    }

    Response reconcile(int max, List<UUID> held) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("max", max);
        body.put("reconcile", true);
        ArrayNode list = body.putArray("held");
        held.forEach(id -> list.add(id.toString()));
        return post("/worker/v1/claims", body);
    }

    Response heartbeat(List<JsonNode> tasks) {
        ObjectNode body = MAPPER.createObjectNode();
        ArrayNode leases = body.putArray("leases");
        for (JsonNode task : tasks) {
            leases.addObject().put("taskId", task.path("taskId").asText()).put("leaseToken",
                    task.path("leaseToken").asText());
        }
        return post("/worker/v1/heartbeats", body);
    }

    Response complete(JsonNode task, String outputJson) {
        return complete(task, outputJson, List.of());
    }

    /** Completes with log lines ({@code INFO}); no {@code logs} member when there are none. */
    Response complete(JsonNode task, String outputJson, List<String> messages) {
        String body = "{\"leaseToken\":\"" + task.path("leaseToken").asText() + "\",\"attempt\":"
                + task.path("attempt").asInt() + (outputJson == null ? "" : ",\"output\":" + outputJson)
                + (messages.isEmpty() ? "" : ",\"logs\":" + lines(messages)) + "}";
        return post("/worker/v1/tasks/" + task.path("taskId").asText() + "/complete", body);
    }

    Response fail(JsonNode task, String kind, String error) {
        return fail(task, kind, error, List.of());
    }

    Response fail(JsonNode task, String kind, String error, List<String> messages) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("leaseToken", task.path("leaseToken").asText());
        body.put("attempt", task.path("attempt").asInt());
        body.put("kind", kind);
        body.put("error", error);
        if (!messages.isEmpty()) {
            body.set("logs", lines(messages));
        }
        return post("/worker/v1/tasks/" + task.path("taskId").asText() + "/fail", body);
    }

    Response release(JsonNode task, String reason) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("leaseToken", task.path("leaseToken").asText());
        body.put("attempt", task.path("attempt").asInt());
        body.put("reason", reason);
        return post("/worker/v1/tasks/" + task.path("taskId").asText() + "/release", body);
    }

    private static ArrayNode lines(List<String> messages) {
        ArrayNode lines = MAPPER.createArrayNode();
        messages.forEach(m -> lines.addObject().put("level", "INFO").put("message", m));
        return lines;
    }

    Response logs(JsonNode task, List<String> messages) {
        return logs(task, null, messages);
    }

    /** A log batch with a number (feature {@code log-seq}), or without one. */
    Response logs(JsonNode task, Integer seq, List<String> messages) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("leaseToken", task.path("leaseToken").asText());
        body.put("attempt", task.path("attempt").asInt());
        if (seq != null) {
            body.put("seq", seq);
        }
        body.set("lines", lines(messages));
        return post("/worker/v1/tasks/" + task.path("taskId").asText() + "/logs", body);
    }

    Response fanIn(JsonNode task) {
        return post("/worker/v1/tasks/" + task.path("taskId").asText() + "/fan-in",
                "{\"leaseToken\":\"" + task.path("leaseToken").asText() + "\"}");
    }
}
