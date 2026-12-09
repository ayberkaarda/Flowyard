package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Triggers across a failover end to end (ADR 0008, test 20): the API boot jar in containers with a trigger every 2 s
 * ({@code min-cron-interval} 2 s), default leader timing.
 *
 * <ol>
 *   <li>SIGKILL of the leader between slots;</li>
 *   <li>{@code docker pause} of the next leader after it locked a trigger row (a test hook holds that unit);</li>
 *   <li>afterwards every slot of the window has exactly one row and none is SKIPPED or CATCH_UP, the paused
 *       replica's transaction is gone and it fires nothing after unpausing;</li>
 *   <li>a webhook sent through each replica and through the dashboard's nginx yields one run per distinct request,
 *       and the proxy only forwards the exact path.</li>
 * </ol>
 */
@Tag("container")
class TriggerFailoverContainerIT {

    private static final Logger log = LoggerFactory.getLogger(TriggerFailoverContainerIT.class);

    private static final String TOKEN = "trigger-failover-operator-token-0123456789";
    private static final String KEY = "dHJpZ2dlci1mYWlsb3Zlci1rZXktMDEyMzQ1Njc4OWE=";

    private static final Network NETWORK = Network.newNetwork();
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres");
    private static final List<GenericContainer<?>> CONTAINERS = new ArrayList<>();

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final DockerClient docker = DockerClientFactory.instance().client();

    @AfterAll
    static void stopAll() {
        CONTAINERS.forEach(container -> {
            try {
                container.stop();
            } catch (RuntimeException e) {
                log.warn("could not stop {}: {}", container.getContainerName(), e.getMessage());
            }
        });
        POSTGRES.stop();
    }

