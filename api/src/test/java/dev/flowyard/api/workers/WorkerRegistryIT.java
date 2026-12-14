package dev.flowyard.api.workers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.flowyard.api.leader.TestDatabases;
import dev.flowyard.api.leader.TestDatabases.Db;
import dev.flowyard.api.web.ServiceUnavailableException;
import dev.flowyard.api.workerapi.WorkerApiProperties;
import dev.flowyard.api.workers.WorkerRegistry.Worker;
import dev.flowyard.api.workers.WorkerRegistry.Workers;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/**
 * The worker registry and its cleaner on rows written directly: states and their limits, restarts, duplicate ids, the
 * cap, locked tables and the fixed labels of the gauge. A fresh database per test. The remote session expiry is the
 * default, three heartbeats of 10 s.
 */
@Timeout(120)
class WorkerRegistryIT {

    private Db db;
    private WorkerRegistry registry;
    private WorkerRegistryCleaner cleaner;
    private UUID run;

    @BeforeEach
    void database() {
        db = TestDatabases.create();
        registry = new WorkerRegistry(db.client(), db.tx(), new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("flowyard.worker-api", WorkerApiProperties.class));
        cleaner = new WorkerRegistryCleaner(db.client());
        db.jdbc().update("INSERT INTO worker_credential (name, secret_digest) VALUES ('pool', decode(repeat('00', 32), "
                + "'hex'))");
        UUID workflow = db.jdbc().queryForObject("INSERT INTO workflow_def (name, version, definition) "
                + "VALUES ('w', 1, '{}') RETURNING id", UUID.class);
        run = db.jdbc().queryForObject("INSERT INTO run (workflow_def_id, state) VALUES (?, 'RUNNING') RETURNING id",
                UUID.class, workflow);
    }

    @AfterEach
    void close() {
        db.close();
    }

    /** A process that reports every 10 s, with ages in seconds; {@code endedAgo} null while it runs. */
    private void process(String id, int startedAgo, int seenAgo, Integer endedAgo) {
        db.jdbc().update("""
                INSERT INTO worker_process (incarnation, worker_id, kind, version, handlers, concurrency, report_millis,
                                            started_at, last_seen, ended_at)
                VALUES (gen_random_uuid(), ?, 'java', '1.2.3', '{echo,sleep}', 4, 10000,
                        now() - ? * interval '1 second', now() - ? * interval '1 second',
                        now() - ?::int * interval '1 second')""", id, startedAgo, seenAgo, endedAgo);
    }

    private void session(String id, String kind, int startedAgo, int seenAgo, Integer endedAgo, boolean replaced) {
        db.jdbc().update("""
                INSERT INTO worker_session (session_id, worker_id, credential, incarnation, kind, version, handlers,
                                            concurrency, started_at, last_seen, ended_at, replaced_at)
                VALUES (gen_random_uuid(), ?, 'pool', gen_random_uuid(), ?, '0.12.0', '{echo}', 8,
                        now() - ? * interval '1 second', now() - ? * interval '1 second',
                        now() - ?::int * interval '1 second', CASE WHEN ? THEN now() END)""",
                id, kind, startedAgo, seenAgo, endedAgo, replaced);
    }

    /** {@code n} sessions {@code credential:0001} and up of a new credential. */
    private void sessions(String credential, int n, int seenAgo) {
        db.jdbc().update("INSERT INTO worker_credential (name, secret_digest) VALUES (?, decode(repeat('00', 32), "
                + "'hex'))", credential);
        db.jdbc().update("""
                INSERT INTO worker_session (session_id, worker_id, credential, incarnation, kind, handlers,
                                            concurrency, last_seen)
                SELECT gen_random_uuid(), ? || ':' || lpad(g::text, 4, '0'), ?, gen_random_uuid(), 'go', '{echo}', 1,
                       now() - ? * interval '1 second'
                FROM generate_series(1, ?) g""", credential, credential, seenAgo, n);
    }

    private void runningTasks(String workerId, int n) {
        db.jdbc().update("""
                INSERT INTO task_instance (run_id, task_key, handler, state, attempt, lease_until, lease_token,
                                           worker_id, started_at)
                SELECT ?, ? || '-' || g, 'echo', 'RUNNING', 1, now() + interval '1 hour', gen_random_uuid(), ?, now()
                FROM generate_series(1, ?) g""", run, workerId, workerId, n);
    }

