# ADR 0010: Fair scheduling between tenants sharing the worker pool

Status: Proposed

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
  safety argument. Workers do not depend on the leader to claim.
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
   tenant with short ones. The scheme is work-conserving: a free slot is never left idle while any tenant has an
   available task.
3. **Priority orders a tenant's own work, never another tenant's.** `priority` is 0 to 9 (default 5, higher first).
   Inside a tenant the claim takes the highest priority first, oldest `available_at` first within a priority. A
   tenant that marks everything 9 gains nothing over other tenants, so priority cannot be used to get around the
   fair share. Low priority can wait indefinitely behind its own tenant's higher priority work; that is the
   tenant's choice and documented.
4. **Fairness is computed by every claim, from the rows, with no shared counter and no dispatcher.** The claim
   reads the `READY` lanes, the running counts and the weights in its own snapshot and claims with `SKIP LOCKED`
   as today. It writes nothing it did not write before and takes no lock it did not take before. There is no
   per-tenant virtual clock, no leader-side queue and no worker registry.
5. **Fairness is approximate in a bounded way.** Two claims running at the same moment see the same snapshot and
   may both favour the same tenant. The error is at most the tasks claimed by the claim statements in flight at
   once, and the next claim corrects it, because it sees the higher running count. There is no preemption: a
   tenant above its share loses slots only as its tasks finish.
