package dev.flowyard.api.workerapi;

import dev.flowyard.api.workerapi.WorkerApiService.LogLine;
import dev.flowyard.common.execution.AttemptFailures.Outcome;
import dev.flowyard.common.execution.AttemptFailures.Result;
import dev.flowyard.worker.exec.ClaimedTask;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The task log lines of the worker API and the receipts that make a repeated call recognisable (ADR 0012, deviation
 * 27). {@code worker_lease_receipt} holds one row per lease that needed one: the number of its last log batch, which
 * commits with the batch's lines, and the retry policy's answer, which commits with the failed attempt.
 *
 * <p>Lock order: the task row before the receipt, as in the transaction of a failed attempt, which writes the receipt
 * last. One that schedules a retry locks the task {@code FOR UPDATE}, so a numbered batch takes the key share lock that
 * the foreign key of {@code task_log} needs anyway before it touches the receipt; the other way round the two could
 * wait for each other. A last attempt locks the task {@code FOR NO KEY UPDATE}, which lets the batch through to the
 * receipt: it waits there and can store its lines right after the failure.
 */
final class LeaseReceipts {

    /** The batch number of the lines an outcome carries: above every number a worker may use. */
    static final int OUTCOME_BATCH = Integer.MAX_VALUE;
    /** The largest batch number of a worker. */
    static final int MAX_SEQ = OUTCOME_BATCH - 1;

    /** What became of a log batch. */
    enum Batch {
        WRITTEN,
        /** A batch with this number or a later one is stored: nothing was written. */
        REPLAYED,
        /** The worker no longer holds the lease of a running attempt: nothing was written. */
        LEASE_LOST
    }

    /** The recorded end of a failed attempt; {@code retryInMillis} is what is left of the delay, null when dead. */
    record Receipt(boolean dead, Long retryInMillis, int attempt, int maxAttempts) {
    }

    /**
     * Joined into an insert of task log lines: its commit does not wait for the WAL flush. Every other commit still
     * does, and a flush covers all WAL before it, so lines written before an outcome are durable when the outcome is;
     * only the newest lines (under a second) can be lost, and only when the database server itself crashes. Without it
     * the lines of a short task hold a connection of this small pool for a flush of their own (ADR 0012, deviation
     * 24). Never in a statement of a transaction that records an outcome: the outcome would not wait either.
     */
    static final String WITHOUT_FLUSH_WAIT = "(SELECT set_config('synchronous_commit', 'off', true)) AS relaxed";

    private static final String RUNNING_LEASE = """
            t.id = :id AND t.lease_token = :token AND t.attempt = :attempt AND t.worker_id = :w
              AND t.state = 'RUNNING'""";

    private static final String LINES =
            "unnest(CAST(:levels AS text[]), CAST(:messages AS text[])) WITH ORDINALITY AS l(level, message, n)";

    private static final String INSERT = """
            INSERT INTO task_log (task_instance_id, attempt, level, message)
            SELECT t.id, t.attempt, l.level, l.message
            FROM task_instance t CROSS JOIN %s, %s
            WHERE %s
            ORDER BY l.n""".formatted(WITHOUT_FLUSH_WAIT, LINES, RUNNING_LEASE);

    /** The number and the lines in one statement; the same batch sent twice at once meets itself on the key. */
    private static final String INSERT_NUMBERED = """
            WITH task AS MATERIALIZED (
                SELECT t.id, t.attempt FROM task_instance t CROSS JOIN %s
                WHERE %s
                FOR KEY SHARE OF t),
            numbered AS (
                INSERT INTO worker_lease_receipt AS r (lease_token, task_id, worker_id, attempt, log_seq)
                SELECT :token, task.id, :w, task.attempt, :seq FROM task
                ON CONFLICT (lease_token) DO UPDATE SET log_seq = EXCLUDED.log_seq WHERE r.log_seq < EXCLUDED.log_seq
                RETURNING 1),
            written AS (
                INSERT INTO task_log (task_instance_id, attempt, level, message)
                SELECT task.id, task.attempt, l.level, l.message
                FROM task CROSS JOIN numbered, %s
                ORDER BY l.n
                RETURNING 1)
            SELECT (SELECT count(*) FROM task) AS fenced, (SELECT count(*) FROM written) AS written"""
            .formatted(WITHOUT_FLUSH_WAIT, RUNNING_LEASE, LINES);

