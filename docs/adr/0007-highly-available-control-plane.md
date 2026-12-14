# ADR 0007: Highly available control plane

Status: Accepted (backend implemented; see [Implementation notes](#implementation-notes))

## Context

Optional module M6: "multiple control-plane replicas, leader election via `pg_try_advisory_lock`, failover demo".
Today the control plane is one API process (README, "One API instance"). What that process holds:

| Piece | Where | State today |
|---|---|---|
| Lease reaper, safety sweep | `scheduler/LeaseReaperJob`, `ExecutionSweeper` (`@Scheduled`) | none; a second instance would repeat the work |
| Outbox cleaner | `events/OutboxCleaner` (own thread) | its previous snapshot, in memory |
| Database gauges | `observability/StateGauges` | last counts, in memory, exported by this instance |
| Outbox reader, event hub, SSE | `events/OutboxEventReader`, `EventHub` | cursor, subscriptions, event numbering: per instance by design (ADR 0005) |
| Stream tickets | `security/EventTickets` | `ConcurrentHashMap`: a ticket only works on the instance that issued it |
| Chaos rate limit | `chaos/ChaosService` (`lastActionNanos`) | per instance: N instances accept N actions per interval |
| Chaos stall slot | `chaos/DatabaseStaller` (`AtomicBoolean busy`) | per instance: two instances can stall at once, `stallInProgress` is local |
| Claim-plan capture slot, rejected-request log window | `internals/ClaimPlanService`, `ApiTokenFilter` | per instance, harmless |

Workers never talk to the API: claims, heartbeats and completions go to PostgreSQL. An API outage therefore does
not stop running tasks. It stops three things: the REST and event API (and the dashboard), the reclaim of tasks of
crashed workers (reaper) and the repair of runs a worker left half finished (sweep). High availability has to cover
exactly those.

The existing design already makes concurrent control-plane work safe: every reclaim is fenced by the lease token
and re-checked under the row lock (ADR 0002, 0004), the sweep is idempotent under the run lock, and cleaners of
several instances are covered by ADR 0005. This ADR builds on that instead of replacing it.

## Decision

1. **Any number of API replicas; exactly one is the leader as the database sees it.** Each replica keeps one
   dedicated connection outside the pool and competes for a session-level advisory lock,
   `pg_try_advisory_lock(1179408708, 1)`. The holder is the leader. Election is always on: a single instance is a
   leader without contenders.
2. **Leadership is an optimisation, never a safety argument.** The singleton jobs stay correct when two instances
   run them at once ([Overlap](#correctness-when-two-leaders-overlap)). Leadership removes redundant work, gives the
   gauges one source and makes failover observable. No invariant of ADR 0004, 0005 or 0006 depends on it.
3. **The server ends a silent leader.** The leader connection sets `idle_session_timeout` (`session-timeout`,
   6 s) and the leader probes every second. A leader that stops probing (frozen, partitioned, host lost) is
   disconnected by PostgreSQL itself, which releases the lock. The leader stops acting `demote-after` (4 s) after
   the send time of its last successful probe, on its own monotonic clock, so it stands down before the lock can go
   to someone else. This is the worker heartbeat rule ("give the lease up before it can expire") applied to the
   control plane.
4. **A term has an epoch.** Taking the lock increments `control_plane_leader.epoch` (one row). The epoch is the
   leader's fencing token for its own job loops (checked in memory before every unit of work, and against the row
   by every probe), the handover counter, and the source of the `leader.changed` event.
5. **Singleton (leader only):** lease reaper, safety sweep, outbox cleaner's deletes, database gauge refresh and
   export. **Per instance:** outbox reader, event hub and SSE fan-out, REST, the cleaner's backlog gauge, the
   claim-plan capture slot, the isolation check.
6. **State that must be shared moves into the database:** stream tickets (table, single use, verified by a MAC
   before the database is touched), the chaos rate limit (the `chaos_event` log under a transaction advisory lock),
   the stall slot (a session advisory lock on the stall's own connection).
7. **No sticky sessions.** nginx balances REST and SSE over all replicas and re-resolves the service name. A
   client whose stream drops fetches a new ticket and reconnects to whichever replica answers.
8. **Contract** (additive): `GET /cluster`, response header `X-Flowyard-Instance`, event `leader.changed`. See
   [Contract](#contract).

## Leader election

### Schema (migration `V12__control_plane.sql`)

```sql
CREATE TABLE control_plane_leader (
    id          smallint    PRIMARY KEY CHECK (id = 1),              -- one row
    epoch       bigint      NOT NULL,                                -- terms started so far
    instance_id text        CHECK (char_length(instance_id) BETWEEN 1 AND 40),
    acquired_at timestamptz
);
INSERT INTO control_plane_leader (id, epoch) VALUES (1, 0);

-- leader.changed on the event stream, like every other event (ADR 0005): same transaction, no NOTIFY.
CREATE FUNCTION flowyard_notify_leader() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO event_outbox (payload) VALUES (json_build_object(
        'type', 'leader.changed', 'epoch', NEW.epoch, 'instanceId', NEW.instance_id,
        'ts', flowyard_iso(NEW.acquired_at))::text);
    RETURN NULL;
END $$;
CREATE TRIGGER control_plane_leader_notify AFTER UPDATE OF epoch ON control_plane_leader
    FOR EACH ROW WHEN (NEW.epoch <> OLD.epoch) EXECUTE FUNCTION flowyard_notify_leader();

CREATE UNLOGGED TABLE event_ticket (                                -- see "Stream tickets"
    digest     bytea       PRIMARY KEY CHECK (octet_length(digest) = 32),
    expires_at timestamptz NOT NULL
);
CREATE INDEX ix_event_ticket_expires ON event_ticket (expires_at);
```

There is no instance table and no heartbeat write. The list of replicas is read from the database's own session
state: every replica's election connection has `application_name` `flowyard-control/<instanceId>`, and the leader
is the session that holds the lock in `pg_locks` (`locktype = 'advisory'`, `classid = 1179408708`, `objid = 1`,
`objsubid = 2`). A replica that is gone disappears from the list when its session ends, without a timeout to tune.
The runtime role sees the sessions of its own role (the chaos stall already relies on that).

Advisory lock keys, all in the two-key form (it does not overlap the one-key space other tools use), defined in
one class `AdvisoryLocks`: `(1179408708, 1)` leader, session; `(1179408708, 2)` chaos stall in progress, session;
`(1179408708, 3)` chaos gate, transaction.

### Instance id

`flowyard.instance-id` (`FLOWYARD_INSTANCE_ID`), default the host name (the container id in compose, so
`docker kill <instanceId>` works). 1 to 40 characters of `[A-Za-z0-9._-]`, checked at startup. It should be unique
among live replicas; a duplicate only makes two rows of the replica list look alike, the election is per session.

### The elector (`api/.../leader/LeaderElector`, `SmartLifecycle`, thread `leader-elector`)

One connection per replica, opened like the outbox reader's (`DriverManager`, autocommit, READ COMMITTED,
`tcpKeepAlive=true`, `connectTimeout=5`), with `socketTimeout = floor(demote-after - probe-interval)` seconds (3 s)
and `SET idle_session_timeout = '<session-timeout>'` as its first statement (startup fails with a clear message when
the server refuses it: PostgreSQL 14 or later is required; 16 is the supported version).

```
loop while running:
    connect; state = STANDBY                           # failure: backoff 200 ms doubling to 2 s
    while running:
        sent = monotonic now
        if STANDBY:
            if SELECT pg_try_advisory_lock(1179408708, 1):
                UPDATE control_plane_leader SET epoch = epoch + 1, instance_id = :me,
                       acquired_at = clock_timestamp() WHERE id = 1 RETURNING epoch, acquired_at
                term = Term(epoch, lastProbe = sent); state = LEADER; listeners.onAcquired(term)
            sleep acquire-interval
        else:
            e = SELECT epoch FROM control_plane_leader WHERE id = 1      # the probe
            if e != term.epoch: fail(DEPOSED)
            term.lastProbe = sent
            sleep probe-interval
    on SQLException or DEPOSED: if LEADER: term.end(); listeners.onLost(term, reason); close the connection
```

- `Term.isCurrent()` is `!ended && monotonic now - lastProbe < demote-after`. It needs no thread: a starved or
  frozen process stops being leader by the clock alone. If a late probe then succeeds on the same connection with
  the same epoch, the session never ended, the lock was held throughout and the term simply continues.
- A successful probe proves the lock: a session lock is only lost with its session, the driver never reconnects
  behind the application's back, and the epoch comparison catches anything else (reason `deposed`).
- `onAcquired` and `onLost` run on the elector thread and only schedule or cancel; they never block on the pool.
- `stop()` (SIGTERM) ends the term, cancels the job loops and closes the connection first, before the event
  streams and the request drain, so a standby takes over while this replica is still answering requests.
- The elector connection runs no execution SQL and the leader row is written only by it, in a statement of its
  own. Nothing here takes part in the lock order of ADR 0004.

`flowyard.leader.enabled=false` replaces the elector with a constant term (epoch 0, always current) and no
connection: the behaviour before this ADR. It is for deployments that cannot hold a session (a transaction-mode
connection pooler) and must never be used with more than one replica; the API logs a warning.

### Timing

| Property (`flowyard.leader.*`) | Environment | Default |
|---|---|---|
| `acquire-interval` | `FLOWYARD_LEADER_ACQUIRE_INTERVAL` | 1s |
| `probe-interval` | `FLOWYARD_LEADER_PROBE_INTERVAL` | 1s |
| `demote-after` | `FLOWYARD_LEADER_DEMOTE_AFTER` | 4s |
| `session-timeout` | `FLOWYARD_LEADER_SESSION_TIMEOUT` | 6s |
| `enabled` | - | true |

Startup refuses: `probe-interval < 200ms`, `demote-after < 2 x probe-interval + 1s`,
`session-timeout < demote-after + 1s`, `acquire-interval >= session-timeout`.

Why the two timers cannot cross: the server starts its idle timer when it has answered probe `k`, which is later
than the moment the leader sent it. The leader stops at `sent(k) + demote-after`; the server releases no earlier
than `sent(k) + session-timeout`. Both are durations on one machine's monotonic clock each; no wall clocks are
compared.

### What happens when

| Failure | Lock released | Old leader stops acting | New leader acts |
|---|---|---|---|
| Leader process dies (SIGKILL, crash, out of memory) | at once: the kernel closes the socket, the backend exits | - | within `acquire-interval` (1 s) |
| Graceful stop (SIGTERM) | at once, by `stop()` | before the release | within 1 s |
| Leader connection ends, process fine (terminated backend, proxy reset) | at once | at its next probe, within `probe-interval` | within 1 s; the old leader competes again and may win (new epoch) |
| Leader frozen, partitioned from the database, or its host lost (no FIN) | by the server, `session-timeout` after the last probe (6 s) | `demote-after` after the last probe (4 s) | within 7 s; nobody acts for 2 to 3 s |
| Database restart or failover | at once, every session ends | at its next probe (1 s), or after 4 s if the database is unreachable | first replica to reconnect (backoff up to 2 s) after the database is back |

The first passes of a new term start immediately, not one job interval later. The reclaim bound of
`execution-model.md` becomes: a crashed worker's task is back in the queue at most one lease plus one reaper
interval plus the handover time above after the worker's last heartbeat (plus its backoff).

### Split brain

"Leader" has two meanings. *Holding the lock* is exclusive at all times: PostgreSQL grants it to one session.
*Acting as leader* (`Term.isCurrent()`) can overlap between two replicas only when the old leader's session was
ended early, by something other than its own silence, while it could not notice:

- its backend is terminated or the database restarts: the next probe fails, overlap at most `probe-interval`;
- the same while the leader is also cut off from the database: overlap at most `demote-after` (4 s);
- a process frozen for longer than `session-timeout` (stopped container, long pause) and then resumed: its clock
  has passed the deadline, so it finishes at most the one unit of work that was in flight when it froze. A
  suspended virtual machine whose monotonic clock stood still is caught by its first probe instead.

In every case the overlap is bounded by `demote-after` plus one unit of work, and the next section shows that it
changes nothing. Two primaries of the database itself are outside this ADR: the database is the arbiter of
everything in Flowyard.

TCP keepalives are set on the client as a second line only. They are not the bound: their timing is an operating
system matter and differs under container runtimes, while `idle_session_timeout` is enforced by the server whatever
the network does.

## Leader-only jobs

`LeaderJobs` (listener of the elector) starts each loop when a term begins (`scheduleWithFixedDelay`, first run at
once) and cancels it without interrupting when the term ends. Every loop checks `term.isCurrent()` before the pass
and before every unit, so a term that ends in the middle of a pass costs at most the unit in flight.

| Job | Unit | Change |
|---|---|---|
| Lease reaper | one expired task (one transaction) | `LeaseReaper.reap(BooleanSupplier proceed)` in `common`, checked per task and per batch; `reap()` stays for tests |
| Safety sweep | one run (one transaction) | `ExecutionSweeper.sweep(BooleanSupplier proceed)`, checked per run |
| Outbox cleaner | one delete statement | thread and interval unchanged on every replica; the snapshot and the deletes run only while leader; a new term discards the kept snapshot, so its first pass only takes one; `flowyard_events_outbox_oldest_seconds` is still refreshed by every replica |
| Database gauges | one refresh | refreshed only while leader; `flowyard_tasks`, `flowyard_runs` and `flowyard_dead_letters` are registered when a term begins and removed when it ends, so a standby exports no such series |

`flowyard.scheduler.enabled=false` still removes reaper and sweep. Reaper and sweep originally shared a scheduler
(see the amendment below). The cleaner keeps its own thread (ADR 0005).

### Correctness when two leaders overlap

- **Reaper: safe, each lease is reclaimed once.** Candidates are read without locks; `AttemptFailures.record`
  locks the task row (the run row first on a last attempt) and re-checks that the lease token is the one observed
  and still expired. The second reaper finds the token cleared: `LEASE_LOST`, nothing written, no second attempt
  counted, no second dead letter, no second event. The lock order is the one every writer uses.
- **Sweep: safe, every repair happens once.** Two sweeps of one run serialize on the run row; every statement
  re-checks state (I4: the run changes to `SUCCEEDED` exactly once). The second sweep waits, then changes nothing.
- **Cleaner: safe, as in ADR 0005 ("Several API instances").** Each cleaner deletes only rows completed in its own
  snapshot of at least one interval ago and skips rows another cleaner has locked. A new term starts without a
  snapshot. The deployment rule stays: every replica uses the same `outbox-cleanup-interval`, because each reader's
  stall threshold is half of its own.
- **Gauges: cosmetic.** Two replicas export the same counts for a few seconds. The dashboard and the documented
  queries change from `sum` to `max by (state)` so an overlap cannot double a value.

The same argument covers a standby that is wrongly idle: nothing is lost while nobody leads, work only waits.

## Shared state

### Stream tickets

Single use across replicas needs shared state, so a purely signed ticket is not enough; a table alone would let
unauthenticated requests reach the database. Both are combined, and the ticket keeps its shape (43 url-safe
characters):

- `ticket = base64url(nonce(16 random bytes) || first 16 bytes of HMAC-SHA256(key, nonce))`, with
  `key = HMAC-SHA256(operator token, "flowyard-event-ticket-v1")`. Every replica has the token, so no new secret.
- Issue (`POST /events/tickets`): one statement inserts `sha256(ticket)` with `expires_at = now() + ttl` unless
  10,000 unexpired rows exist (then `429`), and returns `expires_at`. The issuing replica deletes expired rows at
  most once per `ticket-ttl`.
- Redeem (`GET /events?ticket=`): wrong length, alphabet or MAC is `401` without a query. Otherwise
  `DELETE FROM event_ticket WHERE digest = :d RETURNING expires_at > now()`: the row can be deleted once, by one
  replica, so the ticket opens one stream wherever it arrives. A database error is `503`, not `401`.
- Expiry is judged by the database clock. The table is `UNLOGGED`: a database crash invalidates outstanding
  tickets, as an API restart did before, and connecting a stream writes no WAL. The digest is stored, never the
  ticket.

### Chaos

- **Rate limit, cluster-wide.** `chaos_event` already holds exactly the accepted actions. The action's transaction
  takes `pg_advisory_xact_lock(1179408708, 3)`, refuses with `429` when an event newer than `min-interval` exists
  (`Retry-After` from its `ts`) and otherwise inserts its event. A refused or failed action rolls back, so it still
  does not move the window. For a kill the order is: remove the live worker row (`404` if gone), then the gate,
  then command and event. No task or run row is touched, so the lock order of ADR 0004 is not involved.
- **Stall slot, cluster-wide.** The request thread opens the stall connection and takes
  `pg_try_advisory_lock(1179408708, 2)` on it (`409` if not granted), runs the gate transaction (`429`: close the
  connection), and hands the connection to the background thread, which stalls as today and closes it.
  `stallInProgress` in `GET /chaos` is "some session holds that lock" (`pg_locks`), true on every replica and
  cleared by the database when the stalling replica dies. The stall runs on the replica that accepted it, leader
  or not, and never touches the election connections (it terminates `flowyard-worker*` only), so a stall does not
  cause a failover.
- The in-memory fields (`lastActionNanos`, `anyAction`, `busy`) are removed.

### Stays per instance, on purpose

Outbox reader, cursor and event numbering (ADR 0005: every replica sees every event; clients do not resume by id,
they reload on every open); `max-subscribers` (the cluster accepts N times as many streams); the claim-plan capture
slot (a bounded read; N at once are harmless); the rejected-request log window; the isolation check at startup.
Schema migrations are serialized by the migration tool's own lock when replicas start together.

## Deployment

- **Base file unchanged**: one API on `127.0.0.1:8080`, so the smoke test and the benchmark keep working. A
  published host port cannot be shared by two containers, so replicas come with an override file
  `compose.ha.yml`: `api: { ports: !reset [], deploy: { replicas: 2 } }`. Start with
  `docker compose -f docker-compose.yml -f compose.ha.yml up -d --build --wait`; the API is then reached through the
  dashboard's proxy, `http://127.0.0.1:3000/api` (`API_URL` for `scripts/smoke.sh`).
- **nginx** (`web/nginx.conf`, image pinned to a version with `resolve` in upstream blocks, 1.27.3 or later):

  ```nginx
  resolver 127.0.0.11 valid=2s ipv6=off;                # Docker's DNS: one A record per replica
  upstream flowyard_api {
      zone flowyard_api 64k;
      least_conn;                                       # a returning replica gets the new streams
      server api:8080 resolve max_fails=1 fail_timeout=5s;
  }
  ```

  Both locations use `proxy_pass http://flowyard_api/...` with `proxy_connect_timeout 2s` and
  `proxy_next_upstream error timeout` (the default: a request that reached a replica is not replayed, so a `POST`
  is never sent twice). The `/api/events` location keeps its buffering settings. A stream ends with its replica;
  the dashboard reconnects after 250 ms with a new ticket and reloads the run, as after an API restart today.
- **Health**: the container healthcheck stays `/actuator/health` and does not depend on leadership: a standby is
  fully ready. Leadership is not exposed on the open health routes.
- **Rules for several replicas**: same operator token (it derives the ticket key), same
  `FLOWYARD_EVENTS_OUTBOX_CLEANUP_INTERVAL`, same `FLOWYARD_CHAOS_ENABLED`; replicas are replaced together when a
  migration changes what an older build reads. Each replica uses 12 database connections (pool 10, reader,
  elector). The election needs a direct connection or a session-mode pooler.
- Prometheus already discovers every API replica through DNS.

## Observability

| Metric | Type | Meaning |
|---|---|---|
| `flowyard_leader{instance_id}` | gauge | 1 while this replica's term is current, else 0. `sum(flowyard_leader)` is 1 in a healthy cluster. |
| `flowyard_leader_epoch` | gauge | Epoch of the current term, 0 on a standby; `max` is the cluster's epoch. |
| `flowyard_leader_acquisitions_total` | counter | Terms this replica started. |
| `flowyard_leader_losses_total{reason}` | counter | Terms it lost: `connection`, `deposed`, `shutdown`. |
| `flowyard_leader_loop_last_pass_timestamp_seconds{loop}` | gauge | Unix time of the last finished pass of `reaper`, `sweep`, `outbox-cleaner`, `gauges` on this replica. |

The label is `instance_id` because Prometheus owns `instance` (and `job`, hence `loop`). Counters of the reaper are
per replica and summed as before.

Grafana, new row "Control plane": a state timeline of `flowyard_leader` by `instance_id`; a stat
`sum(flowyard_leader)` (green at 1, red otherwise); a stat `sum(increase(flowyard_leader_acquisitions_total[1h]))`
(handovers); a time series `time() - max by (loop) (flowyard_leader_loop_last_pass_timestamp_seconds)`, whose peak
during a failover is the time nobody did the work. Existing panels on the database gauges switch to
`max by (state)`. Alert suggestion: `sum(flowyard_leader) != 1` for 30 s.

**Measuring the handover.** In tests: the database clock read just before the failure is injected, against
`control_plane_leader.acquired_at` of the next epoch (lock handover) and against the first reclaim by the new
leader (work handover). In operation: the peak of the last-pass panel, and the log lines
`Leadership acquired: epoch N` / `Leadership lost (reason)`.

## Contract

Additive. A dashboard without these changes keeps working against several replicas; a new dashboard against an
API without `/cluster` (`404`) hides the control-plane indicator.

### `GET /cluster` (operator token)

```json
{"servedBy": "a1b2c3d4e5f6",
 "leaderInstanceId": "0f9e8d7c6b5a",
 "term": {"epoch": 7, "instanceId": "0f9e8d7c6b5a", "since": "2026-12-09T10:15:30.123Z"},
 "instances": [{"instanceId": "0f9e8d7c6b5a", "role": "leader", "connectedAt": "..."},
               {"instanceId": "a1b2c3d4e5f6", "role": "standby", "connectedAt": "..."}],
 "timing": {"acquireIntervalMillis": 1000, "demoteAfterMillis": 4000, "sessionTimeoutMillis": 6000}}
```

- `servedBy`: the replica that answered. `instances`: replicas whose election connection is open, by `instanceId`,
  at most 50. `leaderInstanceId`: the one holding the lock now, `null` while nobody does (an election is under
  way). `term`: the last term that began, `null` before the first; for a moment after a takeover it can still name
  the previous leader, so clients show `leaderInstanceId` for "who" and `term` for epoch and time.
- One read on a pooled connection (`pg_stat_activity` joined with `pg_locks`, and the leader row), with a 1 s
  statement timeout; `503` `unavailable` when it cannot finish. With `flowyard.leader.enabled=false`:
  `instances` holds only this replica as `leader`, `term` is `null`.

### Header `X-Flowyard-Instance`

Every response that passed authentication carries the answering replica's id (set by a filter after the token
filter; rejected requests do not carry it).

### Event `leader.changed`

```
event: leader.changed
data: {"epoch":8,"instanceId":"a1b2c3d4e5f6","ts":"2026-12-09T10:16:02.511Z"}
```

Written by the trigger in the transaction that starts the term; no `runId`, so every stream receives it, including
streams filtered on one run (as `chaos.injected`). Streams that were connected to the replica that died receive it
only if they reconnected before it was read, so clients also read `GET /cluster` on every stream open.

### Changed wording, same shapes

- Tickets: valid on every replica, single use across them; "kept in the memory of the API instance" and "256 bits"
  become "stored in the database (digest only)" and "a 128-bit nonce with a 128-bit MAC"; `503` when the database
  cannot be reached.
- Chaos: "one accepted action per 2 s per API instance" becomes "per deployment"; `409` and `stallInProgress`
  refer to a stall started by any replica.
- Event ids stay numbered per replica; a reconnect may land on another replica (clients already reload).

### Dashboard behaviour

- A control-plane indicator in the shell next to the stream status: the leader's instance id, or "Electing
  leader" while `leaderInstanceId` is `null`. With one replica it shows that replica.
- Internals page, card "Control plane": the replicas with role and connection time, epoch, leader since, and which
  replica served the page.
- `/cluster` is read on stream open, on `leader.changed` and every 5 s. `leader.changed` is added to the event
  names; it raises a toast ("Leader is now ...") and, when chaos is on, a marker on the chaos timeline.

## Failover demo

`scripts/failover-demo.sh`, against the stack started with `compose.ha.yml` and two workers:

1. start a run of `examples/etl-15.json`; read the leader from `GET /cluster`;
2. `docker kill` one worker that holds a task, then `docker kill <leaderInstanceId>`: the run can only finish if
   another replica takes over the reaper;
3. poll `/cluster` through the proxy: print the time until `leaderInstanceId` names the other replica (expected
   below 2 s, the script fails above 5 s) and the new epoch;
4. wait for the run to succeed and print the reclaimed task's log line (`lease expired on worker ...`);
5. the killed API comes back (`restart: unless-stopped`) and is listed as standby; the epoch does not move.

In the dashboard the indicator switches to the other replica within about a second, streams that were on the
killed replica show "Reconnecting" briefly, and the run graph keeps moving. A chaos button that halts the leader
(a command row consumed by the leader's probe, like the worker kill) is a possible follow-up, not part of this ADR.

## Tests that must exist

Against a real PostgreSQL 16; electors, ticket stores and chaos services are plain objects that can be created
several times in one test (two "replicas" on one database), with intervals shortened.

1. Contention: 2 and 5 electors started together, repeated: exactly one current term, one lock holder in
   `pg_locks`, epoch 1, the row names the winner.
2. Leader connection killed (`pg_terminate_backend`): `onLost` within `probe-interval`, another elector leads
   within `acquire-interval`, epoch 2, one `leader.changed` outbox row per term, the old term is not current.
3. Graceful stop of the leader: takeover within `acquire-interval`; the stopped elector's connection is gone.
4. Silent leader (probes suspended through a test hook): its term stops being current at `demote-after` while the
   others still cannot take the lock; the server ends the session at `session-timeout`; then one of them leads.
   The order "old term not current" before "new term began" is asserted. Resumed probes end in `onLost`.
5. Every session terminated at once (what a database restart does to clients): all electors reconnect, exactly one
   leads, the epoch moved by one.
6. Deposed: the epoch row is changed by a foreign session: the leader steps down at its next probe.
7. Timing validation: each refused combination fails startup; `enabled=false` yields the constant term.
8. Overlap, two forced leaders per job, concurrent and repeated: (a) reaper: M expired leases are reclaimed
   exactly once each (one transition event, one log line, at most one dead letter per task; totals of both passes
   add up to M, the rest `LEASE_LOST`); (b) sweep: every repairable run is finished once, no deadlock; (c) cleaner:
   the two-cleaner test of ADR 0005 stays.
9. Guard: a term that ends during a pass stops the reaper and the sweep before the next unit.
10. Standby: with a leader and a standby, only the leader reclaims, sweeps, deletes outbox rows and exports the
    database gauges; the standby's scrape has no `flowyard_tasks` series and still has
    `flowyard_events_outbox_oldest_seconds`; after a takeover the roles are swapped and the first passes ran at
    once.
11. Cleaner: a new term's first pass deletes nothing; a non-leader pass deletes nothing.
12. Tickets: issued by one store and redeemed by another, once; a second redeem fails on both; concurrent redeems
    from two stores and many threads succeed exactly once; expired, malformed and wrong-MAC tickets are `401`, the
    last two without any statement on `event_ticket`; a store with another token rejects; the cap answers `429`;
    a failing database is `503`. `EventTicketExpiryIT` and `ApiTokenFilterTest` are adapted, not dropped.
13. Chaos across replicas: an action on A makes B answer `429` with `Retry-After`; concurrent kills on A and B of
    two workers: one accepted; a refused request does not move the window on either; a stall on A makes B report
    `stallInProgress` and refuse a stall with `409`; terminating the stall's session clears both.
14. Contract: `GET /cluster` fields with one and two electors and during a vacancy; golden payload of
    `leader.changed` in `EventContractIT`; `X-Flowyard-Instance` present after authentication only; no `pg_notify`
    in the schema (ADR 0005, test 12, unchanged).
15. `LeaderFailoverContainerIT` (tag `container`; the API boot jar in two containers, workers, one network):
    a run with a long task; the worker holding it and the leader API are killed with SIGKILL; the other replica
    leads within 5 s (the measured time is logged), the run succeeds, a stream on the survivor opened with a
    ticket issued by the replica that was killed delivers `leader.changed` and `run.finished`. Then the leader
    container is paused (a frozen process: no FIN): takeover within `session-timeout + acquire-interval`, and after
    unpausing it is a standby and no task was reclaimed twice. Then PostgreSQL is restarted: exactly one leader
    again, a new run succeeds.
16. Web: unit tests for the `leader.changed` handler and the `/cluster` normalisation; a Playwright spec against
    the HA override that sees two replicas and the indicator.

Existing suites stay green unchanged in meaning: `KillWorkerContainerIT`, `ChaosIT`, `EventOutboxIT`,
`ExecutionSweeperIT`, `ObservabilityIT` (a single instance leads within its first attempt). Checked by mutation:
without the leader gate test 10 fails; with in-memory tickets test 12; with the in-memory chaos window test 13;
with `demote-after` above `session-timeout` test 4.

## Invariants kept

- ADR 0004: I1 to I7 and the lock order are untouched. No new lock is taken inside an execution transaction; the
  leader row is written only on the elector connection; the chaos gate lock lives in transactions that touch chaos
  tables only. The READ COMMITTED check stays per replica.
- ADR 0005: events are outbox rows written by the transaction that makes the change (`leader.changed` included),
  no `NOTIFY`; one reader and cursor per replica; the cleaner's guarantee holds per cleaner; same cleanup interval
  everywhere.
- ADR 0006: I8 to I10 untouched; the sweep still sees only committed graphs, whoever runs it.
- ADR 0002: every reclaim is fenced by the lease token, with or without a leader.

## Consequences

- The reaper, the sweep and the API survive the loss of a replica; handover is about a second for a dead process
  and at most 7 s for a silent one.
- One more connection per replica and one probe per second on it; no heartbeat writes.
- A ticket costs two statements (issue, redeem) instead of none; forged tickets still cost none.
- With a single replica nothing changes for an operator except the new endpoint, header and metrics.
- README ("One API instance"), `api.md`, `chaos.md`, `deployment.md`, `execution-model.md` and `observability.md`
  are updated with the implementation.

## Implementation notes

- Code: package `leader` of the API (`LeaderElector`, `Term`, `LeaderJobs`, `LeaderTask`, `LoopPasses`,
  `StaticLeadership`, `ClusterService`/`ClusterController`, `InstanceHeaderFilter`, `AdvisoryLocks`), migration
  `V12__control_plane.sql` as specified, `LeaseReaper.reap(BooleanSupplier)` in `common`,
  `ExecutionSweeper.sweep(BooleanSupplier)`; `LeaseReaperJob`, `ExecutionSweeper` and `StateGauges` are leader tasks
  instead of `@Scheduled` methods (originally on Spring's scheduler); `OutboxCleaner` keeps its thread and asks
  the leadership before the snapshot and every delete; `EventTickets` and the chaos gate and stall slot as specified.
- The advisory lock class `1179408708` is used nowhere else; the only other advisory lock is the one-key
  `pg_advisory_xact_lock(hashtext(name))` of workflow registration, and Flyway's own lock is one-key as well.
- The elector gives leadership up on `ContextClosedEvent`, which Spring publishes before any lifecycle bean stops,
  so the handover starts before the event streams end and requests drain. `start()` waits (bounded) for the first
  attempt, so a single replica leads by the time the context is up.
- A ticket must be in canonical base64url (the unused low bits of its last character zero), so one ticket has one
  spelling and a variant never costs a statement. Issuing a ticket when the database is down is `503` too.
- In tests every application context runs an elector; the integration tests share one database, so the Spring
  test context cache is limited to one context (`spring.properties`), otherwise a cached context would hold the
  leadership while another one's tests run. The election, overlap, ticket and chaos tests create a fresh database
  per test (`TestDatabases`).
- A container stopped with `docker kill` counts as stopped by hand, so `restart: unless-stopped` does not bring it
  back; `scripts/failover-demo.sh` starts the killed replica again itself.
- nginx `1.30.8-alpine` (pinned in `web/Dockerfile`) starts with `api` resolving to two addresses and follows a
  replica that was killed and started again; `ports: !reset []` works with Docker Compose 5.8.
- nginx retries idempotent requests on another replica after a connect error, a 500 ms connect timeout, a read
  timeout or a 502/503/504 answer (`proxy_next_upstream ... http_502 http_503 http_504`, 3 tries within 5 s; a POST
  only when it never reached a replica) and skips a failed replica for 2 s (`max_fails=1 fail_timeout=2s`). A longer
  window was tried first: a replica still booting refuses connections and was taken out for 10 s, and a leader
  killed within that window left no live replica, so nginx answered 502 at once. With 2 s a GET loop through the
  proxy during a leader kill saw only 200s, also right after the other replica came back.
- `X-Flowyard-Instance` is only set when the token filter marked the request authenticated (token or ticket), so the
  open health probes do not show the container id. The sweep counts its repairs per replica
  (`flowyard_sweep_repairs_total`), which lets `StandbyIT` tell that the standby never swept.
- Mutation checks run during implementation: a reaper that also runs on every replica fails `StandbyIT` (the standby
  reclaimed 4 of 20 leases); single use kept per instance (an in-memory set, the row read instead of deleted) fails
  the cross-replica ticket tests (a ticket redeemed on both replicas, 40 of 20 concurrent redeems succeeded); a term
  that ignores its clock (the leader keeps acting after its probes stop) fails the silent-leader test; a sweep that
  also runs on every replica fails `StandbyIT` (the standby's repair counter is not 0).

Measured handover times (database clock at the failure against `acquired_at` of the next term):

| Failure | Where | Lock handover | Notes |
|---|---|---|---|
| SIGKILL of the leader | `LeaderFailoverContainerIT`, two API containers, default timing | 1,053 ms, 798 ms (two runs) | first reclaim of the killed worker's task 3,089 ms and 2,828 ms after the kill (lease 3 s) |
| `docker pause` of the leader | same | 5,794 ms, 6,608 ms | bound `session-timeout + acquire-interval` = 7 s; after unpausing it is a standby, no task reclaimed twice |
| PostgreSQL restart | same | - | exactly one leader again (epoch moved by one), a new run succeeded |
| SIGKILL of the leader | `scripts/failover-demo.sh`, compose HA stack | 199 ms seen through the proxy | run `SUCCEEDED` after the reaper of the new leader reclaimed the task (30 s lease) |
| `docker stop` (SIGTERM) of the leader | compose HA stack | 352 ms (log), 546 ms through the proxy | |
| Terminated election backend | `LeaderElectionIT`, 200 ms probe and acquire intervals | within one probe plus one acquire interval | |

## Alternatives considered

- **Lease row with a wall-clock expiry** (`UPDATE ... WHERE expires_at < now()`): works through any pooler, but
  needs a renewal write per interval and trades the session's exact release for a timeout on every failure,
  including a plain crash. The plan names the advisory lock, and the session gives an immediate release.
- **Transaction-level fencing** (every job transaction share-locks the leader row): a strict "no commit of an old
  epoch" at the price of a new first lock in every reaper transaction and of the new leader waiting behind the old
  one's work. Not needed: the jobs are safe under overlap.
- **TCP keepalives as the only failure detector**: operating-system dependent; replaced by the server's idle
  timeout.
- **Purely signed tickets**: no table, but not single use. **Table only**: unauthenticated requests would reach
  the database. **Sticky sessions**: tickets would work, failover of a stream would not.
- **Every replica refreshes the gauges**: N scans of the history per minute and every query must use `max`.
- **An instance table with heartbeats**: one more thing to expire; the session list is already exact.
- **Leader-only API** (standbys redirect): no gain, REST and SSE are stateless once tickets are shared.

## Open points to check at implementation

- That the pinned nginx starts when `api` resolves to several records and follows a replica that returns with a
  new address; otherwise use a variable in `proxy_pass` with the same `resolver` (and a `rewrite` for the `/api`
  prefix).
- That the compose version in CI accepts `!reset`; otherwise publish a port range in the override.
- `idle_session_timeout` during the acquisition statement and under a chaos stall (probes do not touch
  `task_instance`, so a stall must not cost the leadership): covered by a stall in test 15 if cheap.
- No other component uses the two-key advisory lock class `1179408708`.

## Amendment: one thread per leader loop

Each `LeaderTask` runs on its own `leader-<loopName>` thread. It keeps that thread across terms, so a pass and
its cleanup finish before the next pass starts. The delay is measured from the end of each pass.

- *Connections.* Each loop can hold one connection of the API's pool while it works, so most of the pool's 10 can be in use for a
  moment when all loops run at once. Only the history sequencer has a connection of its own. No loop takes a second one inside
  a transaction, so the loops cannot block one another through the pool. The pool was not enlarged: with eight workers the
  connections already come near PostgreSQL's default of 100.
- *Shutdown.* The API waits up to 5 s for passes that are still running before the pool closes.
