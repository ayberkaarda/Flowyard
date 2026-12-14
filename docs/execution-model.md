# Execution model

Workers pull work from PostgreSQL; there is no broker. All SQL that changes execution state lives in
`common` (`ExecutionSql`), and the rules built on it are implemented once in `common` as well: the retry
policy (`AttemptFailures`), the lease reaper (`LeaseReaper`) and the dead-letter requeue (`DeadLetters`).
Workers and the API use the same classes, so a failure means the same thing wherever it is detected.

## Claim

Each worker runs one claim loop with `concurrency` slots (default 8). Whenever slots are free it claims up
to that many tasks in a single statement:

```sql
WITH candidates AS MATERIALIZED (
    SELECT id FROM task_instance
    WHERE state = 'READY' AND available_at <= now()
    ORDER BY available_at
    LIMIT :limit
    FOR UPDATE SKIP LOCKED)
UPDATE task_instance t
SET state = 'RUNNING', worker_id = :workerId, lease_token = gen_random_uuid(),
    lease_until = now() + :leaseMillis * interval '1 millisecond', attempt = t.attempt + 1
FROM candidates c
WHERE t.id = c.id AND t.state = 'READY'
RETURNING ...
```

`SKIP LOCKED` lets concurrent claimers pass over rows another transaction is claiming instead of waiting
for them or getting them too, so a task is handed to one worker only. Each claimed task runs on its own
virtual thread. When a claim returns nothing the loop waits `poll-interval` (default 200 ms), doubling
up to `max-poll-interval` (default 2 s) while the queue stays empty; any claimed task resets the wait.

The candidates are picked in a `MATERIALIZED` CTE, which PostgreSQL evaluates exactly once, so the `LIMIT`
holds whatever plan the planner chooses (an `IN (subquery ... LIMIT n)` can be re-scanned by a semi-join and
claim far more rows than asked for). The claim loop still checks the result: should a claim ever return more
rows than it has free slots, it runs only as many as there are slots, hands the rest back with a fenced
release and keeps claiming.

A claim call that fails may still have committed (the reply was lost to a connection reset or a socket
timeout). Before it claims again, the loop hands back every task leased to its worker id that it is not
running, with the attempt taken back, instead of leaving them `RUNNING` until the reaper counts their lease
as expired.

### Attempt accounting

`attempt` is the number of counted attempts, including the one running now: run creation stores `0`
("never started") and every claim adds one, so a handler always sees `attempt >= 1` and log lines are
tagged with the execution that wrote them. Only real attempt failures spend the budget:

| Event | Counted |
|---|---|
| Handler throws (any exception or error, including `OutOfMemoryError`), unknown handler, invalid input | yes |
| Attempt runs longer than `timeoutMillis` | yes |
| Outcome the database rejects (for example an output with a NUL character) | yes |
| Lease expires (worker crashed, was killed or lost the database while the task ran) | yes, by the reaper |
| Release on shutdown | no: the release takes the claim's increment back |
| Release because the database was failing while recording a success | no, up to 3 times in a row; the 4th time it counts |
| Claim whose reply was lost, or that was too old to start | no |

A release that does not count sets `attempt = attempt - 1` in the same fenced update, so a stored `attempt`
never exceeds `max_attempts` and a dead letter always reports `attempts <= maxAttempts`. A released
attempt and the attempt that follows it share a number in the task log. An expired lease always counts: the
reaper cannot tell whether the handler had started, and it may have had side effects. A requeue from the
dead-letter queue resets `attempt` to `0`.

## Heartbeats

The handler runs on its own virtual thread; the task's thread supervises it. Every `heartbeat-interval`
(default 10 s) it renews the lease:

```sql
UPDATE task_instance SET lease_until = now() + :leaseMillis * interval '1 millisecond'
WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'
```

A task can therefore run far longer than `lease-duration` (default 30 s) without being reclaimed. The
heartbeat interval must be shorter than half the lease (the worker refuses to start otherwise).

- **Renewal updates no row**: someone else owns the task now (the reaper reclaimed it, or it was claimed
  again). The handler is interrupted and its result discarded.
- **No renewal succeeded for `lease - heartbeat interval`** (database unreachable, a hung connection): the
  worker gives the lease up one heartbeat interval before it can expire, interrupting the handler and
  discarding its result, so the handler is stopped before the reaper can hand the task to another worker.
  Each renewal runs on its own thread and the supervisor judges this on its own clock (measured from the
  start of the last successful call), so a call that never returns cannot stall it.

The first lease window, and the attempt timeout, are measured from the moment the claim was sent, not from
the handler start: the lease the claim wrote can be no older. Nothing blocks the handler start on the
database: the `attempt N started on worker W` line is written asynchronously (later lines of the attempt
wait for it, so the task log keeps its order). If a task's claim is already `lease - heartbeat interval` old
when its thread starts, it is handed back without running.

