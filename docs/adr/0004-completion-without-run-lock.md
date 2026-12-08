# ADR 0004: Task completion without the run lock

Status: Accepted (implemented; measured 2026-12-08, see "Measured result" and `docs/benchmarks.md`)

Amended by [ADR 0006](0006-dynamic-fan-out.md): a successful completion that materialises a fan-out (its task is
the source of one) takes the run row first, like the other rare multi-row paths, because it inserts task rows that
cancel, requeue and the sweep must not update without having locked them. Lock order item 2 now reads "later
statements change only rows locked there, the run row, or rows the transaction inserted itself". Every other
completion stays without the run lock; invariants I1 to I7 are unchanged.

## Context

Every successful completion locks its run row (`LOCK_RUN`, `SELECT ... FOR NO KEY UPDATE`) and holds it until
commit, so completions of one run are serialized through a WAL flush each. The benchmark
(`docs/benchmarks.md`) shows the result: about 270 tasks/s for 1 to 16 workers, with most busy connections
waiting on a tuple lock.

The run lock was introduced to close one race (two parents of a shared child completing concurrently and both
missing the promotion) and has since become the mutual exclusion for everything that changes more than one row
of a run: run completion, failure propagation, cancel, dead-letter requeue, the lease reaper and the safety
sweep. Only the success path is hot. The others are rare and may keep the lock.

All statements run under READ COMMITTED: every statement takes a new snapshot, and a statement that waited for
a row lock re-checks only that row, not its subqueries. Both facts are used below.

## Decision

1. **Success path takes no run lock.** The completion transaction becomes:
   1. `LOCK_COMPLETION`: lock the task's own row and all of its direct children (any state), in ascending
      `id`, `FOR NO KEY UPDATE`, in one statement:
      `SELECT id FROM task_instance WHERE run_id = :runId AND (id = :id OR task_key IN (SELECT child_key FROM
      task_edge WHERE run_id = :runId AND parent_key = :taskKey)) ORDER BY id FOR NO KEY UPDATE`
   2. `COMPLETE_SUCCEEDED` (fenced, unchanged). Zero rows: roll back, lease lost.
   3. `PROMOTE_CHILDREN` (unchanged SQL). It must be a separate statement after step 1, never merged with it:
      its snapshot has to be taken after the child locks are held.
   4. Commit.
2. **Run completion is detected after the commit**, in its own autocommit statement
   (`FINISH_RUN_IF_SUCCEEDED`, unchanged SQL), issued by the worker after every `succeed` call that reached
   the database (also after `false` or an exception: it is idempotent). It is retried on transient errors and
   otherwise left to the sweep. It locks the run row only when the run really is complete. Optional shortcut:
   skip it when the task has at least one child (a child cannot have succeeded yet, so this completion is not
   the last one).
3. **Failed attempts split in two.** `AttemptFailures.record` first reads `attempt, max_attempts` fenced by
   the lease token, without locks (for one token the attempt number never changes).
   - Attempts left: no run lock. Lock the task row (`LOCK_FAILED_ATTEMPT`), `SCHEDULE_RETRY`, log.
   - Last attempt: `LOCK_RUN`, then lock the task and all its transitive descendants in ascending `id` in one
     statement, then re-check the fence (token, `RUNNING`, expiry for the reaper) with a plain read, then the
     existing statements (`MARK_DEAD`, dead letter, `MARK_DESCENDANTS_UPSTREAM_FAILED`, `FAIL_RUN`, log).
4. **Cancel, requeue and the sweep keep `LOCK_RUN`** and lock task rows before changing them:
   - Cancel: unchanged (`LOCK_UNFINISHED_TASKS` already locks in `id` order). New: before `CANCEL_RUN` it
     runs `FINISH_RUN_IF_SUCCEEDED`; if that updates the run, the result is `ALREADY_FINISHED`.
   - Requeue and sweep: after `LOCK_RUN`, `LOCK_OPEN_TASKS` (`SELECT id FROM task_instance WHERE run_id =
     :runId AND state <> 'SUCCEEDED' ORDER BY id FOR NO KEY UPDATE`), then their existing statements.
5. **Index** (new migration): `CREATE INDEX ix_task_instance_open ON task_instance (run_id) WHERE state <>
   'SUCCEEDED'`, so the finish check and `LOCK_OPEN_TASKS` do not scan every task of a large run.
6. `RELEASE_UNKNOWN_CLAIMS` is the one multi-row write left outside the order; it picks its rows in a CTE
   with `ORDER BY id FOR NO KEY UPDATE` first.

## Invariants

- I1. A task that is `READY`, `RUNNING`, `SUCCEEDED` or `DEAD` has only `SUCCEEDED` parents. `SUCCEEDED` is
  terminal for a task.
- I2. A `PENDING` task whose parents have all succeeded is promoted by the transaction that commits the last
  parent's success (no sweep needed).