    private static List<String> states(Workers workers) {
        return workers.workers().stream().map(w -> w.workerId() + " " + w.state()).toList();
    }

    @Test
    void everyStateAndItsLimitInOneOrder() {
        // 10 s and more away from every limit, so a pause of the machine changes nothing.
        process("j-live", 100, 20, null);
        process("j-lost", 2000, 40, null);
        process("j-lost-shown", 2000, 30 + 14 * 60, null);
        process("j-lost-hidden", 2000, 30 + 16 * 60, null);
        process("j-ended", 2000, 14 * 60, 14 * 60);
        process("j-ended-hidden", 2000, 16 * 60, 16 * 60);
        session("pool:live", "go", 100, 20, null, false);
        session("pool:lost", "go", 100, 40, null, false);
        session("pool:ended", "go", 100, 3, 3, false);
        session("pool:replaced", "go", 100, 3, null, true);
        runningTasks("j-live", 3);
        runningTasks("pool:live", 2);
        runningTasks("old-java", 1);
        runningTasks("pool:forgotten", 5);

        Workers read = registry.read();

        assertThat(states(read)).containsExactly("j-live live", "pool:live live", "old-java unregistered",
                "pool:forgotten unregistered", "j-lost lost", "j-lost-shown lost", "pool:lost lost", "j-ended ended",
                "pool:ended ended");
        assertThat(read.truncated()).isFalse();
        Worker java = read.workers().get(0);
        assertThat(java.connection()).isEqualTo("database");
        assertThat(java.kind()).isEqualTo("java");
        assertThat(java.version()).isEqualTo("1.2.3");
        assertThat(java.credential()).isNull();
        assertThat(java.handlers()).containsExactly("echo", "sleep");
        assertThat(java.handlerCount()).isEqualTo(2);
        assertThat(java.concurrency()).isEqualTo(4);
        assertThat(java.runningTasks()).isEqualTo(3);
        assertThat(java.duplicateId()).isFalse();
        assertThat(java.expiresAfterMillis()).isEqualTo(30_000);
        assertThat(java.lastSeenAgoMillis()).isBetween(20_000L, 30_000L);
        assertThat(Duration.between(java.lastSeenAt(), read.sampledAt()).toMillis())
                .isEqualTo(java.lastSeenAgoMillis());
        assertThat(java.endedAt()).isNull();
        Worker remote = read.workers().get(1);
        assertThat(remote.connection()).isEqualTo("worker-api");
        assertThat(remote.kind()).isEqualTo("go");
        assertThat(remote.credential()).isEqualTo("pool");
        assertThat(remote.runningTasks()).isEqualTo(2);
        assertThat(remote.expiresAfterMillis()).isEqualTo(30_000);
        assertThat(read.workers().get(2)).isEqualTo(new Worker("old-java", "database", null, null, null,
                "unregistered", false, null, 1, null, null, null, null, null, null, null));
        assertThat(read.workers().get(3).connection()).isEqualTo("worker-api");
        assertThat(read.workers().get(4).runningTasks()).as("registered, holds nothing").isZero();
        assertThat(read.workers().get(7).endedAt()).isNotNull();
    }

    @Test
    void aRestartHidesTheRowsBeforeItAndNotThoseOfALaterProcess() {
        process("restarted", 500, 60, null);
        process("restarted", 400, 50, 50);
        process("restarted", 30, 1, null);
        // Two processes with one id; the later one died.
        process("pair", 500, 1, null);
        process("pair", 100, 60, null);
        session("pool:again", "go", 500, 60, 60, false);
        session("pool:again", "go", 30, 1, null, false);

        assertThat(states(registry.read())).containsExactly("pair live", "restarted live", "pool:again live",
                "pair lost");
    }

    @Test
    void twoLiveProcessesWithOneIdAreBothShownAndMarked() {
        process("twice", 100, 1, null);
        process("twice", 50, 2, null);
        process("once", 50, 2, null);
        runningTasks("twice", 2);

        List<Worker> workers = registry.read().workers();

        assertThat(workers).extracting(Worker::workerId).containsExactly("once", "twice", "twice");
        assertThat(workers).extracting(Worker::duplicateId).containsExactly(false, true, true);
        // A task stores the id, not the process: each shows the tasks of the id.
        assertThat(workers).extracting(Worker::runningTasks).containsExactly(0, 2, 2);
    }