Database calls are bounded as well: the worker's pool uses a 5 s connection timeout and the PostgreSQL
driver a 5 s connect and 10 s socket timeout (`FLOWYARD_DB_CONNECTION_TIMEOUT`,
`FLOWYARD_DB_CONNECT_TIMEOUT_SECONDS`, `FLOWYARD_DB_SOCKET_TIMEOUT_SECONDS`), all below the default lease.
The pool must hold `2 x concurrency + 1` connections (a heartbeat and a handler log write per slot, plus
the claim) so heartbeats never wait behind log writes; the worker fails at startup with a message naming
`FLOWYARD_DB_POOL_SIZE` when it is smaller (default pool 20 for the default concurrency 8).

A renewal is allowed while the lease is expired but not yet reaped: the lease belongs to its holder until
someone else takes it. The reaper re-checks expiry under the row lock, so either the heartbeat or the reaper
wins, never both.

## Attempt timeout

Each task has `timeoutMillis` (default one hour). When an attempt runs longer, its worker interrupts the
handler and records a failed attempt with reason `ATTEMPT_TIMEOUT`, which goes through the retry policy like
any other failure. A handler that ignores interrupts keeps its virtual thread, and its worker slot, until it
returns, so such handlers can never pile up beyond `concurrency`; the worker logs an error meanwhile. It
cannot change anything any more: its result is never recorded and its log lines are fenced. Its retry may
already run elsewhere, so side effects it still has are duplicated (at-least-once).

For remote workers of the worker API ([polyglot-worker.md](polyglot-worker.md)) the server enforces the timeout
itself as well: a heartbeat after `started_at + timeoutMillis` records `ATTEMPT_TIMEOUT` instead of renewing the
lease, and a `complete` that arrives more than one heartbeat interval after the deadline is recorded as a timeout.
Their releases (shutdown, a claim too old to start, tasks a reconciling claim hands back) go through the same rule as a success that could not be recorded:
`release_count` goes up, the task waits 500 ms, 1 s, 2 s, ... and the fourth release since the last counted attempt is
a failed attempt. The Java worker's own shutdown release stays as it is.

## Fencing

Every write after the claim carries the lease:

```sql
... WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'
```

If it updates no row, the worker no longer holds the lease (the task was reaped, released or claimed again
with a new token). The worker then discards its result, rolls back and logs a warning; a stale worker can
never overwrite the outcome of the current lease holder.

Task log lines are fenced too. They are inserted only while the writer's lease token and attempt number are
still the task's:

```sql
INSERT INTO task_log (task_instance_id, attempt, level, message)
SELECT t.id, t.attempt, :level, :message FROM task_instance t
WHERE t.id = :id AND t.lease_token = :leaseToken AND t.attempt = :attempt
```

Retrying, dead-lettering, reaping and releasing all clear the token, so a worker that lost its lease cannot
append lines to the next attempt's log. A success keeps the token, so the worker can still log
`attempt N succeeded` after it.

## Completion and promotion

