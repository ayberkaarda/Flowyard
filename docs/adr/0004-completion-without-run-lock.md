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
      `id`, `FOR NO KEY UPDATE`, in one statement (its form has changed, see
      [Amendment: statement forms](#amendment-statement-forms)):
      `SELECT id FROM task_instance WHERE run_id = :runId AND (id = :id OR task_key IN (SELECT child_key FROM
      task_edge WHERE run_id = :runId AND parent_key = :taskKey)) ORDER BY id FOR NO KEY UPDATE`
   2. `COMPLETE_SUCCEEDED` (fenced, unchanged). Zero rows: roll back, lease lost.
   3. `PROMOTE_CHILDREN` (unchanged SQL; since rewritten, see the amendment). It must be a separate statement after step 1, never merged with it:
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

## Amendment: statement forms

The decision above is unchanged: which rows a completion locks, in which order and mode, and when it promotes. The text
of two statements has changed, because their cost followed the size of the run instead of the task's neighbours.

**What was wrong.**

- `PROMOTE_CHILDREN` could compare the `PENDING` tasks of the run with one another, for every completion. When most runs
  are small, the planner expects a run to have about two tasks, so it starts at the `PENDING` rows. The cost grows with
  about the cube of their number. Fresh statistics do not help. The slow plan is PostgreSQL's generic plan (from the sixth
  execution on a connection), and on some data the custom plan too. The throughput gates could not see it: their runs
  have no dependencies.
- `LOCK_COMPLETION` read every task of the run (`id = :id OR task_key IN (...)` has no index path of its own), so a run
  cost O(n²) buffers in total.

Through the API and two running workers with default settings, on a database with 50,000 finished two-task runs and fresh
statistics, each run cut off after 200 s:

| Run | Before | After |
|---|---|---|
| chain of 500 tasks | cut off with 57 tasks done; promotion 2,931 ms, 1,069,265 buffers | finished in 67.8 s (mostly poll waits); 0.32 ms, 42 buffers |
| 1,000 tasks in 20 layers, 3 parents each | cut off with no task done; promotion 97.6 s, then leases and connections lost | finished in 1.7 s; 0.40 ms, 82 buffers |

**The new forms.** Both collect ids first and then reach the rows by primary key:

```sql
-- LOCK_COMPLETION
SELECT id FROM task_instance
WHERE id = ANY (ARRAY(
    SELECT CAST(:id AS uuid)
    UNION ALL
    SELECT (SELECT c.id FROM task_instance c WHERE c.run_id = :runId AND c.task_key = e.child_key)
    FROM task_edge e WHERE e.run_id = :runId AND e.parent_key = :taskKey))
ORDER BY id
FOR NO KEY UPDATE
```

`PROMOTE_CHILDREN` finds the children the same way and checks, per child, that no other parent is unfinished. The parent
that just succeeded is not checked: the statement is issued only after the fenced success in the same transaction.

**Why the same rows are locked.** The array is computed once, without locks, on the statement's snapshot, the one the old
subquery used. A task's id, run and key never change, `(run_id, task_key)` is unique, and the foreign key of the edge
guarantees that the child exists. So the array names exactly the rows the old condition matched. After a wait PostgreSQL
re-checks only `id = ANY (<the same array>)` on the new version of the row: a child that changed its state meanwhile
stays in the set, as before. One row is returned per locked task.

**Why in the same order.** There is one locking step, above whatever delivers the rows in `id` order (a sort, or a forward
scan of the primary key). The array's own order has no influence. The sort column never changes, so a wait cannot
reorder rows. `PROMOTE_CHILDREN` stays a separate, later statement, so its snapshot still postdates the locks, and it
changes only rows the first statement locked or the transaction inserted.

**Why the plans hold.** Tried and rejected: `run_id = :runId AND task_key = ANY (...)`, which looks simpler, but the planner
may use `run_id` alone and filter, which is the old cost. Reaching the rows by primary key alone leaves it no such
choice. Scalar subqueries cannot become joins over the run; `(state = 'PENDING') IS TRUE` hides the state from the partial
indexes; `OFFSET 0` keeps the parent check a subquery per child. Migration V18 tells the planner that a run may have many
edges. Without it, with statistics from small runs, the lookup of a task's edges may use the wrong one of two indexes
and read all edges of the run (1,655 buffers in a chain of 8,000); the results are right either way.

| Task with at most three children, buffers per statement | Before | After |
|---|---:|---:|
| `LOCK_COMPLETION`, run of 100 tasks | 10 to 23 | 8 to 22 |
| `LOCK_COMPLETION`, 8,000 tasks | 150 to 3,400 | 9 to 46 |
| `LOCK_COMPLETION`, 100,000 tasks | 2,800 to 42,000 | 9 to 25 |
| `PROMOTE_CHILDREN`, chain of 500 | up to 1,070,000 | 18 to 42 |
| `PROMOTE_CHILDREN`, 8,000 tasks and more | over 10 s, stopped | 20 to 58 |

(Fresh, stale and missing statistics, custom and generic plans.)

**V18** sets the expected number of distinct values of `task_edge`'s columns and analyzes the table. It was measured on every
other statement that reads the table, with and without it. In the cases measured then (see below for others) it also
removes the slow plans of the sweep's `PROMOTE_RUN`
(3.3 s and over 10 s, then 2 to 3 ms) and `UPSTREAM_FAILED_RUN` (over 10 s, then 2 to 4 ms), and of the descendant
recursion in a chain of 8,000 (5.3 s, then 20 ms). It costs the run view and the re-run up to 0.5 ms while the table has
about 10,000 edges, because the planner then prefers to read all of it. On a table of 5 million edges (749 MB) with 16
writing sessions it took 0.3 s under `SHARE UPDATE EXCLUSIVE`, which blocks neither reads nor writes; later analyzes keep
the values.

**Flat runs gain too**, because each completion read the whole run. Interleaved on one host, before / after:

| Case | Before | After |
|---|---|---|
| 8,000 `echo` tasks, 8 workers, tasks/s (medians of 5, three rounds) | 892, 770, 758 | 1,269, 1,018, 1,053 |
| completion transaction in that run, p50 (p99), ms | 22 to 24 (81 to 89) | 9 to 12 (31 to 45) |
| one run of 100,000 tasks, 8 workers, tasks/s (one run per round, two rounds) | 569, 590 | 1,314, 1,230 |

The waiting shares of that run go up: `Lock` by 2.4 to 2.7 points, `Lock` + `LWLock` by 10 to 17. The waits per task do not
follow them. In ms of session time per task (samples x the real sampling interval, 113 to 121 ms at the median, not the
nominal 100; medians of five per round, before / after):

| Round | `Lock` | `LWLock` | Neither |
|---|---|---|---|
| 1 | 1.28 / 1.77 | 26.1 / 20.1 | 21.3 / 8.6 |
| 2 | 1.83 / 1.64 | 31.9 / 23.2 | 20.6 / 9.1 |
| 3 | 1.71 / 2.05 | 33.4 / 23.1 | 20.3 / 8.6 |

`LWLock` and the time outside both fall in every round. `Lock` shows no clear change: higher in two rounds, lower in one,
within the spread of the repetitions. The shares rise because the other work per task falls by more than half. That what
remains is mostly waiting for the WAL is an assumption: the sampler of these runs stored the type of a wait, not its name.

**The price.** A wide parent costs more per child: locking 2,000 children takes about 5 ms instead of 2. The gate's wide
promotion (the whole transaction, 2,000 children) is 105 and 112 % of the old one in two interleaved rounds; its limit is
125 %.

**Guards.** `CompletionPlanIT` bounds the buffers of both statements for leaves, chains and joins in large runs under fresh,
stale and missing statistics, in custom and generic plans, and compares locked rows, lock order and promoted tasks with
the old statements on random graphs.

**Upgrade order.** Workers of this version also work before V18 has run, only at a higher cost. Old and new workers lock the same
rows in the same order and can run together.

**The failure path, the requeue and the sweep** kept the old forms at first; V18 was expected to keep them fast. It does not
always. With V18 in place, 5,000 finished two-task runs and statistics taken before the large run existed (the usual case: a
run is seconds old when its first task fails), the worst of custom and generic plan over two states of the tables:

| Statement | Run | Before | After |
|---|---|---:|---:|
| `LOCK_TASK_AND_DESCENDANTS` | chain of 4,000, its first task | 10,703 ms | 25 ms |
| | 8,000 tasks without edges | 1.4 ms, 1,724 buffers | 0.3 ms, 16 buffers |
| | 1,000 tasks in 20 layers | 5.3 ms | 5.5 ms |
| `MARK_DESCENDANTS_UPSTREAM_FAILED` | chain of 4,000 | 10,113 ms | 139 ms |
| | one parent with 2,000 children | 1,807 ms | 123 ms |
| `RESET_UPSTREAM_FAILED_DESCENDANTS` | chain of 4,000 | 9,984 ms | 223 ms |
| | one parent with 2,000 children | 2,104 ms | 157 ms |
| `UPSTREAM_FAILED_RUN` | 8,000 tasks without edges | 4,901 ms | 2.7 ms |
| | chain of 4,000 | 1,230 ms per level, 4,000 levels | 143 ms for all levels |
| `PROMOTE_RUN` | 8,000 tasks without edges | over 20 s, stopped | 19 ms |
| | chain of 4,000 | 16,814 ms, 24 million buffers | 33 ms |

Once the statistics know a large run, the old forms of the sweep are fast too. Through the gate's transactions (five repetitions
each, two interleaved rounds against the old forms, 10,000 tasks) the requeue takes 110 and 101 % of the old time and the
cancel, which did not change, 101 %; the limit is 125 %.