    @Test
    void aLongListOfHandlersIsSortedCutAndCounted() {
        session("pool:many", "go", 100, 1, null, false);
        db.jdbc().update("""
                UPDATE worker_session SET handlers = ARRAY(
                    SELECT rpad('h' || lpad(g::text, 4, '0'), 100, 'x') FROM generate_series(1000, 1, -1) g)""");

        Worker worker = registry.read().workers().get(0);

        assertThat(worker.handlerCount()).isEqualTo(1000);
        assertThat(worker.handlers()).hasSize(50).isSorted();
        assertThat(worker.handlers().get(0)).startsWith("h0001x");
        assertThat(worker.handlers().get(49)).startsWith("h0050x");
    }

    @Test
    void theListIsCutAt500WithTheLiveWorkersFirst() {
        for (int i = 0; i < 3; i++) {
            process("live-" + i, 100, 1, null);
        }
        // 497 lost sessions of 5 credentials, none over its own limit.
        for (int c = 0; c < 5; c++) {
            sessions("pool" + c, c == 0 ? 97 : 100, 60);
        }
        assertThat(registry.read()).satisfies(full -> {
            assertThat(full.workers()).hasSize(500);
            assertThat(full.truncated()).isFalse();
        });

        // Two rows too many, so the last one is not even read. It is lost and still holds a task, but it has a row: it
        // must not come back as unregistered.
        sessions("poolz", 2, 60);
        runningTasks("poolz:0002", 1);
        runningTasks("unknown", 1);

        Workers cut = registry.read();
        assertThat(cut.truncated()).isTrue();
        assertThat(cut.workers()).hasSize(500);
        assertThat(states(cut).subList(0, 5)).containsExactly("live-0 live", "live-1 live", "live-2 live",
                "unknown unregistered", "pool0:0001 lost");
        assertThat(cut.workers()).extracting(Worker::workerId).doesNotContain("poolz:0002");
    }

    @Test
    void oneCredentialWithManyInstancesPushesNobodyOffTheList() {
        // Ids that sort before all others.
        sessions("aaa", 500, 1);
        sessions("bbb", 100, 1);
        process("java", 100, 1, null);
        process("java-lost", 100, 60, null);
        session("pool:live", "go", 100, 1, null, false);
        runningTasks("old-java", 1);
        // Registered, beyond the credential's limit and busy.
        runningTasks("aaa:0400", 1);

        Workers read = registry.read();

        assertThat(read.truncated()).isTrue();
        assertThat(read.workers().stream().filter(w -> "aaa".equals(w.credential()))).hasSize(100);
        assertThat(read.workers().stream().filter(w -> "bbb".equals(w.credential()))).hasSize(100);
        assertThat(states(read).get(0)).isEqualTo("java live");
        assertThat(states(read)).hasSize(204).endsWith("pool:live live", "old-java unregistered", "java-lost lost");

        db.jdbc().update("DELETE FROM worker_session WHERE worker_id > 'aaa:0100' AND credential = 'aaa'");
        assertThat(registry.read().truncated()).as("exactly 100 rows of a credential").isFalse();
    }

    @Test
    void aLockedTaskTableLeavesTheRunningTasksUnknown() throws Exception {
        process("j", 100, 1, null);
        runningTasks("j", 1);
        runningTasks("old-java", 1);
        try (Connection stall = db.dataSource().getConnection(); Statement statement = stall.createStatement()) {
            stall.setAutoCommit(false);
            statement.execute("LOCK TABLE task_instance IN ACCESS EXCLUSIVE MODE");
            long start = System.nanoTime();

            Workers read = registry.read();

            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
            assertThat(states(read)).containsExactly("j live");
            assertThat(read.workers().get(0).runningTasks()).isNull();
            stall.rollback();
        }
        assertThat(registry.read().workers()).extracting(Worker::runningTasks).containsExactly(1, 1);
    }

