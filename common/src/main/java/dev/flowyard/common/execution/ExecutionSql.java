package dev.flowyard.common.execution;

/**
 * SQL shared by the worker (claim, heartbeat, fenced completion) and the API (lease reaper, safety sweep,
 * dead-letter requeue). Statements use named
 * parameters ({@code :name}) so both sides can run them through Spring's {@code JdbcClient}.
 *
 * <p>Meaning of {@code task_instance.attempt}: the number of counted attempts, including the one running now. Run
 * creation stores {@code 0} ("never started"); every claim increments it, so a handler always sees
 * {@code attempt >= 1} and the value identifies the execution that wrote a log line or a result. An attempt that
 * ends without failing (a release on shutdown or while the database is unreachable, a claim whose reply was lost)
 * takes its increment back ({@link #RELEASE}, {@link #RELEASE_UNKNOWN_CLAIMS}), so only real failures (handler
 * error, timeout, an outcome that cannot be stored, an expired lease) spend the budget and a stored
 * {@code attempt} never exceeds {@code max_attempts}. A manual requeue from the dead-letter queue resets it to
 * {@code 0}.
 *
 * <p>Lock order (ADR 0004, amended by ADR 0006):
 * <ol>
 *   <li>the run row ({@link #LOCK_RUN}), taken only by the rare multi-row paths: last-attempt failure, cancel,
 *       dead-letter requeue, the safety sweep, and a successful completion that materialises a fan-out (its
 *       source task has {@code fan_out});</li>
 *   <li>task rows of the run, all acquired by one locking statement in ascending {@code id}
 *       ({@link #LOCK_COMPLETION}, {@link #LOCK_TASK_AND_DESCENDANTS}, {@link #LOCK_OPEN_TASKS}, the cancel's
 *       lock); later statements of the transaction change only rows locked there, the run row, or rows the
 *       transaction inserted itself (invisible to everyone else until commit, so nobody can wait on them);</li>
 *   <li>single-row writers (heartbeat, release, retry, log insert, the post-commit finish check) hold nothing
 *       else while they wait. The claim uses {@code SKIP LOCKED} and never waits.</li>
 * </ol>
 * No transaction requests the run row while holding a task row, and none requests a task row with a lower id than
 * one it holds, so no wait cycle can form. The success path of a task without a fan-out takes no run lock at all.
 * The run lock of a materialising completion serializes the only path that adds rows to a running graph with the
 * paths that lock "every open row" of a run (cancel, requeue, sweep), which could otherwise update rows they never
 * locked. The argument relies on READ COMMITTED (every statement takes a new snapshot), see {@link IsolationGuard}.
 */
public final class ExecutionSql {

    private ExecutionSql() {
    }

    /**
     * The row selection of {@link #CLAIM}: the oldest available READY tasks, locked, skipping rows other claimers
     * hold. The claim-plan endpoint of the API explains exactly this text (with {@code :limit} = 1). Parameter:
     * {@code limit}.
     */
    public static final String CLAIM_CANDIDATES = """
            SELECT id FROM task_instance
                WHERE state = 'READY' AND available_at <= now()
                ORDER BY available_at
                LIMIT :limit
                FOR UPDATE SKIP LOCKED""";

    /**
     * Claims up to {@code :limit} READY tasks in one statement. The {@code FOR UPDATE SKIP LOCKED} makes concurrent
     * claimers skip each other's rows instead of blocking or double-delivering; each claimed row gets a fresh lease
     * token. The candidates ({@link #CLAIM_CANDIDATES}) are picked in a {@code MATERIALIZED} CTE, which PostgreSQL
     * evaluates exactly once, so the {@code LIMIT} holds whatever plan is chosen (an {@code IN (subquery)} may be
     * re-scanned by a semi-join and claim more rows than asked for). {@code queue_wait_millis} is how long the task
     * was claimable before this claim ({@code now() - available_at}); {@code trace_parent} the trace context stored
     * at run creation; {@code fan_out} the fan-outs the task is the source of and {@code fan_in} the fan-outs whose
     * children a join waits for (ADR 0006), both JSON text or null. Parameters: {@code workerId},
     * {@code leaseMillis}, {@code limit}.
     */
    public static final String CLAIM = "WITH candidates AS MATERIALIZED (\n    " + CLAIM_CANDIDATES + ")\n" + """
            UPDATE task_instance t
            SET state = 'RUNNING',
                worker_id = :workerId,
                lease_token = gen_random_uuid(),
                lease_until = now() + :leaseMillis * interval '1 millisecond',
                attempt = t.attempt + 1,
                updated_at = now()
            FROM candidates c
            WHERE t.id = c.id AND t.state = 'READY'
            RETURNING t.id, t.run_id, t.task_key, t.handler, t.attempt, t.max_attempts, t.lease_token,
                      t.idempotency_key, t.input::text AS input, t.timeout_ms AS timeout_millis,
                      (SELECT r.params::text FROM run r WHERE r.id = t.run_id) AS params,
                      t.release_count AS releases,
                      GREATEST(0, (EXTRACT(EPOCH FROM (now() - t.available_at)) * 1000)::bigint)
                          AS queue_wait_millis,
                      t.trace_parent, t.fan_out::text AS fan_out, t.fan_in::text AS fan_in""";

    /**
     * {@link #CLAIM} restricted to one lane (tenant, priority), oldest first, through {@code ix_task_instance_ready_fair}
     * (the row range, as in {@link #CLAIM_FAIR_SELECTION}). The worker uses it while its last fair claim saw that lane
     * as the only open one (ADR 0010, "One open lane"): the same rows as the fair claim and as {@link #CLAIM}, at the
     * cost of one index scan, and the scan removes the dead entries claims leave at the lane's head, which the fair
     * claim's probes would otherwise walk once fair claims resume. Parameters: {@code workerId},
     * {@code leaseMillis}, {@code limit}, {@code tenant}, {@code priority}.
     */
    public static final String CLAIM_LANE = """
            WITH candidates AS MATERIALIZED (
                SELECT t.id FROM task_instance t
                WHERE t.state = 'READY'
                  AND (t.tenant, t.priority, t.available_at) >= (:tenant, CAST(:priority AS smallint), '-infinity')
                  AND (t.tenant, t.priority, t.available_at) <= (:tenant, CAST(:priority AS smallint), now())
                ORDER BY t.tenant, t.priority, t.available_at
                LIMIT :limit
                FOR UPDATE OF t SKIP LOCKED),
            claimed AS (
                UPDATE task_instance t
                SET state = 'RUNNING',
                    worker_id = :workerId,
                    lease_token = gen_random_uuid(),
                    lease_until = now() + :leaseMillis * interval '1 millisecond',
                    attempt = t.attempt + 1,
                    updated_at = now()
                WHERE t.id = ANY (ARRAY(SELECT c.id FROM candidates c)) AND (t.state = 'READY') IS TRUE
                RETURNING t.id, t.run_id, t.task_key, t.handler, t.attempt, t.max_attempts, t.lease_token,
                          t.idempotency_key, t.input::text AS input, t.timeout_ms AS timeout_millis,
                          (SELECT r.params::text FROM run r WHERE r.id = t.run_id) AS params,
                          t.release_count AS releases,
                          GREATEST(0, (EXTRACT(EPOCH FROM (now() - t.available_at)) * 1000)::bigint)
                              AS queue_wait_millis,
                          t.trace_parent, t.fan_out::text AS fan_out, t.fan_in::text AS fan_in)
            SELECT * FROM claimed""";