A successful completion takes no run lock ([ADR 0004](adr/0004-completion-without-run-lock.md)), so
completions of independent tasks of one run do not wait for each other. The one exception is the completion of a
fan-out source, which takes it first ([Fan-out materialisation](#fan-out-materialisation)). It is one transaction
of three statements:

1. lock the task's own row and all of its direct children, in ascending `id`, in one statement
   (`SELECT ... ORDER BY id FOR NO KEY UPDATE`);
2. the fenced update to `SUCCEEDED` with the output (no row: the lease was lost, roll back);
3. promote the `PENDING` children whose parents have all succeeded (`READY`, `available_at = now()`).

Co-parents of one child serialize on the child's row: whichever obtains it last runs its promotion with a
snapshot taken after the others committed (READ COMMITTED takes a new snapshot per statement), sees every
parent `SUCCEEDED` and promotes. That is why the promotion is a separate statement after the lock.

After the commit the worker checks, in its own statement, whether every task of the run has succeeded and if
so marks the run `SUCCEEDED` with `finished_at`. Inside the transaction two last finishers would each still
see the other running; after the commit the later one sees both. The check is skipped when the task has
children, static ones or fan-out children it just created (they cannot have succeeded yet). A worker that dies
between the commit and the check leaves the
run `RUNNING` with all tasks done; the safety sweep finishes it within one sweep interval. A failure is
handled by the retry policy below.

Lock order, for every writer: the run row first (only last-attempt failure, cancel, requeue, the sweep and a
completion that materialises a fan-out take it), then task rows of the run in ascending `id` in one locking
statement (later statements change only those rows, the run row, or rows the transaction inserted itself), and
single-row writers (heartbeat, release, retry, log line, finish check) hold nothing else while they wait. The
claim uses `SKIP LOCKED` and never waits. No transaction asks for the run row while holding a task row, or for a
lower `id` than one it holds, so no wait cycle can form. Both the worker and the API check at startup that their transactions run at
READ COMMITTED, which the promotion argument needs: a wrong level stops startup. A database that cannot be
reached yet is retried with backoff (1, 2, 4, 8 s); if it is still unreachable the process starts and checks again
in the background every 10 s until the database answers, and exits with status 1 if the level is wrong then. The
check reads the datasource default (`transaction_isolation` of a new transaction), which is what every execution
transaction runs at: no code overrides the level per transaction (no `TransactionTemplate#setIsolationLevel`,
`@Transactional(isolation = ...)` or `SET TRANSACTION` with another level; the only explicit level, on workflow
registration, is READ COMMITTED itself).

Each attempt writes `attempt N started on worker W` and its outcome to `task_log`; handlers add their own
lines through the context logger. Log writes are best effort: a line that cannot be written (after retries)
is dropped with a warning and never fails the task.

## Fan-out materialisation

A task that is the source of a fan-out ([workflow-definition.md](workflow-definition.md#fan-out-and-fan-in),
[ADR 0006](adr/0006-dynamic-fan-out.md)) carries the fan-outs on its row (`task_instance.fan_out`, written at run
creation with the limits in force then). Its claim returns them, and its success creates the children in the same
transaction, so there is no state in which the source has succeeded and its children do not exist:

0. **Plan, before any transaction** (`FanOutPlanner`, pure): read the array at `path` from the output, render each
   child's key (`resize[3]`), input and idempotency key. No array, more than `maxItems` items, a rendered input
   over `max-input-bytes` or with a NUL character, or a missing item member fails the attempt (`HANDLER_ERROR`,
   message `fan-out 'resize': ...`) under the normal retry policy; a deterministic problem ends in the dead-letter
   queue, where a requeue starts the source over.
1. Lock the run row.
2. Lock the source and its direct children in ascending `id` (unchanged; the joins are among them through the
   structural edge `from -> join` created with the run).
3. The fenced update to `SUCCEEDED`, which also sets `fan_out_expanded_at`. No row: lease lost, roll back, nothing
   created.
4. Per fan-out, three statements whatever the item count: insert the children (`READY`, `attempt` 0, the
   template's handler and retry settings, the source's trace context, `fan_out_key`/`fan_out_index`), insert the
   edges (`source -> child`, `child -> join`), insert one `run.graph_extended` row into the event outbox; plus a
   log line on the source (`fan-out 'resize': 12 tasks created`).
5. Promote the children of the source (unchanged): it sees the new edges, so a join with at least one child stays
   `PENDING`; with an empty list it becomes `READY` here.
6. Commit, then the finish check, skipped when the task has a static child or created at least one.

A transient error retries the whole transaction. A crash or error after step 3 rolls everything back: the source
stays `RUNNING`, no child, edge or event exists, and the reaper or the worker's failure path takes over as for any
lost completion. Two completions of one source (a stale lease and the current one) serialize on the run row; the
second finds the fence gone and creates nothing.

Children are born `READY` with one parent that succeeded in the same commit and are ordinary tasks from then on:
claim, heartbeat, retry, dead letter, reaper, cancel and requeue treat them like any task. A join is promoted by the
last child to succeed (children of one fan-out with a join therefore complete one at a time, serialized on the
join's row); a `DEAD` child makes the joins `UPSTREAM_FAILED` and the run `FAILED`, and its requeue turns them back
to `PENDING`. A database check (`ck_task_instance_fan_out_expanded`) refuses to mark a source `SUCCEEDED` without
`fan_out_expanded_at`, so a worker that does not materialise (one from before this change) fails loudly instead of
promoting a join over children that were never created. Upgrade workers before registering a fan-out.

**Why the run lock.** Cancel, requeue and the sweep lock "every open row of the run" and then update them. Without
the run lock a cancel could lock the run's rows while the source's completion is uncommitted, and its update (a new
snapshot) would then also change the children that completion committed, rows it never locked, taking their locks
late and in scan order. A worker that claimed such a child meanwhile and completes it holds the child and waits
for the join, which the cancel locked: a deadlock the ascending-`id` rule cannot prevent, because the rows did not
exist when the cancel ordered its locks. With the run lock first, the path that creates rows and the paths that
lock all open rows are serialized by the run row: either the cancel runs first (the completion then waits holding
nothing, and its fenced update matches no row) or it locks after the children are committed and locks them in
order. The completion asks for the run row while holding no task row, so the order above is intact. Completions of
children, joins and every task without a fan-out stay lock-free.

**Fan-in.** When a join is claimed, the worker loads the outputs of its fan-outs' children (in index order, without
locks: the join is `RUNNING`, so every child has succeeded) and hands them to the handler as `TaskContext.fanIn`;
the built-in `collect` returns them. Above `max-fan-in-bytes` (stamped on the join at run creation) the outputs are
left out and marked `truncated`.

## Retry policy

A failed attempt has one of three reasons:

| Reason | Detected by |
|---|---|
| `HANDLER_ERROR` | The worker: the handler threw (including invalid input and a handler missing on the worker). |
| `ATTEMPT_TIMEOUT` | The worker: the attempt ran longer than `timeoutMillis`. |
| `LEASE_EXPIRED` | The lease reaper: the worker stopped heartbeating (crash, `kill -9`, partition). |

All three go through `AttemptFailures.record`, in one transaction. An unlocked read of the attempt number
fenced by the lease token (for one token it never changes) picks the path. A retry locks only the task row;
the last attempt locks the run row first, then the task and all of its transitive descendants in ascending
`id`. Either path re-checks under its locks that the caller still holds the lease (and, for the reaper, that
the lease is still expired), then:

- **Attempts left** (`attempt < max_attempts`): the task goes straight back to `READY` with
  `available_at = now() + backoff`, its lease and worker cleared and the error kept as the last error. No
  `FAILED_RETRYABLE` row state is written: the retry is a single `RUNNING -> READY` change, and the
  failure is visible in `error` and in a `WARN` task log line
  (`attempt 1 of 3 failed (HANDLER_ERROR): ...; retry in 1234 ms`).
- **Last attempt**: the task becomes `DEAD`, a `dead_letter` row records the reason, the last error and the
  attempt count, every transitive descendant that has not started becomes `UPSTREAM_FAILED` and the run
  becomes `FAILED`. Tasks in independent branches that are already `READY` or running still finish.

The backoff is exponential with full jitter (`Backoff.fullJitterMillis`):

```
delay = random(0, min(maxBackoffMillis, backoffMillis * 2^attempt))
```

where `attempt` is the attempt that just failed (1 for the first execution). With the defaults (1 s base,
60 s cap) the windows are 0-2 s, 0-4 s, 0-8 s, ... up to 0-60 s. Drawing from the whole window spreads out
tasks that failed together (for example because a dependency was down) instead of retrying them in
lockstep. `maxAttempts`, `backoffMillis`, `maxBackoffMillis` and `timeoutMillis` come from the workflow
definition and are copied to each task instance at run creation.

## Lease reaper

The control-plane leader runs the reaper every `flowyard.scheduler.reaper-interval` (default 5 s). It reads `RUNNING` tasks
with `lease_until < now()` (oldest first, `reaper-batch-size` per query, at most `reaper-max-batches` queries
per pass) and records a `LEASE_EXPIRED` failure for each in its own transaction, re-checked under lock. A
task that cannot be reaped (an error in its transaction) is logged and skipped, so it never blocks the others.
An expired lease therefore counts as a failed attempt: the task is retried after backoff, or dead-lettered
when it was the last attempt. A crashed worker's task is back in the queue at most one lease plus one reaper
interval plus the leader handover time ([Control plane](#control-plane)) after the worker's last heartbeat (plus its
backoff). With a healthy leader the handover time is zero.

Only the leader reaps; the pass asks before every batch and every task whether the leader's term is still current
and stops otherwise. Two replicas that both act as leader for a moment are still safe: every reclaim is fenced by the
lease token and re-checked under the row lock, so the second one finds the token gone (`LEASE_LOST`) and writes
nothing. The reaper is also the backstop for tasks a live worker could neither complete nor release.

## Dead-letter queue

`GET /dlq?page=0&size=20` lists dead-lettered tasks, newest first (`size` at most 100):

```json
{"items": [{"task": {"id": "...", "key": "load", "handler": "fail.randomly"},
            "run": {"id": "...", "state": "FAILED"},
            "workflow": {"name": "nightly", "version": 2},
            "reason": "HANDLER_ERROR", "lastError": "RandomFailureException: random failure (p=1.0, ...)",
            "attempts": 3, "maxAttempts": 3, "movedAt": "2026-12-08T10:15:30.123Z"}],
 "page": 0, "size": 20, "total": 1}
```

`POST /dlq/{taskId}/requeue` gives the task a fresh start, in one transaction under the run lock, which then
locks every task of the run that has not succeeded in ascending `id`:

- the task becomes `READY` with `attempt = 0`, `available_at = now()`, error and lease cleared;
- its `dead_letter` row is deleted and a task log line records the requeue;
- its `UPSTREAM_FAILED` descendants become `PENDING` again, except those that also depend on another task
  that is still `DEAD` (they stay `UPSTREAM_FAILED` until that one is requeued as well);
- the run is re-opened (`RUNNING`, `finished_at` cleared) unless another task of it is still `DEAD`, in which
  case it stays `FAILED` until the last dead task is requeued.

The response is `200` with `{taskId, state, attempt, runId, runState}`. Requeueing a task that is not in
the dead-letter queue (never failed, or already requeued) is `409` problem+json, an unknown task `404`; a
repeated requeue is therefore harmless. The requeued task runs with its original retry settings. Log lines
of the new attempts reuse the attempt numbers from 1.

## Cancel

`POST /runs/{id}/cancel` (`RunCancellation` in `common`) runs in one transaction under the run lock, run row
first and task rows second like every other multi-row change of a run:

- a run that is `SUCCEEDED`, `FAILED` or `CANCELLED` is left alone (`409`);
- a run whose tasks have all succeeded, but whose worker has not run its post-commit finish check yet, is
  finished as `SUCCEEDED` instead (`409` as well): a cancelled run always has a task that did not succeed;
- every `PENDING`, `READY` or `RUNNING` task of the run is locked and becomes `CANCELLED` with its lease token and
  `lease_until` cleared (its `worker_id` stays, to show where it was running); finished tasks keep their state;
- a task that was `RUNNING` gets a `WARN` log line on its current attempt saying it was cancelled while running;
- the run becomes `CANCELLED` with `finished_at`.

Cancel takes effect at once in the database; a running handler is stopped by fencing, not by a message to the
worker. Its next heartbeat (at most one heartbeat interval later), log line or completion is fenced by the lease
token and updates no row, so the worker interrupts the handler and discards whatever it returns. The worker then
checks the task's state and logs `Task ... was cancelled; discarding ... result` instead of a lost lease. A side
effect the handler already started (an HTTP request in flight, or anything a handler that ignores interrupts still
does) may complete: cancel stops the workflow, it does not undo work.

Races are closed by the locks. A claim that locks a `READY` task first wins the row, the cancel waits for it,
re-reads the row (now `RUNNING`) and cancels it, fencing out the new attempt. A completion, failure or reaper pass
that comes second waits for the task row and finds the task no longer `RUNNING` with its token (`LEASE_LOST`,
nothing written). A completion that comes first has already promoted its children; the cancel re-reads them and
cancels them too; a fan-out source's completion and a cancel serialize on the run row, so the cancel either comes
first (nothing is created) or locks and cancels every child the completion created. The safety
sweep only touches `RUNNING` runs and `PENDING` tasks, so it never re-opens a cancelled run, and a dead-letter requeue
refuses tasks of a cancelled run.

## When the outcome cannot be recorded

Database writes retry transient errors up to three times; fencing makes a retry after an unseen commit
harmless. What happens next depends on why the write failed:

- **The database rejects the outcome** (an output containing a NUL character, which `jsonb` cannot store,
  or any other non-transient data error): running the task again would only produce the same outcome, so
  this is a failed attempt (`HANDLER_ERROR`, error `output could not be stored: ...`) under the retry
  policy: retry after backoff, then the dead-letter queue. Outputs are checked for NUL before the write.
- **The database is failing** (transient or resource failure while recording a success, after the three
  write retries, or a transaction that could not begin because no connection was free, or that could not
  commit): the worker releases the lease with a fenced update (`READY`, no worker, no token) and
  takes the attempt back, so the task runs again on some worker: execution is at-least-once, which is what
  idempotency keys are for. The release increments `task_instance.release_count` and delays the next claim
  (500 ms, 1 s, 2 s, ... up to 30 s). Once a task has been released this way 3 times since its last counted
  attempt, the next such failure is recorded as a failed attempt (`outcome could not be recorded after 4
  executions: ...`), so a write that keeps failing runs a task at most `4 x maxAttempts` times. A counted
  failure and a requeue reset `release_count`.
- **Recording a failure fails**: the task is released and the attempt stays counted.

Only when the release fails too does the task stay `RUNNING` until its lease expires and the reaper
reclaims it. Error texts are stored with control characters escaped, so a failure can always be recorded.

Anything a handler throws counts as a failed attempt, including `StackOverflowError`, other errors and
`OutOfMemoryError`. After an `OutOfMemoryError` the worker records the failure if it can and lets the error
propagate, so a handler that always exhausts the heap ends in the dead-letter queue instead of looping.

## Log text

Handler errors, task log messages and HTTP details come from task authors and remote servers. Before they
reach the worker log, `task_log`, `task_instance.error` or `dead_letter.last_error`, CR, LF and tab are
written as `\r`, `\n` and `\t`, and every other control character (C0, DEL, C1, U+2028, U+2029, lone
surrogates) as `\uXXXX` (`LogText` in `common`), so they cannot forge log lines.

## Safety sweep

The control-plane leader runs a sweep every `flowyard.scheduler.sweep-interval` (default 5 s,
`FLOWYARD_SCHEDULER_SWEEP_INTERVAL`). It re-applies, under the run lock and the locks of the run's open tasks
(ascending `id`), the rules a completion applies:
propagate `UPSTREAM_FAILED` below `DEAD` tasks, promote `PENDING` tasks whose parents have all succeeded,
and finish the run (`FAILED` if a task is `DEAD`, `SUCCEEDED` if all tasks succeeded). Every statement is
idempotent, so the sweep only repairs cases a worker missed (for example a worker that died between its
completion commit and the run finish check) and a run finished by either side changes state once. A run in the
middle of a fan-out has nothing to repair: the sweep sees only committed rows and edges, and children exist only
together with their source's success.

The work per pass is bounded. One query selects only runs that have something to repair: a `PENDING` task
whose parents all succeeded or one of whose parents failed, or a `RUNNING` run that is complete or has a
`DEAD` task. At most `sweep-batch-size` (default 200) such runs are visited, one short transaction each.
Runs that are simply in progress cost nothing beyond that query, and finished runs with leftover `PENDING`
tasks stop being candidates once those are marked. Disable the sweep and the reaper with
`flowyard.scheduler.enabled=false`. Two sweeps of one run (an overlap of leaders) serialize on the run row; the second
changes nothing.

## Control plane

The API may run as several replicas ([ADR 0007](adr/0007-highly-available-control-plane.md),
[deployment.md](deployment.md#several-api-replicas)). Workers never talk to the API, so an API outage does not stop
running tasks; it stops the REST and event API, the reaper and the sweep. Those survive the loss of a replica:

- Every replica holds one dedicated connection (`application_name` `flowyard-control/<instanceId>`) and competes for
  the session advisory lock `(1179408708, 1)`; the holder is the leader. Taking the lock starts a term: the epoch in
  `control_plane_leader` is incremented and `leader.changed` is written to the event outbox.
- The leader probes every `probe-interval` (1 s). The connection sets `idle_session_timeout` (`session-timeout`,
  6 s), so PostgreSQL ends the session of a leader that stopped probing (frozen, partitioned, host lost), which
  releases the lock. The leader stops acting `demote-after` (4 s) after the send time of its last successful probe,
  on its own monotonic clock, before the server can hand the lock to someone else.
- The leader runs the lease reaper, safety sweep, database gauges, scheduling sampler and the history, trigger, worker
  registry and worker receipt loops on separate threads. Each loop is scheduled at once when a term begins. Its first pass waits for any pass from
  the previous term to finish on that replica. The outbox cleaner keeps its own thread and deletes only on the leader.
  Each loop checks the term before every unit of work (one task, one run, one delete statement, one refresh),
  so a term that ends during a pass costs at most the unit in flight.
- Leadership is an optimisation, not a safety argument: every job stays correct when two replicas run it at once
  (fenced reclaims, idempotent sweep under the run lock, per-cleaner snapshots of ADR 0005).

| Failure | New leader acts |
|---|---|
| Leader process dies (SIGKILL, crash) or stops (SIGTERM) | within `acquire-interval` (1 s) |
| Leader connection ends, process fine | within 1 s |
| Leader frozen, partitioned or host lost (no FIN) | within 7 s; nobody acts for 2 to 3 s |
| Database restart | first replica to reconnect (backoff up to 2 s) after the database is back |

Measured in `LeaderFailoverContainerIT` (two API containers, default timing): see the ADR's implementation notes.

| Property | Environment | Default |
|---|---|---|
| `flowyard.instance-id` | `FLOWYARD_INSTANCE_ID` | the host name (container id in compose); 1 to 40 of `[A-Za-z0-9._-]` |
| `flowyard.leader.acquire-interval` | `FLOWYARD_LEADER_ACQUIRE_INTERVAL` | 1s |
| `flowyard.leader.probe-interval` | `FLOWYARD_LEADER_PROBE_INTERVAL` | 1s |
| `flowyard.leader.demote-after` | `FLOWYARD_LEADER_DEMOTE_AFTER` | 4s |
| `flowyard.leader.session-timeout` | `FLOWYARD_LEADER_SESSION_TIMEOUT` | 6s |
| `flowyard.leader.enabled` | - | true; `false` makes this replica always the leader, without a connection (one replica only, for a transaction-mode pooler) |

Startup refuses `probe-interval < 200ms`, `demote-after < 2 x probe-interval + 1s`,
`session-timeout < demote-after + 1s` and `acquire-interval >= session-timeout`, and a server without
`idle_session_timeout` (PostgreSQL before 14).

## Shutdown

On shutdown a worker stops claiming and gives in-flight tasks `shutdown-grace` (default 20 s) to finish
and record their results; their heartbeats continue meanwhile. Tasks still running after that are interrupted and released: a fenced update
puts them back to `READY` without a worker or lease so another worker picks them up. A shutdown is not a
failure: the release takes the attempt back, so restarts and deployments never move a task closer to the
dead-letter queue.

## Events

Every change described here is also published as it commits: database triggers on `task_instance`, `run` and
`task_log` write each event into the `event_outbox` table in the same transaction, and the API reads the outbox
and streams the events to clients as server-sent events
(`GET /events?runId=`). A claim is one `READY -> RUNNING` event, each heartbeat one small `task.lease_renewed`
event, a retry one `RUNNING -> READY` event with the error. On a state change a trigger also sets the
task's `updated_at` to `clock_timestamp()` (overriding the `now()` of the SQL above, which is the transaction
start) and keeps `started_at` and `finished_at` from it; a run's `finished_at` and a log line's `ts` use the same
clock, and every event's `ts` is that row value. The one event not written by a trigger is
`run.graph_extended`: the materialising completion inserts it explicitly, one row per fan-out. Event names, payloads and delivery are documented in [api.md](api.md#event-stream-get-events).

## Worker settings

| Property (`flowyard.worker.*`) | Environment | Default |
|---|---|---|
| `id` | `FLOWYARD_WORKER_ID` | host name and process id (must be unique, see below) |
| `concurrency` | `FLOWYARD_WORKER_CONCURRENCY` | 8 |
| `poll-interval` | `FLOWYARD_WORKER_POLL_INTERVAL` | 200ms |
| `max-poll-interval` | `FLOWYARD_WORKER_MAX_POLL_INTERVAL` | 2s |
| `lease-duration` | `FLOWYARD_WORKER_LEASE_DURATION` | 30s |
| `heartbeat-interval` | `FLOWYARD_WORKER_HEARTBEAT_INTERVAL` | 10s (must be shorter than half the lease) |
| `shutdown-grace` | `FLOWYARD_WORKER_SHUTDOWN_GRACE` | 20s |
| `report-interval` | `FLOWYARD_WORKER_REPORT_INTERVAL` | 10s (100ms to 1h): how often the worker reports itself for [`GET /workers`](api.md#workers); it counts as lost after three intervals |
| `random-seed` | `FLOWYARD_WORKER_RANDOM_SEED` | unseeded |
| `enabled` | `FLOWYARD_WORKER_ENABLED` | true |

Worker ids must be unique among live workers. After a claim call fails, a worker hands back every task leased
to its id that it is not running; two processes sharing an id could hand back each other's live tasks. A
worker that finds live leases under its id at startup logs a warning (`worker id '...' already holds N live
lease(s)`); this also happens right after a fast restart that reuses a `host-pid` id, whose old leases expire
by themselves. Keep an id within 200 characters: a worker with a longer one runs its tasks, but the worker registry does
not take its reports, so [`GET /workers`](api.md#workers) shows it as `unregistered` at best.

`flowyard.worker.http-max-response-bytes` (default 1048576) caps how much of an `http.call` response is read.

`http.call` reaches public addresses only unless allowed (see
[workflow-definition.md](workflow-definition.md#httpcall-destinations-and-redirects)):

| Property (`flowyard.worker.http.*`) | Environment | Default |
|---|---|---|
| `allow-hosts` | `FLOWYARD_WORKER_HTTP_ALLOW_HOSTS` | empty (comma-separated host names, matched exactly) |
| `allow-cidrs` | `FLOWYARD_WORKER_HTTP_ALLOW_CIDRS` | empty (comma-separated addresses or CIDR ranges) |
| `max-redirects` | `FLOWYARD_WORKER_HTTP_MAX_REDIRECTS` | 5 |

## Scheduler settings (API)

| Property (`flowyard.scheduler.*`) | Environment | Default |
|---|---|---|
| `enabled` | - | true (sweep and reaper) |
| `sweep-interval` | `FLOWYARD_SCHEDULER_SWEEP_INTERVAL` | 5s |
| `sweep-batch-size` | `FLOWYARD_SCHEDULER_SWEEP_BATCH_SIZE` | 200 |
| `reaper-interval` | `FLOWYARD_SCHEDULER_REAPER_INTERVAL` | 5s |
| `reaper-batch-size` | `FLOWYARD_SCHEDULER_REAPER_BATCH_SIZE` | 100 |
| `reaper-max-batches` | `FLOWYARD_SCHEDULER_REAPER_MAX_BATCHES` | 10 |

## Tests

Execution behaviour is covered by Testcontainers integration tests in `worker` (claim, fencing, retries,
dead letters, heartbeats, reaper, completion locking, fan-out materialisation in `FanOutIT`) and `api`
(endpoints). `KillWorkerContainerIT` in `api` runs the API in
process and two real worker processes in containers (`eclipse-temurin:21-jre` with the worker boot jar),
kills the worker that runs a long task with `SIGKILL` and asserts that the other worker takes it over within
lease + reaper interval and that the run succeeds. It is tagged `container` and runs in the `containerTest`
Gradle task, which `check` and `build` include (CI runs it); skip it locally with
`./gradlew build -x containerTest`. `LeaderFailoverContainerIT` runs the API boot jar itself in containers (two and
then three replicas): SIGKILL of the leader and of the worker holding a task, `docker pause` of the leader and a
PostgreSQL restart; the handover times it measures are logged.

## Trigger firings

The API creates a run when a cron slot, manual trigger action or authenticated webhook delivery fires. Cron slots are checked by the control-plane leader. For a cron slot or webhook delivery, the API locks the trigger row and makes its final decision using the database clock. Run creation and the firing-history row are written in the same transaction. A unique key on `(trigger_id, scheduled_for)` protects each cron slot; a unique key on `(trigger_id, dedupe_key)` protects each webhook delivery. These database constraints keep two leaders, retries and failover from committing two runs for the same slot or delivery.

Run creation is enclosed in a savepoint. If workflow validation or run creation fails, the savepoint is rolled back and the outer transaction records a `FAILED` firing without a run. A missed slot handled by `SKIP` records a `SKIPPED` firing. If the transaction itself fails, its run and firing row both roll back, so the scheduler or sender can retry the same slot or delivery safely. The webhook deduplication key uses the timestamp and raw body, so a retry with those same signed bytes returns the original firing result.

A successful run and its `STARTED` firing commit together. The run's state event is published before its `trigger.fired` event, which includes the run id. Run and task execution after creation follow the same worker claim, lease, retry and completion rules described above; trigger-level exactly-once creation does not make task handler side effects exactly once.
## Run history

Every state change of a run created by this version is also written, in the transaction that makes it, into the
logged table `run_history_inbox` ([ADR 0009](adr/0009-run-replay.md)): a statement-level update trigger appends the
task state changes of each UPDATE statement in one insert (a bulk cancel, requeue or promotion is one statement), the
run's event trigger calls `flowyard_history_append` for run state changes, an insert trigger records the children a
fan-out creates, and
run creation writes `RUN_CREATED` with its `run_history_meta` row (the run's eligibility and cap). The hot
transactions gain one heap insert and one index entry per recorded change, no lock another transaction waits on, no
round trip and no commit. The rare paths tag their changes with a cause (`CANCEL`, `REQUEUE`, `REAPER`, `SWEEP`), and
the two failure statements tag the transaction with the failure reason that the attempt's ending records.

The leader's `history-sequencer` (every 250 ms, on its own connection `flowyard-history`) moves each finished
transaction of a run into `run_history`, numbered in the order of the transaction's last inbox id for that run. It
moves a transaction only when it has finished and nothing that sorts before it can still appear: a mark `(V, N)`
(`nextval` of the inbox sequence, then a fresh transaction id) is ripe once the snapshot's `xmin` passes `N`, and a
transaction is admitted when its xid is `<= N` and its last id `<= V`. A pass waits up to 75 ms for its own mark, so
short transactions in flight do not cost a whole cycle. The result does not depend on which replica
sequences or when. Work is done per run in units of at most `sequencer-batch-rows` entries, each one transaction
under a per-run advisory lock (class `1179408712`, "FLYH") that no execution transaction takes; a run's pinned target
in `run_history_meta` lets another replica continue after a leader change. An open transaction anywhere in the
cluster (also another database, or a prepared transaction) holds the marks back: nothing is lost or reordered, the
inbox grows and `flowyard_history_settle_lag_seconds` shows it.

Runs from before the upgrade have no meta row: their entries are discarded (`flowyard_history_discarded_entries_total
{reason="unrecorded"}`). Entries beyond a run's cap are discarded whole transactions at a time (`truncated`). The
leader's `history-pruner` deletes the history of a run at rest `retention` (30 days) after its last entry, in batches
that wait for no lock. After a logical restore (`pg_dump`/`pg_restore`) start the API before any worker: at startup it
compares the cluster's `system_identifier` with the stored one and, on a change, sequences the imported inbox and
resets the cursors under an exclusive inbox lock.

Re-run from a node reads the source run under `FOR SHARE` (a requeue of the source waits for it, and it waits for a
requeue in flight) and inserts the new run, its copied rows, its re-run rows and its history in one transaction.
