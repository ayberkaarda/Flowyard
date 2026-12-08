package dev.flowyard.worker.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.worker.handler.builtin.EchoHandler;
import dev.flowyard.worker.handler.builtin.FailRandomlyHandler;
import dev.flowyard.worker.handler.builtin.HttpCallHandler;
import dev.flowyard.worker.handler.builtin.HttpCallProperties;
import dev.flowyard.worker.handler.builtin.SleepHandler;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

class BuiltInHandlersTest {

    /** The test servers listen on loopback, which http.call refuses unless allowed. */
    private static final HttpCallProperties LOOPBACK_ALLOWED =
            new HttpCallProperties(List.of(), List.of("127.0.0.1/32"), 5);

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> logLines = new ArrayList<>();

    private TaskContext context(String input) throws IOException {
        return new TaskContext(UUID.randomUUID(), UUID.randomUUID(), "k", 1, "run:k",
                input == null ? mapper.nullNode() : mapper.readTree(input), mapper.createObjectNode(),
                (level, message) -> logLines.add(level + " " + message));
    }

    @Test
    void echoReturnsTheInput() throws Exception {
        assertThat(new EchoHandler().handle(context("{\"a\": [1, 2]}"))).isEqualTo(mapper.readTree("{\"a\":[1,2]}"));
        assertThat(logLines).containsExactly("INFO echo");
    }

    @Test
    void sleepWaitsAndValidatesMillis() throws Exception {
        long start = System.nanoTime();
        JsonNode out = new SleepHandler().handle(context("{\"millis\": 50}"));
        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(50_000_000L);
        assertThat(out.path("sleptMillis").asLong()).isEqualTo(50);

        assertThatThrownBy(() -> new SleepHandler().handle(context("{}"))).hasMessageContaining("input.millis");
        assertThatThrownBy(() -> new SleepHandler().handle(context("{\"millis\": -1}")))
                .hasMessageContaining("between 0 and");
        assertThatThrownBy(() -> new SleepHandler().handle(context("{\"millis\": \"10\"}")))
                .hasMessageContaining("integer");
    }

    @Test
    void failRandomlyFollowsTheInjectedRandomSource() throws Exception {
        RandomGenerator fixed = new RandomGenerator() {
            private final double[] rolls = {0.1, 0.9};
            private int next;

            @Override
            public long nextLong() {
                throw new UnsupportedOperationException();
            }

            @Override
            public double nextDouble() {
                return rolls[next++ % rolls.length];
            }
        };
        FailRandomlyHandler handler = new FailRandomlyHandler(fixed);

        assertThatThrownBy(() -> handler.handle(context("{\"p\": 0.5}")))
                .isInstanceOf(FailRandomlyHandler.RandomFailureException.class)
                .hasMessageContaining("p=0.5");
        assertThat(handler.handle(context("{\"p\": 0.5}")).path("failed").asBoolean()).isFalse();

        FailRandomlyHandler seeded = new FailRandomlyHandler(new Random(7));
        assertThat(seeded.handle(context("{\"p\": 0.0}")).path("failed").asBoolean()).isFalse();
        assertThatThrownBy(() -> seeded.handle(context("{\"p\": 1.0}")))
                .isInstanceOf(FailRandomlyHandler.RandomFailureException.class);
        assertThatThrownBy(() -> seeded.handle(context("{\"p\": 1.5}"))).hasMessageContaining("between 0 and 1");
        assertThatThrownBy(() -> seeded.handle(context("{\"p\": \"x\"}"))).hasMessageContaining("number");
    }