- I3. At commit boundaries no `PENDING` or `READY` task has a `DEAD` or `UPSTREAM_FAILED` parent.
- I4. Run `SUCCEEDED` implies every task `SUCCEEDED`, and the run changes to `SUCCEEDED` exactly once.
- I5. A run with a `DEAD` task is `FAILED` (or `CANCELLED`); `FAILED` is left only through a requeue.
- I6. Run `CANCELLED` implies no task `PENDING`, `READY` or `RUNNING`, and at least one task not `SUCCEEDED`.
- I7. Every state-changing write of a worker stays fenced by `lease_token` and `state = 'RUNNING'`.

## Interleavings checked

- **Sibling parents P1, P2 of child C.** Both lock C in step 1. Whoever gets C second waits until the first
  has committed, so its `PROMOTE_CHILDREN` snapshot sees the other parent `SUCCEEDED` plus its own write and
  promotes. In general the last parent transaction to obtain C's lock sees all others. If promotion were one
  statement, the second transaction would evaluate "all parents succeeded" on a snapshot older than the first
  commit and both would skip C: that is the lost promotion, hence two statements.
- **Two last finishers A, B.** Inside the transactions each sees the other `RUNNING`, so an in-transaction
  check loses the completion, and a "might complete" pre-check for a short lock is unsound for the same
  reason. With the check after the commit, the completion that commits last runs its check on a snapshot that
  contains every success. Two concurrent checks both match; one updates, the other waits on the run row,
  re-checks `state = 'RUNNING'` and skips (I4).
- **Worker dies between commit and finish check.** Run stays `RUNNING` with all tasks `SUCCEEDED`; the sweep
  finishes it within one `sweep-interval` (5 s by default). Task scheduling is not affected, only the final
  status flip is late.
- **Cancel vs completion of X.** Cancel locks every unfinished row including X. Completion first: cancel
  re-checks X (now `SUCCEEDED`, dropped) and cancels the promoted child (locked as `PENDING`, still
  unfinished as `READY`). Cancel first: the completion's fenced update matches nothing and rolls back. Rows
  enter an unfinished state from a finished one only through requeue, which is excluded by the run lock, so
  cancel never updates a row it has not locked.
- **Cancel vs finish check.** Whichever takes the run row first wins; the other sees a finished run. A
  cancel arriving in the gap finishes the run itself (decision 4), preserving I6.
- **Parent F dies while sibling parent P succeeds (shared child C).** P's promotion needs F `SUCCEEDED`, so C
  is not promoted in either order; F's transaction marks C `UPSTREAM_FAILED`. The finish check needs F
  `SUCCEEDED`, so it cannot finish a failing run.
- **Retry or release vs cancel, sweep, requeue.** Ordered by the task row; the loser's fence fails or the
  winner sees the new state on re-check.
- **Stale worker completes X while the reaper dead-letters X.** Both lock X and its children/descendants in
  ascending `id`; one waits, then finds the fence gone. No cycle.
- **Requeue of D vs completion of P, both ancestors of C.** Requeue locks all open rows, so the two are
  ordered by P's or C's row. C ends `PENDING` and is promoted later by the last parent to succeed (I2).
- **Requeue vs last-attempt failure of another task.** Both hold the run lock, so `REOPEN_RUN` and
  `FAIL_RUN` cannot cross (I5). This is why the last-attempt path keeps the lock.
- **Sweep vs finish check or promotion.** The sweep is idempotent and every statement re-checks state; a run
  briefly visible as "all succeeded, still RUNNING" may be finished by either side, once.

## Lock order

1. Run row (`LOCK_RUN`): last-attempt failure, cancel, requeue, sweep only.
2. Task rows of the run, all acquired by one locking statement in ascending `id`. Later statements of the
   transaction change only rows locked there (or the run row locked in 1).
3. Single-row writers hold nothing else while waiting: heartbeat, release, retry, log insert (its foreign-key
   check), the finish check (run row only). The claim uses `SKIP LOCKED` and never waits.

No transaction requests the run row while holding a task row, and none requests a task row with a lower `id`
than one it holds, so no wait cycle can form. The argument needs READ COMMITTED; a higher isolation level
breaks the promotion argument.

## Consequences

- Completions of independent tasks no longer wait for each other. Completions still serialize where they
  must: co-parents of the same child wait on that child's row. A very wide fan-in (hundreds of parents into
  one child) keeps today's behaviour for those parents; if that matters, promotion can move after the commit
  like the finish check, at the price of sweep-latency after a crash.
- Run `SUCCEEDED` is written by a second statement shortly after the last task's commit; `run.finished_at`
  and the `run.state_changed` event follow the last task event by about one round trip.
