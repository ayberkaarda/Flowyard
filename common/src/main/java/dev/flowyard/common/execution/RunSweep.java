package dev.flowyard.common.execution;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The safety sweep of one run: re-applies upstream-failure propagation, child promotion and run completion, the
 * rules the completion and failure paths apply. Every statement is idempotent and re-checks state, so a sweep may
 * overlap a completion or a post-commit finish check and the change still happens once.
 *
 * <p>Locks the run row first ({@link ExecutionSql#LOCK_RUN}), then every task of the run that has not succeeded in
 * ascending id ({@link ExecutionSql#LOCK_OPEN_TASKS}), the order of every multi-row change of a run (ADR 0004).
 * {@link #sweep} must run inside a transaction.
 */
public final class RunSweep {

    /** What one sweep of a run changed. */
    public record Repairs(int promoted, int upstreamFailed, int finished) {
    }

    private final JdbcClient jdbc;

    public RunSweep(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Runs with something to repair, at most {@code limit} ({@link ExecutionSql#SWEEP_CANDIDATE_RUNS}). */
    public List<UUID> candidates(int limit) {
        return jdbc.sql(ExecutionSql.SWEEP_CANDIDATE_RUNS).param("limit", limit).query(UUID.class).list();
    }

    /** Sweeps one run; must run inside a transaction. */
    public Repairs sweep(UUID runId) {
        jdbc.sql(ExecutionSql.SET_HISTORY_CAUSE).param("cause", "SWEEP").query().listOfRows();
        jdbc.sql(ExecutionSql.LOCK_RUN).param("runId", runId).query().listOfRows();
        jdbc.sql(ExecutionSql.LOCK_OPEN_TASKS).param("runId", runId).query().listOfRows();
        int upstreamFailed = 0;
        int level;
        do {
            level = jdbc.sql(ExecutionSql.UPSTREAM_FAILED_RUN).param("runId", runId).update();
            upstreamFailed += level;
        } while (level > 0);
        int promoted = jdbc.sql(ExecutionSql.PROMOTE_RUN).param("runId", runId).update();
        int finished = jdbc.sql(ExecutionSql.FAIL_RUN_IF_DEAD).param("runId", runId).update()
                + jdbc.sql(ExecutionSql.FINISH_RUN_IF_SUCCEEDED).param("runId", runId).update();
        return new Repairs(promoted, upstreamFailed, finished);
    }
}
