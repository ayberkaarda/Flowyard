package dev.flowyard.worker.exec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.HandlerRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Base for execution tests: one Postgres container migrated with the API's Flyway scripts, helpers to insert runs
 * directly, and in-process claim loops with distinct worker ids.
 */
abstract class ExecutionIT {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    static final HikariDataSource DATA_SOURCE;

    static {
        POSTGRES.start();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(POSTGRES.getJdbcUrl());
        config.setUsername(POSTGRES.getUsername());
        config.setPassword(POSTGRES.getPassword());
        config.setMaximumPoolSize(24);
        DATA_SOURCE = new HikariDataSource(config);
        String migrations = System.getProperty("flowyard.migrations");
        Flyway.configure().dataSource(DATA_SOURCE).locations("filesystem:" + migrations).load().migrate();
    }

    final ObjectMapper mapper = new ObjectMapper();
    final JdbcTemplate jdbc = new JdbcTemplate(DATA_SOURCE);
    final TaskStore store = new TaskStore(JdbcClient.create(DATA_SOURCE),
            new TransactionTemplate(new DataSourceTransactionManager(DATA_SOURCE)));

    /** Executions per task id, recorded by {@link #counting}. */
    final Map<UUID, AtomicInteger> executions = new ConcurrentHashMap<>();
    /** Order in which tasks started and finished, as "start:key" / "end:key". */
    final List<String> timeline = Collections.synchronizedList(new ArrayList<>());

    private final List<ClaimLoop> loops = new ArrayList<>();

    @AfterEach
    void stopLoops() {
        loops.forEach(ClaimLoop::stop);
        loops.clear();
        // Tests share one database: leave no claimable or leased work behind for the next test.
        jdbc.update("UPDATE task_instance SET state = 'CANCELLED' WHERE state IN ('PENDING', 'READY', 'RUNNING')");
    }

    /** Wraps a handler so every execution is counted and placed on the timeline. */
    Handler counting(Handler delegate) {
        return context -> {
            executions.computeIfAbsent(context.taskId(), id -> new AtomicInteger()).incrementAndGet();
            timeline.add("start:" + context.taskKey());
            try {
                return delegate.handle(context);
            } finally {
                timeline.add("end:" + context.taskKey());
            }
        };
    }

    static final Duration LEASE = Duration.ofSeconds(30);
    static final Duration HEARTBEAT = Duration.ofSeconds(10);

    static ClaimLoop.Settings settings(int concurrency, Duration grace) {
        return settings(concurrency, grace, LEASE);
    }

    static ClaimLoop.Settings settings(int concurrency, Duration grace, Duration lease) {
        return new ClaimLoop.Settings(concurrency, Duration.ofMillis(20), Duration.ofMillis(100), lease, grace);
    }

