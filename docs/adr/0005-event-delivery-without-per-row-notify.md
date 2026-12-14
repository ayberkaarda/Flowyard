# ADR 0005: Event delivery without per-row NOTIFY

Status: Accepted (stage 1; stage 2 measured and dropped, see Measured result)

## Context

After ADR 0004 throughput is flat at about 290 tasks/s for 1 to 16 workers, and 96 % of the busy connections
wait on `Lock:object` on `pg_database` (`docs/benchmarks.md`). That is the `NOTIFY` queue lock: a transaction
with a pending notification takes a database-wide lock before its commit and holds it until its commit record is
flushed. The V4 triggers call `pg_notify` for every task state change, lease renewal, run change and log line,
so a task costs four notifying commits (claim, `attempt N started`, completion, `attempt N succeeded`) and all
of them pass one at a time, one WAL flush each: about 1,200 per second on the benchmark host, whatever the
worker count.

The lock is taken per notifying transaction, not per notification. One `NOTIFY` per transaction from a
statement-level trigger, or a payload-free wake-up, costs exactly the same. The fix therefore has to remove
`NOTIFY` from every transaction on the hot path, not make it smaller.

What the consumers rely on (`docs/api.md`, `api/.../events`, `web/src/events`):

- Event names and payloads, `ts` taken from the row, `id` numbered by the API instance's `EventHub`.
- No replay. A reconnecting client reloads; `stream.resync` tells every stream to reload after the listener lost
  its connection.
- Rolled-back changes never appear. Changes that depend on each other arrive in the order they happened (the
  web merge compares `ts` per task and tolerates the rest).
- Delivery latency: p95 below 300 ms in `EventStreamIT` and in the Playwright run (`run-to-success.spec.ts`),
  typically below 20 ms today.

## Decision

1. **The triggers write an outbox row instead of calling `pg_notify`.** The payload is the same JSON text,
   built by the same code, including `type` and the existing truncation rules. No `NOTIFY` remains anywhere.
2. **The API reads the outbox by polling**, on its dedicated connection, every `poll-interval` (20 ms) while
   at least one stream is open. No wake-up notification of any kind.
3. **The read cursor is a snapshot, not an id.** A row is delivered in the first poll whose snapshot sees its
   transaction as completed and whose predecessor did not. Rows of one poll are published in `id` order.
4. **The outbox is `UNLOGGED` and short-lived.** Events are ephemeral by contract (no replay); rows are deleted
   after `outbox-retention` (30 s). A database crash empties the table and also breaks the reader's connection,
   which already produces `stream.resync`.
5. ~~Standalone worker log lines commit with `synchronous_commit = off`~~ (second stage, measured on its own:
   no gain, dropped; see Measured result).
6. The SSE contract, `EventHub`, `Subscription`, `EventController` and the web app do not change.

### Schema (migration `V9__event_outbox.sql`)

```sql
CREATE UNLOGGED TABLE event_outbox (
    id         bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,   -- sequence CACHE 1 (the default): required
    xid        xid8        NOT NULL DEFAULT pg_current_xact_id(),      -- top-level transaction id, never wraps
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    payload    text        NOT NULL                                     -- what pg_notify carried, with "type"
);
CREATE INDEX ix_event_outbox_xid ON event_outbox (xid);
ALTER TABLE event_outbox SET (autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = 5000,
                              autovacuum_vacuum_cost_delay = 0);
```

`flowyard_notify_task`, `flowyard_notify_run` and `flowyard_notify_log` are replaced (`CREATE OR REPLACE`,
same names, same triggers): the only change is `PERFORM pg_notify('flowyard_events', payload)` becoming
`INSERT INTO event_outbox (payload) VALUES (payload)`. The runtime role gets its rights through the existing
default privileges. If the server has no btree operator class for `xid8` the migration fails at `CREATE INDEX`;
then store `xid` as `bigint` (`pg_current_xact_id()::text::bigint`) and cast back in the queries. PostgreSQL 16
is the supported version.