- Retries no longer touch the run row.
- Expected effect: the tuple-lock waits on the run row disappear and throughput is no longer flat in the
  worker count. It will not scale linearly yet: a transaction that issues `NOTIFY` holds a database-wide
  lock from pre-commit until its WAL flush is done, and claims, completions and log lines all notify through
  the event triggers. The estimate is 1.5x to 3x at 8 workers, then a ceiling near one notifying commit per
  WAL flush. Acceptance: fewer than 5 % of busy connections waiting on the run row, at least 1.5x the
  current 8-worker figure, and the next wait event recorded (`Lock` / `object` on `pg_database` is the
  notify lock). Removing that ceiling (event outbox table tailed by the API instead of `pg_notify` in the
  completion transaction; `synchronous_commit = off` for best-effort log lines) is a separate decision to be
  taken on those measurements.

## Tests that must exist

Kept: `concurrentCompletionOfSiblingParentsPromotesTheSharedChild`, the promotion, cancel, retry/dead-letter,
lease and sweep integration tests. New, all with the sweep disabled unless stated:

1. Sibling parents, deterministic: P1's completion left uncommitted, P2's completion blocks, P1 commits, C is
   `READY` once. Stress variant: 50 parents of one child completed concurrently, repeated.
2. Two last finishers, deterministic: A uncommitted, B completes and checks (run still `RUNNING`), A commits
   and checks, run `SUCCEEDED`, one `run.state_changed`. Stress variant: 64 leaf tasks completed concurrently.
3. Independence: while one completion is uncommitted, or the run row is locked by another session, the
   completion of an unrelated task of the same run returns.
4. Retry path does not wait on a locked run row; the last attempt does.
5. Cancel vs completion in both orders and under stress: I6 holds, promoted child is cancelled, no deadlock.
6. Cancel in the finish gap returns `ALREADY_FINISHED` and the run is `SUCCEEDED`.
7. Last-attempt failure vs sibling success: shared child `UPSTREAM_FAILED`, never `READY`, run `FAILED`.
8. Stale completion vs reaper on the last attempt: one outcome, no deadlock.
9. Requeue vs completion of a sibling parent: child promoted after the requeued task succeeds.
10. Skipped finish check (simulated crash): one sweep pass finishes the run.
11. Randomized mix of complete, fail, cancel, requeue, reap and sweep on random DAGs: no SQLSTATE `40P01`,
    I1 to I6 hold at rest.
12. The connections used run at READ COMMITTED.
13. Benchmark rerun with the acceptance figures above.

## Alternatives considered

- Remaining-task counter on the run row: every completion updates the run row, the same lock.
- Advisory lock per run for the "might complete" path only: the pre-check that decides to take it is the
  racy read; taking it always is the run lock again.
- Sweep as the only completion detector: correct, but every run would finish up to 5 s late.
- Promotion after commit as well: no locks through commit at all, but a crash between the two steps delays
  a child by a sweep interval and promotion stops being atomic with the parent's success.
- SERIALIZABLE transactions: correct by retry, but retries grow with concurrency and every path changes.

## Measured result

Implemented as decided. `LOCK_COMPLETION` keeps the `IN (SELECT ...)` form; it relies on the run's edges being
committed together with its tasks, which run creation does in one transaction. Startup of the worker and the API
fails when their transactions would not run at READ COMMITTED (`IsolationGuard`). The listed tests are in
`worker/src/test/java/dev/flowyard/worker/exec/CompletionLockingIT.java`; the randomized mix checks the
`pg_stat_database.deadlocks` counter as well as the errors seen by the callers.

`bash scripts/bench.sh`, same host and settings as before (2,000 `echo` tasks, 8 slots per worker):

| Workers | Tasks/s before | Tasks/s after | 16 runs before | 16 runs after |
|---:|---:|---:|---:|---:|
| 1 | 278 | 290 | 178 | 284 |
| 8 | 273 | 297 | 258 | 290 |
| 16 | 259 | 294 | 224 | 296 |

Against the acceptance criteria:

- Busy connections waiting on the run row: from about 59 of 64 to none (`Lock:tuple` 0, `Lock:transactionid`
  0.1 %), sampled during an 8-worker run of 8,000 tasks. Met.
- At least 1.5x the 8-worker figure: not met, 1.09x (297 against 273 tasks/s). Concurrent runs gained most
  (16 runs: 290 against 258, and up to 1.6x at 1 worker), since they no longer queue behind one another's run
  rows.
- Next wait event: `Lock:object` on `pg_database`, the `NOTIFY` queue lock, for 96 % of the busy connections.
  The ceiling moved to the notifying commits as the Consequences section expected, but it sits at about the same
  rate as the run-row ceiling did, so throughput barely changed. Lifting it (event outbox instead of `pg_notify`
  in worker transactions, `synchronous_commit = off` for log lines) is the follow-up decision, now backed by
  these measurements.