    /**
     * {@link #CLAIM_LANE} as one call of the function {@code flowyard_claim_lane} (migration V16), whose body is that
     * statement, planned generically and without sorts: with statistics taken while nothing was READY the planner
     * otherwise reads every READY row through {@code ix_task_instance_active_state} and sorts them, on every claim.
     * The same parameters as {@link #CLAIM_LANE}.
     */
    public static final String CLAIM_LANE_CALL = """
            SELECT * FROM flowyard_claim_lane(:workerId, :leaseMillis, :limit, :tenant, CAST(:priority AS smallint))""";

    /**
     * The row selection of {@link #CLAIM_FAIR} (ADR 0010), up to and including the locking step {@code picked}:
     * <ol>
     *   <li>{@code lanes}: a skip scan over {@code ix_task_instance_ready_fair} of the (tenant, priority) pairs with a
     *       READY row, from {@code :startKey} on and wrapping around once, stopping after {@code :maxTenants}
     *       tenants;</li>
     *   <li>{@code open_lanes}: the walked lanes with an available row, and the time of that row;</li>
     *   <li>{@code running}, {@code tenants}: the running count and weight of each open tenant (the running count is
     *       skipped by a one-time filter when only one tenant is open), the tie hash of worker and tenant;</li>
     *   <li>{@code quota}: sequential water-filling of {@code :limit + :slack} slots on
     *       {@code (running + n) / weight}: the next-best tenants are candidates too, so a row held by a concurrent
     *       claim is replaced by the next row in fair order, not by more rows of the same tenant;</li>
     *   <li>{@code candidates}: the oldest {@code k} rows of each lane of a chosen tenant;</li>
     *   <li>{@code fifo_tail}: the {@code :limit + :slack} oldest available rows of any tenant, ranked behind every
     *       fair candidate, so the claim falls back to the first-in, first-out order rather than to nothing; read
     *       only when the fair candidates are fewer than {@code :limit + :slack} (a one-time filter): otherwise the
     *       loop's backstop covers held candidates, and the global head the tail scans is where every claim leaves
     *       its dead index entries;</li>
     *   <li>{@code picked}: the first {@code :limit} rows of the ranked id list that nobody else holds.</li>
     * </ol>
     * Three forms steer the planner and must not be "simplified": the lane probes are row ranges (an equality on
     * tenant and priority lets the planner pick {@code ix_task_instance_ready} with a filter), {@code picked}
     * locks through an id array (a join to the candidates lets the planner hash the whole READY set), and
     * {@code picked} tests the state as {@code (state = 'READY') IS TRUE}: a plain equality lets the planner read
     * the ids through {@code ix_task_instance_active_state}, every READY row, whenever the statistics were taken
     * while nothing was READY. The function that runs the statement (V16) also disables sorts for the same reason:
     * with such statistics the lane probes would read every READY row through that index and sort them.
     * {@code ClaimPlanIT} pins the plan. Parameters: {@code workerId}, {@code limit}, {@code slack},
     * {@code maxTenants}, {@code startKey} (empty to start at the first tenant).
     */
    public static final String CLAIM_FAIR_SELECTION = """
            WITH RECURSIVE lanes(tenant, priority, depth, wrapped) AS (
                    SELECT * FROM (
                        (SELECT t.tenant, t.priority, 1, false FROM task_instance t
                         WHERE t.state = 'READY' AND t.tenant >= :startKey
                         ORDER BY t.tenant, t.priority LIMIT 1)
                        UNION ALL
                        (SELECT t.tenant, t.priority, 1, true FROM task_instance t
                         WHERE t.state = 'READY' AND t.tenant < :startKey
                         ORDER BY t.tenant, t.priority LIMIT 1)
                        LIMIT 1) a
                UNION ALL
                    SELECT n.tenant, n.priority, l.depth + (n.tenant <> l.tenant)::int, n.wrapped
                    FROM lanes l
                    CROSS JOIN LATERAL (
                        (SELECT t.tenant, t.priority, l.wrapped AS wrapped FROM task_instance t
                         WHERE t.state = 'READY' AND (t.tenant, t.priority) > (l.tenant, l.priority)
                           AND (NOT l.wrapped OR t.tenant < :startKey)
                         ORDER BY t.tenant, t.priority LIMIT 1)
                        UNION ALL
                        (SELECT t.tenant, t.priority, true FROM task_instance t
                         WHERE NOT l.wrapped AND t.state = 'READY' AND t.tenant < :startKey
                         ORDER BY t.tenant, t.priority LIMIT 1)
                        LIMIT 1) n
                    WHERE l.depth <= :maxTenants),
            open_lanes AS MATERIALIZED (
                SELECT l.tenant, l.priority, h.available_at AS head_at
                FROM lanes l
                CROSS JOIN LATERAL (
                    SELECT t.available_at FROM task_instance t
                    WHERE t.state = 'READY'
                      AND (t.tenant, t.priority, t.available_at) >= (l.tenant, l.priority, '-infinity')
                      AND (t.tenant, t.priority, t.available_at) <= (l.tenant, l.priority, now())
                    ORDER BY t.tenant, t.priority, t.available_at LIMIT 1) h
                WHERE l.depth <= :maxTenants),
            running AS MATERIALIZED (
                SELECT tenant, count(*) AS n FROM task_instance
                WHERE state = 'RUNNING' AND (SELECT count(DISTINCT tenant) FROM open_lanes) > 1
                GROUP BY tenant),
            tenants AS MATERIALIZED (
                SELECT o.tenant, min(o.head_at) AS head_at, coalesce(max(r.n), 0) AS running,
                       coalesce(max(s.weight), 1) AS weight, hashtext(:workerId || o.tenant) AS spread
                FROM open_lanes o
                LEFT JOIN running r ON r.tenant = o.tenant
                LEFT JOIN scheduling_tenant s ON s.tenant = o.tenant
                GROUP BY o.tenant),
            quota AS MATERIALIZED (
                SELECT q.tenant, count(*) AS k FROM (
                    SELECT t.tenant FROM tenants t CROSS JOIN generate_series(1, :limit + :slack) AS g(n)
                    ORDER BY (t.running + g.n)::float8 / t.weight, t.spread, t.head_at
                    LIMIT :limit + :slack) q
                GROUP BY q.tenant),
            candidates AS MATERIALIZED (
                SELECT c.id, c.tenant, c.priority, c.available_at,
                       row_number() OVER (PARTITION BY c.tenant ORDER BY c.priority DESC, c.available_at, c.id) AS n
                FROM quota q
                JOIN open_lanes o ON o.tenant = q.tenant
                CROSS JOIN LATERAL (
                    SELECT t.id, t.tenant, t.priority, t.available_at FROM task_instance t
                    WHERE t.state = 'READY'
                      AND (t.tenant, t.priority, t.available_at) >= (o.tenant, o.priority, '-infinity')
                      AND (t.tenant, t.priority, t.available_at) <= (o.tenant, o.priority, now())
                    ORDER BY t.tenant, t.priority, t.available_at LIMIT q.k) c),
            fifo_tail AS MATERIALIZED (
                SELECT coalesce(array_agg(f.id ORDER BY f.available_at), '{}') AS ids FROM (
                    SELECT t.id, t.available_at FROM task_instance t
                    WHERE t.state = 'READY' AND t.available_at <= now()
                      AND (SELECT count(*) FROM candidates) < :limit + :slack
                    ORDER BY t.available_at LIMIT :limit + :slack) f),
            fair_ranked AS MATERIALIZED (
                SELECT coalesce((SELECT array_agg(c.id ORDER BY (s.running + c.n)::float8 / s.weight, s.spread,
                                                                s.head_at, c.priority DESC, c.available_at, c.id)
                                 FROM candidates c JOIN tenants s ON s.tenant = c.tenant), '{}') AS ids),
            ranked AS MATERIALIZED (
                SELECT f.ids || t.ids AS ids FROM fair_ranked f, fifo_tail t),
            picked AS MATERIALIZED (
                SELECT t.id FROM task_instance t, ranked r
                WHERE t.id = ANY (r.ids) AND (t.state = 'READY') IS TRUE AND t.available_at <= now()
                ORDER BY array_position(r.ids, t.id)
                LIMIT :limit
                FOR UPDATE OF t SKIP LOCKED)""";

