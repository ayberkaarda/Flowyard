package dev.flowyard.common.telemetry;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * The management port: a small HTTP server, separate from the application server, that serves the Prometheus
 * scrape at {@code GET /actuator/prometheus} and nothing else. It is not behind the operator token and must not be
 * published outside the deployment's private network (see docs/observability.md).
 *
 * <p>Separate from the application server on purpose: the application port's routes and authentication stay
 * exactly as they are (the actuator there still serves only health and info), and the metrics port can be bound and
 * firewalled on its own.
 */
public final class MetricsServer {

    public static final String PATH = "/actuator/prometheus";
    private static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private final HttpServer server;

    /** Binds {@code port} (0 picks a free one) on all interfaces; call {@link #start()} to serve. */
    public MetricsServer(int port, Supplier<String> scrape) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 16);
        server.createContext("/", exchange -> handle(exchange, scrape));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    }

    private static void handle(HttpExchange exchange, Supplier<String> scrape) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getRawPath();
            String method = exchange.getRequestMethod();
            if (!PATH.equals(path)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            byte[] body = scrape.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", CONTENT_TYPE);
            if ("HEAD".equals(method)) {
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
    }

    /** The bound port (useful when constructed with 0). */
    public int port() {
        return server.getAddress().getPort();
    }
}
