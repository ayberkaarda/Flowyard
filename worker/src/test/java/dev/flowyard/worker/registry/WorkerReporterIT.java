package dev.flowyard.worker.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.flowyard.worker.FlowyardWorkerApplication;
import dev.flowyard.worker.handler.HandlerRegistry;
import java.sql.Array;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * A Java worker in {@code worker_process}: its reports, its end after the drain, and that nothing the registry does can
 * hold the worker up. The tests that start the application check the real order of the lifecycle phases.
 */
@Timeout(90)
class WorkerReporterIT {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final HikariDataSource DATA_SOURCE;
    private static final Duration FAST = Duration.ofMillis(100);

    static {
        POSTGRES.start();
        DATA_SOURCE = pool(8, 5_000);
        Flyway.configure().dataSource(DATA_SOURCE)
                .locations("filesystem:" + System.getProperty("flowyard.migrations")).load().migrate();
    }

    private final JdbcTemplate jdbc = new JdbcTemplate(DATA_SOURCE);
    private final List<WorkerReporter> reporters = new ArrayList<>();

    private static HikariDataSource pool(int size, long connectionTimeoutMillis) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(POSTGRES.getJdbcUrl());
        config.setUsername(POSTGRES.getUsername());
        config.setPassword(POSTGRES.getPassword());
        config.setMaximumPoolSize(size);
        config.setConnectionTimeout(connectionTimeoutMillis);
        return new HikariDataSource(config);
    }

    private WorkerReporter reporter(String workerId, Duration interval) {
        return reporter(DATA_SOURCE, workerId, "1.2.3", interval);
    }

    private WorkerReporter reporter(HikariDataSource pool, String workerId, String version, Duration interval) {
        WorkerReporter reporter = new WorkerReporter(pool, new WorkerReporter.Process(workerId, version,
                List.of("echo", "sleep"), 3), interval, true);
        reporters.add(reporter);
        return reporter;
    }

    @AfterEach
    void clean() {
        reporters.forEach(WorkerReporter::stop);
        jdbc.update("DELETE FROM worker_process");
        jdbc.update("UPDATE task_instance SET state = 'CANCELLED' WHERE state IN ('READY', 'RUNNING')");
    }

    private static void await(String what, Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.call()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for: " + what);
            }
            Thread.sleep(20);
        }
    }

    private long rows(String where, Object... args) {
        return jdbc.queryForObject("SELECT count(*) FROM worker_process WHERE " + where, Long.class, args);
    }

    private static List<String> strings(Object array) throws SQLException {
        return Arrays.asList((String[]) ((Array) array).getArray());
    }

    @Test
    void reportsAtStartAndEveryIntervalAndEndsWhenStopped() throws Exception {
        WorkerReporter reporter = reporter("r-plain", FAST);
        reporter.start();
        await("the first report", () -> rows("worker_id = 'r-plain'") == 1);

        Map<String, Object> first = jdbc.queryForMap("SELECT * FROM worker_process WHERE worker_id = 'r-plain'");
        assertThat(first).containsEntry("incarnation", reporter.incarnation()).containsEntry("kind", "java")
                .containsEntry("version", "1.2.3").containsEntry("concurrency", 3).containsEntry("report_millis", 100)
                .containsEntry("ended_at", null);
        assertThat(strings(first.get("handlers"))).containsExactly("echo", "sleep");
        await("a later report", () -> rows("worker_id = 'r-plain' AND last_seen > ?", first.get("last_seen")) == 1);
        assertThat(rows("worker_id = 'r-plain' AND started_at = ? AND started_at <= last_seen",
                first.get("started_at"))).isEqualTo(1);

        reporter.stop();
        assertThat(reporter.isRunning()).isFalse();
        Object ended = jdbc.queryForObject("SELECT ended_at FROM worker_process WHERE worker_id = 'r-plain'",
                Object.class);
        assertThat(ended).isNotNull();
        Thread.sleep(3 * FAST.toMillis());
        assertThat(rows("worker_id = 'r-plain' AND ended_at = ? AND last_seen = ended_at", ended)).isEqualTo(1);
    }

    @Test
    void aReportThatCommitsAfterTheGoodbyeDoesNotReviveTheRow() throws Exception {
        WorkerReporter reporter = reporter("r-late", FAST);
        reporter.start();
        await("the first report", () -> rows("worker_id = 'r-late'") == 1);
        reporter.stop();
        Map<String, Object> ended = jdbc.queryForMap("SELECT last_seen, ended_at FROM worker_process"
                + " WHERE worker_id = 'r-late'");
        assertThat(ended.get("ended_at")).isNotNull();

        jdbc.update(WorkerReporter.REPORT, reporter.incarnation(), "r-late", null, new String[] {"echo"}, 3, 100, 0L,
                false);
        assertThat(jdbc.queryForMap("SELECT last_seen, ended_at FROM worker_process WHERE worker_id = 'r-late'"))
                .isEqualTo(ended);
    }

    @Test
    void theRowComesBackWholeAfterTheTableWasEmptied() throws Exception {
        reporter("r-refill", FAST).start();
        await("the first report", () -> rows("worker_id = 'r-refill'") == 1);
        Thread.sleep(500);
        jdbc.update("TRUNCATE worker_process");
        await("the row again", () -> rows("worker_id = 'r-refill' AND handlers = '{echo,sleep}' AND concurrency = 3"
                + " AND ended_at IS NULL") == 1);
        // The start is the process's, not that of the new row.
        assertThat(rows("worker_id = 'r-refill' AND last_seen - started_at >= interval '400 milliseconds'")).isEqualTo(1);
    }

    @Test
    void twoProcessesWithOneWorkerIdHaveARowEachAndEndOnTheirOwn() throws Exception {
        WorkerReporter one = reporter("r-twin", FAST);
        WorkerReporter two = reporter("r-twin", FAST);
        one.start();
        two.start();
        await("both rows", () -> rows("worker_id = 'r-twin' AND ended_at IS NULL") == 2);
        one.stop();
        assertThat(rows("incarnation = ? AND ended_at IS NOT NULL", one.incarnation())).isEqualTo(1);
        Thread.sleep(3 * FAST.toMillis());
        assertThat(rows("incarnation = ? AND ended_at IS NULL", two.incarnation())).isEqualTo(1);
    }

    @Test
    void aVersionTheTableWouldRefuseIsCutAndAnUnknownOneStaysNull() throws Exception {
        reporter(DATA_SOURCE, "r-long", "9".repeat(60), FAST).start();
        reporter(DATA_SOURCE, "r-none", null, FAST).start();
        await("both rows", () -> rows("(worker_id = 'r-long' AND version = ?)"
                + " OR (worker_id = 'r-none' AND version IS NULL)", "9".repeat(40)) == 2);
    }

    @Test
    void aLockedTableCostsTheReporterItsConnectionForTwoSecondsAtMost() throws Exception {
        try (HikariDataSource single = pool(1, 5_000); Connection locker = DATA_SOURCE.getConnection()) {
            locker.setAutoCommit(false);
            try (Statement s = locker.createStatement()) {
                s.execute("LOCK TABLE worker_process");
            }
            WorkerReporter reporter = reporter(single, "r-locked", null, Duration.ofMinutes(1));
            reporter.start();
            awaitBlockedReport();
            // A task's heartbeat or log write would wait like this, with the same connection timeout of 5 s.
            assertThat(new JdbcTemplate(single).queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
            locker.rollback();
        }
    }

    @Test
    void aFullPoolNeitherBlocksStartNorHoldsUpStop() throws Exception {
        try (HikariDataSource single = pool(1, 60_000); Connection held = single.getConnection()) {
            assertThat(held.isValid(1)).isTrue();
            WorkerReporter reporter = reporter(single, "r-full", null, FAST);
            long start = System.nanoTime();
            reporter.start();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
            await("the report to wait for a connection",
                    () -> single.getHikariPoolMXBean().getThreadsAwaitingConnection() == 1);
            start = System.nanoTime();
            reporter.stop();
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .isLessThan(WorkerReporter.STOP_WAIT.plusSeconds(2));
            // The pool goes first, as in the application: the report that still waits must not get the connection.
            single.close();
            assertThat(rows("worker_id = 'r-full'")).isZero();
        }
    }

    @Test
    void aLockedTableDoesNotHoldUpStop() throws Exception {
        WorkerReporter reporter = reporter("r-stuck", FAST);
        reporter.start();
        await("the first report", () -> rows("worker_id = 'r-stuck'") == 1);
        try (Connection locker = DATA_SOURCE.getConnection()) {
            locker.setAutoCommit(false);
            try (Statement s = locker.createStatement()) {
                s.execute("LOCK TABLE worker_process");
            }
            awaitBlockedReport();
            long start = System.nanoTime();
            reporter.stop();
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .isLessThan(WorkerReporter.STOP_WAIT.plusSeconds(1));
            assertThat(reporter.isRunning()).isFalse();
            locker.rollback();
        }
    }

    private void awaitBlockedReport() throws Exception {
        await("a report to wait for the table", () -> jdbc.queryForObject("SELECT count(*) FROM pg_locks"
                + " WHERE relation = 'worker_process'::regclass AND NOT granted", Long.class) == 1);
    }

    @Test
    void anIntervalOutsideItsLimitsIsRefused() {
        for (Duration bad : List.of(Duration.ZERO, Duration.ofMillis(-1), Duration.ofMillis(99), Duration.ofHours(2))) {
            assertThatThrownBy(() -> reporter("r-bad", bad)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("flowyard.worker.report-interval");
        }
    }

    // ---- The application ----

    private ConfigurableApplicationContext application(String workerId, String... properties) {
        List<String> args = new ArrayList<>(List.of("--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(), "--server.port=0",
                // Only the tests have Flyway on the classpath; a worker never migrates.
                "--spring.flyway.enabled=false",
                "--flowyard.management.port=-1", "--flowyard.worker.id=" + workerId,
                "--flowyard.worker.concurrency=2", "--flowyard.worker.poll-interval=20ms",
                "--flowyard.worker.max-poll-interval=50ms", "--flowyard.worker.report-interval=200ms"));
        args.addAll(List.of(properties));
        return new SpringApplicationBuilder(FlowyardWorkerApplication.class).run(args.toArray(String[]::new));
    }

    /** A run with one {@code sleep} task; returns the task id. */
    private UUID sleepTask(long millis) {
        UUID def = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        jdbc.update("INSERT INTO workflow_def (id, name, version, definition) VALUES (?, ?, 1, '{}'::jsonb)", def,
                "wf-" + def);
        jdbc.update("INSERT INTO run (id, workflow_def_id, state) VALUES (?, ?, 'RUNNING')", run, def);
        return jdbc.queryForObject("""
                INSERT INTO task_instance (run_id, task_key, handler, state, attempt, idempotency_key, input,
                                           max_attempts, backoff_base_ms, backoff_cap_ms, timeout_ms)
                VALUES (?, 's', 'sleep', 'READY', 0, ?, jsonb_build_object('millis', ?::bigint), 1, 0, 0, 60000)
                RETURNING id""", UUID.class, run, run + ":s", millis);
    }

    private String taskState(UUID task) {
        return jdbc.queryForObject("SELECT state FROM task_instance WHERE id = ?", String.class, task);
    }

    @Test
    void aDrainingWorkerStaysLiveAndEndsAfterItsLastTask() throws Exception {
        ConfigurableApplicationContext worker = application("r-drain");
        Thread closing = new Thread(worker::close);
        try {
            UUID task = sleepTask(3_000);
            await("the task to run", () -> taskState(task).equals("RUNNING"));
            await("the first report", () -> rows("worker_id = 'r-drain'") == 1);
            Map<String, Object> row = jdbc.queryForMap("SELECT handlers, concurrency, report_millis, ended_at"
                    + " FROM worker_process WHERE worker_id = 'r-drain'");
            assertThat(row).containsEntry("concurrency", 2).containsEntry("report_millis", 200)
                    .containsEntry("ended_at", null);
            assertThat(strings(row.get("handlers")))
                    .containsExactlyElementsOf(worker.getBean(HandlerRegistry.class).names());

            closing.start();
            Object before = jdbc.queryForObject("SELECT now()", Object.class);
            await("a report one second into the drain", () -> rows("worker_id = 'r-drain' AND ended_at IS NULL"
                    + " AND last_seen > ?::timestamptz + interval '1 second'", before) == 1);
            assertThat(taskState(task)).isEqualTo("RUNNING");

            closing.join(30_000);
            assertThat(closing.isAlive()).isFalse();
            assertThat(taskState(task)).isEqualTo("SUCCEEDED");
            assertThat(jdbc.queryForObject("SELECT p.ended_at >= t.finished_at FROM worker_process p, task_instance t"
                    + " WHERE p.worker_id = 'r-drain' AND t.id = ?", Boolean.class, task)).isTrue();
        } finally {
            worker.close();
        }
    }

    @Test
    void aWorkerRunsItsTasksWithoutTheTableAndReportsOnceItIsThere() throws Exception {
        jdbc.execute("ALTER TABLE worker_process RENAME TO worker_process_later");
        try (ConfigurableApplicationContext worker = application("r-early")) {
            try {
                UUID task = sleepTask(300);
                await("the task to succeed", () -> taskState(task).equals("SUCCEEDED"));
                assertThat(worker.isActive()).isTrue();
            } finally {
                jdbc.execute("ALTER TABLE worker_process_later RENAME TO worker_process");
            }
            await("the report", () -> rows("worker_id = 'r-early' AND ended_at IS NULL") == 1);
        }
        assertThat(rows("worker_id = 'r-early' AND ended_at IS NOT NULL")).isEqualTo(1);
    }

    /** Refuses connections to the tests' database and cuts those of the application while {@code body} runs. */
    private static void withoutDatabase(Callable<?> body) throws Exception {
        String database = POSTGRES.getDatabaseName();
        try (Connection outside = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl().replace("/" + database, "/postgres"), POSTGRES.getUsername(),
                        POSTGRES.getPassword());
                Statement s = outside.createStatement()) {
            s.execute("ALTER DATABASE " + database + " ALLOW_CONNECTIONS false");
            try {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE application_name = 'flowyard-worker'");
                body.call();
            } finally {
                s.execute("ALTER DATABASE " + database + " ALLOW_CONNECTIONS true");
            }
        }
    }

    @Test
    void theReportsComeBackAfterADatabaseOutage() throws Exception {
        try (ConfigurableApplicationContext worker = application("r-outage",
                "--spring.datasource.hikari.connection-timeout=300")) {
            await("the first report", () -> rows("worker_id = 'r-outage'") == 1);
            withoutDatabase(() -> {
                // Several reports in a row get no connection.
                Thread.sleep(1_500);
                assertThat(rows("worker_id = 'r-outage' AND last_seen > now() - interval '1 second'")).isZero();
                return null;
            });
            await("a report after the outage", () -> rows("worker_id = 'r-outage' AND ended_at IS NULL"
                    + " AND last_seen > now() - interval '1 second'") == 1);
            assertThat(worker.isActive()).isTrue();
        }
    }

    /** Takes 15 s: the worker's own isolation check waits that long for the database before it starts without one. */
    @Test
    void aWorkerStartedWithoutADatabaseReportsOnceThereIsOne() throws Exception {
        List<ConfigurableApplicationContext> started = new ArrayList<>();
        try {
            withoutDatabase(() -> {
                started.add(application("r-dark", "--spring.datasource.hikari.connection-timeout=300"));
                assertThat(started.getFirst().getBean(WorkerReporter.class).isRunning()).isTrue();
                // The first reports fail.
                Thread.sleep(1_000);
                assertThat(rows("worker_id = 'r-dark'")).isZero();
                return null;
            });
            await("the first report", () -> rows("worker_id = 'r-dark' AND ended_at IS NULL") == 1);
        } finally {
            started.forEach(ConfigurableApplicationContext::close);
        }
        assertThat(rows("worker_id = 'r-dark' AND ended_at IS NOT NULL")).isEqualTo(1);
    }

    @Test
    void aWorkerThatIsSwitchedOffDoesNotReport() throws Exception {
        try (ConfigurableApplicationContext worker = application("r-off", "--flowyard.worker.enabled=false")) {
            assertThat(worker.getBean(WorkerReporter.class).isRunning()).isFalse();
            Thread.sleep(600);
        }
        assertThat(rows("worker_id = 'r-off'")).isZero();
    }
}