`payload` stays `text` so `dispatch(String)` and the `run.finished` synthesis are reused unchanged. The
8,000-byte limit no longer exists, but the truncation code stays as it is: the contract (`error` at 1,000
characters, log message at 2,000 or less, `truncated`) is documented and tested.

### Reader algorithm

`PgEventListener` becomes `OutboxEventReader` (same lifecycle, backoff, `isListening`, `dispatch`). State, in
memory only: the previous snapshot `P` as `xmin`, `xmax` and its in-progress list `xip`.

- **Connect**: `SELECT pg_current_snapshot()::text` becomes `P`. Nothing older is delivered. After a
  reconnect publish `stream.resync` first, as today. *Amended:* also after the first connection if streams are
  already open (it was slow or failed at startup); they miss the events before `P` just the same.
- **Poll**, one statement, autocommit, READ COMMITTED:

  ```sql
  WITH s AS (SELECT pg_current_snapshot() AS snap)
  SELECT s.snap::text AS snap, o.id, o.payload
  FROM s LEFT JOIN LATERAL (
      SELECT id, xid, payload FROM event_outbox WHERE xid >= :prevXmax::xid8
      UNION ALL
      SELECT id, xid, payload FROM event_outbox WHERE xid = ANY (:prevXip::xid8[])
  ) o ON pg_visible_in_snapshot(o.xid, s.snap)
  ORDER BY o.id;
  ```

  The two branches are exactly "not completed in `P`" (`xip` lies below `xmax`, so they are disjoint), and both
  are index conditions: the cost depends on the new rows and on the number of transactions that were in flight,
  never on how long one of them stays open. Dispatch every row in the returned order, then set `P := snap`.
  With no rows the single null row still carries the new snapshot.
- **No subscribers**: every `idle-poll-interval` (500 ms) only `SELECT pg_current_snapshot()::text` and
  `P := snap`; rows are skipped unread. The reader checks the hub's subscriber count every `poll-interval`, so it
  switches to polling within one short interval after a stream opens. That first poll starts at the last idle
  snapshot, so a new stream may also receive what completed up to one `idle-poll-interval` before it opened, as
  one contiguous stretch in order, never with a gap. Older rows are not owed to a stream that did not exist yet.
  *Amended:* the reader counts the subscribers again after the idle snapshot returned and drops that snapshot if a
  stream opened meanwhile; it then polls from the old position at once. Without the second count, a change that
  completed after the new stream's client had loaded its state, but before the idle snapshot was taken, was in
  neither and stayed lost. The count is in memory: the idle cost is still one trivial statement per
  `idle-poll-interval`.
- **Stall**: if more than `outbox-cleanup-interval / 2` passed between the starts of two successful polls
  (monotonic clock), publish `stream.resync` after the batch. Any error closes the connection and takes the
  reconnect path.
- No `LIMIT`: a batch is what committed within one interval, or one large transaction (a cancel of a 10,000-task
  run is a few MB). Slow streams are still dropped by their bounded queue.

### Correctness

Definitions: a transaction is *completed* in a snapshot when it is no longer in progress there (committed or
aborted). Completion is monotone: completed in one snapshot, completed in every later one. `pg_current_snapshot()`
is the statement's own snapshot, so within the poll "row visible" and "its `xid` completed and committed" agree.
`xid` is the top-level id (`pg_current_xact_id()`), so savepoints and `EXCEPTION` blocks do not matter; rows of a
rolled-back subtransaction are simply invisible.

- **Exactly once, no gaps.** Snapshots `P0, P1, ...` of one connection are increasing. A committed row has a
  first snapshot `Pk` in which its transaction is completed; the poll with `(P(k-1), Pk)` selects it (not
  completed in `P(k-1)`, completed and visible in `Pk`), no earlier poll can see it, and every later poll
  excludes it because it is completed in the previous snapshot. A row with a low `id` that commits late is
  therefore delivered late, not skipped: ids are never compared across polls.