    /**
     * The selection of {@link #CLAIM_FAIR} as a plain query, which the claim-plan endpoint explains (with
     * {@code :limit} = 1). Parameters as {@link #CLAIM_FAIR_SELECTION}.
     */
    public static final String CLAIM_FAIR_CANDIDATES = CLAIM_FAIR_SELECTION + "\nSELECT id FROM picked";

    /**
     * The fair claim (ADR 0010): {@link #CLAIM}'s update of the rows {@link #CLAIM_FAIR_SELECTION} locked, one
     * autocommit statement that never waits. One row per claimed task with {@link #CLAIM}'s columns plus
     * {@code tenant}, {@code priority} and {@code from_tail} (taken from the first-in, first-out tail, not as a fair
     * candidate); every row, and the single row with a null {@code id} when nothing was claimed, carries the walk's
     * statistics: {@code open_lanes} (walked lanes with an available row), {@code walk_capped} (more tenants exist
     * beyond {@code :maxTenants}), {@code tail_full} (the tail read its {@code :limit + :slack} rows, so more
     * available rows may exist beyond what was ranked) and {@code walk_end} (the last tenant walked). With one
     * tenant and one priority it takes the same rows as {@link #CLAIM}, up to the order of rows with equal
     * {@code available_at}. Parameters: {@code workerId}, {@code leaseMillis}, {@code limit}, {@code slack},
     * {@code maxTenants}, {@code startKey}.
     */
    public static final String CLAIM_FAIR = CLAIM_FAIR_SELECTION + ",\n" + """
            claimed AS (
                UPDATE task_instance t
                SET state = 'RUNNING',
                    worker_id = :workerId,
                    lease_token = gen_random_uuid(),
                    lease_until = now() + :leaseMillis * interval '1 millisecond',
                    attempt = t.attempt + 1,
                    updated_at = now()
                WHERE t.id = ANY (ARRAY(SELECT p.id FROM picked p)) AND (t.state = 'READY') IS TRUE
                RETURNING t.id, t.run_id, t.task_key, t.handler, t.attempt, t.max_attempts, t.lease_token,
                          t.idempotency_key, t.input::text AS input, t.timeout_ms AS timeout_millis,
                          (SELECT r.params::text FROM run r WHERE r.id = t.run_id) AS params,
                          t.release_count AS releases,
                          GREATEST(0, (EXTRACT(EPOCH FROM (now() - t.available_at)) * 1000)::bigint)
                              AS queue_wait_millis,
                          t.trace_parent, t.fan_out::text AS fan_out, t.fan_in::text AS fan_in,
                          t.tenant, t.priority,
                          array_position((SELECT f.ids FROM fair_ranked f), t.id) IS NULL AS from_tail),
            stats AS (
                SELECT (SELECT count(*) FROM open_lanes) AS open_lanes,
                       (SELECT count(*) FROM lanes WHERE depth > :maxTenants) > 0 AS walk_capped,
                       (SELECT count(*) FROM candidates) >= :limit + :slack
                           OR (SELECT cardinality(ids) FROM fifo_tail) >= :limit + :slack AS tail_full,
                       (SELECT l.tenant FROM lanes l WHERE l.depth <= :maxTenants
                        ORDER BY l.depth DESC LIMIT 1) AS walk_end)
            SELECT c.*, s.open_lanes, s.walk_capped, s.tail_full, s.walk_end
            FROM stats s LEFT JOIN claimed c ON true""";

    /**
     * {@link #CLAIM_FAIR} as one call of the function {@code flowyard_claim_fair} (migration V16), whose body is that
     * statement and which is planned generically ({@code SET plan_cache_mode = force_generic_plan}): one round trip,
     * planned once per connection. The worker sends this; the same parameters as {@link #CLAIM_FAIR}.
     */
    public static final String CLAIM_FAIR_CALL = """
            SELECT * FROM flowyard_claim_fair(:workerId, :leaseMillis, :limit, :slack, :maxTenants, :startKey)""";

    /**
     * Tags the rest of the transaction with the cause of its changes, which every run history entry it writes records
     * (ADR 0009): {@code CANCEL}, {@code REQUEUE}, {@code REAPER}, {@code SWEEP}. The first statement of those rare
     * multi-row paths; transaction-local, so it ends with the transaction. Parameter: {@code cause}.
     */
    public static final String SET_HISTORY_CAUSE = "SELECT set_config('flowyard.history_cause', :cause, true)";

    /**
     * Locks the run row. Taken first by the rare multi-row paths (last-attempt failure, cancel, requeue, sweep) and
     * by a successful completion that materialises a fan-out, never by any other successful completion. Parameter:
     * {@code runId}.
     */
    public static final String LOCK_RUN = "SELECT id FROM run WHERE id = :runId FOR NO KEY UPDATE";