All of them run while the transaction holds the run row, so nothing else could cancel, requeue or sweep that run meanwhile.

*The walk.* The recursion carries `(run_id, task_key)` and probes the edges once per task reached:

```sql
SELECT r.run_id, e.child_key FROM reached r CROSS JOIN LATERAL (
    SELECT x.child_key FROM task_edge x
    WHERE x.run_id = r.run_id AND x.parent_key >= r.task_key AND x.parent_key <= r.task_key
    ORDER BY x.parent_key FETCH FIRST ROW WITH TIES) e
```

The two bounds mean equality, and `WITH TIES` returns every edge of that one parent. Written this way only the primary key of
`task_edge` delivers the order without a sort. That alone does not decide it: when the index on the child is one level lower
than the primary key and a run is expected to have one edge, the sort can still look cheaper. V18 makes the planner expect
many edges per run, and then it does not. Tried and rejected: a row comparison `(run_id, parent_key) <= (...)` ends the scan
only at the end of the run in PostgreSQL 16, so locking the chain still cost 551 ms
instead of 18 in a direct comparison.

*The same rows and effects.* The set is collected on the statement's snapshot, as the old subquery did, and the rows are locked
in one step above the sort by `id`. Edges are only added in a transaction that holds the run row, which every caller of these
statements holds first.