- **Never a change that did not happen.** Rows of aborted transactions are never visible.
- **Order.** If event `b` was written after the transaction of event `a` committed (same row: the second writer
  waited for the first; or `b`'s statement saw `a`'s effect, such as the run finish after the last task), then
  (1) `id(a) < id(b)`, because sequence values are handed out in real-time order with `CACHE 1`, and (2) every
  snapshot in which `b`'s transaction is completed was taken after `a`'s transaction completed, so `a` is in the
  same poll or an earlier one. Hence `a` is published first. Events of one transaction keep statement order.
  Two concurrent transactions that did not see each other may arrive in either order; with `NOTIFY` that order
  was the outcome of a commit race and carried no meaning. `docs/api.md` changes "in commit order" to "changes
  that depend on each other arrive in the order they were committed".
- **Why not the simpler cursors.** `id > last` skips a row whose transaction commits after a higher id was
  read. A grace window (`created_at < now() - w`) either loses transactions longer than `w` or adds `w` to every
  event. An `xmin` watermark (`xid < xmin`) stalls the whole stream behind any open writing transaction and can
  publish `b` before `a` when an unrelated in-flight xid lies between them.
- **Loss cases, all announced.** Streams open before the reader's first connection, reader connection lost, database crash or failover (unlogged table emptied,
  connection broken), reader stalled beyond the threshold: each ends in `stream.resync`.

### Retention

A cleaner in the API scheduler (it runs whether or not `flowyard.events.enabled` is set) wakes every
`outbox-cleanup-interval` (10 s), keeps the snapshot `C` it took on its previous pass, and deletes in batches:

```sql
DELETE FROM event_outbox WHERE id IN (
    SELECT id FROM event_outbox
    WHERE created_at < now() - :retention AND pg_visible_in_snapshot(xid, :c::pg_snapshot)
    ORDER BY id LIMIT :batch FOR UPDATE SKIP LOCKED);
```

A row is deleted only when it is older than the retention and its transaction was already completed one full
interval ago. A reader that polls at least every `outbox-cleanup-interval / 2` has therefore read it; a reader
that did not, says so with `stream.resync` (stall rule above). A transaction that commits long after it wrote
its event is covered by the snapshot condition, not by `created_at`. At 2,000 events/s the table holds about
80,000 rows. If no API runs, workers keep inserting and nothing deletes: the first pass after start removes the
backlog batch by batch, and `flowyard_events_outbox_oldest_seconds` (gauge) makes it visible. One pass deletes
at most `outbox-cleanup-batch` x `outbox-cleanup-max-batches` rows (100,000 by default) and runs on the
cleaner's own thread, not on the scheduler of the lease reaper and the sweep, so a backlog never delays reaping;
the following passes finish it.

### Several API instances

Each instance has its own reader, cursor and SSE numbering and shares nothing; every instance sees every event.
Tickets stay per instance as documented. Cleaners of several instances skip each other's locked rows; the
guarantee above holds for each cleaner separately. All instances must run with the same
`outbox-cleanup-interval`: a reader's stall threshold is half of its own interval, while a row can be deleted one
interval after it completed by whichever cleaner has the shortest interval. Nothing enforces this across
instances (it is not stored in the database); it is a deployment rule, documented in `docs/api.md`.

### Log lines with asynchronous commit (stage 2)

Measured and dropped: no gain above the noise (see Measured result). Kept here as the record of what was tried.

`TaskStore`'s standalone log write (`INSERT_LOG`) runs in an explicit transaction that starts with
`SET LOCAL synchronous_commit = off`. Lines written inside other transactions (`INSERT_LOG_LOCKED`) and every
state change stay synchronous. Trade-off: a line acknowledged within about three `wal_writer_delay` (600 ms)
before a database crash can be lost although its event was streamed; consistency is not affected, and log
writes are already documented as best effort (the attempt summary reports `null` for a missing line). It costs
two extra round trips per line, so it ships only if the benchmark shows at least 10 % over stage 1; otherwise
this point is dropped and the ADR amended.

### Configuration