    /**
     * First statement of a successful completion: locks the task's own row and all of its direct children (in any
     * state) in ascending id, in one statement. Co-parents of one child serialize on the child's row, so the last
     * of them to obtain it sees every other parent's committed success in {@link #PROMOTE_CHILDREN}, which must
     * stay a separate statement issued after this one (its snapshot has to postdate the child locks). Returns one
     * row per locked task, so more than one row means the task has children. The edges must be committed with
     * the run (run creation is one transaction): a completion that saw no edge would lock no child.
     *
     * <p>The ids are collected without locks (the array is computed once, on the statement's snapshot; a task's id,
     * run and key never change) and only the outer scan of {@code task_instance} locks, above the sort. Three parts
     * of the form keep the cost at a few buffers per locked row whatever the size of the run and whatever the
     * statistics say, and must not be "simplified" ({@code CompletionPlanIT}): the rows are reached by primary key
     * alone (with {@code run_id} next to it, or with {@code task_key = ANY (...)}, the planner may read every row of
     * the run); each child's id comes from a scalar subquery, which cannot become a join over the run; and the edges
     * rely on the distinct-value settings of {@code task_edge} (V18).
     * Parameters: {@code runId}, {@code id}, {@code taskKey}.
     */
    public static final String LOCK_COMPLETION = """
            SELECT id FROM task_instance
            WHERE id = ANY (ARRAY(
                SELECT CAST(:id AS uuid)
                UNION ALL
                SELECT (SELECT c.id FROM task_instance c WHERE c.run_id = :runId AND c.task_key = e.child_key)
                FROM task_edge e WHERE e.run_id = :runId AND e.parent_key = :taskKey))
            ORDER BY id
            FOR NO KEY UPDATE""";

    /**
     * Locks a task and all of its transitive descendants in ascending id, in one statement (last-attempt failure,
     * after {@link #LOCK_RUN}). Parameters: {@code runId}, {@code taskKey}.
     *
     * <p>The form makes the cost follow the descendants, not the run, and must not be "simplified" ({@code FailurePlanIT},
     * ADR 0004). The walk probes the edges once per task reached. The two bounds on {@code parent_key} mean equality;
     * written as a range with an order and {@code WITH TIES} (all edges of that one parent) they make every index but the
     * primary key of {@code task_edge} need a sort, and they end its scan at the last edge of the parent. Together with the
     * distinct values set by V18 this keeps the planner from the index on the child, which would read all edges of the
     * run per task. A row comparison {@code (run_id, parent_key) <= (..)} would not end the scan before the end of the run;
     * a plain join may read all edges once per level. The rows are then locked by primary key, as in
     * {@link #LOCK_COMPLETION}.
     */
    public static final String LOCK_TASK_AND_DESCENDANTS = """
            WITH RECURSIVE reached(run_id, task_key) AS (
                SELECT CAST(:runId AS uuid), CAST(:taskKey AS text)
                UNION
                SELECT r.run_id, e.child_key FROM reached r CROSS JOIN LATERAL (
                    SELECT x.child_key FROM task_edge x
                    WHERE x.run_id = r.run_id AND x.parent_key >= r.task_key AND x.parent_key <= r.task_key
                    ORDER BY x.parent_key FETCH FIRST ROW WITH TIES) e)
            SELECT id FROM task_instance
            WHERE id = ANY (ARRAY(
                SELECT (SELECT t.id FROM task_instance t WHERE t.run_id = r.run_id AND t.task_key = r.task_key)
                FROM reached r))
            ORDER BY id
            FOR NO KEY UPDATE""";

    /**
     * Locks every task of a run that has not succeeded, in ascending id (requeue and sweep, after
     * {@link #LOCK_RUN}). Served by the partial index {@code ix_task_instance_open}. Parameter: {@code runId}.
     */
    public static final String LOCK_OPEN_TASKS = """
            SELECT id FROM task_instance
            WHERE run_id = :runId AND state <> 'SUCCEEDED'
            ORDER BY id
            FOR NO KEY UPDATE""";

    /** Fenced success. Parameters: {@code id}, {@code leaseToken}, {@code output} (JSON text or null). */
    public static final String COMPLETE_SUCCEEDED = """
            UPDATE task_instance
            SET state = 'SUCCEEDED', output = CAST(:output AS jsonb), error = NULL, lease_until = NULL,
                updated_at = now()
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /**
     * Fenced success of a fan-out source (ADR 0006): {@link #COMPLETE_SUCCEEDED} plus {@code fan_out_expanded_at}, which
     * the check constraint {@code ck_task_instance_fan_out_expanded} requires of a source that succeeds. Issued after
     * {@link #LOCK_RUN} and {@link #LOCK_COMPLETION}, before the children are inserted in the same transaction.
     * Parameters: {@code id}, {@code leaseToken}, {@code output}.
     */
    public static final String COMPLETE_SUCCEEDED_FAN_OUT = """
            UPDATE task_instance
            SET state = 'SUCCEEDED', output = CAST(:output AS jsonb), error = NULL, lease_until = NULL,
                fan_out_expanded_at = clock_timestamp(), updated_at = now()
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /**
     * Inserts the children of one fan-out, READY with attempt 0, born with the template's handler and retry settings
     * and the source's trace context, tenant and priority (ADR 0010). {@code :children} is a JSON array of
     * {@code {idx, task_key, idempotency_key, input}}. {@code available_at}, {@code created_at} and {@code updated_at} are one {@code clock_timestamp()}. A
     * plain insert: a duplicate key is an error. Parameters: {@code sourceId}, {@code children}, {@code handler},
     * {@code maxAttempts}, {@code backoffMillis}, {@code maxBackoffMillis}, {@code timeoutMillis},
     * {@code fanOutKey}.
     */
    public static final String INSERT_FAN_OUT_TASKS = """
            WITH born AS (SELECT clock_timestamp() AS ts)
            INSERT INTO task_instance
                (run_id, task_key, handler, state, attempt, max_attempts, available_at, idempotency_key, input,
                 backoff_base_ms, backoff_cap_ms, timeout_ms, trace_parent, fan_out_key, fan_out_index,
                 created_at, updated_at, tenant, priority)
            SELECT s.run_id, c.task_key, :handler, 'READY', 0, :maxAttempts, born.ts, c.idempotency_key, c.input,
                   :backoffMillis, :maxBackoffMillis, :timeoutMillis, s.trace_parent, :fanOutKey, c.idx,
                   born.ts, born.ts, s.tenant, s.priority
            FROM jsonb_to_recordset(CAST(:children AS jsonb))
                     AS c(idx int, task_key text, idempotency_key text, input jsonb)
            CROSS JOIN born
            JOIN task_instance s ON s.id = :sourceId
            ORDER BY c.idx""";

