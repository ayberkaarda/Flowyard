package dev.flowyard.worker.handler.builtin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.flowyard.worker.handler.TaskContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** http.call destination policy, manual redirects and header handling across origins. */
@Timeout(30)
class HttpCallDestinationTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer allowed;
    private HttpServer other;
    /** Request headers seen per path, as "Name: value" lines. */
    private final Map<String, String> seen = new ConcurrentHashMap<>();

    private TaskContext context(String input) throws IOException {
        return new TaskContext(UUID.randomUUID(), UUID.randomUUID(), "k", 1, "run:k", mapper.readTree(input),
                mapper.createObjectNode(), (level, message) -> { });
    }

    /** A handler that may reach the given hosts and CIDRs, everything else uses the default policy. */
    private HttpCallHandler handler(List<String> allowHosts, List<String> allowCidrs) {
        return new HttpCallHandler(new HttpCallProperties(allowHosts, allowCidrs, 5), mapper, 1024 * 1024);
    }

    private HttpCallHandler loopbackAllowed() {
        return handler(List.of(), List.of("127.0.0.1/32"));
    }

    private static HttpServer server() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        return server;
    }

    private static String base(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void recordHeaders(HttpServer server, String path) {
        server.createContext(path, exchange -> {
            StringBuilder lines = new StringBuilder();
            exchange.getRequestHeaders().forEach((name, values) -> lines.append(name.toLowerCase(java.util.Locale.ROOT)).append(": ")
                    .append(String.join(",", values)).append('\n'));
            seen.put(path, exchange.getRequestMethod() + "\n" + lines);
            byte[] body = "{\"ok\": true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    private static void redirect(HttpServer server, String path, int status, String location) {
        server.createContext(path, exchange -> {
            exchange.getResponseHeaders().add("Location", location);
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
    }

    @BeforeEach
    void startServers() throws IOException {
        allowed = server();
        other = server();
    }

    @AfterEach
    void stopServers() {
        allowed.stop(0);
        other.stop(0);
    }

    @Test
    void blocksLoopbackPrivateAndMetadataAddressesByDefault() {
        HttpCallHandler handler = handler(List.of(), List.of());
        for (String url : List.of(base(allowed) + "/x", "http://10.1.2.3/", "http://169.254.169.254/latest/meta-data/",
                "http://192.168.1.1/", "http://172.16.0.1/", "http://100.64.0.1/", "http://0.0.0.0/",
                "http://[::1]/", "http://[fd00::1]/", "http://[fe80::1]/", "http://[::ffff:127.0.0.1]/",
                "http://224.0.0.1/", "http://2130706433/", "https://[::ffff:a9fe:a9fe]/",
                "http://[64:ff9b::a9fe:a9fe]/", "http://[2002:c0a8:101::1]/", "http://198.18.0.1/",
                "http://255.255.255.255/")) {
            assertThatThrownBy(() -> handler.handle(context("{\"url\": \"%s\", \"timeoutMillis\": 2000}"
                    .formatted(url))))
                    .as(url)
                    .hasMessageContaining("blocked")
                    .hasMessageContaining("flowyard.worker.http.allow");
        }
    }

    @Test
    void shortIpv4FormsAreRefusedAsWell() {
        // java.net.URI does not accept "127.1" as a host at all, so the call never gets as far as resolving it.
        assertThatThrownBy(() -> handler(List.of(), List.of()).handle(context("{\"url\": \"http://127.1/\"}")))
                .hasMessageContaining("no valid host");
    }

    @Test
    void blocksIpv6TransitionAddressesThatCanCarryInternalIpv4() {
        HttpCallHandler handler = handler(List.of(), List.of());
        for (String url : List.of("http://[::ffff:0:127.0.0.1]/", "http://[::ffff:0:a9fe:a9fe]/",
                "http://[64:ff9b:1::a9fe:a9fe]/", "http://[64:ff9b:1:ffff::1]/",
                "http://[2001:0:4136:e378:8000:63bf:3fff:fdd2]/", "http://[2001:db8:1::5efe:7f00:1]/",
                "http://[2001:db8:1:0:200:5efe:a00:1]/")) {
            assertThatThrownBy(() -> handler.handle(context("{\"url\": \"%s\", \"timeoutMillis\": 2000}"
                    .formatted(url))))
                    .as(url)
                    .hasMessageContaining("blocked");
        }
    }

    @Test
    void httpsToHttpDowngradeIsNotFollowed() {
        URI secure = URI.create("https://a.example/x");
        assertThatThrownBy(() -> HttpCallHandler.checkRedirect(secure, URI.create("http://a.example/y"), 302, false))
                .hasMessageContaining("https to http");
        assertThatThrownBy(() -> HttpCallHandler.checkRedirect(secure, URI.create("http://b.example/y"), 307, true))
                .hasMessageContaining("https to http");
    }

    @Test
    void a307Or308ToAnotherOriginDoesNotCarryTheBody() throws Exception {
        recordHeaders(other, "/sink");
        redirect(allowed, "/post-307", 307, base(other) + "/sink");
        redirect(allowed, "/post-308", 308, base(other) + "/sink");
        HttpCallHandler handler = loopbackAllowed();
        for (String path : List.of("/post-307", "/post-308")) {
            assertThatThrownBy(() -> handler.handle(context(
                    "{\"url\": \"%s%s\", \"method\": \"POST\", \"body\": {\"secret\": \"body-marker\"}}"
                            .formatted(base(allowed), path))))
                    .as(path)
                    .hasMessageContaining("another origin");
        }
        assertThat(seen).doesNotContainKey("/sink");
        // Without a body the same redirect is followed, and within the origin the body is kept.
        recordHeaders(allowed, "/same-sink");
        redirect(allowed, "/post-same", 307, "/same-sink");
        handler.handle(context("{\"url\": \"%s/post-307\"}".formatted(base(allowed))));
        assertThat(seen).containsKey("/sink");
        handler.handle(context("{\"url\": \"%s/post-same\", \"method\": \"POST\", \"body\": \"x\"}"
                .formatted(base(allowed))));
        assertThat(seen.get("/same-sink")).startsWith("POST");
    }

    @Test
    void blocksAHostNameThatResolvesToLoopback() {
        HttpCallHandler handler = handler(List.of(), List.of());
        String url = "http://localhost:" + allowed.getAddress().getPort() + "/x";
        assertThatThrownBy(() -> handler.handle(context("{\"url\": \"%s\", \"timeoutMillis\": 2000}".formatted(url))))
                .hasMessageContaining("blocked")
                .hasMessageContaining("localhost");
    }

    @Test
    void blocksARedirectFromAnAllowedHostToABlockedOne() {
        redirect(allowed, "/to-metadata", 302, "http://169.254.169.254/latest/meta-data/");
        redirect(allowed, "/to-private", 307, "http://10.0.0.7/admin");
        HttpCallHandler handler = loopbackAllowed();
        assertThatThrownBy(() -> handler.handle(context("{\"url\": \"%s/to-metadata\", \"timeoutMillis\": 2000}"
                .formatted(base(allowed))))).hasMessageContaining("blocked").hasMessageContaining("169.254.169.254");
        assertThatThrownBy(() -> handler.handle(context(
                "{\"url\": \"%s/to-private\", \"method\": \"DELETE\", \"timeoutMillis\": 2000}"
                        .formatted(base(allowed))))).hasMessageContaining("blocked").hasMessageContaining("10.0.0.7");
    }

    @Test
    void allowlistedTargetWorks() throws Exception {
        recordHeaders(allowed, "/ok");
        JsonNode out = loopbackAllowed().handle(context("{\"url\": \"%s/ok\"}".formatted(base(allowed))));
        assertThat(out.path("status").asInt()).isEqualTo(200);
        assertThat(out.path("body").path("ok").asBoolean()).isTrue();

        JsonNode byName = handler(List.of("127.0.0.1"), List.of()).handle(context("{\"url\": \"%s/ok\"}"
                .formatted(base(allowed))));
        assertThat(byName.path("status").asInt()).isEqualTo(200);
    }

    @Test
    void crossOriginRedirectDropsAuthorHeadersAndSameOriginKeepsThem() throws Exception {
        recordHeaders(allowed, "/same");
        recordHeaders(other, "/cross");
        redirect(allowed, "/go-same", 302, "/same");
        redirect(allowed, "/go-cross", 302, base(other) + "/cross");
        String headers = "\"headers\": {\"X-Trace\": \"t1\", \"Authorization\": \"Bearer secret\", "
                + "\"Cookie\": \"session=1\", \"Accept\": \"application/json\"}";
        HttpCallHandler handler = loopbackAllowed();

        handler.handle(context("{\"url\": \"%s/go-same\", %s}".formatted(base(allowed), headers)));
        assertThat(seen.get("/same")).contains("x-trace: t1").contains("authorization: Bearer secret")
                .contains("idempotency-key: run:k");

        handler.handle(context("{\"url\": \"%s/go-cross\", %s}".formatted(base(allowed), headers)));
        assertThat(seen.get("/cross")).doesNotContain("x-trace").doesNotContain("authorization")
                .doesNotContain("cookie").doesNotContain("idempotency-key")
                .contains("accept: application/json");
    }

    @Test
    void theAddressIsCheckedWhenTheConnectionResolvesItSoDnsRebindingCannotSlipThrough() throws Exception {
        // First answer public (passes the up-front check), every later one loopback (the connection).
        java.util.concurrent.atomic.AtomicInteger lookups = new java.util.concurrent.atomic.AtomicInteger();
        HttpDestinationPolicy rebinding = new HttpDestinationPolicy(List.of(), List.of(), host -> host.equals("rebind.test")
                ? new java.net.InetAddress[] {java.net.InetAddress.getByName(lookups.getAndIncrement() == 0
                        ? "93.184.216.34" : "127.0.0.1")}
                : java.net.InetAddress.getAllByName(host));
        HttpCallHandler handler = new HttpCallHandler(rebinding, 5, mapper, 1024);
        String url = "http://rebind.test:" + allowed.getAddress().getPort() + "/x";
        assertThatThrownBy(() -> handler.handle(context("{\"url\": \"%s\", \"timeoutMillis\": 2000}".formatted(url))))
                .hasMessageContaining("blocked").hasMessageContaining("127.0.0.1");
        assertThat(lookups.get()).isEqualTo(2);
    }

    @Test
    void anAllowlistedHostNameMayResolveToAnInternalAddress() throws Exception {
        recordHeaders(allowed, "/ok");
        HttpDestinationPolicy internal = new HttpDestinationPolicy(List.of("Internal.Test"), List.of(),
                host -> host.equals("internal.test") ? new java.net.InetAddress[] {
                        java.net.InetAddress.getByName("127.0.0.1")} : java.net.InetAddress.getAllByName(host));
        HttpCallHandler handler = new HttpCallHandler(internal, 5, mapper, 1024);
        JsonNode out = handler.handle(context("{\"url\": \"http://internal.test:%d/ok\"}"
                .formatted(allowed.getAddress().getPort())));
        assertThat(out.path("status").asInt()).isEqualTo(200);
        assertThat(seen.get("/ok")).contains("host: internal.test:");
    }

    @Test
    void socketTimeoutsSurfaceAsTheTimeoutOfTheExchange() throws Exception {
        HttpServer slow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slow.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        slow.start();
        slow.createContext("/slow-headers", exchange -> {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException ignored) {
                // Client gave up.
            }
            exchange.close();
        });
        slow.createContext("/slow-body", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try {
                exchange.getResponseBody().write("{\"partial\":".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                Thread.sleep(3000);
            } catch (InterruptedException | IOException ignored) {
                // Client gave up.
            }
            exchange.close();
        });
        // The overall-deadline watchdog fires far too late here: the socket read timeout must end the exchange.
        HttpCallHandler socketOnly = new HttpCallHandler(
                new HttpDestinationPolicy(List.of(), List.of("127.0.0.1/32"), java.net.InetAddress::getAllByName),
                5, mapper, 1024, 60_000);
        try {
            for (String path : List.of("/slow-headers", "/slow-body")) {
                long start = System.nanoTime();
                assertThatThrownBy(() -> socketOnly.handle(context(
                        "{\"url\": \"%s%s\", \"timeoutMillis\": 400}".formatted(base(slow), path))))
                        .as(path)
                        .isInstanceOf(java.net.http.HttpTimeoutException.class)
                        .hasMessageContaining("timed out after 400 ms");
                assertThat(System.nanoTime() - start).as(path).isLessThan(2_000_000_000L);
            }
        } finally {
            slow.stop(0);
        }
    }

    @Test
    void redirectsAreLimited() {
        redirect(allowed, "/loop", 302, "/loop");
        assertThatThrownBy(() -> loopbackAllowed().handle(context("{\"url\": \"%s/loop\"}".formatted(base(allowed)))))
                .hasMessageContaining("too many redirects");
    }

    @Test
    void binaryAndNulBodiesAreStoredAsBase64() throws Exception {
        allowed.createContext("/nul", exchange -> {
            byte[] body = "a\u0000b".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        allowed.createContext("/json-nul", exchange -> {
            byte[] body = "{\"v\": \"a\\u0000b\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        JsonNode out = loopbackAllowed().handle(context("{\"url\": \"%s/nul\"}".formatted(base(allowed))));
        assertThat(out.path("bodyEncoding").asText()).isEqualTo("base64");
        assertThat(out.path("body").asText()).isEqualTo("YQBi");

        JsonNode json = loopbackAllowed().handle(context("{\"url\": \"%s/json-nul\"}".formatted(base(allowed))));
        assertThat(json.path("body").isTextual()).isTrue();
        assertThat(json.path("body").asText()).isEqualTo("{\"v\": \"a\\u0000b\"}");
        assertThat(json.path("body").asText()).doesNotContain("\u0000");
    }
}
