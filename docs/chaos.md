# Chaos actions

Flowyard can break itself on purpose, so the recovery paths of the [execution model](execution-model.md) can be
watched instead of only read about: kill a worker in the middle of a task, or stall the database for a few seconds,
and see the lease expire, the reaper hand the task to another worker and the run finish anyway.

Chaos is a demo and test feature. It is **off by default** and must never be enabled in production.

## Turning it on

Set `FLOWYARD_CHAOS_ENABLED=true` on the API **and** on the workers (property `flowyard.chaos.enabled`).
`docker-compose.yml` passes the variable through to both and defaults it to `false`:

```sh
FLOWYARD_CHAOS_ENABLED=true docker compose up -d --build --wait --scale worker=2
```

- API off: every request below `/chaos/` is `404` (any verb, any parameters: a filter answers before routing, so
  the actions cannot even be discovered), `GET /chaos` returns `{"enabled": false, ...}` and the dashboard hides the
  chaos controls. The API logs a warning at startup while chaos is on.
- Worker off: the worker never reads the chaos tables and cannot be killed through the API. It does not appear in
  the list of live workers either.
- The API ignores `FLOWYARD_CHAOS_ENABLED` when it runs without a token (`FLOWYARD_ALLOW_ANONYMOUS=true`): chaos is
  never available without authentication.

## Actions