    /**
     * Inserts the edges of one materialised fan-out: {@code source -> child} for every child and
     * {@code child -> join} for every child and join. Reads the children this transaction inserted. Parameters:
     * {@code runId}, {@code sourceKey}, {@code fanOutKey}, {@code joins} (a PostgreSQL text array literal).
     */
    public static final String INSERT_FAN_OUT_EDGES = """
            INSERT INTO task_edge (run_id, parent_key, child_key)
            SELECT t.run_id, CAST(:sourceKey AS text), t.task_key FROM task_instance t
            WHERE t.run_id = :runId AND t.fan_out_key = :fanOutKey
            UNION ALL
            SELECT t.run_id, t.task_key, j.key FROM task_instance t
            CROSS JOIN unnest(CAST(:joins AS text[])) AS j(key)
            WHERE t.run_id = :runId AND t.fan_out_key = :fanOutKey""";

    /**
     * The {@code run.graph_extended} event of one materialised fan-out, built from the inserted children in index
     * order (also for none: {@code count} 0, {@code tasks} []). Written after the source's state change and before
     * {@link #PROMOTE_CHILDREN}. Parameters: {@code runId}, {@code fanOutKey}, {@code sourceKey}, {@code joins} (JSON
     * array text), {@code handler}, {@code maxAttempts}.
     */
    public static final String INSERT_FAN_OUT_EVENT = """
            INSERT INTO event_outbox (payload)
            SELECT json_build_object(
                'type', 'run.graph_extended',
                'runId', CAST(:runId AS uuid),
                'fanOut', CAST(:fanOutKey AS text),
                'source', CAST(:sourceKey AS text),
                'joins', CAST(:joins AS json),
                'count', count(t.id),
                'handler', CAST(:handler AS text),
                'maxAttempts', CAST(:maxAttempts AS int),
                'tasks', coalesce(json_agg(json_build_object(
                                     'id', t.id, 'key', t.task_key, 'index', t.fan_out_index,
                                     'idempotencyKey', t.idempotency_key) ORDER BY t.fan_out_index)
                                  FILTER (WHERE t.id IS NOT NULL), '[]'::json),
                'ts', flowyard_iso(clock_timestamp()))::text
            FROM task_instance t
            WHERE t.run_id = CAST(:runId AS uuid) AND t.fan_out_key = CAST(:fanOutKey AS text)""";

    /**
     * Serialized size of the children's outputs a join would receive, summed in the database so that a fan-in over
     * its limit never loads the outputs into the worker. Parameters: {@code runId}, {@code keys} (a PostgreSQL text
     * array literal).
     */
    public static final String FAN_IN_BYTES = """
            SELECT coalesce(sum(octet_length(output::text)), 0) FROM task_instance
            WHERE run_id = :runId AND fan_out_key = ANY (CAST(:keys AS text[]))""";

    /**
     * The children of a join's fan-outs without their outputs (a truncated fan-in), in fan-out and index order.
     * Parameters: {@code runId}, {@code keys}.
     */
    public static final String LOAD_FAN_IN_REFERENCES = """
            SELECT fan_out_key, fan_out_index, id, CAST(NULL AS text) AS output FROM task_instance
            WHERE run_id = :runId AND fan_out_key = ANY (CAST(:keys AS text[]))
            ORDER BY fan_out_key, fan_out_index""";

    /**
     * The children's outputs a join receives, issued only after {@link #FAN_IN_BYTES} found them within the limit,
     * in fan-out and index order (read without locks when the join starts:
     * it is RUNNING, so every child has succeeded and its output is final). Parameters: {@code runId}, {@code keys}
     * (a PostgreSQL text array literal).
     */
    public static final String LOAD_FAN_IN = """
            SELECT fan_out_key, fan_out_index, id, output::text AS output FROM task_instance
            WHERE run_id = :runId AND fan_out_key = ANY (CAST(:keys AS text[]))
            ORDER BY fan_out_key, fan_out_index""";

    /**
     * Renews the lease of a running task (heartbeat). Fenced like every other write: zero rows means the lease was
     * lost. Parameters: {@code id}, {@code leaseToken}, {@code leaseMillis}.
     */
    public static final String RENEW_LEASE = """
            UPDATE task_instance
            SET lease_until = now() + :leaseMillis * interval '1 millisecond'
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /**
     * Fenced release of an attempt that did not fail (shutdown, a database outage while recording the outcome, a
     * stale claim): the task goes back to READY for another worker and the claim's increment of {@code attempt} is
     * taken back, so the release does not spend the retry budget. Parameters: {@code id}, {@code leaseToken}.
     */
    public static final String RELEASE = """
            UPDATE task_instance
            SET state = 'READY', available_at = now(), lease_until = NULL, lease_token = NULL, worker_id = NULL,
                attempt = GREATEST(attempt - 1, 0), updated_at = now()
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /**
     * Fenced release after the outcome could not be recorded because the database failed: like {@link #RELEASE}
     * the attempt is taken back, but {@code release_count} goes up and the task waits {@code :delayMillis} before
     * it can be claimed again. Workers stop releasing once {@code release_count} reaches their limit and record a
     * counted failure instead. Parameters: {@code id}, {@code leaseToken}, {@code delayMillis}.
     */
    public static final String RELEASE_UNRECORDED = """
            UPDATE task_instance
            SET state = 'READY', available_at = now() + :delayMillis * interval '1 millisecond', lease_until = NULL,
                lease_token = NULL, worker_id = NULL, attempt = GREATEST(attempt - 1, 0),
                release_count = release_count + 1, updated_at = now()
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /**
     * Fenced release that keeps the attempt counted: used when the attempt did fail but the failure itself could
     * not be recorded. Parameters: {@code id}, {@code leaseToken}.
     */
    public static final String RELEASE_COUNTED = """
            UPDATE task_instance
            SET state = 'READY', available_at = now(), lease_until = NULL, lease_token = NULL, worker_id = NULL,
                updated_at = now()
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /**
     * Hands back tasks a worker claimed without knowing it: the claim committed but its reply was lost (connection
     * reset, socket timeout). Every RUNNING task leased to {@code :workerId} that is not in {@code :held} (a
     * PostgreSQL uuid array literal of the tasks the worker is running) goes back to READY with the attempt taken
     * back; the handler never started. The rows are locked first, in ascending id like every other multi-row
     * write, by a materialized CTE. Parameters: {@code workerId}, {@code held}.
     */
    public static final String RELEASE_UNKNOWN_CLAIMS = """
            WITH stale AS MATERIALIZED (
                SELECT id FROM task_instance
                WHERE worker_id = :workerId AND state = 'RUNNING' AND NOT (id = ANY (CAST(:held AS uuid[])))
                ORDER BY id
                FOR NO KEY UPDATE)
            UPDATE task_instance
            SET state = 'READY', available_at = now(), lease_until = NULL, lease_token = NULL, worker_id = NULL,
                attempt = GREATEST(attempt - 1, 0), updated_at = now()
            WHERE id IN (SELECT id FROM stale) AND worker_id = :workerId AND state = 'RUNNING'""";

