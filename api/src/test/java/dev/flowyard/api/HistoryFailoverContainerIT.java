package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * ADR 0009 test 24: two API replicas and two workers; the API leader is killed during a 500-task run. The new leader
 * sequences the backlog: the stored order equals the order computed offline from a copy of every committed inbox row,
 * the fold of the history equals the rows, and {@code flowyard_history_inbox_oldest_seconds} on the new leader is
 * below 2 s within 10 s of its term.
 */
@Tag("container")
@Timeout(600)
class HistoryFailoverContainerIT {

    private static final String TOKEN = "history-failover-operator-token-0123456789";
    private static final Network NETWORK = Network.newNetwork();
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK).withNetworkAliases("postgres");
    private static final List<GenericContainer<?>> CONTAINERS = new ArrayList<>();

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final DockerClient docker = DockerClientFactory.instance().client();

    @AfterAll
    static void stopAll() {
        CONTAINERS.forEach(c -> {
            try {
                c.stop();
            } catch (RuntimeException e) {
                // best effort
            }
        });
        POSTGRES.stop();
    }

    private static Path jar(String property) {
        Path jar = Path.of(System.getProperty(property, "missing"));
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException(property + " not found; run through the containerTest Gradle task");
        }
        return jar;
    }

    private static Map<String, String> database() {
        return Map.of("FLOWYARD_DB_URL", "jdbc:postgresql://postgres:5432/" + POSTGRES.getDatabaseName(),
                "FLOWYARD_DB_USER", POSTGRES.getUsername(), "FLOWYARD_DB_PASSWORD", POSTGRES.getPassword());
    }

    private static GenericContainer<?> api(String id) {
        Map<String, String> env = new HashMap<>(database());
        env.putAll(Map.of("FLOWYARD_INSTANCE_ID", id, "FLOWYARD_API_TOKEN", TOKEN,
                "JAVA_TOOL_OPTIONS", "-Xmx320m -XX:TieredStopAtLevel=1"));
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse("eclipse-temurin:21-jre"))
                .withNetwork(NETWORK).withNetworkAliases(id)
                .withCopyFileToContainer(MountableFile.forHostPath(jar("flowyard.api-jar")), "/app/api.jar")
                .withEnv(env).withExposedPorts(8080, 9464)
                .withCommand("java", "-jar", "/app/api.jar")
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("api." + id)))
                .waitingFor(Wait.forHttp("/actuator/health").forPort(8080).forStatusCode(200)
                        .withStartupTimeout(Duration.ofSeconds(180)));
        CONTAINERS.add(container);
        container.start();
        return container;
    }

    private static GenericContainer<?> worker(String id) {
        Map<String, String> env = new HashMap<>(database());
        env.putAll(Map.of("FLOWYARD_WORKER_ID", id, "FLOWYARD_WORKER_CONCURRENCY", "4",
                "FLOWYARD_WORKER_MAX_POLL_INTERVAL", "300ms", "JAVA_TOOL_OPTIONS", "-Xmx256m"));
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse("eclipse-temurin:21-jre"))
                .withNetwork(NETWORK)
                .withCopyFileToContainer(MountableFile.forHostPath(jar("flowyard.worker-jar")), "/app/worker.jar")
                .withEnv(env).withCommand("java", "-XX:TieredStopAtLevel=1", "-jar", "/app/worker.jar")
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("worker." + id)))
                .waitingFor(Wait.forLogMessage(".*Claim loop started.*", 1).withStartupTimeout(Duration.ofSeconds(180)));
        CONTAINERS.add(container);
        container.start();
        return container;
    }

    private HttpResponse<String> call(GenericContainer<?> api, String method, String path, String body)
            throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://" + api.getHost() + ":"
                        + api.getMappedPort(8080) + path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + TOKEN).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private String leader(GenericContainer<?> api) {
        try {
            HttpResponse<String> r = call(api, "GET", "/cluster", null);
            if (r.statusCode() != 200) {
                return null;
            }
            JsonNode leader = mapper.readTree(r.body()).path("leaderInstanceId");
            return leader.isTextual() ? leader.asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private Double inboxOldest(GenericContainer<?> api) {
        try {
            HttpResponse<String> r = client.send(HttpRequest.newBuilder(URI.create("http://" + api.getHost() + ":"
                    + api.getMappedPort(9464) + "/actuator/prometheus")).timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.ofString());
            Matcher m = Pattern.compile("(?m)^flowyard_history_inbox_oldest_seconds(?:\\{[^}]*})? (\\S+)$")
                    .matcher(r.body());
            return m.find() ? Double.parseDouble(m.group(1)) : null;
        } catch (Exception e) {
            return null;
        }
    }

    @Test
    void theNewLeaderSequencesTheBacklogInTheOfflineOrder() throws Exception {
        POSTGRES.start();
        GenericContainer<?> api1 = api("api-1");
        GenericContainer<?> api2 = api("api-2");
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(c, true));
            jdbc.execute("""
                    CREATE TABLE inbox_copy AS SELECT * FROM run_history_inbox WITH NO DATA;
                    CREATE FUNCTION copy_inbox() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN INSERT INTO inbox_copy SELECT NEW.*; RETURN NULL; END $$;
                    CREATE TRIGGER copy_inbox AFTER INSERT ON run_history_inbox FOR EACH ROW EXECUTE FUNCTION copy_inbox();
                    """);
            worker("w1");
            worker("w2");
            String leaderId = await(Duration.ofSeconds(30), () -> leader(api1));
            GenericContainer<?> leader = leaderId.equals("api-1") ? api1 : api2;
            GenericContainer<?> survivor = leader == api1 ? api2 : api1;
            StringBuilder tasks = new StringBuilder("{\"key\": \"t0\", \"handler\": \"sleep\", \"input\": {\"millis\": 10}}");
            for (int i = 1; i < 500; i++) {
                tasks.append(", {\"key\": \"t").append(i).append("\", \"handler\": \"sleep\", \"input\": {\"millis\": 10}")
                        .append(i % 5 == 0 ? ", \"dependsOn\": [\"t" + (i - 1) + "\"]" : "").append('}');
            }
            assertThat(call(survivor, "POST", "/workflows", "{\"name\": \"hfail\", \"tasks\": [" + tasks + "]}")
                    .statusCode()).isEqualTo(201);
            HttpResponse<String> created = call(survivor, "POST", "/workflows/hfail/runs", "{}");
            UUID run = UUID.fromString(mapper.readTree(created.body()).path("id").asText());
            await(Duration.ofSeconds(60), () -> jdbc.queryForObject("SELECT count(*) FROM task_instance "
                    + "WHERE run_id = ? AND state = 'SUCCEEDED'", Long.class, run) > 50 ? true : null);
            docker.killContainerCmd(leader.getContainerId()).withSignal("KILL").exec();
            String survivorId = leader == api1 ? "api-2" : "api-1";
            await(Duration.ofSeconds(30), () -> survivorId.equals(leader(survivor)) ? true : null);
            long termStart = System.nanoTime();
            Double oldest = await(Duration.ofSeconds(10), () -> {
                Double v = inboxOldest(survivor);
                return v != null && v < 2 ? v : null;
            });
            assertThat(Duration.ofNanos(System.nanoTime() - termStart)).isLessThan(Duration.ofSeconds(10));
            assertThat(oldest).isLessThan(2.0);
            await(Duration.ofSeconds(180), () -> {
                JsonNode page = page(survivor, run);
                return page != null && page.path("complete").asBoolean() ? true : null;
            });
            List<Map<String, Object>> copy = jdbc.queryForList("SELECT xid::text AS xid, id FROM inbox_copy "
                    + "WHERE run_id = ?", run);
            Map<String, Long> last = new HashMap<>();
            copy.forEach(r -> last.merge((String) r.get("xid"), (Long) r.get("id"), Math::max));
            List<Long> offline = copy.stream().sorted(Comparator
                    .comparing((Map<String, Object> r) -> last.get((String) r.get("xid")))
                    .thenComparing(r -> (Long) r.get("id"))).map(r -> (Long) r.get("id")).toList();
            assertThat(jdbc.queryForList("SELECT inbox_id FROM run_history WHERE run_id = ? ORDER BY seq", Long.class,
                    run)).isEqualTo(offline);
            // Fold equals rows: the last snapshot equals GET /runs/{id}.
            JsonNode history = page(survivor, run);
            JsonNode snapshot = mapper.readTree(call(survivor, "GET", "/runs/" + run + "/history/snapshot?tx="
                    + history.path("lastTx").asLong(), null).body());
            JsonNode rows = mapper.readTree(call(survivor, "GET", "/runs/" + run, null).body());
            assertThat(snapshot.path("runState").asText()).isEqualTo(rows.path("state").asText());
            Map<String, String> folded = new HashMap<>();
            snapshot.path("tasks").forEach(t -> folded.put(t.path("key").asText(), t.path("state").asText() + "/"
                    + t.path("attempt").asInt() + "/" + t.path("workerId").asText()));
            Map<String, String> actual = new HashMap<>();
            rows.path("tasks").forEach(t -> actual.put(t.path("key").asText(), t.path("state").asText() + "/"
                    + t.path("attempt").asInt() + "/" + t.path("workerId").asText()));
            assertThat(folded).isEqualTo(actual);
        }
    }

    private JsonNode page(GenericContainer<?> api, UUID run) {
        try {
            HttpResponse<String> r = call(api, "GET", "/runs/" + run + "/history?limit=1&afterSeq=1000000000", null);
            return r.statusCode() == 200 ? mapper.readTree(r.body()) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static <T> T await(Duration timeout, java.util.function.Supplier<T> probe) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            T value = probe.get();
            if (value != null) {
                return value;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("timed out after " + timeout);
    }

    @SuppressWarnings("unused")
    private static void unused() throws SQLException {
    }
}