| Property | Environment | Default |
|---|---|---|
| `flowyard.events.poll-interval` | `FLOWYARD_EVENTS_POLL_INTERVAL` | 20ms |
| `flowyard.events.idle-poll-interval` | `FLOWYARD_EVENTS_IDLE_POLL_INTERVAL` | 500ms |
| `flowyard.events.outbox-retention` | `FLOWYARD_EVENTS_OUTBOX_RETENTION` | 30s |
| `flowyard.events.outbox-cleanup-interval` | `FLOWYARD_EVENTS_OUTBOX_CLEANUP_INTERVAL` | 10s (at least 2s) |
| `flowyard.events.outbox-cleanup-batch` | - | 10000 |
| `flowyard.events.outbox-cleanup-max-batches` | - | 10 |

`reconnect-min-backoff` and `reconnect-max-backoff` stay; `check-interval` goes (every poll is a probe).
Startup fails when `poll-interval` or `idle-poll-interval` is not below `outbox-cleanup-interval / 2`. New
metrics: `flowyard_events_poll_seconds`, `flowyard_events_batch_size`, `flowyard_events_resync_total`,
`flowyard_events_outbox_oldest_seconds`.

### Latency budget

Commit to visible: unchanged. Wait for the next poll: 0 to 20 ms, 10 ms on average. Poll statement: about 1 ms.
Hub and SSE write: unchanged. Expected p50 about 12 ms, p95 about 25 ms, against the 300 ms budget (measured:
p50 11 to 24 ms, p95 24 to 39 ms, single events up to about 120 ms; see Measured result); the
"typically below 20 ms" sentence in `docs/api.md` becomes "typically below 40 ms". The first event after an
idle period is not slower, because an open stream keeps the reader on the short interval. Idle cost: 50
index probes per second per API instance with open streams, 2 trivial statements per second without.

## Consequences

- No transaction takes the notification queue lock; commits group at the WAL flush again.
- Every event costs one more insert (heap plus two index entries) in the transaction that causes it, without
  WAL because the table is unlogged, and one delete later. This is cheaper than the queue lock by a wide margin
  but not free; `ALTER TABLE event_outbox SET LOGGED` remains possible if crash-surviving events are ever wanted.
- Live latency gains up to one poll interval. Ordering is weaker only for independent concurrent changes.
- Stage 1 changes the database and the API only; workers need no change. An API instance still running the
  old listener receives nothing after the migration, so instances are replaced together (single instance today).
- Event payloads are no longer limited to 8,000 bytes; the limits stay by choice.
- Identical payloads in one transaction are no longer collapsed (`NOTIFY` did that); none are produced today.

## Tests that must exist

Kept unchanged: `EventStreamIT` (sequence per task, lease renewals, `run.finished`, p95 below 300 ms), the
Playwright latency assertion (p95 below 300 ms), `TaskApiIT`, `ObservabilityIT`, all web tests. New, against a
real PostgreSQL 16, driving the reader's poll by hand where steps are named:

1. Late commit: A inserts an event and stays open, B inserts and commits, poll delivers B only; A commits,
   next poll delivers A; a further poll delivers nothing.
2. Dependent order under xid inversion: T2 obtains its xid first, T1 updates task X and commits, T2 then
   updates X and commits while an unrelated transaction with an xid between them stays open. Polls after every
   step: X's events arrive in T1, T2 order, each once.
3. Rollback and savepoint rollback: no event, respectively only the surviving events.
4. A writing transaction held open for longer than several poll intervals delays only its own events, and its
   events arrive after its commit.
5. Stress: many threads, each committing or rolling back transactions with several numbered events after a
   random delay, while the reader polls: delivered multiset equals committed multiset, no duplicates, per-thread
   and per-row order kept. Repeated.
6. Reconnect (`pg_terminate_backend` on the reader): `stream.resync`, then events flow again. A stream opened
   before the reader's first connection gets `stream.resync` too.
7. Stall longer than the threshold: `stream.resync` is published.
8. Retention: old completed rows are deleted; a row older than the retention whose transaction was not
   completed in the cleaner's previous snapshot survives that pass and is still delivered; two cleaners running
   concurrently do not block or deadlock.
9. No subscriber: rows are not fetched or dispatched and the cursor moves; a stream opened afterwards receives
   the next event within the short interval, nothing that completed more than one idle interval before it
   opened, and what it does receive from before is a contiguous, ordered stretch without a gap. A stream that opens
   while the idle snapshot is being taken receives what completes after its client's load.
