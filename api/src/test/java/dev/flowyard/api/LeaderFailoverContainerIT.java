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
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.stream.Stream;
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
 * Failover of the control plane end to end (ADR 0007, test 15): the API boot jar in two containers, real workers and
 * PostgreSQL on one network, default leader timing (probe 1 s, demote after 4 s, session timeout 6 s, acquire 1 s).
 *
 * <ol>
 *   <li>SIGKILL: the worker holding a long task and the leader API are killed at once. The other replica leads within
 *       5 s, its reaper reclaims the task and the run succeeds; a stream on the survivor, opened with a ticket the
 *       killed replica issued, delivers {@code leader.changed} and {@code run.finished}.</li>
 *   <li>Pause (a frozen process, no FIN): a third replica takes over within session-timeout + acquire-interval; after
 *       unpausing, the old leader is a standby and no task was reclaimed twice.</li>
 *   <li>PostgreSQL restart: exactly one leader again and a new run succeeds.</li>
 * </ol>
 *
 * Handover times are measured on the database clock: the time read just before the failure against
 * {@code acquired_at} of the next term (lock handover) and against the first reclaim (work handover).
 */
@Tag("container")
class LeaderFailoverContainerIT {

    private static final Logger log = LoggerFactory.getLogger(LeaderFailoverContainerIT.class);

    private static final String TOKEN = "failover-test-operator-token-0123456789";
    private static final Duration LEASE = Duration.ofSeconds(3);
    private static final Duration HEARTBEAT = Duration.ofSeconds(1);
    private static final Duration SESSION_TIMEOUT = Duration.ofSeconds(6);
    private static final Duration ACQUIRE_INTERVAL = Duration.ofSeconds(1);

    /**
     * Slack allowed on top of the design bounds for container scheduling, scaled by {@code FLOWYARD_TEST_TIMING_FACTOR}
     * (default 1) on slow machines. The design bounds themselves (5 s for a dead leader, session-timeout +
     * acquire-interval = 7 s for a frozen one) are what docs/execution-model.md states.
     */
    private static final double TIMING_FACTOR = Double.parseDouble(
            System.getenv().getOrDefault("FLOWYARD_TEST_TIMING_FACTOR", "1"));
    private static final Duration SLACK = Duration.ofMillis((long) (2_000 * TIMING_FACTOR));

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

