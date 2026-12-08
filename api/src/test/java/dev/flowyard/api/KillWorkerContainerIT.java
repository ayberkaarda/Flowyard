package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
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
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Crash recovery end to end: the API (in process, with the lease reaper) and two real worker processes in
 * containers share one Postgres. The worker running a long task is killed with SIGKILL, so it cannot release
 * anything; the reaper must reclaim the task once its lease expires and the surviving worker must finish the run.
 *
 * <p>Short lease (3 s), heartbeat (1 s) and reaper interval (1 s) keep the test fast. Tagged {@code container}: it
 * runs in the {@code containerTest} Gradle task, which needs Docker and the worker boot jar.
 */
@Tag("container")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "flowyard.scheduler.reaper-interval=1s",
        "flowyard.scheduler.sweep-interval=1s",
        TestAuth.TOKEN_PROPERTY})
class KillWorkerContainerIT {

    private static final Logger log = LoggerFactory.getLogger(KillWorkerContainerIT.class);

    private static final Duration LEASE = Duration.ofSeconds(3);
    private static final Duration HEARTBEAT = Duration.ofSeconds(1);
    private static final Duration REAPER_INTERVAL = Duration.ofSeconds(1);
    private static final int MAX_BACKOFF_MILLIS = 200;
    private static final int SLEEP_MILLIS = 6_000;

    private static final Network NETWORK = Network.newNetwork();

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres");

    static {
        POSTGRES.start();
    }

    private static final List<GenericContainer<?>> WORKERS = List.of(worker("w1"), worker("w2"));

    @Autowired
    private TestRestTemplate http;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    private static GenericContainer<?> worker(String id) {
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
                        "FLOWYARD_WORKER_ID", id,
                        "FLOWYARD_WORKER_CONCURRENCY", "2",
                        "FLOWYARD_WORKER_LEASE_DURATION", LEASE.toMillis() + "ms",
                        "FLOWYARD_WORKER_HEARTBEAT_INTERVAL", HEARTBEAT.toMillis() + "ms",
                        "FLOWYARD_WORKER_MAX_POLL_INTERVAL", "300ms"))
                .withCommand("java", "-XX:TieredStopAtLevel=1", "-jar", "/app/worker.jar")
                .withLogConsumer(new Slf4jLogConsumer(LoggerFactory.getLogger("worker." + id)))
                .waitingFor(Wait.forLogMessage(".*Claim loop started.*", 1)
                        .withStartupTimeout(Duration.ofSeconds(120)));
    }

    @BeforeEach
    void sendOperatorToken() {
        TestAuth.authorize(http);
    }

    @AfterAll
    static void stopWorkers() {
        WORKERS.forEach(GenericContainer::stop);
    }

    private ResponseEntity<String> postJson(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity(path, new HttpEntity<>(body, headers), String.class);
    }

    private Map<String, Object> task(UUID runId, String key) {
        return jdbc.queryForMap("SELECT id, state, worker_id, attempt FROM task_instance WHERE run_id = ? "
                + "AND task_key = ?", runId, key);
    }

    private static <T> T await(String what, Duration timeout, Supplier<T> probe) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            T value = probe.get();
            if (value != null) {
                return value;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("timed out after " + timeout + " waiting for " + what);
    }

    @Test
    @Timeout(300)
    void killedWorkersTaskIsReclaimedByAnotherWorkerAndTheRunSucceeds() throws Exception {
        // Both workers run before the run exists, so whichever claims the task has a live peer to take over.
        Startables.deepStart(WORKERS).join();

        String definition = """
                {"name": "crash-recovery", "tasks": [
                  {"key": "long", "handler": "sleep", "input": {"millis": %d}, "maxAttempts": 3,
                   "backoffMillis": 100, "maxBackoffMillis": %d},
                  {"key": "after", "handler": "echo", "input": {"ok": true}, "dependsOn": ["long"]}
                ]}""".formatted(SLEEP_MILLIS, MAX_BACKOFF_MILLIS);
        assertThat(postJson("/workflows", definition).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode run = mapper.readTree(postJson("/workflows/crash-recovery/runs", "{}").getBody());
        UUID runId = UUID.fromString(run.path("id").asText());

        String victim = await("the long task to start", Duration.ofSeconds(30), () -> {
            Map<String, Object> t = task(runId, "long");
            return "RUNNING".equals(t.get("state")) ? (String) t.get("worker_id") : null;
        });
        String survivor = victim.equals("w1") ? "w2" : "w1";
        GenericContainer<?> victimContainer = WORKERS.get(victim.equals("w1") ? 0 : 1);

        // Let at least one heartbeat renew the lease, then kill the worker without any chance to clean up.
        Thread.sleep(HEARTBEAT.toMillis() + 500);
        long killedAt = System.nanoTime();
        DockerClientFactory.instance().client().killContainerCmd(victimContainer.getContainerId())
                .withSignal("KILL").exec();
        log.info("Killed worker {} while it ran the task", victim);

        Duration bound = LEASE.plus(REAPER_INTERVAL).plusMillis(MAX_BACKOFF_MILLIS).plusSeconds(2);
        await("the task to be reclaimed by " + survivor, bound, () -> {
            Map<String, Object> t = task(runId, "long");
            return "RUNNING".equals(t.get("state")) && survivor.equals(t.get("worker_id")) ? t : null;
        });
        long reclaimedAt = System.nanoTime();
        Duration reclaimDelay = Duration.ofNanos(reclaimedAt - killedAt);
        log.info("Task reclaimed by {} {} ms after the kill (bound {} ms)", survivor, reclaimDelay.toMillis(),
                bound.toMillis());

        String finalState = await("the run to finish", Duration.ofSeconds(30), () -> {
            String state = jdbc.queryForObject("SELECT state FROM run WHERE id = ?", String.class, runId);
            return "RUNNING".equals(state) ? null : state;
        });
        assertThat(finalState).isEqualTo("SUCCEEDED");

        Map<String, Object> longTask = task(runId, "long");
        assertThat(longTask).containsEntry("state", "SUCCEEDED").containsEntry("worker_id", survivor)
                .containsEntry("attempt", 2);
        assertThat(task(runId, "after")).containsEntry("state", "SUCCEEDED");
        // The reclaim was the reaper's doing, and it waited for the lease to run out.
        assertThat(reclaimDelay).isLessThanOrEqualTo(bound)
                .isGreaterThanOrEqualTo(LEASE.minus(HEARTBEAT).minusMillis(500));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_log WHERE task_instance_id = ? AND message LIKE ?",
                Integer.class, longTask.get("id"), "attempt 1 of 3 failed (LEASE_EXPIRED): lease expired on worker "
                        + victim + "%")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_log WHERE task_instance_id = ? AND message = ?",
                Integer.class, longTask.get("id"), "attempt 2 started on worker " + survivor)).isEqualTo(1);
        log.info("Run {} SUCCEEDED {} ms after the kill", runId,
                Duration.ofNanos(System.nanoTime() - killedAt).toMillis());
    }
}
