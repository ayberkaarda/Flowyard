# ADR 0012: Polyglot worker (an HTTP worker API and a Go worker)

Status: Proposed (design for optional module M8; not implemented yet)

## Context

Optional module M8: "a Rust or Go worker speaking the same claim/heartbeat protocol over a small HTTP/gRPC worker
API, proving the protocol is language-neutral."

Today there is one kind of worker, the Java `worker` service, and it speaks to PostgreSQL directly. The protocol it
runs is spread over a few classes and the SQL in `common`:

| Step | Where | What it does |
|---|---|---|
| Claim | `ClaimLoop`, `TaskStore.claimFair/claimLane/claim`, `ExecutionSql.CLAIM*`, the functions `flowyard_claim_fair` and `flowyard_claim_lane` (V16) | Claims as many `READY` tasks as there are free slots in one statement, by weighted fair share between tenants (ADR 0010); a short fair claim is followed by a second fair claim and then a plain backstop; a single open lane switches to the one-lane claim for `claim-recheck`; `startKey` rotates the walk. Each claim sets `RUNNING`, `worker_id`, a fresh `lease_token`, `lease_until = now() + lease` and `attempt + 1`. |
| Lost claim reply | `ClaimLoop.releaseUnknownClaims`, `RELEASE_UNKNOWN_CLAIMS` | A claim call that failed may have committed; before claiming again the worker hands back every task leased to its id that it is not running, taking the attempt back. |
| Heartbeat | `TaskRunner.supervise`, `RENEW_LEASE` | Every `heartbeat-interval` (10 s) `lease_until = now() + lease`, fenced by `id AND lease_token AND state = 'RUNNING'`. Zero rows: the lease is lost or the run was cancelled; the handler is interrupted. No successful renewal for `lease - heartbeat-interval`, judged on the worker's monotonic clock: the worker gives the task up before the lease can expire. |
| Attempt timeout | `TaskRunner.supervise` | Enforced by the worker only, from the moment the claim was sent: the handler is interrupted and the attempt fails with `ATTEMPT_TIMEOUT`. The reaper does not look at `timeout_ms`. |
| Success | `TaskRunner.recordSuccess`, `TaskStore.succeed`, ADR 0004 and 0006 | Output checked for U+0000, fan-out children planned before the transaction (`FanOutPlanner`), then one transaction: `LOCK_RUN` only for a fan-out source, `LOCK_COMPLETION`, fenced `COMPLETE_SUCCEEDED(_FAN_OUT)`, materialisation, `PROMOTE_CHILDREN`; after the commit `FINISH_RUN_IF_SUCCEEDED`. An output the database rejects is a failed attempt; a database outage hands the task back (`RELEASE_UNRECORDED`, `release_count + 1`, growing delay) up to `MAX_UNRECORDED_RELEASES` (3) times, then counts as a failure. |
| Failure | `AttemptFailures.record`, `SCHEDULE_RETRY`, `MARK_DEAD`, dead letter | One retry policy for handler errors, timeouts and expired leases: backoff with full jitter from the task's own settings, or `DEAD`, a dead letter, `UPSTREAM_FAILED` descendants and a `FAILED` run on the last attempt. `SCHEDULE_RETRY` and `MARK_DEAD` clear `lease_token`; `COMPLETE_SUCCEEDED` keeps it. |
| Release | `RELEASE`, `RELEASE_COUNTED` | Shutdown, a claim too old to start, a fan-in that could not be loaded: back to `READY` with the attempt taken back (`RELEASE`), or kept when the attempt did fail but its failure could not be stored (`RELEASE_COUNTED`). |
| Cancellation | `RunCancellation.CANCEL_TASKS` | Sets `CANCELLED` and clears `lease_token`: the worker learns it at its next heartbeat or outcome write, and `TaskStore.isCancelled` tells a cancellation from a lost lease. |
| Task log | `INSERT_LOG` | Fenced by `lease_token` and `attempt`; best effort; "attempt N started on worker X" is written asynchronously at the start, "attempt N succeeded" after the commit. |
| Fan-in | `TaskStore.loadFanIn` | A join's children outputs, summed in the database first and loaded only within `maxBytes`. |
| Reaper | `LeaseReaper` (leader-only, ADR 0007) | Expired leases are failed attempts (`LEASE_EXPIRED`) under the same policy. Lease expiry is decided by the reaper on the database clock; worker writes check the token, never `lease_until`. |
| Events, history | Triggers of V9 and V14 | Every state change writes its outbox row and history entry in the same transaction, whoever made it. Worker transactions leave `flowyard.history_cause` unset. |
| Chaos | `ChaosCommandPoller`, `chaos_command`, `chaos_worker` | With chaos enabled a worker reports its incarnation and halts itself (`Runtime.halt(137)`) on a kill command. |
| Telemetry | `WorkerTelemetry` | Claim and completion durations, claimed tasks, heartbeats by result, busy slots, queue wait, task duration by handler and outcome; a span per attempt under the run's `trace_parent`. |

Reading these paths for this ADR found three facts that shape the decision:

1. **The claim does not look at the handler.** Every worker claims every `READY` task; a task whose handler is not
   registered on the worker that claimed it fails the attempt (`HANDLER_ERROR`, "no handler 'x' is registered on
   worker y"), and three such claims dead-letter it. A fleet is correct today only because every worker runs the
   same handler set and the API accepts exactly that set (`flowyard.handlers.known`/`additional`). A worker that
   runs a subset of the handlers would destroy the tasks it cannot run.
2. **The worker is trusted with the database.** It holds the runtime role's credentials (`flowyard_app`), so it can
   change any row; fencing protects against *late* writers, not against *hostile* ones. A remote worker in another
   language, possibly on another network, should get less than that: the right to act on the tasks it holds.
3. **Some guarantees are enforced only by the Java worker itself**: the attempt timeout, the bound on releases
   that do not spend an attempt (shutdown releases have none), the U+0000 check on outputs, the lease length (the
   worker's own `lease-duration`). A remote worker cannot be relied on for any of them.

What must be kept:

- **ADR 0001 to 0011**: the claim statement and its fair order, the fenced writes, completion without the run lock,
  the outbox, history, the leader-only reaper and sweep. The Java worker's hot path may not get slower.
- **One meaning for every outcome**: a failure, a retry, a release, a dead letter means the same whichever worker
  kind caused it, because the same code records it (the reason `AttemptFailures` lives in `common`).
- **The security posture**: fail closed, every route authenticated, bodies bounded before parsing, nothing that
  parses untrusted input may allocate or wait without bound, secrets never logged.

## Decision

1. **A worker API in the `api` service, on its own port.** A route group `/worker/v1` served by a second HTTP
   connector (`flowyard.worker-api.port`, default `8082`), off by default (`flowyard.worker-api.enabled=false`).
   The operator routes are not reachable on that port and the worker routes are not reachable on the operator port.
   Every API replica serves it; no route needs the leader.
2. **HTTP/1.1 and JSON, described by an OpenAPI 3.1 document** committed as `schema/worker-api.openapi.json`, the
   source of truth of the wire contract. No gRPC.
3. **The API executes the protocol with the Java worker's own code.** The claim strategy, the task store and the
   outcome rules move from `worker` to `common` unchanged (`ClaimStrategy`, `TaskStore`, `OutcomeRecorder`,
   `FanOutPlanner`, `FanIn`, `ClaimedTask`); the Java worker and the worker API both call them. The SQL text does
   not change; the fair claim stays the V16 function.
4. **The server decides everything that protects state**: the lease length, the heartbeat interval, the attempt
   timeout (enforced at the heartbeat), the retry policy, the release bound, output validation, the fan-out plan.
   A remote worker reports what happened; it never chooses a delay, an attempt number or a state.
5. **Every task call is fenced twice**: by `lease_token` in the shared statements, and by a binding check that the
   token was issued to the calling session's worker id. Every call is safe to repeat (see
   [Idempotency](#idempotency)); the claim is made safe by the same reconciliation as the Java worker's.
6. **Dedicated worker credentials**, stored as digests, managed through operator routes, scoped to the worker API
   and nothing else, with rotation by overlap, revocation, expiry, per-credential lease and rate limits. Operator
   tokens are never accepted on the worker port.
7. **The polyglot worker is written in Go** (`worker-go/`), implements **all five built-in handlers** with the Java
   semantics (`echo`, `sleep`, `fail.randomly`, `collect`, `http.call`), and refuses to start against an API whose
   handler set it does not cover. A remote worker must cover the API's whole handler set (checked at session
   registration), so a mixed fleet keeps today's invariant "any worker can run any task". Routing tasks to worker
   pools by handler is deferred, with its design sketched.
8. **A protocol conformance suite**: language-neutral fixtures (handler vectors, destination-policy vectors,
   end-to-end scenarios with expected end states) run against the Java worker, the Go worker and a mixed fleet, with
   the Java results as the oracle.
9. **Parity in observability**: the Go worker exports the Java worker's metric names, labels and histogram buckets,
   plus a `worker_kind` label on both; traces continue the run's trace across the API.
10. **Compose integration as an opt-in profile** (`polyglot`), a CI job that builds and tests the Go worker, a
    conformance job, and a benchmark gate on the cost of the remote path.

Terms: a **remote worker** is any client of the worker API; the **Java worker** keeps its direct database
connection. A **session** is one remote worker process registered with the API. A **task call** is any call that
names a task and its lease token (heartbeat, fan-in, logs, complete, fail, release).

## Where the worker API lives

A route group in the existing `api` service, served on a separate connector:

- **The protocol code is already there.** The API runs `common` (the reaper, the sweep, `AttemptFailures`,
  `DeadLetters`) on its own pool and is highly available (ADR 0007). A separate gateway service would be a fifth
  deployable that needs the same database roles, the same pool sizing rules and its own HA story, for no gain in
  correctness.
- **A separate port is the isolation boundary.** Spring Boot adds a second Tomcat connector; a filter in front of
  everything (`PortRouteFilter`) answers `404` to any `/worker/v1` path on the operator port and to any other path
  on the worker port, before authentication. Each port has its own authentication filter. A deployment can expose
  the worker port to a worker network without exposing the operator API, and vice versa.
- **A separate database pool** (`flowyard.worker-api.db-pool-size`, default 16) is a bulkhead: remote workers
  saturating it cannot starve operator routes, the event reader or the leader's loops, which keep the existing pool
  (10). `IsolationGuard` checks it at startup like the others (READ COMMITTED is required by ADR 0004). Each
  replica then uses 28 connections with the worker API on (12 without).
- **No leader.** Every statement is row-local and fenced; any replica serves any call. The reaper and the sweep stay
  leader-only and treat remote leases like any other.
- **Shutdown**: the worker connector stops accepting new requests first; waiting claims return empty at once with
  `Connection: close`, so remote workers move to another replica. In-flight task calls finish (graceful shutdown).

## Wire format

HTTP/1.1, `application/json` request and response bodies, `application/problem+json` errors (the API's existing
`ProblemHandler` shape). Reasons against gRPC are in [Alternatives](#alternatives-considered); the decisive ones:
task inputs, params and outputs are arbitrary JSON whose numbers must survive exactly (the API stores them as jsonb
and ADR 0011 keeps literals exact end to end), and gRPC would carry them either as strings inside messages or as
`google.protobuf.Struct`, whose numbers are doubles; and a JSON contract can be exercised with `curl` and validated
by any language's JSON Schema tooling.

Rules of the contract:

- **Strict requests**: unknown members, duplicate member names and scalar coercion are `400` (the same strict reader
  configuration as `DefinitionReader`, ADR 0011), except inside `output` and log messages, which are data.
- **JSON values pass through as text.** `input`, `params` and `fanIn` are written into the response as the raw
  jsonb text the database returned; `output` is validated as JSON and handed to `CAST(:output AS jsonb)` as text,
  never through a `double`. A number like `9007199254740993` reaches the remote handler and comes back unchanged.
- **No wall-clock timestamps.** Every time in the protocol is a duration in milliseconds measured on one side
  (`leaseRemainingMillis`, `retryInMillis`), so clock skew between the worker and the database cannot matter. The
  database clock stays the only clock for lease decisions (ADR 0002).
- **Lease tokens never appear in URLs** (they would reach access logs): they travel in bodies only.
- **Versioning**: the path carries the major version; the session response lists `features`; v1 changes are
  additive in responses only. Clients ignore unknown response members; the server refuses unknown request members,
  so a newer worker sends a new member only when the session advertised the feature.

## Endpoints

All under `/worker/v1`, all `POST` except the session end, all authenticated with
`Authorization: Bearer <worker credential>`. Task calls and claims also carry `Flowyard-Session: <session id>`.

| Endpoint | Purpose |
|---|---|
| `POST /sessions` | Register a worker process; returns the session, its worker id and the server's timing and limits. |
| `POST /sessions/{id}/keepalive` | Liveness of the process (registry, chaos); returns directives. |
| `DELETE /sessions/{id}` | End the session on shutdown. |
| `POST /claims` | Claim up to `max` tasks, waiting up to `waitMillis` for work (long poll). |
| `POST /heartbeats` | Renew the leases of every task the worker holds, in one call. |
| `POST /tasks/{taskId}/fan-in` | Read a join's fan-in (fenced). |
| `POST /tasks/{taskId}/logs` | Append task log lines (fenced). |
| `POST /tasks/{taskId}/complete` | Record a success (fenced). |
| `POST /tasks/{taskId}/fail` | Record a failed attempt (fenced). |
| `POST /tasks/{taskId}/release` | Hand a task back without an outcome (fenced, bounded). |

Task-level results (`lease_lost`, `cancelled`, `retry_scheduled`, ...) are `200` with a `result` member: a repeated
call gets the same kind of answer as the first. HTTP errors are reserved for the protocol itself:

| Status | `code` | When |
|---|---|---|
| `400` | `INVALID_REQUEST` | Malformed JSON, unknown or duplicate members, a value out of range, an unknown `kind` or `reason`. |
| `401` | `UNAUTHORIZED` | Missing, malformed, unknown, revoked or expired credential (one body for all, `WWW-Authenticate: Bearer`). |
| `404` | `SESSION_UNKNOWN` | The session does not exist or has ended (the worker registers again). |
| `409` | `SESSION_REPLACED` | Another process took over this worker id (the worker must stop claiming and exit). |
| `409` | `WORKER_ID_IN_USE` | Registration for an instance whose live session has another incarnation. |
| `409` | `HANDLERS_MISSING` | Registration from a worker that does not cover the API's handler set; the detail lists the missing names. |
| `409` | `CLAIM_IN_PROGRESS` | A second claim of the same session while one is waiting on this replica. |
| `409` | `OUTCOME_CONFLICT` | A repeated `complete` with an output that differs from the one already recorded. |
| `413` | `TOO_LARGE` | Body over the endpoint's limit, refused before parsing. |
| `426` | `PROTOCOL_VERSION` | Registration with a `protocol` the server does not speak. |
| `429` | `RATE_LIMITED` | Over the credential's rate; `Retry-After` in seconds and `retryAfterMillis` in the body. |
| `503` | `UNAVAILABLE` | The database could not be reached or the worker API is shutting down; `Retry-After`. |

### Sessions

`POST /sessions`:

```json
{"protocol": 1, "instance": "go-1", "incarnation": "6f1c...", "kind": "go", "version": "0.12.0",
 "handlers": ["collect", "echo", "fail.randomly", "http.call", "sleep"], "concurrency": 8}
```

- **Worker id**: `<credential name>:<instance>`. `instance` is `[A-Za-z0-9._-]{1,100}`; the credential name comes
  from the credential, never from the body. A remote worker therefore cannot take a Java worker's id (the Java
  worker refuses ids containing `:` at startup, a new check) or another credential's ids. `kind` is
  `[a-z0-9-]{1,20}`, `version` at most 40 printable ASCII characters; both are labels, not trusted.
- **Handler set**: `handlers` must contain every handler the API accepts (the effective `HandlerProperties` set);
  otherwise `409 HANDLERS_MISSING`. Extra names are allowed and recorded. See [Mixed fleets](#mixed-fleets).
- **Uniqueness**: `incarnation` is a random UUID the process draws at start. A registration for a worker id whose
  session is live (keepalive within `session-expiry`, 15 s) with another incarnation is `409 WORKER_ID_IN_USE`;
  after expiry the new registration takes over and the old session is `SESSION_REPLACED` on its next call. The
  same incarnation registering again (a lost reply) gets the same session back. This is stronger than the Java
  worker's warning, because two processes under one id could hand back each other's tasks through the claim
  reconciliation.
- **Response** (`201`): `sessionId`, `workerId`, `leaseMillis` (30,000), `heartbeatMillis` (10,000),
  `keepaliveMillis` (5,000; 500 while chaos is enabled), `maxClaimWaitMillis` (20,000), `maxClaimBatch` (32),
  `maxOutputBytes`, `maxLogLines`, `maxLogMessageChars`, `features` (empty in v1). The worker must use these values;
  it has no lease setting of its own.
- `concurrency` (1 to `maxClaimBatch`) caps every claim's `max` for this session and is shown on the Workers view.

`POST /sessions/{id}/keepalive` with `{"busySlots": 3}` refreshes `last_seen`; the response carries `directives`
(`["halt"]` for a chaos kill, see [Chaos](#chaos)). `DELETE /sessions/{id}` marks the session ended; the worker
releases its tasks first.

### Claim

`POST /claims`:

```json
{"max": 8, "waitMillis": 20000, "reconcile": false, "held": []}
```

- **The claim is the Java worker's claim.** The API keeps one `ClaimStrategy` state per worker id on the replica
  (the fair `startKey`, plain mode and its lane, `plainUntil`) and runs exactly `ClaimLoop`'s sequence: the fair
  function, a second fair claim when short and the tail was full, then the plain backstop; the one-lane claim while
  a single lane is open. Workers with different kinds share one queue and one fair order. The state lives in a
  bounded map (10,000 worker ids, least recently used evicted); a worker whose claims land on another replica starts
  a new rotation there, which costs at most the rotation's tie-breaking among tenants beyond the 32-tenant walk:
  the fair share itself is computed from the database on every claim.
- **`max`** is at most the session's `concurrency`, `maxClaimBatch` and the credential's remaining lease budget
  (`max-leases` minus its live leases, counted with one index-backed query over `RUNNING` rows); a capped claim
  says so (`capped: true`).
- **Long poll.** With nothing claimable the request waits up to `min(waitMillis, max-claim-wait)` without holding
  a database connection, and retries the claim when woken or when its own poll timer fires (200 ms doubling to 2 s,
  the Java worker's idle backoff). Wake-ups come from the replica's outbox reader (ADR 0005), which already sees
  every event: a `task.state_changed` to `READY`, a `run.state_changed` of a new run and a `run.graph_extended` wake
  up to as many waiters as tasks became ready in that batch (never all of them, so one ready task does not cause a
  claim storm). A wake-up is only a hint: the claim statement decides. With the event stream disabled, polling
  alone remains. Waiters per replica are bounded (`max-waiters`, 1,000); over the bound a claim returns empty at
  once with `retryAfterMillis`. One waiting claim per session per replica (`409 CLAIM_IN_PROGRESS`).
- **Response**: `{"tasks": [...], "claimMillis": 3, "tailRows": 0, "fallback": false, "capped": false}`
  (`tailRows` and `fallback` are what the Java worker counts in `flowyard_claim_tail_rows_total` and
  `flowyard_claim_fallbacks_total`). Each task:

  ```json
  {"taskId": "...", "runId": "...", "taskKey": "resize[3]", "handler": "sleep", "attempt": 1, "maxAttempts": 3,
   "leaseToken": "...", "leaseRemainingMillis": 29994, "timeoutMillis": 3600000, "idempotencyKey": "...",
   "input": {"millis": 250}, "params": {}, "hasFanIn": false, "traceParent": "00-...", "tenant": "acme",
   "priority": 5, "queueWaitMillis": 12}
  ```

  `fanOut` is not sent: the server plans children from the output. `claimMillis` is the claim statement's own
  duration, for the worker's `flowyard_claim_duration_seconds`. `leaseRemainingMillis` is measured on the server
  just before the response is written.
- **The start line** "attempt N started on worker X" is written by the API for every claimed task in one fenced
  statement after the claim commits, before the response: same text, same order in the task log as the Java worker.
- **Lost reply, server side.** The claim handler writes and flushes the response itself; when that fails (the
  client went away during a long poll), it releases the claimed tasks with `RELEASE` (attempt taken back) at once.
- **Lost reply, client side** (the response was written but never arrived): the worker's next claim carries
  `"reconcile": true` and `held`, the ids of the tasks it is running, and the API runs `RELEASE_UNKNOWN_CLAIMS` for
  the session's worker id first: exactly the Java worker's recovery. `held` is bounded by the session's concurrency.
  The worker id comes from the session, so reconciliation can never touch another worker's tasks.

### Heartbeat

`POST /heartbeats` with `{"leases": [{"taskId": "...", "leaseToken": "..."}]}` (at most the session's concurrency)
renews every lease the worker holds. One call per worker per heartbeat interval replaces one statement per task; the
renewal is `now() + lease` on the database clock, so a batch tick renews each lease as well as the Java worker's
per-task timer does.

For each lease, after the [binding check](#fencing-and-lease-expiry-on-the-server):

| Result | Condition | Effect |
|---|---|---|
| `renewed` | Token current, `RUNNING`, attempt deadline not reached | `RENEW_LEASE`; `leaseRemainingMillis` returned |
| `timeout` | Token current, `RUNNING`, `started_at + timeout_ms` reached | The server records the failed attempt itself (`ATTEMPT_TIMEOUT`, "attempt timed out after N ms", through `AttemptFailures`), then answers |
| `cancelled` | The task is `CANCELLED` | Nothing written |
| `lost` | Anything else: another token, another worker id, not `RUNNING` | Nothing written |

The worker interrupts the handler (cancels its context) on anything but `renewed`. `started_at` is the database time
the claim moved the task to `RUNNING` (trigger `flowyard_task_times`, V4), so the server's deadline is never earlier
than the worker's own. This closes a gap a remote worker would otherwise open: today the attempt timeout is enforced
only by the worker; a worker that keeps heartbeating past it would hold the task forever.

The response also carries `directives` (as the keepalive) so a busy worker sees a chaos halt within a heartbeat.

### Fan-in

`POST /tasks/{taskId}/fan-in` with `{"leaseToken": "..."}`: for a task claimed with `hasFanIn: true`,
`{"result": "ok", "fanIn": {...}}` is exactly `TaskStore.loadFanIn` (sizes summed in the database first, truncated
fan-ins without outputs); `lease_lost` or `cancelled` otherwise. A `POST` so the token stays out of the URL. The
response is bounded by the join's `maxBytes` (at most `flowyard.limits.max-fan-in-bytes`).

### Logs

`POST /tasks/{taskId}/logs` with `{"leaseToken": "...", "attempt": 2, "lines": [{"level": "INFO", "message": "..."}]}`:
at most `maxLogLines` (100) lines, levels `DEBUG`, `INFO`, `WARN`, `ERROR`, each message passed through
`AttemptFailures.storable` like the Java worker's. All lines are inserted by one fenced statement (the `INSERT_LOG`
predicate over an `unnest` of the lines, in order), so a batch is written entirely or not at all. Answer:
`{"result": "written", "written": n}`, or `lease_lost` with nothing written. Lines can also ride on `complete` and
`fail` (`logs` member), written before the outcome in the same order.

### Complete

`POST /tasks/{taskId}/complete`:

```json
{"leaseToken": "...", "attempt": 1, "output": {"width": 320}, "logs": [{"level": "INFO", "message": "echo"}]}
```

The server runs `OutcomeRecorder.success` (today `TaskRunner.recordSuccess`): the U+0000 check, the fan-out plan,
`TaskStore.succeed`, the finish check, "attempt N succeeded" in the task log. Results:

| `result` | Meaning |
|---|---|
| `succeeded` | Recorded now, or already recorded by an earlier identical call (`replayed: true`). |
| `retry_scheduled`, `dead` | The output was refused (U+0000, an invalid fan-out list, a value the database rejects) and recorded as a failed attempt with the Java worker's message; `retryInMillis`, `error`. |
| `released` | The database failed while recording; the task was handed back without spending the attempt (`RELEASE_UNRECORDED`, the Java worker's bound of 3 and delays). |
| `cancelled`, `lease_lost` | Nothing written. |

`recordMillis` (the completion transaction's duration) feeds the worker's `flowyard_task_completion_seconds`. An
`output` of `null` or absent stores no output, like a Java handler returning `null`. A body over
`max-output-bytes` (default 4 MiB, above `http.call`'s largest base64 output) is `413` before parsing; the worker
checks the size first and reports such an output as a failure instead (see [Go worker](#the-go-worker)).

### Fail

`POST /tasks/{taskId}/fail` with `{"leaseToken", "attempt", "kind", "error", "logs"}`. `kind` is `handler_error` or
`timeout` (`ATTEMPT_TIMEOUT`); `LEASE_EXPIRED` belongs to the reaper and is refused (`400`). The server runs
`AttemptFailures.record` with the task's own backoff and attempts; the worker has no say in either. Results:
`retry_scheduled` (`retryInMillis`, `attempt`, `maxAttempts`), `dead`, `cancelled`, `lease_lost`. `error` is
cleaned and truncated by the server (`AttemptFailures.storable`), so a worker cannot store control characters or an
unbounded text.

### Release

`POST /tasks/{taskId}/release` with `{"leaseToken", "attempt", "reason"}`, `reason` one of `shutdown`,
`stale_claim` (the claim came back too late to start the handler safely) and `fan_in_unavailable`. A release takes
the attempt back like the Java worker's `RELEASE`, but **always counts in `release_count`**, which a counted attempt
resets (`SCHEDULE_RETRY`). The fourth release since the last counted attempt is recorded as a failed attempt instead
(`HANDLER_ERROR`, "released 4 times without an outcome"). The server cannot tell an honest shutdown from a worker
that claims and releases in a loop; without the bound such a worker would keep a task from ever progressing without
spending its budget. The Java worker's shutdown release stays unbounded (it is trusted with the database anyway).
Results: `released`, `retry_scheduled`, `dead`, `cancelled`, `lease_lost`.

## Fencing and lease expiry on the server

What "a remote worker can never corrupt state" means, and how each part holds:

| # | Rule | How |
|---|---|---|
| R1 | A worker changes only tasks it holds a current lease on. | Every task call runs the shared fenced statements (`id AND lease_token AND state = 'RUNNING'`). |
| R2 | A lease token works only for the worker id it was issued to. | Binding check before the shared code: `SELECT ... FROM task_instance WHERE id = :id AND lease_token = :token AND worker_id = :workerId` (primary key lookup). A claim sets token and worker id together, and every write that clears or replaces one clears or replaces the other, so if the check passes and the token later changes, the shared fenced write fails anyway. A leaked token is useless to another credential. |
| R3 | Only the transitions a worker may cause: `RUNNING` to `SUCCEEDED`, to `READY` (retry or release) and, through the retry policy, to `DEAD`. | The endpoints call only `OutcomeRecorder`, `AttemptFailures` and the release statements; there is no endpoint for any other write. |
| R4 | No attempt accounting by the worker. | The attempt number, backoff and dead-lettering come from the row; the body's `attempt` is a fence for logs and a consistency check only (a mismatch is `lease_lost`). |
| R5 | A task cannot be held past its timeout plus one lease. | The heartbeat refuses renewal past `started_at + timeout_ms` and records the timeout; without heartbeats the lease expires and the reaper reclaims it (`LEASE_EXPIRED`). |
| R6 | Lease length is the server's. | `leaseMillis` from configuration; the claim and renewals pass it to the shared statements. |
| R7 | Bounded writes. | Body limits, log line and character limits, `storable` errors, fan-out `maxItems` and limits from the definition, rate limits. |
| R8 | A late writer after reclaim changes nothing. | Unchanged from ADR 0002: the reclaim gave the task a new token. |

**Lease expiry is not a fence.** As today, writes check the token, not `lease_until`: a completion that arrives after
`lease_until` but before the reaper ran is accepted, which is safe because nobody else can hold the task (a new
claim needs `READY`, which only the reaper or the worker itself causes). The reaper on the leader remains the only
authority on expiry. The remote worker applies the Java give-up rule on its own monotonic clock: no renewal for
`leaseMillis - heartbeatMillis` since the start of the last successful renewal call (or since the claim response
was received) and it cancels the handler and drops the task. The give-up rule limits overlapping executions (side
effects, at-least-once as ever); the token protects the state.

## Idempotency

Every call may time out with its effect unknown. What a repeat does:

| Call | Repeat after an unknown outcome | Why it is safe |
|---|---|---|
| Register | Same incarnation: the same session. | Keyed by worker id and incarnation. |
| Keepalive, end | No-op beyond the first. | Sets `last_seen`, `ended_at`. |
| Claim | Not repeatable as such: the next claim reconciles (`reconcile`, `held`). The server also releases a batch whose response could not be written. | `RELEASE_UNKNOWN_CLAIMS` takes the attempt back; the handler never started. |
| Heartbeat | Renews again. | `now() + lease` is the same intent twice. |
| Fan-in | Read only. | |
| Logs | Not repeated by the reference worker after an ambiguous failure (only after `429`, `503` with `Retry-After`, or a connection refused before sending): at most once, as the Java worker's dropped lines. | A batch is one statement: all or nothing. |
| Complete | `succeeded` with `replayed: true` when the row is `SUCCEEDED` with the same token and an equal output (jsonb equality); `409 OUTCOME_CONFLICT` with a different output; `lease_lost` if the first call ended as a failure or a release (those clear the token). | `COMPLETE_SUCCEEDED` keeps `lease_token`, so a replay can be recognised without a new column. |
| Fail, release | `lease_lost` if the first call was recorded (the token is cleared). | The worker stops either way; its outcome metric may say `lost_lease` for an attempt that did fail (documented). |

The reference worker retries task calls with jittered backoff (100 ms doubling to 2 s) until the give-up deadline
of the task; after it, the reaper takes over. Claims are not retried: the loop claims again with `reconcile`.

## Shared code

The move is mechanical and comes first, in its own commits, with the Java worker's tests unchanged:

- `ClaimedTask`, `TaskStore`, `FanOutPlanner`, `FanIn`, `ClaimPolicy` move to `dev.flowyard.common.execution.worker`.
- **`ClaimStrategy`** is extracted from `ClaimLoop`: one claimer's state (`startKey`, plain mode, lane,
  `plainUntil`) and the claim sequence including the backstop and `nextStartKey`. `ClaimLoop` keeps slots,
  threads, idle backoff and reconciliation.
- **`OutcomeRecorder`** is extracted from `TaskRunner`: `recordSuccess`, `recordFailure`, the release variants, the
  U+0000 check, `MAX_UNRECORDED_RELEASES` and the release delays, with a small listener for telemetry.
  `TaskRunner` keeps the handler thread, the supervisor and the heartbeat timer.
- `FairClaimIT`'s check that `ExecutionSql.CLAIM_FAIR` equals the V16 function body still passes: no SQL changes.
- New SQL, used only by the worker API: the binding check, the batched start line and log insert, the remote
  release (`RELEASE` plus `release_count + 1`), the heartbeat classification read, and the credential and session
  statements.

## Fair scheduling

Preserved by construction: the API calls the same `ClaimStrategy` with the same `claim-policy`
(`flowyard.worker-api.claim-policy`, default `fair`, `claim-slack` and `claim-max-tenants` like the worker's). The
running counts that drive the fair share are read from `task_instance` and include remote leases; weights come
from `scheduling_tenant`. Two effects are new and bounded:

- **Rotation per replica** (above): ties between tenants beyond one walk can be served in a different order when a
  worker's claims alternate between replicas. The fair share of each claim is unaffected.
- **Long poll wake-ups** make remote workers claim sooner than polling Java workers after a burst. Each claim still
  takes the fair order; a burst is shared by whoever claims, and the fairness bounds of ADR 0010 are per claim.

Fairness parity is tested (test 23).

## Mixed fleets

- **One invariant, enforced where it can be**: every claiming worker can run every handler the API accepts. A
  remote worker proves it at registration (`HANDLERS_MISSING` otherwise); the Go worker refuses to start when the
  session is refused, with the missing names in the log. Java workers keep relying on configuration, as today.
- **A task may move between kinds**: attempt 1 on a Java worker, attempt 2 on a Go worker after a crash. Leases,
  the reaper, retries and the dead-letter queue are shared, so this is the same as moving between two Java workers.
- **Same outputs**: the built-in handlers have one specification (the Java behaviour, pinned by shared vectors, see
  [Conformance](#protocol-conformance-suite)); a run's result does not depend on which kind ran which task, except
  for the differences listed in the [handler table](#handlers).
- **Custom handlers in other languages** need routing: a remote worker that runs only `image.resize` must not be
  offered `http.call` tasks, and Java workers must not take `image.resize`. That is deferred. The sketch, so that
  M8 does not preclude it: a `pool` column on `task_instance` (from a `pool` member of the task definition or a
  handler-to-pool map on the API, default `default`), the fair functions and indexes gaining `pool` as their leading
  equality (`ix_task_instance_ready_fair` on `(pool, tenant, priority, available_at)`), the claim taking the
  claimer's pool, and the registration check becoming "covers its pool's handlers". It changes the hot-path claim
  of ADR 0010 and needs its cost gates, which is why it is a module of its own.

## Authentication and authorization

### Credentials

- **Format**: `fyw_<name>_<secret>`. `name` is `[a-z0-9][a-z0-9-]{0,39}`; a generated secret is 32 random bytes in
  unpadded base64url (43 characters); an imported one (bootstrap) is 32 to 128 characters of that alphabet. The
  prefix makes worker credentials recognisable in secret scanners and tells them from operator tokens.
- **Storage**: table `worker_credential` with the SHA-256 digest of the secret only (the secret has 256 bits of
  entropy, so a fast digest suffices; no password hashing). The lookup is by name; the comparison is
  `MessageDigest.isEqual` over the digests (constant time, like `ApiTokenFilter`).
- **Operator routes** (operator port, operator token): `POST /worker-credentials` with
  `{"name", "expiresAt"?, "maxLeases"?, "requestsPerSecond"?, "note"?}` returns the token once (`201`, never shown
  again); `GET /worker-credentials` lists names, limits, `createdAt`, `expiresAt`, `revokedAt`, `lastUsedAt`, live
  sessions and live leases, never a secret or digest; `POST /worker-credentials/{name}/revoke` (idempotent). No
  update of a secret: rotation is a new credential.
- **Bootstrap**: `FLOWYARD_WORKER_API_BOOTSTRAP_TOKEN` (one full token) is upserted at startup on every replica, for
  compose and CI. The compose default is a public development value; the API logs a banner while it is in use,
  like the default operator token's. Its credential name is `compose`, so it is visible (and revocable) in
  `GET /worker-credentials`; removing the variable does not delete the row, revoking it does.
- **Caching**: each replica caches credential lookups for at most 5 s (positive and negative), so revocation and
  expiry take effect on every replica within 5 s, without a database read per call. `last_used_at` is written at
  most once per minute per replica.

### Scopes

Two disjoint scopes, enforced by the port split: the operator token is valid only on the operator port, worker
credentials only on the worker port. A worker credential can do exactly what the worker API offers: register
sessions under its own name, claim, and act on the tasks its sessions hold. It cannot read runs, definitions, logs
of other tasks, the event stream, metrics or anything else. Per-credential limits:

| Limit | Default | Effect |
|---|---|---|
| `maxLeases` | 256 | Live leases of all its sessions; claims are capped. |
| `maxSessions` | 64 | Live sessions; registration beyond is `409`. |
| `requestsPerSecond` | 200 (burst 2x) | Token bucket per replica over all its calls; `429`. |

Narrower scopes (credentials restricted to tenants or handlers) need the claim to filter, which is the routing
change deferred above; the table has room for them (`scope jsonb`, null in M8).

### Rotation and revocation

Rotation by overlap: create `workers-2027-01`, roll the workers to it, revoke the old one. Revocation ends the
credential's sessions on their next call (`401`); the tasks they hold are not released by the API (it cannot know
whether a handler is still running and would run it twice): their leases expire and the reaper reclaims them,
spending the attempt, as for a crashed worker. Docs say to drain workers before revoking when that matters.

Rejected requests are logged at most once per minute with a count, path and remote address, never a header or a
token (the `ApiTokenFilter` rule).

### TLS

The API speaks plain HTTP on both connectors and expects TLS to be terminated by a reverse proxy, as the operator
port does today ("Loopback only: put a TLS reverse proxy in front"). In compose the worker port is `expose`d to the
compose network only, never published. The Go worker refuses a plain `http://` base URL unless the host is a
loopback literal or `FLOWYARD_WORKER_API_INSECURE=true` is set (compose sets it on its private network); it
requires TLS 1.2 or later, verifies with the system roots plus an optional CA file
(`FLOWYARD_WORKER_API_CA_FILE`), never follows a redirect on the worker API, and never sends its credential to
another origin. Mutual TLS is left to the proxy (deferred in the API itself).

## Threat model

Against today's baseline, where every worker holds database credentials that can change any row, a remote worker
has strictly less power. What a compromised credential or a buggy worker can and cannot do:

| It can | Bounded by |
|---|---|
| Claim any `READY` task and read its `input`, the run's `params` and, for a join, its children's outputs. | `maxLeases`, rates. Inputs and params are visible to every worker today; docs repeat that secrets do not belong in them. Tenant-scoped credentials are deferred. |
| Write any valid JSON as the output of a task it holds, steering children, fan-outs and joins. | Output size limit; fan-out `maxItems` and `flowyard.limits.*` from the definition; join `maxBytes`. Outputs are untrusted data for downstream tasks, as today. |
| Fail tasks it holds, dead-lettering them after their attempts. | The task's `maxAttempts`; operators requeue from the dead-letter queue. |
| Sit on leases until they expire, delaying tasks. | `maxLeases` x (`timeout_ms` + one lease) per task, and each expiry spends an attempt. |
| Release tasks without spending attempts. | Three releases since the last counted attempt. |
| Flood the API. | Body limits before parsing, rate limits, waiter cap, the worker API's own database pool. |

It cannot: touch a task it does not hold (R1, R2), use another credential's tokens (R2), choose the lease length,
delays or attempt numbers (R4, R6), hold a task past its timeout (R5), cancel, requeue, create runs or read anything
else (scopes), reach the operator routes (port split), affect the leader's loops (separate pool, no leader-only
route), or make the API fetch a URL (the API never acts on a worker-supplied URL; `http.call` runs in the worker).

The Go worker's own risks are those of the Java worker: `http.call` is an outbound request to a user-supplied URL
and carries the same destination policy (private, loopback, link-local and metadata addresses refused unless
allowed), checked on the address the connection actually uses.

## Schema (migration `V17__worker_api.sql`)

```sql
CREATE TABLE worker_credential (
    name                text        PRIMARY KEY CHECK (name ~ '^[a-z0-9][a-z0-9-]{0,39}$'),
    secret_digest       bytea       NOT NULL CHECK (octet_length(secret_digest) = 32),
    max_leases          int         NOT NULL DEFAULT 256 CHECK (max_leases BETWEEN 1 AND 100000),
    max_sessions        int         NOT NULL DEFAULT 64 CHECK (max_sessions BETWEEN 1 AND 10000),
    requests_per_second int         NOT NULL DEFAULT 200 CHECK (requests_per_second BETWEEN 1 AND 100000),
    scope               jsonb,      -- reserved, always null in M8
    note                text        CHECK (char_length(note) <= 200),
    created_at          timestamptz NOT NULL DEFAULT now(),
    expires_at          timestamptz,
    revoked_at          timestamptz,
    last_used_at        timestamptz
);

-- Every worker process, Java or remote. UNLOGGED: after a database crash workers register again within seconds.
CREATE UNLOGGED TABLE worker_instance (
    worker_id   text        PRIMARY KEY CHECK (char_length(worker_id) BETWEEN 1 AND 200),
    kind        text        NOT NULL CHECK (kind ~ '^[a-z0-9-]{1,20}$'),
    version     text        CHECK (char_length(version) <= 40),
    transport   text        NOT NULL CHECK (transport IN ('database', 'http')),
    credential  text        REFERENCES worker_credential (name),
    session_id  uuid        UNIQUE,
    incarnation uuid        NOT NULL,
    handlers    text[]      NOT NULL,
    concurrency int         NOT NULL CHECK (concurrency >= 1),
    started_at  timestamptz NOT NULL,
    last_seen   timestamptz NOT NULL,
    ended_at    timestamptz,
    CHECK ((transport = 'http') = (credential IS NOT NULL AND session_id IS NOT NULL))
);
```

No change to `task_instance`, its indexes, the claim functions or any trigger. The Java worker upserts its own row
(`kind` `java`, `transport` `database`) at start and every 15 s, and sets `ended_at` on a clean stop: one
statement off the hot path. A leader-only loop (`LeaderJobs`, every 60 s) deletes rows whose `last_seen` is older
than one hour. `worker_instance` is the source of the Workers view and of the `flowyard_workers` gauge.

## The Go worker

### Language

Go, over Rust, for this module:

- **The standard library covers the worker**: an HTTP client with timeouts and TLS, JSON with exact numbers
  (`json.RawMessage`, `json.Number`), contexts for cancellation, `log/slog`. The dial hook
  (`net.Dialer.Control`) sees the exact address a connection uses, which is where `http.call`'s destination policy
  belongs (the Java version checks inside the connection manager's resolver for the same reason).
- **Contexts map onto the Java worker's interrupts one to one**: a handler's context is cancelled on a lost lease,
  a timeout, a cancellation or shutdown; a handler that ignores it keeps its slot, as a Java handler that ignores
  interrupts does. Goroutines play the role of virtual threads.
- **Small dependency surface**: two third-party projects (the Prometheus client and the OpenTelemetry SDK with its
  OTLP exporter); everything else is the standard library. Rust would need an async runtime, an HTTP client, TLS
  and JSON crates and a longer CI build for the same result.
- **Readable as a reference implementation**: the goal is to show that the protocol is small and language-neutral;
  Go keeps the claim loop and the supervisor close to the Java code they mirror.

Rust's stronger typing would help a long-lived codebase; it is noted in Alternatives and the conformance suite
admits any later implementation.

### Layout

```
worker-go/
  go.mod                      module flowyard/worker-go, go 1.27
  cmd/flowyard-worker/        main: configuration, signals, wiring; subcommand `health`
  internal/config/            environment variables, validation, defaults
  internal/client/            the worker API client: auth header, TLS rules, timeouts, retries, problem decoding
  internal/runner/            claim loop, slots, supervisor (give-up, timeout, cancel), heartbeat ticker, shutdown
  internal/handler/           registry; echo, sleep, failrandomly, collect, httpcall
  internal/httpguard/         destination policy and the guarded dialer
  internal/telemetry/         Prometheus registry and buckets, tracer, slog setup
  Dockerfile
```

### Runtime model

- One claim loop: waits for a free slot, claims `free` tasks with `waitMillis = maxClaimWaitMillis` (the long poll
  replaces the Java worker's idle backoff), starts a goroutine per task. After a claim error the next claim
  reconciles with `held`.
- One heartbeat ticker every `heartbeatMillis` renews all held leases in one call; per-task results cancel the
  affected handlers. Each task's supervisor applies the give-up rule from its last successful renewal and the attempt
  timeout from the claim response's receipt.
- A task: fan-in read when `hasFanIn`, the "claim too old to start" check (release `stale_claim`), the handler under
  a context, then `complete` or `fail` with the buffered log lines. Handler log lines are flushed every second or
  every 50 lines and with the outcome; one flush per task in flight at a time, so their order is kept.
- Outputs larger than `maxOutputBytes` or containing U+0000 are reported as failures with the Java worker's messages
  (the server checks again).
- The session keepalive runs every `keepaliveMillis`; `SESSION_REPLACED` or a `halt` directive stop the process
  (`halt`: exit code 137 at once, no release, no deregistration, like `Runtime.halt`).

### Handlers

| Handler | Go behaviour | Difference from Java |
|---|---|---|
| `echo` | Output is the input bytes unchanged; logs `echo`. | Exact: Java's Jackson tree reads floating-point numbers as `double`, so a Java `echo` of `0.1000000000000000055` stores `0.1`; Go stores the literal. Test 18 pins Java's behaviour; the conformance oracle compares numbers as doubles. |
| `sleep` | `input.millis` integer 0 to 3,600,000; waits on the context; `{"sleptMillis": n}`; logs `sleeping n ms`. | None. |
| `fail.randomly` | `input.p` number 0 to 1, default 0.5; seeded by `FLOWYARD_WORKER_RANDOM_SEED`; messages as Java. | The random sequence differs for the same seed (different generators); only `p` 0 and 1 are compared. |
| `collect` | Same output from the fan-in; fails on a truncated fan-out with Java's message. | None. |
| `http.call` | Input, defaults and limits (`timeoutMillis` 10,000 default, 300,000 max; 1 MiB response; 5 redirects), `Idempotency-Key`, redirect rules (303 and 301/302 after non-GET become GET without body; 307/308 keep method and body within the origin only; no https-to-http; cross-origin hops keep only `Accept`, `Accept-Language`, `User-Agent` and, with a body, `Content-Type`), output shape (`status`, parsed JSON or text body, `bodyEncoding: base64` for non-UTF-8 or NUL, `truncated`), status 400 and above fails, destination policy with the same ranges, embedded-IPv4 rules, NAT64 and Teredo refusals, `allow-hosts` and `allow-cidrs`. | `User-Agent` names the Go worker. |

Error texts: the Java worker stores `<ExceptionType>: <message>` (`AttemptFailures.describe`); the Go worker
sends the message without a type. The conformance suite compares messages after removing a leading
`<Word>(Exception|Error): `. Error texts are diagnostics, not contract.

### Configuration

| Variable | Default | Meaning |
|---|---|---|
| `FLOWYARD_WORKER_API_URL` | (required) | Base URL of the worker API, e.g. `https://flowyard.example:8443`. |
| `FLOWYARD_WORKER_CREDENTIAL` / `_FILE` | (one required) | The `fyw_` token, or a file holding it (trailing line break trimmed); never logged. |
| `FLOWYARD_WORKER_ID` | host name | The `instance` part of the worker id. |
| `FLOWYARD_WORKER_CONCURRENCY` | 8 | Slots; at most the server's `maxClaimBatch`. |
| `FLOWYARD_WORKER_SHUTDOWN_GRACE` | 20s | Time in-flight tasks may finish after `SIGTERM`. |
| `FLOWYARD_WORKER_API_INSECURE` | false | Allow plain `http://` to a non-loopback host. |
| `FLOWYARD_WORKER_API_CA_FILE` | none | Extra CA certificates (PEM). |
| `FLOWYARD_WORKER_HTTP_ALLOW_HOSTS`, `_ALLOW_CIDRS`, `_MAX_REDIRECTS`, `FLOWYARD_WORKER_HTTP_MAX_RESPONSE_BYTES` | as Java | `http.call` policy, the Java worker's names and meanings. |
| `FLOWYARD_WORKER_RANDOM_SEED` | none | `fail.randomly` seed. |
| `FLOWYARD_MANAGEMENT_PORT` | 9466 | `/metrics` and `/healthz`, no authentication, never published. |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | none | Traces on when set; `FLOWYARD_TRACING_OPTIONAL_COLLECTOR` as for Java. |

Lease, heartbeat and claim limits are not configurable on the worker: they come from the session.

### Graceful shutdown

`SIGTERM` or `SIGINT`: stop claiming (cancel a waiting claim; the server releases a batch it could not deliver), let
in-flight tasks finish for `shutdown-grace`, then cancel their contexts, wait up to 1 s for each handler, release the
remaining tasks (`shutdown`), end the session, exit 0. A second signal exits at once with code 130. Compose's
`stop_grace_period` is 35 s, as for the Java worker.

### Image and compose

Multi-stage `worker-go/Dockerfile`: `golang:1.27-alpine` builds a static binary (`CGO_ENABLED=0`, `-trimpath`,
version from the build argument), the final stage is `gcr.io/distroless/static-debian12:nonroot` (no shell, user
65532). Healthcheck: `["/flowyard-worker", "health"]`, which reads its own `/healthz`.

`docker-compose.yml` gains:

- on `api`: `FLOWYARD_WORKER_API_ENABLED: ${FLOWYARD_WORKER_API_ENABLED:-false}`,
  `FLOWYARD_WORKER_API_BOOTSTRAP_TOKEN` with the public development default, `expose: ["8082"]`;
- a service `worker-go` under `profiles: [polyglot]`, built from `worker-go/Dockerfile`, with
  `FLOWYARD_WORKER_API_URL: http://api:8082`, `FLOWYARD_WORKER_API_INSECURE: "true"`, the bootstrap credential,
  `FLOWYARD_CHAOS_ENABLED` passed through, telemetry, `stop_grace_period: 35s`, `depends_on: api (healthy)`.

`FLOWYARD_WORKER_API_ENABLED=true docker compose --profile polyglot up -d --build` runs both kinds;
`--scale worker=0` runs Go only. In `compose.ha.yml` the Go worker reaches `api:8082`, which Docker's DNS resolves to
both replicas; a connection that fails is redialled, so a dead replica's workers move to the other (keep-alive
connections otherwise stay on one replica, which is fine: any replica serves any call). Prometheus gets a scrape job
for `worker-go:9466/metrics`.

## Chaos

With chaos enabled on the API, the keepalive of a remote session does on the worker's behalf what
`ChaosCommandPoller` does for a Java worker: it reports the worker id and incarnation to `chaos_worker` and takes a
pending `chaos_command` (`TAKE_COMMAND`, single use); a live command for the session's incarnation becomes the
`halt` directive, also returned on the next heartbeat. The keepalive interval drops to 500 ms while chaos is on, so a
kill reaches a remote worker as fast as a Java one. `GET /chaos` lists remote workers like the others; the dashboard's
kill button works unchanged. A database stall slows or fails worker API calls (`503`), which is what the demo should
show: remote workers give up leases on the same rule.

## Observability

**Go worker**, on its management port, the Java worker's meters with the same names, labels and histogram bucket
boundaries (copied from Micrometer's defaults for these timers and checked by a golden test against the Java
worker's exposition, so `histogram_quantile` over both kinds is valid):

| Metric | Source on the Go worker |
|---|---|
| `flowyard_claim_duration_seconds` | `claimMillis` from the claim response (the statement, as in Java). |
| `flowyard_claimed_tasks_total`, `flowyard_claim_tail_rows_total`, `flowyard_claim_fallbacks_total` | Claim responses (`tasks`, `tailRows`, `fallback`). |
| `flowyard_task_completion_seconds` | `recordMillis` from `complete`. |
| `flowyard_heartbeats_total{result}` | Per lease: `ok`, `lost`, `error`. |
| `flowyard_worker_slots_busy` | Gauge. |
| `flowyard_task_queue_wait_seconds` | `queueWaitMillis`. |
| `flowyard_task_duration_seconds{handler, outcome}` | From the claim response's receipt to the outcome; outcomes as Java. |
| `flowyard_worker_api_call_seconds{call, result}` | Go only: round trip of each call, `result` the task result or HTTP status class. |

Both kinds gain the common label `worker_kind` (`java`, `go`).

**API**: `flowyard_worker_api_requests_seconds{call, result}`, `flowyard_worker_api_claim_waiters` (gauge per
replica), `flowyard_worker_api_rejected_total{reason}` (`unauthorized`, `rate_limited`, `too_large`, `invalid`,
`waiters_full`), `flowyard_worker_api_claim_batch_released_total` (batches released after a failed response
write), and the leader's `flowyard_workers{kind, transport}` from `worker_instance`. No credential names as labels.

**Traces**: the Go worker opens the span `task <taskKey>` (`CONSUMER`) under the task's `traceParent`, with the Java
attributes plus `flowyard.worker.kind`, and a `claim` child span backdated to the claim call (as `WorkerTelemetry`
does). Every worker API call sends `traceparent`; the API's server span and its database spans (the completion
transaction, the finish check) continue the trace, so a remote attempt shows the same tree as a Java one with one
extra hop.

**Logs**: JSON through `slog` to stdout, the Java worker's messages for the same events (lease lost, released, gave
up, handler ignores cancellation), with `worker_id`, `task_id`, `task_key`, `attempt`; never the credential or a
lease token.

**Grafana**: a `worker_kind` variable on the worker panels; a new row "Worker API" (requests by call and result,
p99 by call, waiters, rejections, workers by kind).

## Dashboard behaviour

The UI is designed later as a visual artboard; this ADR fixes behaviour only.

- **Workers view** (new, operator route `GET /workers`): every worker from `worker_instance` seen in the last hour:
  worker id, kind, version, transport, credential (remote only), handlers, concurrency, busy slots (remote: from
  keepalive; Java: not reported, shown as unknown), live leases (counted from `task_instance`), started, last seen,
  live or gone. Refreshed every 5 s.
- **Run detail**: the task panel shows the worker kind next to the worker id when the worker is known (a remote id is
  recognisable by its `:` even after its row was pruned).
- **Chaos panel**: remote workers listed with their kind; kill unchanged.
- **Credentials**: managed through the operator routes and the docs; no UI in M8.

## Protocol conformance suite

### The contract

`schema/worker-api.openapi.json` (OpenAPI 3.1, JSON Schema 2020-12) describes every request, response and problem.
It is the source of truth:

- The API's integration tests validate every request they send and every response they receive against it (a JSON
  Schema validator as a test dependency); a response that does not validate fails the test.
- A golden test lists the routes the API registers on the worker port and the operations in the document: they must
  be equal.
- The Go client's request and response types are hand-written; a Go test validates the examples of the document
  against them (decoding with unknown fields refused) and marshals its own requests against the schema.

### Fixtures shared by both languages

Under `conformance/`:

- `handlers/*.json`: vectors `{handler, input, fanIn?, stub?, expect: {output | error}}`, where `stub` scripts a local
  HTTP server (status, headers, body, redirects, delays). Run by a Java test against the Java handlers and by a Go
  test against the Go handlers; outputs compared as jsonb-equal values, errors after the type prefix is removed.
- `destination-policy.json`: at least 100 addresses with their verdict and reason (every refused range, its
  boundaries, the embedded-IPv4 forms, NAT64 and Teredo, allow lists), run against `HttpDestinationPolicy` and
  `httpguard`.
- `scenarios/*.json`: end-to-end scenarios: a definition, the fleet, the faults and the expected end state.

### Scenarios

A Gradle module `conformance` (tests only) starts PostgreSQL (Testcontainers) and the API in-process with the worker
API on, and runs each scenario with three fleets: Java only, Go only (the binary built by the `worker-go` job, as
subprocesses), and mixed. Drivers expose start, `SIGTERM`, `SIGKILL`, `SIGSTOP`/`SIGCONT` and a fault proxy (an
in-process TCP proxy that can drop a response after the request was forwarded). Protocol-level faults a well-behaved
worker never produces (a duplicate completion, a stale token) use a raw client for the HTTP path and `TaskStore`
directly for the Java path.

| # | Scenario | Expected |
|---|---|---|
| C1 | Happy DAG (`examples/etl-15.json`) | Run `SUCCEEDED`, every task attempt 1, outputs equal across fleets. |
| C2 | Crash mid-task: `SIGKILL` the worker holding a `sleep` | Reclaimed after lease plus reaper interval by a peer (another kind in the mixed fleet), attempts 2, run `SUCCEEDED`. |
| C3 | Pause past the lease (`SIGSTOP` 40 s), then resume | Reaper reclaims, the second attempt's output is stored, the resumed worker's late `complete` is `lease_lost`, no task log line from attempt 1 after the reclaim. |
| C4 | Duplicate complete, same output and different output | `succeeded` (replayed) and `OUTCOME_CONFLICT`; one `SUCCEEDED` transition in history. |
| C5 | Stale token after reclaim: heartbeat, logs, complete, fail, release | All `lease_lost`, nothing written. |
| C6 | Cancel the run during a 30 s `sleep` | Handler stops within heartbeat interval plus 1 s; task `CANCELLED`, no output, outcome `cancelled` in the worker's metric. |
| C7 | Retries to dead letter (`http.call` to a stub failing with 500, `maxAttempts` 3), then requeue with the stub fixed | `DEAD`, dead letter with the last error, run `FAILED`, descendants `UPSTREAM_FAILED`; after requeue `SUCCEEDED`. Retry delays within the task's backoff bounds. |
| C8 | Fan-out and join (`examples/fanout-thumbnails.json`, `fanout-wide-200.json`) | Children materialised once, join `collect` output equal across fleets; in the mixed fleet both kinds ran children. |
| C9 | Attempt timeout (`timeoutMillis` 500, `sleep` 5,000) | `ATTEMPT_TIMEOUT` retries then `DEAD`; also with a raw client that keeps heartbeating and never reports: the server records the timeout at the heartbeat. |
| C10 | `SIGTERM` during a long `sleep` beyond the grace | Released, attempt taken back; for the remote path `release_count` 1, and the fourth consecutive release counted. |
| C11 | Database stall (chaos, 5 s) during a run of 200 `echo` tasks | Run `SUCCEEDED`, no task left `RUNNING`, no attempt spent by the stall unless a lease expired. |
| C12 | Lost claim reply (fault proxy drops the claim response) | No task stays `RUNNING` beyond the next claim; attempts taken back. |
| C13 | Chaos kill through the API | The process exits 137 within 1 s, its task is reclaimed as in C2. |
| C14 | Two tenants weighted 1:3 sharing one fleet | Slot shares within ADR 0010's tolerance for the Go fleet as for the Java fleet. |

**Oracle**: each scenario's normalised end state (task states, attempt counts, outputs with numbers compared as
doubles, dead letters, task log lines without worker ids, the order of `task.state_changed` types per task, history
transitions) from the Java fleet must equal the Go fleet's and the mixed fleet's, apart from fields a scenario
declares nondeterministic (which worker, timings).

## CI

- **`backend`** (unchanged command): the moved classes' tests, the worker API integration tests (tests 1 to 16), the
  OpenAPI validation and golden test, the Java side of the handler and destination-policy vectors.
- **`worker-go`** (new, no Docker): `actions/setup-go` with the version from `worker-go/go.mod`; `gofmt -l` must be
  empty; `go vet ./...`; `go test -race -count=1 ./...` (unit tests and the Go side of the vectors, against
  `httptest` servers); `govulncheck ./...`; `go build` of the static binary, uploaded as an artifact; a check that
  every direct dependency in `go.mod` is on an allowlist (the Prometheus client and OpenTelemetry modules).
- **`conformance`** (new, needs `worker-go`): downloads the binary and runs `./gradlew :conformance:test`
  (Testcontainers).
- **`smoke`**: builds the images with the `polyglot` profile, starts the stack with the worker API enabled and the
  Java worker scaled to 0, runs `scripts/smoke.sh` (every example run completes on Go workers only), then scales the
  Java worker back to 1 and runs it again (mixed).
- **`bench-smoke`** (main only, as today): also one tiny Go run (`--worker-kind go --workers 1 --tasks 200`), to keep
  the bench path working.

## Documentation

- **New `docs/polyglot-worker.md`**: what the worker API is and is not; enabling it; credentials (create, rotate,
  revoke, bootstrap); TLS and network placement; running the Go worker (compose, image, configuration table);
  mixed fleets and the handler-set rule; the protocol walkthrough (claim to complete, with `curl` examples);
  idempotency and the give-up rule for implementers of other languages; the conformance suite and how to run it
  against a new implementation; the handler differences table.
- **`docs/api.md`**: the worker credential and `GET /workers` operator routes; a pointer to the OpenAPI document for
  the worker routes.
- **`docs/deployment.md`**: the worker port, its pool and connection counts, the proxy and TLS rules, HA behaviour.
- **`docs/observability.md`**: the new metrics, the `worker_kind` label, the Grafana row.
- **`docs/chaos.md`**: remote workers as kill targets.
- **`docs/execution-model.md`**: the server-side timeout at the heartbeat and the remote release bound.
- **`README.md` and `README.tr.md`**: the M8 row becomes Done with its scope, this ADR and the new page (in Turkish in
  the Turkish file); a "Polyglot worker (M8)" section under Modules with a try-it; `worker-go/`, `conformance/` and
  `schema/worker-api.openapi.json` in the project structure; the `worker-go` and `conformance` jobs in the CI
  section; ADR 0012 in the decision record list; the status line lists M8 among the done modules.

## Benchmark expectations and cost gate

The database stays the bottleneck for `echo` (ADR 0004, 0005: about 600 to 1,000 tasks/s on the development
machine). The remote path issues the same or fewer statements per task than the Java worker (claims batched as
before; the start lines of a batch in one statement instead of one each; handler lines and the outcome in one call;
heartbeats batched), but adds an HTTP hop and JSON work in the API process, which shares the host's CPUs with
PostgreSQL in the benchmark. Expected: a Go-only fleet at 80 to 95 % of a Java-only fleet with the same slots; claim
latency on the chain probe lower than Java's (the long poll is woken by the outbox reader instead of a 200 ms to 2 s
poll).

`scripts/bench.sh` gains `--worker-kind java|go|mixed` (the Go service in `compose.bench.yml`, the credential
bootstrapped, `completion_buckets` reading both kinds' metrics). Gates, in gate mode with 5 repetitions on an idle
machine, compared with `scripts/bench/compare.sh`:

| # | Gate | Measured |
|---|---|---|
| B1 | Go-only tasks/s at least 0.80 x Java-only tasks/s, 2,000 and 8,000 `echo` tasks, 4 and 8 workers of 8 slots, same branch and machine | `--gate --worker-kind go` against `--worker-kind java` |
| B2 | Java-only tasks/s on this branch, worker API enabled with no remote worker, at least 0.95 x `main` (the code move and the registry upsert cost nothing measurable) | `baseline.sh main` against `--gate --worker-kind java` |
| B3 | Claim latency p50 on the chain probe: Go no higher than Java's; p99 no higher than Java's plus 50 ms | chain probe per kind |
| B4 | Recovery (kill to reclaimed) of a Go worker within 2 s of the Java figure | recovery case per kind |

`compare.sh` gains the relative kind `tps95` and a cross-kind comparison (two TSVs of the same label and machine).
The API's CPU share during B1 is recorded in the report (not gated): if B1 fails, the report says where the time
went (API CPU, worker API pool waits, database) before any change to the gate is proposed under Deviations.

## Tests that must exist

API (`api`, Testcontainers):

1. **Port separation**: worker routes are `404` on the operator port and operator routes `404` on the worker port,
   including encoded and dot-segment spellings; the operator token is `401` on the worker port and a worker
   credential `401` on the operator port; with the worker API disabled no second port is opened.
2. **Credentials**: the token is returned once and never listed; only the digest is stored (SQL check); unknown name,
   wrong secret, revoked, expired and malformed tokens all give the same `401` body; revocation is effective within
   5 s on a second application context sharing the database; the bootstrap upsert is idempotent; two credentials
   overlap during rotation; rejected requests are logged without the token.
3. **Sessions**: registration and its response values; `HANDLERS_MISSING` lists the missing names (with
   `flowyard.handlers.additional` set); the worker id is `<credential>:<instance>` whatever the body says; a Java
   worker id with `:` fails startup; `WORKER_ID_IN_USE` while live, takeover after expiry, `SESSION_REPLACED` for the
   old session; the same incarnation gets the same session; `PROTOCOL_VERSION`; `maxSessions`.
4. **Claim parity**: on one database state, `ClaimStrategy` called directly and the worker API claim return the same
   rows in the same order for fair, second fair, backstop and plain mode; every `ClaimedTask` field is in the
   response; `input` and `params` with `9007199254740993` and `0.1000000000000000055` come back byte-equal to the
   jsonb text; `max` capped by concurrency, batch and `maxLeases` (`capped`); `CLAIM_IN_PROGRESS`.
5. **Long poll**: returns empty at `waitMillis`; with the event stream on, a waiting claim returns within 200 ms of
   a run's creation; one ready task wakes one waiter of ten; `max-waiters` gives an immediate empty answer with
   `retryAfterMillis`; shutdown returns waiting claims at once; no database connection is held while waiting
   (pool metrics).
6. **Lost replies**: a client that disconnects during the response leaves no task `RUNNING` (released, attempt taken
   back); `reconcile` with `held` releases exactly the session's unheld leases and nothing of another worker id.
7. **Heartbeat**: renewal moves `lease_until`; `lost` after reclaim and for another session's lease (binding);
   `cancelled`; `timeout` past `started_at + timeout_ms` records `ATTEMPT_TIMEOUT` through the retry policy; a
   duplicated lease in one batch; the start line and the history entries match a Java worker's.
8. **Complete**: promotion and run finish as in `CompletionLockingIT`'s basic cases; replay with the same output;
   `OUTCOME_CONFLICT` with a different one, nothing changed; `lease_lost` with a stale token; `cancelled`; a fan-out
   source materialises its children once, an invalid list fails with the Java message; U+0000 fails with the Java
   message; exact numbers stored; `413` above the limit; a database outage gives `released` with `release_count`
   and delay as the Java path; `logs` written before the outcome and fenced.
9. **Fail**: both kinds; `LEASE_EXPIRED` refused; backoff within the task's bounds; last attempt gives `DEAD`, dead
   letter, `UPSTREAM_FAILED` descendants and run `FAILED`; error cleaned and truncated; a repeat is `lease_lost`.
10. **Release**: attempt taken back, `release_count + 1`; the fourth release is a counted failure; a counted attempt
    resets the count; reasons validated.
11. **Logs**: fenced by token and attempt; all-or-nothing batch; line and character limits; levels.
12. **Fan-in**: equals `TaskStore.loadFanIn` for a full and a truncated fan-in; fenced.
13. **Limits**: `429` with `Retry-After` per credential and per replica; `413` before parsing (no allocation of the
    body); duplicate and unknown members `400`; with the worker API's pool saturated by long transactions,
    operator `GET /runs` and the leader's reaper pass still complete within their usual time.
14. **Contract**: every request and response of tests 1 to 13 validates against `schema/worker-api.openapi.json`;
    the routes and the document's operations are equal.
15. **Chaos**: a kill of a remote worker is delivered once as `halt` to its incarnation only, on keepalive and on
    heartbeat; remote workers appear in `GET /chaos`.
16. **Registry**: the Java worker's row; `GET /workers`; pruning after an hour; `flowyard_workers`.

Shared code and Java worker:

17. The Java worker's existing tests pass unchanged after the move (no expectation edited); `FairClaimIT`'s text
    checks pass; the Java worker writes the same task log lines and outcomes as before.
18. **Pinned Java behaviour**: `echo` of `0.1000000000000000055` and of `9007199254740993` as stored today (expected:
    the first rounded to `0.1`, the second exact), recorded before any change.

Go (`worker-go`):

19. **Unit**: configuration validation and defaults; the credential never appears in logs or errors; the TLS and
    insecure-URL rules (loopback literals allowed, a name resolving to loopback not); no redirect followed on the
    worker API; supervisor with a fake clock (give-up after `lease - heartbeat` without renewal, timeout,
    cancellation on each heartbeat result, a handler ignoring its context keeps the slot and is logged); release on
    `stale_claim`; reconcile after a claim error; shutdown order and exit codes; log flush order.
20. **Vectors**: every `conformance/handlers` and `destination-policy.json` case passes (the Java side runs in
    `backend`); a DNS rebinding case (public address for the check, private for the connection) is refused at dial.
21. **Telemetry**: metric names, labels and bucket boundaries equal the golden list taken from the Java worker's
    exposition; the task span's parent is the claim response's `traceParent`.

Conformance (`conformance`):

22. Scenarios C1 to C13 with the Java, Go and mixed fleets; the oracle comparison.
23. C14, fairness parity.

Smoke:

24. The `polyglot` profile: every smoke workflow completes on Go workers only, then with both kinds.

## Acceptance gates

A1 to A9 run in CI on every pull request; A10 and A11 are manual and recorded in the pull request. M8 is done when
all pass on the merge commit.

| # | Gate | Where |
|---|---|---|
| A1 | Port separation, credentials and sessions behave as specified | `backend`: tests 1 to 3 |
| A2 | The worker API's claim returns exactly what `ClaimStrategy` returns, numbers exact | `backend`: test 4 |
| A3 | Every task call is fenced, bound to its worker id, idempotent as tabled, and records outcomes through the shared code | `backend`: tests 6 to 12 |
| A4 | Limits and the bulkhead hold | `backend`: tests 5, 13 |
| A5 | Every request and response validates against the committed OpenAPI document; routes and document agree | `backend`: test 14 |
| A6 | The Java worker's tests pass unchanged after the move | `backend`: test 17 |
| A7 | Go: format, vet, race tests, vulnerability check, direct dependencies on the allowlist, vectors equal to Java's | `worker-go`: tests 19 to 21 |
| A8 | Every scenario gives the Java fleet's end state on the Go and mixed fleets | `conformance`: tests 22, 23 |
| A9 | The compose profile runs the examples on Go only and mixed | `smoke`: test 24 |
| A10 | Manual: B1 to B4 pass, report attached | `scripts/bench.sh` gate mode |
| A11 | Manual: no SQL text in `ExecutionSql` or a migration before V17 changed; no test expectation of the Java worker changed except test 18's pinning | review of the diff |

## Invariants kept

- ADR 0001 to 0011: no change to `task_instance`, its indexes, the claim statements and functions, completion
  locking, events, history, triggers, scheduling or the definition format. The worker API calls the same code with
  the same SQL; its own statements are new and touch only the rows a fenced call names, the credential and the
  registry tables.
- History records a remote worker's transitions exactly like a Java worker's: worker API transactions leave
  `flowyard.history_cause` unset, as worker transactions do.
- The reaper, the sweep and the dead-letter requeue are unchanged and treat remote leases like any other.
- The operator API's authentication is unchanged; one route group (worker credentials) and one read route
  (`GET /workers`) are added behind the operator token.

## Decisions on open questions

| # | Question | Decision |
|---|---|---|
| D1 | Where does the worker API live? | In `api`, on a second connector with its own authentication and database pool; every replica serves it. |
| D2 | HTTP and JSON or gRPC? | HTTP/1.1 and JSON with an OpenAPI 3.1 document as the contract; exact JSON numbers and debuggability decide. |
| D3 | Who executes the protocol? | The shared Java code, moved to `common`; no re-implementation of claim, completion or retry rules in the API or in Go. |
| D4 | How is a claim made safe without idempotency keys? | The Java worker's reconciliation (`held`), plus a server-side release when the response cannot be written. |
| D5 | Long poll or poll? | Long poll up to 20 s, woken by the outbox reader, bounded waiters, no connection held while waiting. |
| D6 | Per-task or batched heartbeats? | Batched per worker, per-lease results. |
| D7 | Who enforces the attempt timeout for remote workers? | The server, at the heartbeat, through the retry policy; the worker enforces it too. |
| D8 | How are tokens bound to workers? | A binding check of token and worker id before the shared statements; the worker id is derived from the credential. |
| D9 | Releases without an attempt? | Allowed, but counted in `release_count`; the fourth since the last counted attempt is a failure. |
| D10 | Credentials | Database-stored digests, operator routes, rotation by overlap, revocation within 5 s, bootstrap from the environment for compose and CI. |
| D11 | Scopes | Worker API only; per-credential lease, session and rate limits; tenant or handler scopes deferred with routing. |
| D12 | TLS | Terminated by a proxy; the Go worker requires `https` except to loopback or with an explicit opt-in; mutual TLS at the proxy. |
| D13 | Go or Rust? | Go. |
| D14 | Which handlers? | All five built-ins with Java semantics, pinned by shared vectors. |
| D15 | Mixed fleets | Every claiming worker covers the API's handler set, checked at registration; routing by pool deferred. |
| D16 | Number exactness | Exact on the remote path; Java's `double` reading pinned, compared as doubles in the oracle; changing the Java worker is a follow-up. |
| D17 | Lease length for remote workers | The server's, sent in the session; not configurable on the worker. |
| D18 | Worker identity | `<credential>:<instance>`, unique per live incarnation, enforced at registration; Java ids may not contain `:`. |
| D19 | Workers view | `worker_instance` written by both kinds; `GET /workers`; UI after its artboard. |
| D20 | Benchmark | Gates B1 to B4; the remote path may cost up to 20 % of `echo` throughput, the Java path nothing. |

## Consequences

- Workers can be written in any language that speaks HTTP and JSON, run outside the database's network, and hold
  no database credentials. The Go worker shows the protocol fits in a small program.
- The trust model improves for remote workers: a leaked worker credential exposes the tasks it can claim, not the
  database. Java workers keep their database access and their speed.
- Two guarantees the Java worker enforced on itself move to the server for remote workers (timeout, release bound).
  The Java worker keeps enforcing them itself; the server-side versions apply to remote workers only.
- The API carries more load: the worker API's requests, a second pool of 16 connections per replica, waiting
  claims. Deployments that do not enable it pay nothing beyond the code.
- A second language in the repository with its own toolchain, CI job and dependency updates, and a handler
  specification (`http.call` above all) that must now be kept equal in two implementations, held by shared vectors.
- Mixed fleets keep the invariant that any worker can run any task; custom handlers in other languages wait for
  routing.

## Alternatives considered

- **A separate worker gateway service**: isolates the worker API from operator traffic completely, and could scale
  on its own. Rejected for M8: a fifth deployable with its own HA, database roles, pool sizing and release cycle; the
  second connector and pool give the isolation that matters (network exposure, authentication, connections), and the
  code is ready to move into a service if that is ever needed, since it depends only on `common`.
- **gRPC with server streaming** (push of claimed tasks, bidirectional heartbeats): lower latency and a typed
  contract. Rejected: arbitrary JSON values become strings or `Struct` (doubles), the API gains a second server stack
  and HTTP/2 configuration, proxies and load balancers need gRPC support, and `curl` stops being a debugging tool.
  The long poll gets most of the latency benefit.
- **The polyglot worker connects to PostgreSQL** and runs the same SQL (from a shared file): no API hop, so no
  throughput cost. Rejected: it gives a second-language program the database credentials (the trust problem stays),
  re-implements `AttemptFailures`, the fan-out planner, the completion locking order and the fair claim sequence in
  Go, where they would drift from Java; and "the protocol" would be SQL, which is not language-neutral in any useful
  sense.
- **A subset of handlers with a handler-filtered claim**: a remote worker runs only what it implements. Rejected for
  M8: the Java claim would have to filter too (it takes every task today), and a handler filter inside the fair walk
  either scans past non-matching rows of every lane or needs a new leading index column; that is the routing change,
  sized and gated on its own.
- **Rust**: stronger guarantees and no garbage collector; heavier dependency tree and CI build for the same small
  program, and a less direct mapping of the Java worker's interrupt model. The conformance suite would accept a Rust
  worker later without changes.
- **Push dispatch** (the API selects and pushes tasks to connected workers over SSE or WebSocket): needs the API to
  know each worker's free slots and to resolve lost pushes; the claim with reconciliation already solves that.
- **Claim idempotency keys** (store each claim's result under a client key, replay it on retry): a new table written
  on every claim, for a case the reconciliation already handles without one.
- **JWT or OAuth client credentials**: issuers, signing keys and clock-bound expiry for a single relying party that
  can look a credential up in its own database. Static bearer credentials with digests, expiry and revocation are
  simpler and revocable immediately.
- **Reusing the operator token for workers**: one secret for two very different powers; a worker host compromise
  would hand out cancel, requeue and definition rights.
- **Server-chosen worker ids** (every process a random id): simpler uniqueness, but ids would change on every
  restart and the Workers view and metrics would churn; `<credential>:<instance>` with incarnations gives stable ids
  and uniqueness.

## Deferred from M8

| Item | Why it can wait |
|---|---|
| Routing by worker pool (custom handlers in other languages) | Changes the fair claim and its index; sketched under [Mixed fleets](#mixed-fleets). |
| Tenant- or handler-scoped credentials | Needs the claim to filter (routing). |
| A Java worker over the worker API | The Java worker keeps its direct path; the conformance suite already compares both paths. |
| A public Go package for writing custom handlers | Custom handlers need routing first; the registry stays internal. |
| Mutual TLS in the API | The proxy can do it. |
| Revoke-and-release of a credential's leases | Releasing could run a still-running handler twice; the reaper path is safe. |
| Idempotent log batches (sequence numbers) | Log lines are best effort today too. |
| Recognising a repeated `fail` | Would need to keep the old token; `lease_lost` already tells the worker to stop. |
| Exact decimals in the Java worker | A change of Java worker behaviour with its own pinning; follow-up. |
| A credentials UI | Operator routes and docs suffice for M8. |
| A Rust worker | The suite admits one later. |

## Open points to check at implementation

- How to bind routes to connectors in Spring Boot 3.5 with Tomcat (`WebServerFactoryCustomizer` adding a connector,
  then the local port of the request in `PortRouteFilter`), and that actuator and error pages behave on the second
  port (`/error` must not leak operator routes).
- That `EventHub.addListener` (or the outbox reader directly) sees every `task.state_changed` to `READY`,
  `run.state_changed` of a new run and `run.graph_extended` early enough to wake waiters, and its cost per batch.
- Micrometer's default bucket boundaries for the worker's timers in the version in use, for the Go golden list.
- Whether the Java worker's Jackson configuration reads floats as `double` (test 18 records it).
- That `started_at` is reset on every claim (V4's trigger sets it on every transition to `RUNNING`) and is the
  right base for the server-side deadline after a release and reclaim.
- The cost of the binding check and the batched start-line insert on the claim's latency (B3).
- Whether Go's dialer `Control` hook runs for every address tried by Happy Eyeballs, so a name with a public and a
  private address cannot slip through on the second address.
- `govulncheck`'s network access on the CI runner (vulnerability database download).
- nginx `proxy_read_timeout` and similar settings for deployments that put the worker port behind a proxy: above
  `max-claim-wait` plus a margin; documented.
- The second Hikari pool's interaction with `IsolationGuard` and with ADR 0009's history session settings.

## Deviations

Where the implementation differs from the text above, and why.

| # | Where | Deviation | Reason |
|---|---|---|---|
