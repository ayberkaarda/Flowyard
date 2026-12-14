# ADR 0009: Run replay and re-run from a node

Status: Proposed (revised after three reviews; see [Review findings](#review-findings))

## Context

Optional module M4: "event log per run; UI scrubber replays state changes; 're-run from this node' creates a new
run reusing upstream outputs". Today nothing durable says how a run got where it is:

- `task_instance` and `run` hold only the latest state. `GET /tasks/{id}` reconstructs attempts from log lines,
  which are best effort (`docs/api.md`), and says nothing about promotions, cancels or the reaper.
- ADR 0005: every change already produces an event row in the transaction that makes it, but `event_outbox` is
  `UNLOGGED`, deleted after 30 s and emptied by a crash. It is a delivery buffer, not a history, and it also
  carries lease renewals and log lines (most of its volume). Its reader orders independent transactions by the
  poll that first saw them, which is fine for live events and not for a stored history.
- ADR 0004: the hot transactions (claim, completion, retry) take no run lock; their lock order is the run row
  (rare paths only), then the run's task rows in ascending `id` in one statement, and single-row writers hold
  nothing else while waiting. Throughput is bounded by synchronous commits at the WAL flush
  (`docs/benchmarks.md`), not by locks. Anything added to those transactions must take no lock another
  transaction can wait on until commit, and must add no commit and no client round trip.
- ADR 0004 also: a run that is `FAILED` has not necessarily stopped. Tasks in independent branches that are
  `READY` or `RUNNING` still finish and promote their children (`docs/execution-model.md`).
- ADR 0006: a run's graph grows when a fan-out source succeeds; children are created in that completion
  transaction, under the run lock, with a `run.graph_extended` event.
- ADR 0007: any number of API replicas, one leader running the leader-only loops; leadership is an optimisation,
  never a safety argument.
- ADR 0008: a run started by a trigger records its origin (`trigger_firing.run_id`, `GET /runs/{id}.trigger`).

What a replay needs is an ordered list of every state change of a run, durable for weeks, that does not depend
on when it was read or assembled. What a re-run needs is the current rows, not the history: the outputs to reuse
are on the source run's task rows.

## Decision

1. **History is written in the same transactions as the changes, into a logged append-only inbox.** The existing
   event trigger functions (and two explicit writers) insert one row into `run_history_inbox` per recorded
   change, through one function. The row is a new tuple in a table without foreign keys: no lock that another
   transaction waits on until commit, no extra commit, no extra round trip.
2. **The order is causal, not commit order, and it is a function of the committed data alone.** The history of a
   run is its committed transactions sorted by the inbox `id` of each transaction's *last* entry for that run,
   entries inside a transaction by `id`. This order keeps every transaction contiguous, keeps the exact order of
   changes to one row, and puts every change after the changes it was recorded as having seen (see
   [Order](#order)). It says nothing about which of two unrelated transactions committed first, and the contract
   says so.
3. **A sequencer materialises that order, and only for the part that can no longer change.** A leader-only loop
   moves a run's inbox rows into `run_history` with gap-free `seq` and `tx` numbers. It moves a transaction only
   when the transaction has finished, so all its entries are known, and nothing that sorts before it can still
   appear (a *ripe mark*, see [Settling](#settling)). The result is the same for every schedule of passes and
   replicas. Every sequencer statement does a bounded amount of work. `run_history` is append-only.
4. **Reads never sequence.** A history read returns what has been sequenced, from one snapshot, with explicit
   `caughtUp` and `complete` flags. The SSE stream is only a wake-up to read again; events are unchanged.
5. **Positions are transactions.** The scrubber and the snapshot endpoint stop only at transaction ends; entries
   stay individually listed for inspection. A reader is never shown half a transaction as a state.
6. **Recorded**: run creation (initial task states, origin), every task state change (resulting row fields plus
   the attempt that ended and why), every run state change, every fan-out materialisation, and the cause of
   changes made by the rare paths. **Not recorded**: lease renewals and log lines.
7. **Bounded**: at most `max-entries-per-run` (200,000) entries per run, cut at a transaction boundary; the
   history of a run at rest is deleted in batches `retention` (30 d) after its last entry.
8. **Eligibility is decided at creation**: a run has history exactly when `RunCreator` wrote its
   `run_history_meta` row. Runs from before the migration never get one; their inbox rows are discarded.
9. **Re-run from a node** creates a new run of the source run's exact workflow version from a source run that
   has come to rest. Every source row gets exactly one plan (`DROP`, `RERUN`, `COPY`, `RUN`). The new run records
   its origin (`run_rerun`), and the request is idempotent with an `Idempotency-Key` header.

Terms used below. A run is **at rest** when its state is `SUCCEEDED`, `FAILED` or `CANCELLED` and none of its
tasks is `PENDING`, `READY` or `RUNNING`. Nothing changes a run at rest except a dead-letter requeue, which takes
the run lock. A run that is not at rest is **live**.

## Schema (migration `V14__run_history.sql`)

```sql
-- Written by the execution transactions through flowyard_history_append. Logged: this is the durable copy.
-- No foreign keys (an FK check would lock the run row in every hot transaction). One index: the primary key,
-- which keeps the rows of one transaction of one run together.
CREATE SEQUENCE run_history_inbox_id_seq AS bigint CACHE 1;        -- CACHE 1 is required by Order
CREATE TABLE run_history_inbox (
    run_id   uuid        NOT NULL,
    xid      xid8        NOT NULL,       -- top-level transaction id of the writer
    id       bigint      NOT NULL,       -- nextval, drawn after the transaction has its xid
    kind     text        NOT NULL,
    task_id  uuid,
    task_key text,
    cause    text,
    ts       timestamptz NOT NULL,
    data     jsonb,                      -- null for TASK_STATE, stored in the typed columns below
    -- TASK_STATE as typed columns (cheaper to write than a jsonb object)
    t_state           text,
    t_previous_state  text,
    t_attempt         int,
    t_worker_id       text,
    t_error           text,              -- cut to 4,000 characters
    t_error_truncated boolean,
    t_lease_until     timestamptz,
    t_available_at    timestamptz,
    t_ended_attempt   int,               -- attemptEnded, when the previous state was RUNNING
    t_ended_worker_id text,
    t_ended_outcome   text,
    t_ended_failure   text,
    CONSTRAINT pk_run_history_inbox PRIMARY KEY (run_id, xid, id),
    CONSTRAINT ck_run_history_inbox_kind CHECK (kind IN ('RUN_CREATED', 'RUN_STATE', 'TASK_STATE', 'FAN_OUT_EXPANDED')),
    CONSTRAINT ck_run_history_inbox_data CHECK (data IS NOT NULL OR (kind = 'TASK_STATE' AND t_state IS NOT NULL))
);
ALTER TABLE run_history_inbox SET (autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = 5000,
                                   autovacuum_vacuum_cost_delay = 0);

-- Finished transactions waiting for their turn, one row per (run, transaction). Written by the sequencer only.
CREATE TABLE run_history_pending (
    run_id   uuid   NOT NULL,
    last_id  bigint NOT NULL,            -- highest inbox id of the transaction for this run: the sort key
    xid      xid8   NOT NULL,
    entries  int    NOT NULL,
    CONSTRAINT pk_run_history_pending PRIMARY KEY (run_id, last_id)
);

-- Append-only: rows are inserted with their final numbers by the sequencer and deleted only by retention.
CREATE TABLE run_history (
    run_id       uuid        NOT NULL,
    seq          bigint      NOT NULL CHECK (seq >= 1),   -- entry number, gap-free per run
    tx           bigint      NOT NULL CHECK (tx >= 1),    -- transaction number, gap-free per run
    tx_end       boolean     NOT NULL,                    -- last entry of its transaction
    inbox_id     bigint      NOT NULL,                    -- diagnostics and tests only
    kind         text        NOT NULL,
    task_id      uuid,
    task_key     text,
    cause        text,
    ts           timestamptz NOT NULL,
    data         jsonb,                                   -- null for TASK_STATE (see the WAL amendment)
    sequenced_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    -- t_state ... t_ended_failure: TASK_STATE as typed columns, as in the inbox
    CONSTRAINT pk_run_history PRIMARY KEY (run_id, seq)
);

-- One row per run that records history. Inserted by RunCreator in the creation transaction; afterwards changed
-- only under the run's history lock (sequencer, pruner).
CREATE TABLE run_history_meta (
    run_id              uuid        PRIMARY KEY,
    next_seq            bigint      NOT NULL DEFAULT 1,
    next_tx             bigint      NOT NULL DEFAULT 1,
    first_seq           bigint      NOT NULL DEFAULT 1,  -- lowest seq still stored (= next_seq when none)
    max_entries         bigint      NOT NULL,            -- the cap, fixed at creation from the configuration
    staged_xid          xid8        NOT NULL DEFAULT '0',-- every transaction of this run up to here is staged
    settled_id          bigint      NOT NULL DEFAULT 0,  -- staged transactions with last_id <= this may be moved
    target_xid          xid8,                            -- the ripe mark (N, V) this run is being staged towards;
    target_id           bigint,                          -- both null when none is pinned
    truncated_after_seq bigint,                          -- last retained seq; set once, never cleared
    dropped_count       bigint      NOT NULL DEFAULT 0,
    last_entry_at       timestamptz,                     -- when the sequencer last moved or discarded an entry
    pruned_at           timestamptz                      -- when a prune last emptied the run (informational)
);

-- The database lineage the xid cursors above belong to (at most one row; see Settling).
CREATE TABLE run_history_lineage (
    one               boolean PRIMARY KEY DEFAULT true CHECK (one),
    system_identifier text    NOT NULL                    -- pg_control_system().system_identifier
);

-- Re-run origin (one row per re-run), like trigger_firing for triggers.
CREATE TABLE run_rerun (
    run_id          uuid        PRIMARY KEY REFERENCES run (id) ON DELETE CASCADE,
    source_run_id   uuid        REFERENCES run (id) ON DELETE SET NULL,
    from_task_key   text        NOT NULL,
    from_task_id    uuid        NOT NULL,
    request_key     text,
    request_hash    bytea       NOT NULL,             -- see Idempotency
    params_override jsonb,
    copied_count    int         NOT NULL,
    rerun_count     int         NOT NULL,
    run_count       int         NOT NULL,
    dropped_count   int         NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE UNIQUE INDEX ux_run_rerun_request ON run_rerun (source_run_id, request_key) WHERE request_key IS NOT NULL;
CREATE INDEX ix_run_rerun_source ON run_rerun (source_run_id, created_at DESC);

-- Copied rows of a re-run point at the row they were copied from (no FK, no default: no table rewrite).
ALTER TABLE task_instance ADD COLUMN copied_from_task_id uuid;
```

Privileges: none are granted or revoked by V14. The runtime role (`flowyard_app`, `scripts/db/init-roles.sh`)
gets `SELECT, INSERT, UPDATE, DELETE` on the new tables and `USAGE` on the new sequence from the owner's default
privileges, like every other table; functions keep `EXECUTE` for `PUBLIC` and run with the caller's rights (no
`SECURITY DEFINER`). That is all the design needs: the append function inserts as the caller, and the sequencer
uses `nextval`, never `SELECT ... FROM` the sequence. That only `flowyard_history_append` writes the inbox is a
code convention checked by a test, not a privilege.

Functions, all `CREATE OR REPLACE` with the names of V4/V9:

- `flowyard_history_append(run_id, kind, task_id, task_key, ts, data)`: the only writer of the inbox. It first
  evaluates `pg_current_xact_id()` into a variable (assigning the xid if the transaction has none), then inserts
  with `id := nextval('run_history_inbox_id_seq')`, that xid and `cause :=
  nullif(current_setting('flowyard.history_cause', true), '')`. "xid before id" is a premise of
  [Settling](#settling).
- `flowyard_notify_task`: on a state change it also calls `flowyard_history_append` (`TASK_STATE`). The event
  payload and the lease-renewal branch are unchanged.
- `flowyard_notify_run`: on `UPDATE` of `state` it also appends `RUN_STATE`; on `INSERT` it writes no history.
- `flowyard_history_children` (new), an `AFTER INSERT ... FOR EACH STATEMENT` trigger on `task_instance` with
  `REFERENCING NEW TABLE`: for the inserted rows that have a `fan_out_key` it appends one `FAN_OUT_EXPANDED` per
  `(run_id, fan_out_key)`. It does nothing when the transaction-local setting `flowyard.history_creating` is
  set (run creation lists its rows in `RUN_CREATED`). It fires on inserts only, never on the hot updates. The
  children are captured from `INSERT_FAN_OUT_TASKS`, a write every worker version makes, so **no worker
  statement changes for fan-out**: no extra round trip, no new call that could be left without a terminal
  operation, and a worker from before the upgrade records the same graph history.
- `flowyard_notify_log`, the chaos and leader triggers: unchanged.

Explicit writers (same transaction as the change):

- `RunCreator.create` (every run: API, trigger, re-run) starts with `SELECT
  set_config('flowyard.history_creating', '1', true)`, inserts the `run_history_meta` row (`max_entries` from
  the configuration) and appends `RUN_CREATED` after the tasks and edges.
- `AttemptFailures.record` tags the transaction with its failure reason (`HANDLER_ERROR`, `ATTEMPT_TIMEOUT`,
  `LEASE_EXPIRED`): the two single-row statements `LOCK_FAILED_ATTEMPT` (retry path) and `CHECK_FAILED_ATTEMPT`
  (last-attempt path) gain the select-list item `set_config('flowyard.history_failure', :reason, true)`
  (transaction-local; evaluated once, for the one row; no extra statement, no lock). The trigger reads it as
  `nullif(current_setting('flowyard.history_failure', true), '')`: after the transaction a pooled connection
  shows the setting as `''`, which is the same as unset.

Mixed versions: the only thing a worker from before the upgrade does differently is failing attempts without
a tag; the outcome is then `ENDED_UNRECORDED` (below). The graph history does not depend on the worker version.

Cause: the rare multi-row paths start their transaction with `SELECT set_config('flowyard.history_cause', :c,
true)`: `RunCancellation` `CANCEL`, dead-letter requeue `REQUEUE`, the lease reaper `REAPER` (before it calls
`AttemptFailures.record`), the safety sweep `SWEEP`. Every other change leaves it unset: `cause: null`.

## Entries

`data` per kind (JSON field names are the API's; timestamps ISO-8601 UTC with milliseconds):

| Kind | `task_id`/`task_key` | `data` | `ts` |
|---|---|---|---|
| `RUN_CREATED` | null | `{state, workflow: {id, name, version}, params, origin, tasks: [{taskId, key, state, fanOut, copiedFromTaskId}]}` | run `created_at` |
| `RUN_STATE` | null | `{state, previousState}` | as `run.state_changed.ts` |
| `TASK_STATE` | the task | `{state, previousState, attempt, workerId, error, errorTruncated, leaseUntil, availableAt, attemptEnded}` | task `updated_at` |
| `FAN_OUT_EXPANDED` | null | `{fanOut, count, tasks: [{taskId, key, index}]}` | the children's `created_at` |

- `origin`: `{"kind": "API"}`, `{"kind": "TRIGGER", "triggerId", "triggerSource"}` or `{"kind": "RERUN",
  "sourceRunId", "fromTaskKey"}`.
- `RUN_CREATED.tasks` lists every row created with the run in definition order with its initial state (`READY`,
  `PENDING`, or `SUCCEEDED` for a copied row), including fan-out children a re-run copied or recreated.
- **Resulting row fields.** `state`, `attempt`, `workerId`, `error` are the values of the row *after* the change
  (`NEW`), nothing else. The fold copies them, so it equals the row whatever the path was: a release that leaves
  an older error on the row records that older error, a retry or release records `workerId: null`, `MARK_DEAD`
  keeps the worker. `error` is cut to 4,000 characters (`errorTruncated`).
- `leaseUntil` and `availableAt` are the values written by this transition, for the readout only. Heartbeats
  renew a lease without an entry, so they are not folded and no snapshot carries them.
- **The attempt that ended.** `attemptEnded` is `null` unless `OLD.state = 'RUNNING'`; then it is
  `{attempt: OLD.attempt, workerId: OLD.worker_id, outcome, failure}`, computed from `OLD` and `NEW`:

  | `OLD -> NEW` | Condition | `outcome` | `failure` | Statements |
  |---|---|---|---|---|
  | `RUNNING -> SUCCEEDED` | | `SUCCEEDED` | null | `COMPLETE_SUCCEEDED*` |
  | `RUNNING -> READY` | `NEW.attempt < OLD.attempt` | `RELEASED` (attempt not counted) | null | `RELEASE`, `RELEASE_UNRECORDED`, `RELEASE_UNKNOWN_CLAIMS` |
  | `RUNNING -> READY` | same attempt, `flowyard.history_failure` set | `RETRY` | the reason | `SCHEDULE_RETRY` |
  | `RUNNING -> READY` | same attempt, setting unset or `''` | `ENDED_UNRECORDED` (attempt counted, no reason recorded) | null | `RELEASE_COUNTED`; a retry by a worker from before the upgrade |
  | `RUNNING -> DEAD` | | `DEAD` | the reason | `MARK_DEAD` |
  | `RUNNING -> CANCELLED` | | `CANCELLED` | null | cancel |

  `ENDED_UNRECORDED` is deliberately not called a release or a retry: the row does not say which it was. A
  `DEAD` from an old worker has `failure: null`. The reaper is `RETRY` or `DEAD` with `failure: "LEASE_EXPIRED"`
  and `cause: "REAPER"`. The lease owner of an
  attempt is `workerId` of its `READY -> RUNNING` entry and `attemptEnded.workerId` of the entry that ends it;
  the lease token is never recorded.
- Fan-out: the source's `RUNNING -> SUCCEEDED` entry and one `FAN_OUT_EXPANDED` per fan-out with children are
  one transaction. A source that succeeds has expanded every fan-out it is the source of (the check constraint
  of V11), so the fold marks them all expanded at that entry; a fan-out without a `FAN_OUT_EXPANDED` in that
  transaction expanded to zero children. The source of a fan-out key and its joins come from the definition.
- Cancel: `RUN_STATE` and one `TASK_STATE` per cancelled task, all `cause: "CANCEL"`, one transaction.

Size: about 200 to 300 bytes per entry with its index entry; an ordinary task makes 3 entries of its own
(`PENDING -> READY`, `READY -> RUNNING`, `RUNNING -> SUCCEEDED`; roots 2), plus 2 per retry.

## Order

Definitions. An *entry* is one inbox row. A *history transaction* of run `R` is the set of entries of `R` written
by one database transaction (same `xid`); `last(T)` is the highest `id` among them. **The history of `R` is its
committed history transactions in ascending `last(T)`, each transaction's entries in ascending `id`.** `seq`
numbers the entries of that list from 1, `tx` its transactions from 1. Everything below is per run: a database
transaction that writes for two runs (a claim batch) is one history transaction in each, and the two runs may
order it differently against a third transaction. No statement is made across runs.

Facts used:

- F1. `id` comes from a sequence with `CACHE 1` on one writable primary: values are handed out in the real-time
  order of the `nextval` calls, across sessions (the fact ADR 0005 rests on).
- F2. A transaction has its xid before it draws an inbox `id` (`flowyard_history_append`), and all its inbox rows
  are written before it commits. The xid is the top-level one: entries written inside a savepoint that is
  released belong to the outer transaction; entries of a rolled-back savepoint or transaction are dead rows and
  leave only unused ids.
- F3. READ COMMITTED (enforced by `IsolationGuard`): a statement sees exactly the transactions that committed
  before its snapshot; a statement that waited for a row lock continues only after the holder finished. Entries
  are written by `AFTER` triggers and by statements that follow the change, so the `id` of an entry about a row
  is drawn while the writer holds that row's lock.
- F4. Every recorded row (a task row, the run row) is changed only under its row lock, held until commit
  (ADR 0004; fan-out children are inserted under the run lock, ADR 0006).

What follows:

- **P1. Exact order per row.** If `T1` and `T2` both changed row `r` and `T1` committed first, `T2` got `r`'s
  lock after `T1`'s commit (F4), so `T2`'s entry about `r` has a higher `id` than every entry of `T1` (F1, F2,
  F3): `last(T2) > last(T1)`. The entries of one task, and of the run row, appear in exactly the order in which
  the changes were committed, and each entry's `previousState` is the previous entry's `state`.
- **P2. Contiguity.** The sort key is per transaction, so the entries of one transaction are consecutive and in
  statement order.
- **P3. Recorded causes first.** If an entry `e` of `T2` was written by a statement that saw `T1` committed (it
  read `T1`'s effect, or waited for a lock `T1` held), then `e`'s `id` was drawn after `T1`'s commit, hence after
  every `id` of `T1`: `last(T2) >= id(e) > last(T1)`. So a promotion comes after the parents' successes, a retry
  after the claim, the run's finish after the last task, a requeue after the failure.
- **P4. Deterministic.** `last(T)` is a property of the committed rows and `id`s are unique: the history is a
  function of the set of committed transactions, not of who assembled it or when.

What is **not** guaranteed, and not claimed anywhere in the contract:

- Commit order of transactions without a P1 or P3 relation. `A` writes id 10 and pauses, `B` writes 11 and
  commits, `A` commits: the history has `A` before `B`.
- The converse of P3. A statement may read a value, another transaction may change it and commit, and the first
  may then write with a higher id: it sorts after a change it never saw. The order only promises that what an
  entry did see is before it.
- That the state at a position existed at a wall-clock instant, or anything derived from that (for example how
  many tasks were `RUNNING` at once). `ts` is the wall-clock time of an entry and is not monotonic along the
  history.

**What a position is.** Position `p` is the fold of transactions `1..p`: whole transactions only (P2), each
task and the run in a state it really had, in the order it had them (P1), and nothing shown before something it
was recorded as having seen (P3). When the run is at rest and the history is complete, the last position equals
the rows. The scrubber is labelled as an order of changes, not as a time axis.

**Why not a per-task version column**: P1 already gives the per-task order from the `id` drawn under the row
lock, without a column written by every hot update; the tests check the per-task chain. **Why not the order of
ids alone**: also deterministic, but it interleaves transactions, so no prefix would be a set of whole
transactions. **Why not `min(id)` per transaction**: it breaks P1 (a transaction may write for task A, then wait
for another transaction on task B).

### Settling

Two things must be known before a transaction can be numbered: its complete set of entries (so that `last(T)` is
final), and that no transaction that sorts before it can still appear. The first is a statement about
transactions, the second about ids; one mark gives both.

A **mark** is a pair `(V, N)` taken on one connection by two separate statements, in this order:
`V := nextval('run_history_inbox_id_seq')`, then `N := pg_current_xact_id()` in a transaction of its own. The
mark is **ripe** in any later snapshot `s` on that connection with `pg_snapshot_xmin(s) > N`.

- **L1 (complete).** Once the mark is ripe, every transaction with xid `<= N` is finished (every xid below a
  snapshot's `xmin` is committed or aborted). All its entries are visible or dead, no more will be written, and
  `max(id)` over its visible entries of a run is its final `last(T)`.
- **L2 (nothing earlier can appear).** A transaction with xid `> N` got its xid after `N` was assigned, hence
  after `V` was drawn, and draws its ids after its xid (F2): all above `V` (F1). So every history transaction
  with `last(T) <= V` has xid `<= N`.

Admission rule: **a history transaction is moved when its xid is `<= N` and its `last(T)`, computed over all
its entries, is `<= V`, for a ripe mark `(V, N)`; lowest `last(T)` first.** By L1 the moved transaction is whole
and its key is final. By L2 everything not admitted now has `last(T) > V` or is admitted in the same order. By
induction the sequenced part of a run is always a prefix of its history.

Both halves are needed. Filtering entries by `id <= V` before taking the maximum is wrong: `A` writes 10, `B`
writes 11 and commits, the mark draws `V = 12`, `A` writes 13 and commits; `A` has xid `<= N`, but
`last(A) = 13 > V`, so `A` waits for a later mark and `B` goes first, as the definition says. Admitting by
finished xid alone (no `V`) is wrong too: `C` (xid 100) writes id 900, `D` (xid 5) writes 901 and commits; with
`xmin = 50`, `D` is finished and would be moved, and `C` would follow it although `last(C) < last(D)`.

Where the proof holds, and what breaks it:

- One writable primary. The sequencer takes marks, checks ripeness and moves on **one connection**, and drops
  all marks when that connection is closed or fails. `pg_current_xact_id()` fails on a hot standby, so a
  sequencer pointed at one stops (and counts failures) instead of sequencing. An API leader change is
  unrelated: marks are plain values, any replica takes its own.
- One database lineage. The persisted cursors (`staged_xid`, `target_xid`, pending rows) are xids of the cluster
  that wrote the inbox. After **physical** recovery (crash, promotion of a physical standby, PITR, a base
  backup) they are part of the same state as the inbox and the xid counter, and stay valid; only in-memory
  marks are stale, and they are gone with the connection. A **logical** restore (`pg_dump`/`pg_restore`) lands
  in a cluster with its own xid counter, where an imported cursor could hide new transactions and an imported
  pending row could match a new xid. Therefore the API compares `run_history_lineage.system_identifier` with
  `pg_control_system()` at startup, before it serves and before any loop runs. On a mismatch (or no row) it
  **rebases** in one transaction: `LOCK TABLE run_history_inbox IN EXCLUSIVE MODE` (no writer can insert; the
  lock waits for writers in flight), delete all pending rows, reset `staged_xid`, `settled_id` and targets,
  sequence the whole inbox by its stored `(run_id, xid)` groups with a mark that admits everything (every
  transaction in it is finished), reset the cursors again, check that the sequence is above every imported
  `inbox_id` (`setval` otherwise), store the new identifier. Deployment rule: after a logical restore the API is
  started before any worker. The same code runs once on the first start after V14, on an empty inbox.
- Every writer that holds an xid delays ripeness: a transaction on another connection, in another database of
  the cluster, or a prepared transaction until `COMMIT PREPARED` / `ROLLBACK PREPARED`. A prepared transaction
  survives its session, so an orphaned one holds every mark until an operator resolves it (`pg_prepared_xacts`
  is the place to look when the settle lag grows). Flowyard prepares none; `max_prepared_transactions` is 0 in
  the shipped configuration.
  Nothing is lost or reordered meanwhile; the inbox grows and `flowyard_history_settle_lag_seconds` shows it.
  Flowyard's own transactions are bounded by their statement timeouts, so the normal delay is one or two
  sequencer intervals. Releasing the hold after a timeout was rejected: the order would depend on timing again.
  ADR 0005 rejected an `xmin` watermark for the event stream because live events must not stall; a stored
  history has the opposite priority, and the live view does not depend on it.

## Sequencer

A leader-only loop `history-sequencer` (`LeaderTask` of ADR 0007, every `sequencer-interval`, 250 ms; `proceed`
checked before every run), on one dedicated connection. One pass:

1. If the inbox is empty (`SELECT 1 FROM run_history_inbox LIMIT 1`): nothing. Otherwise take a mark and keep it
   in memory with the earlier unripe ones (at most 64; when full, no new mark is taken until one ripens).
2. `SELECT pg_snapshot_xmin(pg_current_snapshot())`. The newest ripe mark becomes the current mark `(V, N)`;
   it and the older ones leave the list. If the mark of step 1 is not ripe yet and no older one is waiting either, the
   pass looks again after 5, 10, 20 and 40 ms (see the amendment "A pass uses its own mark" below).
3. Find up to `sequencer-batch-runs` runs with inbox rows or pending rows: loose index scans over the two
   primary keys (one probe per run), continuing after the last run of the previous pass so that no run starves.
4. For each run, repeat the **unit** below until it has nothing left to do for the current mark, at most
   `sequencer-max-units` times per pass. A pass that stopped at a limit starts the next one at once. Targets
   are pinned in the run's meta row, so a run's history advances across pass limits and leader changes while its
   writers stay active.

The unit is one transaction (READ COMMITTED, `statement_timeout` 30 s). `K` is `sequencer-batch-rows`.

1. `SELECT pg_try_advisory_xact_lock(1179408712, hashtext(:runId::text))` (class `HISTORY_CLASS`, "FLYH", a new
   constant beside `AdvisoryLocks.CLASS`; a hash collision only serializes two runs). Busy: skip the run.
2. A separate statement (its snapshot must follow the lock): read the run's `run_history_meta` row.
3. **No meta row** (a run from before V14) or **`truncated_after_seq` set**: discard. Delete up to `K` pending
   rows of the run and up to `K` of its inbox rows (both in key order, by index); the inbox count goes to
   `dropped_count` and the metric, `last_entry_at := now()`. No sort, no mark needed. The run stays discoverable
   (step 3 of the pass) until both are empty. Commit.
4. Otherwise the unit works towards the run's **pinned target**. If none is pinned and the pass has a current
   mark, it pins it (`target_id := V`, `target_xid := N`); with neither, the unit only moves (step 6). From here
   on `V` and `N` mean the pinned values. A pinned target was ripe when it was pinned and stays ripe on the same
   lineage, so any replica may continue it, and a newer mark never replaces it: a run whose writers outpace one
   unit's budget still reaches its target, moves that prefix, and only then takes the next mark.
   **Stage**, when `staged_xid < N`: read the next `K` primary-key entries of the run with
   `staged_xid < xid <= N` in `(xid, id)` order. Every xid in that slice except the last one read is complete in
   it; the last one is complete too when fewer than `K` entries came back. For each complete xid insert one
   `run_history_pending` row (`last_id = max(id)`, `entries = count(*)`) and set `staged_xid` to the highest
   staged xid. If the slice held a single, incomplete xid, it is aggregated on its own (`WHERE run_id = :runId
   AND xid = :x`), which reads one transaction. When no entry with `xid <= N` is left unstaged: `staged_xid :=
   N`.
5. When `staged_xid >= N`: `settled_id := greatest(settled_id, V)` and the target is cleared. (Every transaction
   not staged has xid `> staged_xid >= N`, hence `last(T) > V` by L2; the staged ones carry their final
   `last_id` by L1.)
6. **Move** pending transactions with `last_id <= settled_id`, lowest first, whole transactions, until `K`
   entries are reached:

   ```sql
   WITH f AS (SELECT ... FROM unnest(:fLast, :fXid, :fEntries)),        -- transactions this unit just staged
   c AS ((SELECT last_id, xid, entries FROM run_history_pending
          WHERE run_id = :runId AND last_id <= :settledId ORDER BY last_id LIMIT :K)
         UNION ALL SELECT last_id, xid, entries FROM f WHERE last_id <= :settledId),
   p AS (SELECT last_id, xid, entries, sum(entries) OVER (ORDER BY last_id) AS upto
         FROM (SELECT last_id, xid, entries FROM c ORDER BY last_id LIMIT :K) d),
   picked AS (SELECT last_id, xid, upto - entries AS before, row_number() OVER (ORDER BY last_id) AS g,
                     :nextSeq + upto - 1 <= :maxEntries AS keep        -- the run's meta.max_entries
              FROM p WHERE upto - entries < :K),                       -- at least one, whole transactions
   gone AS (DELETE FROM run_history_pending d
            WHERE d.run_id = :runId AND d.last_id = ANY (ARRAY(SELECT last_id FROM picked))),
   later AS (INSERT INTO run_history_pending (run_id, last_id, xid, entries)
             SELECT :runId, f.last_id, f.xid, f.entries FROM f         -- staged but not picked
             WHERE f.last_id <> ALL (ARRAY(SELECT last_id FROM picked))),
   moved AS (DELETE FROM run_history_inbox i
             WHERE i.run_id = :runId AND i.xid = ANY (ARRAY(SELECT xid FROM picked))
             RETURNING i.xid, i.id, i.kind, i.task_id, i.task_key, i.cause, i.ts, i.data,
                       i.t_state, ..., i.t_ended_failure),             -- the typed TASK_STATE columns
   ins AS (INSERT INTO run_history (run_id, seq, tx, tx_end, inbox_id, kind, task_id, task_key, cause, ts, data,
                                    t_state, ..., t_ended_failure)
           SELECT :runId, :nextSeq + p.before + row_number() OVER (PARTITION BY m.xid ORDER BY m.id) - 1,
                  :nextTx + p.g - 1, m.id = p.last_id, m.id, m.kind, m.task_id, m.task_key, m.cause, m.ts, m.data,
                  m.t_state, ..., m.t_ended_failure                    -- copied unchanged
           FROM moved m JOIN picked p ON p.xid = m.xid WHERE p.keep
           RETURNING seq, tx)
   SELECT (SELECT count(*) FROM moved) AS moved, (SELECT count(*) FROM ins) AS inserted,
          (SELECT max(seq) FROM ins) AS last_seq, (SELECT max(tx) FROM ins) AS last_tx;
   ```

   The candidates are the run's pending rows plus the transactions the same unit staged in step 4 (passed as
   arrays, not yet written); staged ones that are not picked are written as pending rows (`later`). See the WAL
   amendment under "Hot-path cost and acceptance".

   Then: `next_seq += inserted`; `next_tx := last_tx + 1` when `inserted > 0`; `last_entry_at := now()` when
   `moved > 0`; and when `moved > inserted`: `truncated_after_seq := next_seq - 1` (the last entry really kept)
   and `dropped_count += moved - inserted`. An empty insert leaves `next_seq` and `next_tx` as they were.
   `truncated_after_seq` is never cleared, whatever the configuration or replica.
7. Commit.

Bounds and accounting:

- **Every statement is bounded.** Let `G` be the most entries one transaction writes for one run. Staging reads
  at most `K + G` index entries, moving reads at most `K` pending rows and moves at most `K + G` entries, discard
  deletes `K`. Nothing ranks or scans the run's whole backlog, and each unit commits its own progress, so a
  backlog of any size is worked off in units of the same cost. `G` is a small multiple of the run's row count
  (cancel: one per unfinished task; requeue: a descendant can be reset to `PENDING` and marked `UPSTREAM_FAILED`
  again in the same transaction, two per row), which `max-run-tasks` bounds. There is no path that splits a
  transaction: a position must never be half of one. The bound is verified, not assumed: `HistoryBacklogIT`
  runs the staging, move and discard statements under `EXPLAIN (ANALYZE, BUFFERS)` on a backlog far larger than
  `work_mem` and asserts index access on both sides of every join and delete (no sequential scan of the inbox,
  pending or history) and buffer counts that do not grow with the backlog.
- **Cap at a transaction boundary.** The cap is the run's `max_entries`, copied from `max-entries-per-run` when
  the run was created, so every replica decides the same whatever its own configuration. `keep` is false for a
  transaction whose last entry would exceed it, and, because `upto` grows with the order, for every later one. A truncated history ends
  at a transaction end; whatever comes later takes the discard path.
- **Completeness, no duplicates.** An entry is moved or discarded by the statement that deletes it, under a lock
  every sequencer of that run takes; a pending row exists exactly while its transaction is staged and not yet
  moved. Uncommitted entries and entries of transactions above `N` are untouched.
- **Two sequencers.** Different replicas may hold different marks, and one may continue a target another
  pinned. Steps 4 and 5 are correct for any ripe mark (`staged_xid` and `settled_id` only grow, each by a value
  that L1 and L2 justify on its own), so overlap changes who does the work, not the result.

### Locks

Added to the lock order of ADR 0004, items 1 to 3 unchanged:

4. History: the per-run advisory lock `(HISTORY_CLASS, hash(run))`, then finished inbox rows of that run and its
   `run_history_pending`, `run_history` and `run_history_meta` rows. The sequencer takes no `run` or
   `task_instance` lock. No execution transaction takes the advisory lock or locks an existing inbox, pending,
   history or meta row: hot transactions only insert new inbox tuples.
5. The pruner: the run row `FOR SHARE SKIP LOCKED` (item 1's place), then the advisory lock with `try`. It
   waits for neither, and nothing requests a run row while holding the advisory lock: no cycle, and no wait
   imposed on a worker of a live run. It locks only runs preselected as at rest.
6. Re-run creation: the source run row `FOR SHARE` (item 1's place), then only rows it inserts.

## Retention

Retention counts from the rest of the *history*, not of the run: `last_entry_at` is set whenever the sequencer
moves or discards an entry of the run, so a late completion in an old `FAILED` run, a requeue, and a tail dropped
beyond the cap all restart the clock.

A leader-only loop `history-pruner` (every `prune-interval`, 10 min, `proceed` checked between batches) looks
for meta rows with `first_seq < next_seq` and `last_entry_at < now() - retention` whose run is at rest (an
unlocked preselection; a run at rest becomes live again only through a requeue, so a `FAILED` run with a working
sibling is never locked). One batch is one transaction, the decision is taken inside it, and it waits for no
lock:

1. `SELECT id FROM run WHERE id = :r FOR SHARE SKIP LOCKED` (busy: skip).
2. `pg_try_advisory_xact_lock` on the history lock (busy: the batch ends and the run row is released at once).
3. A fresh statement reads the meta row and decides: the run is at rest, it has no inbox row and no pending row,
   and `last_entry_at < now() - retention`. Otherwise the batch ends. (With the run row locked and the run at
   rest no writer can be in flight for it, so "no inbox row" means none will appear during the batch.)
4. `DELETE FROM run_history WHERE run_id = :r AND seq >= :firstSeq AND seq < :firstSeq + :batch` with the
   `first_seq` read in step 3, then `first_seq := first_seq + <rows deleted>`. Entries are deleted in ascending
   `seq` without holes, so `first_seq` always names the lowest stored entry. When `first_seq = next_seq`
   afterwards: `pruned_at := now()`.

`pruned_at` is not part of any predicate, so a tail written after a requeue qualifies again once it has rested
for `retention`. A requeue between two batches leaves the run with `first_seq > 1` and a readable suffix; the
next batch stops at step 3. The exclusion that remains: a requeue of that run arriving during a batch waits for
one bounded delete. Entries, pending and meta rows whose run no longer exists are deleted in the same pass. `retention` `0` keeps history forever. A live run is never pruned.

Bounds: per run at most `max-entries-per-run` entries (200,000, about 60 MB at the upper estimate; a
10,000-task run without retries makes about 30,000), in total what the runs of `retention` produce. Without a
leader, or behind an open foreign transaction, the inbox grows like the outbox does (ADR 0005);
`flowyard_history_inbox_oldest_seconds` and `flowyard_history_settle_lag_seconds` show it.

## Live replay and the SSE stream

Events are not changed and carry no history reference. A client replaying a run:

1. Opens `GET /events?ticket=&runId=` and treats every event of the run, `stream.resync` and a reconnect as a
   wake-up only.
2. Pages `GET /runs/{id}/history?afterSeq=<cursor>`, setting its cursor to each response's `nextAfterSeq`, until
   `hasMore` is false. The cursor never moves any other way (not to `lastSeq`).
3. Applies a transaction to the scrubber when it holds all of it up to its `txEnd` entry. A response with
   `gap: true` (retention deleted entries the cursor had not passed) ends the replay: the client drops any
   partial transaction and its fold and shows the suffix list from `firstSeq`.
4. While the last response had `complete: false`: repeats step 2 on every wake-up (debounced 250 ms) and at
   least every 2 s. With `complete: true` it stops polling; a later wake-up (a requeue) starts step 2 again.

No gap, no duplicate, no reordering: `run_history` is append-only in its final order, the server returns
contiguous entries after the cursor from one snapshot or says `gap`, and the cursor only passes entries the
client received.
`complete` is `true` only when, in that one snapshot, the run is at rest, no inbox row of the run is visible
and the page reached `lastSeq`; a terminal transition that committed before the snapshot is then already in the
history, and one that commits later makes a later response. `run.finished` does not end the replay: a `FAILED`
run stays live while independent tasks finish. The live end of the replay trails the live view by the settling
delay; the live view itself is unchanged.

## Re-run from a node

Input: a source run `S` at rest, a task key `X` of a row of `S` (a task of the definition or a materialised
fan-out child such as `resize[3]`), optional params.

The plan, computed from one snapshot of `S`'s rows and edges (`task_edge`, structural edges included), assigns
every row exactly one plan, in this order:

1. `D` := `X` and every descendant of `X`.
2. `DROP` := the materialised fan-out children whose source row is in `D`. They are not created; the source
   materialises a fresh set when it succeeds again.
3. `RERUN` := `D` minus `DROP`.
4. `COPY` := every row outside `D` that is `SUCCEEDED` in `S`. Closed under ancestors (I1: a `SUCCEEDED` row has
   only `SUCCEEDED` parents, and a parent in `D` would put the row in `D`).
5. `RUN` := every other row (`DEAD`, `UPSTREAM_FAILED`, `CANCELLED`): created again and run like any task.
   Failed or cancelled ancestors of `X` are in `RUN` and, being its ancestors, run before it: `X` is `PENDING`
   until they succeed. A failed sibling of a re-run fan-out child is recreated once.

Selecting one fan-out child keeps its source and succeeded siblings (`COPY`), re-runs the child and the joins.
The preview, the inserted rows, the stored counts and the response all come from this one function.

The new run (one transaction, `statement_timeout` 10 s, `lock_timeout` 2 s):

- `SELECT id FROM run WHERE id = :s FOR SHARE`; then, in a separate statement, read `S`'s run, rows and edges.
  `S` must be at rest in that snapshot, otherwise `409`. While the share lock is held nothing can change `S`:
  claims, completions, retries and the reaper need a `READY` or `RUNNING` row, promotions and the sweep a
  `PENDING` one, and requeue waits for the run row. The plan therefore describes one consistent state.
- Workflow: `S`'s `workflow_def_id`, never another version (versions are immutable). A newer version is reported
  (`latestVersion`) but not used.
- Params: `S`'s params with the request's `params` merged over them (top-level keys). Copied outputs were
  computed with `S`'s params; the preview says so.
- Rows: `COPY` rows are inserted `SUCCEEDED` with `S`'s `input` and `output`, `attempt` 0, no worker, lease or
  error, `copied_from_task_id`, and the handler, retry settings and fan-out columns of the source row; a copied
  fan-out source keeps `fan_out_expanded_at` (never materialised again; the check constraint of V11 holds).
  `RERUN` and `RUN` rows of the definition are built by `RunCreator` as for a new run; recreated fan-out children
  keep their `fan_out_key`, `fan_out_index` and `input`. A non-copied row is `READY` when all its parents are
  copied, otherwise `PENDING`. Idempotency keys are rendered for the new run.
- Edges: `S`'s edges among the created rows.
- **Limits**, the same calculation in preview and POST, with the limits in force now: rows to insert plus, for
  every fan-out that can still expand in the new run (its source is in `RERUN` or `RUN`), `min(maxItems,
  max-fan-out-items)` children; the same for edges. Above `max-run-tasks` or `max-edges`: `400` with the message
  of run creation. Copied expansions count with their real size even when it exceeds today's
  `max-fan-out-items` (they are data, not a new expansion); an unexpanded fan-out with `max-fan-out-items` 0 is
  refused as for a new run.
- Run `RUNNING`, `run_history_meta`, `RUN_CREATED` with origin `RERUN`, a `run_rerun` row with the four counts,
  and an outbox event `run.rerun_created`. Nothing reads `S` again.

### Idempotency

`Idempotency-Key`: 1 to 200 visible ASCII characters. The request hash is computed in the database from the
exact value that is stored and used: `sha256(convert_to(jsonb_build_object('fromTask', :key, 'params',
:params::jsonb)::text, 'UTF8'))`, where absent, `null` and `{}` params are all `null`. `jsonb` text is canonical
for this purpose: object keys are ordered and deduplicated, whitespace is fixed, and numbers are exact decimals
(`9007199254740992` and `9007199254740993` differ; nothing is converted to binary floating point). Two requests
are the same exactly when their `jsonb` values are equal, so `1` and `1.0` are different requests (`409`).

1. With a key, **before any check of the source's state**: look up `(source_run_id, request_key)` in a statement
   of its own. Found with the same hash: `200`, that run, `"duplicate": true` (also when `S` has since been
   requeued or re-run). Found with another hash: `409`.
2. Otherwise the transaction above. After it has the source's share lock, and **before** it checks that the
   source is at rest, it repeats the lookup in a fresh statement and answers as in step 1. (A winner may have
   committed, and the source been requeued, since step 1.)
3. If its `run_rerun` insert still hits the unique index (the winner committed after step 2's lookup), the
   transaction is rolled back and step 1 is repeated in a new transaction.

A request with a key that some request with the same body already won therefore never gets `409`.

Without the header every request creates a run (the dashboard always sends one, generated when the dialog opens).

## Contract

Additive. Every new route needs the operator token; errors are problem+json with the existing types. Timestamps
ISO-8601 UTC with milliseconds. The dashboard reaches everything under `/api`.

### `GET /runs/{id}/history?afterSeq=0&limit=500`

`afterSeq` default 0, `limit` 1 to `page-max` (default 500, at most 2,000). One read-only snapshot; no sequencing,
no lock.

```json
{"runId": "6f0c...", "recorded": true, "replayable": true, "runState": "RUNNING",
 "live": true, "caughtUp": false, "complete": false,
 "firstSeq": 1, "lastSeq": 42, "lastTx": 30, "truncatedAfterSeq": null, "droppedCount": 0, "prunedAt": null,
 "entries": [
   {"seq": 1, "tx": 1, "txEnd": true, "kind": "RUN_CREATED", "ts": "2026-12-09T10:15:30.120Z",
    "cause": null, "taskId": null, "taskKey": null,
    "data": {"state": "RUNNING", "workflow": {"id": "0a1b...", "name": "thumbnails", "version": 1},
             "params": {"bucket": "in"}, "origin": {"kind": "API"},
             "tasks": [{"taskId": "a1...", "key": "list", "state": "READY", "fanOut": null, "copiedFromTaskId": null},
                       {"taskId": "c1...", "key": "collect", "state": "PENDING", "fanOut": null,
                        "copiedFromTaskId": null}]}},
   {"seq": 2, "tx": 2, "txEnd": true, "kind": "TASK_STATE", "ts": "2026-12-09T10:15:30.180Z",
    "cause": null, "taskId": "a1...", "taskKey": "list",
    "data": {"state": "RUNNING", "previousState": "READY", "attempt": 1, "workerId": "worker-1",
             "error": null, "errorTruncated": false, "leaseUntil": "2026-12-09T10:16:00.180Z",
             "availableAt": "2026-12-09T10:15:30.120Z", "attemptEnded": null}},
   {"seq": 3, "tx": 3, "txEnd": false, "kind": "TASK_STATE", "ts": "...", "cause": null,
    "taskId": "a1...", "taskKey": "list",
    "data": {"state": "SUCCEEDED", "previousState": "RUNNING", "attempt": 1, "workerId": "worker-1",
             "error": null, "errorTruncated": false, "leaseUntil": null, "availableAt": "...",
             "attemptEnded": {"attempt": 1, "workerId": "worker-1", "outcome": "SUCCEEDED", "failure": null}}},
   {"seq": 4, "tx": 3, "txEnd": true, "kind": "FAN_OUT_EXPANDED", "ts": "...", "cause": null,
    "taskId": null, "taskKey": null,
    "data": {"fanOut": "resize", "count": 2,
             "tasks": [{"taskId": "b1...", "key": "resize[0]", "index": 0},
                       {"taskId": "b2...", "key": "resize[1]", "index": 1}]}},
   {"seq": 5, "tx": 4, "txEnd": true, "kind": "TASK_STATE", "ts": "...", "cause": null,
    "taskId": "b1...", "taskKey": "resize[0]",
    "data": {"state": "RUNNING", "previousState": "READY", "attempt": 1, "workerId": "worker-2",
             "error": null, "errorTruncated": false, "leaseUntil": "...", "availableAt": "...",
             "attemptEnded": null}}],
 "nextAfterSeq": 5, "hasMore": true, "gap": false}
```

- `entries`: `seq > afterSeq`, ascending, contiguous, at most `limit`. `nextAfterSeq`: the last returned `seq`, or
  `max(afterSeq, firstSeq - 1)` when none; it is the only value a client may use as its next `afterSeq`.
  `hasMore`: a retained entry with `seq > nextAfterSeq` exists. A page may end inside a transaction; a transaction is complete for the client when it holds the entry
  with `txEnd: true` and every entry of that `tx` before it (the server only stores whole transactions).
- `gap`: `true` when `afterSeq < firstSeq - 1`, that is when entries after the cursor were deleted by retention
  (also on a first request to a history whose prefix is pruned). The page then starts at `firstSeq`; the entries
  before it cannot be certified by a later `txEnd`, so a client must not fold across a gap. When nothing is
  retained (fully pruned) the response is `entries: []`, `gap: true`, `nextAfterSeq = lastSeq`, `hasMore: false`:
  the client has nothing more to ask for until a requeue adds a suffix, which it then reads without a gap.
- `recorded`: the run has a history (created by `RunCreator` after V14). `false`: `entries` is `[]`, the numeric
  fields are `0`, `replayable` is `false`. It does not depend on sequencer progress: a new run is `recorded: true`
  with `lastSeq: 0` until its first entries are sequenced.
- `replayable`: `recorded` and `firstSeq = 1` and `lastSeq >= 1`: states can be folded. `false` with entries means
  a suffix only (the prefix was pruned): it can be listed, not folded.
- `lastSeq`, `lastTx`: the highest entry and transaction numbers issued so far (`next_seq - 1`, `next_tx - 1`),
  whether or not retention has deleted them; high-water marks, not cursors. `firstSeq = lastSeq + 1` means
  nothing is retained.
- `live`: the run is not at rest. `caughtUp`: no committed inbox row of this run in this snapshot. `complete`:
  `!live && caughtUp && !hasMore`; it can become `false` again after a requeue.
- `truncatedAfterSeq`: the last entry kept when the cap was reached, always a transaction end; `droppedCount`
  counts what was dropped since. A truncated history still becomes `complete`.
- Order guarantee: [Order](#order) (per run: exact per row, whole transactions, recorded causes first; not
  commit order).
- `404` unknown run; `400` bad parameters; `503` (`Retry-After: 1`) on statement timeout.

### `GET /runs/{id}/history/snapshot?tx=N`

The run after transaction `N`. `409` when not `replayable`; `400` when `N < 1` or `N > lastTx`.

```json
{"runId": "6f0c...", "tx": 3, "seq": 4, "ts": "...", "runState": "RUNNING",
 "workflow": {"id": "0a1b...", "name": "thumbnails", "version": 1},
 "tasks": [{"id": "a1...", "key": "list", "state": "SUCCEEDED", "attempt": 1, "workerId": "worker-1",
            "error": null, "fanOut": null, "copiedFromTaskId": null, "createdTx": 1, "lastChangeTx": 3},
           {"id": "b1...", "key": "resize[0]", "state": "READY", "attempt": 0, "workerId": null,
            "error": null, "fanOut": {"key": "resize", "index": 0}, "copiedFromTaskId": null,
            "createdTx": 3, "lastChangeTx": 3}],
 "edges": [{"parent": "list", "child": "resize[0]", "fanOut": null}],
 "fanOuts": [{"key": "resize", "expanded": true, "count": 2}]}
```

- `seq`: the last entry of transaction `N`; `ts`: that entry's `ts`.
- `tasks`: the rows that exist after `N`, in the order of `GET /runs/{id}`. `edges`: the run's current edges
  whose two ends exist after `N`. `fanOuts`: every fan-out of the definition, `expanded`/`count` as of `N`.
- Folding rule (the web uses the same, `web/src/features/replay/fold.ts`), applied one whole transaction at a
  time: start from `RUN_CREATED.tasks` (state, `attempt` 0, other fields `null`), add children at
  `FAN_OUT_EXPANDED` (`READY`, `attempt` 0), copy `state`, `attempt`, `workerId`, `error` of each `TASK_STATE`
  onto its task (creating it if unknown), set `runState` from `RUN_CREATED` / `RUN_STATE`. Invariant: when the
  history is `complete` and not truncated, the fold of all entries equals the run's rows in `state`, `attempt`,
  `workerId`, `error` (cut as recorded), the task set and the run state. Lease deadlines and `availableAt` are
  not part of a snapshot.

### `GET /runs/{id}/rerun-preview?fromTask={key}`

```json
{"sourceRunId": "6f0c...", "sourceState": "FAILED", "allowed": true, "reason": null,
 "fromTask": {"taskId": "c1...", "key": "collect", "fanOut": null},
 "workflow": {"id": "0a1b...", "name": "thumbnails", "version": 1, "latestVersion": 2},
 "paramsNote": "outputs of copied tasks were computed with the source run's params",
 "counts": {"COPY": 3, "RERUN": 2, "RUN": 1, "DROP": 0},
 "size": {"tasks": 6, "edges": 5, "maxRunTasks": 10000, "maxEdges": 50000},
 "tasks": [{"key": "list", "sourceTaskId": "a1...", "sourceState": "SUCCEEDED", "plan": "COPY", "initialState": "SUCCEEDED"},
           {"key": "resize[0]", "sourceTaskId": "b1...", "sourceState": "SUCCEEDED", "plan": "COPY", "initialState": "SUCCEEDED"},
           {"key": "resize[1]", "sourceTaskId": "b2...", "sourceState": "DEAD", "plan": "RUN", "initialState": "READY"},
           {"key": "collect", "sourceTaskId": "c1...", "sourceState": "UPSTREAM_FAILED", "plan": "RERUN", "initialState": "PENDING"},
           {"key": "publish", "sourceTaskId": "d1...", "sourceState": "UPSTREAM_FAILED", "plan": "RERUN", "initialState": "PENDING"}]}
```

- `plan`: exactly one of `COPY | RERUN | RUN | DROP` per source row; `tasks` in the order of `GET /runs/{id}`;
  `initialState` `null` for `DROP`. `counts` sums to the number of source rows.
- `size`: worst-case rows and edges of the new run (see Limits) and the limits in force.
- `allowed: false` with `reason`: `"source run is not at rest"` (it is `PENDING` or `RUNNING`, or tasks of a
  `FAILED` run are still pending, ready or running) or the limit message; the plan is still returned.
- `404` unknown run or re-run disabled; `400` `fromTask` missing or not a row of the run (a fan-out key such as
  `resize` is not a row). Read from one statement, no lock; POST computes the plan again under its lock.

### `POST /runs/{id}/rerun`

Request (`Idempotency-Key` header optional; unknown fields `400`):

```json
{"fromTask": "collect", "params": {"bucket": "retry"}}
```

Response `201` (new) or `200` (`duplicate: true`), `Location: /runs/{newId}`:

```json
{"run": {"id": "9d2e...", "workflow": {"id": "0a1b...", "name": "thumbnails", "version": 1}, "state": "RUNNING",
         "...": "the full GET /runs/{id} shape"},
 "rerun": {"sourceRunId": "6f0c...", "fromTaskKey": "collect", "fromTaskId": "c1...",
           "copied": 3, "rerun": 2, "run": 1, "dropped": 0, "createdAt": "..."},
 "duplicate": false}
```

Errors, in the order they are checked: `400` malformed key, unknown fields, `params` not an object or containing
U+0000; `404` unknown run or re-run disabled; `409` the key was used with a different request; (a duplicate
answers `200` here); `400` unknown `fromTask`; `409` source not at rest or workflow version missing; `400` run
limits; `413` above the body limit; `503` (`Retry-After: 1`) on lock or statement timeout.

### `GET /runs/{id}` and `GET /runs` (additive)

- `"rerun": {"sourceRunId", "fromTaskKey", "fromTaskId", "copied", "rerun", "run", "dropped", "createdAt"}` or
  `null`; `"reruns": [{"runId", "fromTaskKey", "state", "createdAt"}]`, the newest 20 re-runs of this run;
  `"history": {"recorded", "replayable", "firstSeq", "lastSeq", "lastTx", "truncatedAfterSeq"}` from
  `run_history_meta`.
- `tasks[].copiedFrom`: `{"runId", "taskId"}` for a copied row, else `null`. `GET /tasks/{id}` adds it too.
- `GET /runs?rerunOf={id}`: only re-runs of that run (newest first, existing paging).

### Events

Existing events and their golden payloads are unchanged. One new event:

```
event: run.rerun_created
data: {"runId":"9d2e...","sourceRunId":"6f0c...","fromTaskKey":"collect","copied":3,"rerun":2,"run":1,
       "dropped":0,"ts":"2026-12-09T10:20:01.400Z"}
```

Written to the outbox in the re-run transaction after the new run's `run.state_changed`; `ts` =
`run_rerun.created_at`. Routing (ADR 0008 rule extended): unfiltered streams, streams filtered on `runId`, and
streams filtered on `sourceRunId`. No event for sequencing or pruning.

### Configuration

| Property | Environment | Default |
|---|---|---|
| `flowyard.history.sequencer-interval` | `FLOWYARD_HISTORY_SEQUENCER_INTERVAL` | 250ms (50ms to 5s) |
| `flowyard.history.sequencer-batch-runs` | - | 100 |
| `flowyard.history.sequencer-batch-rows` | - | 5000 (500 to 50000) |
| `flowyard.history.sequencer-max-units` | - | 20 |
| `flowyard.history.max-entries-per-run` | `FLOWYARD_HISTORY_MAX_ENTRIES_PER_RUN` | 200000 (at least 1000) |
| `flowyard.history.retention` | `FLOWYARD_HISTORY_RETENTION` | 30d (`0` keeps forever; else at least 1h) |
| `flowyard.history.prune-interval` | - | 10m |
| `flowyard.history.prune-batch` | - | 5000 |
| `flowyard.history.page-max` | - | 2000 (at most 10000) |
| `flowyard.rerun.enabled` | `FLOWYARD_RERUN_ENABLED` | true |
| `flowyard.rerun.statement-timeout` / `lock-timeout` | - | 10s / 2s |

Startup refuses values outside the ranges shown. There is no switch to stop recording: the triggers always write,
and the sequencer always runs on the leader. `max-entries-per-run` is copied into a run when it is created; a
later change, or a replica configured differently, affects only runs created afterwards by that replica. With `flowyard.rerun.enabled=false` both re-run routes answer `404`.

### Metrics

| Metric | Type | Meaning |
|---|---|---|
| `flowyard_history_entries_total{kind}` | counter | Entries sequenced by this replica. |
| `flowyard_history_discarded_entries_total{reason}` | counter | `truncated` (beyond the cap) or `unrecorded` (run without history). |
| `flowyard_history_sequence_lag_seconds` | histogram | `sequenced_at - ts` per entry; buckets 0.01 to 60 s. |
| `flowyard_history_sequencer_unit_seconds` | histogram | One unit (one run, one transaction). |
| `flowyard_history_sequencer_failures_total` | counter | Units that failed or timed out. |
| `flowyard_history_settle_lag_seconds` | gauge, leader only | Age of the oldest mark that is not ripe (0 when none). |
| `flowyard_history_inbox_oldest_seconds` | gauge, leader only | Age of the oldest inbox row, taken from the first row of each run with rows (0 when empty). |
| `flowyard_history_pruned_entries_total` | counter | Entries deleted by retention. |
| `flowyard_reruns_total{result}` | counter | `created`, `duplicate`, `conflict`, `not_at_rest`, `invalid`, `busy`. |

`flowyard_leader_loop_last_pass_timestamp_seconds{loop}` gains `history-sequencer` and `history-pruner`. Grafana
row "History": sequence lag p99, settle lag, inbox oldest seconds, entries per second by kind, re-runs by result.
Alert suggestion: `max(flowyard_history_inbox_oldest_seconds) > 30` for 2 min; the settle lag tells an open
transaction (high) from a stopped sequencer (zero).

### Dashboard behaviour

- **Entry points.** The run page gets a "Replay" mode (deep link `/runs/:id?replay=<tx>`), offered when
  `history.replayable`. With `recorded` and not `replayable` (prefix pruned) the page offers "History" instead: the
  list of stored entries with "entries 1 to N were removed by retention", no scrubber and no graph states. Without
  `recorded`: "No history recorded for this run". A deep link to a run that is not replayable opens that view with
  the notice; a `tx` beyond the last transaction opens the last one.
- **Loading.** Up to 20,000 entries are loaded in pages and folded in the browser. Above that, pages around the
  selected position are loaded on demand and a jump asks `history/snapshot?tx=` (debounced 150 ms), then folds
  forward. A run whose history is not `complete` follows [Live replay](#live-replay-and-the-sse-stream).
- **Scrubber.** One position per transaction, from 1 (`RUN_CREATED`) to the last complete transaction. The graph
  shows the fold at that position: node states as in the live view, fan-out children present from the transaction
  of their `FAN_OUT_EXPANDED` on (in which the source is already `SUCCEEDED`), the tasks changed by the selected
  transaction highlighted, run state in the header. Ticks mark transactions with a `cause` and failed attempts.
  The track is labelled "changes in order", not a time axis; a truncated history ends with "history truncated
  here".
- **Readout.** Position `N / last`, time of the transaction (absolute and relative to run start), and its entries:
  kind, task key, `previousState -> state`, attempt, worker, cause, and from `attemptEnded` the outcome
  ("attempt 2 by worker-1 failed: HANDLER_ERROR", "released, not counted", "ended, reason not recorded"), the
  lease deadline "as set at this change", error (expandable). Selecting an entry
  highlights its task; it does not show a state between entries.
- **Play / pause / speed.** Play advances by transaction using the `ts` gaps scaled by the speed (0.5x to 50x,
  default 10x), each gap capped at 2 s of wall time and negative gaps treated as zero. Reaching the end stops,
  except while the history is not `complete`, where play stays "at live" and follows new transactions. Moving
  backwards leaves "at live"; "Go live" returns.
- **Stepping.** Previous/next transaction, and with a selected task "previous/next change of this task".
  Keyboard: Left/Right, Home/End, Space, `[`/`]` (selected task). The scrubber is a slider with `aria-valuenow`
  and `aria-valuetext` ("change 17 of 42, resize[0] RUNNING"); `prefers-reduced-motion` disables transitions.
- **Task drawer in replay.** The task as of the position and its entries only; log lines up to the position's
  time for the attempt shown.
- **Re-run from here.** In the task drawer of a run at rest. Opening it calls the preview and shows the plan:
  counts, the task list grouped by `COPY` ("output reused"), `RERUN`, `RUN` ("did not succeed in the source; runs
  again"), `DROP` ("recreated by the fan-out"), the nodes coloured by plan, the size against the limits, the
  workflow version used. A params editor is prefilled; changing params shows `paramsNote`. Submitting sends one
  `Idempotency-Key` generated when the dialog opened. For a run not at rest the action is disabled with the
  reason ("2 tasks of this failed run are still running"). Errors are shown in the dialog.
- **Lineage.** A re-run's page shows "Re-run of <source run> from <task>"; the source lists its re-runs. Copied
  nodes are distinguishable on the graph and in the drawer, in live and replay modes.
- The visual design follows the existing tokens and is specified separately; the behaviour above is the contract.

## Tests that must exist

Against a real PostgreSQL 16, connected as `flowyard_app` with the roles of `scripts/db/init-roles.sh`; sequencer
and pruner as plain objects that can exist twice on one database; the background loops off unless stated.
`settle()` in tests takes a mark, waits until it is ripe and runs units until nothing is left.

1. `HistoryOrderIT`, late low transaction: `A` writes an entry and stays open; `B` writes and commits;
   (schedule 1) a pass runs here; `A` commits; settle. Both schedules give `A`, `B`, and in schedule 1 the first
   pass moves nothing. A mutant that ignores ripeness fails.
2. Open transaction writing past the mark: `A` writes; `B` writes and commits; a mark is taken; `A` writes again
   and commits; passes until settled: the history is `B`, then both entries of `A` together; no pass ever stores
   one entry of `A` without the other. Same schedule with the cap placed between `A`'s two entries: `A` is
   dropped whole. Mutants: maximum over `id <= V` only; admission by finished xid without `V` (the `C`/`D`
   schedule of Settling) each fail.
3. Dependency over a lower id: `T2` writes for task A, then blocks on task B held by `T1`; `T1` changes B and
   commits; `T2` changes B and commits: `T1` before `T2`, `T2` contiguous, with and without passes in between.
   Mutants ordering by `id` or by `min(id)` fail.
4. Mark premises: a mark is not ripe while a writer is open on another connection, in another database of the
   cluster, or prepared (ripe after `COMMIT PREPARED` and after `ROLLBACK PREPARED`); a transaction whose first
   write is `flowyard_history_append` has its xid before its id; a mutant that draws `V` after `N` fails a
   targeted interleaving; marks are dropped when the sequencer's connection is replaced; a sequencer on a hot
   standby moves nothing and reports failures. Logical restore: a dump with unsequenced inbox rows, pending
   rows and high `staged_xid` restored into a fresh cluster with a lower xid counter: the API start rebases,
   then new writers' entries are staged and sequenced after the imported ones, nothing skipped or merged. Savepoints: released savepoint then outer rollback leaves no
   entry; rolled-back savepoint then outer commit leaves only the outer entries, in one transaction.
5. Determinism under stress: many threads committing or rolling back random changes on the rows of two runs,
   some transactions (claims) spanning both, while two sequencers with their own marks pass at random;
   afterwards per run `seq` is `1..n`, `tx` gap-free, every committed change once, every transaction contiguous,
   per-task `previousState` chains, no pending row left, and the stored order equals the order computed offline
   from a copy of all inbox rows (`last(T)`, `id`). Repeated. Liveness variant: writers on one run faster than
   one unit's budget, `sequencer-max-units` 1, a sequencer handover midway: `lastSeq` keeps advancing while the
   writers are active (a mutant that replaces the target every pass fails).
6. Fold equals rows: diamond, fan-out (2 and 0 children, and one source with two fan-outs of which one is empty,
   through `TaskStore.succeed`: exactly one `FAN_OUT_EXPANDED` inbox row per non-empty fan-out before
   sequencing, both fan-outs expanded at the source's position; the same with the previous worker's SQL), retries
   to success, retries to `DEAD`, requeue, cancel mid-run, reaper reclaim, sweep repair: the fold of all entries
   equals the run and task rows; causes where expected. A failure while an independent sibling is still running:
   entries continue after `RUN_STATE FAILED`, `live` stays true until the sibling ends.
7. Attempt attribution: claim, success, retry (`HANDLER_ERROR`, `ATTEMPT_TIMEOUT`), reaper retry and reaper dead
   (`LEASE_EXPIRED`, `REAPER`), `RELEASE`, `RELEASE_UNRECORDED`, `RELEASE_UNKNOWN_CLAIMS`, `RELEASE_COUNTED`
   (`ENDED_UNRECORDED`); a release after an earlier failed attempt (the entry's `error` is the older error,
   `outcome` `RELEASED`, the fold equals the row); a retry followed by a counted release on the same pooled
   connection (the second is not tagged); a last-attempt failure with 500 descendants sets the tag once.
8. Atomic visibility: no position shows a fan-out source `SUCCEEDED` without its children, a cancelled run with
   an uncancelled task, or a promoted child before its last parent's success; no parameter addresses an entry.
9. Reads: a response comes from one snapshot (a finish committed between two test hooks is either wholly absent
   with `complete: false` or present); paging with `limit` 2 from `nextAfterSeq` returns every entry once while
   `lastSeq` runs far ahead; `complete` only at rest with an empty inbox; `complete` returns to `false` after a
   requeue; a fully pruned run answers an old cursor with the empty gap response (`hasMore: false`), and after a
   requeue the same cursor reads the new suffix; pruning between two pages of one transaction returns `gap: true`, and the client drops the partial
   transaction and shows the suffix list.
10. No new waits on the hot path: with a sequencer holding the history lock inside an open unit, and with a
    pruner batch open, claims, completions and materialisations of that run complete; the randomized mix of
    ADR 0004 (test 11) with sequencer and pruner threads: no `40P01`, `pg_stat_database.deadlocks` unchanged, I1
    to I10 at rest; no execution statement waits on an advisory lock (`pg_locks` sampled).
11. `HistoryBacklogIT`: sequencer stopped while 300,000 entries accumulate for one run and 50,000 across 500
    others, including a cancel of a 10,000-task run and a requeue whose descendants also depend on another dead
    root (two entries per descendant), and a run that staged its whole backlog before its first move crossed
    the cap; then started with `work_mem` at its default: `EXPLAIN (ANALYZE, BUFFERS)` of the staging, move
    (including the inbox side of its delete) and discard statements shows index access only and buffer counts
    within a fixed bound for `K + G` at 10 % and at 100 % of the backlog; every unit commits, progress survives
    a killed pass, the truncated run's inbox and pending rows drain in bounded discard units, history reads stay
    under 100 ms.
12. Truncation: cap 1,000 with a 300-entry cancel transaction crossing it: the history ends at the last
    transaction end at or below 1,000, `truncatedAfterSeq` is that `seq`, later transactions are dropped and
    counted, the inbox and pending rows drain. Two sequencers configured with caps 1,000 and 2,000 racing before
    the first crossing cut at the same transaction (the run's stored `max_entries`).
13. Retention: 12,000 entries with batch 5,000: after each batch `firstSeq` is the lowest stored `seq` and the
    rest is readable; `pruned_at` only when empty. A run that failed 31 days ago whose last sibling finishes
    today is not pruned, with that entry still in the inbox, staged, or sequenced concurrently with the batch
    (deterministic hooks around steps 2 and 3); it is pruned `retention` after that entry. A requeue between
    batches stops the pruning; its tail is pruned later. A discarded tail of a truncated run restarts the clock.
    Orphans removed; two pruners delete each row once. Locks, both orders: with a pruner batch open a
    completion of another run proceeds and a requeue of that run waits for one batch; with a sequencer unit or
    a worker holding its lock first, the batch ends without waiting; an old `FAILED` run with a working fan-out
    sibling is never locked.
14. Snapshot: for every `N` of test 6's runs, `snapshot?tx=N` equals the fold of transactions `1..N`; `409` when
    not replayable, `400` beyond `lastTx`.
15. Eligibility: a run created before V14 that is running during the migration, and one requeued after it:
    `recorded: false`, their inbox rows discarded and counted, no `run_history` row; a run created after V14 is
    `recorded: true` before its first entry is sequenced; re-run works for a pre-V14 source.
16. `EventContractIT`: existing golden payloads unchanged; `run.rerun_created` golden payload and routing.
17. Live catch-up (`HistoryLiveIT`): a run of 200 sleep tasks with one task that goes `DEAD` early; a client
    follows the client algorithm with the loop slowed to 2 s, a forced `stream.resync`, a dropped stream, and a
    cap crossed midway in a variant: it ends with `complete: true`, its list equals the stored history, each
    entry once, and it did not stop at `run.finished`.
18. Re-run plans (`RerunIT`): linear chain from the middle; diamond from one branch; an unrelated failed branch
    (`RUN`); a `DEAD` and a `CANCELLED` ancestor of `X` (in `RUN`, and they start before `X`); from a fan-out
    source (children `DROP` only, fresh children materialised); from a join; from one child with a dead sibling
    (source and succeeded siblings copied, dead sibling recreated exactly once); from a root. For each: every
    source row has one plan, preview counts = inserted rows = `run_rerun` counts = response, copied
    `input`/`output` byte-equal, copied rows never claimed, the new run succeeds, the source unchanged.
19. Re-run eligibility: source `RUNNING` `409`; source `FAILED` with an independent sibling still `RUNNING`
    `409`, then `201` once it ended (the sibling is not executed twice); a requeued source with another task
    still `DEAD` `409` while it runs; a requeue of the source waits for the re-run transaction, both orders.
20. Re-run limits: a source created under a higher `max-fan-out-items` with one copied expansion (accepted at
    its real size) and one fan-out still to expand (counted at today's limit); above `max-run-tasks` `400` in
    preview and POST with equal numbers.
21. Idempotency: same key same body `200` duplicate, also after the source was requeued; same key other body
    `409`; 20 concurrent requests with one key and one body: one run, nineteen duplicates; two concurrent
    requests with one key and different bodies: one `201`, one `409`; the three-way interleaving (retry's first
    lookup misses, winner commits, source is requeued, retry takes the lock): `200` duplicate; key order and
    absent/`null`/`{}` params hash equally; params `9007199254740992` and `9007199254740993` with one key: the
    second is `409`, and each stored run has the number it was asked for.
22. Origin and auth: `run_rerun` row, `GET /runs/{id}.rerun`, `reruns`, `GET /runs?rerunOf=`,
    `RUN_CREATED.origin` for API, trigger and re-run runs; every new route `401` without the token.
23. Migration and roles: V14 on a database with runs and on an empty one, run as `flowyard_owner`; then as
    `flowyard_app` a real task transition writes its entry, a mark is taken (`nextval`, `pg_current_xact_id()`)
    and a unit moves it. No source file other than `flowyard_history_append` inserts into the inbox.
24. `HistoryFailoverContainerIT` (compose HA stack, two API replicas): the API leader is killed during a
    500-task run; the new leader sequences the backlog; the stored order equals the offline order of test 5,
    fold equals rows; `flowyard_history_inbox_oldest_seconds` below 2 s within 10 s of the new term.
25. Web unit: `fold` by transaction (every kind, fan-out, copied rows, truncation, unknown task), the live
    cursor (only `nextAfterSeq`, incomplete transaction withheld, `gap`, wake-ups, resumes after `complete`),
    player, preview grouping, suffix-only view, deep links, keyboard map.
26. Playwright `replay.spec.ts` (headless, compose stack): a fan-out workflow with a task that fails once: open
    Replay on the finished run, position 1 shows roots ready, the fan-out transaction shows the source succeeded
    and the children together, the retry shows its error and outcome, play at 50x reaches the end and the graph
    equals the live view; "Re-run from here" on the join shows the plan, submit, navigate, copied nodes marked,
    a double submit creates one run. Second test: Replay on a running run stays at live and reaches the final
    state without reload.
27. Benchmark, see below.

### Hot-path cost and acceptance

What the hot path gains, stated as writes rather than round trips: per recorded transition one more logged heap
insert, one B-tree insert (the inbox has one index), one `nextval`, and their buffer locks, executed while the
transaction holds its task row locks. It gains no client round trip, no commit, and no lock held until commit
that another transaction requests. Whether
that fits ADR 0004's budget is a measurement; no percentage is predicted here.

`scripts/bench.sh` gains what it lacks today: the rare-path fixtures below, a timer around the completion
transaction in the bench worker, and a sampler. Before and after on the same host and settings as ADR 0005,
three repetitions, medians in `docs/benchmarks.md`.

Gates:

- **Throughput**: 2,000 and 8,000 `echo` tasks, 1 and 8 workers, and 16 concurrent runs: every median of five
  repetitions at least 90 % of the baseline (`main`) measured just before, after a 2,000-task warm-up per worker
  count, with the workers' idle poll backoff bounded at 200 ms for both (see the deviation "Bench method" below).
- **Rare paths**, elapsed time of the transaction: a wide promotion (one parent, 2,000 children), a cancel and a
  requeue of a 10,000-task run: each at most 25 % slower than the baseline.
- **Waiting**: during the 8-worker 8,000-task run, `pg_stat_activity` is sampled every 100 ms for the backends
  whose `application_name` is a worker's and whose `state` is `active`. Two separate gates on the median of three
  repetitions: the share of those samples with `wait_event_type = 'Lock'` may rise by at most 2 percentage points,
  the share with `wait_event_type = 'LWLock'` by at most 5 percentage points, against the baseline. (No attribution
  to a relation is attempted: PostgreSQL 16 does not report one for these waits.)
- **Sequencer keeping up** during the same run: the expected number of entries follows from the run's shape
  (the bench run has no retries; a repetition with one is discarded). The history must become `complete` with
  `lastSeq` equal to that number, and the settle time of the run, `max(run_history.sequenced_at) - run.finished_at`,
  may be at most 3 s (median over the repetitions); the p99 of `sequenced_at - ts` over the run's entries (every
  entry of the window) must be below 1 s.

Report only, no threshold: WAL bytes per transition (`pg_stat_wal.wal_bytes` delta over the run window, with the
sequencer on and off, divided by transitions), completion transaction latency p50/p99, the sequencer's share of
WAL, inbox dead tuples at the end.

If a gate is missed: record the figures; the levers, in order, are deriving `PENDING -> READY` in the fold
instead of recording it (a third fewer entries), then shrinking the entry, decided in an amendment. A new lock
in the hot path is not a lever.

## Invariants kept

- ADR 0004 I1 to I7 and ADR 0006 I8 to I10: no execution statement changes what it locks or writes on existing
  tables; two single-row statements of the failure path gain a `set_config` select item. Fan-out statements are
  unchanged.
  A copied fan-out source satisfies `ck_task_instance_fan_out_expanded`.
- ADR 0005: event names and payloads unchanged; the outbox, its reader and cleaner unchanged.
- ADR 0007: the two loops are leader-only and safe when two leaders overlap: the stored order does not depend
  on who sequences (P4, Settling), each unit runs under the per-run lock, pruning decides and deletes under
  the run row lock and that lock.
- ADR 0008: trigger-created runs record their origin in `RUN_CREATED`; `GET /runs/{id}.trigger` unchanged.

## Review findings

First review (15 findings):

| # | Finding | Answer |
|---|---|---|
| 1 | Order depended on the drain schedule and was called commit order | Resolved: order defined on committed data (`last(T)`), commit order not claimed, admission by ripe mark with the maximum over the whole transaction; tests 1 to 5. |
| 2 | Entries expose states no reader saw; cap can freeze a partial transaction | Resolved: positions are transaction ends; a transaction is staged, moved, capped and dropped only whole; tests 2, 8, 12. |
| 3 | `FAILED` is not stopped | Resolved: "at rest" defines `live`, `complete`, pruning and re-run eligibility; tests 6, 17, 19. |
| 4 | Pre-V14 runs fire the new triggers; new runs look unavailable | Resolved: eligibility is the meta row written at creation; test 15. |
| 5 | Retention marks surviving rows pruned, ignores tails and reopen | Resolved: clock on `last_entry_at`, decision under run lock and history lock in a fresh statement, empty inbox required, `first_seq` advances by rows deleted; test 13. |
| 6 | `lastSeq` used as a cursor; inconsistent snapshot | Resolved: `nextAfterSeq`/`hasMore`, one snapshot, `complete`, and `gap` when pruning passed the cursor; test 9. |
| 7 | SSE interleaving and provisional entries | Resolved by removal: SSE is a wake-up only; test 17. |
| 8 | Unbounded drain; on-demand reads repeat it | Resolved: staging and moving each read at most `K + G` rows, no statement ranks the backlog, reads never sequence; test 11. Rejected: splitting one transaction across units (a position must be whole; `G` is bounded by `max-run-tasks` and measured). |
| 9 | Accounting of moved, inserted, dropped | Resolved: one final `SELECT`, rules for the empty insert, sticky truncation. |
| 10 | `RERUN` and `DROP` overlap; `dropped` not stored | Resolved: one plan per row, four counts stored; test 18. |
| 11 | Re-run limits after configuration changes | Resolved: actual rows plus worst-case future expansions, same in preview and POST; test 20. |
| 12 | Idempotency races | Resolved: lookup before the lock, again under the lock before eligibility, and after a unique conflict; hash of the stored `jsonb` value; test 21. |
| 13 | Acting worker vs row owner; retry vs release | Resolved: row fields from `NEW`, `attemptEnded` from `OLD`; reason bound on single-row statements and read with `nullif`; untagged counted endings are `ENDED_UNRECORDED`, not guessed; test 7. |
| 14 | Requeued run with pruned prefix | Resolved: `recorded` vs `replayable`, suffix-only view. Rejected: a baseline checkpoint. |
| 15 | Hot-path cost was an estimate | Resolved: no prediction; gates on throughput, rare paths and wait-class shares with a defined sampler; WAL and latency report-only; fixtures and timers added to the bench. |

Second review (12 findings):

| # | Finding | Answer |
|---|---|---|
| 1 | `id <= L` filtered before `max(id)`: an open transaction's later entries split and reorder | Resolved: a transaction is staged only when finished (xid `<= N`), with the maximum over all its entries, and admitted only if that maximum is `<= V`; test 2 runs the schedule with and without a cap. |
| 2 | Each unit ranked the whole backlog; transaction size underestimated | Resolved: `run_history_pending` holds one descriptor per finished transaction ordered by `(run_id, last_id)`; staging resumes from `staged_xid`; `G` counts two entries per row for requeue; test 11. |
| 3 | Revoked `INSERT` breaks the invoker-rights function; sequence read needs a grant | Resolved: no revoke and no grant; plain default table privileges, `nextval` for the mark; test 23 runs as `flowyard_app`. `SECURITY DEFINER` rejected as unnecessary. |
| 4 | Retention can delete right after a late entry; eligibility read before the lock | Resolved: see first-review 5. |
| 5 | Proof needs one writable primary; prepared writers; standby | Resolved: stated in Settling (one connection, marks dropped with it, standby stops the sequencer, prepared transactions delay only); test 4. |
| 6 | Same-body retry can get `409` after a requeue | Resolved: second lookup under the source lock before eligibility; test 21. |
| 7 | Fan-out statement turned an `INSERT` into a `SELECT` under `.update()` | Resolved: no fan-out statement changes at all; the entry is written by an insert trigger (third review, 5). |
| 8 | "Never contradicts what any transaction saw" is too strong; multi-run transactions | Resolved: the claim is removed; guarantees are per run and per recorded dependency, with the non-guarantees listed; test 5 spans two runs, test 4 covers savepoints. |
| 9 | `set_config` per returned row; `''` on pooled connections; legacy retry looks like counted release | Resolved: see first-review 13. |
| 10 | Pruning between pages moves `firstSeq` past the cursor | Resolved: `gap` in every response; client rule; test 9. |
| 11 | Exact `leaseUntil` promised although heartbeats are not recorded | Resolved by dropping it: `leaseUntil` and `availableAt` exist only in entries, as the values written at that transition; snapshots and the fold do not carry them. |
| 12 | The 1 % wait gate is not reproducible | Resolved: replaced by wait-class shares over a defined backend set and interval; see Hot-path cost. |

Third review (10 findings and 4 carried over):

| # | Finding | Answer |
|---|---|---|
| 1 | Logical restore breaks `staged_xid` and pending rows | Resolved: automatic recovery is claimed for physical recovery only; lineage check at API start and a rebase under an exclusive inbox lock; test 4. |
| 2 | Discard of pending rows unbounded; `pg_stat_statements` cannot show a scan | Resolved: `K` pending and `K` inbox rows per unit, run discoverable through either table, bounds asserted with `EXPLAIN (ANALYZE, BUFFERS)`; test 11. |
| 3 | Replacing the mark every pass starves a busy run | Resolved: the target is pinned in the run's meta row until staging reaches it; test 5. |
| 4 | Pruner locks the run before checking rest and waits for the history lock | Resolved: rest is preselected, both locks are taken without waiting; test 13. |
| 5 | Fan-out append lacked a terminal operation; cost is per fan-out | Resolved by removal: no worker statement, a statement-level insert trigger writes the entry; test 6. |
| 6 | Old-worker fallback loses graph history | Resolved: the trigger captures the children insert every worker version makes; an empty expansion follows from the source's success. |
| 7 | Cap decision depends on the replica's configuration | Resolved: `max_entries` stored per run at creation; test 12. |
| 8 | Idempotency hash and params have different numeric domains | Resolved: hash of the stored `jsonb` value, exact decimals; test 21. |
| 9 | `lastSeq` after full pruning; endless empty page | Resolved: `lastSeq` is the issued high-water mark, `hasMore` looks at retained entries, empty gap response specified; test 9. |
| 10 | Lag gate ignores entries never moved | Resolved: expected count and completion deadline, p99 over the whole window. |
| R1-8, R2-2 | Bounds not verified | Resolved with 2. |
| R1-12 | Numeric ambiguity | Resolved with 8. |
| R2-5 | Prepared writers; logical restore | Resolved: orphaned prepared transactions named as an operator condition; logical restore with 1. |
| R2-7 | Fan-out call | Resolved with 5. |

## Consequences

- Every run keeps a durable account of its changes whose order does not depend on when or by whom it was
  assembled, readable during the run and for `retention` after its last entry.
- The order is causal per run: exact per row, whole transactions, recorded causes first. It does not tell which
  of two unrelated transactions committed first. The API and the UI say so.
- The replay's live end trails reality by the settling delay (normally under a second; at worst as long as the
  longest open writing or prepared transaction in the cluster). The live view is unaffected.
- Each recorded change costs one logged insert with one index entry in its transaction, and later one staging
  read and one move. History becomes the largest table in long-lived installations; retention and the per-run
  cap bound it.
- A mark consumes one transaction id and one sequence value (at most four per second, only while the inbox is
  not empty).
- A re-run duplicates copied outputs; with `max-run-tasks` and the input/output limits this is bounded. Re-runs
  execute side effects again for every `RERUN` and `RUN` task.
- A logical restore must start the API (which rebases the history cursors) before any worker.
- A worker from before the upgrade records everything except failure reasons (`ENDED_UNRECORDED`).

## Alternatives considered

- **True commit order through a per-run serialization point** (a per-run lock or counter taken before commit):
  the lock would be held through the WAL flush, so completions of one run would commit one at a time. That is
  the run lock ADR 0004 removed, with the 270 tasks/s ceiling it measured.
- **Commit order from logical decoding**: exact, but needs `wal_level = logical` and a replication slot whose
  consumer must never stop (rejected in ADR 0005). **From `track_commit_timestamp` or commit LSN**: timestamps
  do not follow visibility order and the LSN is not exposed to SQL per transaction.
- **Order by the drain that first saw a transaction** (the first version of this ADR, and ADR 0005's reader):
  two schedules give two histories.
- **Settle by finished transaction id alone, without `V`**: simpler, but a finished transaction can be followed
  by a still-open one that sorts before it (the `C`/`D` schedule in Settling). **By `V` alone**: splits an open
  transaction. Both are kept.
- **Order by `id` alone, read directly from the inbox without a sequencer**: transactions interleave, so no
  prefix is a set of whole transactions.
- **A per-task version column**: an extra write in every hot update for an order P1 already provides.
- **A second inbox index or a commit-time descriptor written by the hot path** (to find `last(T)` without
  staging): more work in every execution transaction to save work in the sequencer.
- **Sequencing on demand in the read path**: a read cannot make a mark ripe; `caughtUp` tells the client instead.
- **Recording lease renewals** to replay exact lease deadlines: most of the outbox volume, for a field nobody
  scrubs.
- **Derive history from existing rows**, or **make `event_outbox` logged**: as before, best-effort sources and
  doubled WAL for data the history does not need.
- **Snapshot or baseline checkpoints**: unnecessary at the cap of 200,000; addable behind the snapshot endpoint.
- **Re-run that refuses when anything outside the selection failed**, **re-run on the latest version**: kept out.

## Open points to check at implementation

- That `pg_control_system()` is executable by `flowyard_app` as shipped (otherwise the lineage check runs as
  the owner during migration).
- The plans of the staging and move statements on PostgreSQL 16 (index order on `(run_id, xid, id)` with the
  `xid8` operators; the `LIMIT` stopping the scan).
- The size of `RUN_CREATED` for a 10,000-task run (about 1 MB of `jsonb`).
- Whether `hashtext` collisions in the advisory key need a second key component (expected not).
- Multi-node re-run and re-run on another version: not in this ADR.

## Deviations recorded at implementation

Backend:

- `pg_control_system()` is executable by `flowyard_app` on PostgreSQL 16 (`EXECUTE` for `PUBLIC`), so the lineage
  check runs in the API as the runtime role (open point resolved).
- Rebase: the sequence is checked with `nextval`. A `setval` is needed only when a restore left the sequence below an
  imported id; that needs `UPDATE` on the sequence, which `flowyard_app` does not have, and API start then fails with
  the permission error. `pg_restore` restores the sequence value, so the path is not taken in practice.
- The staging slice selects the xid as text under another output name: `ORDER BY xid` would otherwise bind to the text
  column (no index order, and text order of xids is not their numeric order). `HistoryBacklogIT` found it.
- Copied rows of a re-run keep `started_at`/`finished_at` null (they never ran in the new run); their idempotency keys
  are rendered for the new run like every other row.
- `POST /runs/{id}/rerun` reads its body with exact decimals (`JsonNodeFactory.withExactBigDecimals`), so `1` and `1.0`
  stay different requests, as Idempotency says.
- The sequencer closes its connection, dropping its marks, asynchronously when the term ends (the elector thread must
  not block).
- Tests: `HistoryBacklogIT` runs the units with `K = 1000`, so its fixed buffer bound (60 x (K + 100)) is far below the
  300,000-entry backlog; the mark-order mutant of test 4 is shown as the concrete interleaving (a writer with xid `> N`
  drawing an id `< V` when `N` is drawn first); "the same with the previous worker's SQL" in test 6 is the current SQL,
  since no worker statement changed; the hot standby of test 4 is a real streaming replica (`pg_basebackup -R`).
- History page window: the upper bound is written as `seq <= least(start, max - limit) + limit` (overflow-safe and
  an index bound); `seq - start <= limit` was a filter, so the first page read every later entry of the run.
  Test 11 checks reads by `EXPLAIN (ANALYZE, BUFFERS)` of the page query every 10 units once the run has history (no
  sequential scan of inbox or history, a fixed buffer bound, tables vacuumed and analyzed as autovacuum keeps them);
  the 100 ms is kept as the median of all reads, since one wall-clock sample on a shared runner is not a cost.
- The unit deletes take their keys as arrays (`last_id = ANY (ARRAY(...))`, `xid = ANY (...)`, `ctid = ANY (...)`):
  with analyzed statistics the planner joined `picked` to a sequential scan of the whole inbox (114,000 rows for one
  1,000-entry move). Test 11 found it once it analyzed the tables.
- Bench method (throughput gate): five repetitions instead of three, a 2,000-task warm-up instead of 200, and the
  workers' idle poll backoff bounded at 200 ms (`FLOWYARD_WORKER_MAX_POLL_INTERVAL`, product default 2 s) for the
  baseline and the branch alike; the threshold and the tasks/s definition are unchanged. Backed off to 2 s, a worker
  claimed a new run 0.2 to 2.2 s after its creation, as long as a 2,000-task run on 8 workers, so that case swung
  between about 550 and 1,400 tasks/s on one commit and three repetitions decided nothing; with 200 tasks of warm-up
  the first repetition after scaling to 8 workers ran 15 to 25 % slow. With the bound the first claim is 0.2 to
  0.5 s (reported as `first_claim_s.*`) and the 8-worker 2,000-task case measured 101 % of `main` over ten
  interleaved repetitions. Interleaved A/B runs (fresh stack per repetition, `main`, `2290244` and this branch) also
  showed that the array-keyed unit deletes cost no throughput: 8,000 tasks 96.8 % (1 worker) and 99.7 % (8 workers)
  of `2290244`.
- Bench round with that method (`build/bench/gate-baseline5.md`, `gate-branch9.md`): every gate passes except 8
  workers, 8,000 tasks, at 79.7 % of `main` (1 worker 96.1 %, 2,000 tasks 93.2 % and 91.2 %, 16 runs 98.1 % and
  106.7 %; waits, settle 0.16 s, lag p99 0.73 s and the rare paths pass). Over all 27 warm repetitions of that case
  in the interleaved runs and this round the branch median is 90.8 % of `main`'s: the cost sits at the threshold.
  Its cause is commit flushing, not locks: the workers' active samples are 49 % `LWLock:WALWrite` and 36 % CPU
  (PostgreSQL itself uses about two cores), and the branch writes 1.8 times the WAL per task (5.7 against 3.2 KB:
  about 1.5 KB from the sequencer's move, 0.3 KB from staging, 0.7 KB from the two inbox rows). Open, for an
  amendment: the WAL levers (shrinking the entry and the staging rows); no gate threshold is changed. Decided in
  the next item, and passed with it (see its last point).
- **Amendment: WAL per task (the levers of "Hot-path cost and acceptance").** Deriving `PENDING -> READY` in the fold
  does nothing for the failing case (its tasks are roots, two entries each), and the entries themselves cannot be
  dropped. The sequencer's share was the large one, so the amendment cuts what the move and staging write, and leaves
  the hot transactions, the order and every guarantee as they were:
  - `run_history` stores `TASK_STATE` in the same typed columns as the inbox (`t_state` ... `t_ended_failure`,
    `data` null), copied unchanged by the move. Readers (the history page, the snapshot) build the documented `data`
    object with `flowyard_history_entry_data(run_history)`, the function the move used before, so the API's
    entries are unchanged. A stored entry is about half its jsonb size (key names and formatted timestamps).
  - A transaction that one unit stages and moves is never written to `run_history_pending`. The unit keeps the
    transactions it staged in memory and passes them to the move statement as arrays; the move picks from the run's
    pending rows and those together (same order, same `K` bound, whole transactions) and writes the staged ones it
    did not pick as pending rows in the same statement. The result equals inserting them first and moving from the
    table: the unit is one transaction either way, and a pending row still exists exactly while its transaction is
    staged and not moved. A staged transaction with `last_id > V` (the case of test 4) still becomes a pending row;
    `HistoryOrderIT` asserts it. The rebase path and the tests that stage on their own keep the old `stage`.
  - Measured (8 workers, one 2,000-task run after a 2,000-task warm-up, `pg_current_wal_lsn()` from run creation
    until the history is complete, after `VACUUM ANALYZE` and a `CHECKPOINT`, per-relation split with
    `pg_walinspect`): 6,129 bytes per task before, 5,349 after. History relations 2.2 KB to 1.4 KB per task:
    `run_history` 918 to 464 bytes, `run_history_pending` and its key 352 to 0; the inbox (710) and the
    `run_history` key (236) are unchanged.
  - Gate after the amendment (same method, fresh `main` baseline, `build/bench/gate-baseline6.md` against
    `gate-branch10.md`, five repetitions, medians): every gate passes. Throughput 1 worker: 2,000 tasks 92.2 %,
    8,000 tasks 101.8 %, 16 runs 93.0 %; 8 workers: 2,000 tasks 96.2 %, 8,000 tasks 100.2 % (952.8 against 950.5
    tasks/s; 79.7 % before), 16 runs 90.3 %. Lock share -2.26 pp, LWLock share +3.40 pp; settle 0.045 s, lag p99
    0.653 s; rare paths 115.9 % (wide promotion), 117.9 % (cancel), 110.4 % (requeue). WAL per task in the probe
    run 4,982 bytes against 3,363 on `main` (148 %; 181 % before). The 16-run case on 8 workers is the closest to
    its gate.
- Bench: the lag p99 and the settle time are computed from the run's `run_history` rows (`sequenced_at - ts`, and
  `max(sequenced_at) - run.finished_at`), the exact per-entry values the histogram would hold; the rare paths run the
  statements of `RunCancellation`, `DeadLetters` and the completion in one psql transaction timed with `\timing`, on
  fixture runs that get a `run_history_meta` row on the branch; the completion timer `flowyard.task.completion`
  (report only) is applied to the baseline as a patch.
- Accepted, not changed: the `FAN_OUT_EXPANDED` trigger is a statement-level trigger with a transition table, so every
  `task_instance` insert (also run creation and re-run inserts of up to 10,000 rows, where the function returns at
  once) materialises the inserted rows in a tuplestore. Run creation is not a hot path; its cost is a memory copy of
  the inserted rows, and capturing the children from the insert every worker version makes is what keeps the graph
  history independent of the worker version.
- Review fixes: a pass continues at once when discovery returned a full batch of runs; the pruner pages its
  candidates by `(last_entry_at, run_id)` within a time budget and removes orphans also with `retention` 0; the
  lineage check also rebases when a persisted xid cursor is at or above the cluster's next xid (same identifier,
  lagging clone); the snapshot reads graph, summary and entries in one read-only REPEATABLE READ transaction with a
  statement timeout; the page window is computed without overflow; the sequencer connection uses the pool's driver
  properties and a session statement timeout; re-run requests with one `Idempotency-Key` queue on a transaction
  advisory lock (class "FLYR") before the second lookup, so losers answer the duplicate instead of a lock timeout.
- Bench round: the rare paths exceeded the 125 % gate (wide promotion 145 %, cancel 167 %, requeue 141 %), so
  `TASK_STATE` is no longer written by `flowyard_notify_task` per row. A statement-level `AFTER UPDATE` trigger with
  transition tables (`flowyard_history_task_states`) appends every state change of one statement in one `INSERT ...
  SELECT`: the xid is read first, the ids are drawn row by row in ascending task id behind an `OFFSET 0` fence, while
  the statement's row locks are held, so F2, F3 and P1 to P4 hold unchanged; only the order of the entries of one
  multi-row statement inside its transaction is now ascending task id for the bulk kinds (statement trigger) instead
  of the update order (both arbitrary before, both whole within the transaction); the multi-row statements of the
  row-trigger kinds (CLAIM batches, RELEASE_UNKNOWN_CLAIMS) keep the update order. `flowyard_notify_task` is V9's
  again (events only). The inbox has three writers: `flowyard_history_append`, the row trigger function and the
  statement trigger function. `HistoryBulkEquivalenceIT` checks that a bulk
  promotion, cancel and requeue record the same history as the row trigger did.
- The task-state trigger function runs with `enable_nestloop = off`: its plan of the transition-table join is cached
  per session, and a plan made for a single-row statement (a nested loop) made bulk statements quadratic (requeue
  of 10,000 rows: 6 s). With the hash join the rare probes measured 105 % (wide promotion), 124 % (cancel) and 117 %
  (requeue) of main.
- Final shape of the task-state recording (after two more bench rounds; full gate `build/bench/gate-branch6.md`: every
  gate PASS against `main`, throughput 94 % to 116 %, wide promotion 121 %, cancel 114 %, requeue 112 %, Lock -1.5 pp,
  LWLock +0.5 pp, settle 0.23 s, lag p99 0.86 s; WAL per task 175 %, report only):
  - Two writers split the transitions by kind so each change is recorded once: a row trigger with `WHEN (OLD.state IS
    DISTINCT FROM NEW.state AND NOT <bulk kind>)` for claims, completions, retries, releases, dead letters and the
    requeued task (no work at all for heartbeats), and the statement trigger for the bulk kinds (into `PENDING`,
    `UPSTREAM_FAILED` or `CANCELLED`, or out of `PENDING` or `UPSTREAM_FAILED`), which returns at once when the
    statement has none and turns nested loops off only around its insert. Both run at the end of the UPDATE that made
    the change, with its row locks held; the ordering proof is unchanged.
  - `TASK_STATE` entries are stored in typed inbox columns (`t_state`, `t_previous_state`, ..., `t_ended_failure`)
    instead of a jsonb object; `data` is null for them. The sequencer's move builds the documented `data` object with
    `flowyard_history_entry_data`, so `run_history` and the API are unchanged. This removes the per-row jsonb and
    timestamp formatting from the writing transactions.

## Amendment: a pass uses its own mark

Under load a mark is rarely ripe when it is taken: some writer is nearly always in flight. Until now a pass therefore
mostly worked with the mark of the pass before it, and an entry waited for up to two whole cycles. With a pause of 250 ms after each pass
and `W` of work per pass, the lag of an entry lay between `0.25 + 2 W` and `0.5 + 3 W` seconds, so its p99 was about
`0.5 + 3 W` whatever the length of the run. `W` grows with the entries per pass, and that is how faster completions reach the
gate's limit of 1 s (ADR 0004, "Amendment: statement forms").

A pass now looks again until its own mark is ripe, with pauses of at most 75 ms in all (the snapshot queries between them
come on top). The expected upper end is `0.25 + 2 (r + W)`, with `r` the time the mark needs. Both formulas are estimates for
a load of short transactions, not bounds: one long transaction still delays every entry that may sort after it. A pass whose
term ends, or whose thread is interrupted, during the wait stops there.

- *The order is untouched.* The wait only decides when a mark is looked at again. Whether it is ripe is decided as before: a
  later snapshot on the same connection with `xmin > N`. Staging, settling and moving are unchanged, so L1, L2, the gapless
  numbering and the pinned target that lets another replica take over hold as before.
- *A long transaction* costs the wait once. While an older mark is still unripe, passes do not wait.
- *Why so short.* The leader's loops share one thread (Spring's scheduler runs all fixed-delay tasks on a single one), so a
  waiting pass holds up the lease reaper and the sweep.
- *Not chosen.* A shorter interval lowers the same constant, but costs passes and commits all the time; larger batches do not
  help, since a pass moves about 500 to 1,100 entries of the 5,000 one unit may take.

`HistoryKeepsUpIT` covers a transaction that ends during the pass, one that stays open, a term that ends and an interrupt
during the wait, and the order with writers that overlap.
