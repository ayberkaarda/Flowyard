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
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A small HTTP proxy in front of the worker port (ADR 0012, C12): it forwards every call, and drops the response of
 * the first claims that returned tasks (the connection is closed without an answer), so the claim committed but its
 * reply never arrived.
 */
final class DropClaimProxy implements AutoCloseable {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final HttpServer server;
    private final int target;
    private final AtomicInteger toDrop;
    final AtomicInteger dropped = new AtomicInteger();

    DropClaimProxy(int target, int drops) throws IOException {
        this.target = target;
        this.toDrop = new AtomicInteger(drops);
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::forward);
        server.start();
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
            if (exchange.getRequestURI().getPath().endsWith("/claims") && answer.contains("\"taskId\"")
                    && toDrop.getAndDecrement() > 0) {
                dropped.incrementAndGet();
                // The claim committed; its reply is lost.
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
