package dev.flowyard.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** Minimal server-sent events client for tests: reads the stream on a thread and records every event and comment. */
final class SseTestClient implements AutoCloseable {

    /** One received event with the local time its blank terminating line was read. */
    record Event(long id, String name, JsonNode data, Instant receivedAt) {
    }

    private final ObjectMapper mapper;
    private final InputStream body;
    private final List<Event> events = new CopyOnWriteArrayList<>();
    private final List<String> comments = new CopyOnWriteArrayList<>();
    private final CountDownLatch connected = new CountDownLatch(1);
    private final Thread reader;
    final HttpResponse<InputStream> response;

    SseTestClient(int port, String pathAndQuery, ObjectMapper mapper) throws IOException, InterruptedException {
        this.mapper = mapper;
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        String ticket = ticket(client, port, mapper);
        String url = "http://localhost:" + port + pathAndQuery + (pathAndQuery.contains("?") ? "&" : "?")
                + "ticket=" + ticket;
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .header("Accept", "text/event-stream")
                .GET()
                .build();
        response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        body = response.body();
        reader = Thread.ofVirtual().start(this::read);
    }

    /** A fresh single-use stream ticket, like the web client gets before every (re)connect. */
    static String ticket(HttpClient client, int port, ObjectMapper mapper) throws IOException, InterruptedException {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/events/tickets"))
                .header("Authorization", "Bearer " + TestAuth.TOKEN)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 201) {
            throw new AssertionError("ticket request failed: " + response.statusCode() + " " + response.body());
        }
        return mapper.readTree(response.body()).path("ticket").asText();
    }

    private void read() {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            long id = -1;
            String name = null;
            StringBuilder data = new StringBuilder();
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isEmpty()) {
                    if (name != null) {
                        events.add(new Event(id, name, mapper.readTree(data.toString()), Instant.now()));
                    }
                    id = -1;
                    name = null;
                    data.setLength(0);
                } else if (line.startsWith(":")) {
                    comments.add(line.substring(1).strip());
                    connected.countDown();
                } else if (line.startsWith("id: ")) {
                    id = Long.parseLong(line.substring(4));
                } else if (line.startsWith("event: ")) {
                    name = line.substring(7);
                } else if (line.startsWith("data: ")) {
                    data.append(line.substring(6));
                }
            }
        } catch (IOException e) {
            // Stream closed.
        }
    }

    /** Waits for the server's initial comment, i.e. the subscription is registered. */
    void awaitConnected() throws InterruptedException {
        if (!connected.await(10, TimeUnit.SECONDS)) {
            throw new AssertionError("event stream did not open; status " + response.statusCode());
        }
    }

    List<Event> events() {
        return new ArrayList<>(events);
    }

    List<String> comments() {
        return new ArrayList<>(comments);
    }

    /** Waits until an event matches, failing after {@code timeout}. */
    Event await(Duration timeout, Predicate<Event> condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (Event event : events) {
                if (condition.test(event)) {
                    return event;
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("no matching event within " + timeout + "; got " + events);
    }

    boolean isOpen() {
        return reader.isAlive();
    }

    @Override
    public void close() throws IOException {
        body.close();
    }
}
