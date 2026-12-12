-- The fair claim of ADR 0010 as a function, so that it is one statement with a generic plan (the SET clause): with
-- the default plan cache mode PostgreSQL re-plans the statement on every execution, and planning its fifteen CTEs
-- costs more than running them. Sorts are disabled: with statistics taken while nothing was READY (state 100 %
-- SUCCEEDED), the planner estimates the READY set at one row and reads the lanes through
-- ix_task_instance_active_state, every READY row, then sorts them, on every claim; without sorts only the ordered
-- probes of ix_task_instance_ready_fair remain. The sorts the statement does need (quota, the window and picked)
-- have no alternative, so their plans do not change. JIT is off because the disabled-sort cost would otherwise push
-- the estimate past jit_above_cost and compile every claim (about half a second). The body is ExecutionSql.CLAIM_FAIR with :name parameters as p_name; FairClaimIT
-- checks that the two texts stay identical. Old workers keep sending the statement itself.
CREATE FUNCTION flowyard_claim_fair(p_worker_id text, p_lease_millis bigint, p_limit int, p_slack int,
                                    p_max_tenants int, p_start_key text)
    RETURNS TABLE (id uuid, run_id uuid, task_key text, handler text, attempt int, max_attempts int, lease_token uuid,
                   idempotency_key text, input text, timeout_millis int, params text, releases int,
                   queue_wait_millis bigint, trace_parent text, fan_out text, fan_in text, tenant text,
                   priority smallint, from_tail boolean, open_lanes bigint, walk_capped boolean, tail_full boolean,
                   walk_end text)
    LANGUAGE plpgsql VOLATILE
    SET plan_cache_mode = force_generic_plan
    SET enable_sort = off
    SET jit = off
AS $fn$
#variable_conflict use_column
BEGIN
    RETURN QUERY
        WITH RECURSIVE lanes(tenant, priority, depth, wrapped) AS (
                SELECT * FROM (
                    (SELECT t.tenant, t.priority, 1, false FROM task_instance t
                     WHERE t.state = 'READY' AND t.tenant >= p_start_key
                     ORDER BY t.tenant, t.priority LIMIT 1)
                    UNION ALL
                    (SELECT t.tenant, t.priority, 1, true FROM task_instance t
                     WHERE t.state = 'READY' AND t.tenant < p_start_key
                     ORDER BY t.tenant, t.priority LIMIT 1)
                    LIMIT 1) a
            UNION ALL
                SELECT n.tenant, n.priority, l.depth + (n.tenant <> l.tenant)::int, n.wrapped
                FROM lanes l
                CROSS JOIN LATERAL (
                    (SELECT t.tenant, t.priority, l.wrapped AS wrapped FROM task_instance t
                     WHERE t.state = 'READY' AND (t.tenant, t.priority) > (l.tenant, l.priority)
                       AND (NOT l.wrapped OR t.tenant < p_start_key)
                     ORDER BY t.tenant, t.priority LIMIT 1)
                    UNION ALL
                    (SELECT t.tenant, t.priority, true FROM task_instance t
                     WHERE NOT l.wrapped AND t.state = 'READY' AND t.tenant < p_start_key
                     ORDER BY t.tenant, t.priority LIMIT 1)
                    LIMIT 1) n
                WHERE l.depth <= p_max_tenants),
        open_lanes AS MATERIALIZED (
            SELECT l.tenant, l.priority, h.available_at AS head_at
            FROM lanes l
            CROSS JOIN LATERAL (
                SELECT t.available_at FROM task_instance t
                WHERE t.state = 'READY'
                  AND (t.tenant, t.priority, t.available_at) >= (l.tenant, l.priority, '-infinity')
                  AND (t.tenant, t.priority, t.available_at) <= (l.tenant, l.priority, now())
                ORDER BY t.tenant, t.priority, t.available_at LIMIT 1) h
            WHERE l.depth <= p_max_tenants),
        running AS MATERIALIZED (
            SELECT tenant, count(*) AS n FROM task_instance
            WHERE state = 'RUNNING' AND (SELECT count(DISTINCT tenant) FROM open_lanes) > 1
            GROUP BY tenant),
        tenants AS MATERIALIZED (
            SELECT o.tenant, min(o.head_at) AS head_at, coalesce(max(r.n), 0) AS running,
                   coalesce(max(s.weight), 1) AS weight, hashtext(p_worker_id || o.tenant) AS spread
            FROM open_lanes o
            LEFT JOIN running r ON r.tenant = o.tenant
            LEFT JOIN scheduling_tenant s ON s.tenant = o.tenant
            GROUP BY o.tenant),
        quota AS MATERIALIZED (
            SELECT q.tenant, count(*) AS k FROM (
                SELECT t.tenant FROM tenants t CROSS JOIN generate_series(1, p_limit + p_slack) AS g(n)
                ORDER BY (t.running + g.n)::float8 / t.weight, t.spread, t.head_at
                LIMIT p_limit + p_slack) q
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
                  AND (SELECT count(*) FROM candidates) < p_limit + p_slack
                ORDER BY t.available_at LIMIT p_limit + p_slack) f),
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
            LIMIT p_limit
            FOR UPDATE OF t SKIP LOCKED),
        claimed AS (
            UPDATE task_instance t
            SET state = 'RUNNING',
                worker_id = p_worker_id,
                lease_token = gen_random_uuid(),
                lease_until = now() + p_lease_millis * interval '1 millisecond',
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
                   (SELECT count(*) FROM lanes WHERE depth > p_max_tenants) > 0 AS walk_capped,
                   (SELECT count(*) FROM candidates) >= p_limit + p_slack
                       OR (SELECT cardinality(ids) FROM fifo_tail) >= p_limit + p_slack AS tail_full,
                   (SELECT l.tenant FROM lanes l WHERE l.depth <= p_max_tenants
                    ORDER BY l.depth DESC LIMIT 1) AS walk_end)
        SELECT c.*, s.open_lanes, s.walk_capped, s.tail_full, s.walk_end
        FROM stats s LEFT JOIN claimed c ON true;