    /**
     * Promotes the PENDING children of one task whose parents have all SUCCEEDED.
     *
     * <p>The form keeps the planner from starting at the PENDING rows of the run, or of the whole table, for every
     * completion, and must not be "simplified" ({@code CompletionPlanIT}): the children are reached by primary key
     * as in {@link #LOCK_COMPLETION}, {@code IS TRUE} hides the state from the partial indexes, and {@code OFFSET 0}
     * keeps the check of the parents a subquery per child instead of a join. The parent itself is not checked: the
     * caller issues this only after its own fenced success in the same transaction. Parameters: {@code runId},
     * {@code taskKey} (the parent that just succeeded).
     */
    public static final String PROMOTE_CHILDREN = """
            UPDATE task_instance c
            SET state = 'READY', available_at = now(), updated_at = now()
            WHERE c.id = ANY (ARRAY(
                SELECT (SELECT t.id FROM task_instance t WHERE t.run_id = :runId AND t.task_key = e.child_key)
                FROM task_edge e WHERE e.run_id = :runId AND e.parent_key = :taskKey))
              AND (c.state = 'PENDING') IS TRUE
              AND NOT EXISTS (SELECT 1 FROM task_edge e
                              WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                                AND e.parent_key <> :taskKey
                                AND (SELECT p.state FROM task_instance p
                                     WHERE p.run_id = e.run_id AND p.task_key = e.parent_key) <> 'SUCCEEDED'
                              OFFSET 0)""";

    /**
     * Marks every transitive descendant of a failed task that has not started UPSTREAM_FAILED. The form is that of
     * {@link #LOCK_TASK_AND_DESCENDANTS}; the failed task itself is DEAD by now and does not match, and
     * {@code IS TRUE} hides the state from the partial indexes. Parameters: {@code runId}, {@code taskKey} (the
     * failed task).
     */
    public static final String MARK_DESCENDANTS_UPSTREAM_FAILED = """
            WITH RECURSIVE reached(run_id, task_key) AS (
                SELECT CAST(:runId AS uuid), CAST(:taskKey AS text)
                UNION
                SELECT r.run_id, e.child_key FROM reached r CROSS JOIN LATERAL (
                    SELECT x.child_key FROM task_edge x
                    WHERE x.run_id = r.run_id AND x.parent_key >= r.task_key AND x.parent_key <= r.task_key
                    ORDER BY x.parent_key FETCH FIRST ROW WITH TIES) e)
            UPDATE task_instance t
            SET state = 'UPSTREAM_FAILED', updated_at = now()
            WHERE t.id = ANY (ARRAY(
                SELECT (SELECT t.id FROM task_instance t WHERE t.run_id = r.run_id AND t.task_key = r.task_key)
                FROM reached r))
              AND (t.state IN ('PENDING', 'READY')) IS TRUE""";

    /**
     * Marks a RUNNING run SUCCEEDED once every task has SUCCEEDED. Issued by the worker in its own autocommit
     * statement after a completion has committed (never inside the completion transaction, where two last
     * finishers would each still see the other RUNNING), by the sweep, and by a cancel arriving in the gap. Two
     * concurrent checks may both match; the second waits on the run row, re-checks {@code state = 'RUNNING'} and
     * skips. Parameter: {@code runId}.
     */
    public static final String FINISH_RUN_IF_SUCCEEDED = """
            UPDATE run r
            SET state = 'SUCCEEDED', finished_at = now()
            WHERE r.id = :runId AND r.state = 'RUNNING'
              AND NOT EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state <> 'SUCCEEDED')""";

    /** Marks a RUNNING run FAILED. Parameter: {@code runId}. */
    public static final String FAIL_RUN = """
            UPDATE run SET state = 'FAILED', finished_at = now()
            WHERE id = :runId AND state = 'RUNNING'""";

    /**
     * Appends a task log line, fenced by lease token and attempt: a worker that lost its lease (the reaper, a
     * release or a new claim replaced or cleared the token) cannot append lines any more. Parameters:
     * {@code taskId}, {@code leaseToken}, {@code attempt}, {@code level}, {@code message}.
     */
    public static final String INSERT_LOG = """
            INSERT INTO task_log (task_instance_id, attempt, level, message)
            SELECT t.id, t.attempt, :level, :message FROM task_instance t
            WHERE t.id = :taskId AND t.lease_token = :leaseToken AND t.attempt = :attempt""";

    /**
     * Appends a task log line without fencing; only for writers that hold the task row lock (failure recording,
     * requeue). Parameters: {@code taskId}, {@code attempt}, {@code level}, {@code message}.
     */
    public static final String INSERT_LOG_LOCKED = """
            INSERT INTO task_log (task_instance_id, attempt, level, message)
            VALUES (:taskId, :attempt, :level, :message)""";

    /**
     * Number of live leases held under a worker id; a worker starting with an id that already holds some shares it
     * with another process. Parameter: {@code workerId}.
     */
    public static final String LIVE_LEASES_OF_WORKER = """
            SELECT count(*) FROM task_instance
            WHERE worker_id = :workerId AND state = 'RUNNING' AND lease_until > now()""";

    // ---- Failed attempts: retry with backoff or dead-letter (AttemptFailures). ----

    /**
     * Unlocked, fenced read of a failed attempt's counters; for one lease token they never change, so it decides
     * between the retry path (task row only) and the last-attempt path (run lock first). No row: the lease is gone.
     * Parameters: {@code id}, {@code leaseToken}.
     */
    public static final String PEEK_FAILED_ATTEMPT = """
            SELECT task_key, attempt, max_attempts FROM task_instance
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /**
     * Plain re-read of the fence after the last-attempt path locked the task (and its descendants): no row when the
     * lease was lost meanwhile or, with {@code onlyExpired}, renewed. For the one row it returns it also tags the
     * transaction with the failure reason that the history entry of the {@code DEAD} transition records (ADR 0009:
     * transaction-local, evaluated once). Parameters: {@code id}, {@code leaseToken}, {@code onlyExpired},
     * {@code reason}.
     */
    public static final String CHECK_FAILED_ATTEMPT = """
            SELECT attempt, max_attempts, set_config('flowyard.history_failure', :reason, true) AS history_failure
            FROM task_instance
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'
              AND (NOT CAST(:onlyExpired AS boolean) OR lease_until < now())""";

    /**
     * Locks the running task whose attempt failed and reads its retry policy. Returns no row when the lease is
     * no longer held with {@code :leaseToken}, or, with {@code onlyExpired}, when the lease has not expired (it
     * was renewed in the meantime). For the one row it returns it also tags the transaction with the failure reason
     * that the history entry of the retry records (ADR 0009). Parameters: {@code id}, {@code leaseToken},
     * {@code onlyExpired}, {@code reason}.
     */
    public static final String LOCK_FAILED_ATTEMPT = """
            SELECT attempt, max_attempts, backoff_base_ms, backoff_cap_ms,
                   set_config('flowyard.history_failure', :reason, true) AS history_failure
            FROM task_instance
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'
              AND (NOT CAST(:onlyExpired AS boolean) OR lease_until < now())
            FOR UPDATE""";

    /**
     * Puts a failed task back in the queue after a backoff delay; the lease is cleared so the failed attempt can
     * no longer write anything. Parameters: {@code id}, {@code leaseToken}, {@code delayMillis}, {@code error}.
     */
    public static final String SCHEDULE_RETRY = """
            UPDATE task_instance
            SET state = 'READY', available_at = now() + :delayMillis * interval '1 millisecond', error = :error,
                lease_until = NULL, lease_token = NULL, worker_id = NULL, release_count = 0, updated_at = now()
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /**
     * {@link #LOCK_FAILED_ATTEMPT} for many tasks: locks, in ascending id, those still held with their token and with
     * attempts left, and tags the transaction with the failure reason. Parameters: {@code ids} and
     * {@code leaseTokens} (PostgreSQL uuid array literals of the same length), {@code reason}.
     */
    public static final String LOCK_FAILED_ATTEMPTS = """
            SELECT t.id, t.run_id, t.lease_token, t.attempt, t.max_attempts, t.backoff_base_ms, t.backoff_cap_ms,
                   set_config('flowyard.history_failure', :reason, true) AS history_failure
            FROM task_instance t
            WHERE (t.id, t.lease_token) IN (SELECT f.id, f.token
                                            FROM unnest(CAST(:ids AS uuid[]), CAST(:leaseTokens AS uuid[]))
                                                AS f(id, token))
              AND t.state = 'RUNNING' AND t.attempt < t.max_attempts
            ORDER BY t.id
            FOR NO KEY UPDATE OF t""";

