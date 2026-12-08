package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.command.InspectContainerResponse;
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
 * Chaos end to end with real worker processes (no Docker socket involved in the action itself): the API's kill
 * command makes the worker running a task halt ({@code Runtime.halt(137)}, no lease release), the reaper hands the
 * task to the other worker and the run succeeds; then a database stall terminates the surviving worker's
 * connections, and it recovers and finishes another run.
 *
 * <p>Tagged {@code container}: runs in the {@code containerTest} Gradle task, like {@code KillWorkerContainerIT}.
 */
@Tag("container")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "flowyard.scheduler.reaper-interval=1s",
        "flowyard.scheduler.sweep-interval=1s",
        "flowyard.chaos.enabled=true",
        TestAuth.TOKEN_PROPERTY})
class ChaosContainerIT {

    private static final Logger log = LoggerFactory.getLogger(ChaosContainerIT.class);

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

    private static final List<GenericContainer<?>> WORKERS = List.of(worker("c1"), worker("c2"));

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
                        "FLOWYARD_WORKER_MAX_POLL_INTERVAL", "300ms",
                        "FLOWYARD_CHAOS_ENABLED", "true"))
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

    private String runState(UUID runId) {
        return jdbc.queryForObject("SELECT state FROM run WHERE id = ?", String.class, runId);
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

    private boolean listed(String workerId) throws Exception {
        for (JsonNode w : mapper.readTree(http.getForEntity("/chaos", String.class).getBody()).path("workers")) {
            if (workerId.equals(w.path("workerId").asText())) {
                return true;
            }
        }
        return false;
    }

    private UUID startRun(String name) throws Exception {
        return UUID.fromString(mapper.readTree(postJson("/workflows/" + name + "/runs", "{}").getBody())
                .path("id").asText());
    }

    @Test
    @Timeout(300)
    void killCommandHaltsTheWorkerItsTaskIsReclaimedAndAStallIsSurvived() throws Exception {
        Startables.deepStart(WORKERS).join();
        await("both workers to report", Duration.ofSeconds(20), () -> {
            try {
                return listed("c1") && listed("c2") ? true : null;
            } catch (Exception e) {
                return null;
            }
        });

        String definition = """
                {"name": "chaos-kill", "tasks": [
                  {"key": "long", "handler": "sleep", "input": {"millis": %d}, "maxAttempts": 3,
                   "backoffMillis": 100, "maxBackoffMillis": %d},
                  {"key": "after", "handler": "echo", "input": {"ok": true}, "dependsOn": ["long"]}
                ]}""".formatted(SLEEP_MILLIS, MAX_BACKOFF_MILLIS);
        assertThat(postJson("/workflows", definition).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID runId = startRun("chaos-kill");

        String victim = await("the long task to start", Duration.ofSeconds(30), () -> {
            Map<String, Object> t = task(runId, "long");
            return "RUNNING".equals(t.get("state")) ? (String) t.get("worker_id") : null;
        });
        String survivor = victim.equals("c1") ? "c2" : "c1";
        GenericContainer<?> victimContainer = WORKERS.get(victim.equals("c1") ? 0 : 1);
        Thread.sleep(HEARTBEAT.toMillis() + 500);

        long killedAt = System.nanoTime();
        ResponseEntity<String> kill = postJson("/chaos/workers/" + victim + "/kill", "");
        assertThat(kill.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);

        // The process halts by itself within about one poll interval: exit status 137, nothing released.
        InspectContainerResponse.ContainerState exited = await("the victim to halt", Duration.ofSeconds(10), () -> {
            InspectContainerResponse.ContainerState state = DockerClientFactory.instance().client()
                    .inspectContainerCmd(victimContainer.getContainerId()).exec().getState();
            return Boolean.TRUE.equals(state.getRunning()) ? null : state;
        });
        long haltedMillis = Duration.ofNanos(System.nanoTime() - killedAt).toMillis();
        log.info("Worker {} halted {} ms after the kill command", victim, haltedMillis);
        assertThat(exited.getExitCodeLong()).isEqualTo(137L);
        assertThat(haltedMillis).isLessThan(5_000);
        assertThat(task(runId, "long")).containsEntry("state", "RUNNING").containsEntry("worker_id", victim);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_command", Long.class)).isZero();

        Duration bound = LEASE.plus(REAPER_INTERVAL).plusMillis(MAX_BACKOFF_MILLIS).plusSeconds(3);
        await("the task to be reclaimed by " + survivor, bound, () -> {
            Map<String, Object> t = task(runId, "long");
            return "RUNNING".equals(t.get("state")) && survivor.equals(t.get("worker_id")) ? t : null;
        });
        String finalState = await("the run to finish", Duration.ofSeconds(30), () -> {
            String state = runState(runId);
            return "RUNNING".equals(state) ? null : state;
        });
        assertThat(finalState).isEqualTo("SUCCEEDED");
        Map<String, Object> longTask = task(runId, "long");
        assertThat(longTask).containsEntry("worker_id", survivor).containsEntry("attempt", 2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_log WHERE task_instance_id = ? AND message LIKE ?",
                Integer.class, longTask.get("id"), "attempt 1 of 3 failed (LEASE_EXPIRED): lease expired on worker "
                        + victim + "%")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_event WHERE kind = 'worker.kill' AND target = ?",
                Integer.class, victim)).isEqualTo(1);

        // Database stall against the real surviving worker: its connections are cut, it recovers and finishes.
        String chain = """
                {"name": "chaos-stall", "tasks": [
                  {"key": "s1", "handler": "sleep", "input": {"millis": 1000}},
                  {"key": "s2", "handler": "sleep", "input": {"millis": 1000}, "dependsOn": ["s1"]},
                  {"key": "s3", "handler": "echo", "input": {"ok": true}, "dependsOn": ["s2"]}
                ]}""";
        assertThat(postJson("/workflows", chain).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID stallRun = startRun("chaos-stall");
        await("s1 running", Duration.ofSeconds(20), () -> "RUNNING".equals(task(stallRun, "s1").get("state"))
                ? true : null);
        List<Integer> before = jdbc.queryForList("SELECT pid FROM pg_stat_activity "
                + "WHERE starts_with(application_name, 'flowyard-worker')", Integer.class);
        assertThat(before).isNotEmpty();
        ResponseEntity<String> stall = postJson("/chaos/database/stall?seconds=4", "");
        assertThat(stall.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String stallState = await("the stalled run to finish", Duration.ofSeconds(60), () -> {
            String state = runState(stallRun);
            return "RUNNING".equals(state) ? null : state;
        });
        assertThat(stallState).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForList("SELECT pid FROM pg_stat_activity WHERE pid = ANY (?)", Integer.class,
                (Object) before.toArray(new Integer[0]))).isEmpty();
        assertThat(WORKERS.get(survivor.equals("c1") ? 0 : 1).isRunning()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_outbox WHERE payload::jsonb ->> 'type' = "
                + "'chaos.injected'", Integer.class)).isGreaterThanOrEqualTo(1);
    }
}