END
$fn$;


-- The one-lane claim of plain mode (ExecutionSql.CLAIM_LANE, :name parameters as p_name) as a function for the same
-- reasons: a generic plan, and no sorts, so stale statistics cannot turn its lane probe into a read of every READY
-- row through ix_task_instance_active_state. FairClaimIT checks that the body stays the statement.
CREATE FUNCTION flowyard_claim_lane(p_worker_id text, p_lease_millis bigint, p_limit int, p_tenant text,
                                    p_priority smallint)
    RETURNS TABLE (id uuid, run_id uuid, task_key text, handler text, attempt int, max_attempts int, lease_token uuid,
                   idempotency_key text, input text, timeout_millis int, params text, releases int,
                   queue_wait_millis bigint, trace_parent text, fan_out text, fan_in text)
    LANGUAGE plpgsql VOLATILE
    SET plan_cache_mode = force_generic_plan
    SET enable_sort = off
    SET jit = off
AS $fn$
#variable_conflict use_column
BEGIN
    RETURN QUERY
        WITH candidates AS MATERIALIZED (
            SELECT t.id FROM task_instance t
            WHERE t.state = 'READY'
              AND (t.tenant, t.priority, t.available_at) >= (p_tenant, CAST(p_priority AS smallint), '-infinity')
              AND (t.tenant, t.priority, t.available_at) <= (p_tenant, CAST(p_priority AS smallint), now())
            ORDER BY t.tenant, t.priority, t.available_at
            LIMIT p_limit
            FOR UPDATE OF t SKIP LOCKED),
        claimed AS (
        UPDATE task_instance t
        SET state = 'RUNNING',
            worker_id = p_worker_id,
            lease_token = gen_random_uuid(),
            lease_until = now() + p_lease_millis * interval '1 millisecond',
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
        SELECT * FROM claimed;
END
$fn$;

-- The bodies name their tables unqualified: resolve them in the schema this migration runs in, whatever the caller's
-- search_path, with pg_temp last so that no temporary table can stand in for one of them. Set here rather than in
-- the headers, so the bodies stay the texts FairClaimIT compares with ExecutionSql.CLAIM_FAIR and CLAIM_LANE.
DO $$
BEGIN
    EXECUTE format('ALTER FUNCTION flowyard_claim_fair(text, bigint, int, int, int, text) SET search_path = %I, pg_temp',
                   current_schema());
    EXECUTE format('ALTER FUNCTION flowyard_claim_lane(text, bigint, int, text, smallint) SET search_path = %I, pg_temp',
                   current_schema());
END
$$;
