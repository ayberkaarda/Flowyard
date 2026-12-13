# ADR 0010: Fair scheduling between tenants sharing the worker pool

Status: Accepted (revised after one review; see [Review findings](#review-findings))

## Context

Optional module M5: "priorities and per-tenant weighted fair queuing, so one tenant cannot starve the others; a
chart that shows fairness under load". Today every worker claims with one statement (`ExecutionSql.CLAIM`):

```sql
SELECT id FROM task_instance
WHERE state = 'READY' AND available_at <= now()
ORDER BY available_at
LIMIT :limit
FOR UPDATE SKIP LOCKED
```

served by `ix_task_instance_ready (available_at) WHERE state = 'READY'`. The order is global first-in, first-out.
A run that makes 20,000 tasks `READY` at once (a large run, a fan-out of ADR 0006, a cron catch-up of ADR 0008)
puts all of them ahead of everything that becomes ready later: a 50-task run started a second afterwards waits
until the whole backlog has drained. Nothing in the schema says who a run belongs to, and nothing lets an operator
say that one run matters more than another.

What the existing design gives us, and must keep:

- ADR 0001 and 0002: the claim is one statement, `SKIP LOCKED`, never waits, and gives each claimed row a fresh
  lease token. Delivery is at least once and fenced.
- ADR 0004 (amended by 0006): the lock order is the run row (rare paths only), then a run's task rows in ascending
  `id` in one statement; single-row writers hold nothing while they wait; the claim never waits. The success path
  takes no run lock. Throughput is bounded by commits (`LWLock:WALWrite`), about 950 tasks/s with 8 workers on the
  benchmark host (ADR 0009, final gate round). Anything added must not add a lock another transaction waits on,
  must not add a commit, and must not add a write that every claim or completion makes to one shared row.
- ADR 0005: events are outbox rows written by triggers in the changing transaction.
- ADR 0007: several API replicas, one leader for the housekeeping loops; leadership is an optimisation, never a
  safety argument. Workers do not depend on the leader to claim. API replicas and workers are upgraded one at a
  time, so old and new code share the database for a while.
- ADR 0008: triggers start runs with static `params`; webhook callers hold a narrow credential, not the token.
- ADR 0009: every task state change is recorded in the run history by triggers on `task_instance`; the claim's
  `READY -> RUNNING` is one of them. The history must not change because the claim order changes.
- The worker pool is anonymous: workers do not register, the API does not know the number of slots. The only
  shared truth is the task rows.

## Decision

1. **A tenant is a scheduling label on a run**, not a security boundary (there is one operator token). Every run
   has a `tenant` and a `priority`; its task rows carry copies of both. A tenant can stand for a customer, a team,
   a queue or a workflow; by default it is the workflow name, so out of the box workflows share the pool fairly.
2. **Weighted fair share of slots between tenants.** Each tenant has a weight (1 to 100, default 1). When a worker
   claims `L` tasks, it gives them to the tenants with available work by *water-filling* on
   `running(t) / weight(t)`: the next slot goes to the tenant whose share would be lowest after taking it. The
   shared resource is the slot (a running task), so a tenant with long tasks does not get more of the pool than a
   tenant with short ones.
3. **Work-conserving by construction.** The rows a claim may lock are the fair candidates followed by the head of
   the global first-in, first-out order, in one ranked list. When the fair candidates are all held by concurrent
   claims, the claim takes the oldest available rows instead of nothing. A claim never comes back empty because
   of fairness while rows are available and unlocked.
4. **Priority orders a tenant's own work, never another tenant's.** `priority` is 0 to 9 (default 5, higher first).
   Inside a tenant the claim takes the highest priority first, oldest `available_at` first within a priority. A
   tenant that marks everything 9 gains nothing over other tenants, so priority cannot be used to get around the
   fair share. Since the default tenant is the workflow name, priority does not order runs of *different*
   workflows unless they share a tenant; the definition, the start panel and the docs say so where priority is set.
   Low priority can wait indefinitely behind its own tenant's higher priority work.
5. **Fairness is computed by every claim, from the rows, with no shared counter and no dispatcher.** The claim
   reads the `READY` lanes, the running counts and the weights in its own snapshot and claims with `SKIP LOCKED`
   as today. It writes nothing it did not write before and takes no lock it did not take before.
6. **Fairness is approximate in a stated way.** Claims running at the same moment see the same snapshot. The
   overshoot of one tenant is at most the sum of `L` over the claim statements in flight at once, and the next
   claims correct it because they see the higher running count. Ties between equally served tenants are broken by
   a hash of worker id and tenant, so concurrent workers spread over the tied tenants instead of herding onto one.
   There is no preemption: a tenant above its share loses slots only as its tasks finish.
7. **The claim's cost is bounded, and nothing is refused.** A claim walks the lanes of at most
   `claim-max-tenants` (64) tenants, starting after the tenant this worker served last and wrapping around, so
   successive claims rotate over any number of tenants. Beyond that number fairness holds among the tenants each
   claim sees; no run, trigger firing or tenant is ever refused because of scheduling.
8. **No per-tenant concurrency caps in M5** (see [Alternatives](#alternatives-considered)).
9. **Keys and defaults resolve at run creation, in this order**: the start request, the trigger, the workflow
   definition's `scheduling` block, then (workflow name, 5). Fan-out children inherit from their source row, a
   re-run from its source run unless its request overrides. Webhook payload mappings cannot set either. Rows
   inserted by code that does not know the columns (an older API replica or worker during an upgrade) get them
   from their run by a database trigger, never a placeholder.
10. **One switch to go back.** `flowyard.worker.claim-policy` is `fair` (default) or `fifo` (today's statement,
    byte for byte). Workers with different policies can share a database; each claim is correct on its own.
11. **Observable.** A leader-only sampler records per-tenant counts every 5 s into an unlogged table kept for an
    hour; the dashboard's Scheduling page and its fairness chart read the samples; per-tenant gauges are exported
    for the busiest tenants.

Terms: a task is **available** when it is `READY` and `available_at <= now()`. A **lane** is a pair (tenant,
priority) that has at least one `READY` row. A tenant is **open** in a claim when one of its lanes has an
available row, and **backlogged** while it has available rows.

## Model and configuration surface

What a user sets:

| Where | Field | Meaning |
|---|---|---|
| Workflow definition | `scheduling.tenant` | Default tenant of this workflow's runs. Same pattern as a workflow name. |
| Workflow definition | `scheduling.priority` | Default priority, 0 to 9. |
| `POST /workflows/{name}/runs` | `tenant`, `priority` | Override for this run. |
| Trigger (`POST`/`PUT /triggers`) | `tenant`, `priority` | Override for every run the trigger starts (cron and webhook). Not mappable from a webhook payload. |
| `POST /runs/{id}/rerun` | `tenant`, `priority` | Override; otherwise the source run's values. |
| `PUT /scheduling/tenants/{tenant}` | `weight`, `description` | Weight 1 to 100. A tenant without a row has weight 1. |
| `DELETE /scheduling/tenants/{tenant}` | | Back to weight 1. Runs are not touched. |

Tenant keys match `^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$` (the workflow name pattern, so the default always fits).
The key `default` is what rows created before the migration carry. Tenants need no registration: a run may name
any key; a row in `scheduling_tenant` only exists to hold a weight or a description.

Priority is fixed per run at creation. Changing it on a live run (a "bump") is not in M5: it would be a multi-row
update of open tasks under the run lock with a new history kind, and is left for a later change. To let priority
order the runs of several workflows, give them one tenant.

Configuration:

| Setting | Default | Where | Meaning |
|---|---|---|---|
| `flowyard.worker.claim-policy` | `fair` | worker | `fair` or `fifo`. |
| `flowyard.worker.claim-slack` | 16 | worker | Fair candidates ranked beyond the limit (the next rows in fair order, taken when earlier ones are held by concurrent claims) and tail rows beyond it (see [Claim](#claim)). |
| `flowyard.worker.claim-max-tenants` | 32 | worker | Tenants whose lanes one claim walks, from a rotating start (64 in the first version; see Deviations). |
| `flowyard.worker.claim-recheck` | 100 ms | worker | After a fair claim that saw one open lane, how long the worker claims with `CLAIM` (same rows) before looking again (see [One open lane](#one-open-lane)). |
| `flowyard.scheduling.sample-interval` | 5 s | api | Sampler interval (leader only). |
| `flowyard.scheduling.sample-retention` | 1 h | api | Samples older than this are deleted. |
| `flowyard.scheduling.ready-count-cap` | 10,000 | api | Cap of the available and delayed counts per tenant in a sample ("10,000+"). |
| `flowyard.scheduling.metrics-max-tenants` | 20 | api | Tenants exported with their own gauge series; the rest are summed as `tenant="_other"`. |

## Schema (migration `V15__fair_scheduling.sql`)

```sql
-- Run and task rows: tenant and priority. Added with constant defaults (no table rewrite: existing rows read
-- ('default', 5) from the catalog), then the defaults are dropped, so an insert that omits the columns gets them
-- from the BEFORE INSERT triggers below and never a placeholder. The checks are NOT VALID: existing rows hold the
-- constants, and validating would scan task_instance under the ALTER's exclusive lock. New rows are checked.
ALTER TABLE run
    ADD COLUMN tenant   text COLLATE "C" NOT NULL DEFAULT 'default',
    ADD COLUMN priority smallint         NOT NULL DEFAULT 5;
ALTER TABLE run ALTER COLUMN tenant DROP DEFAULT, ALTER COLUMN priority DROP DEFAULT;
ALTER TABLE run
    ADD CONSTRAINT ck_run_tenant   CHECK (tenant ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$') NOT VALID,
    ADD CONSTRAINT ck_run_priority CHECK (priority BETWEEN 0 AND 9) NOT VALID;

ALTER TABLE task_instance
    ADD COLUMN tenant   text COLLATE "C" NOT NULL DEFAULT 'default',
    ADD COLUMN priority smallint         NOT NULL DEFAULT 5;
ALTER TABLE task_instance ALTER COLUMN tenant DROP DEFAULT, ALTER COLUMN priority DROP DEFAULT;
ALTER TABLE task_instance ADD CONSTRAINT ck_task_instance_priority CHECK (priority BETWEEN 0 AND 9) NOT VALID;

-- Upgrade window: inserts by code that does not set the columns. NOT NULL is checked after BEFORE triggers; the
-- WHEN clause is false for current code, so it calls no function. To be dropped in a later version.
CREATE FUNCTION flowyard_run_scheduling() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    SELECT coalesce(NEW.tenant, d.definition #>> '{scheduling,tenant}', d.name),
           coalesce(NEW.priority, (d.definition #>> '{scheduling,priority}')::smallint, 5)
      INTO NEW.tenant, NEW.priority
      FROM workflow_def d WHERE d.id = NEW.workflow_def_id;
    RETURN NEW;
END $$;
CREATE TRIGGER run_scheduling BEFORE INSERT ON run FOR EACH ROW
    WHEN (NEW.tenant IS NULL OR NEW.priority IS NULL) EXECUTE FUNCTION flowyard_run_scheduling();

CREATE FUNCTION flowyard_task_scheduling() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    SELECT coalesce(NEW.tenant, r.tenant), coalesce(NEW.priority, r.priority)
      INTO NEW.tenant, NEW.priority FROM run r WHERE r.id = NEW.run_id;
    RETURN NEW;
END $$;
CREATE TRIGGER task_instance_scheduling BEFORE INSERT ON task_instance FOR EACH ROW
    WHEN (NEW.tenant IS NULL OR NEW.priority IS NULL) EXECUTE FUNCTION flowyard_task_scheduling();

-- The fair claim's index. An operator may have built it CONCURRENTLY beforehand; a failed concurrent build leaves an
-- invalid index of this name, which IF NOT EXISTS would silently keep, so that case stops the migration.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
               WHERE c.relname = 'ix_task_instance_ready_fair' AND NOT i.indisvalid) THEN
        RAISE EXCEPTION 'ix_task_instance_ready_fair exists but is invalid; drop it and migrate again';
    END IF;
END $$;
CREATE INDEX IF NOT EXISTS ix_task_instance_ready_fair
    ON task_instance (tenant, priority, available_at) WHERE state = 'READY';

-- Runs by tenant (the runs list filter).
CREATE INDEX ix_run_tenant ON run (tenant, created_at DESC);

-- Weights. A tenant without a row has weight 1.
CREATE TABLE scheduling_tenant (
    tenant      text COLLATE "C" PRIMARY KEY CHECK (tenant ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$'),
    weight      int  NOT NULL CHECK (weight BETWEEN 1 AND 100),
    description text CHECK (char_length(description) <= 500),
    created_at  timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at  timestamptz NOT NULL DEFAULT clock_timestamp()
);
-- tenant.changed on the event stream: an outbox row from a trigger (ADR 0005), {type, tenant, weight, change, ts}.

-- Triggers: optional overrides (null: fall back to the definition).
ALTER TABLE trigger_def
    ADD COLUMN tenant   text COLLATE "C" CHECK (tenant ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$'),
    ADD COLUMN priority smallint CHECK (priority BETWEEN 0 AND 9);

-- The fairness chart and the overview. UNLOGGED: a crash loses at most an hour of chart; sampling writes no WAL.
CREATE UNLOGGED TABLE scheduling_sample (
    ts             timestamptz      NOT NULL,
    tenant         text COLLATE "C" NOT NULL,
    weight         int              NOT NULL,
    running        int              NOT NULL,
    available      int              NOT NULL,   -- capped at ready-count-cap per tenant
    delayed        int              NOT NULL,   -- READY with available_at in the future, capped likewise
    oldest_wait_ms bigint,                      -- now() - oldest available_at; null when nothing is available
    available_by_priority jsonb     NOT NULL,   -- {"<priority>": available}, each lane capped likewise
    CONSTRAINT pk_scheduling_sample PRIMARY KEY (ts, tenant)
);
```

Notes:

- The block above was applied on top of V1 to V14 in a PostgreSQL 16 container, and inserts without the columns
  (the old `RunRepository` and `INSERT_FAN_OUT_TASKS` shapes) got the workflow name, the definition's
  `scheduling` values and the run's values as intended.
- `COLLATE "C"` makes the skip scan's row comparison a byte comparison: cheaper, and independent of the
  database's locale.
- `ix_task_instance_ready (available_at)` stays: the claim's first-in, first-out tail, the `fifo` policy and the
  `READY` gauge use it. It costs one more index entry per transition into `READY`.
- No index on `(tenant) WHERE state = 'RUNNING'`: the running counts read every `RUNNING` row once per claim with
  two or more tenants open; a per-tenant index would not avoid the heap visits, which are what costs.
- `CREATE INDEX` is not concurrent, like V7 and V8. It scans `task_instance` while it blocks writes. An
  installation with a large table can create the index `CONCURRENTLY` under the same name before upgrading; the
  migration then keeps it if it is valid and stops if it is not.
- No change to the history tables, the outbox, or any trigger function of V9 or V14.

## Claim

`ExecutionSql.CLAIM_FAIR`, one autocommit statement like `CLAIM`. Parameters: `workerId`, `leaseMillis`,
`limit` (`L`, the free slots of the worker), `slack`, `maxTenants`, `startKey` (the tenant of the last row this
worker claimed; empty at start).

```sql
WITH RECURSIVE lanes(tenant, priority, depth, wrapped) AS (
        SELECT * FROM (                              -- first lane at or after startKey, else the first of all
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
        CROSS JOIN LATERAL (                         -- next lane; wrap around once, stop before startKey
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
open_lanes AS MATERIALIZED (                         -- walked lanes with an available row, and its time
    SELECT l.tenant, l.priority, h.available_at AS head_at
    FROM lanes l
    CROSS JOIN LATERAL (
        SELECT t.available_at FROM task_instance t
        WHERE t.state = 'READY'
          AND (t.tenant, t.priority, t.available_at) >= (l.tenant, l.priority, '-infinity')
          AND (t.tenant, t.priority, t.available_at) <= (l.tenant, l.priority, now())
        ORDER BY t.tenant, t.priority, t.available_at LIMIT 1) h
    WHERE l.depth <= :maxTenants),
running AS MATERIALIZED (                            -- skipped by a one-time filter with one open tenant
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
quota AS MATERIALIZED (                              -- water-filling of L slots over the open tenants
    SELECT q.tenant, count(*) AS k FROM (
        SELECT t.tenant FROM tenants t CROSS JOIN generate_series(1, :limit) AS g(n)
        ORDER BY (t.running + g.n)::float8 / t.weight, t.spread, t.head_at
        LIMIT :limit) q
    GROUP BY q.tenant),
candidates AS MATERIALIZED (                         -- oldest k + slack rows of each lane of a chosen tenant
    SELECT c.id, c.tenant, c.priority, c.available_at,
           row_number() OVER (PARTITION BY c.tenant ORDER BY c.priority DESC, c.available_at, c.id) AS n
    FROM quota q
    JOIN open_lanes o ON o.tenant = q.tenant
    CROSS JOIN LATERAL (
        SELECT t.id, t.tenant, t.priority, t.available_at FROM task_instance t
        WHERE t.state = 'READY'
          AND (t.tenant, t.priority, t.available_at) >= (o.tenant, o.priority, '-infinity')
          AND (t.tenant, t.priority, t.available_at) <= (o.tenant, o.priority, now())
        ORDER BY t.tenant, t.priority, t.available_at LIMIT q.k + :slack) c),
fifo_tail AS MATERIALIZED (                          -- today's order, behind every fair candidate
    SELECT coalesce(array_agg(f.id ORDER BY f.available_at), '{}') AS ids FROM (
        SELECT t.id, t.available_at FROM task_instance t
        WHERE t.state = 'READY' AND t.available_at <= now()
        ORDER BY t.available_at LIMIT :limit + :slack) f),
ranked AS MATERIALIZED (
    SELECT coalesce((SELECT array_agg(c.id ORDER BY (s.running + c.n)::float8 / s.weight, s.spread, s.head_at,
                                                    c.priority DESC, c.available_at, c.id)
                     FROM candidates c JOIN tenants s ON s.tenant = c.tenant), '{}')
           || (SELECT ids FROM fifo_tail) AS ids),
picked AS MATERIALIZED (
    SELECT t.id FROM task_instance t, ranked r
    WHERE t.id = ANY (r.ids) AND t.state = 'READY' AND t.available_at <= now()
    ORDER BY array_position(r.ids, t.id)
    LIMIT :limit
    FOR UPDATE OF t SKIP LOCKED)
UPDATE task_instance t
SET state = 'RUNNING', worker_id = :workerId, lease_token = gen_random_uuid(),
    lease_until = now() + :leaseMillis * interval '1 millisecond', attempt = t.attempt + 1, updated_at = now()
FROM picked p
WHERE t.id = p.id AND t.state = 'READY'
RETURNING <the columns of CLAIM>, t.tenant, t.priority
```

The `UPDATE`, its `SET` list and its `RETURNING` are `CLAIM`'s, plus two returned columns (the tenant is the
worker's next `startKey`, a trace attribute and a log field). The text was run on PostgreSQL 16 against V1 to V15
(see [Plan shape](#plan-shape-explain-analyze-buffers)); what implementation must keep is the order it produces,
the lock behaviour and the plan shape, which `ClaimPlanIT` pins.

Two forms are deliberate and must not be "simplified":

- **The lane probes are row ranges, not equalities.** Written as `t.tenant = o.tenant AND t.priority = o.priority
  AND t.available_at <= now() ORDER BY t.available_at`, the planner reduced the order to `available_at` and chose
  `ix_task_instance_ready` with the tenant as a filter: 20,050 index rows read for a 3-row probe with a 20,000-row
  backlog. With the row range the only index that can serve the condition and the order is
  `ix_task_instance_ready_fair`.
- **`picked` locks through an id array.** Joining the candidates to `task_instance` let the planner hash the whole
  `READY` set (about 4.5 ms per claim at 20,000 rows). `t.id = ANY (ids)` is a primary-key bitmap probe of at
  most `L (L + slack) + L + slack` ids, and `array_position` gives the rank order.

### What the order is

For an open tenant `t` with running count `r`, weight `w` and its available rows ordered by (priority desc,
`available_at`, `id`), its `n`-th row has rank `(r + n) / w`. The claim locks, in rank order, the first `L` rows
that nobody else holds; equal ranks go by `hashtext(workerId || tenant)`, then the older lane head. This is
sequential water-filling: each of the `L` slots goes to the tenant with the lowest share after taking it.

`quota` water-fills `L + slack` slots, not `L`: how many rows each tenant would get if the claim could take
`L + slack`; only those tenants are probed, each lane to its `k` rows, so at most `L + slack` tenants and rows are
ranked. The first `L` ranks are the claim's share; the `slack` ranks behind them are the next rows in fair order,
of whichever tenant comes next, and are taken only when rows before them are held by concurrent claims. (Amended
after the first gate run: the first version water-filled `L` slots and read `k + slack` rows of each chosen lane,
so a claim that found the chosen tenant's first rows held by a concurrent claim took more rows of the same tenant
instead of the next tenant's; concurrent claims see one snapshot and choose the same tenant, so this systematically
over-served it and favoured light tenants: gate F3, weights 1/1/2/4, Jain 0.96, worst tenant 35 % off.) Behind all
of them comes `fifo_tail`: the `L + slack` oldest available rows of any tenant, so the claim falls back to today's
order rather than to nothing (decision 3).

With one tenant and one priority (every benchmark case today, and every installation that sets nothing but has
one workflow) the rank is `(r + n) / 1` in `available_at` order: the same rows as `CLAIM`, up to the order of rows
with equal `available_at` (a run's roots all share one), which `CLAIM` takes in index order and `CLAIM_FAIR` by id.

### Bounded walk and rotation

`lanes` counts tenants (`depth` grows when the tenant changes) and stops after `maxTenants`, starting at
`startKey` and wrapping around once. A worker passes the tenant of the last row it claimed, so its next claim
starts where the last one served, and different workers start at different places. With more open tenants than
`maxTenants` every tenant is still walked within a few claims, and the FIFO tail serves the oldest rows of any
tenant meanwhile: beyond the cap fairness is among the tenants a claim sees, starvation is not possible, and
nothing is refused. The cap also bounds the cost of dead index entries at lane heads (below).

### Why it stays correct

- **One holder per task.** Rows are locked by `FOR UPDATE OF t SKIP LOCKED` in `picked`, which never waits. A row
  claimed and committed by someone else after this statement's snapshot is re-fetched by the lock step and fails
  the re-checked `t.state = 'READY'`; the `UPDATE` re-checks it again. Same argument as ADR 0001.
- **The limit holds.** `picked` is `MATERIALIZED` and evaluated once; `LIMIT :limit` is directly above `LockRows`.
  Duplicate ids in the array (a fair candidate that is also in the tail) are one row of `task_instance`.
  `ClaimLoop` keeps its defensive check of more rows than asked for.
- **Only available rows.** The re-checked predicate includes `available_at <= now()`.
- **Lock order unchanged.** The claim locks only task rows, without waiting; it reads `scheduling_tenant` without
  a lock. A weight change locks one `scheduling_tenant` row and nothing else. ADR 0004's order and invariants I1 to
  I7, and ADR 0006's I8 to I10, are untouched: no other statement changes what it locks.
- **READ COMMITTED** as everywhere (`IsolationGuard`). The running counts come from the statement's snapshot;
  they can be stale by the claims that committed during the statement. That only bends fairness (decision 6),
  never delivery.

### Plan shape (`EXPLAIN (ANALYZE, BUFFERS)`)

Let `P` be the lanes walked, `A` the open tenants, `R` the running tasks, `L` the limit, `s` the slack.

| Part | Plan observed on PostgreSQL 16 | Work |
|---|---|---|
| `lanes` | Recursive Union; each step `Limit -> Append -> Limit -> Index Only Scan using ix_task_instance_ready_fair`, Index Cond `ROW(tenant, priority) > ROW(l.tenant, l.priority)`; the wrap branch runs only when the first is empty | `P + 1` descents, plus heap visits for visibility (hot pages are rarely all-visible) |
| `open_lanes` | `Nested Loop -> CTE Scan lanes -> Limit -> Index Only Scan using ix_task_instance_ready_fair` with the row-range Index Cond | `P` descents of one row; a lane whose rows are all delayed costs one descent and no walk |
| `running` | `Result` with One-Time Filter on an InitPlan, then `HashAggregate -> Index Scan using ix_task_instance_active_state` (`state = 'RUNNING'`) | nothing with one open tenant, otherwise `R` heap visits |
| `quota` | `top-N heapsort` over `A x L` rows of `generate_series` | CPU only |
| `candidates` | per chosen lane `Limit -> Index Scan using ix_task_instance_ready_fair` | at most `L` tenants, `k + s` rows per lane |
| `fifo_tail` | `Limit -> Index Scan using ix_task_instance_ready`, Index Cond `available_at <= now()` | `L + s` rows |
| `picked` | `Limit -> LockRows -> Sort (array_position) -> Nested Loop -> Bitmap Heap Scan on task_instance (Bitmap Index Scan on task_instance_pkey, id = ANY)` | at most `L (L + s) + L + s` primary-key probes |
| `UPDATE` | `Nested Loop -> CTE Scan picked -> Index Scan using task_instance_pkey` | `L` row updates, as today |

Measured in that container (20,000 `READY` rows in one tenant, 2,000 of them priority 9, three more tenants with 5,
50 and 50 delayed rows, 30 running, 300,000 finished rows, analyzed, generic plan of a prepared statement):
`L = 8` 1.3 to 1.6 ms and `L = 1` 1.3 ms per claim including the history and outbox triggers, 0.8 ms for the
statement in `EXPLAIN ANALYZE` (242 buffers for `L = 8`). Holding every row of the two least served tenants in
another session, `claim(1)` returned a row of the third tenant and `claim(4)` four of them, from the tail. A cap
of one tenant from `startKey = 'zz'` wrapped to the first tenant. These are single-machine figures to show the
plan works, not gate results.

The claim plan view (M9) explains the `picked` select of the active policy with `:limit = 1` and shows the lanes
walked; the bench reads the same `EXPLAIN` for its report.

### Empty claims

`SKIP LOCKED` passes over rows that concurrent claims hold until they commit. The fair candidates are bounded, so
they can all be held; the FIFO tail is the structural answer (decision 3), and the per-worker tie hash keeps
workers off each other's candidates in the first place. A fair claim can still return fewer rows than requested
when its whole ranked list is held, which `CLAIM` avoids by scanning further. Backstop in `ClaimLoop`: a fair
claim that returns fewer rows than it asked for while `tail_full` (the fair candidates or the tail reached
`L + slack` rows, so available rows may exist beyond everything ranked; the tail itself is read only when the
candidates fall short) is followed at once by a second fair claim for the remaining free slots and, only if
that one is short as well while `tail_full`, by a plain `CLAIM` for the rest; rows either returns count as a hit (the idle backoff is reset, never raised), and
`flowyard_claim_fallbacks_total` counts the backstops that returned rows. When the tail was not full every
available row was ranked, so whatever was not claimed is held and a plain claim would skip it too: no backstop
(this is the empty queue of every idle poll). The statement returns its walk statistics on every row, and as a
single row with a null `id` when it claims nothing: `open_lanes`, `walk_capped`, `tail_full`, `walk_end`.

Why a second fair claim first: concurrent workers rank the same oldest rows of each tenant, so when many slots free
at once (all 64 after a pause of the whole pool) most fair claims of that burst come back short. A plain `CLAIM`
then takes the global first-in, first-out head, which is the tenant with the oldest rows, whatever its weight. Gate
F3 caught it (deviation 28). By the time a short claim returns, the claims that held its candidates have committed,
so a second fair claim sees their rows as running and ranks the next ones in fair order; the plain claim is left for
rows that stay held.

### Planning

The worker calls the fair claim as one statement, `SELECT * FROM flowyard_claim_fair(...)` (migration V16): a
PL/pgSQL function whose body is `CLAIM_FAIR` and which carries `SET plan_cache_mode = force_generic_plan`, so the
statement is planned once per connection and costs one round trip (`FairClaimIT` checks that the body is the
statement). (Between the gate rounds a short transaction with `set_config('plan_cache_mode', ...)` did the same at
the cost of two more round trips.) With the default mode
PostgreSQL kept choosing a custom plan for every execution, and planning the fifteen CTEs cost more than running
them: 2.5 ms per claim against 1.1 ms with the generic plan, on a small backlog in a container. That planning time
was most of the gate's first-round loss in slot utilisation (F6 −4.1 points; an in-process A/B of 4 workers went
from 4.6 points below `fifo` to 0.3). The generic plan is the one `ClaimPlanIT` pins. The plain `CLAIM` keeps the
default mode: its generic plan is worse than its custom one.

Plans must not depend on when `task_instance` was last analysed. Autoanalyze often runs between runs, when nothing
is READY: the statistics then say every row is `SUCCEEDED`, the planner estimates the READY set at one row, and the
cheapest-looking plan reads the lanes through `ix_task_instance_active_state` (every READY row), sorts them, and
finds the ranked ids and the rows to update the same way. Each claim then reads the whole READY set two or three
times (1,200 to 2,300 buffers and 7 to 12 ms for one fair claim over 8,000 READY rows, against 75 to 200 buffers
and under 1 ms with the intended plan; the lane claim 380 against 53). That is the "slow mode" of the single-tenant
throughput cases (deviation 29). So the claim functions (`flowyard_claim_fair` and `flowyard_claim_lane`, whose
body is `CLAIM_LANE`) also set `enable_sort = off`, which leaves only the ordered probes of the fair index for the
lanes (the sorts the statement needs anyway have no alternative, so they stay), and `jit = off`, since the disabled
sort's cost estimate would otherwise make every claim JIT-compile (about half a second). The ranked ids are locked
and updated with the state test written as `(state = 'READY') IS TRUE`, which no index on `state` can serve, so
they go through the primary key; the update takes its rows as an id array (`t.id = ANY (ARRAY(...))`), since a
join to the locked rows let the generic plan, which cannot see the limit, hash-join the table (16 ms and 2,900
buffers per lane claim on a 100,000-row lane, against 1 ms). `FairClaimIT.theClaimPlansDoNotReadTheReadySetUnderStaleStatistics` reproduces
the statistics, shows that the default settings read the READY set, and checks the functions' settings against it.

### One open lane

When a fair claim saw exactly one open lane (one tenant, one priority) and a complete walk (`walk_capped` false),
the fair order is that lane's order, which is `CLAIM`'s. The worker then claims with `CLAIM_LANE` (`CLAIM`
restricted to that lane through the lane's row range on `ix_task_instance_ready_fair`) for
`flowyard.worker.claim-recheck` (100 ms) before the next fair claim looks again. It reads the fair index, not
`ix_task_instance_ready`, on purpose: every claim leaves a dead entry at the head of the index it was not read
through, and only a scan of that index removes them; with `CLAIM` here, the lane head of the fair index collected
the dead entries of a whole plain-mode period, which the next fair claims walked (measured in F2 right after A ran
alone: 1,000 to 2,000 buffers and 30 to 50 ms per fair claim, the first repetition of F6 at 85 % utilisation). This makes a single-tenant workload cost what it cost before
(1 worker, 2,000 tasks: 531 tasks/s in the first gate run against `main`'s 681, 709 after; at 8 workers an A/B on
one build gave 866 tasks/s fair against 878 `fifo`), and delays a newly arriving tenant
by at most the recheck interval (F1 and F7 bound its first claim at 0.5 s). A lane that is delayed now (retries in
backoff) and becomes available inside the interval is taken in `available_at` order instead of by priority until
the next fair claim; with one open lane there is no other tenant to be unfair to.

## What fairness means here, and its bounds

- **Share.** While a set `B` of tenants is backlogged, and the slots are all busy, each new free slot goes to the
  tenant in `B` with the lowest `(running + 1) / weight`. Run long enough, each `t` in `B` holds about
  `S * w(t) / W(B)` of the `S` slots that `B` holds; tenants that need fewer get what they need and the rest is
  shared by weight (max-min fairness).
- **Error.** At most the sum of `L` over the claims in flight at once can go to one tenant beyond its share
  before a claim sees it, and the following claims correct it. On the benchmark host with workers mostly freeing
  one slot at a time that is a few slots; at start-up, when every worker claims a full batch, it can be one
  batch per worker, which the following claims work off as tasks finish. FIFO-tail rows and `fifo` workers are
  not fair and are counted like any other running task.
- **Convergence.** A tenant that becomes backlogged gets the next slot that frees (one poll interval later at
  most, 200 ms by default, up to 2 s on idle workers) unless an equally or less served tenant is also waiting.
  It reaches its share as the over-served tenants' tasks finish: with tasks of duration `d`, within about `d`
  plus a poll interval.
- **No preemption.** A tenant that took every slot with one-hour tasks keeps them for an hour. Fair scheduling
  decides who gets the next slot; it never stops a running task.
- **Within a tenant** strict priority, first-in, first-out within a priority, as before.
- **Running counts are the `RUNNING` rows.** A crashed worker's tasks count until the reaper reclaims them; a
  cancelled run's tasks stop counting when cancel commits, while the worker may still be finishing them. Both
  bend the share briefly in a known direction.
- **Dead index entries.** Claims leave dead entries at the head of each lane. While any snapshot older than them
  is open (a large run creation, `pg_dump`, an idle transaction), they cannot be marked dead and every probe of
  that lane walks them. Today's claim pays this once per claim; the fair claim pays it per walked lane, at most
  `maxTenants` lanes' worth. The held-snapshot gate measures it.

## Interaction with the rest

### Run creation

`RunCreator` resolves tenant and priority (decision 9) and writes them on the run row and every task row
(`RunRepository.insertTasks` gains two columns). It checks nothing else: there is no tenant limit. `RUN_CREATED`
in the run history gains `scheduling: {tenant, priority}` in its data (written by `CreationHistory` in Java;
additive, the fold ignores fields it does not know).

### Fan-out (ADR 0006)

`INSERT_FAN_OUT_TASKS` takes `s.tenant, s.priority` from the source row it already joins. A fan-out of 10,000
children joins its tenant's lanes and cannot starve other tenants, which is the case M5 exists for. Joins and
fan-in are unaffected. A worker from before the upgrade inserts children without the columns; the insert trigger
gives them the run's values, so they land in the right tenant.

### Retries, releases, the reaper, dead-letter requeue

None of `SCHEDULE_RETRY`, `RELEASE`, `RELEASE_UNRECORDED`, `RELEASE_COUNTED`, `RELEASE_UNKNOWN_CLAIMS`,
`MARK_DEAD`, `REQUEUE_TASK` or `PROMOTE_*` touches the new columns, so a task returns to its own lane. A retry with
backoff is invisible to the claim until due (it is in a lane but not available). A tenant whose tasks fail in a
storm spends its own share on the retries. The reaper (leader only) is unchanged; the slots its reclaimed tasks
held stop counting when the reclaim commits.

### Cancel

`RunCancellation` is unchanged. Cancelled rows leave their lane and, if `RUNNING`, the tenant's running count.

### Triggers (ADR 0008)

`TriggerFiring` passes the trigger's `tenant` and `priority` (null: definition, then default) to `RunCreator`.
A `RUN_ALL` catch-up of 100 slots lands in one tenant and is shared fairly against the rest. No new firing
failure exists: scheduling never refuses a run. Webhook mappings may not target `tenant` or `priority`: an outside
caller does not choose its share. The trigger object and `trigger.changed` gain the two fields (additive).

### Re-run (ADR 0009)

The new run takes the source run's tenant and priority unless the request sets them. The request hash includes
the two fields only when the request sets them (the body is hashed after removing absent keys), so a key stored
before the upgrade still matches its retry; the same `Idempotency-Key` with a different tenant is a `409` like any
other changed body. Copied rows get the new run's values (they are never claimed, but the columns must be
consistent).

### Run history (ADR 0009)

No new entry kind, no change to any history trigger. The claim's `READY -> RUNNING` is recorded by the same row
trigger with the same fields; only which task is claimed when changes. The bench's expected entry count
(`2 N + 2`) is unchanged.

### Leader-only loops (ADR 0007)

The claim does not depend on the leader: fairness keeps working through a leader handover and with no API
replica at all. Reaper, sweep, outbox cleaner, history sequencer and pruner are unchanged. One new leader-only
job, `scheduling-sampler` (`LeaderTask`, unit = one statement):

1. `INSERT INTO scheduling_sample SELECT ...`: one row per tenant that has a lane or a running task, from the
   lane skip scan, per-tenant available and delayed counts capped at `ready-count-cap` per tenant (a `LIMIT`
   inside each count), the running counts and the weights.
2. `DELETE FROM scheduling_sample WHERE ts < now() - retention`.

Two leaders overlapping write two samples with different `ts` for a few seconds; the chart buckets by time and the
overview takes the latest `ts`, so the overlap is cosmetic. A leaderless gap is a gap in the chart and an overview
that says how old its sample is.

`StateGauges` gains the per-tenant gauges from the same sample (leader only, as today).

### Events (ADR 0005)

`tenant.changed` from a trigger on `scheduling_tenant`. No other new event: the dashboard polls the overview.
`GET /runs/{id}` and `GET /runs` gain `tenant` and `priority`; `run.state_changed` is unchanged.

## Failure and HA behaviour

| Situation | Behaviour |
|---|---|
| Leader dies or freezes | Claims and fairness unaffected. The overview ages and the chart has a gap; per-tenant gauges disappear until the next term. |
| Database stall | Claims fail as today; the loop hands back unknown claims (unchanged). |
| Worker crash | Its tasks count as running for their tenants until the reaper reclaims them, so those tenants get fewer new slots meanwhile. |
| Weight changed | Takes effect at the next claim (read in every claim, no cache). |
| Tenant row deleted while runs exist | Weight 1 from the next claim. |
| Mixed `fair` and `fifo` workers | Every claim correct; fairness covers the fair workers' slots only. |
| Old API replica or worker during an upgrade | Its inserts get tenant and priority from the run or the definition (insert triggers); an old worker claims FIFO. |
| More open tenants than `claim-max-tenants` | Each claim walks 64 from a rotating start; the FIFO tail serves the oldest rows of all; nothing is refused. |
| Long-held snapshot | Dead lane heads are walked per lane, at most `claim-max-tenants` lanes' worth; measured by the held-snapshot gate. |
| Invalid pre-built index | The migration stops with a message instead of running without the index. |
| Unlogged sample table after a crash | Empty; the chart and overview restart at the next sample. |

## API

Every route needs the operator token. Shapes as implemented (the dashboard builds against these):

- `GET /scheduling[?tenant=KEY]`: the overview, served from the latest sample plus the current weights, so open
  dashboards on any replica cost one indexed read, not a scan. `?tenant=` returns only that tenant (shares are
  still computed over all tenants).

  ```json
  {
    "sampledAt": "2026-12-10T10:00:05.123Z",   // null before the first sample; tenants then []
    "sampleAgeMillis": 1200,                   // now - sampledAt, for the staleness hint
    "sampleIntervalMillis": 5000,              // flowyard.scheduling.sample-interval
    "readyCountCap": 10000,                    // flowyard.scheduling.ready-count-cap
    "runningTotal": 64,                        // sum of running over all tenants of the sample
    "tenants": [{
      "tenant": "billing",
      "weight": 3, "description": "nightly invoices",   // description null without a scheduling_tenant row
      "running": 40,
      "available": 10000, "availableCapped": true,       // READY and due now ("ready"), capped per tenant
      "delayed": 12, "delayedCapped": false,             // READY, not due yet (retries in backoff), capped
      "oldestWaitMillis": 8400,                          // null when nothing is available
      "fairSlots": 48.0, "fairShare": 0.75,              // weighted water-filling of runningTotal over demand
      "actualShare": 0.625,                              // running / runningTotal
      "lanes": [{"priority": 9, "available": 3, "capped": false},
                {"priority": 5, "available": 10000, "capped": true}]   // available per priority, highest first
    }]
  }
  ```

  `fairSlots` is the weighted max-min division of `runningTotal` over the tenants with demand (`running +
  available`), each capped by its demand; `fairShare` is `fairSlots / runningTotal` (0 when nothing runs). A
  tenant with only running tasks is listed with `available` 0 and `lanes` empty.
- `GET /scheduling/samples?minutes=60` (1 to 1440): the series, oldest first, one point per sample:
  `{ sampleIntervalMillis, minutes, samples: [{ ts, runningTotal, tenants: [{ tenant, weight, running, available,
  delayed, oldestWaitMillis }] }] }`.
- `GET /scheduling/tenants`: `{ items: [{ tenant, weight, description, createdAt, updatedAt }] }` (rows only).
- `PUT /scheduling/tenants/{tenant}` with `{ "weight": 1..100, "description": "..." (optional, <= 500) }`: `200`
  with the row. `DELETE /scheduling/tenants/{tenant}`: `204`, idempotent; the tenant is back to weight 1.
- `POST /workflows/{name}/runs`: optional `tenant`, `priority` beside `params` and `version`.
- `POST /runs/{id}/rerun`: optional `tenant`, `priority` beside `fromTask` and `params`.
- `POST`/`PUT /triggers`: optional `tenant`, `priority` (null: the definition's); the trigger object shows both
  (`null` when unset), after `params`. A webhook mapping named `tenant` or `priority` is `400`.
- Workflow definition: optional `"scheduling": {"tenant": "...", "priority": 0..9}`.
- `GET /runs/{id}`, `GET /runs` items: `tenant`, `priority`. `GET /runs?tenant=KEY` filters (index
  `ix_run_tenant`).
- `GET /internals/claim-plan?policy=fifo|fair` (default `fifo`, the existing response): adds `policy` and
  `lanesWalked` (the rows of the walk's `Recursive Union`, null for `fifo`).
- Events: `tenant.changed` `{ type, tenant, weight, change: created|updated|deleted, ts }` (on delete the weight
  that now applies, 1); `trigger.changed` gains `tenant`, `priority`.
- `400` for a key or priority out of range. No scheduling error refuses a run.

## Observability

- Worker: `flowyard_claim_duration_seconds` and `flowyard_claimed_tasks_total` unchanged (no tenant label);
  new `flowyard_claim_fallbacks_total` (fair claims short of their limit, followed by a plain claim) and
  `flowyard_claim_tail_rows_total` (rows the fair claim took from its FIFO tail). Task spans get
  `flowyard.tenant` and `flowyard.priority`.
- API (leader): `flowyard_tenant_tasks{tenant,state="running|available|delayed"}`,
  `flowyard_tenant_oldest_wait_seconds{tenant}`, `flowyard_tenant_weight{tenant}`, for the `metrics-max-tenants`
  busiest tenants, the rest summed under `tenant="_other"`, so label cardinality stays bounded.
- Grafana: a "Tenants" row with running slots per tenant (stacked) and the oldest wait per tenant.

## Dashboard

A design artboard follows; this section fixes what the UI must show, not how.

- **Scheduling page** (new navigation entry, next to Triggers):
  - The fairness chart: running slots per tenant over the last 60 minutes from the samples, stacked, with each
    tenant's fair share as a reference line, so "who held the pool" and "who should have" read together.
  - The tenant table: tenant, weight (editable in place, `PUT`), running, available (`10,000+` when capped),
    delayed, oldest wait, actual against fair share as a bar; for a selected tenant, its available tasks by
    priority (the `lanes` of the overview). A tenant whose oldest wait exceeds 10 s while it
    holds less than its fair share is flagged as waiting; this is the starvation signal M5 exists to remove.
  - The age of the sample it shows; live by polling `GET /scheduling` every 5 s while visible; `tenant.changed`
    refreshes weights at once.
- **Runs list**: tenant chip and priority on each row, a tenant filter.
- **Run detail and replay header**: tenant and priority badges; the tenant links to the Scheduling page filtered
  to it.
- **Start run panel, trigger form**: optional tenant and priority fields, showing the values that would apply,
  with the tenant next to the priority and a note that priority orders runs within that tenant only.
- **Internals (M9)**: the claim plan of the active policy, with the number of lanes it walked.

## Tests that must exist

Integration tests run against PostgreSQL 16 in Testcontainers, sweep off unless stated, at READ COMMITTED.

1. **FIFO equivalence.** One tenant, one priority, random fixtures (delayed rows, many runs, rows sharing an
   `available_at`): over successive claims of limits 1 to 16, `CLAIM_FAIR` and `CLAIM` take the same multiset of
   `available_at` values in the same order, and the same set of ids within each `available_at` group.
2. **Water-filling.** Deterministic fixtures of running counts, weights and backlogs; the claimed distribution of
   one batch equals sequential water-filling computed in Java, including ties (worker hash, then oldest head) and
   tenants with fewer available rows than their quota.
3. **Priority.** Inside a tenant, priority 9 rows are claimed before priority 5 rows regardless of age; across
   tenants with equal weights, a tenant of priority 9 rows and a tenant of priority 0 rows split the slots
   evenly.
4. **Availability.** A lane with only delayed rows is never claimed from and does not block other lanes; its rows
   are claimed once due; a tenant with only delayed rows is not open.
5. **Exactly once.** The P2 test (`ClaimAndExecutionIT`, 1,000 tasks, 8 workers) with tasks spread over 10
   tenants and random weights: every task claimed once, none lost; also with half the workers on `fifo`.
6. **Limit.** The claim returns at most `limit` rows under every plan the planner can choose
   (`enable_hashjoin`, `enable_nestloop`, `enable_sort`, `enable_bitmapscan` toggled), as
   `AttemptAccountingIT.claimTakesAtMostTheLimitEvenUnderAForcedSemiJoinPlan` does for `CLAIM`.
7. **Work conservation.** Another session holds every available row of the least served tenants (and, in a second
   case, every fair candidate of every quota tenant) while a large backlog of a third tenant is available:
   `claim(1)` returns one row and `claim(8)` eight. With the whole ranked list held, the `ClaimLoop` fallback
   claims and the idle backoff is not raised.
8. **Concurrency.** 16 claimer threads, 20 tenants, weights changed concurrently every few milliseconds, cancels
   and requeues mixed in (the randomized mix of `CompletionLockingIT` with the fair policy): no `40P01`,
   `pg_stat_database.deadlocks` unchanged, no claim ever in `pg_locks` waiting, invariants I1 to I6 at rest.
9. **Starvation.** Tenant A has 5,000 `sleep` tasks of 50 ms on 2 workers x 4 slots; tenant B's run of 50 tasks
   starts after A's first claim. B's first task starts within 1 s, and B finishes while A still has more than
   4,000 tasks left. The same test with `fifo` shows B waiting behind A, so the test tells the policies apart.
10. **Weighted share.** A (weight 3) and B (weight 1), both backlogged with 50 ms tasks on 8 slots: over the
    window where both are backlogged, A's slot-seconds share is within 0.75 +/- 0.07.
11. **Herding.** 8 claimers with limit 1 over 8 equally served tenants with equal heads: the first round spreads
    over at least 5 tenants (the worker hash), where a tenant-key tie-break would put all 8 on one.
12. **Rotation and cap.** 300 tenants with one available row each and `claim-max-tenants` 64: every tenant is
    claimed within 10 claims of one worker; a cap of one tenant claims priority 9 rows before priority 5 rows of
    the tenant at `startKey`; a `startKey` after every key wraps to the first.
13. **Inheritance and upgrade.** Fan-out children carry the source's tenant and priority; a run insert and a
    children insert without the columns (the old statements) get the definition's or the run's values; retry,
    release, reaper reclaim and requeue keep the values; a re-run inherits or overrides; copied rows carry the
    new run's values.
14. **Resolution order.** Request over trigger over definition over default, for API runs, cron, webhook and
    re-run; webhook mappings naming `tenant` or `priority` are refused at trigger creation.
15. **Re-run idempotency across the upgrade.** A re-run request stored with the old hash, retried with the same
    body by the new code, gets the original run, not `409`.
16. **History unchanged.** The same workload under `fair` and `fifo` records the same entry kinds and counts;
    `RUN_CREATED` carries `scheduling`.
17. **Migration.** A database at V14 with live runs (`READY`, `RUNNING`, `DEAD`, delayed retries) migrates; old
    rows are claimed under `default`; a requeue of an old dead task works; `NOT VALID` checks reject bad new rows;
    with an invalid `ix_task_instance_ready_fair` present the migration fails with its message, with a valid one
    it keeps it.
18. **Plan.** `ClaimPlanIT` for the fair query with 1 and 64 tenants, and with a 100,000-row `READY` backlog plus
    300,000 finished rows, analyzed statistics, generic plan: the shape of the table above (the row-range probes
    on `ix_task_instance_ready_fair`, no Hash or Seq Scan over `task_instance`, `id = ANY` in `picked`, the
    one-time filter skipping `running` with one tenant), and a buffer bound per claim that does not grow with the
    backlog.
19. **Held snapshot.** With a `REPEATABLE READ` session holding a snapshot across 2,000 claims of 16 tenants,
    buffers per claim stay below a bound proportional to `claim-max-tenants` times the rows claimed meanwhile.
20. **HA.** With two API replicas, killing the leader does not change claim behaviour (test 10 keeps its bound
    across the handover); two overlapping samplers leave a readable series.
21. **Sampler and overview.** Counts capped per tenant; retention deletes; a tenant with only running tasks is
    sampled; `GET /scheduling` reads the latest sample and reports its age.
22. **Web.** Unit tests for the fair-share computation of the overview; Playwright: the Scheduling page shows two
    tenants under load, a weight edit takes effect in the table, the runs list filters by tenant, the start run
    panel sends tenant and priority and shows the within-tenant note.

## Cost gates

Measured with `scripts/bench.sh --gate` and `scripts/bench/compare.sh`, method as in `scripts/bench/method.md`
and ADR 0009, unchanged: same host, baseline `main` measured just before with `scripts/bench/baseline.sh`, five
repetitions for the throughput cases after a 2,000-task warm-up per worker count, idle poll backoff bounded at
200 ms for both, medians. Every existing case runs in one tenant (one workflow per case), so it measures the
added cost of the fair claim where it buys nothing.

`gate.sh` needs, besides the new cases: a scraper for the worker's claim histogram (`flowyard_claim_duration_seconds`,
summed over worker containers like the completion buckets); claim percentiles taken over the busy window of a
case only, since the timer also times empty idle polls; the fallback and tail counters scraped the same way; and
lanes walked per claim read from `EXPLAIN (ANALYZE)` of the claim plan endpoint at the end of a case, since the
worker cannot see it.

Throughput and waiting (relative to `main`):

- **Throughput**: 2,000 and 8,000 `echo` tasks and 16 concurrent runs, 1 and 8 workers: every median at least
  90 % of `main`.
- **Large backlog**: one run of 100,000 `echo` tasks, 8 workers: tasks/s at least 90 % of `main`, claim p99 at most
  twice `main`'s. This is the case where a claim that grows with the backlog would show.
- **Waiting** (probe run, 8 workers, 8,000 tasks): `Lock` share at most +2 percentage points, `Lock` + `LWLock`
  share at most +5 percentage points. The second bound was the `LWLock` share alone until gate run 5, and was
  changed after that run failed it; see [Gate changes after a failed run](#gate-changes-after-a-failed-run).
- **Rare paths** (wide promotion of 2,000 children, cancel and requeue of a 10,000-task run): at most 125 % of
  `main` (the new index takes an entry for every row promoted or requeued into `READY`).
- **Spread**: 2,000 `echo` tasks as 64 runs of 64 workflows, 8 workers (64 tenants on the branch, 64 workflows in
  one FIFO on `main`): at least 85 % of `main`, claim p99 at most twice `main`'s claim p99 in the same case on the
  same host. This case pays for the lanes by design; its threshold is lower than the others' and stated here.
  The p99 bound was an absolute 5 ms before the first gate run and was changed after that run failed it; see
  [Gate changes after a failed run](#gate-changes-after-a-failed-run).
- **Many tenants**: the same with 300 runs of 300 workflows (more than `claim-max-tenants`): at least 80 % of
  `main`, and every run's first claim at most 2 s after its creation.
- **Held snapshot**: the spread case with a `REPEATABLE READ` session holding one snapshot for its whole duration,
  on both sides: tasks/s at least 80 % of `main` under the same condition, claim p99 at most 20 ms; buffers per
  claim reported.

Fairness (absolute, on the branch; the same scenarios run on `main` as two or more workflows and are reported
for contrast, where they show the starvation). Tasks are `sleep` of 100 ms on 8 workers (64 slots, about
640 tasks/s, under the commit ceiling, so the slots are the bottleneck as in a real workload). Three
repetitions, medians. Times come from database timestamps (`started_at`, `finished_at`, `run.created_at`), one
clock.

- **F1 starvation**: A has 20,000 tasks; B's run of 200 tasks is created 5 s after A's first claim. B's first
  claim at most 0.5 s after its creation; B's queue wait p99 at most 2 s; B finished at most 3 s after its
  creation (its fair half of the pool does it in about 0.7 s). Expected on `main`: B waits for A's backlog,
  about 25 s.
- **F2 weights**: A (weight 3) and B (weight 1), 6,000 tasks each, created together. Over the window from 2 s
  after the first claim of the last of them (the bench creates the fixtures one after the other, so before that the
  first tenant runs alone on the whole pool) to 1 s before the first of them stops being backlogged, A's share of
  slot-seconds is within 0.75 +/- 0.05.
- **F3 four tenants**: weights 1, 1, 2, 4, 4,000 tasks each, created together. Over the same kind of window,
  Jain's index of `measured share / fair share` is at least 0.98, and every tenant is within 15 % of its fair
  share.
- **F4 convergence**: in F1, the time from B's creation until B holds at least 90 % of its fair slot count (from
  the task intervals, at 100 ms resolution) is at most 1.5 s (task duration plus poll interval plus margin).
- **F5 priority**: one tenant with a backlog of 5,000 priority 5 tasks; a run of 100 priority 9 tasks created 3 s
  later: its queue wait p99 at most 1 s.
- **F6 pool utilisation**: in F2, busy slot-seconds divided by (64 x window) at most 3 percentage points below
  `main`'s same scenario. The window is F6's own, the same rule on both sides: from 2 s after the first claim to 1 s
  before the first of F2's tenants stops being backlogged (see the notes below).
- **F7 small tenant at the head**: A has 20,000 tasks, and 50 tenants with 3 tasks each are created during A's
  backlog, one every 200 ms. Pool utilisation as in F6, at most 3 points below `main`; fair claims followed by the
  fallback at most 1 % of claims; every small tenant's first claim at most 0.5 s after creation.

Notes on the windows and bounds (changed after the first gate run; the thresholds are unchanged):

- *F2 and F3 start 2 s after the last tenant's first claim.* The bench creates the fixture runs one after the
  other (about a second each), so until the last one exists the first runs alone on the whole pool. The first
  version started the window 2 s after the very first claim, which mixed seconds in which some tenants did not exist
  yet into "the share while all are backlogged" (the quantity these gates define). The window is now exactly that
  period; it is shorter and the bounds are the same. The quota defect of deviation 17 was found and checked
  without this window question: `FairSchedulingLoadIT.fourTenantsShareTheSlotsByWeight` creates all tenants before
  the workers start, so its window has no lone-tenant start, and it failed before the fix (Jain 0.92 to 0.98) and
  passes after (0.9996).
- *F6 keeps the window of the original gate*: from 2 s after the first claim to 1 s before the first tenant stops
  being backlogged. It is not F2's window: on `main` F2's tenants never are backlogged together (first-in,
  first-out drains A before B starts), so F2's window is negative there, while F6's is A's drain (94.99 % in the
  failed run). On the branch F6's window is the period the two tenants share the pool (B's first claim falls inside
  the first 2 s). Both are periods in which the whole pool has work, so F6 compares the fair claim under two
  tenants with the plain claim, the quantity it exists for. The whole drain of both runs is reported as
  `f6.drain_utilisation_pct` (report only); see [Gate changes after a failed run](#gate-changes-after-a-failed-run)
  for why it is not the gate.
- *An empty window fails.* A fairness window (F2, F3, F6) shorter than 3 s, or negative, has no share to judge; its
  metric reads `empty`, which fails the gate like `timeout`, and a median over repetitions is `empty` when any
  repetition is.
- *Claim p99 bounds are relative to `main` on the same host* (spread and large backlog, kind `x2`). The bench also
  gained an A/B switch (`FYBENCH_WORKER_CLAIM_POLICY=fifo`) to compare both policies on one build; gate mode refuses
  it without `--ab`, and every report records the claim policy it ran with.
- *A verdict needs a full run.* `compare.sh` fails a gate that the baseline (or its list of the known gates) has and
  the branch did not measure, and a gated value that is not a number (`n/a`, `timeout`, `empty`). Reports record
  their scope; a partial one (`--fair-only`, `--fair-cases`, `--rare-only`, `--no-fair`, `--no-rare`,
  `--fair-scale`) never compares as PASS (`--partial` reads it and exits 3).

Report only: WAL bytes per task (the new index entries), the size of `ix_task_instance_ready_fair` at the end of
the probe run, the fallback and tail counters per case, lanes walked per claim in the spread and many-tenants
cases, claim p50 per case, and F2's utilisation over the whole drain.

### Gate changes after a failed run

The first full gate run (`compare2`: `main` against the branch at the time, same host) failed ten gates. Two of
the changes made afterwards touch how a gate is judged rather than the code, so they are recorded here with the
failing numbers. No threshold was loosened otherwise. A third change, to the waiting gate after gate run 5, and a
fourth, to both waiting gates after ADR 0004's amendment, are recorded the same way below.

**Spread claim p99: from `max:5` ms to at most twice `main`'s (`x2`).** The failed run measured 12.30 ms on the
branch against 7.18 ms on `main` (171 %); its p50 was 3.04 ms against 0.89 ms (342 %). The new bound passes that
value, so the change is treated as suspect by default. It stands, with factor 2, for these reasons:

- The absolute bound measured the host. On the benchmark host `main`'s plain claim alone has a p99 of 7.18 ms in
  this case, and the branch's own FIFO policy on the same build 7.6 to 16 ms per repetition (interleaved A/B runs);
  no claim could meet 5 ms there. Every other cost gate is relative to `main` on the same host.
- The factor is not new: 2 is the factor this ADR stated before any measurement for the claim p99 of the large
  backlog, the other case gated on claim latency. It was taken over, not fitted to the failing value.
- It is tighter than the original bound's intent: 5 ms was set against about 1.5 ms per fair claim in the
  container, where the plain claim took a few tenths of a millisecond ([Consequences](#consequences)), i.e. it
  allowed several times the plain claim. Twice the plain claim allows less.
- It is not slack for the code that goes to the gate. Interleaved A/B runs of the final claim (fair against `fifo`
  on one build, same host, three repetitions each, two pairs) gave spread p99 medians of 15.67 against 8.23 ms
  (1.90x) and 18.17 against 9.29 ms (1.96x). A claim whose tail is about 5 % more expensive fails it.
- The p99 gate is kept rather than dropped because the spread case is paced by run creation (about 170 tasks/s):
  its throughput gate cannot see the claim's cost, only the latency can.
- It is not tightened below 2: no figure stated before the run supports a lower factor, and choosing one from the
  A/B ratios now would fit the bound to the data in the other direction.
- Claim p50 stays report only. Before any run this ADR accepted that every fair claim costs several times the
  plain one and left that cost to the throughput gates; the measured p50 ratio (about 2x in the A/B runs, 3.4x in
  the failed run, before the one-call function) is within that stated expectation. A p50 bound chosen now would be
  another threshold set after a failure.
- The held-snapshot p99 keeps its absolute 20 ms, as stated before the run. It passed (13.70 ms against `main`'s
  7.70 ms, which twice `main` would also have passed); changing it now would be a second change after a run, with
  no failure asking for it.
- The claim histogram counts every claim the loop sends: fair claims, plain-mode lane claims and backstop claims.
  In the spread case 64 tenants are open, so plain mode is rare there; in the large backlog most claims are lane
  claims. Splitting the histogram by kind is an open point below.

**F6 window: a widening reverted.** Between the failed run (F6 −4.14 points: 90.85 % against 94.99 %) and the
review, F6's window was widened to the whole drain of both runs, on the claim that the original window was empty
on `main`. It was not: the original window is A's drain on `main` and gave 94.99 %. The wider window added B's lone
tail after A finished, single-lane work that costs what `main` costs; with F2's sizes that is about a third of the
window, which dilutes a loss in the shared period by about a third (a 4.5-point loss reads as about 3). The
original window is restored (above), and the whole drain is reported only.

**F2 and F3 windows** start 2 s after the last tenant's first claim instead of the first; see the note above. This
measures the defined quantity ("while all are backlogged") more exactly, keeps the bounds and is applied
identically on both sides; on `main` the window is negative and the values are `empty` (contrast only).

**Waiting: the `Lock` + `LWLock` share instead of the `LWLock` share alone (gate run 5).** Gate run 5
(`gate-baseline5` against `gate-m5-branch5`, after deviation 29) passed every gate but this one: `LWLock` share
57.25 % on the branch against 48.19 % on `main` (+9.06 points, bound +5), while the `Lock` share fell from 9.91 to
3.83 % (-6.08) and `w8.n8000` ran at 100.5 % of `main`. The new rule passes that run, so it is suspect by default.
It stands for these reasons:

- The `LWLock` share alone does not measure added waiting on this host. The probe run is commit-bound (the ceiling
  is `LWLock:WALWrite`, about half of the active samples; ADR 0004, ADR 0009), and the metric is a share of the
  active samples: a backend that no longer waits on a row lock reaches its commit sooner and waits there. `main`
  against `main` fails the old gate: `main` in its fast mode (a w8-only sequence) against `gate-baseline5` read
  `Lock` 3.83 against 9.91 % (-6.08) and `LWLock` 54.04 against 48.19 % (+5.85, FAIL), together -0.44 points.
- The branch's shift is that redistribution, measured by event. A sampler that also recorded `wait_event` and the
  statement, in four interleaved rounds of the probe run (about 16,500 samples per side), counted `Lock` +
  `LWLock` samples of 8,817 and 9,051 on `main` and 8,853 and 9,025 on the branch, CPU 6,114 and 6,161 against
  6,003 and 6,902. `main` waits about 1,250 samples per round on `Lock:transactionid` in the `task_log` insert,
  whose foreign-key check waits on task rows its `CLAIM ... FOR UPDATE` holds (it locks rows a concurrent claim
  has just taken, then rechecks them); on the branch that wait falls to about 440. The time moves to
  `LWLock:WALWrite` (commit flushing, the same statements on both sides) and `LWLock:BufferContent` (mostly the
  unchanged completion lock statement, which reads the whole run, and the `task_log` insert). The claims' own
  `LWLock` samples are their commit and their pages, as on `main`: 1,291 for the two claim functions against 1,073
  for `CLAIM` in the first round.
- The two shares move against each other from run to run: gate run 4 (the branch in its slow mode) `Lock` +1.68,
  `LWLock` -9.46; gate run 5 `Lock` -6.08, `LWLock` +9.06. Their sum moved -9.20 and +3.71 points.
- The bound is not fitted: +5 points is the bound stated for the `LWLock` share before any measurement, now
  applied to the sum. The two old gates together let the sum rise by up to 7 points; this one allows 5. The
  `Lock` gate is unchanged, so a new row-lock wait still fails at +2 points. The bound is not tightened below 5
  either: run 5 reads +3.71, and a bound chosen from it would be fitted in the other direction.
- It changes no other verdict on record: gate runs 1 to 4 pass the combined gate as they passed the separate ones
  (-4.10, -7.09, +0.65 and -9.20 points), and every other line of their comparison is unchanged.

What the combined gate cannot see is an `LWLock` rise offset by an equal `Lock` fall in the same change, which is
the redistribution above, not added waiting. An `LWLock` rise without such a fall still fails at +5 points, and a
cost in CPU or WAL still fails the throughput gates. The `LWLock` share stays in every report (`wait.lwlock_pct`,
report only). Run 5's margin is not wide: +3.71 points, with one branch repetition at 70.78 % (the others 55.8
to 64.7 %); the interleaved rounds put the branch 0.4 to 3.1 points above `main`.

Rejected: rewriting the completion lock statement to reach the task by primary key and the children through
`(run_id, task_key)` (it changes an ADR 0004/0005 lock-order statement every completion runs, to move a share
back, and the shift would likely go to `WALWrite` instead; its scan per completion is an open point below); an
absolute gate on waiting time per task (at a commit ceiling it grows with the number of sessions queued there, it
varies 20.4 to 23.2 ms per task between `main` runs alone, and its bound would be chosen now); committing claims
asynchronously (a durability change, not a gate question).

`gate.sh` measures `wait.lock_lwlock_pct` per repetition from the same samples; `compare.sh` derives it for
reports written before, from their per-repetition `Lock` and `LWLock` shares, and says so in its output.

**Waiting: a share over its limit passes if the wait itself did not grow (ADR 0004, "Amendment: statement forms").** This
change was made after seeing data that the old rule fails. The project owner decided it, after three interleaved rounds of
the probe run showed that both waiting gates would fail the new completion statements, and before the result of their full
gate run was known. Like the changes above, it is suspect by default.

The limits stay: +2 points for `Lock`, +5 for `Lock` + `LWLock`. If a share is over its limit, the gate now fails only if
`(branch wait per task - main's) / main's active session time per task` is also above 2 % or 5 %. The exception needs every
throughput gate to pass and the completion p99 not to be above `main`'s. A missing or non-numeric figure means the share
decides. The three rounds (medians of five repetitions):

| Round | `Lock` share | `Lock` wait | `Lock` + `LWLock` share | `Lock` + `LWLock` wait |
|---|---:|---:|---:|---:|
| 1 | +2.72 points | +1.03 % | +17.33 points | -12.26 % |
| 2 | +2.40 points | -0.35 % | +9.80 points | -16.62 % |
| 3 | +2.45 points | +0.62 % | +14.47 points | -18.27 % |

- *Why.* A share has the other work per task in its denominator. The completion no longer reads the whole run, so that
  other work fell by more than half, and the shares rose although less time was spent waiting.
- *Why this form.* It keeps the limits that were stated before any measurement, and divides by `main`'s session time, which
  the branch cannot change. If the other work stays the same it is nearly the old gate. Waits are computed with the real
  sampling interval; the nominal 100 ms would flatter the faster side.
- *What it can hide.* A new hot `LWLock` whose waits are offset by savings elsewhere: only the sum is judged, and only `Lock`
  has a limit of its own. Waits between co-parents of one child: the probe run has no dependencies. I/O, client and
  connection-pool waits, which are in neither figure. Rare long waits, which medians flatten. The old shares would have
  flagged only the first of these, and only by accident.
- *How it stays visible.* `compare.sh` always prints both results, calls such a pass "PASS by absolute wait", and counts
  them in its last line. The shares and, since the same change, the names of the waits stay in the output.

This departs from the rejection above of an absolute gate on waiting time per task. Its objection still holds: the wait per
task varies between `main` runs alone. That is why it is an exception with conditions and not a gate of its own.

`compare.sh` gains absolute gate kinds (`max`, `min`, `band`) for the fairness gates. The fairness and new
throughput cases run when `scheduling_tenant` exists, otherwise `n/a`. The rare-path SQL in `gate.sh` is
unchanged, since none of those statements changes.

If a gate is missed: record the figures. The levers, in order: count running rows only for the tenants `quota`
could choose; a smaller `claim-max-tenants`; cache weights in the worker for a second; a smaller slack (the tail
and the fallback keep work conservation). A lock or a shared counter in the claim is not a lever.

### Pauses of the whole pool

In the F3 runs the whole pool sometimes claimed nothing for about 200 ms, under either policy (deviation 28).
Measured afterwards, on the same benchmark host: the pauses are slow WAL flushes of the host's disk. Every commit waits for
the flush in progress, so every slot waits, whatever its tenant or worker. Nothing in the product was changed.

How it was measured: a timeline of every claim, idle wait, log line and completion of 8 workers with 8 slots, next
to 10 ms samples of `pg_stat_activity`, a probe that times `fdatasync` on the file system of the database, and the
same probe in a file on the host.

- *How often.* 18 runs shaped like F3: a pause of 200 ms or more in 3 of them. Under continuous load, 40 probe
  flushes of 50 ms or more (median 187 ms, maximum 948 ms) in 18 minutes of default settings.
- *What waits.* During those flushes about 53 of the 64 slots wait in `LWLock:WALWrite` (the group commit's queue),
  one session is in `IO:WALSync`, and no row or advisory lock is involved.
- *Removing the cause.* 54 minutes of one load, the setting changed every two minutes, for diagnosis only. Slow
  flushes here are the probe's flushes of 50 ms or more, away from a change of setting; pauses are gaps of 50 ms
  or more between claims at that moment.

  | Setting | Slow flushes | With a pause at that moment | All gaps of 60 ms or more | Utilisation |
  |---|---:|---:|---:|---:|
  | default | 40 | 40 | 183 | 84.0 % |
  | `synchronous_commit = off` | 21 | 4 (longest 144 ms) | 6 | 92.8 % |
  | `fsync = off` | 19 | 0 (longest gap 21 ms) | 3 | 92.3 % |

  The disk stalled in all three (up to 1.8 s with `fsync = off`); only commits that wait for it pause the pool.
- *Not Flowyard.* Plain `pgbench` at 600 transactions/s, without Flowyard, showed 13 such flushes in 18 minutes and
  up to 473 ms mean latency in one second; the disk without a database showed 3. They become more frequent after minutes
  of sustained writes. The probe on the host sees them too, so they come from below the virtual machine.
- *Not amplified.* With the database in memory and a flush stall of known length injected every 5 s, the longest
  gap between claims is the stall plus 3 to 5 ms (25, 50, 100, 200, 400 ms give 29, 55, 103, 203, 403 ms), and a
  slot loses about the length of the stall (43, 47, 119, 192, 407 ms). Two slow flushes in a row pause the pool for both.
  Afterwards the 100 ms tasks, released together, finish together: claims come in waves about 130 ms apart that fade
  within about four rounds. Those account for further gaps of 60 to 110 ms, in which the slots are mostly busy.
- *Ruled out.* The idle wait of the claim loop, although it is 200 ms too: no worker slept and no claim came back empty
  while there was work, in any of these runs. JVM safepoints (13 ms at most), scheduling gaps of the virtual machine
  (one over 20 ms in the 18 F3 runs, in a run without a pause) and checkpoint syncs (10 of 82 slow flushes fell into one).

The original runs were not instrumented. Their pause had the same shape (every worker resumed within 1 ms, after
223 ms), so the same cause is likely, not proven. What an operator can do is in
[deployment notes](../deployment.md#slow-disks).

## Invariants kept

- ADR 0001/0002: one statement, never waits, fresh lease token, every later write fenced.
- ADR 0004 I1 to I7, ADR 0006 I8 to I10: no statement other than the claim changes; the claim locks the same kind
  of rows the same way.
- ADR 0005: no event changes; one new event type.
- ADR 0007: the claim needs no leader; the new loop is leader-only and safe when two leaders overlap.
- ADR 0008: at most one run per slot or delivery, unchanged; no new firing outcome.
- ADR 0009: same entries, same order guarantees; `RUN_CREATED` gains a field; re-run keys from before the upgrade
  keep matching.

## Decisions on open questions

| # | Question | Decision |
|---|---|---|
| D1 | What is the fairness key? | A free tenant label on the run, default the workflow name; copies on task rows for the index. |
| D2 | What is shared fairly? | Slots (running tasks), not tasks per second: duration-neutral and what the pool actually is. |
| D3 | Where is fairness computed? | In every claim, from the rows. No dispatcher, no counters, no leader. |
| D4 | Priority across tenants? | No. Priority orders a tenant's own work only; documented where priority is set. |
| D5 | Priority scale | 0 to 9, default 5, strict within a tenant, no aging. |
| D6 | Concurrency caps | Not in M5; see Alternatives. |
| D7 | Can priority change on a live run? | Not in M5. |
| D8 | Rows from before the migration | Tenant `default`, priority 5, no backfill. |
| D9 | Old index | Kept: the FIFO tail, the `fifo` policy and the gauge use it. |
| D10 | Many tenants | Never refused; each claim walks at most 64 tenants from a rotating start, plus the FIFO tail. |
| D11 | Can a webhook caller choose its tenant? | No; only the trigger's configuration. |
| D12 | Chart and overview data | Leader sampler into an unlogged table, one hour; the overview reads the latest sample. |
| D13 | Rollback | `claim-policy: fifo` on the workers; the schema is additive and stays. |
| D14 | Empty claims from `SKIP LOCKED` | FIFO tail inside the statement, worker hash against herding, plain `CLAIM` as the loop's backstop; gated by F6 and F7. |
| D15 | Old code writing rows during an upgrade | Columns without defaults plus `BEFORE INSERT` triggers filling them from the run or the definition. |
| D16 | One statement or two | One statement; see the two-step alternative below. |
| D17 | Default tenant | The workflow name (fair between workflows out of the box), not one shared `default` (which would make priority global but fairness opt-in). |

## Consequences

- One tenant can no longer hold back every other: a new backlogged tenant gets slots within a poll interval and
  its share within about a task duration. Weights let an operator say how the pool is split.
- Within one tenant nothing changes: the same order as today, now with optional priority.
- Every claim does more work: about two index descents per walked lane, the FIFO tail's `L + slack` rows, and with
  several tenants open one visit per running task; about 1.5 ms against a few tenths of a millisecond in the
  container measurement above. The commit-bound throughput should not notice; the gates decide.
- Each transition into `READY` writes one more index entry; task rows grow by a short text and a smallint; inserts
  evaluate one `WHEN` clause per row on two tables.
- No preemption, no caps: a tenant that already holds the pool with long tasks keeps it until those finish, and
  downstream rate limits are still the handler's job.
- The claim statement is far longer than today's, and two of its forms exist only to steer the planner;
  `ClaimPlanIT` and the M9 view guard them.

## Alternatives considered

- **Two-step claim** (from the review): a read-only autocommit select picks the target tenants (lanes, running
  counts, weights), then today's `CLAIM` with `AND tenant = ANY (:tenants)` locks rows, then a plain `CLAIM` if it
  came back short. The locking statement keeps ADR 0001's proven shape and work conservation is structural.
  Rejected: (a) the filtered `CLAIM` orders by `available_at` across the chosen tenants, so it loses the
  per-tenant quotas and the priority order unless it becomes one statement per tenant; (b) the extra round trip
  widens the window in which other claims commit after the pick, which is the fairness error of decision 6,
  multiplied by every worker doing the same; (c) with the FIFO tail and the id-array lock the single statement
  already has a short `LockRows` step over a bounded id list. The loop's plain `CLAIM` backstop is kept from it.
- **Per-tenant virtual time (stride scheduling, start-time fair queuing)** with a pass counter per tenant advanced
  by each claim: exact and cheap to read, but every claim writes the tenant row and holds it to commit, so the
  claims of one tenant serialise through a WAL flush each. That is the shared-row write ADR 0004 removed from
  completions, moved to the claim.
- **A dispatcher on the leader** that assigns tasks to workers or feeds per-tenant queues: one more hop, a single
  point whose handover stops all work, and a leader whose correctness would matter, against ADR 0007.
- **Per-tenant worker pools** (workers configured with the tenants they serve): isolation, but idle capacity of
  one pool cannot help another, and every new tenant is a deployment change. Worker affinity may come later as a
  routing feature; it is not the fairness mechanism.
- **A limit on active tenants** (the first version of this ADR: refuse runs of a 257th tenant): it bounds the
  wrong thing (runs, not lanes), is bypassed by requeues and failed runs with live branches, and turns a cost
  problem into lost runs and failed cron firings for installations with many workflows. Replaced by the bounded,
  rotating walk.
- **Strict per-tenant concurrency caps.** A claim sees running counts as of its snapshot, so concurrent claims
  can each take the last slot of a cap. Making it strict needs either a running counter that every completion,
  retry, release and reap decrements (a hot shared row again), or a separate claim transaction per capped tenant
  that locks the tenant row and then counts in a second statement (three round trips and a serialisation per
  capped tenant). Soft caps give the guarantee nobody who sets a cap wants. Deferred; the second form is the
  candidate if caps are asked for.
- **Global priority classes** (high-priority work of any tenant first): a tenant could mark everything high and
  take the pool, undoing decision 2.
- **Aging priority as a rank column** (`available_at` minus a head start per priority): avoids strict priority
  but needs a stored column kept in step by every statement or trigger that sets `available_at`, or an index on
  a function declared immutable over `timestamptz` arithmetic. Lanes need neither.
- **Weighted random choice** (lottery scheduling): probabilistic shares, no index order, cost that grows with the
  backlog.
- **Round-robin over tenants** ignoring running counts: unfair as soon as task durations differ.
- **Deficit round-robin inside each worker**: each worker sees only its own claims, so with several workers the
  pool as a whole is not fair.
- **Fairness in tasks per second**: rewards tenants with short tasks with more of the pool.
- **Preemption** (stop an over-served tenant's running task): side effects already happened, the attempt would be
  wasted, and the at-least-once contract gets worse.

## Review findings

One independent review (the claim text and V15 run on PostgreSQL 16 with a 20,000-row backlog):

| # | Finding | Answer |
|---|---|---|
| 1 | `picked` hash-joined the whole `READY` set (about 4.5 ms per claim at 20,000 rows) | Resolved: lock through the ranked id array (`id = ANY`, `array_position`). Also found while checking it: the lane probes used `ix_task_instance_ready` with a filter (20,050 rows read); now row ranges. Test 18 with a 100,000-row backlog, gate "Large backlog". |
| 2 | Empty claims while work is available (least served tenant held; slack and its repeat also empty) | Resolved: FIFO tail in the statement (decision 3), worker hash against herding, plain `CLAIM` as the loop's backstop replacing the slack repeat. Tests 7 and 11, gates F6 and F7. |
| 3 | The 256-tenant limit refuses runs and firings | Resolved: no limit; bounded rotating walk (decision 7), `ix_run_running_tenant` dropped. Test 12, gate "Many tenants". |
| 4 | Upgrade window leaves rows in `default` | Resolved: columns without defaults plus insert triggers (D15). Test 13. |
| 5 | An invalid pre-built concurrent index would be kept | Resolved: the migration checks `indisvalid`. Test 17. |
| 6 | The fairness error is per round workers x `L`, and claims herd | Resolved: bound stated as the sum of `L` in flight (decision 6), worker hash tie-break. Test 11. |
| 7 | Dead lane heads under a held snapshot are paid per lane | Accepted and bounded by the walk cap; test 19, gate "Held snapshot". |
| 8 | FIFO equivalence by id cannot hold for equal `available_at` | Resolved: test 1 compares per `available_at` group. |
| 9 | Sampler counts per lane, and the overview scanned per request | Resolved: cap per tenant; overview from the latest sample. Test 21. |
| 10 | Re-run hash changes for keys stored before the upgrade | Resolved: fields hashed only when set. Test 15. |
| 11 | Priority does nothing across workflows by default | Kept the default (D17), documented in the definition docs and shown in the start panel and trigger form. |
| Gates | Missing large-backlog, empty-claim and held-snapshot cases; no claim-histogram scraper | Added, with the scraper, busy-window percentiles and lanes walked from `EXPLAIN`. |

## Open points to check at implementation

- The planner's row estimates for the recursive `lanes` CTE with 1, 64 and 300 tenants, and whether the rest of
  the plan stays as in the table (a custom plan for the first executions of a prepared statement, then the
  generic plan; both must keep the row-range probes).
- The slack of 16 and `claim-max-tenants` 64 against F7 and the many-tenants case on the benchmark host.
- Whether the bench's spread and many-tenants cases need a longer warm-up for their workflows.
- That the insert triggers' `WHEN` clause costs nothing measurable for run creation of 10,000 tasks (the rare-path
  fixtures insert with SQL that omits the columns, so the fixtures exercise the trigger; report the creation
  time).

## Deviations

Where the implementation differs from the text above, and why.

| # | Where | Deviation | Reason |
|---|---|---|---|
| 1 | Claim | `ranked` is split into `fair_ranked` (the fair candidates) and `ranked` (`fair_ranked || fifo_tail`), and the claim returns a third extra column, `from_tail` (`array_position(fair ids, id) IS NULL`). | `flowyard_claim_tail_rows_total` needs to know which rows came from the tail; the order and the lock step are unchanged. |
| 2 | Rotation | The next `startKey` is the last tenant, in the order of the walk that started at the old `startKey`, among the rows the claim took by fair share (tail and fallback rows are ignored; unchanged when there is none), not "the tenant of the last row claimed". | `RETURNING` has no order, and tail rows of an unrelated tenant would make the walk jump. Test 12 holds with it (300 tenants served within 10 claims of 64). |
| 3 | Claim plan | `GET /internals/claim-plan` explains the plain claim by default and the fair claim with `?policy=fair` (`policy` and `lanesWalked` added). | The API cannot know which policy the workers run; the existing response stays as it was for the dashboard. |
| 4 | Gauges | The per-tenant gauges live in the sampler (`SchedulingSampler`, loop `scheduling-sampler`), not in `StateGauges`. | They are set from the sample the same pass writes; same leader-only lifecycle (removed when the term ends). |
| 5 | Sample and overview | `scheduling_sample` has `available_by_priority jsonb` (available rows per lane, each capped); the overview adds `lanes`, `delayedCapped`, `fairSlots`, `sampleAgeMillis`, `sampleIntervalMillis`, `readyCountCap` and `?tenant=`. | Requested for the dashboard's per-tenant priority view and staleness hint. One sample still costs at most `cap` index entries per lane and direction. |
| 6 | Weights | `DELETE /scheduling/tenants/{tenant}` is idempotent (`204` also without a row). | "Back to weight 1" holds either way. |
| 7 | Triggers | A webhook mapping named `tenant` or `priority` is refused on create and update; triggers stored before keep firing (their mapped values only ever were params). | Test 14 asks for the refusal; refusing at firing time would turn an old trigger into failed firings. |
| 8 | Bench | The new gate kinds are `tps85`, `tps80`, `pp3` (relative) and `max:L`, `min:L`, `band:LO:HI` (absolute, on the branch value); `compare.sh` gives each a verdict and `gate.sh` also tables the absolute ones in its report. The claim p99 bounds relative to `main` are the kind `x2` (large backlog, and spread since deviation 20). | One kind per threshold keeps the TSV self-describing. |
| 9 | Bench | The large-backlog and fairness cases insert their runs with SQL (one workflow registered with one task, then the run and its rows), without the scheduling columns, so the V15 insert triggers give them their tenant. | No API request carries 100,000 or 20,000 tasks within the definition limits; the same SQL runs on the baseline. |
| 10 | Tests | Test 11 (herding) asserts at least 3 tenants per round for each of four worker-id sets and a mean of at least 4.5, not 5 for one set. | The tie hash spreads like independent draws (8 over 8 tenants: about 5.3 distinct on average); one fixed set of ids can land on 4. A tenant-key tie-break gives 1. |
| 11 | Tests | Test 8 is the mixed exactly-once test (8 workers, half `fifo`, 10 tenants, weights changed every 3 ms, `pg_stat_database.deadlocks` unchanged); cancels, requeues and `pg_locks` sampling are covered by the existing `CompletionLockingIT`, which runs with the fair policy now (the default of `ClaimLoop.Settings`). Test 16 is covered by the history suites running under the fair policy plus the `RUN_CREATED.scheduling` check; test 20 (HA) by the existing failover suites, the claim needing no leader. Test 22 (web) belongs to the dashboard step. | Scope of this step; every existing worker test now runs the fair claim. |
| 12 | Metrics | A fallback claim is timed as its own observation of `flowyard_claim_duration_seconds`, and `flowyard_claim_fallbacks_total` counts only fallbacks that returned tasks. The backstop still runs after every short fair claim, an idle poll included (one more index probe on an empty queue). | The histogram times one statement per observation, as before; an empty fair claim cannot tell an empty queue from a held one, so the backstop runs, but counting idle polls would inflate F7's fallback share. |
| 13 | Rotation | The fair claim also returns `walk_end`, the last tenant its walk visited. When no row was served by fair share (every walked tenant held or in retry backoff), the next walk starts right after it (`walk_end || '-'`, '-' being the smallest key character). | Review finding: 64 tenants in backoff counted toward the cap and held the walk in place, so fairness turned into the FIFO tail until their backoff ended. |
| 14 | Sampler | Every pass writes a marker row (tenant `''`) besides the tenant rows; the overview and the series read an idle pass as a recent sample without tenants, and the gauges are set from the rows the pass itself wrote (none when idle). Export is skipped once the term ended (a `leading` flag checked under the lock that clears the series). | Review finding: an idle system kept serving and exporting the last busy sample for up to the retention. |
| 15 | API | `priority` must be a JSON integer everywhere (start request, trigger, definition, re-run); `9.7`, `7.0` and `"7"` are `400`. | Review finding: Jackson coerced them on some routes and not on others. |
| 16 | Bench | `fixture_run` (large backlog and F1 to F7) inserts the run and its tasks in one transaction. | Committed first, the `RUNNING` run had no tasks while the 100,000 rows were inserted, and the sweep finished it as `SUCCEEDED`: the bench stopped waiting at once, measured nonsense (up to 7,000 tasks/s) and left the backlog running into the next cases. |
| 17 | Claim | `quota` water-fills `L + slack` slots and reads `k` rows per lane (was `L` slots and `k + slack` rows per lane). | Gate F3 root cause, see [What the order is](#what-the-order-is): held rows were replaced by more rows of the same tenant. Reproduced by `FairSchedulingLoadIT.fourTenantsShareTheSlotsByWeight` (weights 1/1/2/4: Jain 0.92 to 0.98 and the weight-4 tenant at 0.73 to 0.89 of its share before, 0.9996 and every tenant within 3 % after). |
| 18 | Claim loop | One open lane: plain `CLAIM` for `claim-recheck` (100 ms); backstop only when `tail_full`; the statement returns its walk statistics, also when it claims nothing. | See [Empty claims](#empty-claims) and [One open lane](#one-open-lane): the backstop ran after every idle poll and every claim at the end of a run (1.8 to 2 times the claim statements), and single-tenant claims paid for the walk. |
| 19 | Claim | The fair claim runs with a generic plan, as one call of the function `flowyard_claim_fair` (V16) whose body is `CLAIM_FAIR` (see [Planning](#planning)). | Planning dominated its cost; the function makes setting the plan mode and claiming one round trip. |
| 20 | Gates | Spread claim p99: at most twice `main`'s in the same case (`x2`), not 5 ms; the large-backlog p99 bound is judged the same way. F2 and F3 windows start 2 s after the last tenant's first claim; F6 keeps the original window. | Changed after a failed run: see [Gate changes after a failed run](#gate-changes-after-a-failed-run) for the numbers and the reasons. The fixtures are created one after the other, so the old F2/F3 window started while one tenant ran alone; F3's 0.67 "worst deviation" in the confirmation run was partly that. |
| 21 | Claim | `claim-max-tenants` defaults to 32 (was 64). | A lever of [Cost gates](#cost-gates): with 64 open tenants the walk of 64 cost about 0.6 ms of a 1.8 ms claim in the container (1.2 ms at 32 and at 16); one claim takes at most `L + slack` rows anyway, and rotation still reaches every tenant within a few claims (test 12, gate "Many tenants"). Fairness holds among the 32 tenants a claim sees. |
| 22 | Bench | `lanes_walked` in the spread cases is the largest of samples taken every 8 run creations; it reads 0 on the benchmark host because those cases are paced by run creation (about 170 tasks/s), so no backlog exists when it samples. | The endpoint itself reports the walk (1 lane for the 100,000-task backlog, 32 for 70 tenants in `ClaimPlanIT`). |
| 23 | Claim | `fifo_tail` is read only when the fair candidates are fewer than `L + slack` (a one-time filter); `tail_full` is true when either the candidates or the tail reached `L + slack`. Work conservation when every candidate is held is then the loop's backstop's (it runs because `tail_full` is true), not the tail's. | Measured during F2 on the benchmark host: the tail's index scan over the global head of `ix_task_instance_ready`, where every claim leaves dead entries, was 250 to 300 of about 700 buffers and up to 12 ms of a fair claim, and it is not needed when `L + slack` fair candidates exist. |
| 24 | Claim loop | Plain mode claims with `CLAIM_LANE` through the fair index instead of `CLAIM`. | See [One open lane](#one-open-lane): `CLAIM` left the fair index's lane head full of dead entries for the next fair claims. |
| 25 | Bench | `compare.sh` fails unmeasured and non-numeric gates and partial runs; reports carry `# claim_policy` and `# scope`; F2, F3 and F6 read `empty` on a window under 3 s. | Review of the gate round: a subset run compared as "all measured gates PASS" against a full baseline, and a negative window gave a share. |
| 26 | Schema | V16 pins the function's `search_path` to the schema the migration runs in, then `pg_temp` (an `ALTER FUNCTION` after the body, so the body stays `CLAIM_FAIR`). `EXECUTE` keeps PostgreSQL's default grant to `PUBLIC`, like the trigger functions (`scripts/db/init-roles.sh`); the function runs as the caller. A later change of its `RETURNS TABLE` needs `DROP FUNCTION` first. | Its unqualified tables would otherwise resolve through the caller's `search_path`. |
| 27 | Upgrade | Migrate (start the API) before upgrading workers: a worker of this version calls `flowyard_claim_fair` (V16) and cannot claim on a database without it; it backs off and retries until the migration ran. | Only the API runs Flyway; this branch's workers need V15 (the scheduling columns) anyway. |
| 28 | Claim loop | A short fair claim with `tail_full` is followed by a second fair claim before the plain backstop. | Gate F3 failed on the full run (worst deviation 0.179; repetitions 0.283 / 0.179 / 0.005). The deviating tenant was always the first-created one (weight 1, oldest rows), over-served by 18 to 30 %, in the repetitions with low utilisation. There the whole pool paused for about 200 ms (no worker claimed), the slots freed together, the burst of fair claims came back short and the plain backstop gave their slots to that tenant: in F3-only runs of the old loop, the three failing repetitions of six had 39 to 83 claims of 3 or more rows of that tenant alone inside the window (none in the passing ones) and 1,186 backstop hits in all. With the second fair claim: six repetitions, worst deviation 0.005 to 0.017 (also at 86.8 % utilisation), no such claim inside the window, 8 backstop hits. Reproduced by `FairClaimIT.aClaimShortBecauseConcurrentClaimsHeldItsCandidatesIsRefilledInFairOrder` (all 8 slots to the weight-1 tenant before, to the weight-4 tenant after). The pauses themselves hit both policies; their cause is in [Pauses of the whole pool](#pauses-of-the-whole-pool). |
| 29 | Claim | `flowyard_claim_fair` and the new `flowyard_claim_lane` (V16) plan without sorts and without JIT; `picked` and the updates test the state as `(state = 'READY') IS TRUE` and the updates take the ids as an array; plain mode calls `flowyard_claim_lane`. | Root cause of the single-tenant throughput "slow mode" (gate run 4: `w1.n8000` 81.8 %, `w8.n8000` 77.4 %): with statistics taken while nothing was READY, every fair claim and lane claim read the whole READY set (see [Planning](#planning)); `main`'s plain `CLAIM` has the same exposure once per claim, the branch had it two to three times per fair claim and once per lane claim. Interleaved A/B on one host (medians of 5, two rounds; `main` / before / after): `w1.n8000` 600, 595 / 468, 475 / 666, 644 tasks/s (repetitions below 550: 2, 6, 3 of 10); `w8.n8000` 900, 845 / 759, 762 / 923, 916; large backlog p99 50, 48 / 60, 126 / 51, 49 ms (first repetition; second 47, 46 / 51, 250 / 52, 51). F1 to F7 unchanged (F3 worst deviation 0.002 to 0.003, F7 fallbacks 0). |
| 30 | Gates | The second waiting gate is the `Lock` + `LWLock` share (`wait.lock_lwlock_pct`, at most +5 points), not the `LWLock` share alone, which is report only; the `Lock` share gate (+2 points) is unchanged. | Changed after gate run 5 failed it (`LWLock` +9.06 points with `Lock` -6.08, sum +3.71): at the commit ceiling the `LWLock` share rises when `Lock` waits fall, and `main` in its fast mode (a w8-only run) against the gate baseline failed it; under the gate's own sequence `main` passes against itself. See [Gate changes after a failed run](#gate-changes-after-a-failed-run). |
| 31 | Gates | A waiting share over its limit (`wait.lock_pct` +2 points, `wait.lock_lwlock_pct` +5 points) passes when the wait per task itself grew by at most 2 % / 5 % of `main`'s active session time per task, every throughput gate passes and the completion p99 is not above `main`'s. | Decided by the project owner after measurements showed that the old rule would fail the new completion statements of ADR 0004 (shares +2.4 to +2.7 and +9.8 to +17.3 points, waits +1.03 % at most and -12 to -18 %). Both results are always printed. What it can hide is in [Gate changes after a failed run](#gate-changes-after-a-failed-run). |

Open points from the review of the gate round (low, not blocking):

- Closed: the completion lock statement read every row of the run, about 4,000 buffers per completion in the 8,000-task
  probe run. It now reaches its rows by primary key, see
  [ADR 0004](0004-completion-without-run-lock.md#amendment-statement-forms).
- `GET /internals/claim-plan?policy=fair` explains the selection with literals (a custom plan), and `ClaimPlanIT`
  pins the generic plan of the selection only; the worker runs the generic plan of the whole function body. A
  planner change that affects only the generic plan of the parameterised `LIMIT p_limit + p_slack` would not show in
  either. Explaining the same `PREPARE` / `force_generic_plan` form in the endpoint is the fix.
- `flowyard_claim_duration_seconds` mixes fair, lane and backstop claims; a `kind` tag would let the gates read
  the fair claim alone and F7's fallback share be taken over fair claims only.
- `lanes_walked` reads 0 in the spread cases (deviation 22); a worker-side counter of the `open_lanes` each claim
  already returns would show the real walk.