6. **No per-tenant concurrency caps in M5** (see [Alternatives](#alternatives-considered)). A strict cap needs a
   serialisation point with a fresh snapshot per tenant; a cap without one gives no guarantee.
7. **Keys and defaults resolve at run creation, in this order**: the start request, the trigger, the workflow
   definition's `scheduling` block, then (workflow name, 5). Fan-out children inherit from their source row, a
   re-run from its source run unless its request overrides. Webhook payload mappings cannot set either.
8. **One switch to go back.** `flowyard.worker.claim-policy` is `fair` (default) or `fifo` (today's statement,
   byte for byte). Workers with different policies can share a database; each claim is correct on its own.
9. **The number of tenants with running runs is bounded** (`flowyard.scheduling.max-active-tenants`, 256), because
   the claim's cost grows with the number of active lanes. Run creation for a new tenant beyond it is refused.
10. **Observable.** A leader-only sampler records per-tenant ready and running counts every 5 s into an unlogged
    table kept for an hour; the dashboard gets a Scheduling page with the fairness chart; per-tenant gauges are
    exported for the busiest tenants.

Terms: a task is **available** when it is `READY` and `available_at <= now()`. A **lane** is a pair (tenant,
priority) that has at least one `READY` row. A tenant is **backlogged** while it has available tasks.

## Model and configuration surface

What a user sets:

| Where | Field | Meaning |
|---|---|---|
| Workflow definition | `scheduling.tenant` | Default tenant of this workflow's runs. Same pattern as a workflow name. |
| Workflow definition | `scheduling.priority` | Default priority, 0 to 9. |
| `POST /workflows/{name}/runs` | `tenant`, `priority` | Override for this run. |
| Trigger (`POST`/`PUT /triggers`) | `tenant`, `priority` | Override for every run the trigger starts (cron and webhook). Not mappable from a webhook payload. |
| `POST /runs/{id}/rerun` | `tenant`, `priority` | Override; otherwise the source run's values. Part of the request hash of ADR 0009's idempotency. |
| `PUT /scheduling/tenants/{tenant}` | `weight`, `description` | Weight 1 to 100. A tenant without a row has weight 1. |
| `DELETE /scheduling/tenants/{tenant}` | | Back to weight 1. Runs are not touched. |

Tenant keys match `^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$` (the workflow name pattern, so the default always fits).
The key `default` is what rows created before the migration carry. Tenants need no registration: a run may name
any key; a row in `scheduling_tenant` only exists to hold a weight or a description.

Priority is fixed per run at creation. Changing it on a live run (a "bump") is not in M5: it would be a multi-row
update of open tasks under the run lock with a new history kind, and is left for a later change.

Configuration:

| Setting | Default | Where | Meaning |
|---|---|---|---|
| `flowyard.worker.claim-policy` | `fair` | worker | `fair` or `fifo`. |
| `flowyard.worker.claim-slack` | 16 | worker | Extra rows fetched per lane beyond its quota, so rows locked by concurrent claims can be skipped (see [Claim](#claim)). |
| `flowyard.scheduling.max-active-tenants` | 256 | api | Distinct tenants with a `RUNNING` run; a run for a new tenant beyond it gets `409` (`tenant-limit`), a trigger firing is recorded `FAILED` with that reason. |
| `flowyard.scheduling.sample-interval` | 5 s | api | Sampler interval (leader only). |
| `flowyard.scheduling.sample-retention` | 1 h | api | Samples older than this are deleted. |
| `flowyard.scheduling.ready-count-cap` | 10,000 | api | Per-lane cap of the ready counts the overview and the sampler compute ("10,000+"). |
| `flowyard.scheduling.metrics-max-tenants` | 20 | api | Tenants exported with their own gauge series; the rest are summed as `tenant="_other"`. |

## Schema (migration `V15__fair_scheduling.sql`)

```sql
-- Run and task rows: tenant and priority. Constant defaults, so no table rewrite; rows from before carry
-- ('default', 5). The checks are NOT VALID: existing rows hold the constants, and validating would scan
-- task_instance under the ALTER's exclusive lock. New and updated rows are checked.
ALTER TABLE run
    ADD COLUMN tenant   text COLLATE "C" NOT NULL DEFAULT 'default',
    ADD COLUMN priority smallint         NOT NULL DEFAULT 5;
ALTER TABLE run
    ADD CONSTRAINT ck_run_tenant   CHECK (tenant ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$') NOT VALID,
    ADD CONSTRAINT ck_run_priority CHECK (priority BETWEEN 0 AND 9) NOT VALID;

ALTER TABLE task_instance
    ADD COLUMN tenant   text COLLATE "C" NOT NULL DEFAULT 'default',
    ADD COLUMN priority smallint         NOT NULL DEFAULT 5;
ALTER TABLE task_instance
    ADD CONSTRAINT ck_task_instance_priority CHECK (priority BETWEEN 0 AND 9) NOT VALID;

-- The fair claim: lanes (skip scan), the head of a lane, and a lane's oldest available rows.
CREATE INDEX IF NOT EXISTS ix_task_instance_ready_fair
    ON task_instance (tenant, priority, available_at) WHERE state = 'READY';

-- Runs by tenant (the runs list filter) and the active-tenant bound (distinct tenants of RUNNING runs).
CREATE INDEX ix_run_tenant ON run (tenant, created_at DESC);
CREATE INDEX ix_run_running_tenant ON run (tenant) WHERE state = 'RUNNING';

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

-- The fairness chart. UNLOGGED: a crash loses at most an hour of chart, and sampling writes no WAL.
CREATE UNLOGGED TABLE scheduling_sample (
    ts            timestamptz      NOT NULL,
    tenant        text COLLATE "C" NOT NULL,
    weight        int              NOT NULL,
    running       int              NOT NULL,
    available     int              NOT NULL,   -- capped at ready-count-cap per lane
    delayed       int              NOT NULL,   -- READY with available_at in the future, capped likewise
    oldest_wait_ms bigint,                     -- now() - oldest available_at; null when nothing is available
    CONSTRAINT pk_scheduling_sample PRIMARY KEY (ts, tenant)
);
```

Notes:

- `COLLATE "C"` makes the skip scan's row comparison a byte comparison: cheaper, and independent of the
  database's locale.
- `ix_task_instance_ready (available_at)` stays: the `fifo` policy, the `READY` gauge and the claim plan view of
  the `fifo` policy use it. It costs one more index entry per transition into `READY`; dropping it is the first
  lever if the throughput gate is missed (see [Cost gates](#cost-gates)).
- No index on `(tenant) WHERE state = 'RUNNING'`: the running counts read every `RUNNING` row once per claim
  (below); a per-tenant index would not avoid the heap visits, which are what costs (those rows are hot, so an
  index-only scan still visits the heap).
- `CREATE INDEX` is not concurrent, like V7 and V8. It scans `task_instance` while it blocks writes. An
  installation with a large table can create the index `CONCURRENTLY` under the same name before upgrading; the
  migration then skips it (`IF NOT EXISTS`).
- No change to the history tables, the outbox, or any trigger function of V9 or V14.

## Claim

`ExecutionSql.CLAIM_FAIR`, one autocommit statement like `CLAIM`. Parameters: `workerId`, `leaseMillis`,
`limit` (`L`, the free slots of the worker), `slack`.

```sql
WITH RECURSIVE lanes(tenant, priority) AS (
        (SELECT tenant, priority FROM task_instance
         WHERE state = 'READY'
         ORDER BY tenant, priority
         LIMIT 1)
    UNION ALL
        SELECT n.tenant, n.priority
        FROM lanes l
        CROSS JOIN LATERAL (
            SELECT t.tenant, t.priority FROM task_instance t
            WHERE t.state = 'READY' AND (t.tenant, t.priority) > (l.tenant, l.priority)
            ORDER BY t.tenant, t.priority
            LIMIT 1) n),
open_lanes AS MATERIALIZED (            -- lanes with an available row, and the oldest one's time
    SELECT l.tenant, l.priority, h.available_at AS head_at
    FROM lanes l
    CROSS JOIN LATERAL (
        SELECT t.available_at FROM task_instance t
        WHERE t.state = 'READY' AND t.tenant = l.tenant AND t.priority = l.priority
          AND t.available_at <= now()
        ORDER BY t.available_at
        LIMIT 1) h),
running AS MATERIALIZED (               -- skipped by a one-time filter when only one tenant is open
    SELECT tenant, count(*) AS n FROM task_instance
    WHERE state = 'RUNNING'
      AND (SELECT count(DISTINCT tenant) FROM open_lanes) > 1
    GROUP BY tenant),
tenants AS MATERIALIZED (
    SELECT o.tenant, min(o.head_at) AS head_at,
           coalesce(max(r.n), 0) AS running, coalesce(max(s.weight), 1) AS weight
    FROM open_lanes o
    LEFT JOIN running r ON r.tenant = o.tenant
    LEFT JOIN scheduling_tenant s ON s.tenant = o.tenant
    GROUP BY o.tenant),
quota AS MATERIALIZED (                 -- water-filling of L slots over the open tenants
    SELECT q.tenant, count(*) AS k FROM (
        SELECT t.tenant FROM tenants t
        CROSS JOIN generate_series(1, :limit) AS g(n)
        ORDER BY (t.running + g.n)::float8 / t.weight, t.head_at, t.tenant
        LIMIT :limit) q
    GROUP BY q.tenant),
candidates AS MATERIALIZED (            -- the oldest k + slack available rows of each lane of a chosen tenant
    SELECT c.id, c.tenant, c.priority, c.available_at,
           row_number() OVER (PARTITION BY c.tenant
                              ORDER BY c.priority DESC, c.available_at, c.id) AS n
    FROM quota q
    JOIN open_lanes o ON o.tenant = q.tenant
    CROSS JOIN LATERAL (
        SELECT t.id, t.tenant, t.priority, t.available_at FROM task_instance t
        WHERE t.state = 'READY' AND t.tenant = o.tenant AND t.priority = o.priority
          AND t.available_at <= now()
        ORDER BY t.available_at
        LIMIT q.k + :slack) c),
picked AS MATERIALIZED (
    SELECT t.id
    FROM candidates c
    JOIN tenants s ON s.tenant = c.tenant
    JOIN task_instance t ON t.id = c.id
    WHERE t.state = 'READY' AND t.available_at <= now()
    ORDER BY (s.running + c.n)::float8 / s.weight, s.head_at, c.priority DESC, c.available_at, c.id
    LIMIT :limit
    FOR UPDATE OF t SKIP LOCKED)
UPDATE task_instance t
SET state = 'RUNNING', worker_id = :workerId, lease_token = gen_random_uuid(),
    lease_until = now() + :leaseMillis * interval '1 millisecond', attempt = t.attempt + 1, updated_at = now()
FROM picked p
WHERE t.id = p.id AND t.state = 'READY'
RETURNING <the columns of CLAIM>, t.tenant, t.priority
```

The `UPDATE`, its `SET` list and its `RETURNING` are `CLAIM`'s, plus two returned columns (a trace attribute
`flowyard.tenant`, a log field). The final text may differ in form; what is fixed is the order it produces, the
lock behaviour and the plan shape below, which `ClaimPlanIT` pins.

### What the order is

For a backlogged tenant `t` with running count `r`, weight `w` and its available rows ordered by (priority desc,
`available_at`, `id`), its `n`-th row has rank `(r + n) / w`. The claim locks the `L` lowest ranks that are not
locked by someone else; ties go to the tenant whose oldest available row is older, then to the tenant key. This
is exactly sequential water-filling: each of the `L` slots goes to the tenant with the lowest share after taking
it.

`quota` computes how many of the `L` slots each tenant gets if nothing is locked; only those tenants are probed for
rows. Water-filling only ever serves a prefix of the tenants ordered by `(r + 1) / w`, so at most `L` tenants
are probed. Each of their lanes is read to `k + slack` rows, and the rows past the quota rank behind every
quota row, so they are taken only when quota rows are locked by concurrent claims.

With one tenant and one priority (every benchmark case today, and every installation that sets nothing but has
one workflow) the rank is `(r + n) / 1` in `available_at` order: the same rows in the same order as `CLAIM`.
Across tenants with equal shares the oldest head wins, so the order degrades to first-in, first-out between
tenants that are equally served.

### Why it stays correct

- **One holder per task.** Rows are locked by `FOR UPDATE OF t SKIP LOCKED` in `picked`, which never waits. A row
  claimed and committed by someone else after this statement's snapshot is re-fetched by the lock step and fails
  the re-checked `t.state = 'READY'`; the `UPDATE` re-checks it again. Same argument as ADR 0001.
- **The limit holds.** `picked` is `MATERIALIZED` and evaluated once (the reason `CLAIM` uses a materialized CTE
  applies unchanged). `ClaimLoop` keeps its defensive check of more rows than asked for.
- **Only available rows.** The re-checked predicate includes `available_at <= now()`.
- **Lock order unchanged.** The claim locks only task rows, without waiting; it reads `scheduling_tenant` without
  a lock. A weight change locks one `scheduling_tenant` row and nothing else. ADR 0004's order and invariants I1 to
  I7, and ADR 0006's I8 to I10, are untouched: no other statement changes what it locks.
- **READ COMMITTED** as everywhere (`IsolationGuard`). The running counts come from the statement's snapshot;
  they can be stale by the claims that committed during the statement. That only bends fairness (decision 5),
  never delivery.

### Plan shape (`EXPLAIN (ANALYZE, BUFFERS)`)

Let `P` be the number of lanes, `A` the open tenants, `R` the running tasks, `L` the limit.

| Part | Expected plan | Work |
|---|---|---|
| `lanes` | Recursive Union; each step `Limit -> Index Only Scan using ix_task_instance_ready_fair`, Index Cond `ROW(tenant, priority) > ROW(l.tenant, l.priority)` | `P + 1` descents; heap visits for visibility of the first entry of each lane (hot pages are rarely all-visible) |
| `open_lanes` | `Nested Loop -> CTE Scan lanes -> Limit -> Index Only Scan using ix_task_instance_ready_fair`, Index Cond `tenant = ... AND priority = ... AND available_at <= now()` | `P` descents, one row each: the condition is a range on the third column, so a lane whose rows are all delayed costs one descent and no walk |
| `running` | `Result` with One-Time Filter `(InitPlan) > 1`, then `HashAggregate -> Index Scan using ix_task_instance_lease` (partial on `RUNNING`) | nothing with one open tenant, otherwise `R` heap visits |
| `quota` | `top-N heapsort` over `A x L` rows of `generate_series` | CPU only |
| `candidates` | per chosen lane `Limit -> Index Scan using ix_task_instance_ready_fair` | at most `L` tenants, `k + slack` rows per lane |
| `picked` | `Limit -> LockRows -> Nested Loop (Sort of candidates as the outer side, Index Scan using task_instance_pkey inside)` | the limit stops the loop: about `L` primary-key probes plus the rows skipped |
| `UPDATE` | `Nested Loop -> CTE Scan picked -> Index Scan using task_instance_pkey` | `L` row updates, as today |

So a claim costs about `2P + 1` index descents, `R` heap visits when two or more tenants are open, and
`L (L + slack)` candidate rows at most, against one descent and `L` rows today. For the benchmark (one lane, one
open tenant, `L` mostly 1) that is three descents and 17 candidate rows; for 64 tenants with 64 running tasks,
about 130 descents and 64 heap visits, well under a millisecond on the benchmark host, a figure the gates check
rather than assume. The `picked` plan must keep the sort below the nested loop so the primary-key probes stop at
the limit; if the planner hashes instead, all candidates are probed (`L (L + slack)` rows), which is still bounded.

The claim plan view (M9) explains the `picked` select of the active policy with `:limit = 1`.

### Slack and empty claims

`SKIP LOCKED` passes over rows that concurrent claims hold until they commit. `CLAIM` scans as far as it needs;
the fair claim reads `k + slack` rows per lane. If every one of them is held, the claim returns fewer rows than
it could, possibly none, and an empty claim makes the worker back off. Two measures: the slack (16, larger than
the rows the claims in flight hold at the head of a lane on the benchmark host), and an empty fair claim is
repeated once at once with `slack x 8` before the loop backs off. The pool utilisation gate checks the result.

## What fairness means here, and its bounds

- **Share.** While a set `B` of tenants is backlogged, and the slots are all busy, each new free slot goes to the
  tenant in `B` with the lowest `(running + 1) / weight`. Run long enough, each `t` in `B` holds about
  `S * w(t) / W(B)` of the `S` slots that `B` holds; tenants that need fewer get what they need and the rest is
  shared by weight (max-min fairness).
- **Error.** The claims in flight at one moment can each favour the same tenant; the overshoot is at most the
  rows those claims take, and is corrected by the following claims. Workers that run the `fifo` policy are not
  fair and take an unfair share of their own slots.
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

## Interaction with the rest

### Run creation

`RunCreator` resolves tenant and priority (decision 7), writes them on the run row and every task row
(`RunRepository.insertTasks` gains two columns) and checks the active-tenant bound first: when the tenant has no
`RUNNING` run, it counts the distinct tenants of `RUNNING` runs with a skip scan over `ix_run_running_tenant`,
stopping at the bound. The check is not locked: two creations at the same time can pass the bound by a few,
which only costs claim time. `RUN_CREATED` in the run history gains `scheduling: {tenant, priority}` in its data
(additive; the fold ignores fields it does not know).

### Fan-out (ADR 0006)

`INSERT_FAN_OUT_TASKS` takes `s.tenant, s.priority` from the source row it already joins. A fan-out of 10,000
children joins its tenant's lanes and cannot starve other tenants, which is the case M5 exists for. Joins and
fan-in are unaffected. A worker from before the upgrade inserts children without the columns, so they get
`('default', 5)`: they are claimed and executed normally, but counted in the wrong tenant until that worker is
replaced. Deployment notes say to upgrade workers together with the API.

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
A `RUN_ALL` catch-up of 100 slots lands in one tenant and is shared fairly against the rest. The active-tenant
bound refusing a firing is a `FAILED` firing with the reason `tenant limit reached`, like any other run creation
failure (ADR 0008 decision 2: the firing row commits, the run does not). Webhook mappings may not target
`tenant` or `priority`: an outside caller does not choose its share. The trigger object and `trigger.changed`
gain the two fields (additive).

### Re-run (ADR 0009)

The new run takes the source run's tenant and priority unless the request sets them; both are part of the
request hash, so the same `Idempotency-Key` with a different tenant is a `409` like any other changed body.
Copied rows get the new run's values (they are never claimed, but the columns must be consistent).

### Run history (ADR 0009)

No new entry kind, no change to any history trigger. The claim's `READY -> RUNNING` is recorded by the same row
trigger with the same fields; only which task is claimed when changes. The bench's expected entry count
(`2 N + 2`) is unchanged.

### Leader-only loops (ADR 0007)

The claim does not depend on the leader: fairness keeps working through a leader handover and with no API
replica at all. Reaper, sweep, outbox cleaner, history sequencer and pruner are unchanged. One new leader-only
job, `scheduling-sampler` (`LeaderTask`, unit = one statement):

1. `INSERT INTO scheduling_sample SELECT ...`: one row per tenant that has a lane or a running task, from the
   lane skip scan with capped counts per lane, the running counts and the weights.
2. `DELETE FROM scheduling_sample WHERE ts < now() - retention`.

Two leaders overlapping write two samples with different `ts` for a few seconds; the chart buckets by time, so
the overlap is cosmetic. A leaderless gap is a gap in the chart.

`StateGauges` gains the per-tenant gauges (leader only, as today).

### Events (ADR 0005)

`tenant.changed` from a trigger on `scheduling_tenant`. No other new event: the dashboard polls the overview.
`GET /runs/{id}` and `GET /runs` gain `tenant` and `priority`; `run.state_changed` is unchanged.

## Failure and HA behaviour

| Situation | Behaviour |
|---|---|
| Leader dies or freezes | Claims and fairness unaffected. The chart has a gap; per-tenant gauges disappear until the next term. |
| Database stall | Claims fail as today; the loop hands back unknown claims (unchanged). |
| Worker crash | Its tasks count as running for their tenants until the reaper reclaims them, so those tenants get fewer new slots meanwhile. |
| Weight changed | Takes effect at the next claim (read in every claim, no cache). |
| Tenant row deleted while runs exist | Weight 1 from the next claim. |
| Mixed `fair` and `fifo` workers | Every claim correct; fairness covers the fair workers' slots only. |
| Mixed old and new workers | Old workers claim FIFO and create fan-out children in `default` (see Fan-out). |
| Many lanes after a burst | Claim cost grows with `P`; the bound on active tenants and the gates below cap it. Dead entries at lane heads cost heap visits until marked dead, like the FIFO index today. |
| Unlogged sample table after a crash | Empty; the chart restarts. |

## API

- `GET /scheduling` (operator token): the overview the page polls.
  `{ ts, runningTotal, tenants: [{ tenant, weight, description, running, available, availableCapped, delayed,
  oldestWaitMillis, fairShare, actualShare }] }`. `fairShare` is the water-filling of `runningTotal` over the
  tenants with demand (running plus available), capped by each tenant's demand; `actualShare` is
  `running / runningTotal`. Counts are capped per lane at `ready-count-cap`.
- `GET /scheduling/samples?minutes=60`: the sample series, oldest first.
- `GET /scheduling/tenants`, `PUT /scheduling/tenants/{tenant}` (`{weight, description}`), `DELETE
  /scheduling/tenants/{tenant}`.
- `GET /runs?tenant=...`: filter (index `ix_run_tenant`).
- `400` for a key or priority out of range, `409` `tenant-limit` for the active-tenant bound.

## Observability

- Worker: `flowyard_claim_duration_seconds` and `flowyard_claimed_tasks_total` unchanged (no tenant label);
  new `flowyard_claim_retries_total` (empty fair claims repeated with more slack). Task spans get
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
    delayed, oldest wait, actual against fair share as a bar. A tenant whose oldest wait exceeds 10 s while it
    holds less than its fair share is flagged as waiting; this is the starvation signal M5 exists to remove.
  - Live: polls `GET /scheduling` every 5 s while visible; `tenant.changed` refreshes weights at once.
- **Runs list**: tenant chip and priority on each row, a tenant filter.
- **Run detail and replay header**: tenant and priority badges; the tenant links to the Scheduling page filtered
  to it.
- **Start run panel, trigger form**: optional tenant and priority fields, showing the value that would apply.
- **Internals (M9)**: the claim plan of the active policy, with the number of lanes it walked.

## Tests that must exist

Integration tests run against PostgreSQL 16 in Testcontainers, sweep off unless stated, at READ COMMITTED.

1. **FIFO equivalence.** One tenant, one priority, random fixtures (delayed rows, many runs): `CLAIM_FAIR` and
   `CLAIM` claim the same ids in the same order, for limits 1 to 16.
2. **Water-filling.** Deterministic fixtures of running counts, weights and backlogs; the claimed distribution of
   one batch equals sequential water-filling computed in Java, including ties (oldest head first) and tenants
   with fewer available rows than their quota.
3. **Priority.** Inside a tenant, priority 9 rows are claimed before priority 5 rows regardless of age; across
   tenants with equal weights, a tenant of priority 9 rows and a tenant of priority 0 rows split the slots
   evenly.
4. **Availability.** A lane with only delayed rows is never claimed from and does not block other lanes; its rows
   are claimed once due; a tenant with only delayed rows does not count as open.
5. **Exactly once.** The P2 test (`ClaimAndExecutionIT`, 1,000 tasks, 8 workers) with tasks spread over 10
   tenants and random weights: every task claimed once, none lost; also with half the workers on `fifo`.
6. **Limit.** The claim returns at most `limit` rows under every plan the planner can choose
   (`enable_hashjoin`, `enable_nestloop`, `enable_sort` toggled), as
   `AttemptAccountingIT.claimTakesAtMostTheLimitEvenUnderAForcedSemiJoinPlan` does for `CLAIM`.
7. **Concurrency.** 16 claimer threads, 20 tenants, weights changed concurrently every few milliseconds, cancels
   and requeues mixed in (the randomized mix of `CompletionLockingIT` with the fair policy): no `40P01`,
   `pg_stat_database.deadlocks` unchanged, no claim ever in `pg_locks` waiting, invariants I1 to I6 at rest.
8. **Starvation.** Tenant A has 5,000 `sleep` tasks of 50 ms on 2 workers x 4 slots; tenant B's run of 50 tasks
   starts after A's first claim. B's first task starts within 1 s, and B finishes while A still has more than
   4,000 tasks left. The same test with `fifo` shows B waiting behind A, so the test tells the policies apart.
9. **Weighted share.** A (weight 3) and B (weight 1), both backlogged with 50 ms tasks on 8 slots: over the
   window where both are backlogged, A's slot-seconds share is within 0.75 +/- 0.07.
10. **Slack.** 8 workers claiming one lane with limit 1: claims that return nothing while at least 16 rows are
    available are at most 1 % (counted through `flowyard_claim_retries_total` and a statement counter).
11. **Inheritance.** Fan-out children carry the source's tenant and priority; a children insert without the
    columns (the old statement) lands in `default`; retry, release, reaper reclaim and requeue keep the values;
    a re-run inherits or overrides; copied rows carry the new run's values.
12. **Resolution order.** Request over trigger over definition over default, for API runs, cron, webhook and
    re-run; webhook mappings naming `tenant` or `priority` are refused at trigger creation.
13. **Active-tenant bound.** The 257th tenant with a running run gets `409`; a trigger firing over the bound is a
    `FAILED` firing; a tenant that already has a running run is never refused.
14. **History unchanged.** The same workload under `fair` and `fifo` records the same entry kinds and counts;
    `RUN_CREATED` carries `scheduling`.
15. **Migration.** A database at V14 with live runs (`READY`, `RUNNING`, `DEAD`, delayed retries) migrates; old
    rows are claimed under `default`; a requeue of an old dead task works; `NOT VALID` checks reject bad new
    rows.
16. **Plan.** `ClaimPlanIT` for the fair query with 1 and 64 tenants, analyzed statistics: the plan shape of the
    table above (index names, no sequential scan of `task_instance`, the one-time filter skipping `running`
    with one tenant), and a buffer bound per claim.
17. **HA.** With two API replicas, killing the leader does not change claim behaviour (fairness test 9 keeps its
    bound across the handover); two overlapping samplers leave a readable series.
18. **Sampler.** Counts capped per lane; retention deletes; a tenant with only running tasks is sampled.
19. **Web.** Unit tests for the fair-share computation of the overview; Playwright: the Scheduling page shows two
    tenants under load, a weight edit takes effect in the table, the runs list filters by tenant, the start run
    panel sends tenant and priority.

## Cost gates

Measured with `scripts/bench.sh --gate` and `scripts/bench/compare.sh`, method as in `scripts/bench/method.md`
and ADR 0009, unchanged: same host, baseline `main` measured just before with `scripts/bench/baseline.sh`, five
repetitions for the throughput cases after a 2,000-task warm-up per worker count, idle poll backoff bounded at
200 ms for both, medians. Every existing case runs in one tenant (one workflow per case), so it measures the
added cost of the fair claim where it buys nothing.

Throughput and waiting (relative to `main`):

- **Throughput**: 2,000 and 8,000 `echo` tasks and 16 concurrent runs, 1 and 8 workers: every median at least
  90 % of `main`.
- **Waiting** (probe run, 8 workers, 8,000 tasks): `Lock` share at most +2 percentage points, `LWLock` share at
  most +5 percentage points.
- **Rare paths** (wide promotion of 2,000 children, cancel and requeue of a 10,000-task run): at most 125 % of
  `main` (the new index takes an entry for every row promoted or requeued into `READY`).
- **Spread**: 2,000 `echo` tasks as 64 runs of 64 workflows, 8 workers (64 tenants on the branch, 64 workflows
  in one FIFO on `main`): at least 85 % of `main`. This case pays for the lanes by design; its threshold is lower
  than the others' and stated here, not adjusted afterwards.
- **Claim cost** (report the worker histogram `flowyard_claim_duration_seconds`, scraped like the completion
  timer): p99 at most 5 ms in the spread case; p50 and p99 of the single-tenant probe run reported against `main`.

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
  after the first claim to 1 s before the first of them stops being backlogged, A's share of slot-seconds is
  within 0.75 +/- 0.05.
- **F3 four tenants**: weights 1, 1, 2, 4, 4,000 tasks each, created together. Over the same kind of window,
  Jain's index of `measured share / fair share` is at least 0.98, and every tenant is within 15 % of its fair
  share.
- **F4 convergence**: in F1, the time from B's creation until B holds at least 90 % of its fair slot count (from
  the task intervals, at 100 ms resolution) is at most 1.5 s (task duration plus poll interval plus margin).
- **F5 priority**: one tenant with a backlog of 5,000 priority 5 tasks; a run of 100 priority 9 tasks created 3 s
  later: its queue wait p99 at most 1 s.
- **F6 pool utilisation**: in F2, busy slot-seconds divided by (64 x window) at most 3 percentage points below
  `main`'s same scenario. This is the gate on the slack (empty claims while work is available).

Report only: WAL bytes per task (the new index entries), the size of `ix_task_instance_ready_fair` at the end of
the probe run, `flowyard_claim_retries_total`, lanes walked per claim in the spread case.

`gate.sh` gains the spread case and the fairness scenarios (run when `scheduling_tenant` exists, otherwise
`n/a`); `compare.sh` gains absolute gate kinds (`max`, `min`, `band`) for them. The rare-path SQL in `gate.sh` is
unchanged, since none of those statements changes.

If a gate is missed: record the figures. The levers, in order: drop `ix_task_instance_ready` (the `fifo` policy
then reads the fair index in a slower plan, acceptable for a fallback); count running rows only for the tenants
`quota` could choose; cache weights in the worker for a second; walk lanes from a rotating start with a cap
(bounded cost, fairness only among the lanes walked). A lock or a shared counter in the claim is not a lever.

## Invariants kept

- ADR 0001/0002: one statement, never waits, fresh lease token, every later write fenced.
- ADR 0004 I1 to I7, ADR 0006 I8 to I10: no statement other than the claim changes; the claim locks the same kind
  of rows the same way.
- ADR 0005: no event changes; one new event type.
- ADR 0007: the claim needs no leader; the new loop is leader-only and safe when two leaders overlap.
- ADR 0008: at most one run per slot or delivery, unchanged; the new failure reason is an ordinary `FAILED`
  firing.
- ADR 0009: same entries, same order guarantees; `RUN_CREATED` gains a field.

## Decisions on open questions

| # | Question | Decision |
|---|---|---|
| D1 | What is the fairness key? | A free tenant label on the run, default the workflow name; copies on task rows for the index. |
| D2 | What is shared fairly? | Slots (running tasks), not tasks per second: duration-neutral and what the pool actually is. |
| D3 | Where is fairness computed? | In every claim, from the rows. No dispatcher, no counters, no leader. |
| D4 | Priority across tenants? | No. Priority orders a tenant's own work only. |
| D5 | Priority scale | 0 to 9, default 5, strict within a tenant, no aging. |
| D6 | Concurrency caps | Not in M5; see Alternatives. |
| D7 | Can priority change on a live run? | Not in M5. |
| D8 | Rows from before the migration | Tenant `default`, priority 5, no backfill. |
| D9 | Old index | Kept for `fifo`; first lever if throughput misses. |
| D10 | Unbounded tenants | Bounded by tenants with running runs (256), soft, checked at run creation. |
| D11 | Can a webhook caller choose its tenant? | No; only the trigger's configuration. |
| D12 | Chart data | Leader sampler into an unlogged table, one hour; no Prometheus dependency for the dashboard. |
| D13 | Rollback | `claim-policy: fifo` on the workers; the schema is additive and stays. |
| D14 | Empty claims from `SKIP LOCKED` | Slack 16 per lane and one immediate repeat with eight times the slack; gated by F6. |

## Consequences

- One tenant can no longer hold back every other: a new backlogged tenant gets slots within a poll interval and
  its share within about a task duration. Weights let an operator say how the pool is split.
- Within one tenant nothing changes: same order as today, now with optional priority.
- Every claim does more work: about two index descents per lane and, with several tenants open, one visit per
  running task. The commit-bound throughput should not notice; the gates decide.
- Each transition into `READY` writes one more index entry; task rows grow by a short text and a smallint.
- No preemption, no caps: a tenant that already holds the pool with long tasks keeps it until those finish, and
  downstream rate limits are still the handler's job.
- The claim statement is far longer than today's, and its plan matters; `ClaimPlanIT` and the M9 view guard it.

## Alternatives considered

- **Per-tenant virtual time (stride scheduling, start-time fair queuing)** with a pass counter per tenant advanced
  by each claim: exact and cheap to read, but every claim writes the tenant row and holds it to commit, so the
  claims of one tenant serialise through a WAL flush each. That is the shared-row write ADR 0004 removed from
  completions, moved to the claim.
- **A dispatcher on the leader** that assigns tasks to workers or feeds per-tenant queues: one more hop, a
  single point whose handover stops all work, and a leader whose correctness would matter, against ADR 0007.
- **Per-tenant worker pools** (workers configured with the tenants they serve): isolation, but idle capacity of
  one pool cannot help another, and every new tenant is a deployment change. Worker affinity may come later as a
  routing feature; it is not the fairness mechanism.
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
- **Weighted random choice** (lottery scheduling, `ORDER BY` a random draw scaled by weight): probabilistic
  shares, no index order, cost that grows with the backlog.
- **Round-robin over tenants** ignoring running counts: unfair as soon as task durations differ.
- **Deficit round-robin inside each worker**: each worker sees only its own claims, so with several workers the
  pool as a whole is not fair.
- **Fairness in tasks per second**: rewards tenants with short tasks with more of the pool.
- **Preemption** (stop an over-served tenant's running task): side effects already happened, the attempt would be
  wasted, and the at-least-once contract gets worse.

## Open points to check at implementation

- That PostgreSQL 16 accepts the outer reference in `LIMIT q.k + :slack` inside the lateral subquery as written
  (otherwise `LIMIT :limit + :slack` with the `row_number` filter applying the quota).
- The plan of `picked`: sort of the candidates on the outer side of the nested loop, so the primary-key probes
  stop at the limit.
- The planner's row estimates for the recursive `lanes` CTE with 1 and 256 lanes; whether a fixed estimate
  (a `LIMIT` on the recursion) is needed to keep the rest of the plan stable.
- The one-time filter on `running`: that it is planned as an InitPlan evaluated once, not per row.
- Whether the slack of 16 suffices for 16 workers on the benchmark host (test 10 and F6).
- Whether the bench's spread case needs a longer warm-up for 64 workflows.