    /**
     * {@link #SCHEDULE_RETRY} for many tasks, each with its own delay, for rows locked by
     * {@link #LOCK_FAILED_ATTEMPTS}. Parameters: {@code ids}, {@code leaseTokens}, {@code delays} (array literals of
     * the same length), {@code error}.
     */
    public static final String SCHEDULE_RETRIES = """
            UPDATE task_instance t
            SET state = 'READY', available_at = now() + f.delay * interval '1 millisecond', error = :error,
                lease_until = NULL, lease_token = NULL, worker_id = NULL, release_count = 0, updated_at = now()
            FROM unnest(CAST(:ids AS uuid[]), CAST(:leaseTokens AS uuid[]), CAST(:delays AS bigint[]))
                AS f(id, token, delay)
            WHERE t.id = f.id AND t.lease_token = f.token AND t.state = 'RUNNING'""";

    /**
     * The log lines of {@link #SCHEDULE_RETRIES}, unfenced like {@link #INSERT_LOG_LOCKED}. Parameters: {@code ids},
     * {@code attempts}, {@code maxAttempts}, {@code delays} (array literals of the same length), {@code reason},
     * {@code error}.
     */
    public static final String INSERT_RETRY_LOGS = """
            INSERT INTO task_log (task_instance_id, attempt, level, message)
            SELECT f.id, f.attempt, 'WARN',
                   left('attempt ' || f.attempt || ' of ' || f.max_attempts || ' failed (' || CAST(:reason AS text)
                        || '): ' || CAST(:error AS text) || '; retry in ' || f.delay || ' ms', %d)
            FROM unnest(CAST(:ids AS uuid[]), CAST(:attempts AS int[]), CAST(:maxAttempts AS int[]),
                        CAST(:delays AS bigint[])) WITH ORDINALITY AS f(id, attempt, max_attempts, delay, n)
            ORDER BY f.n""".formatted(AttemptFailures.MAX_ERROR_CHARS);

    /** Terminal failure after the last attempt. Parameters: {@code id}, {@code leaseToken}, {@code error}. */
    public static final String MARK_DEAD = """
            UPDATE task_instance
            SET state = 'DEAD', error = :error, lease_until = NULL, lease_token = NULL, updated_at = now()
            WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'""";

    /**
     * Records a dead task in the dead-letter queue. Parameters: {@code taskId}, {@code reason}, {@code lastError},
     * {@code attempts}.
     */
    public static final String INSERT_DEAD_LETTER = """
            INSERT INTO dead_letter (task_instance_id, reason, last_error, attempts, moved_at)
            VALUES (:taskId, :reason, :lastError, :attempts, now())
            ON CONFLICT (task_instance_id) DO UPDATE
            SET reason = EXCLUDED.reason, last_error = EXCLUDED.last_error, attempts = EXCLUDED.attempts,
                moved_at = EXCLUDED.moved_at""";

    // ---- Lease reaper. ----

    /**
     * Running tasks whose lease has expired, oldest first. Read without locks: each one is then re-checked under
     * lock by {@link AttemptFailures#record} with {@code onlyExpired}. Parameter: {@code limit}.
     */
    public static final String EXPIRED_LEASES = """
            SELECT id, run_id, lease_token, worker_id, attempt
            FROM task_instance
            WHERE state = 'RUNNING' AND lease_until < now()
            ORDER BY lease_until
            LIMIT :limit""";

    // ---- Dead-letter requeue (DeadLetters), run under LOCK_RUN and LOCK_OPEN_TASKS. ----

    /** Run of a task. Parameter: {@code taskId}. */
    public static final String TASK_RUN = """
            SELECT t.run_id, r.state AS run_state
            FROM task_instance t JOIN run r ON r.id = t.run_id
            WHERE t.id = :taskId""";

    /** Locks a dead-lettered task; no row when it is not in the dead-letter queue. Parameter: {@code taskId}. */
    public static final String LOCK_DEAD_LETTERED = """
            SELECT t.task_key, t.attempt FROM task_instance t
            WHERE t.id = :taskId AND t.state = 'DEAD'
              AND EXISTS (SELECT 1 FROM dead_letter d WHERE d.task_instance_id = t.id)
            FOR UPDATE""";

    /** Gives a dead task a fresh start: attempt 0, READY now. Parameter: {@code taskId}. */
    public static final String REQUEUE_TASK = """
            UPDATE task_instance
            SET state = 'READY', attempt = 0, release_count = 0, available_at = now(), error = NULL, output = NULL,
                lease_until = NULL, lease_token = NULL, worker_id = NULL, updated_at = now()
            WHERE id = :taskId AND state = 'DEAD'""";

    /** Parameter: {@code taskId}. */
    public static final String DELETE_DEAD_LETTER = "DELETE FROM dead_letter WHERE task_instance_id = :taskId";

