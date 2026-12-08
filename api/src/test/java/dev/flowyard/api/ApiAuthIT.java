package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Operator token on every application route, the open health probes and single-use stream tickets. Requests are
 * sent with a raw HTTP client so verb, path spelling and headers are exactly what is under test.
 */
class ApiAuthIT extends PostgresIT {

    private static final String UNAUTHORIZED = "urn:flowyard:problem:unauthorized";

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @LocalServerPort
    private int port;

    /** Status, headers and body of a response; an event stream's body is not read (it would never end). */
    private record Reply(int statusCode, java.net.http.HttpHeaders headers, String body) {
    }

    private Reply send(String method, String path, String authorization) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        HttpResponse<InputStream> response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            String body = response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")
                    ? "<event stream>" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return new Reply(response.statusCode(), response.headers(), body);
        }
    }

    private void assertUnauthorized(Reply response, String what) throws IOException {
        assertThat(response.statusCode()).as(what).isEqualTo(401);
        assertThat(response.headers().firstValue("WWW-Authenticate")).as(what).hasValue("Bearer");
        if (!response.body().isEmpty()) {
            assertThat(response.headers().firstValue("Content-Type")).as(what)
                    .hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
            JsonNode problem = mapper.readTree(response.body());
            assertThat(problem.path("type").asText()).as(what).isEqualTo(UNAUTHORIZED);
            assertThat(problem.path("status").asInt()).as(what).isEqualTo(401);
            assertThat(problem.has("detail")).as(what + ": no reason is given").isFalse();
        }
    }

    @Test
    void everyApplicationRouteRequiresTheToken() throws Exception {
        UUID id = UUID.randomUUID();
        List<String[]> routes = List.of(
                new String[] {"GET", "/workflows"},
                new String[] {"POST", "/workflows"},
                new String[] {"GET", "/workflows/demo"},
                new String[] {"GET", "/workflows/demo/versions/1"},
                // Body-less cross-site POST (no preflight): must not start a run.
                new String[] {"POST", "/workflows/demo/runs"},
                new String[] {"GET", "/runs"},
                new String[] {"GET", "/runs/" + id},
                new String[] {"POST", "/runs/" + id + "/cancel"},
                new String[] {"GET", "/tasks/" + id},
                new String[] {"GET", "/tasks/" + id + "/logs"},
                new String[] {"GET", "/dlq"},
                new String[] {"POST", "/dlq/" + id + "/requeue"},
                new String[] {"POST", "/events/tickets"},
                new String[] {"GET", "/no-such-route"},
                new String[] {"GET", "/actuator"},
                new String[] {"GET", "/actuator/info"},
                new String[] {"GET", "/actuator/env"},
                new String[] {"GET", "/actuator/health/db"},
                new String[] {"POST", "/actuator/health"});
        for (String[] route : routes) {
            assertUnauthorized(send(route[0], route[1], null), route[0] + " " + route[1]);
        }
    }

    @Test
    void verbAndPathVariantsDoNotBypassTheToken() throws Exception {
        for (String method : List.of("GET", "HEAD", "OPTIONS", "PUT", "PATCH", "DELETE", "POST")) {
            assertUnauthorized(send(method, "/runs", null), method + " /runs");
        }
        // Tomcat refuses TRACE itself (allowTrace=false) before any filter or controller runs.
        assertThat(send("TRACE", "/runs", null).statusCode()).isEqualTo(405);
        for (String path : List.of("/runs/", "/RUNS", "/Runs", "/%72uns", "/runs;x=1", "//runs", "/./runs",
                "/runs/../runs", "/actuator/health/", "/actuator/health;x=1", "/actuator/health/../info",
                "/actuator/%68ealth", "/ACTUATOR/health", "/actuator//health", "/events/", "/events;x=1")) {
            Reply response = send("GET", path, null);
            assertThat(response.statusCode()).as(path).isIn(400, 401);
            if (response.statusCode() == 401) {
                assertUnauthorized(response, path);
            }
        }
    }

    /** Trailing whitespace is not part of a header value (RFC 9110 OWS); Tomcat strips it before we see it. */
    @Test
    void malformedOrWrongTokensAreRejected() throws Exception {
        String sameLength = "x".repeat(TestAuth.TOKEN.length());
        for (String header : List.of("", "Bearer", "Bearer ", "Bearer  ", "Bearer " + sameLength,
                "Bearer " + TestAuth.TOKEN.substring(1), "Bearer " + TestAuth.TOKEN + "x",
                "Bearer  " + TestAuth.TOKEN, "Basic " + TestAuth.TOKEN,
                "Token " + TestAuth.TOKEN, TestAuth.TOKEN, "Bearer " + TestAuth.TOKEN.toUpperCase())) {
            assertUnauthorized(send("GET", "/runs", header), "Authorization: [" + header + "]");
        }
    }

    @Test
    void theTokenOpensTheRoutes() throws Exception {
        assertThat(send("GET", "/runs", "Bearer " + TestAuth.TOKEN).statusCode()).isEqualTo(200);
        // The scheme name is case-insensitive (RFC 9110).
        assertThat(send("GET", "/runs", "bearer " + TestAuth.TOKEN).statusCode()).isEqualTo(200);
        assertThat(send("GET", "/no-such-route", "Bearer " + TestAuth.TOKEN).statusCode()).isEqualTo(404);
    }

    @Test
    void healthProbesStayOpen() throws Exception {
        for (String path : List.of("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness")) {
            Reply response = send("GET", path, null);
            assertThat(response.statusCode()).as(path).isEqualTo(200);
            assertThat(response.body()).as(path).contains("\"status\":\"UP\"");
            // HEAD is answered like GET (status and headers, no body), as monitoring tools expect.
            assertThat(send("HEAD", path, null).statusCode()).as("HEAD " + path).isEqualTo(200);
        }
    }

    /** A ticket opens exactly GET /events: no other path that starts with it or normalises to another route. */
    @Test
    void ticketsOpenOnlyTheExactEventsPath() throws Exception {
        for (String path : List.of("/events/", "/events/x", "/events;x=1", "/events/../runs", "/eventsx",
                "/events/tickets", "/EVENTS")) {
            String ticket = SseTestClient.ticket(client, port, mapper);
            String separator = "?ticket=";
            assertUnauthorized(send("GET", path + separator + ticket, null), path + " with a valid ticket");
        }
    }

    @Test
    void ticketsAreIssuedOnlyWithTheTokenAndOpenOneStreamOnce() throws Exception {
        assertUnauthorized(send("POST", "/events/tickets", null), "ticket without token");

        Instant before = Instant.now();
        Reply issued = send("POST", "/events/tickets", "Bearer " + TestAuth.TOKEN);
        assertThat(issued.statusCode()).isEqualTo(201);
        JsonNode body = mapper.readTree(issued.body());
        String ticket = body.path("ticket").asText();
        assertThat(ticket).matches("[A-Za-z0-9_-]{32,}");
        Instant expiresAt = Instant.parse(body.path("expiresAt").asText());
        assertThat(expiresAt).isBetween(before.plusSeconds(25), Instant.now().plusSeconds(31));

        assertUnauthorized(send("GET", "/events", null), "stream without ticket");
        assertUnauthorized(send("GET", "/events?ticket=", null), "empty ticket");
        assertUnauthorized(send("GET", "/events?ticket=not-a-ticket", null), "unknown ticket");
        assertUnauthorized(send("GET", "/events?ticket=" + ticket.toUpperCase(), null), "altered ticket");

        try (SseTestClient stream = new SseTestClient(port, "/events", mapper)) {
            stream.awaitConnected();
            assertThat(stream.response.statusCode()).isEqualTo(200);
        }

        HttpRequest open = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/events?ticket=" + ticket))
                .GET().build();
        HttpResponse<InputStream> first = client.send(open, HttpResponse.BodyHandlers.ofInputStream());
        try {
            assertThat(first.statusCode()).isEqualTo(200);
            assertThat(first.headers().firstValue("Content-Type")).hasValueSatisfying(
                    type -> assertThat(type).startsWith("text/event-stream"));
        } finally {
            first.body().close();
        }
        assertUnauthorized(send("GET", "/events?ticket=" + ticket, null), "reused ticket");
    }
}
