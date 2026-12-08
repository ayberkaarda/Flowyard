package dev.flowyard.common.execution;

/**
 * SQL shared by the worker (claim, fenced completion) and the API scheduler (safety sweep). Statements use named
 * parameters ({@code :name}) so both sides can run them through Spring's {@code JdbcClient}.
 *
 * <p>Meaning of {@code task_instance.attempt}: the number of times the task has been claimed. Run creation stores
 * {@code 0} ("never started"); every claim increments it, so a handler always sees {@code attempt >= 1} and the
 * value identifies the execution that wrote a log line or a result.
 */
public final class ExecutionSql {

    private ExecutionSql() {
    }

    /**
     * Claims up to {@code :limit} READY tasks in one statement. The inner {@code FOR UPDATE SKIP LOCKED} makes
     * concurrent claimers skip each other's rows instead of blocking or double-delivering; each claimed row gets a
     * fresh lease token. Parameters: {@code workerId}, {@code leaseMillis}, {@code limit}.
     */
    public static final String CLAIM = """
            UPDATE task_instance t
            SET state = 'RUNNING',
                worker_id = :workerId,
                lease_token = gen_random_uuid(),
                lease_until = now() + :leaseMillis * interval '1 millisecond',
                attempt = t.attempt + 1,
                updated_at = now()
            WHERE t.id IN (
                SELECT id FROM task_instance
                WHERE state = 'READY' AND available_at <= now()
                ORDER BY available_at
                FOR UPDATE SKIP LOCKED
                LIMIT :limit)
            RETURNING t.id, t.run_id, t.task_key, t.handler, t.attempt, t.max_attempts, t.lease_token,
                      t.idempotency_key, t.input::text AS input,
                      (SELECT r.params::text FROM run r WHERE r.id = t.run_id) AS params""";

    /**
     * Serializes completions of one run, so two parents finishing concurrently cannot both miss the promotion of
     * their shared child. Parameter: {@code runId}.
     */
    public static final String LOCK_RUN = "SELECT id FROM run WHERE id = :runId FOR NO KEY UPDATE";

    /** Fenced success. Parameters: {@code id}, {@code leaseToken}, {@code output} (JSON text or null). */
    public static final String COMPLETE_SUCCEEDED = """
            UPDATE task_instance
            SET state = 'SUCCEEDED', output = CAST(:output AS jsonb), error = NULL, lease_until = NULL,
                updated_at = now()
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /** Fenced terminal failure. Parameters: {@code id}, {@code leaseToken}, {@code error}. */
    public static final String COMPLETE_DEAD = """
            UPDATE task_instance
            SET state = 'DEAD', error = :error, lease_until = NULL, updated_at = now()
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /**
     * Fenced release on shutdown: the task goes back to READY for another worker. Parameters: {@code id},
     * {@code leaseToken}.
     */
    public static final String RELEASE = """
            UPDATE task_instance
            SET state = 'READY', available_at = now(), lease_until = NULL, lease_token = NULL, worker_id = NULL,
                updated_at = now()
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /**
     * Promotes the PENDING children of one task whose parents have all SUCCEEDED. Parameters: {@code runId},
     * {@code taskKey} (the parent that just succeeded).
     */
    public static final String PROMOTE_CHILDREN = """
            UPDATE task_instance c
            SET state = 'READY', available_at = now(), updated_at = now()
            WHERE c.run_id = :runId AND c.state = 'PENDING'
              AND c.task_key IN (SELECT e.child_key FROM task_edge e
                                 WHERE e.run_id = :runId AND e.parent_key = :taskKey)
              AND NOT EXISTS (SELECT 1 FROM task_edge e
                              JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                              WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                                AND p.state <> 'SUCCEEDED')""";

    /**
     * Marks every transitive descendant of a failed task that has not started UPSTREAM_FAILED. Parameters:
     * {@code runId}, {@code taskKey} (the failed task).
     */
    public static final String MARK_DESCENDANTS_UPSTREAM_FAILED = """
            WITH RECURSIVE descendants(task_key) AS (
                SELECT e.child_key FROM task_edge e WHERE e.run_id = :runId AND e.parent_key = :taskKey
                UNION
                SELECT e.child_key FROM task_edge e JOIN descendants d ON e.parent_key = d.task_key
                WHERE e.run_id = :runId)
            UPDATE task_instance t
            SET state = 'UPSTREAM_FAILED', updated_at = now()
            WHERE t.run_id = :runId AND t.state IN ('PENDING', 'READY')
              AND t.task_key IN (SELECT task_key FROM descendants)""";

    /** Marks a RUNNING run SUCCEEDED once every task has SUCCEEDED. Parameter: {@code runId}. */
    public static final String FINISH_RUN_IF_SUCCEEDED = """
            UPDATE run r
            SET state = 'SUCCEEDED', finished_at = now()
            WHERE r.id = :runId AND r.state = 'RUNNING'
              AND NOT EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state <> 'SUCCEEDED')""";

    /** Marks a RUNNING run FAILED. Parameter: {@code runId}. */
    public static final String FAIL_RUN = """
            UPDATE run SET state = 'FAILED', finished_at = now()
            WHERE id = :runId AND state = 'RUNNING'""";

    /** Appends a task log line. Parameters: {@code taskId}, {@code attempt}, {@code level}, {@code message}. */
    public static final String INSERT_LOG = """
            INSERT INTO task_log (task_instance_id, attempt, level, message)
            VALUES (:taskId, :attempt, :level, :message)""";

    // ---- Safety sweep: idempotent per-run versions of the rules above, run under LOCK_RUN. ----

    /** Runs the sweep must look at: RUNNING runs and runs that still have PENDING tasks. */
    public static final String SWEEP_CANDIDATE_RUNS = """
            SELECT id FROM run WHERE state = 'RUNNING'
            UNION
            SELECT DISTINCT run_id FROM task_instance WHERE state = 'PENDING'""";

    /**
     * Promotes every PENDING task of a run whose parents have all SUCCEEDED (tasks without parents start READY
     * and are left alone). Parameter: {@code runId}.
     */
    public static final String PROMOTE_RUN = """
            UPDATE task_instance c
            SET state = 'READY', available_at = now(), updated_at = now()
            WHERE c.run_id = :runId AND c.state = 'PENDING'
              AND EXISTS (SELECT 1 FROM task_edge e WHERE e.run_id = c.run_id AND e.child_key = c.task_key)
              AND NOT EXISTS (SELECT 1 FROM task_edge e
                              JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                              WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                                AND p.state <> 'SUCCEEDED')""";

    /**
     * Marks not-started tasks of a run with a DEAD or UPSTREAM_FAILED parent UPSTREAM_FAILED. Covers one DAG level
     * per execution; repeat until it updates nothing. Parameter: {@code runId}.
     */
    public static final String UPSTREAM_FAILED_RUN = """
            UPDATE task_instance c
            SET state = 'UPSTREAM_FAILED', updated_at = now()
            WHERE c.run_id = :runId AND c.state IN ('PENDING', 'READY')
              AND EXISTS (SELECT 1 FROM task_edge e
                          JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                          WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                            AND p.state IN ('DEAD', 'UPSTREAM_FAILED'))""";

    /** Marks a RUNNING run that contains a DEAD task FAILED. Parameter: {@code runId}. */
    public static final String FAIL_RUN_IF_DEAD = """
            UPDATE run r
            SET state = 'FAILED', finished_at = now()
            WHERE r.id = :runId AND r.state = 'RUNNING'
              AND EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state = 'DEAD')""";
}