*One execution for all levels.* `UPSTREAM_FAILED_RUN` marked one level at a time and was repeated until it changed nothing. It
now starts at every `DEAD` and `UPSTREAM_FAILED` task and continues only through tasks it marks, which is the fixpoint of the
old loop: the caller holds the run row and all open tasks, so nothing changes in between. It visits each blocked task once,
also when it has nothing to mark. The history entries are the same, but one statement now writes them in the order of the
task ids instead of level by level, within the same transaction.

*Estimates and JIT.* A first version read the failed tasks in the recursion itself. The planner then expected 50,000 rows at
every step and put the cost at 4.7 million, so PostgreSQL compiled the query before it ran: 130 ms for 7 ms of work, and a
requeue in a run of 10,000 tasks took 145 % of the old time. Both sweep statements now collect their tasks in an array first,
which the planner takes for a few rows whatever the statistics say. `FailurePlanIT` keeps every estimate below
`jit_above_cost`.

*The promotion.* `PROMOTE_RUN` reads the open tasks of the run once, through the partial index on them, and checks the parents
of each `PENDING` one in a subquery of its own. `OFFSET 0` keeps the planner from turning the check into a join of the `PENDING`
tasks with one another, and `(state = 'PENDING') IS TRUE` keeps it from the index over the active tasks of all runs.

*Guards.* `FailurePlanIT` compares the rows, states, events and history entries of old and new forms on random graphs, checks the
order in which the locks are taken on one graph of diamonds, and bounds the cost under fresh, stale and missing statistics. Old and new versions can run together: they lock the same rows in
the same order.