    @Test
    void aLockedRegistryIsUnavailableWithinItsTimeout() throws Exception {
        try (Connection other = db.dataSource().getConnection(); Statement statement = other.createStatement()) {
            other.setAutoCommit(false);
            statement.execute("LOCK TABLE worker_process IN ACCESS EXCLUSIVE MODE");
            long start = System.nanoTime();
            assertThatThrownBy(registry::read).isInstanceOf(ServiceUnavailableException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
            other.rollback();
        }
    }

    @Test
    void theGaugeCountsLiveWorkersUnderFixedLabelsOnly() {
        process("j1", 100, 1, null);
        process("j2", 100, 1, null);
        process("j-lost", 100, 60, null);
        process("j-ended", 100, 1, 1);
        session("pool:g", "go", 100, 1, null, false);
        session("pool:g-replaced", "go", 100, 1, null, true);
        session("pool:r", "rust", 100, 1, null, false);
        // A remote worker that calls itself java is not one.
        session("pool:j", "java", 100, 1, null, false);

        assertThat(registry.liveByKind()).containsExactlyInAnyOrderEntriesOf(Map.of("java", 2L, "go", 1L, "other", 2L));
        assertThat(WorkerRegistry.KIND_LABELS).containsAll(registry.liveByKind().keySet());
    }

    @Test
    void theCleanerDeletesWhatNobodyReportedForAnHour() {
        process("keep", 9000, 3600, null);
        process("old", 9000, 3700, null);
        process("old-ended", 9000, 3700, 3700);
        // Reports every 50 minutes: lost after 150, so still live here.
        process("slow", 9000, 5400, null);
        db.jdbc().update("UPDATE worker_process SET report_millis = 3000000 WHERE worker_id = 'slow'");
        session("pool:keep", "go", 9000, 3500, null, false);
        session("pool:keep-replaced", "go", 9000, 3500, null, true);
        session("pool:old", "go", 9000, 3700, null, false);
        session("pool:old-replaced", "go", 9000, 3700, null, true);

        cleaner.pass(() -> false);
        assertThat(ids()).as("no work without a term").hasSize(8);
        cleaner.pass(() -> true);

        assertThat(ids()).containsExactly("keep", "pool:keep", "pool:keep-replaced", "slow");
    }

    @Test
    void theCleanerWorksInBatchesAndStopsWithTheTerm() {
        db.jdbc().update("""
                INSERT INTO worker_process (incarnation, worker_id, kind, handlers, concurrency, report_millis,
                                            started_at, last_seen)
                SELECT gen_random_uuid(), 'old-' || g, 'java', '{}', 1, 1000, now() - interval '1 day',
                       now() - interval '1 day'
                FROM generate_series(1, 2500) g""");
        AtomicInteger checks = new AtomicInteger();
        cleaner.pass(() -> checks.incrementAndGet() <= 1);
        assertThat(ids()).hasSize(1500);
        cleaner.pass(() -> true);
        assertThat(ids()).isEmpty();
    }

    @Test
    void theCleanerSkipsARowSomeoneElseHolds() throws Exception {
        session("pool:held", "go", 9000, 7200, null, false);
        session("pool:free", "go", 9000, 7200, null, false);
        try (Connection other = db.dataSource().getConnection(); Statement statement = other.createStatement()) {
            other.setAutoCommit(false);
            statement.execute("SELECT 1 FROM worker_session WHERE worker_id = 'pool:held' FOR UPDATE");
            cleaner.pass(() -> true);
            assertThat(ids()).containsExactly("pool:held");
            other.rollback();
        }
        cleaner.pass(() -> true);
        assertThat(ids()).isEmpty();
    }

    @Test
    void theRunningTasksAreCountedThroughAPartialIndex() {
        db.jdbc().update("""
                INSERT INTO task_instance (run_id, task_key, handler, state)
                SELECT ?, 'done-' || g, 'echo', 'SUCCEEDED' FROM generate_series(1, 60000) g""", run);
        for (int i = 0; i < 20; i++) {
            runningTasks("w-" + i, 150);
        }
        db.jdbc().execute("ANALYZE task_instance");

        String plan = String.join("\n", db.jdbc().queryForList("EXPLAIN ANALYZE " + WorkerRegistry.RUNNING_TASKS,
                String.class));

        System.out.println("running tasks by worker, 3,000 of 63,000:\n" + plan);
        assertThat(plan).doesNotContain("Seq Scan").contains("ix_task_instance_");
    }

    private List<String> ids() {
        return db.jdbc().queryForList("SELECT worker_id FROM worker_process UNION ALL SELECT worker_id FROM "
                + "worker_session ORDER BY worker_id", String.class);
    }
}
