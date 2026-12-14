package dev.flowyard.conformance;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * A small HTTP proxy in front of the worker port (ADR 0012, C12 and C15): it forwards every call, and drops the first
 * responses of the calls it is told to (the connection is closed without an answer), so the call took effect but its
 * reply never arrived. It also counts the answers that were marked as replays.
 */
final class DropReplyProxy implements AutoCloseable {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final HttpServer server;
    private final int target;
    private final Map<String, Rule> rules = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> replays = new ConcurrentHashMap<>();

    /** Which answers of a call are dropped, how many are left to drop, and how many were. */
    private record Rule(Predicate<String> answer, AtomicInteger left, AtomicInteger dropped) {

        boolean drops(String text) {
            if (!answer.test(text) || left.getAndDecrement() <= 0) {
                return false;
            }
            dropped.incrementAndGet();
            return true;
        }
    }

    DropReplyProxy(int target) throws IOException {
        this.target = target;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::forward);
        server.start();
    }

    /** Drops the first {@code drops} replies of {@code call} (the last part of its path) whose body matches. */
    DropReplyProxy dropping(String call, int drops, Predicate<String> answer) {
        rules.put(call, new Rule(answer, new AtomicInteger(drops), new AtomicInteger()));
        return this;
    }

    /** The replies of {@code call} dropped so far. */
    int dropped(String call) {
        return rules.get(call).dropped().get();
    }

    /** The answers to {@code call} marked as a replay so far. */
    int replays(String call) {
        AtomicInteger count = replays.get(call);
        return count == null ? 0 : count.get();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void forward(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + target
                    + exchange.getRequestURI())).timeout(Duration.ofSeconds(30))
                    .method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(body));
            for (Map.Entry<String, List<String>> header : exchange.getRequestHeaders().entrySet()) {
                String name = header.getKey();
                if (List.of("authorization", "content-type", "flowyard-session", "traceparent")
                        .contains(name.toLowerCase(java.util.Locale.ROOT))) {
                    header.getValue().forEach(v -> request.header(name, v));
                }
            }
            HttpResponse<byte[]> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            String answer = new String(response.body(), java.nio.charset.StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getPath();
            String call = path.substring(path.lastIndexOf('/') + 1);
            if (answer.contains("\"replayed\":true")) {
                replays.computeIfAbsent(call, c -> new AtomicInteger()).incrementAndGet();
            }
            Rule rule = rules.get(call);
            if (rule != null && rule.drops(answer)) {
                // The call took effect; its reply is lost.
                return;
            }
            response.headers().firstValue("content-type").ifPresent(v -> exchange.getResponseHeaders().add(
                    "Content-Type", v));
            exchange.sendResponseHeaders(response.statusCode(), response.body().length == 0 ? -1
                    : response.body().length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response.body());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