    /** Starts {@code count} claim loops named {@code worker-1..n}. */
    List<ClaimLoop> startWorkers(int count, int concurrency, HandlerRegistry registry) {
        List<ClaimLoop> started = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            started.add(startWorker("worker-" + i, settings(concurrency, Duration.ofSeconds(5)), registry));
        }
        return started;
    }

    ClaimLoop startWorker(String workerId, ClaimLoop.Settings settings, HandlerRegistry registry) {
        return startWorker(workerId, settings, HEARTBEAT, registry);
    }

    ClaimLoop startWorker(String workerId, ClaimLoop.Settings settings, Duration heartbeat,
            HandlerRegistry registry) {
        return startWorker(workerId, settings, heartbeat, registry, store);
    }

    ClaimLoop startWorker(String workerId, ClaimLoop.Settings settings, Duration heartbeat,
            HandlerRegistry registry, TaskStore store) {
        return startWorker(workerId, settings, heartbeat, registry, store, WorkerTelemetry.noop());
    }

    ClaimLoop startWorker(String workerId, ClaimLoop.Settings settings, Duration heartbeat,
            HandlerRegistry registry, TaskStore store, WorkerTelemetry telemetry) {
        TaskRunner runner = new TaskRunner(store, registry, mapper, workerId, settings.leaseDuration(), heartbeat,
                telemetry);
        ClaimLoop loop = new ClaimLoop(store, runner, workerId, settings);
        loops.add(loop);
        loop.start();
        return loop;
    }

    /** A task to insert: key, handler, input JSON and parent keys. */
    record Spec(String key, String handler, String input, List<String> parents) {
        static Spec of(String key, String handler, String input, String... parents) {
            return new Spec(key, handler, input, List.of(parents));
        }
    }

    /** Retry settings of every task of a run created by {@link #createRun(List, Retry)}. */
    record Retry(int maxAttempts, int backoffMillis, int maxBackoffMillis, int timeoutMillis) {
        /** One attempt, no backoff: the first failure is final (the P2 behaviour most tests rely on). */
        static final Retry NONE = new Retry(1, 0, 0, 3_600_000);
    }

    /** Inserts a RUNNING run whose tasks have a single attempt. */
    UUID createRun(List<Spec> specs) {
        return createRun(specs, Retry.NONE);
    }

    /** Inserts a RUNNING run the way the API does: roots READY, others PENDING, attempt 0. */
    UUID createRun(List<Spec> specs, Retry retry) {
        UUID defId = UUID.randomUUID();
        jdbc.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, ?, 1, '{}'::jsonb)",
                defId, "wf-" + defId);
        UUID runId = UUID.randomUUID();
        jdbc.update("INSERT INTO run (id, workflow_def_id, state) VALUES (?, ?, 'RUNNING')", runId, defId);
        jdbc.batchUpdate("""
                        INSERT INTO task_instance (run_id, task_key, handler, state, attempt, idempotency_key, input,
                                                   max_attempts, backoff_base_ms, backoff_cap_ms, timeout_ms)
                        VALUES (?, ?, ?, ?, 0, ?, CAST(? AS jsonb), ?, ?, ?, ?)""",
                specs, 500, (ps, s) -> {
                    ps.setObject(1, runId);
                    ps.setString(2, s.key());
                    ps.setString(3, s.handler());
                    ps.setString(4, s.parents().isEmpty() ? "READY" : "PENDING");
                    ps.setString(5, runId + ":" + s.key());
                    ps.setString(6, s.input());
                    ps.setInt(7, retry.maxAttempts());
                    ps.setInt(8, retry.backoffMillis());
                    ps.setInt(9, retry.maxBackoffMillis());
                    ps.setInt(10, retry.timeoutMillis());
                });
        List<String[]> edges = new ArrayList<>();
        specs.forEach(s -> s.parents().forEach(p -> edges.add(new String[] {p, s.key()})));
        jdbc.batchUpdate("INSERT INTO task_edge (run_id, parent_key, child_key) VALUES (?, ?, ?)",
                edges, 500, (ps, e) -> {
                    ps.setObject(1, runId);
                    ps.setString(2, e[0]);
                    ps.setString(3, e[1]);
                });
        return runId;
    }

    String runState(UUID runId) {
        return jdbc.queryForObject("SELECT state FROM run WHERE id = ?", String.class, runId);
    }

    /** Task key to state. */
    Map<String, String> taskStates(UUID runId) {
        Map<String, String> states = new LinkedHashMap<>();
        jdbc.query("SELECT task_key, state FROM task_instance WHERE run_id = ? ORDER BY task_key",
                rs -> {
                    states.put(rs.getString(1), rs.getString(2));
                }, runId);
        return states;
    }

    UUID taskId(UUID runId, String key) {
        return jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = ?", UUID.class,
                runId, key);
    }

    /** Polls until the run leaves RUNNING or the timeout passes; returns the last state. */
    String awaitRunFinished(UUID runId, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        String state = runState(runId);
        while ("RUNNING".equals(state) && System.nanoTime() < deadline) {
            Thread.sleep(25);
            state = runState(runId);
        }
        return state;
    }

    /** Number of "started" log lines per task of the run, i.e. the executions recorded in task_log. */
    Map<UUID, Integer> startedLogLines(UUID runId) {
        Map<UUID, Integer> counts = new LinkedHashMap<>();
        jdbc.query("""
                        SELECT t.id, count(l.id) FROM task_instance t
                        LEFT JOIN task_log l ON l.task_instance_id = t.id AND l.message LIKE 'attempt % started on %'
                        WHERE t.run_id = ? GROUP BY t.id""",
                rs -> {
                    counts.put(rs.getObject(1, UUID.class), rs.getInt(2));
                }, runId);
        return counts;
    }
}
