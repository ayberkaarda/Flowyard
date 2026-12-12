package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.containers.output.ToStringConsumer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Graceful shutdown of a real worker process: {@code docker stop} sends SIGTERM; the worker stops claiming, waits
 * its shutdown grace for the in-flight task, then interrupts it and hands it back as READY (the attempt not spent)
 * and exits, all well within the compose {@code stop_grace_period} (35 s), so Docker never needs SIGKILL. The
 * lease is long, so the release can only be the worker's own doing, not the reaper's.
 *
 * <p>Also checks the worker's management port: the Prometheus scrape is served there without a token and carries
 * the {@code worker_id} label. Tagged {@code container}: runs in the {@code containerTest} Gradle task.
 */
@Tag("container")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = TestAuth.TOKEN_PROPERTY)
class StopWorkerContainerIT {

    private static final Logger log = LoggerFactory.getLogger(StopWorkerContainerIT.class);

    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(2);
    /** The worker's stop_grace_period in docker-compose.yml. */
    private static final int COMPOSE_STOP_GRACE_SECONDS = 35;
    private static final int MANAGEMENT_PORT = 9465;

    private static final Network NETWORK = Network.newNetwork();

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres");

    static {
        POSTGRES.start();
    }

    private static final ToStringConsumer WORKER_LOG = new ToStringConsumer();
    private static final GenericContainer<?> WORKER = worker();

    @Autowired
    private TestRestTemplate http;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    private static GenericContainer<?> worker() {
        Path jar = Path.of(System.getProperty("flowyard.worker-jar", "missing"));
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("worker boot jar not found at " + jar
                    + "; run through the containerTest Gradle task");
        }
        return new GenericContainer<>(DockerImageName.parse("eclipse-temurin:21-jre"))
                .withNetwork(NETWORK)
                .withCopyFileToContainer(MountableFile.forHostPath(jar), "/app/worker.jar")
                .withEnv(Map.of(
                        "FLOWYARD_DB_URL", "jdbc:postgresql://postgres:5432/" + POSTGRES.getDatabaseName(),
                        "FLOWYARD_DB_USER", POSTGRES.getUsername(),
                        "FLOWYARD_DB_PASSWORD", POSTGRES.getPassword(),
                        "FLOWYARD_WORKER_ID", "graceful",
                        "FLOWYARD_WORKER_CONCURRENCY", "2",
                        "FLOWYARD_WORKER_LEASE_DURATION", "60s",
                        "FLOWYARD_WORKER_HEARTBEAT_INTERVAL", "1s",
                        "FLOWYARD_WORKER_SHUTDOWN_GRACE", SHUTDOWN_GRACE.toMillis() + "ms",
                        "FLOWYARD_WORKER_MAX_POLL_INTERVAL", "300ms",
                        "FLOWYARD_MANAGEMENT_PORT", String.valueOf(MANAGEMENT_PORT)))
                .withExposedPorts(MANAGEMENT_PORT)
                // The java process is PID 1, so it receives docker stop's SIGTERM directly (as in the image).
                .withCommand("java", "-XX:TieredStopAtLevel=1", "-jar", "/app/worker.jar")
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("worker.graceful")))
                .withLogConsumer(WORKER_LOG)
                .waitingFor(Wait.forLogMessage(".*Claim loop started.*", 1)
                        .withStartupTimeout(Duration.ofSeconds(120)));
    }

    @BeforeEach
    void sendOperatorToken() {
        TestAuth.authorize(http);
    }

    @AfterAll
    static void removeWorker() {
        WORKER.stop();
    }

    private ResponseEntity<String> postJson(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity(path, new HttpEntity<>(body, headers), String.class);
    }

    private Map<String, Object> task(UUID runId) {
        return jdbc.queryForMap("SELECT state, worker_id, attempt, lease_token FROM task_instance WHERE run_id = ?",
                runId);
    }

    @Test
    @Timeout(300)
    void sigtermDrainsAndHandsTheTaskBackWithinTheStopGracePeriod() throws Exception {
        WORKER.start();
        assertThat(postJson("/workflows", """
                {"name": "graceful-stop", "tasks": [
                  {"key": "long", "handler": "sleep", "input": {"millis": 600000}}
                ]}""").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode run = mapper.readTree(postJson("/workflows/graceful-stop/runs", "{}").getBody());
        UUID runId = UUID.fromString(run.path("id").asText());

        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!"RUNNING".equals(task(runId).get("state")) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertThat(task(runId)).containsEntry("state", "RUNNING").containsEntry("worker_id", "graceful");

        String metrics = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://"
                        + WORKER.getHost() + ":" + WORKER.getMappedPort(MANAGEMENT_PORT) + "/actuator/prometheus"))
                .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString()).body();
        assertThat(metrics)
                .contains("flowyard_claimed_tasks_total{worker_id=\"graceful\",worker_kind=\"java\"} 1.0")
                .contains("flowyard_worker_slots_busy{worker_id=\"graceful\",worker_kind=\"java\"} 1.0");

        long stopStarted = System.nanoTime();
        DockerClientFactory.instance().client().stopContainerCmd(WORKER.getContainerId())
                .withTimeout(COMPOSE_STOP_GRACE_SECONDS).exec();
        Duration stopTook = Duration.ofNanos(System.nanoTime() - stopStarted);
        log.info("docker stop took {} ms (shutdown grace {} ms, stop grace period {} s)", stopTook.toMillis(),
                SHUTDOWN_GRACE.toMillis(), COMPOSE_STOP_GRACE_SECONDS);

        // Exited on its own after SIGTERM: 143 = 128 + SIGTERM. A SIGKILL after the period would give 137.
        Long exitCode = DockerClientFactory.instance().client().inspectContainerCmd(WORKER.getContainerId()).exec()
                .getState().getExitCodeLong();
        assertThat(exitCode).isNotEqualTo(137L);
        assertThat(stopTook).isLessThan(Duration.ofSeconds(COMPOSE_STOP_GRACE_SECONDS))
                .isGreaterThanOrEqualTo(SHUTDOWN_GRACE);

        // Handed back by the worker itself (the 60 s lease has not expired): READY, no lease, attempt taken back.
        Map<String, Object> released = task(runId);
        assertThat(released.get("state")).isEqualTo("READY");
        assertThat(released.get("worker_id")).isNull();
        assertThat(released.get("lease_token")).isNull();
        assertThat(released.get("attempt")).isEqualTo(0);
        assertThat(WORKER_LOG.toUtf8String())
                .contains("tasks still running after")
                .contains("Releasing task")
                .contains("Claim loop stopped for worker graceful");
    }
}
