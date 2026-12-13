package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.flowyard.worker.chaos.ChaosCommandPoller;
import dev.flowyard.worker.exec.ClaimLoop;
import dev.flowyard.worker.exec.TaskRunner;
import dev.flowyard.worker.exec.TaskStore;
import dev.flowyard.worker.handler.HandlerRegistry;
import dev.flowyard.worker.handler.builtin.EchoHandler;
import dev.flowyard.worker.handler.builtin.SleepHandler;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Chaos actions with chaos enabled, against in-process workers on their own database (the real process halt is
 * covered by {@code ChaosKillContainerIT}): the worker list, a kill command reaching exactly its worker once, the
 * database stall terminating worker connections and the run still succeeding, {@code chaos.injected} on the stream,
 * the rate limit and the bounds.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        TestAuth.TOKEN_PROPERTY,
        "flowyard.chaos.enabled=true",
        "flowyard.chaos.min-interval=2s",
        "flowyard.scheduler.reaper-interval=1s",
        "flowyard.scheduler.sweep-interval=1s"})
class ChaosIT {

    private static final Duration MIN_INTERVAL = Duration.ofSeconds(2);

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        POSTGRES.start();
    }

    private static HikariDataSource workerPool;
    private static long lastActionNanos;

    private final List<ClaimLoop> loops = new ArrayList<>();
    private final List<ChaosCommandPoller> pollers = new ArrayList<>();

    @Autowired
    private TestRestTemplate http;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    @LocalServerPort
    private int port;

    @BeforeAll
    static void openWorkerPool() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(POSTGRES.getJdbcUrl());
        config.setUsername(POSTGRES.getUsername());
        config.setPassword(POSTGRES.getPassword());
        config.setMaximumPoolSize(20);
        config.setConnectionTimeout(5_000);
        // Like the worker's application.yml: the stall terminates connections by this name.
        config.addDataSourceProperty("ApplicationName", "flowyard-worker");
        config.addDataSourceProperty("socketTimeout", "10");
        workerPool = new HikariDataSource(config);
    }

    @AfterAll
    static void closeWorkerPool() {
        workerPool.close();
    }

    @BeforeEach
    void sendOperatorToken() {
        TestAuth.authorize(http);
    }

    @AfterEach
    void stopWorkers() {
        loops.forEach(ClaimLoop::stop);
        loops.clear();
        pollers.forEach(ChaosCommandPoller::stop);
        pollers.clear();
    }

    private void startClaimLoop(String id) {
        TaskStore store = new TaskStore(JdbcClient.create(workerPool),
                new TransactionTemplate(new DataSourceTransactionManager(workerPool)));
        HandlerRegistry registry = HandlerRegistry.of(Map.of("echo", new EchoHandler(), "sleep", new SleepHandler()));
        Duration lease = Duration.ofSeconds(20);
        TaskRunner runner = new TaskRunner(store, registry, mapper, id, lease, Duration.ofSeconds(2));
        ClaimLoop loop = new ClaimLoop(store, runner, id,
                new ClaimLoop.Settings(4, Duration.ofMillis(20), Duration.ofMillis(200), lease, Duration.ofSeconds(5)));
        loops.add(loop);
        loop.start();
    }

    private ChaosCommandPoller startPoller(String id, List<Integer> halts) {
        return startPoller(id, halts::add);
    }

    private ChaosCommandPoller startPoller(String id, ChaosCommandPoller.Halter halter) {
        ChaosCommandPoller poller = new ChaosCommandPoller(id,
                () -> DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                        POSTGRES.getPassword()),
                halter, Duration.ofMillis(100), Duration.ofMillis(500));
        pollers.add(poller);
        poller.start();
        return poller;
    }

    private ResponseEntity<String> post(String path) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity(path, new HttpEntity<>("", headers), String.class);
    }

    /** An accepted action: waits out the rate limit window of the previous one first. */
    private ResponseEntity<String> action(String path) throws InterruptedException {
        long wait = lastActionNanos == 0 ? 0
                : MIN_INTERVAL.toNanos() + 100_000_000L - (System.nanoTime() - lastActionNanos);
        if (wait > 0) {
            Thread.sleep(Duration.ofNanos(wait));
        }
        ResponseEntity<String> response = post(path);
        if (response.getStatusCode() == HttpStatus.ACCEPTED) {
            lastActionNanos = System.nanoTime();
        }
        return response;
    }

    private JsonNode json(ResponseEntity<String> response) {
        try {
            return mapper.readTree(response.getBody());
        } catch (Exception e) {
            throw new AssertionError(response.getBody(), e);
        }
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

    private JsonNode workers() {
        return json(http.getForEntity("/chaos", String.class)).path("workers");
    }

    private boolean listed(String workerId) {
        for (JsonNode w : workers()) {
            if (workerId.equals(w.path("workerId").asText())) {
                return true;
            }
        }
        return false;
    }

    @Test
    @Timeout(60)
    void killCommandReachesOnlyItsWorkerOnceAndIsAnnouncedOnTheStream() throws Exception {
        List<Integer> victimHalts = new CopyOnWriteArrayList<>();
        List<Integer> bystanderHalts = new CopyOnWriteArrayList<>();
        startPoller("victim", victimHalts);
        startPoller("bystander", bystanderHalts);
        await("both workers listed", Duration.ofSeconds(10), () -> listed("victim") && listed("bystander"));
        JsonNode status = json(http.getForEntity("/chaos", String.class));
        assertThat(status.path("enabled").asBoolean()).isTrue();
        assertThat(status.path("maxStallSeconds").asInt()).isEqualTo(15);
        assertThat(status.path("minIntervalMillis").asLong()).isEqualTo(2000);

        try (SseTestClient events = new SseTestClient(port, "/events?runId=" + UUID.randomUUID(), mapper)) {
            events.awaitConnected();
            ResponseEntity<String> response = action("/chaos/workers/victim/kill");
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            JsonNode accepted = json(response);
            assertThat(accepted.path("kind").asText()).isEqualTo("worker.kill");
            assertThat(accepted.path("target").asText()).isEqualTo("victim");
            assertThat(accepted.path("seconds").isNull()).isTrue();

            await("the victim to halt", Duration.ofSeconds(5), () -> victimHalts.isEmpty() ? null : true);
            assertThat(victimHalts).containsExactly(ChaosCommandPoller.HALT_STATUS);
            // Single use: the command is gone and later polls do not halt again.
            Thread.sleep(500);
            assertThat(victimHalts).hasSize(1);
            assertThat(bystanderHalts).isEmpty();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_command WHERE worker_id = 'victim'", Long.class))
                    .isZero();

            // Delivered even to a stream filtered on another run: chaos events have no run.
            SseTestClient.Event event = events.await(Duration.ofSeconds(5),
                    e -> e.name().equals("chaos.injected") && e.data().path("kind").asText().equals("worker.kill")
                            && e.data().path("target").asText().equals("victim"));
            assertThat(event).isNotNull();
            assertThat(event.data().path("kind").asText()).isEqualTo("worker.kill");
            assertThat(event.data().path("target").asText()).isEqualTo("victim");
            assertThat(event.data().path("id").asLong()).isEqualTo(accepted.path("id").asLong());
            assertThat(event.data().path("ts").asText()).matches("[0-9]{4}-.*Z");
        }
        JsonNode timeline = json(http.getForEntity("/chaos", String.class)).path("events");
        assertThat(timeline.path(0).path("kind").asText()).isEqualTo("worker.kill");
        assertThat(timeline.path(0).path("target").asText()).isEqualTo("victim");
        assertThat(timeline.path(0).path("seconds").isNull()).isTrue();
    }

    @Test
    @Timeout(60)
    void killIsRefusedForUnknownWorkersAndInvalidIdsAndActionsAreRateLimited() throws Exception {
        startPoller("rate-target", new CopyOnWriteArrayList<>());
        startPoller("rate-other", new CopyOnWriteArrayList<>());
        await("the workers listed", Duration.ofSeconds(10), () -> listed("rate-target") && listed("rate-other"));
        long eventsBefore = jdbc.queryForObject("SELECT count(*) FROM chaos_event", Long.class);

        assertThat(action("/chaos/workers/no-such-worker/kill").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(action("/chaos/workers/" + "x".repeat(201) + "/kill").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(action("/chaos/database/stall?seconds=0").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(action("/chaos/database/stall?seconds=16").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(action("/chaos/database/stall?seconds=abc").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        // Refused requests do not count: the first real action is accepted, the next one within 2 s is not.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_event", Long.class)).isEqualTo(eventsBefore);

        assertThat(action("/chaos/workers/rate-target/kill").getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        // The killed incarnation is gone at once; another live worker within the window is rate limited.
        assertThat(post("/chaos/workers/rate-target/kill").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ResponseEntity<String> second = post("/chaos/workers/rate-other/kill");
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(second.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isIn("1", "2");
        assertThat(second.getHeaders().getContentType()).hasToString("application/problem+json");
        assertThat(json(second).path("type").asText()).isEqualTo("urn:flowyard:problem:too-many-requests");
        ResponseEntity<String> stall = post("/chaos/database/stall?seconds=1");
        assertThat(stall.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_event", Long.class)).isEqualTo(eventsBefore + 1);
    }

    private String incarnationOf(String workerId) {
        for (JsonNode w : workers()) {
            if (workerId.equals(w.path("workerId").asText())) {
                return w.path("incarnation").asText();
            }
        }
        return null;
    }

    @Test
    @Timeout(60)
    void aRestartedWorkerNeverRunsTheKillMeantForItsPreviousIncarnation() throws Exception {
        List<Integer> firstHalts = new CopyOnWriteArrayList<>();
        // Like the real halt, this one does not return: a poller that went on would report itself live again.
        ChaosCommandPoller first = startPoller("phoenix", status -> {
            firstHalts.add(status);
            try {
                Thread.sleep(Duration.ofMinutes(1));
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        String firstIncarnation = await("the first incarnation listed", Duration.ofSeconds(10),
                () -> incarnationOf("phoenix"));
        assertThat(firstIncarnation).isEqualTo(first.incarnation().toString());

        assertThat(action("/chaos/workers/phoenix/kill").getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        await("the first incarnation to halt", Duration.ofSeconds(5), () -> firstHalts.isEmpty() ? null : true);
        first.stop();
        // The killed incarnation is gone at once: a second kill has nothing to target.
        assertThat(incarnationOf("phoenix")).isNull();
        assertThat(action("/chaos/workers/phoenix/kill").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // A kill for the old incarnation that is still pending (it raced the halt) must not touch the restart.
        jdbc.update("INSERT INTO chaos_command (worker_id, incarnation, kind, expires_at) "
                + "VALUES ('phoenix', ?::uuid, 'halt', now() + interval '30 seconds')", firstIncarnation);
        List<Integer> secondHalts = new CopyOnWriteArrayList<>();
        ChaosCommandPoller second = startPoller("phoenix", secondHalts);
        String secondIncarnation = await("the restart listed", Duration.ofSeconds(10), () -> {
            String current = incarnationOf("phoenix");
            return current != null && !current.equals(firstIncarnation) ? current : null;
        });
        assertThat(secondIncarnation).isEqualTo(second.incarnation().toString());
        await("the stale command consumed", Duration.ofSeconds(5), () -> jdbc.queryForObject(
                "SELECT count(*) = 0 FROM chaos_command WHERE worker_id = 'phoenix'", Boolean.class));
        Thread.sleep(300);
        assertThat(secondHalts).isEmpty();

        // Naming the old incarnation is refused; the new one is killed only when asked for.
        assertThat(action("/chaos/workers/phoenix/kill?incarnation=" + firstIncarnation).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(action("/chaos/workers/phoenix/kill?incarnation=not-a-uuid").getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(secondHalts).isEmpty();
        ResponseEntity<String> kill = action("/chaos/workers/phoenix/kill?incarnation=" + secondIncarnation);
        assertThat(kill.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        await("the restart to halt", Duration.ofSeconds(5), () -> secondHalts.isEmpty() ? null : true);
        assertThat(firstHalts).hasSize(1);
    }

    @Test
    @Timeout(120)
    void databaseStallTerminatesWorkerConnectionsAndTheRunStillSucceeds() throws Exception {
        startClaimLoop("stall-w1");
        startClaimLoop("stall-w2");
        startPoller("stall-reporter", new CopyOnWriteArrayList<>());
        await("the reporter listed", Duration.ofSeconds(10), () -> listed("stall-reporter"));
        String definition = """
                {"name": "stall-recovery", "tasks": [
                  {"key": "a", "handler": "sleep", "input": {"millis": 1500}},
                  {"key": "b", "handler": "sleep", "input": {"millis": 1500}, "dependsOn": ["a"]},
                  {"key": "c", "handler": "sleep", "input": {"millis": 1500}, "dependsOn": ["a"]},
                  {"key": "d", "handler": "echo", "input": {"ok": true}, "dependsOn": ["b", "c"]}
                ]}""";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        assertThat(http.postForEntity("/workflows", new HttpEntity<>(definition, headers), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID runId = UUID.fromString(json(http.postForEntity("/workflows/stall-recovery/runs",
                new HttpEntity<>("{}", headers), String.class)).path("id").asText());
        await("task a running", Duration.ofSeconds(10), () -> "RUNNING".equals(jdbc.queryForObject(
                "SELECT state FROM task_instance WHERE run_id = ? AND task_key = 'a'", String.class, runId)));

        List<Integer> before = jdbc.queryForList("SELECT pid FROM pg_stat_activity WHERE application_name = "
                + "'flowyard-worker'", Integer.class);
        assertThat(before).isNotEmpty();

        try (SseTestClient events = new SseTestClient(port, "/events", mapper)) {
            events.awaitConnected();
            long start = System.nanoTime();
            ResponseEntity<String> response = action("/chaos/database/stall?seconds=4");
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(json(response).path("seconds").asInt()).isEqualTo(4);
            assertThat(json(response).path("target").asText()).isEqualTo("task_instance");
            // One stall at a time.
            assertThat(post("/chaos/database/stall?seconds=1").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

            SseTestClient.Event event = events.await(Duration.ofSeconds(5), e -> e.name().equals("chaos.injected")
                    && e.data().path("kind").asText().equals("database.stall"));
            assertThat(event).isNotNull();
            assertThat(event.data().path("kind").asText()).isEqualTo("database.stall");
            assertThat(event.data().path("seconds").asInt()).isEqualTo(4);

            // The table is locked: a read of it waits until the stall ends.
            await("the stall lock", Duration.ofSeconds(5), () -> jdbc.queryForObject(
                    "SELECT count(*) > 0 FROM pg_locks l JOIN pg_class c ON c.oid = l.relation "
                            + "WHERE c.relname = 'task_instance' AND l.mode = 'AccessExclusiveLock' AND l.granted",
                    Boolean.class));
            // The status still answers during the stall, flagged, with the workers but without busy slots.
            long statusStart = System.nanoTime();
            ResponseEntity<String> during = http.getForEntity("/chaos", String.class);
            assertThat(during.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode duringStatus = json(during);
            assertThat(duringStatus.path("stallInProgress").asBoolean()).isTrue();
            assertThat(duringStatus.path("workers")).anySatisfy(w -> {
                assertThat(w.path("workerId").asText()).isEqualTo("stall-reporter");
                assertThat(w.path("busySlots").isNull()).isTrue();
            });
            assertThat(Duration.ofNanos(System.nanoTime() - statusStart)).isLessThan(Duration.ofSeconds(3));
            jdbc.queryForObject("SELECT count(*) FROM task_instance", Long.class);
            long waitedMillis = (System.nanoTime() - start) / 1_000_000;
            assertThat(waitedMillis).isGreaterThanOrEqualTo(3_000);

            // Every worker connection that existed before the stall was terminated.
            List<Integer> survivors = jdbc.queryForList("SELECT pid FROM pg_stat_activity WHERE pid = ANY (?)",
                    Integer.class, (Object) before.toArray(new Integer[0]));
            assertThat(survivors).isEmpty();
        }

        String state = await("the run to finish", Duration.ofSeconds(60), () -> {
            String s = jdbc.queryForObject("SELECT state FROM run WHERE id = ?", String.class, runId);
            return "RUNNING".equals(s) ? null : s;
        });
        assertThat(state).isEqualTo("SUCCEEDED");
        await("the stall flag to clear", Duration.ofSeconds(10),
                () -> !json(http.getForEntity("/chaos", String.class)).path("stallInProgress").asBoolean());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chaos_event WHERE kind = 'database.stall'",
                Long.class)).isEqualTo(1);
        // The stall slot is free again once it is over.
        await("another stall to be accepted", Duration.ofSeconds(10), () -> {
            try {
                return action("/chaos/database/stall?seconds=1").getStatusCode() == HttpStatus.ACCEPTED;
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
    }
}
