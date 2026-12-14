package dev.flowyard.api.leader;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Rows for the leader-only job tests, written directly (no API): expired leases and runs the sweep repairs. A run commits
 * together with its tasks and edges: a sweep that saw a part of it would finish the run, one repair too many.
 */
public final class Fixtures {

    private Fixtures() {
    }

    /** A term for tests outside this package, with the given epoch, current until ended (demote-after 1 h). */
    public static Term term(long epoch) {
        return new Term(epoch, "test", Instant.now(), Duration.ofHours(1), System::nanoTime, System.nanoTime());
    }

    public static void end(Term term) {
        term.end();
    }

    private static UUID workflow(JdbcTemplate jdbc) {
        return jdbc.queryForObject("INSERT INTO workflow_def (name, version, definition) VALUES (?, 1, '{}') "
                + "RETURNING id", UUID.class, "fixture-" + UUID.randomUUID());
    }

    private static <T> T inOneTransaction(JdbcTemplate jdbc, Supplier<T> rows) {
        return new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()))
                .execute(status -> rows.get());
    }

    /** One RUNNING run with {@code n} RUNNING tasks whose leases expired, held by worker {@code gone}. */
    public static UUID expiredLeases(JdbcTemplate jdbc, int n, int maxAttempts) {
        return inOneTransaction(jdbc, () -> insertExpiredLeases(jdbc, n, maxAttempts));
    }

    private static UUID insertExpiredLeases(JdbcTemplate jdbc, int n, int maxAttempts) {
        UUID run = jdbc.queryForObject("INSERT INTO run (workflow_def_id, state) VALUES (?, 'RUNNING') RETURNING id",
                UUID.class, workflow(jdbc));
        jdbc.update("""
                INSERT INTO task_instance (run_id, task_key, handler, state, attempt, max_attempts, lease_until,
                                           lease_token, worker_id, started_at, backoff_base_ms, backoff_cap_ms)
                SELECT ?, 't' || g, 'sleep', 'RUNNING', 1, ?, now() - interval '1 second', gen_random_uuid(),
                       'gone', now(), 0, 0
                FROM generate_series(1, ?) g""", run, maxAttempts, n);
        return run;
    }

    /**
     * {@code n} runs the sweep must repair, each once: half of them have every task SUCCEEDED (the run must
     * finish), the other half a SUCCEEDED parent and a PENDING child (the child must be promoted).
     */
    public static List<UUID> repairableRuns(JdbcTemplate jdbc, int n) {
        return inOneTransaction(jdbc, () -> insertRepairableRuns(jdbc, n));
    }

    private static List<UUID> insertRepairableRuns(JdbcTemplate jdbc, int n) {
        UUID workflow = workflow(jdbc);
        List<UUID> runs = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            UUID run = jdbc.queryForObject("INSERT INTO run (workflow_def_id, state) VALUES (?, 'RUNNING') "
                    + "RETURNING id", UUID.class, workflow);
            jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, attempt, finished_at) "
                    + "VALUES (?, 'a', 'echo', 'SUCCEEDED', 1, now())", run);
            if (i % 2 == 1) {
                jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state) "
                        + "VALUES (?, 'b', 'echo', 'PENDING')", run);
                jdbc.update("INSERT INTO task_edge (run_id, parent_key, child_key) VALUES (?, 'a', 'b')", run);
            }
            runs.add(run);
        }
        return runs;
    }

    /** Outbox events of a type whose JSON field {@code field} equals {@code value}. */
    public static long events(JdbcTemplate jdbc, String type, String field, Object value) {
        return jdbc.queryForObject("SELECT count(*) FROM event_outbox WHERE payload::jsonb ->> 'type' = ? "
                + "AND payload::jsonb ->> ? = ?", Long.class, type, field, value.toString());
    }
}
