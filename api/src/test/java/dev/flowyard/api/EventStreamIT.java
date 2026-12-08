package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.flowyard.api.events.OutboxEventReader;
import dev.flowyard.worker.exec.ClaimLoop;
import dev.flowyard.worker.exec.TaskRunner;
import dev.flowyard.worker.exec.TaskStore;
import dev.flowyard.worker.handler.HandlerRegistry;
import dev.flowyard.worker.handler.builtin.CollectHandler;
import dev.flowyard.worker.handler.builtin.EchoHandler;
import dev.flowyard.worker.handler.builtin.SleepHandler;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * The live event stream end to end: a diamond run executed by in-process claim loops (the worker's own classes)
 * is watched through {@code GET /events?runId=}. Asserts the per-task state sequence, heartbeat events, the run's
 * end, ordering of ids, and the delivery latency (receive time minus the database timestamp of the change).
 *
 * <p>Own Postgres container, so other tests' leftover READY tasks neither reach these workers nor add load.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "flowyard.events.keepalive=1s",
        "flowyard.scheduler.sweep-interval=1s",
        TestAuth.TOKEN_PROPERTY})
class EventStreamIT {

    private static final Logger log = LoggerFactory.getLogger(EventStreamIT.class);

    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        POSTGRES.start();
    }

    private static HikariDataSource workerPool;
    private final List<ClaimLoop> loops = new ArrayList<>();

    @Autowired
    private TestRestTemplate http;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private OutboxEventReader listener;

    @Autowired
    private DataSource dataSource;

    @LocalServerPort
    private int port;

    @BeforeEach
    void sendOperatorToken() {
        TestAuth.authorize(http);
    }

    @BeforeAll
    static void openWorkerPool() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(POSTGRES.getJdbcUrl());
        config.setUsername(POSTGRES.getUsername());
        config.setPassword(POSTGRES.getPassword());
        config.setMaximumPoolSize(20);
        workerPool = new HikariDataSource(config);
    }

    @AfterAll
    static void closeWorkerPool() {
        workerPool.close();
    }

    private void startWorker(String id) {
        TaskStore store = new TaskStore(JdbcClient.create(workerPool),
                new TransactionTemplate(new DataSourceTransactionManager(workerPool)));
        HandlerRegistry registry = HandlerRegistry.of(Map.of("echo", new EchoHandler(), "sleep", new SleepHandler(),
                "collect", new CollectHandler()));
        Duration lease = Duration.ofSeconds(2);
        TaskRunner runner = new TaskRunner(store, registry, mapper, id, lease, Duration.ofMillis(300));
        ClaimLoop loop = new ClaimLoop(store, runner, id,
                new ClaimLoop.Settings(4, Duration.ofMillis(10), Duration.ofMillis(50), lease, Duration.ofSeconds(5)));
        loops.add(loop);
        loop.start();
    }

    private ResponseEntity<String> postJson(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.postForEntity(path, new HttpEntity<>(body, headers), String.class);
    }

    /**
     * Database clock minus local clock, from the query with the shortest round trip (Docker's VM clock may drift
     * from the host's, which would otherwise distort the latency).
     */
    private Duration clockOffset() throws Exception {
        long bestRtt = Long.MAX_VALUE;
        Duration best = Duration.ZERO;
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            for (int i = 0; i < 20; i++) {
                Instant before = Instant.now();
                long start = System.nanoTime();
                Instant db;
                try (ResultSet rs = s.executeQuery("SELECT clock_timestamp()")) {
                    rs.next();
                    db = rs.getObject(1, java.time.OffsetDateTime.class).toInstant();
                }
                long rtt = System.nanoTime() - start;
                if (rtt < bestRtt) {
                    bestRtt = rtt;
                    best = Duration.between(before.plusNanos(rtt / 2), db);
                }
            }
        }
        log.info("Database clock offset {} ms (round trip {} us)", best.toMillis(), bestRtt / 1000);
        return best;
    }

    private static long percentile(List<Long> sorted, double p) {
        int index = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
    }

    @Test
    @Timeout(120)
    void diamondRunStreamsEveryStateChangeInOrderWithinLatencyBudget() throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!listener.isListening() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(listener.isListening()).isTrue();

        assertThat(postJson("/workflows", """
                {"name": "events-diamond", "tasks": [
                  {"key": "a", "handler": "echo", "input": {"n": 1}},
                  {"key": "b", "handler": "sleep", "dependsOn": ["a"], "input": {"millis": 1000}},
                  {"key": "c", "handler": "echo", "dependsOn": ["a"]},
                  {"key": "d", "handler": "echo", "dependsOn": ["b", "c"]}
                ]}""").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID runId = UUID.fromString(mapper.readTree(postJson("/workflows/events-diamond/runs", "{}").getBody())
                .path("id").asText());
        // A second run executes at the same time; none of its events may reach the filtered stream.
        postJson("/workflows/events-diamond/runs", "{}");

        try (SseTestClient stream = new SseTestClient(port, "/events?runId=" + runId, mapper)) {
            assertThat(stream.response.statusCode()).isEqualTo(200);
            assertThat(stream.response.headers().firstValue("Content-Type")).hasValueSatisfying(
                    type -> assertThat(type).startsWith("text/event-stream"));
            stream.awaitConnected();
            Duration offset = clockOffset();

            startWorker("events-w1");
            startWorker("events-w2");

            stream.await(Duration.ofSeconds(30), e -> e.name().equals("run.finished"));
            // A keepalive comment arrives at least every second in this test.
            Thread.sleep(1_200);
            List<SseTestClient.Event> events = stream.events();
            events.forEach(e -> log.info("event {} {} {}", e.id(), e.name(), e.data()));

            // Only this run's events, ids strictly increasing.
            assertThat(events).allSatisfy(e -> assertThat(e.data().path("runId").asText()).isEqualTo(runId.toString()));
            for (int i = 1; i < events.size(); i++) {
                assertThat(events.get(i).id()).isGreaterThan(events.get(i - 1).id());
            }
            assertThat(stream.comments()).contains("keepalive");

            Map<String, List<String>> states = new LinkedHashMap<>();
            Map<String, Integer> position = new LinkedHashMap<>();
            for (int i = 0; i < events.size(); i++) {
                SseTestClient.Event e = events.get(i);
                if (e.name().equals("task.state_changed")) {
                    String key = e.data().path("taskKey").asText();
                    states.computeIfAbsent(key, k -> new ArrayList<>()).add(e.data().path("state").asText());
                    position.put(key + ":" + e.data().path("state").asText(), i);
                    assertThat(e.data().has("previousState")).isTrue();
                    assertThat(e.data().path("taskId").asText()).hasSize(36);
                }
            }
            assertThat(states).containsOnlyKeys("a", "b", "c", "d");
            assertThat(states.get("a")).containsExactly("RUNNING", "SUCCEEDED");
            assertThat(states.get("b")).containsExactly("READY", "RUNNING", "SUCCEEDED");
            assertThat(states.get("c")).containsExactly("READY", "RUNNING", "SUCCEEDED");
            assertThat(states.get("d")).containsExactly("READY", "RUNNING", "SUCCEEDED");
            assertThat(position.get("d:READY")).isGreaterThan(position.get("b:SUCCEEDED"))
                    .isGreaterThan(position.get("c:SUCCEEDED"));
            SseTestClient.Event running = events.stream().filter(e -> e.name().equals("task.state_changed")
                    && e.data().path("state").asText().equals("RUNNING")).findFirst().orElseThrow();
            assertThat(running.data().path("previousState").asText()).isEqualTo("READY");
            assertThat(running.data().path("attempt").asInt()).isEqualTo(1);
            assertThat(running.data().path("workerId").asText()).startsWith("events-w");
            assertThat(running.data().path("leaseUntil").asText()).endsWith("Z");

            // b sleeps 1 s with a 300 ms heartbeat: its lease is renewed, each renewal one tiny event.
            List<SseTestClient.Event> renewals = events.stream()
                    .filter(e -> e.name().equals("task.lease_renewed")).toList();
            assertThat(renewals).isNotEmpty().allSatisfy(e -> {
                assertThat(e.data().path("taskKey").asText()).isEqualTo("b");
                List<String> fields = new ArrayList<>();
                e.data().fieldNames().forEachRemaining(fields::add);
                assertThat(fields).containsExactlyInAnyOrder("runId", "taskId", "taskKey", "workerId", "leaseUntil",
                        "ts");
            });

            assertThat(events.stream().filter(e -> e.name().equals("task.log")))
                    .anySatisfy(e -> assertThat(e.data().path("message").asText())
                            .startsWith("attempt 1 started on worker events-w"));
            // The creation event of the run may arrive after the subscription (asynchronous delivery); skip it.
            List<SseTestClient.Event> runEvents = events.stream().filter(e -> e.name().startsWith("run."))
                    .filter(e -> !TaskApiIT.isRunCreation(e)).toList();
            assertThat(runEvents).extracting(SseTestClient.Event::name)
                    .containsExactly("run.state_changed", "run.finished");
            assertThat(runEvents.get(0).data().path("state").asText()).isEqualTo("SUCCEEDED");
            assertThat(runEvents.get(0).data().path("previousState").asText()).isEqualTo("RUNNING");
            assertThat(runEvents.get(1).data().path("state").asText()).isEqualTo("SUCCEEDED");
            int finishedAt = events.indexOf(runEvents.get(1));
            assertThat(finishedAt).isGreaterThan(position.get("d:SUCCEEDED"));

            // Delivery latency: local receive time minus the database time of the change, corrected for clock offset.
            List<Long> latencies = new ArrayList<>();
            for (SseTestClient.Event e : events) {
                Instant changed = Instant.parse(e.data().path("ts").asText()).minus(offset);
                latencies.add(Duration.between(changed, e.receivedAt()).toMillis());
            }
            latencies.sort(null);
            long p50 = percentile(latencies, 0.50);
            long p95 = percentile(latencies, 0.95);
            log.info("Event delivery latency over {} events: p50 {} ms, p95 {} ms, max {} ms", latencies.size(), p50,
                    p95, latencies.get(latencies.size() - 1));
            assertThat(p95).isLessThan(300);
        } finally {
            loops.forEach(ClaimLoop::stop);
        }
    }

    /**
     * A fan-out run on the stream (ADR 0006): the source's success, then {@code run.graph_extended}, then the
     * children's events; the join becomes READY after the last child succeeded, and the run succeeds.
     */
    @Test
    @Timeout(120)
    void aFanOutRunStreamsTheGraphExtensionBetweenTheSourceAndItsChildren() throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!listener.isListening() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(postJson("/workflows", """
                {"name": "events-fan-out", "tasks": [
                  {"key": "list", "handler": "echo", "input": {"items": [{"ms": 50}, {"ms": 10}, {"ms": 30}]}},
                  {"key": "work", "handler": "sleep", "fanOut": {"from": "list", "path": "$.items"},
                   "input": {"millis": "${item.ms}"}},
                  {"key": "collect", "handler": "collect", "dependsOn": ["work"]}
                ]}""").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID runId = UUID.fromString(mapper.readTree(postJson("/workflows/events-fan-out/runs", "{}").getBody())
                .path("id").asText());
        try (SseTestClient stream = new SseTestClient(port, "/events?runId=" + runId, mapper)) {
            stream.awaitConnected();
            startWorker("fan-out-w1");
            startWorker("fan-out-w2");
            stream.await(Duration.ofSeconds(30), e -> e.name().equals("run.finished"));
            List<SseTestClient.Event> events = stream.events();
            List<String> names = new ArrayList<>();
            for (SseTestClient.Event e : events) {
                names.add(e.name() + ":" + e.data().path("taskKey").asText("") + ":" + e.data().path("state").asText(""));
            }
            int sourceDone = names.indexOf("task.state_changed:list:SUCCEEDED");
            int extended = names.indexOf("run.graph_extended::");
            assertThat(sourceDone).isNotNegative();
            assertThat(extended).isGreaterThan(sourceDone);
            assertThat(names.stream().filter(n -> n.startsWith("run.graph_extended"))).hasSize(1);
            for (int i = 0; i < names.size(); i++) {
                if (names.get(i).contains(":work[")) {
                    assertThat(i).as("child event %s", names.get(i)).isGreaterThan(extended);
                }
            }
            for (int i = 0; i < 3; i++) {
                assertThat(names).containsSubsequence("task.state_changed:work[" + i + "]:RUNNING",
                        "task.state_changed:work[" + i + "]:SUCCEEDED", "task.state_changed:collect:READY");
            }
            JsonNode data = events.get(extended).data();
            assertThat(data.path("count").asInt()).isEqualTo(3);
            assertThat(data.path("tasks").get(1).path("key").asText()).isEqualTo("work[1]");
            assertThat(names).containsSubsequence("task.state_changed:collect:SUCCEEDED", "run.finished::SUCCEEDED");
        } finally {
            loops.forEach(ClaimLoop::stop);
        }
    }
}