    private static Path jar(String property) {
        Path jar = Path.of(System.getProperty(property, "missing"));
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException(property + " not found at " + jar + "; run through the containerTest "
                    + "Gradle task");
        }
        return jar;
    }

    private static Map<String, String> database() {
        return Map.of(
                "FLOWYARD_DB_URL", "jdbc:postgresql://postgres:5432/" + POSTGRES.getDatabaseName(),
                "FLOWYARD_DB_USER", POSTGRES.getUsername(),
                "FLOWYARD_DB_PASSWORD", POSTGRES.getPassword());
    }

    private static GenericContainer<?> api(String id) {
        Map<String, String> env = new java.util.HashMap<>(database());
        env.putAll(Map.of(
                "FLOWYARD_INSTANCE_ID", id,
                "FLOWYARD_API_TOKEN", TOKEN,
                "FLOWYARD_SCHEDULER_REAPER_INTERVAL", "1s",
                "FLOWYARD_SCHEDULER_SWEEP_INTERVAL", "1s",
                "JAVA_TOOL_OPTIONS", "-Xmx320m -XX:TieredStopAtLevel=1"));
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse("eclipse-temurin:21-jre"))
                .withNetwork(NETWORK)
                .withNetworkAliases(id)
                .withCopyFileToContainer(MountableFile.forHostPath(jar("flowyard.api-jar")), "/app/api.jar")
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

    private static GenericContainer<?> worker(String id) {
        Map<String, String> env = new java.util.HashMap<>(database());
        env.putAll(Map.of(
                "FLOWYARD_WORKER_ID", id,
                "FLOWYARD_WORKER_CONCURRENCY", "2",
                "FLOWYARD_WORKER_LEASE_DURATION", LEASE.toMillis() + "ms",
                "FLOWYARD_WORKER_HEARTBEAT_INTERVAL", HEARTBEAT.toMillis() + "ms",
                "FLOWYARD_WORKER_MAX_POLL_INTERVAL", "300ms",
                "JAVA_TOOL_OPTIONS", "-Xmx256m"));
        GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse("eclipse-temurin:21-jre"))
                .withNetwork(NETWORK)
                .withCopyFileToContainer(MountableFile.forHostPath(jar("flowyard.worker-jar")), "/app/worker.jar")
                .withEnv(env)
                .withCommand("java", "-XX:TieredStopAtLevel=1", "-jar", "/app/worker.jar")
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("worker." + id)))
                .waitingFor(Wait.forLogMessage(".*Claim loop started.*", 1)
                        .withStartupTimeout(Duration.ofSeconds(180)));
        CONTAINERS.add(container);
        container.start();
        return container;
    }

    // ---- HTTP against one replica ----

    private static String base(GenericContainer<?> api) {
        return "http://" + api.getHost() + ":" + api.getMappedPort(8080);
    }

    private HttpResponse<String> call(GenericContainer<?> api, String method, String path, String body)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base(api) + path))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + TOKEN)
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode cluster(GenericContainer<?> api) {
        try {
            HttpResponse<String> response = call(api, "GET", "/cluster", null);
            return response.statusCode() == 200 ? mapper.readTree(response.body()) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private UUID startRun(GenericContainer<?> api, String workflow, int sleepMillis) throws Exception {
        String definition = """
                {"name": "%s", "tasks": [
                  {"key": "long", "handler": "sleep", "input": {"millis": %d}, "maxAttempts": 3,
                   "backoffMillis": 100, "maxBackoffMillis": 200},
                  {"key": "after", "handler": "echo", "input": {"ok": true}, "dependsOn": ["long"]}
                ]}""".formatted(workflow, sleepMillis);
        assertThat(call(api, "POST", "/workflows", definition).statusCode()).isEqualTo(201);
        HttpResponse<String> run = call(api, "POST", "/workflows/" + workflow + "/runs", "{}");
        assertThat(run.statusCode()).isEqualTo(201);
        return UUID.fromString(mapper.readTree(run.body()).path("id").asText());
    }

    // ---- Database (host side; only before PostgreSQL restarts) ----

    private static Connection db() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static <T> T query(String sql, Object... params) {
        try (Connection c = db(); PreparedStatement s = c.prepareStatement(sql)) {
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

    private static Timestamp dbNow() {
        return query("SELECT clock_timestamp()::timestamp");
    }

    private static <T> T await(String what, Duration timeout, Supplier<T> probe) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            T value = probe.get();
            if (value != null && !Boolean.FALSE.equals(value)) {
                return value;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("timed out after " + timeout + " waiting for " + what);
    }

    private static String runningWorker(UUID runId) {
        return query("SELECT worker_id FROM task_instance WHERE run_id = ? AND task_key = 'long' AND state = 'RUNNING'",
                runId);
    }

    private static String runState(UUID runId) {
        return query("SELECT state FROM run WHERE id = ?", runId);
    }

    private static long millisBetween(Timestamp from, Timestamp to) {
        return to.getTime() - from.getTime();
    }

    // ---- Event stream with a given ticket ----

    private List<String> openStream(GenericContainer<?> api, String ticket) throws Exception {
        List<String> lines = new CopyOnWriteArrayList<>();
        HttpResponse<Stream<String>> response = client.send(HttpRequest.newBuilder(
                        URI.create(base(api) + "/events?ticket=" + ticket)).header("Accept", "text/event-stream")
                .GET().build(), HttpResponse.BodyHandlers.ofLines());
        assertThat(response.statusCode()).as("stream opened with another replica's ticket").isEqualTo(200);
        Thread.ofVirtual().start(() -> {
            try (Stream<String> body = response.body()) {
                body.forEach(lines::add);
            } catch (RuntimeException e) {
                // stream ended
            }
        });
        return lines;
    }

    private static String eventData(List<String> lines, String event, String contains) {
        for (int i = 0; i + 1 < lines.size(); i++) {
            if (lines.get(i).equals("event: " + event) && lines.get(i + 1).startsWith("data: ")
                    && lines.get(i + 1).contains(contains)) {
                return lines.get(i + 1).substring(6);
            }
        }
        return null;
    }

    @Test
    @Timeout(900)
    void theControlPlaneSurvivesAKilledLeaderAFrozenLeaderAndADatabaseRestart() throws Exception {
        POSTGRES.start();
        GenericContainer<?> api1 = api("api-1");
        GenericContainer<?> api2 = api("api-2");
        GenericContainer<?> w1 = worker("w1");
        GenericContainer<?> w2 = worker("w2");

        // ---- 1. SIGKILL of the leader (and of the worker holding a task) ----
        JsonNode before = await("a leader", Duration.ofSeconds(10), () -> {
            JsonNode c = cluster(api2);
            return c != null && !c.path("leaderInstanceId").isNull() && c.path("instances").size() == 2 ? c : null;
        });
        String leaderId = before.path("leaderInstanceId").asText();
        GenericContainer<?> leader = leaderId.equals("api-1") ? api1 : api2;
        GenericContainer<?> survivor = leader == api1 ? api2 : api1;
        String survivorId = leader == api1 ? "api-2" : "api-1";
        long epochBefore = before.path("term").path("epoch").asLong();

        String ticket = mapper.readTree(call(leader, "POST", "/events/tickets", null).body()).path("ticket").asText();
        List<String> stream = openStream(survivor, ticket);
        UUID runId = startRun(leader, "failover-kill", 8_000);
        String victim = await("the long task to start", Duration.ofSeconds(30), () -> runningWorker(runId));
        GenericContainer<?> victimWorker = victim.equals("w1") ? w1 : w2;
        String survivingWorker = victim.equals("w1") ? "w2" : "w1";
        Thread.sleep(HEARTBEAT.toMillis() + 500);

        Timestamp killedAt = dbNow();
        docker.killContainerCmd(victimWorker.getContainerId()).withSignal("KILL").exec();
        docker.killContainerCmd(leader.getContainerId()).withSignal("KILL").exec();
        log.info("SIGKILL: worker {} and leader {}", victim, leaderId);

        await("the survivor to lead", Duration.ofSeconds(5).plus(SLACK), () -> {
            JsonNode c = cluster(survivor);
            return c != null && survivorId.equals(c.path("leaderInstanceId").asText()) ? c : null;
        });
        Timestamp acquiredAt = query("SELECT acquired_at::timestamp FROM control_plane_leader WHERE epoch = ?",
                epochBefore + 1);
        assertThat(acquiredAt).isNotNull();
        long lockHandover = millisBetween(killedAt, acquiredAt);
        assertThat(lockHandover).isLessThan(Duration.ofSeconds(5).plus(SLACK).toMillis());

        assertThat(await("the run to finish", Duration.ofSeconds(60), () -> {
            String state = runState(runId);
            return "RUNNING".equals(state) || "PENDING".equals(state) ? null : state;
        })).isEqualTo("SUCCEEDED");
        Timestamp reclaimedAt = query("SELECT min(l.ts)::timestamp FROM task_log l JOIN task_instance t "
                + "ON t.id = l.task_instance_id WHERE t.run_id = ? AND l.message LIKE '%lease expired on worker%'", runId);
        long workHandover = millisBetween(killedAt, reclaimedAt);
        assertThat(LeaderFailoverContainerIT.<Long>query("SELECT count(*) FROM task_log l JOIN task_instance t ON t.id = l.task_instance_id "
                + "WHERE t.run_id = ? AND l.message LIKE '%lease expired on worker " + victim + "%'", runId)).isEqualTo(1L);
        assertThat(LeaderFailoverContainerIT.<String>query("SELECT worker_id FROM task_instance WHERE run_id = ? AND task_key = 'long'",
                runId)).isEqualTo(survivingWorker);
        log.info("SIGKILL handover: lock {} ms (epoch {} -> {}), first reclaim {} ms after the kill (lease {} ms)",
                lockHandover, epochBefore, epochBefore + 1, workHandover, LEASE.toMillis());

        await("leader.changed on the survivor's stream", Duration.ofSeconds(10),
                () -> eventData(stream, "leader.changed", "\"instanceId\":\"" + survivorId + "\""));
        await("run.finished on the survivor's stream", Duration.ofSeconds(10),
                () -> eventData(stream, "run.finished", runId.toString()));

        // ---- 2. The leader frozen (docker pause: no FIN, the server ends its silent session) ----
        GenericContainer<?> api3 = api("api-3");
        GenericContainer<?> w3 = worker("w3");
        long epochFrozen = await("a two-replica cluster", Duration.ofSeconds(10), () -> {
            JsonNode c = cluster(api3);
            return c != null && c.path("instances").size() == 2 ? c.path("term").path("epoch").asLong() : null;
        });
        UUID frozenRun = startRun(api3, "failover-pause", 6_000);
        String holder = await("the long task to start", Duration.ofSeconds(30), () -> runningWorker(frozenRun));
        Thread.sleep(HEARTBEAT.toMillis() + 500);

        Timestamp pausedAt = dbNow();
        docker.killContainerCmd((holder.equals("w3") ? w3 : (holder.equals("w1") ? w1 : w2)).getContainerId())
                .withSignal("KILL").exec();
        docker.pauseContainerCmd(survivor.getContainerId()).exec();
        log.info("Paused leader {}; killed worker {}", survivorId, holder);
        await("api-3 to lead", SESSION_TIMEOUT.plus(ACQUIRE_INTERVAL).plus(SLACK).plusSeconds(5), () -> {
            JsonNode c = cluster(api3);
            return c != null && "api-3".equals(c.path("leaderInstanceId").asText()) ? c : null;
        });
        Timestamp frozenTakeover = query("SELECT acquired_at::timestamp FROM control_plane_leader WHERE epoch = ?",
                epochFrozen + 1);
        long pauseHandover = millisBetween(pausedAt, frozenTakeover);
        log.info("Pause handover: lock {} ms (bound session-timeout + acquire-interval = {} ms)", pauseHandover,
                SESSION_TIMEOUT.plus(ACQUIRE_INTERVAL).toMillis());
        // Design bound 7 s; the slack absorbs docker pause latency and container scheduling on slow CI.
        assertThat(pauseHandover).isLessThanOrEqualTo(SESSION_TIMEOUT.plus(ACQUIRE_INTERVAL).plus(SLACK).toMillis())
                .isGreaterThanOrEqualTo(SESSION_TIMEOUT.minusSeconds(2).toMillis());

        assertThat(await("the paused leader's run to finish", Duration.ofSeconds(60), () -> {
            String state = runState(frozenRun);
            return "RUNNING".equals(state) || "PENDING".equals(state) ? null : state;
        })).isEqualTo("SUCCEEDED");
        docker.unpauseContainerCmd(survivor.getContainerId()).exec();
        JsonNode afterUnpause = await("the unpaused replica back as standby", Duration.ofSeconds(20), () -> {
            JsonNode c = cluster(survivor);
            if (c == null || c.path("instances").size() != 2) {
                return null;
            }
            for (JsonNode instance : c.path("instances")) {
                if (instance.path("instanceId").asText().equals(survivorId)
                        && instance.path("role").asText().equals("standby")) {
                    return c;
                }
            }
            return null;
        });
        assertThat(afterUnpause.path("leaderInstanceId").asText()).isEqualTo("api-3");
        Thread.sleep(3_000);
        assertThat(LeaderFailoverContainerIT.<Long>query("SELECT epoch FROM control_plane_leader")).isEqualTo(epochFrozen + 1);
        assertThat(LeaderFailoverContainerIT.<Long>query("""
                SELECT count(*) FROM (SELECT l.task_instance_id, l.attempt FROM task_log l
                                      WHERE l.message LIKE '%LEASE_EXPIRED%'
                                      GROUP BY 1, 2 HAVING count(*) > 1) twice""")).as("tasks reclaimed twice")
                .isZero();

        // ---- 3. PostgreSQL restart: every session ends ----
        long epochBeforeRestart = epochFrozen + 1;
        docker.restartContainerCmd(POSTGRES.getContainerId()).withtTimeout(10).exec();
        log.info("PostgreSQL restarted");
        JsonNode recovered = await("exactly one leader after the restart", Duration.ofSeconds(60), () -> {
            JsonNode c = cluster(api3);
            if (c == null || c.path("leaderInstanceId").isNull() || c.path("instances").size() != 2) {
                return null;
            }
            long leaders = 0;
            for (JsonNode instance : c.path("instances")) {
                leaders += instance.path("role").asText().equals("leader") ? 1 : 0;
            }
            return leaders == 1 ? c : null;
        });
        assertThat(recovered.path("term").path("epoch").asLong()).isGreaterThan(epochBeforeRestart);
        String newLeader = recovered.path("leaderInstanceId").asText();
        log.info("After the restart: leader {} at epoch {}", newLeader, recovered.path("term").path("epoch").asLong());
        GenericContainer<?> any = newLeader.equals("api-3") ? survivor : api3;
        UUID afterRestart = await("a run accepted after the restart", Duration.ofSeconds(30), () -> {
            try {
                return startRun(any, "failover-restart-" + UUID.randomUUID().toString().substring(0, 6), 500);
            } catch (Exception | AssertionError e) {
                return null;
            }
        });
        await("the new run to succeed", Duration.ofSeconds(90), () -> {
            try {
                HttpResponse<String> run = call(any, "GET", "/runs/" + afterRestart, null);
                return "SUCCEEDED".equals(mapper.readTree(run.body()).path("state").asText()) ? true : null;
            } catch (Exception e) {
                return null;
            }
        });
    }
}
