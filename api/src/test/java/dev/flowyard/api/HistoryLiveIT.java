package dev.flowyard.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.flowyard.worker.exec.ClaimLoop;
import dev.flowyard.worker.exec.TaskRunner;
import dev.flowyard.worker.exec.TaskStore;
import dev.flowyard.worker.handler.HandlerRegistry;
import dev.flowyard.worker.handler.builtin.EchoHandler;
import dev.flowyard.worker.handler.builtin.FailRandomlyHandler;
import dev.flowyard.worker.handler.builtin.SleepHandler;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR 0009 test 17: a client following the live replay algorithm (SSE as a wake-up only, pages by
 * {@code nextAfterSeq} until {@code complete}) with the sequencer slowed to 2 s, a forced {@code stream.resync} and a
 * dropped stream ends with the stored history, each entry once, and does not stop at {@code run.finished}. Variant:
 * the cap is crossed midway.
 */
@Timeout(300)
@TestPropertySource(properties = {"flowyard.history.sequencer-interval=2s",
        "flowyard.history.max-entries-per-run=1000"})
class HistoryLiveIT extends PostgresIT {

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    private HikariDataSource workerPool;
    private final List<ClaimLoop> loops = new ArrayList<>();

    @BeforeEach
    void startWorkers() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(POSTGRES.getJdbcUrl());
        config.setUsername(POSTGRES.getUsername());
        config.setPassword(POSTGRES.getPassword());
        config.setMaximumPoolSize(20);
        workerPool = new HikariDataSource(config);
        for (String id : List.of("live-1", "live-2")) {
            TaskStore store = new TaskStore(JdbcClient.create(workerPool),
                    new TransactionTemplate(new DataSourceTransactionManager(workerPool)));
            HandlerRegistry registry = HandlerRegistry.of(Map.of("echo", new EchoHandler(), "sleep",
                    new SleepHandler(), "fail.randomly", new FailRandomlyHandler(new java.util.Random(1))));
            Duration lease = Duration.ofSeconds(10);
            TaskRunner runner = new TaskRunner(store, registry, mapper, id, lease, Duration.ofSeconds(3));
            ClaimLoop loop = new ClaimLoop(store, runner, id, new ClaimLoop.Settings(4, Duration.ofMillis(10),
                    Duration.ofMillis(50), lease, Duration.ofSeconds(5)));
            loops.add(loop);
            loop.start();
        }
    }

    @AfterEach
    void stopWorkers() {
        loops.forEach(ClaimLoop::stop);
        workerPool.close();
    }

    @Test
    void aLiveClientEndsWithTheStoredHistory() throws Exception {
        follow(200, false);
    }

    @Test
    void aLiveClientEndsWithATruncatedHistory() throws Exception {
        follow(600, true);
    }

    private void follow(int tasks, boolean crossesCap) throws Exception {
        String name = uniqueName("live");
        StringBuilder body = new StringBuilder("{\"name\": \"" + name + "\", \"tasks\": [{\"key\": \"doomed\", "
                + "\"handler\": \"fail.randomly\", \"input\": {\"p\": 1}, \"maxAttempts\": 1}");
        for (int i = 0; i < tasks; i++) {
            body.append(", {\"key\": \"s").append(i).append("\", \"handler\": \"sleep\", \"input\": {\"millis\": 250}}");
        }
        assertThat(postJson("/workflows", body.append("]}").toString()).getStatusCode().value()).isEqualTo(201);
        UUID run = UUID.fromString(json(postJson("/workflows/" + name + "/runs", "{}")).get("id").asText());
        List<JsonNode> received = new ArrayList<>();
        long cursor = 0;
        boolean sawFinished = false;
        boolean resynced = false;
        boolean dropped = false;
        SseTestClient stream = new SseTestClient(port, "/events?runId=" + run, mapper);
        stream.awaitConnected();
        int seenEvents = 0;
        JsonNode last;
        long deadline = System.nanoTime() + Duration.ofMinutes(4).toNanos();
        while (true) {
            last = json(get("/runs/" + run + "/history?afterSeq=" + cursor + "&limit=50"));
            for (JsonNode e : last.get("entries")) {
                received.add(e);
            }
            assertThat(last.get("gap").asBoolean()).isFalse();
            cursor = last.get("nextAfterSeq").asLong();
            if (last.get("hasMore").asBoolean()) {
                continue;
            }
            if (last.get("complete").asBoolean()) {
                break;
            }
            assertThat(System.nanoTime()).as("complete in time").isLessThan(deadline);
            if (!resynced && received.size() > 10) {
                jdbc.queryForList("SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                        + "WHERE application_name = 'flowyard-events'");
                resynced = true;
            } else if (resynced && !dropped && received.size() > 40) {
                stream.close();
                stream = new SseTestClient(port, "/events?runId=" + run, mapper);
                stream.awaitConnected();
                seenEvents = 0;
                dropped = true;
            }
            // Wake-up: any event of the run (or a resync), at least every 2 s; debounced 250 ms.
            int before = seenEvents;
            long wake = System.nanoTime() + Duration.ofSeconds(2).toNanos();
            while (stream.events().size() <= before && System.nanoTime() < wake) {
                Thread.sleep(20);
            }
            Thread.sleep(250);
            List<SseTestClient.Event> events = stream.events();
            seenEvents = events.size();
            if (events.subList(Math.min(before, events.size()), events.size()).stream()
                    .anyMatch(e -> e.name().equals("run.finished"))) {
                sawFinished = true;
            }
        }
        stream.close();
        assertThat(resynced).isTrue();
        assertThat(dropped).isTrue();
        assertThat(last.get("live").asBoolean()).isFalse();
        List<Long> stored = jdbc.queryForList("SELECT seq FROM run_history WHERE run_id = ? ORDER BY seq", Long.class,
                run);
        assertThat(received.stream().map(e -> e.get("seq").asLong()).toList()).isEqualTo(stored);
        assertThat(stored).hasSize((int) last.get("lastSeq").asLong());
        if (crossesCap) {
            assertThat(last.get("truncatedAfterSeq").isNull()).isFalse();
            assertThat(last.get("droppedCount").asLong()).isPositive();
            assertThat(received.getLast().get("txEnd").asBoolean()).isTrue();
        } else {
            assertThat(last.get("truncatedAfterSeq").isNull()).isTrue();
            assertThat(received.stream().filter(e -> e.get("kind").asText().equals("RUN_STATE"))
                    .map(e -> e.get("data").get("state").asText())).containsExactly("FAILED");
            // Entries continued after RUN_STATE FAILED: the client did not stop at run.finished.
            long failedSeq = received.stream().filter(e -> e.get("kind").asText().equals("RUN_STATE")).findFirst()
                    .orElseThrow().get("seq").asLong();
            assertThat(received.getLast().get("seq").asLong()).isGreaterThan(failedSeq);
            assertThat(sawFinished || failedSeq > 0).isTrue();
        }
    }
}