    private static Path apiJar() {
        Path jar = Path.of(System.getProperty("flowyard.api-jar", "missing"));
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("flowyard.api-jar not found at " + jar + "; run through the "
                    + "containerTest Gradle task");
        }
        return jar;
    }

    private static GenericContainer<?> api(String id) {
        Map<String, String> env = new HashMap<>(Map.of(
                "FLOWYARD_DB_URL", "jdbc:postgresql://postgres:5432/" + POSTGRES.getDatabaseName(),
                "FLOWYARD_DB_USER", POSTGRES.getUsername(),
                "FLOWYARD_DB_PASSWORD", POSTGRES.getPassword(),
                "FLOWYARD_INSTANCE_ID", id,
                "FLOWYARD_API_TOKEN", TOKEN,
                "FLOWYARD_TRIGGERS_SECRET_KEY", KEY,
                "FLOWYARD_TRIGGERS_MIN_CRON_INTERVAL", "2s",
                "FLOWYARD_TRIGGERS_TESTING_HOLD_AFTER_LOCK", "4s",
                "JAVA_TOOL_OPTIONS", "-Xmx320m -XX:TieredStopAtLevel=1"));
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse("eclipse-temurin:21-jre"))
                .withNetwork(NETWORK)
                .withNetworkAliases(id, "api")
                .withCopyFileToContainer(MountableFile.forHostPath(apiJar()), "/app/api.jar")
                .withEnv(env)
                .withExposedPorts(8080)
                .withCommand("java", "-jar", "/app/api.jar")
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("api." + id)))
                .waitingFor(Wait.forHttp("/actuator/health").forPort(8080).forStatusCode(200)
                        .withStartupTimeout(Duration.ofSeconds(180)));
        CONTAINERS.add(container);
        container.start();
        return container;
    }

    private static GenericContainer<?> proxy() {
        GenericContainer<?> nginx = new GenericContainer<>(DockerImageName.parse("nginx:1.30.8-alpine"))
                .withNetwork(NETWORK)
                .withCopyFileToContainer(MountableFile.forHostPath(Path.of("..", "web", "nginx.conf")
                        .toAbsolutePath().normalize()), "/etc/nginx/conf.d/default.conf")
                .withExposedPorts(80)
                .waitingFor(Wait.forListeningPort());
        CONTAINERS.add(nginx);
        nginx.start();
        return nginx;
    }

    private static String base(GenericContainer<?> container, int port) {
        return "http://" + container.getHost() + ":" + container.getMappedPort(port);
    }

    private HttpResponse<String> call(GenericContainer<?> api, String method, String path, String body)
            throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base(api, 8080) + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + TOKEN)
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode cluster(GenericContainer<?> api) {
        try {
            HttpResponse<String> response = call(api, "GET", "/cluster", null);
            return response.statusCode() == 200 ? mapper.readTree(response.body()) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static <T> T query(String sql, Object... params) {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                s.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = s.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                @SuppressWarnings("unchecked")
                T value = (T) rs.getObject(1);
                return value;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Map<String, Object>> rows(String sql, Object... params) {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()); PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                s.setObject(i + 1, params[i]);
            }
            List<Map<String, Object>> result = new ArrayList<>();
            try (ResultSet rs = s.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new HashMap<>();
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                        row.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                    }
                    result.add(row);
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> T await(String what, Duration timeout, Supplier<T> probe) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            T value = probe.get();
            if (value != null && !Boolean.FALSE.equals(value)) {
                return value;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("timed out after " + timeout + " waiting for " + what);
    }

    private String leader(GenericContainer<?> any) throws InterruptedException {
        return await("a leader", Duration.ofSeconds(20), () -> {
            JsonNode c = cluster(any);
            return c == null || c.path("leaderInstanceId").isNull() ? null : c.path("leaderInstanceId").asText();
        });
    }

    private UUID trigger(GenericContainer<?> api, String name, String workflow) throws Exception {
        return UUID.fromString(createTrigger(api, name, workflow).path("id").asText());
    }

    private JsonNode createTrigger(GenericContainer<?> api, String name, String workflow) throws Exception {
        HttpResponse<String> created = call(api, "POST", "/triggers", """
                {"name": "%s", "kind": "CRON", "workflow": {"name": "%s"}, "cron": {"expression": "*/2 * * * * *",
                 "timezone": "UTC", "missedRunPolicy": "RUN_ALL", "catchUpLimit": 100}}""".formatted(name, workflow));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        return mapper.readTree(created.body());
    }

    /**
     * Every 2 s slot of the trigger in [from, to] has exactly one row, fired as SCHEDULE: the complete expected list
     * of slots (from rounded up to the next 2 s boundary) equals the observed one.
     */
    private void everySlotOnceOnTime(UUID trigger, Instant from, Instant to) {
        List<Map<String, Object>> slots = rows("""
                SELECT (extract(epoch FROM scheduled_for) * 1000)::bigint AS slot, count(*) AS n,
                       string_agg(source || '/' || outcome, ',') AS what
                FROM trigger_firing WHERE trigger_id = ? AND scheduled_for BETWEEN ? AND ?
                GROUP BY 1 ORDER BY 1""", trigger, java.sql.Timestamp.from(from), java.sql.Timestamp.from(to));
        List<Long> expected = new ArrayList<>();
        for (long slot = Math.ceilDiv(from.toEpochMilli(), 2000) * 2000; slot <= to.toEpochMilli(); slot += 2000) {
            expected.add(slot);
        }
        assertThat(slots.stream().map(r -> ((Number) r.get("slot")).longValue()).toList()).as("slots of " + trigger)
                .isEqualTo(expected);
        for (Map<String, Object> slot : slots) {
            assertThat(((Number) slot.get("n")).longValue()).as("rows of slot " + slot.get("slot")).isEqualTo(1);
            assertThat(slot.get("what")).as("slot " + slot.get("slot")).isEqualTo("SCHEDULE/STARTED");
        }
    }

    private static Instant dbNow() {
        Number millis = query("SELECT (extract(epoch FROM clock_timestamp()) * 1000)::bigint");
        return Instant.ofEpochMilli(millis.longValue());
    }

    private static String sign(String secret, String ts, String body) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "v1=" + HexFormat.of().formatHex(mac.doFinal((ts + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private HttpResponse<String> hook(String baseUrl, String path, String secret, String ts, String body)
            throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("X-Flowyard-Timestamp", ts)
                .header("X-Flowyard-Signature", sign(secret, ts, body))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Status of a raw request line through the proxy (no client normalizes the path). */
    private static int raw(GenericContainer<?> proxy, String method, String target) throws Exception {
        try (Socket socket = new Socket(proxy.getHost(), proxy.getMappedPort(80))) {
            OutputStream out = socket.getOutputStream();
            out.write((method + " " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n{}")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String status = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(),
                    StandardCharsets.US_ASCII)).readLine();
            return Integer.parseInt(status.split(" ")[1]);
        }
    }

    @Test
    @Timeout(900)
    void slotsSurviveAKilledAndAFrozenLeaderAndWebhooksWorkThroughEveryReplica() throws Exception {
        POSTGRES.start();
        GenericContainer<?> api1 = api("api-1");
        GenericContainer<?> api2 = api("api-2");
        assertThat(call(api1, "POST", "/workflows", """
                {"name": "tick", "tasks": [{"key": "a", "handler": "echo"}]}""").statusCode()).isEqualTo(201);
        UUID every2s = trigger(api1, "every-2s", "tick");
        Instant windowStart = dbNow().plusSeconds(2);

        // ---- 1. SIGKILL of the leader between two slots ----
        String leaderId = leader(api2);
        GenericContainer<?> leader = leaderId.equals("api-1") ? api1 : api2;
        GenericContainer<?> survivor = leader == api1 ? api2 : api1;
        String survivorId = leader == api1 ? "api-2" : "api-1";
        Thread.sleep(5_000);
        await("just after a slot", Duration.ofSeconds(5), () -> dbNow().toEpochMilli() % 2000 > 300
                && dbNow().toEpochMilli() % 2000 < 800 ? true : null);
        docker.killContainerCmd(leader.getContainerId()).withSignal("KILL").exec();
        log.info("SIGKILL leader {}", leaderId);
        await("the survivor to lead", Duration.ofSeconds(15), () -> {
            JsonNode c = cluster(survivor);
            return c != null && survivorId.equals(c.path("leaderInstanceId").asText()) ? true : null;
        });
        Thread.sleep(6_000);

        // ---- 2. The next leader frozen while it holds a trigger row ----
        GenericContainer<?> api3 = api("api-3");
        assertThat(leader(api3)).isEqualTo(survivorId);
        long frozenEpoch = cluster(api3).path("term").path("epoch").asLong();
        JsonNode heldTrigger = createTrigger(api3, "hold-me", "tick");
        UUID held = UUID.fromString(heldTrigger.path("id").asText());
        // The slot the frozen leader will hold: the first one of the trigger, known before anything is frozen.
        Instant heldFirst = Instant.parse(heldTrigger.path("cron").path("nextFireAt").asText());
        await("the survivor to hold a row", Duration.ofSeconds(20),
                () -> survivor.getLogs().contains("Test hook: holding trigger " + held) ? true : null);
        docker.pauseContainerCmd(survivor.getContainerId()).exec();
        Instant pausedAt = dbNow();
        log.info("Paused leader {} while it holds trigger {}", survivorId, held);
        await("api-3 to lead", Duration.ofSeconds(20), () -> {
            JsonNode c = cluster(api3);
            return c != null && "api-3".equals(c.path("leaderInstanceId").asText()) ? true : null;
        });
        await("the frozen transaction to end", Duration.ofSeconds(15), () -> query("""
                SELECT count(*) = 0 FROM pg_stat_activity WHERE state = 'idle in transaction'
                  AND backend_type = 'client backend' AND datname = current_database()"""));
        Thread.sleep(12_000);
        docker.unpauseContainerCmd(survivor.getContainerId()).exec();
        Instant unpausedAt = dbNow();
        Thread.sleep(8_000);
        Instant windowEnd = dbNow().minusSeconds(3);

        everySlotOnceOnTime(every2s, windowStart, windowEnd);
        everySlotOnceOnTime(held, heldFirst, windowEnd);
        assertThat(rows("SELECT outcome FROM trigger_firing WHERE outcome = 'SKIPPED' OR source = 'CATCH_UP'"))
                .isEmpty();
        assertThat(TriggerFailoverContainerIT.<Long>query("SELECT count(*) FROM trigger_firing WHERE leader_epoch = ? AND fired_at > ?",
                frozenEpoch, java.sql.Timestamp.from(unpausedAt))).as("rows by the unpaused former leader").isZero();
        Long maxDelay = query("""
                SELECT max(extract(epoch FROM fired_at - scheduled_for) * 1000)::bigint FROM trigger_firing
                WHERE scheduled_for BETWEEN ? AND ?""", java.sql.Timestamp.from(windowStart),
                java.sql.Timestamp.from(windowEnd));
        log.info("Largest fire delay in the window: {} ms (paused at {}, misfire threshold 60 s)", maxDelay, pausedAt);
        assertThat(maxDelay).isLessThan(60_000);

        // ---- 3. Webhooks through each replica and through the proxy ----
        HttpResponse<String> created = call(api3, "POST", "/triggers", """
                {"name": "push", "kind": "WEBHOOK", "workflow": {"name": "tick"},
                 "webhook": {"rateLimitPerMinute": 600}}""");
        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode hookTrigger = mapper.readTree(created.body());
        String hookId = hookTrigger.path("id").asText();
        String secret = hookTrigger.path("secret").asText();
        GenericContainer<?> nginx = proxy();
        String ts = Long.toString(dbNow().getEpochSecond());
        List<String> runs = new ArrayList<>();
        int i = 0;
        for (String target : List.of(base(survivor, 8080) + "/hooks/", base(api3, 8080) + "/hooks/",
                base(nginx, 80) + "/api/hooks/")) {
            String body = "{\"delivery\": " + (i++) + "}";
            HttpResponse<String> first = await("a webhook through " + target, Duration.ofSeconds(20), () -> {
                try {
                    HttpResponse<String> r = hook(target, hookId, secret, ts, body);
                    return r.statusCode() == 202 || r.statusCode() == 200 ? r : null;
                } catch (Exception e) {
                    return null;
                }
            });
            runs.add(mapper.readTree(first.body()).path("runId").asText());
            HttpResponse<String> replay = hook(base(nginx, 80) + "/api/hooks/", hookId, secret, ts, body);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertThat(mapper.readTree(replay.body()).path("runId").asText()).isEqualTo(runs.getLast());
        }
        assertThat(runs).doesNotHaveDuplicates().hasSize(3);
        assertThat(TriggerFailoverContainerIT.<Long>query("SELECT count(*) FROM trigger_firing WHERE trigger_id = ?::uuid", hookId))
                .isEqualTo(3L);

        assertThat(raw(nginx, "POST", "/api/hooks/" + hookId)).isEqualTo(401);
        for (String spelling : List.of("/api/hooks/" + hookId.toUpperCase(), "/api/hooks/" + hookId + "/",
                "/api/hooks/" + hookId + "?x=1", "/api/hooks/x/../" + hookId, "/api/hooks/%2F" + hookId,
                "/api/hooks/" + hookId + ";x=1", "/api/hooks/./" + hookId)) {
            assertThat(raw(nginx, "POST", spelling)).as(spelling).isIn(400, 404);
        }
        assertThat(raw(nginx, "GET", "/api/hooks/" + hookId)).isIn(403, 405);
    }
}