    /**
     * Inside the completion transaction, whose fenced update has just locked the task's row. All but the last line are
     * left out when an earlier call of the lease stored them as the outcome batch: it could not record its outcome.
     */
    private static final String INSERT_WITH_OUTCOME = """
            INSERT INTO task_log (task_instance_id, attempt, level, message)
            SELECT CAST(:id AS uuid), CAST(:attempt AS int), l.level, l.message
            FROM %s
            WHERE l.n = :last OR NOT EXISTS (SELECT 1 FROM worker_lease_receipt r
                                             WHERE r.lease_token = :token AND r.log_seq = %d)
            ORDER BY l.n""".formatted(LINES, OUTCOME_BATCH);

    private static final String RECORD_FAILURE = """
            INSERT INTO worker_lease_receipt (lease_token, task_id, worker_id, attempt, outcome, max_attempts, retry_at)
            VALUES (:token, :id, :w, :attempt, :outcome, :maxAttempts,
                    CASE WHEN :outcome = 'retry_scheduled' THEN now() + :delay * interval '1 millisecond' END)
            ON CONFLICT (lease_token) DO UPDATE
            SET outcome = EXCLUDED.outcome, max_attempts = EXCLUDED.max_attempts, retry_at = EXCLUDED.retry_at,
                touched_at = now()""";

    private static final String FIND = """
            SELECT outcome, attempt, max_attempts,
                   greatest(0, (EXTRACT(EPOCH FROM (retry_at - clock_timestamp())) * 1000)::bigint) AS retry_in
            FROM worker_lease_receipt
            WHERE lease_token = :token AND task_id = :id AND worker_id = :w AND attempt = :attempt
              AND outcome IS NOT NULL""";

    private final JdbcClient jdbc;

    /** @param jdbc takes part in the transactions of the store that records the outcomes */
    LeaseReceipts(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts lines for a running attempt of the worker in a statement of its own, in order, all or nothing. With a
     * {@code seq} they are written only when it is above the lease's last number.
     */
    Batch insert(String workerId, ClaimedTask task, Integer seq, List<LogLine> lines) {
        JdbcClient.StatementSpec statement = jdbc.sql(seq == null ? INSERT : INSERT_NUMBERED)
                .param("levels", levels(lines)).param("messages", messages(lines))
                .param("id", task.id()).param("token", task.leaseToken()).param("attempt", task.attempt())
                .param("w", workerId);
        if (seq == null) {
            return statement.update() == 0 ? Batch.LEASE_LOST : Batch.WRITTEN;
        }
        return statement.param("seq", seq)
                .query((rs, n) -> rs.getLong("fenced") == 0 ? Batch.LEASE_LOST
                        : rs.getLong("written") == 0 ? Batch.REPLAYED : Batch.WRITTEN)
                .single();
    }

    /**
     * Inserts the carried lines and the line about the outcome as part of the completion transaction under way on this
     * thread. {@code false}: an earlier call had stored the carried lines already, only the last one was inserted.
     */
    boolean insertWithOutcome(ClaimedTask task, List<LogLine> carried, LogLine outcome) {
        List<LogLine> lines = new ArrayList<>(carried);
        lines.add(outcome);
        return jdbc.sql(INSERT_WITH_OUTCOME)
                .param("id", task.id()).param("token", task.leaseToken()).param("attempt", task.attempt())
                .param("last", lines.size())
                .param("levels", levels(lines)).param("messages", messages(lines)).update() == lines.size();
    }

    /** Records a failed attempt as part of its transaction. */
    void recordFailure(String workerId, ClaimedTask task, Outcome outcome) {
        jdbc.sql(RECORD_FAILURE)
                .param("token", task.leaseToken()).param("id", task.id()).param("w", workerId)
                .param("attempt", outcome.attempt()).param("maxAttempts", outcome.maxAttempts())
                .param("outcome", outcome.result() == Result.DEAD ? WorkerApiService.DEAD
                        : WorkerApiService.RETRY_SCHEDULED)
                .param("delay", outcome.delayMillis()).update();
    }

    /** How the attempt of this lease failed, if it did and the lease was the worker's. */
    Optional<Receipt> find(String workerId, UUID taskId, UUID leaseToken, int attempt) {
        return jdbc.sql(FIND)
                .param("token", leaseToken).param("id", taskId).param("w", workerId).param("attempt", attempt)
                .query((rs, n) -> {
                    boolean dead = WorkerApiService.DEAD.equals(rs.getString("outcome"));
                    return new Receipt(dead, dead ? null : rs.getLong("retry_in"), rs.getInt("attempt"),
                            rs.getInt("max_attempts"));
                })
                .optional();
    }

    private static String levels(List<LogLine> lines) {
        return SessionService.textArray(lines.stream().map(LogLine::level).toList());
    }

    private static String messages(List<LogLine> lines) {
        return SessionService.textArray(lines.stream().map(LogLine::message).toList());
    }
}