    @Test
    void httpCallSendsMethodBodyAndIdempotencyKey() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ok", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.set(exchange.getRequestMethod() + " " + exchange.getRequestHeaders().getFirst("Idempotency-Key")
                    + " " + exchange.getRequestHeaders().getFirst("Content-Type") + " "
                    + exchange.getRequestHeaders().getFirst("X-Trace") + " " + body);
            byte[] response = "{\"received\": true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(201, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/broken", exchange -> {
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            HttpCallHandler handler = new HttpCallHandler(LOOPBACK_ALLOWED, mapper, 1024 * 1024);

            JsonNode out = handler.handle(context("""
                    {"method": "post", "url": "%s/ok", "body": {"n": 1}, "headers": {"X-Trace": "t1"},
                     "timeoutMillis": 5000}""".formatted(base)));

            assertThat(seen.get()).isEqualTo("POST run:k application/json t1 {\"n\":1}");
            assertThat(out.path("status").asInt()).isEqualTo(201);
            assertThat(out.path("body").path("received").asBoolean()).isTrue();

            assertThatThrownBy(() -> handler.handle(context("{\"url\": \"%s/broken\"}".formatted(base))))
                    .hasMessageContaining("returned HTTP 503");
            assertThatThrownBy(() -> handler.handle(context("{\"url\": \"ftp://example.org\"}")))
                    .hasMessageContaining("http or https");
            assertThatThrownBy(() -> handler.handle(context("{\"url\": \"%s/ok\", \"method\": \"BREW\"}"
                    .formatted(base)))).hasMessageContaining("not supported");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void httpCallCapsTheBodyAndBoundsTheWholeExchange() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/big", exchange -> {
            byte[] response = ("{\"data\": \"" + "x".repeat(5000) + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/slow-body", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try {
                exchange.getResponseBody().write("{\"partial\":".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                Thread.sleep(3000);
                exchange.getResponseBody().write("1}".getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException | IOException ignored) {
                // Client gave up.
            }
            exchange.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            HttpCallHandler capped = new HttpCallHandler(LOOPBACK_ALLOWED, mapper, 1000);

            JsonNode out = capped.handle(context("{\"url\": \"%s/big\"}".formatted(base)));
            assertThat(out.path("truncated").asBoolean()).isTrue();
            assertThat(out.path("body").isTextual()).isTrue();
            assertThat(out.path("body").asText()).hasSize(1000).startsWith("{\"data\": \"xxx");

            long start = System.nanoTime();
            assertThatThrownBy(() -> capped.handle(context(
                    "{\"url\": \"%s/slow-body\", \"timeoutMillis\": 400}".formatted(base))))
                    .isInstanceOf(java.net.http.HttpTimeoutException.class)
                    .hasMessageContaining("timed out after 400 ms");
            assertThat(System.nanoTime() - start).isLessThan(2_000_000_000L);
        } finally {
            server.stop(0);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ComponentScan(basePackageClasses = EchoHandler.class)
    static class HandlerBeans {

        @Bean
        RandomGenerator random() {
            return new Random(1);
        }

        @Bean
        HttpCallProperties httpCallProperties() {
            return HttpCallProperties.defaults();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }

    @Test
    void registryDiscoversEveryBuiltInByAnnotation() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext(HandlerBeans.class)) {
            HandlerRegistry registry = new HandlerRegistry(List.copyOf(ctx.getBeansOfType(Handler.class).values()));
            assertThat(registry.names()).containsExactlyInAnyOrderElementsOf(BuiltInHandlers.NAMES);
            assertThat(registry.find(BuiltInHandlers.HTTP_CALL)).containsInstanceOf(HttpCallHandler.class);
            assertThat(registry.find("teleport")).isEmpty();
        }
    }

    @TaskHandler("dup")
    static class First implements Handler {
        @Override
        public JsonNode handle(TaskContext context) {
            return null;
        }
    }

    @TaskHandler("dup")
    static class Second implements Handler {
        @Override
        public JsonNode handle(TaskContext context) {
            return null;
        }
    }

    @Test
    void registryRejectsDuplicateAndUnnamedHandlers() {
        assertThatThrownBy(() -> new HandlerRegistry(List.of(new First(), new Second())))
                .hasMessageContaining("handler name 'dup' is used by both");
        Handler unnamed = context -> null;
        assertThatThrownBy(() -> new HandlerRegistry(List.of(unnamed))).hasMessageContaining("no @TaskHandler");
        assertThat(HandlerRegistry.of(Map.of("x", unnamed)).find("x")).contains(unnamed);
    }
}