10. Two readers on one database both deliver every event with per-row order.
11. Contract: for each event type the published name and JSON fields equal the documented ones (golden
    payloads), including `truncated` for a long log line and a long error.
12. No `NOTIFY` left: no function in the schema contains `pg_notify`, and `pg_notification_queue_usage()` is 0
    after a run.
13. Stage 2: inside the log transaction `SHOW synchronous_commit` is `off`, the pooled connection reports the
    server default afterwards, and the lease fence of `INSERT_LOG` still rejects a stale token.
14. Benchmark rerun with the figures below, including one 8-worker run with an open `/events` stream.

## Acceptance figures

Same host, settings and script as ADR 0004 (`bash scripts/bench.sh`, 2,000 `echo` tasks, 8 slots per worker),
plus the wait-event sample over an 8-worker run of 8,000 tasks.

- `Lock:object` on `pg_database`: below 1 % of busy connections (from 96 %).
- 8 workers: at least 2x, that is at least 594 tasks/s against 297. Expected 2.5x to 4x (750 to 1,200); the
  estimate is rough, because the next limit (group-commit WAL flushes under Docker Desktop, then database CPU
  shared with 8 worker JVMs, then the claim scan) has not been measured. A 2,000-task run then lasts 2 to 3 s
  and the idle poll back-off weighs more, so "tasks/s from first claim" and an 8,000-task run are reported too.
- 1 worker: not below 290 tasks/s minus noise (10 %); an increase is expected since 8 slots share flushes.
- Throughput no longer flat: 8 workers at least 1.3x the 1-worker figure. If this fails while the 2x holds,
  record the limiting wait event and treat it as the next decision, not as a failure of this one.
- With one open `/events` stream at 8 workers: within 10 % of the figure without a stream.
- Event latency p95 below 300 ms in both latency tests, and p95 below 60 ms recorded by `EventStreamIT`.
- The next dominant wait event is recorded in `docs/benchmarks.md`.

## Alternatives considered

- One `NOTIFY` per transaction (statement-level trigger, payload-free wake-up, worker-side `NOTIFY` in the
  same transaction): the lock is per notifying commit, so the ceiling stays.
- Coalesced wake-up from outside the hot transactions (each writer sends at most one `NOTIFY` per interval on
  a separate connection, or an API ticker): removes the bottleneck, but the ticker is polling with an extra
  hop, and writer-side wake-ups add a moving part to every process that changes rows. Can be added later if
  20 ms polling ever matters; the snapshot cursor would not change.
- Logical decoding through a replication slot: exact commit order and no extra writes, but needs
  `wal_level = logical`, a replication role, one slot per API instance and slot supervision (an abandoned slot
  retains WAL without bound). Too much operational weight for a dashboard stream.
- Commit-ordered ids through a lock or advisory lock around the insert: the global lock again.
- Polling the base tables by `updated_at`: loses intermediate states and log lines and changes the contract.
- Workers pushing events to the API over HTTP: not transactional, shows changes that roll back.
- A logged outbox: survives a crash that the stream cannot survive anyway, at twice the WAL volume.

## Measured result

Implemented as decided in stage 1: migration `V9__event_outbox.sql`, `OutboxCursor`, `OutboxEventReader` (replaces
`PgEventListener`) and `OutboxCleaner` in `api/.../events`; the configuration and metrics above, without
`flowyard.worker.async-log-commit`. Workers did not change.

Open points checked at implementation, on PostgreSQL 16.15:

- `xid8` has a btree operator class (`xid8_ops`); the index is created on `xid8` as written. The `bigint` fallback
  is not needed.
- `EXPLAIN` of the poll statement: both branches are `Index Scan using ix_event_outbox_xid` with
  `Index Cond: (xid >= ...)` and `Index Cond: (xid = ANY (...))`; `pg_visible_in_snapshot` is a filter on the
  index rows. The `WITH` is inlined; `pg_current_snapshot()` returns the statement's snapshot every time, so that
  does not change the result.