    /**
     * Turns the UPSTREAM_FAILED descendants of a requeued task back into PENDING. Descendants that also depend on
     * another failed task are marked UPSTREAM_FAILED again by {@link #UPSTREAM_FAILED_RUN} afterwards. The form is
     * that of {@link #MARK_DESCENDANTS_UPSTREAM_FAILED}; the requeued task itself is READY by now and does not match.
     * Parameters: {@code runId}, {@code taskKey}.
     */
    public static final String RESET_UPSTREAM_FAILED_DESCENDANTS = """
            WITH RECURSIVE reached(run_id, task_key) AS (
                SELECT CAST(:runId AS uuid), CAST(:taskKey AS text)
                UNION
                SELECT r.run_id, e.child_key FROM reached r CROSS JOIN LATERAL (
                    SELECT x.child_key FROM task_edge x
                    WHERE x.run_id = r.run_id AND x.parent_key >= r.task_key AND x.parent_key <= r.task_key
                    ORDER BY x.parent_key FETCH FIRST ROW WITH TIES) e)
            UPDATE task_instance t
            SET state = 'PENDING', updated_at = now()
            WHERE t.id = ANY (ARRAY(
                SELECT (SELECT t.id FROM task_instance t WHERE t.run_id = r.run_id AND t.task_key = r.task_key)
                FROM reached r))
              AND (t.state = 'UPSTREAM_FAILED') IS TRUE""";

    /**
     * Re-opens a FAILED run once no task of it is DEAD any more. Parameter: {@code runId}.
     */
    public static final String REOPEN_RUN = """
            UPDATE run r
            SET state = 'RUNNING', finished_at = NULL
            WHERE r.id = :runId AND r.state = 'FAILED'
              AND NOT EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state = 'DEAD')""";

    // ---- Safety sweep (RunSweep): idempotent per-run versions of the rules above, run under LOCK_RUN and
    // LOCK_OPEN_TASKS. ----

    /**
     * Runs the sweep has something to repair in, at most {@code :limit}: runs with a PENDING task that can be
     * promoted (every parent SUCCEEDED) or must be marked UPSTREAM_FAILED (a parent DEAD or UPSTREAM_FAILED), and
     * RUNNING runs that should be finished (every task SUCCEEDED, or a task DEAD). Runs that are merely in
     * progress are not returned, so the work per pass follows the repairs, not the number of open runs.
     */
    public static final String SWEEP_CANDIDATE_RUNS = """
            SELECT DISTINCT c.run_id AS id FROM task_instance c
            WHERE c.state = 'PENDING'
              AND ((EXISTS (SELECT 1 FROM task_edge e WHERE e.run_id = c.run_id AND e.child_key = c.task_key)
                    AND NOT EXISTS (SELECT 1 FROM task_edge e
                                    JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                                    WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                                      AND p.state <> 'SUCCEEDED'))
                   OR EXISTS (SELECT 1 FROM task_edge e
                              JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                              WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                                AND p.state IN ('DEAD', 'UPSTREAM_FAILED')))
            UNION
            SELECT r.id FROM run r
            WHERE r.state = 'RUNNING'
              AND (NOT EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state <> 'SUCCEEDED')
                   OR EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state = 'DEAD'))
            LIMIT :limit""";

    /**
     * Promotes every PENDING task of a run whose parents have all SUCCEEDED (tasks without parents start READY
     * and are left alone). Reads the open tasks of the run once and the parents of each PENDING one by index:
     * {@code OFFSET 0} keeps the checks subqueries per task instead of joins of the PENDING tasks with one another, and the
     * range with an order binds them to the index on the child, as in {@link #LOCK_TASK_AND_DESCENDANTS}. {@code IS TRUE}
     * hides the state from the index over the active tasks of all runs; the index on a run's open tasks remains. The
     * array is there for the reason given at {@link #UPSTREAM_FAILED_RUN}. Parameter: {@code runId}.
     */
    public static final String PROMOTE_RUN = """
            UPDATE task_instance c
            SET state = 'READY', available_at = now(), updated_at = now()
            WHERE c.id = ANY (ARRAY(
                SELECT t.id FROM task_instance t
                WHERE t.run_id = :runId AND t.state <> 'SUCCEEDED' AND (t.state = 'PENDING') IS TRUE))
              AND (c.state = 'PENDING') IS TRUE
              AND EXISTS (SELECT 1 FROM task_edge e
                          WHERE e.run_id = c.run_id AND e.child_key >= c.task_key AND e.child_key <= c.task_key
                          ORDER BY e.child_key OFFSET 0)
              AND NOT EXISTS (SELECT 1 FROM task_edge e
                              WHERE e.run_id = c.run_id AND e.child_key >= c.task_key AND e.child_key <= c.task_key
                                AND (SELECT p.state FROM task_instance p
                                     WHERE p.run_id = e.run_id AND p.task_key = e.parent_key) <> 'SUCCEEDED'
                              ORDER BY e.child_key OFFSET 0)""";

    /**
     * Marks the not-started tasks of a run below a DEAD or UPSTREAM_FAILED task UPSTREAM_FAILED, through all levels of
     * the graph in one execution. The walk of {@link #LOCK_TASK_AND_DESCENDANTS}, started at every failed task and
     * continued only through tasks it marks: a task that has started or finished keeps its state and what hangs below
     * it. The failed tasks are collected in an array first: the planner takes an array for a few rows, while its
     * estimate of the recursion over a table expression gets so high that PostgreSQL compiles the query (JIT, 130 ms
     * for 7 ms of work). The caller holds the run row and {@link #LOCK_OPEN_TASKS}. Parameter: {@code runId}.
     */
    public static final String UPSTREAM_FAILED_RUN = """
            WITH RECURSIVE blocked(run_id, id, task_key) AS (
                SELECT CAST(:runId AS uuid), CAST(NULL AS uuid), k FROM unnest(ARRAY(
                    SELECT t.task_key FROM task_instance t
                    WHERE t.run_id = :runId AND t.state IN ('DEAD', 'UPSTREAM_FAILED'))) k
                UNION
                SELECT b.run_id, c.id, c.task_key FROM blocked b CROSS JOIN LATERAL (
                    SELECT x.child_key FROM task_edge x
                    WHERE x.run_id = b.run_id AND x.parent_key >= b.task_key AND x.parent_key <= b.task_key
                    ORDER BY x.parent_key FETCH FIRST ROW WITH TIES) e CROSS JOIN LATERAL (
                    SELECT t.id, t.task_key FROM task_instance t
                    WHERE t.run_id = b.run_id AND t.task_key = e.child_key
                      AND (t.state IN ('PENDING', 'READY')) IS TRUE
                    OFFSET 0) c)
            UPDATE task_instance t
            SET state = 'UPSTREAM_FAILED', updated_at = now()
            WHERE t.id = ANY (ARRAY(SELECT b.id FROM blocked b))
              AND (t.state IN ('PENDING', 'READY')) IS TRUE""";

    /** Marks a RUNNING run that contains a DEAD task FAILED. Parameter: {@code runId}. */
    public static final String FAIL_RUN_IF_DEAD = """
            UPDATE run r
            SET state = 'FAILED', finished_at = now()
            WHERE r.id = :runId AND r.state = 'RUNNING'
              AND EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state = 'DEAD')""";
}
