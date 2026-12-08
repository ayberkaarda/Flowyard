# Execution model

Workers pull work from PostgreSQL; there is no broker. All SQL that changes execution state lives in
`common` (`ExecutionSql`) and is shared by the worker and the API scheduler.

## Claim

Each worker runs one claim loop with `concurrency` slots (default 8). Whenever slots are free it claims up
to that many tasks in a single statement:

```sql
UPDATE task_instance t
SET state = 'RUNNING', worker_id = :workerId, lease_token = gen_random_uuid(),
    lease_until = now() + :leaseMillis * interval '1 millisecond', attempt = t.attempt + 1
WHERE t.id IN (SELECT id FROM task_instance
               WHERE state = 'READY' AND available_at <= now()
               ORDER BY available_at
               FOR UPDATE SKIP LOCKED LIMIT :limit)
RETURNING ...
```

`SKIP LOCKED` lets concurrent claimers pass over rows another transaction is claiming instead of waiting
for them or getting them too, so a task is handed to one worker only. Each claimed task runs on its own
virtual thread. When a claim returns nothing the loop waits `poll-interval` (default 200 ms), doubling
up to `max-poll-interval` (default 2 s) while the queue stays empty; any claimed task resets the wait.

`attempt` counts claims: run creation stores `0` ("never started") and every claim adds one, so a
handler always sees `attempt >= 1` and log lines are tagged with the execution that wrote them.

## Fencing

Every write after the claim carries the lease:

```sql
... WHERE id = :id AND lease_token = :leaseToken AND state = 'RUNNING'
```

If it updates no row, the worker no longer holds the lease (the task was released or claimed again with a
new token). The worker then discards its result, rolls back and logs a warning; a stale worker can never
overwrite the outcome of the current lease holder.

## Completion and promotion

A completion is one transaction that first locks the run row (`SELECT ... FOR NO KEY UPDATE`). The lock
serializes completions within one run: without it, two parents finishing at the same time could each see
the other as still running and neither would promote their shared child.

- **Success**: the task becomes `SUCCEEDED` with its output. Its `PENDING` children whose parents have
  all succeeded become `READY` with `available_at = now()`. When every task of the run has succeeded the
  run becomes `SUCCEEDED` with `finished_at`.
- **Failure** (handler exception, invalid input or unknown handler): the task becomes `DEAD` with the
  error, every transitive descendant that has not started becomes `UPSTREAM_FAILED` and the run becomes
  `FAILED`. Tasks in independent branches that are already `READY` or running still finish. Failure
  handling is a single `FailurePolicy`; retries with backoff and the dead-letter queue replace this
  terminal policy in a later phase.

Each attempt writes `attempt N started on worker W` and its outcome to `task_log`; handlers add their own
lines through the context logger. Log writes are best effort: a line that cannot be written (after retries)
is dropped with a warning and never fails the task.

## When the outcome cannot be recorded

Database writes retry transient errors up to three times; fencing makes a retry after an unseen commit
harmless. If recording a success or a failure still fails, the worker releases the lease with a fenced
update (`READY`, no worker, no token), so the task runs again on some worker: execution is at-least-once,
which is what idempotency keys are for. Only when the release fails too does the task stay `RUNNING`
until its lease expires.

Anything a handler throws counts as a failed attempt, including `StackOverflowError` and other errors.
The exception is `OutOfMemoryError`: the worker releases the task if it can and lets the error propagate.

## Safety sweep

The API runs a sweep every `flowyard.scheduler.sweep-interval` (default 5 s,
`FLOWYARD_SCHEDULER_SWEEP_INTERVAL`). For every `RUNNING` run and every run that still has `PENDING`
tasks it takes the same run lock and re-applies the rules: propagate `UPSTREAM_FAILED` below `DEAD`
tasks, promote `PENDING` tasks whose parents have all succeeded, and finish the run (`FAILED` if a task
is `DEAD`, `SUCCEEDED` if all tasks succeeded). Every statement is idempotent, so the sweep only repairs
cases a worker missed (for example a crash between two statements of a later, multi-step change) and
never conflicts with a completion. Disable it with `flowyard.scheduler.enabled=false`.

## Shutdown

On shutdown a worker stops claiming and gives in-flight tasks `shutdown-grace` (default 20 s) to finish
and record their results. Tasks still running after that are interrupted and released: a fenced update
puts them back to `READY` without a worker or lease so another worker picks them up. Their `attempt`
stays incremented.

## Worker settings

| Property (`flowyard.worker.*`) | Environment | Default |
|---|---|---|
| `id` | `FLOWYARD_WORKER_ID` | host name and process id |
| `concurrency` | `FLOWYARD_WORKER_CONCURRENCY` | 8 |
| `poll-interval` | `FLOWYARD_WORKER_POLL_INTERVAL` | 200ms |
| `max-poll-interval` | `FLOWYARD_WORKER_MAX_POLL_INTERVAL` | 2s |
| `lease-duration` | `FLOWYARD_WORKER_LEASE_DURATION` | 30s |
| `shutdown-grace` | `FLOWYARD_WORKER_SHUTDOWN_GRACE` | 20s |
| `random-seed` | `FLOWYARD_WORKER_RANDOM_SEED` | unseeded |
| `enabled` | `FLOWYARD_WORKER_ENABLED` | true |

`flowyard.worker.http-max-response-bytes` (default 1048576) caps how much of an `http.call` response is read.

## Planned with retries (P3)

- Heartbeats that renew `lease_until` while a task runs. Leases are written on claim but not renewed yet,
  so tasks longer than `lease-duration` must not be reclaimed before heartbeats exist.
- The lease reaper that returns tasks with an expired lease to the queue (including tasks a worker could
  neither complete nor release).
- Fencing of task log lines (today they are tagged with the attempt only, so a stale worker can still
  append lines).
- Scaling the safety sweep (today it visits every unfinished run on each pass, one transaction per run).