- Outbox growth with no API: with the API stopped during an 8,000-task run at 8 workers, the outbox grew to 41,004
  rows (17 MB including indexes, about 5 rows per task) and stayed there. After the API started, its second
  cleaner pass (about 17 s after the container started, retention already passed) deleted all of them;
  `flowyard_events_outbox_oldest_seconds` showed the age until then.

Tests (`api/.../events/EventOutboxIT.java`, `api/.../EventContractIT.java`): 1 to 10 as listed (the stress test
repeated three times per build, with deadlock victims among the writers counted as rollbacks), 11 golden payloads
for every event type including the 1,000-character `error` and the `truncated` log line (the `truncated` flag of
a state event cannot be reached with a 1,000-character error below 7,900 bytes, as before), 12 no `pg_notify` in
the schema, `pg_notification_queue_usage()` 0, `event_outbox` unlogged. Test 13 does not apply (stage 2 dropped).
`CompletionLockingIT` counts transitions from the outbox (rows not completed in a snapshot taken at the start)
instead of a `LISTEN` connection. Further tests: idle mode reads and dispatches nothing (no scan of
`event_outbox` in `pg_stat_user_tables`; a reader that polls or dispatches while idle fails it), a pass stops
after `outbox-cleanup-max-batches`, and the cleaner runs on its own thread. Checked: replacing the
snapshot cursor with `id > last` fails the late-commit, xid-inversion, long-writer, stress, two-reader and retention
tests; a cleaner without the snapshot condition fails the retention test.

`bash scripts/bench.sh`, same host and settings as ADR 0004 (2,000 `echo` tasks, 8 slots per worker), plus
8,000-task runs (`docs/benchmarks.md`):

| Workers | Tasks/s before | Tasks/s after | 16 runs before | 16 runs after | 8,000 tasks after |
|---:|---:|---:|---:|---:|---:|
| 1 | 290 | 436 | 284 | 624 | 557, 606 |
| 8 | 297 | 731 | 290 | 619 | 639, 716 |
| 16 | 294 | 973 | 296 | 557 | - |

Against the acceptance figures:

- `Lock:object` on `pg_database`: 0 of the busy connections (from 96 %), sampled every 50 ms during the 8-worker
  run of 8,000 tasks. Met.
- 8 workers at least 594 tasks/s: 731 (2.5x) on the 2,000-task run, 639 and 716 on 8,000 tasks. Met, at the low
  end of the expected 2.5x to 4x.
- 1 worker not below 261: 436, and 557 to 606 on 8,000 tasks. Met.
- 8 workers at least 1.3x of 1 worker: 1.68x on the 2,000-task runs (where the 1-worker run loses 1.8 s to idle
  workers' polling), but only 1.05x to 1.29x on 8,000 tasks. Not met on the steadier runs. As the ADR states for
  this case, the limiting wait event is recorded and is the next decision: `LWLock:WALWrite` 41 % (waiting for a
  group-commit WAL flush), on CPU 39 %, `Lock:transactionid` 9 %, `IO:WALSync` 2.6 %. Each task still makes four
  or five synchronous commits, and the WAL flush under Docker Desktop is slow.
- One open `/events` stream at 8 workers, 8,000 tasks: 783 tasks/s against 639 and 716 without; within noise,
  not slower. Met.
- Event latency: `EventStreamIT` p50 13 to 24 ms, p95 27 to 39 ms, max 45 to 118 ms over five builds (p95 below
  60 ms); Playwright `run-to-success` p50 11 ms, p95 24 ms, max 27 ms. Met, and close to the estimate.

Stage 2 (standalone log lines with `synchronous_commit = off`) was implemented and measured on the same 8,000-task
runs: 629 and 655 tasks/s at 1 worker (against 557 and 606), 703 and 463 at 8 workers (against 639 and 716). That
is no gain beyond the run-to-run noise and below the required 10 %, so it is not shipped: log lines and their
events stay as synchronous as every other change. The group commit already shares one flush among the concurrent
commits, so taking one of four or five commits per task off the flush does not shorten the queue enough to show.