All routes require the operator token like every other route ([api.md](api.md#chaos)).

### Kill a worker: `POST /chaos/workers/{workerId}/kill[?incarnation=<uuid>]`

A kill targets one **incarnation** of a worker: every worker process draws a random id when it starts. A restarted
worker usually keeps its worker id (in docker it is `<hostname>-1` again) but always gets a new incarnation, so a kill
never carries over from the killed process to the one that replaces it. Without `incarnation` the kill targets the
worker id's current live incarnation; with it, only that one (`404` when it is not the live one any more).

The API writes a single-use command for that worker id and incarnation into `chaos_command` (migration
`V10__chaos.sql`), removes the incarnation's row from the live workers in the same transaction, and answers `202`.
Every worker with chaos enabled runs a small poller on its own database connection (outside the pool, so the pool
sizing for heartbeats is untouched) that, every 500 ms, runs one statement on the table's primary key:

```sql
DELETE FROM chaos_command WHERE worker_id = ?
RETURNING kind, incarnation = ? AS mine, expires_at > now() AS live
```

A command is consumed by the first poll for that worker id whether it is carried out or not; one that is older than
30 s, or meant for another incarnation, is dropped without effect. A valid one makes the worker call
`Runtime.getRuntime().halt(137)`: no shutdown hooks, no graceful
stop, no lease release, the same as `kill -9`. Its tasks stay `RUNNING` until their lease runs out and the lease
reaper hands them to another worker ([execution-model.md](execution-model.md#lease-reaper)), so a reclaim takes up
to one lease (30 s by default) plus one reaper interval. With compose's `restart: unless-stopped` the halted container
is started again by Docker (exit status 137).

No Docker socket is involved anywhere: the worker halts itself on request.

Only live workers can be targeted. Every 5 s a worker's poller upserts its id and incarnation into `chaos_worker`
(not while a kill for it is pending, and a worker that halts removes its own row); a worker that reported within the
last 15 s is live. `GET /chaos` lists them with `incarnation` and `busySlots`, the number of tasks they hold a live lease on. An unknown or stale id is `404`, and
so is a second kill of a worker that was just killed: it is no target until its restart reports a new incarnation,
which can then be killed by a new request. Repeated kills therefore cannot keep a worker in a crash loop.

### Stall the database: `POST /chaos/database/stall?seconds=5`

`seconds` is 1 to 15 (default 5). The API answers `202` at once and then, on a dedicated connection outside its
pool (`application_name` `flowyard-chaos`):

1. terminates every backend of the database whose `application_name` starts with `flowyard-worker` and that belongs
   to the API's own role (`pg_terminate_backend`); the workers see their connections drop;
2. takes `LOCK TABLE task_instance IN ACCESS EXCLUSIVE MODE` (waiting at most 5 s for it);
3. holds it for `seconds` (`pg_sleep`) and rolls the transaction back.

While the lock is held every claim, heartbeat, completion and the reaper wait (statements that wait longer than the
worker's 10 s socket timeout fail and are retried). The 15 s bound keeps this a stall and not an outage: it is
below the time a worker goes without a successful renewal before it gives a lease up (lease minus heartbeat interval,
20 s with the defaults), so most running tasks keep their leases. A task whose last renewal came just before the
stall can still run out of that margin; the worker then gives the lease up and the task is retried, which is the
recovery path the demo is about, not a loss. The hold is bounded by the database too
(`pg_sleep`, `statement_timeout` of `seconds + 10` s); if the API dies mid-stall its connection closes and the lock
is released. Only one stall runs at a time across every API replica (`409` while one is in progress): the stall's
connection holds the session advisory lock `(1179408708, 2)` from before the request is accepted until the stall
ends. The stall never touches the control plane's election connections and the leader's probe does not read
`task_instance`, so a stall does not cause a failover; it runs on the replica that accepted it, leader or not.

`GET /chaos` keeps answering during a stall: `stallInProgress` is `true` from the accepted request until the lock
is released, on every replica (it asks `pg_locks` whether some session holds the stall lock; the database clears it
when the stalling replica dies), and `busySlots` is `null` (counting them would wait for the lock; the worker list itself comes from
`chaos_worker`, which the stall does not lock).

A stall also blocks the API's own requests that touch `task_instance` (run and task reads, run creation, cancel),
each holding a pooled connection while it waits. So do the leader's loops that read it (reaper, sweep, gauges, sampler, and
triggers or pruning when due): each runs on its own thread, so they take four to six connections at once. Under traffic the API's pool (10 connections) can be used up, and
then unrelated routes, including `/workflows` and health, wait too, for at most the stall's length. This is bounded
and recovers when the lock is released; it is part of what a stall demonstrates. (A short `statement_timeout` for
read routes would turn the wait into errors instead; it is not worth it for a demo feature.)

The worker side needs nothing special: pooled connections that were terminated are replaced by the pool, a failed
claim hands back what it might have claimed, and heartbeats retry ([execution-model.md](execution-model.md)).

## Events and timeline

Every accepted action is a row in `chaos_event` (`id`, `kind`, `target`, `seconds`, `ts`); a trigger writes a
`chaos.injected` event into the event outbox in the same transaction, so it reaches every open event stream (also
streams filtered on one run, since it has no `runId`):

```
event: chaos.injected
data: {"id":3,"kind":"worker.kill","target":"worker-7f3a","seconds":null,"ts":"2026-12-08T10:15:30.123Z"}
```

`kind` is `worker.kill` or `database.stall`; `target` is the worker id or `task_instance`. The recovery that follows
is visible in the existing events: the reclaimed task's `task.state_changed` `RUNNING -> READY` with the
`lease expired on worker ...` error, its next `READY -> RUNNING` on another worker, and `run.finished`.
`GET /chaos` returns the latest 50 chaos events for the dashboard's timeline; rows older than 7 days are removed.

## Abuse resistance

The actions are destructive by design, so they are fenced in on every side:

| Threat | Defence |
|---|---|
| Anyone on the network triggers chaos | Operator token required (default deny filter); chaos is never on without a token (anonymous mode disables it); off by default. |
| Chaos left on by accident | Off unless `FLOWYARD_CHAOS_ENABLED=true` on both API and workers; loud startup warnings on both. |
| Flooding actions (restart loops, permanent stall) | At most one accepted action per 2 s per deployment, across every API replica (`FLOWYARD_CHAOS_MIN_INTERVAL`): the action's transaction takes the advisory lock `(1179408708, 3)` and refuses when `chaos_event` has an event newer than the interval, `429` with `Retry-After` beyond; refused requests roll back and do not move the window. One stall at a time (`409`). |
| Long or unbounded stall | `seconds` must be 1 to 15 (`400` otherwise); enforced again in the database by `pg_sleep` and `statement_timeout`; the lock dies with the API's connection. |
| Arbitrary targets or SQL injection | Targets are fixed: a worker id that must exist among live workers (1 to 200 characters, no control characters, bound as a parameter), or the task table. No action takes SQL, a table name, a host or a signal. |
| Killing other processes or containers | No Docker socket; the API cannot reach any process. Only a worker that runs the poller (chaos enabled on it) can be told to halt, and it halts only itself. |
| Terminating unrelated database sessions | Only backends with an `application_name` starting with `flowyard-worker` and the API's own role are terminated; a non-superuser cannot signal other roles' backends anyway. |
| Stale or replayed commands | Commands are single use (deleted when read) and expire after 30 s; a new command for the same worker replaces the old one. |
| Repeated kills keeping a worker down | A kill targets one incarnation; the restarted process has a new one and drops commands meant for its predecessor; a killed incarnation leaves the live list at once (second kill `404`). |
| Poller cost when chaos is off | None: the poller is not created. When on: one indexed statement per 500 ms and one upsert per 5 s, on one connection. |
| Direct database writes | API and workers share the runtime role (`flowyard_app`), which has full row access to the `chaos_*` tables: anyone holding the application's database credentials (for example a compromised worker) can queue a halt for a worker or write a `chaos_event`, without the token, the rate limit or the API's switch. Accepted for a demo feature that is off by default (workers without chaos never read the table), and such a party can already change every task. The hardening path is a separate role for the API's chaos writes, with workers allowed only to delete their own commands and upsert their presence. |

## Settings

| Property | Environment | Default | Where |
|---|---|---|---|
| `flowyard.chaos.enabled` | `FLOWYARD_CHAOS_ENABLED` | `false` | API and worker |
| `flowyard.chaos.min-interval` | `FLOWYARD_CHAOS_MIN_INTERVAL` | `2s` | API |
| `flowyard.chaos.command-ttl` | - | `30s` | API |
| `flowyard.chaos.worker-liveness` | - | `15s` | API |
| `flowyard.chaos.poll-interval` | - | `500ms` | worker |
| `flowyard.chaos.report-interval` | - | `5s` | worker |

## Tests

`ChaosIT` (in-process workers) covers the worker list, a kill command reaching exactly its worker once, the
`chaos.injected` event on a run-filtered stream, a restarted worker (same id, new incarnation) that ignores the kill
meant for its predecessor, unknown ids, bounds, the rate limit and a stall that terminates the workers' connections
while `GET /chaos` keeps answering and a run still succeeds. `ChaosServiceDisabledIT` checks that the service refuses
actions with chaos off even for a worker that reports itself. `ChaosContainerIT` (tag `container`) runs two real worker
processes: the kill command makes the one running a task exit with status 137 within about a second, the other one
takes the task over after the lease expires and the run succeeds; a stall then cuts the survivor's connections and it
finishes another run. `ClaimPlanIT` checks that chaos is off by default and that every `/chaos/**` request is then
`404`. `ChaosCommandPollerIT` (worker) covers single use, expiry, other incarnations and a failing database.
