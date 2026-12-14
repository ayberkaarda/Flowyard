# ADR 0012: Polyglot worker (an HTTP worker API and a Go worker)

Status: Accepted (revised after one review and a verification round; see [Review findings](#review-findings)).
Implemented; the B1 and B3 reports and the second B2 run are recorded with the final pull request. See
[Deviations](#deviations).

## Context

Optional module M8: "a Rust or Go worker speaking the same claim/heartbeat protocol over a small HTTP/gRPC worker
API, proving the protocol is language-neutral."

The module has to prove two things: a worker in another language runs the same protocol through a small, documented
API, and such a worker cannot corrupt state or keep a task beyond what its lease allows. Everything in this ADR serves
one of the two; the rest is [deferred](#deferred-from-m8).

Today there is one kind of worker, the Java `worker` service, and it speaks to PostgreSQL directly. The protocol it
runs is spread over a few classes and the SQL in `common`:

| Step | Where | What it does |
|---|---|---|
| Claim | `ClaimLoop`, `TaskStore.claimFair/claimLane/claim`, `ExecutionSql.CLAIM*`, the functions `flowyard_claim_fair` and `flowyard_claim_lane` (V16) | Claims as many `READY` tasks as there are free slots in one statement, by weighted fair share between tenants (ADR 0010); a short fair claim is followed by a second fair claim and then a plain backstop when the tail was full; a single open lane switches to the one-lane claim for `claim-recheck`; `startKey` rotates the walk. Each claim sets `RUNNING`, `worker_id`, a fresh `lease_token` (`gen_random_uuid()`), `lease_until = now() + lease` and `attempt + 1`. An empty claim waits `poll-interval` (200 ms) doubling to `max-poll-interval` (2 s). |
| Lost claim reply | `ClaimLoop.releaseUnknownClaims`, `RELEASE_UNKNOWN_CLAIMS` | A claim call that failed may have committed; before claiming again the worker hands back every task leased to its id that it is not running, taking the attempt back. The statement needs no lease token. |
| Heartbeat | `TaskRunner.supervise`, `RENEW_LEASE` | Every `heartbeat-interval` (10 s) `lease_until = now() + lease`, fenced by `id AND lease_token AND state = 'RUNNING'`. Zero rows: the lease is lost or the run was cancelled; the handler is interrupted. No successful renewal for `lease - heartbeat-interval`, judged on the worker's monotonic clock from the start of the last successful renewal call (or from the moment the claim was sent): the worker gives the task up before the lease can expire. |
| Attempt timeout | `TaskRunner.supervise` | Enforced by the worker only, from the moment the claim was sent: the handler is interrupted and the attempt fails with `ATTEMPT_TIMEOUT`. The reaper does not look at `timeout_ms`. |
| Success | `TaskRunner.recordSuccess`, `TaskStore.succeed`, ADR 0004 and 0006 | Output checked for U+0000, fan-out children planned before the transaction (`FanOutPlanner`), then one transaction: `LOCK_RUN` only for a fan-out source, `LOCK_COMPLETION`, fenced `COMPLETE_SUCCEEDED(_FAN_OUT)`, materialisation, `PROMOTE_CHILDREN`; after the commit `FINISH_RUN_IF_SUCCEEDED`. An output the database rejects is a failed attempt; a database outage hands the task back (`RELEASE_UNRECORDED`: attempt taken back, `release_count + 1`, a delay of 500 ms, 1 s, 2 s, ...) up to `MAX_UNRECORDED_RELEASES` (3) times, then counts as a failure. |
| Failure | `AttemptFailures.record`, `SCHEDULE_RETRY`, `MARK_DEAD`, dead letter | One retry policy for handler errors, timeouts and expired leases: backoff with full jitter from the task's own settings, or `DEAD`, a dead letter, `UPSTREAM_FAILED` descendants and a `FAILED` run on the last attempt. `SCHEDULE_RETRY` clears `lease_token` and `worker_id` and resets `release_count`; `MARK_DEAD` clears `lease_token` and keeps `worker_id`; `COMPLETE_SUCCEEDED` keeps both. |
| Release | `RELEASE`, `RELEASE_COUNTED` | Shutdown, a claim too old to start, a fan-in that could not be loaded: back to `READY` with the attempt taken back (`RELEASE`, unbounded), or kept when the attempt did fail but its failure could not be stored (`RELEASE_COUNTED`). |
| Cancellation | `RunCancellation.CANCEL_TASKS` | Sets `CANCELLED` and clears `lease_token` (keeps `worker_id`): the worker learns it at its next heartbeat or outcome write, and `TaskStore.isCancelled` tells a cancellation from a lost lease. |
| Task log | `INSERT_LOG` | Fenced by `lease_token` and `attempt`, not by state; best effort; "attempt N started on worker X" is written asynchronously at the start, "attempt N succeeded" after the commit (the token survives the success). |
| Fan-in | `TaskStore.loadFanIn` | A join's children outputs, summed in the database first and loaded only within `maxBytes`, built as a Jackson tree with a default `ObjectMapper`. |
| Reaper | `LeaseReaper` (leader-only, ADR 0007) | Expired leases are failed attempts (`LEASE_EXPIRED`) under the same policy. Lease expiry is decided by the reaper on the database clock; worker writes check the token, never `lease_until`. |
| Events, history | Triggers of V9 and V14 | Every state change writes its outbox row and history entry in the same transaction, whoever made it. Worker transactions leave `flowyard.history_cause` unset. |
| Telemetry | `WorkerTelemetry` | Claim and completion durations, claimed tasks, heartbeats by result, busy slots, queue wait, task duration by handler and outcome; a span per attempt under the run's `trace_parent`. |

Reading these paths found four facts that shape the decision:

1. **The claim does not look at the handler.** Every worker claims every `READY` task; a task whose handler is not
   registered on the worker that claimed it fails the attempt (`HANDLER_ERROR`, "no handler 'x' is registered on
   worker y"), and three such claims dead-letter it. A fleet is correct today only because every worker runs the
   same handler set and the API accepts no other (`flowyard.handlers.known` replaces the built-in set,
   `additional` extends it). A worker that runs a subset of the handlers would destroy the tasks it cannot run.
2. **The worker is trusted with the database.** It holds the runtime role's credentials (`flowyard_app`), so it can
   change any row; fencing protects against *late* writers, not against *hostile* ones. A remote worker in another
   language, possibly on another network, should get less: the right to act on the tasks it holds.
3. **Some guarantees are enforced only by the Java worker itself**: the attempt timeout, the bound on releases
   (shutdown releases have none), the U+0000 check on outputs, the lease length (its own `lease-duration`), task log
   volume. A remote worker cannot be relied on for any of them.
4. **Floating-point numbers are read as `double`** on three Java paths: the worker's handler input (the Spring Boot
   mapper, no override in the worker's configuration; to be pinned by test 18), `loadFanIn` and `FanOutPlanner`
   (default `ObjectMapper`s). Integers are exact. The remote path must not claim more exactness than these paths
   have where it reuses them.

What must be kept:

- **ADR 0001 to 0011**: the claim statement and its fair order, the fenced writes, completion without the run lock,
  the outbox, history, the leader-only reaper and sweep. The Java worker's hot path may not get slower.
- **One meaning for every outcome**: a failure, a retry, a release, a dead letter means the same whichever worker
  kind caused it, because the same code records it.
- **The security posture**: fail closed, every route authenticated, bodies bounded before parsing, nothing that
  parses untrusted input may allocate or wait without bound, secrets never logged.

## Decision

1. **A worker API in the `api` service, on its own connector.** A route group `/worker/v1` served by a second HTTP
   connector (`flowyard.worker-api.port`, default `8082`, bound to `flowyard.worker-api.address`, default
   `127.0.0.1`), off by default (`flowyard.worker-api.enabled=false`), with its own authentication filter, its own
   small database pool and no route of the operator API. Every API replica serves it; no route needs the leader.
2. **HTTP/1.1 and JSON, described by an OpenAPI 3.1 document** committed as `schema/worker-api.openapi.json`, the
   source of truth of the wire contract. No gRPC, no long poll: a claim returns at once.
3. **The API executes the protocol with the Java worker's own code.** `ClaimStrategy` (the claim sequence of
   `ClaimLoop`) and `OutcomeRecorder` (the outcome rules of `TaskRunner`) are extracted **inside `worker`, in the
   package `dev.flowyard.worker.exec`**, without moving any file and without changing the fair-claim SQL or any
   Java test. The `api` module depends on a plain library jar of `:worker` and uses only that package. The
   extraction ships as its own pull request, gated by the full existing benchmark gate suite against `main`.
4. **The server decides everything that protects state**: the lease length, the heartbeat interval, the attempt
   timeout (enforced at heartbeats and at `complete`), the retry policy, the release bound (`RELEASE_UNRECORDED`
   with its growing delay and its limit of 3), output validation, the fan-out plan, the task log budget. A remote
   worker reports what happened; it never chooses a delay, an attempt number or a state.
5. **Every task call is fenced twice**: by `lease_token` in the shared statements, and by a binding read that the
   token was issued to the calling session's worker id. **Every session is bound to the credential that created
   it**: a session id presented with another credential does not exist. Session ids travel only in a header, never
   in a URL path. Every call is safe to repeat (see [Idempotency](#idempotency)).
6. **Dedicated worker credentials**, stored as digests, created, listed and revoked through operator routes, valid
   on the worker port only, with a bootstrap credential for compose and CI that never overwrites the stored row. The
   API checks them against an in-memory snapshot refreshed every 5 s and throttles failed checks only, never a valid
   token. Worker authentication is enforced whatever `flowyard.security.allow-anonymous` says.
7. **The polyglot worker is written in Go** (`worker-go/`) and implements `echo`, `sleep`, `fail.randomly` and
   `collect` with the Java semantics. A remote worker must cover the API's whole handler set at registration; the
   `polyglot` compose profile and the conformance suite set `FLOWYARD_HANDLERS_KNOWN=echo,sleep,fail.randomly,collect`
   on the API, so a mixed fleet keeps today's invariant "any worker can run any task". `http.call` in Go is
   deferred, and with it the port of its destination policy.
8. **A protocol conformance suite**: scenarios with declared expected end states, run with a short lease against a
   Go-only and a mixed fleet on every pull request (a Java-only fleet optionally), plus language-neutral handler
   vectors run by both languages.
9. **Observability**: the Go worker exports the Java worker's metric names and labels for claims, heartbeats, busy
   slots, task duration and completion time (buckets copied); both kinds gain a `worker_kind` label; the API exports
   worker API request and rejection metrics. Tracing in Go and trace continuation through the API are deferred.
10. **Compose profile `polyglot`, a `worker-go` CI job, a `conformance` CI job, a changed smoke job**, one hard
    performance gate (the existing suite against `main`) and one report-only measurement of the remote path.

Terms: a **remote worker** is any client of the worker API; the **Java worker** keeps its direct database
connection. A **session** is one remote worker process registered with the API. A **task call** is any call that
names a task and its lease token (fan-in, logs, complete, fail, release; heartbeats name several).

## Where the worker API lives

A route group in the existing `api` service, served on a separate connector:

- **The protocol code is already there or one dependency away.** The API runs `common` (the reaper, the sweep,
  `AttemptFailures`, `DeadLetters`) and is highly available (ADR 0007). A separate gateway service would be a
  fifth deployable with its own database roles, pool sizing and HA story, for no gain in correctness.
- **Filters and ports.** Spring Boot gets a second Tomcat connector (`WebServerFactoryCustomizer`), with the
  virtual-thread executor set explicitly on it (the protocol-handler customizers of Spring Boot target the main
  connector only), and the main connector's `server.tomcat.*` limits copied to it (max swallow size, max HTTP
  request header size, connection timeout, max connections). Filters, with explicit orders (today's
  `ApiTokenFilter` moves from `HIGHEST_PRECEDENCE` to `HIGHEST_PRECEDENCE + 10`):
  1. `PortRouteFilter` (`HIGHEST_PRECEDENCE`): any `/worker/v1` path on the operator port, and any other path on the
     worker port (including `/error` and `/actuator/**`), is answered `404` before anything else runs;
  2. `ApiTokenFilter` (`HIGHEST_PRECEDENCE + 10`) skips requests that arrived on the worker port;
  3. `WorkerAuthFilter` (`HIGHEST_PRECEDENCE + 20`) runs only on the worker port: the credential check, then the
     failure throttle (see [Credentials](#credentials)).
  `WorkerAuthFilter` is registered whenever the worker API is enabled, independently of
  `flowyard.security.allow-anonymous`: a development setting for the operator API never opens the worker port.
  Rules for the error path: the worker filters and the worker API's exception handler write their own
  `problem+json` responses and never call `sendError`; `PortRouteFilter` is registered for the `REQUEST` and `ERROR`
  dispatcher types, so an error raised by Tomcat itself on the worker port is still answered `404`/problem and never
  rendered by `/error`.
- **A separate database pool** (`flowyard.worker-api.db-pool-size`, default 8, `connection-timeout` 2 s) is a
  bulkhead: remote workers saturating it cannot starve operator routes, the event reader or the leader's loops,
  which keep the existing pool. A connection that cannot be had in 2 s is `503 UNAVAILABLE` with `Retry-After`,
  not a request queued for the default 30 s. The pool is **not a `DataSource` bean**: a holder bean
  (`WorkerApiDatabase`) owns its `HikariDataSource`, `JdbcClient` and `TransactionTemplate`. A second `DataSource`
  bean would switch off Spring Boot's pooled datasource auto-configuration (`@ConditionalOnMissingBean`) and with
  it `JdbcConnectionDetails`, which four API beans inject (the outbox reader, history, leader election, the database
  staller); the holder leaves the operator pool exactly as Boot builds it today, with no `@Primary`. Test 1 confirms
  against Spring Boot 3.5 that the auto-configured `DataSource` and `JdbcConnectionDetails` are unchanged with the
  worker API on. `IsolationGuard` checks the holder's `JdbcClient` at startup like the main pool (READ COMMITTED is
  required by ADR 0004). Each replica uses 8 more connections with the worker API on.
- **No leader.** Every statement is row-local and fenced; any replica serves any call. The reaper and the sweep stay
  leader-only and treat remote leases like any other.
- **Shutdown**: the worker connector stops accepting requests; in-flight calls finish (graceful shutdown). Claims
  return at once, so there is nothing parked to drain.

## Wire format

HTTP/1.1, `application/json` request and response bodies, `application/problem+json` errors (the API's existing
problem shape). The decisive reasons against gRPC are in [Alternatives](#alternatives-considered): task values are
arbitrary JSON, which gRPC carries as strings or as `google.protobuf.Struct` with double numbers, and a JSON contract
can be exercised with `curl` and validated by any language's JSON Schema tooling.

Rules of the contract:

- **Strict requests**: unknown members, duplicate member names and scalar coercion are `400` (the strict reader
  configuration of `DefinitionReader`, ADR 0011), except inside `output` and log messages, which are data.
- **Numbers, exactly as far as the shared code keeps them.** `input` and `params` are written into the claim
  response as the jsonb text the claim returned (`t.input::text`, `r.params::text`), so a remote handler sees every
  literal exactly. `output` is read with a streaming parser that keeps decimals as `BigDecimal` and integers as
  `BigInteger` (and checks for U+0000 on the way, without building a tree), and is stored through
  `CAST(:output AS jsonb)`, so a plain success stores the literal exactly. Two paths reuse Java code that reads
  floats as `double`, on both kinds of worker alike: a join's `fanIn` (`loadFanIn`) and the inputs of fan-out
  children planned from an output (`FanOutPlanner`). Exact decimals there are part of the deferred exactness
  follow-up for the Java worker.
- **No wall-clock timestamps.** Every time in the protocol is a duration in milliseconds measured on the server just
  before the response is written (`leaseRemainingMillis`, `timeoutRemainingMillis`, `retryInMillis`), so clock skew
  between the worker and the database cannot matter. The database clock stays the only clock for lease decisions
  (ADR 0002).
- **No secrets in URLs.** Lease tokens and session ids travel in bodies and headers only; the only path parameter is
  a task id.
- **Versioning**: the path carries the major version; the session response lists `features` (`log-seq`); v1
  changes are additive in responses only. Clients ignore unknown response members; the server refuses unknown
  request members, so a newer worker sends a new member only when the session advertised its feature.

## Endpoints

All under `/worker/v1`, all `POST`, all authenticated with `Authorization: Bearer <worker credential>`. Every call
except registration carries `Flowyard-Session: <session id>`.

| Endpoint | Purpose |
|---|---|
| `POST /sessions` | Register a worker process; returns the session, its worker id and the server's timing and limits. |
| `POST /sessions/end` | End the session on shutdown. |
| `POST /claims` | Claim up to `max` tasks now (possibly none); reconcile after a lost reply. |
| `POST /heartbeats` | Renew the leases of every task the worker holds in one call; also keeps the session alive. |
| `POST /tasks/{taskId}/fan-in` | Read a join's fan-in (fenced). |
| `POST /tasks/{taskId}/logs` | Append task log lines (fenced, budgeted). |
| `POST /tasks/{taskId}/complete` | Record a success (fenced). |
| `POST /tasks/{taskId}/fail` | Record a failed attempt (fenced). |
| `POST /tasks/{taskId}/release` | Hand a task back without an outcome (fenced, bounded). |

Task-level results (`lease_lost`, `cancelled`, `retry_scheduled`, ...) are `200` with a `result` member: a repeated
call gets the same kind of answer as the first. HTTP errors are reserved for the protocol itself:

| Status | `code` | When |
|---|---|---|
| `400` | `INVALID_REQUEST` | Malformed JSON, unknown or duplicate members, a value out of range, an unknown `kind` or `reason`. |
| `401` | `UNAUTHORIZED` | Missing, malformed, unknown, revoked or expired credential (one body for all, `WWW-Authenticate: Bearer`). |
| `404` | `SESSION_UNKNOWN` | No session with this id *for the authenticated credential*, or it ended (the worker registers again). |
| `409` | `SESSION_REPLACED` | A claim from a session another process took over (the worker must stop claiming and exit). |
| `409` | `WORKER_ID_IN_USE` | Registration for an instance whose live session has another incarnation. |
| `409` | `HANDLERS_MISSING` | Registration from a worker that does not cover the API's handler set; the detail lists the missing names. |
| `409` | `OUTCOME_CONFLICT` | A repeated `complete` with an output that differs from the one already recorded. |
| `413` | `TOO_LARGE` | Body over the endpoint's limit, refused before parsing. |
| `426` | `PROTOCOL_VERSION` | Registration with a `protocol` the server does not speak. |
| `429` | `RATE_LIMITED` | Over a per-credential rate, or failed authentications beyond the delayed-response cap; `Retry-After` and `retryAfterMillis`. |
| `503` | `UNAVAILABLE` | No database connection within 2 s, the database failed, or the API is shutting down; `Retry-After`. |

### Sessions

`POST /sessions`:

```json
{"protocol": 1, "instance": "go-1", "incarnation": "6f1c...", "kind": "go", "version": "0.12.0",
 "handlers": ["collect", "echo", "fail.randomly", "sleep"], "concurrency": 8}
```

- **Worker id**: `<credential name>:<instance>`. `instance` is `[A-Za-z0-9._-]{1,100}`; the credential name comes
  from the authenticated credential, never from the body. A remote worker therefore cannot take a Java worker's id
  (the Java worker refuses ids containing `:` at startup, a new check) or another credential's ids. `kind` is
  `[a-z0-9-]{1,20}` and `version` at most 40 printable ASCII characters; both are labels, not trusted.
- **Handler set**: `handlers` must contain every handler the API accepts (the effective `HandlerProperties` set);
  otherwise `409 HANDLERS_MISSING`. Extra names are allowed and recorded. See [Mixed fleets](#mixed-fleets).
- **Credential binding**: every later lookup of a session is
  `WHERE session_id = :sid AND credential = :authenticated`. A session id is a random UUID, but even a session id
  read from a log is worthless with another credential: it answers `404 SESSION_UNKNOWN`.
- **Uniqueness**: `incarnation` is a random UUID the process draws at start. A registration for a worker id whose
  session is live (a heartbeat within `session-expiry`, `3 x heartbeatMillis`) with another incarnation is
  `409 WORKER_ID_IN_USE`; after expiry the new registration takes over and the old session is marked replaced. The
  same incarnation registering again (a lost reply) gets the same session back. This is stronger than the Java
  worker's warning, because two processes under one id could hand back each other's tasks through reconciliation.
  A worker that crashed and restarts under the same id gets `WORKER_ID_IN_USE` until its dead session expires (up to
  30 s): it retries registration with backoff (1 s doubling to 5 s) instead of exiting, and the **first claim of
  every new session reconciles** (`reconcile: true`, `held: []`), which hands back the dead incarnation's leases
  (as a release, deviation 26) instead of leaving them to count against the session's cap until the reaper finds them.
- **Response** (`201`): `sessionId`, `workerId`, `leaseMillis` (30,000), `heartbeatMillis` (10,000),
  `pollMillis` (200, `flowyard.worker-api.poll-interval`), `maxPollMillis` (2,000,
  `flowyard.worker-api.max-poll-interval`), `maxClaimBatch` (32), `maxOutputBytes`, `maxLogLinesPerCall`,
  `maxLogMessageChars`, `features` (`log-seq`, deviation 27). The worker must use these values; it has no lease setting of its own.
- `concurrency` (1 to `maxClaimBatch`) is the session's live-lease cap (see [Claim](#claim)).
- **Replaced and ended sessions** still resolve for *task calls* of the same credential (their rows are kept until
  one hour after their last heartbeat), because the worker id does not change across incarnations and the lease
  tokens they hold are bound to it: an in-flight success of a process that was replaced is still recorded, not lost
  to the reaper. Claims and reconciliation require the current, live session.

`POST /sessions/end` (session in the header) marks the session ended; the worker releases its tasks first. There is
no separate keepalive: the heartbeat, sent every `heartbeatMillis` even with no lease held, keeps the session live.

### Claim

`POST /claims`:

```json
{"max": 8, "reconcile": false, "held": []}
```

- **The claim is the Java worker's claim.** The API keeps one `ClaimStrategy` state per worker id on the replica
  (the fair `startKey`, plain mode and its lane, `plainUntil`) and runs exactly `ClaimLoop`'s sequence: the fair
  function, a second fair claim when short and the tail was full, then the plain backstop; the one-lane claim while
  a single lane is open. Claims of one worker id on one replica are serialised by that state's `ReentrantLock` (not
  `synchronized`: the lock is held across JDBC calls, and a monitor would pin the virtual thread on JDK 21). The
  state lives in a bounded map (10,000 worker ids, least recently used evicted). The settings are `ClaimLoop`'s
  defaults (`fair`, slack 16, 32 tenants, recheck 100 ms); `flowyard.worker-api.claim-*` exist only to mirror a
  deployment that changed its Java workers' settings, and the API logs at startup when they differ from the
  defaults, since one fleet should have one fair order.
- **It returns at once**, with zero or more tasks. The worker backs off on empty claims with `pollMillis` doubling to
  `maxPollMillis`, the Java worker's idle backoff.
- **Lease caps.** `max` is cut to the smallest of: `maxClaimBatch`; the session's `concurrency` minus its live
  leases; the credential's `maxLeases` minus its live leases. Both counts come from one statement that reads the
  `RUNNING` rows through the existing partial index `ix_task_instance_lease` (`WHERE state = 'RUNNING'`) and filters
  them by `worker_id` (equality for the session, prefix `<credential>:` for the credential). There is no index on
  `worker_id`; the cost is proportional to the number of running tasks (hundreds), which is why no index is added. A
  capped claim says so (`capped: true`).
- **Response**: `{"tasks": [...], "claimMillis": [3, 2], "tailRows": 0, "fallback": false, "capped": false}`.
  `claimMillis` has one entry per statement the sequence ran (the Java worker records one sample per sub-claim);
  `tailRows` and `fallback` are what the Java worker counts in `flowyard_claim_tail_rows_total` and
  `flowyard_claim_fallbacks_total`. Each task:

  ```json
  {"taskId": "...", "runId": "...", "taskKey": "resize[3]", "handler": "sleep", "attempt": 1, "maxAttempts": 3,
   "leaseToken": "...", "leaseRemainingMillis": 29994, "timeoutRemainingMillis": 3599994, "idempotencyKey": "...",
   "input": {"millis": 250}, "params": {}, "hasFanIn": false, "traceParent": "00-...", "tenant": "acme",
   "priority": 5, "queueWaitMillis": 12}
  ```

  `leaseRemainingMillis` is `lease_until - clock_timestamp()` and `timeoutRemainingMillis` is
  `started_at + timeout_ms - clock_timestamp()`, both read just before the response is written. `fanOut` is not
  sent: the server plans children from the output.
- **The start line** "attempt N started on worker X" is written by the API for the claimed tasks in one fenced
  statement after the claim commits, best effort: its failure is logged and does not fail the claim response. Same
  text and same place in the task log as the Java worker's.
- **Lost reply** (the claim committed but the response never arrived): the worker's next claim carries
  `"reconcile": true` and `held`, the ids of the tasks it is running (at most its concurrency), and the API runs
  `RELEASE_UNKNOWN_CLAIMS` for the session's worker id first, exactly the Java worker's recovery (changed: each task
  is handed back under the rule of a release, deviation 26). Reconciliation is allowed only for the
  current, live session of the authenticated credential, so it can never release another worker's tasks.

### Heartbeat

`POST /heartbeats` with `{"leases": [{"taskId": "...", "leaseToken": "..."}]}` (at most the session's concurrency;
empty is allowed and only keeps the session alive). One statement, in autocommit, renews every lease that is still
the caller's and within its attempt deadline:

```sql
UPDATE task_instance t
SET lease_until = now() + :leaseMillis * interval '1 millisecond'
FROM unnest(CAST(:ids AS uuid[]), CAST(:tokens AS uuid[])) AS l(id, token)
WHERE t.id = l.id AND t.lease_token = l.token AND t.worker_id = :workerId AND t.state = 'RUNNING'
  AND t.started_at + t.timeout_ms * interval '1 millisecond' > clock_timestamp()
RETURNING t.id, (EXTRACT(EPOCH FROM (t.lease_until - clock_timestamp())) * 1000)::bigint AS remaining
```

It is `RENEW_LEASE`'s update with the binding and the deadline added. Only the leases it did not return are
classified, by one read of their rows:

| Result | Condition | Effect |
|---|---|---|
| `renewed` | Returned by the update | `leaseRemainingMillis` returned |
| `timeout` | Token and worker id match, `RUNNING`, `started_at + timeout_ms` reached | The server records the failed attempt itself (`ATTEMPT_TIMEOUT`, "attempt timed out after N ms", through `AttemptFailures`, fenced), then answers |
| `cancelled` | The task is `CANCELLED` | Nothing written |
| `lost` | Anything else: another token, another worker id, not `RUNNING` | Nothing written |

The worker cancels the handler on anything but `renewed`. `started_at` is the database time the claim moved the task
to `RUNNING` (trigger `flowyard_task_times`, V4, on every transition to `RUNNING`). The Go worker's own deadlines are
derived from the remaining durations the server sent (see [Go worker](#runtime-model)), so the two deadlines coincide
up to the response's transit time; the Java worker's start earlier still (from the claim's send time). The server-side
deadline closes the gap a remote worker would otherwise open: today the timeout is enforced only by the worker, and
a worker that kept heartbeating past it would hold the task forever.

### Fan-in

`POST /tasks/{taskId}/fan-in` with `{"leaseToken": "..."}`: for a task claimed with `hasFanIn: true`,
`{"result": "ok", "fanIn": {...}}` is the object `TaskStore.loadFanIn` builds for the Java worker, serialised (sizes
summed in the database first, a truncated fan-in without outputs; floats as `double`, as on the Java path). The task
must be `RUNNING` (the binding read also returns `SUCCEEDED` rows for `complete` replays; fan-in refuses them):
`lease_lost` or `cancelled` otherwise. A `POST` so the token stays out of the URL. The response is bounded by the
join's `maxBytes` (at most `flowyard.limits.max-fan-in-bytes`, 1 MiB by default). Because a fan-in read can cost that
much database work, one read per lease may be in flight on a replica (`429` for a second one); the per-credential
request rate bounds the rest.

### Logs

`POST /tasks/{taskId}/logs` with
`{"leaseToken": "...", "attempt": 2, "seq": 1, "lines": [{"level": "INFO", "message": "..."}]}`:

- At most `maxLogLinesPerCall` (100) lines; levels `DEBUG`, `INFO`, `WARN`, `ERROR`; each message through
  `AttemptFailures.storable`, cut to `maxLogMessageChars`.
- **State-fenced**: the remote insert is `INSERT_LOG`'s predicate plus `AND t.state = 'RUNNING' AND
  t.worker_id = :workerId`, over an `unnest` of the lines in order, so a batch is written entirely or not at all,
  and no call that starts after a task is finished can append to it (the token outlives a success); a batch already under
  way when a last attempt or a success commits may store its lines right after it (deviation 27). The success line
  "attempt N succeeded" is written by the API itself, in the completion transaction (deviation 27).
- **Budgeted**: at most `max-log-lines-per-attempt` (10,000) lines per attempt, counted **in memory per lease token on
  the replica** (a bounded map, entries dropped when the lease ends or after the lease's timeout, least recently used
  evicted beyond 100,000 entries). The count is taken and raised atomically before the insert, so concurrent batches
  cannot both pass. It is approximate by design: a worker that spreads its calls over N replicas can write up to N
  times the budget, which still bounds it. No database count (the task log's index is on `(task_instance_id, id)`
  without `attempt`, so counting one attempt would read every line of the task, quadratically near the budget). The
  first refused batch is replaced by one line "log budget of 10000 lines exhausted", and the answer is
  `budget_exhausted`. On top, a per-credential line rate (`max-log-lines-per-second`, 1,000, per replica) answers
  `429`.
- **Numbered** (optional, feature `log-seq`): `seq` rises with every batch of a lease. A batch whose number is not above
  the last one stored answers `written` with `replayed: true` and writes nothing (deviation 27).
- Answer: `{"result": "written", "written": n}`, `budget_exhausted`, or `lease_lost` with nothing written.
- Lines can also ride on `complete` and `fail` (`logs` member), with the same fence and budget: written in the
  transaction of a success, before any other outcome, and only once however often the call is repeated (deviation 27).

### Complete

`POST /tasks/{taskId}/complete`:

```json
{"leaseToken": "...", "attempt": 1, "output": {"width": 320}, "logs": [{"level": "INFO", "message": "echo"}]}
```

The binding read (see [Fencing](#fencing-and-lease-expiry-on-the-server)) rebuilds the `ClaimedTask` the shared code
needs; then:

- **Deadline**: if `started_at + timeout_ms + heartbeatMillis` has passed (the grace avoids fighting an honest worker
  that finished at the edge), the server records `ATTEMPT_TIMEOUT` instead, as the Java worker would have.
- Otherwise `OutcomeRecorder.success` (extracted from `TaskRunner.recordSuccess`): the U+0000 check (already done by
  the streaming read), the fan-out plan, `TaskStore.succeed`, the finish check, "attempt N succeeded" in the task log.

| `result` | Meaning |
|---|---|
| `succeeded` | Recorded now, or already recorded by an earlier identical call (`replayed: true`). |
| `retry_scheduled`, `dead` | The output was refused (U+0000, an invalid fan-out list, a value the database rejects) or the deadline had passed, and a failed attempt was recorded with the Java worker's message; `retryInMillis`, `error`. |
| `released` | The database failed while recording, or no connection of the worker API's pool was free for the transaction; the task was handed back without spending the attempt (`RELEASE_UNRECORDED`, the Java worker's limit of 3 and its delays). |
| `cancelled`, `lease_lost` | Nothing written. |

`recordMillis` (the completion transaction's duration) feeds the worker's `flowyard_task_completion_seconds`.
`readied` is the number of tasks a success recorded now made `READY`, so that a worker with free slots can claim at
once instead of sleeping its idle backoff (deviation 28). An
`output` of `null` or absent stores no output, like a Java handler returning `null`. A body over `max-output-bytes`
(default 4 MiB) is `413` before parsing; the worker checks the size first and reports such an output as a failure
instead.

### Fail

`POST /tasks/{taskId}/fail` with `{"leaseToken", "attempt", "kind", "error", "logs"}`. `kind` is `handler_error` or
`timeout` (`ATTEMPT_TIMEOUT`); `LEASE_EXPIRED` belongs to the reaper and is refused (`400`). The server runs
`AttemptFailures.record` with the task's own backoff and attempts; the worker has no say in either. Results:
`retry_scheduled` (`retryInMillis`, `attempt`, `maxAttempts`), `dead`, `cancelled`, `lease_lost`. `error` is cleaned
and truncated by the server (`AttemptFailures.storable`).

### Release

`POST /tasks/{taskId}/release` with `{"leaseToken", "attempt", "reason"}`, `reason` one of `shutdown`,
`stale_claim` (the claim's lease was too short to start the handler safely) and `fan_in_unavailable`. Every remote
release goes through the existing unrecorded-release rule of `OutcomeRecorder`: `RELEASE_UNRECORDED` (attempt taken
back, `release_count + 1`, `available_at` delayed by `unrecordedReleaseDelay(release_count)`: 500 ms, 1 s, 2 s, ...
up to 30 s), and once `release_count` has reached `MAX_UNRECORDED_RELEASES` (3) the release is recorded as a failed
attempt instead ("outcome could not be recorded after N executions"). A counted attempt resets the count
(`SCHEDULE_RETRY`). No new SQL and no new constant.

The server cannot tell an honest shutdown from a worker that claims and releases in a loop; the delay throttles such
a loop and the limit ends it. Releases of Java workers (after a database outage) and of remote workers share one
budget, which is conservative. The Java worker's own shutdown release stays unbounded (it is trusted with the
database anyway). Results: `released`, `retry_scheduled`, `dead`, `cancelled`, `lease_lost`.

## Fencing and lease expiry on the server

Every task call starts with one primary-key read, the **binding read**:

```sql
SELECT run_id, task_key, handler, attempt, max_attempts, idempotency_key, timeout_ms, release_count,
       fan_out::text AS fan_out, fan_in::text AS fan_in, state,
       clock_timestamp() >= started_at + timeout_ms * interval '1 millisecond' AS overdue,
       clock_timestamp() >= started_at + (timeout_ms + :graceMillis) * interval '1 millisecond' AS overdue_with_grace
FROM task_instance
WHERE id = :id AND lease_token = :leaseToken AND worker_id = :workerId
```

Replicas share no lease state, so the `ClaimedTask` the shared code takes is rebuilt from this row. No row: for
`complete` and `fail` the recorded failure of the attempt, if there is one (deviation 27), then `cancelled` if the task
is `CANCELLED`, else `lease_lost` (one or two more reads only on that path). A `SUCCEEDED` row is returned too, so that a
replayed `complete` can be recognised.

What "a remote worker can never corrupt state" means, and how each part holds:

| # | Rule | How |
|---|---|---|
| R1 | A worker changes only tasks it holds a current lease on, and nothing of a finished task. | Every write runs the shared fenced statements (`id AND lease_token AND state = 'RUNNING'`); the remote log insert adds `state = 'RUNNING'`. |
| R2 | A lease token works only for the worker id it was issued to, and a session only for its credential. | The binding read includes `worker_id`; sessions resolve only with their credential. The token is a fresh `gen_random_uuid()` per claim and every write is token-fenced, so a token that passed the binding read and was replaced afterwards makes the shared write fail anyway. (Some writes clear the token and keep `worker_id`, as `MARK_DEAD` and `CANCEL_TASKS` do; a cleared token matches nothing.) |
| R3 | Only the transitions a worker may cause: `RUNNING` to `SUCCEEDED`, to `READY` (retry or release) and, through the retry policy, to `DEAD`. | The endpoints call only `OutcomeRecorder`, `AttemptFailures` and `RELEASE_UNRECORDED`; there is no endpoint for any other write. Reconciliation releases only the caller's own unheld leases. |
| R4 | No attempt accounting by the worker. | Attempt number, backoff and dead-lettering come from the row; the body's `attempt` is a fence for logs and a consistency check (a mismatch is `lease_lost`). |
| R5 | A task cannot be held past its timeout plus one lease. | Heartbeats past the deadline record the timeout; `complete` past it plus the grace does too; without heartbeats the lease expires and the reaper reclaims it (`LEASE_EXPIRED`). This holds per claim: a worker that hands a task back, by `release` or by reconciling, and claims it again starts a new timeout, at most four times per attempt (deviation 26). |
| R6 | Lease length is the server's. | `leaseMillis` from configuration, passed to the claim and the renewal. |
| R7 | Bounded writes and reads. | Body limits before parsing; the log budget per attempt and the line rate; `storable` errors; fan-out `maxItems` and limits from the definition; fan-in read limits; rate limits; live-lease caps per session and credential. |
| R8 | A late writer after reclaim changes nothing. | Unchanged from ADR 0002: the reclaim gave the task a new token. |

**Lease expiry is not a fence.** As today, writes check the token, not `lease_until`: a completion that arrives after
`lease_until` but before the reaper ran is accepted, which is safe because nobody else can hold the task (a new claim
needs `READY`, which only the reaper or the worker itself causes). The reaper on the leader remains the only authority
on expiry. The remote worker applies the Java give-up rule on its own monotonic clock (see
[Runtime model](#runtime-model)); the give-up rule limits overlapping executions (side effects, at-least-once as
ever), the token protects the state.

## Idempotency

Every call may time out with its effect unknown. What a repeat does:

| Call | Repeat after an unknown outcome | Why it is safe |
|---|---|---|
| Register | Same incarnation: the same session. | Keyed by worker id and incarnation. |
| End | No-op beyond the first. | Sets `ended_at`. |
| Claim | Not repeatable as such: the next claim reconciles (`reconcile`, `held`). | The hand-back takes the attempt back, three times since the last counted attempt (deviation 26); the handler never started. |
| Heartbeat | Renews again. | `now() + lease` is the same intent twice; a timeout recorded by the first call makes the repeat `lost`. |
| Fan-in | Read only (within its read limit). | |
| Logs | With a `seq`: `written` with `replayed: true`, nothing written again. Without one a repeat writes again, so a worker that does not number its batches repeats them only when nothing can have been written (`429`, or `503` and a connection refused before anything was sent). | A batch and its number are one statement: all or nothing (deviation 27). |
| Complete | `succeeded` with `replayed: true` when the row is `SUCCEEDED` with the same token and an equal output (jsonb equality); `409 OUTCOME_CONFLICT` with a different output; the recorded failure, as for `fail`, if the first call ended as one; `lease_lost` if it ended as a release. | `COMPLETE_SUCCEEDED` keeps `lease_token`, so a replay can be recognised without a new column. Its lines commit with it or under the number reserved for outcomes. |
| Fail | `retry_scheduled` or `dead` with `replayed: true`: the first recorded failure of the attempt, whatever the repeat reports. | The failed attempt leaves a receipt in its own transaction (deviation 27). |
| Release | `lease_lost` if the first call was recorded (the token is cleared). | The worker stops either way. |

The reference worker retries task calls with jittered backoff (100 ms doubling to 2 s) until the give-up deadline of
the task; after it, the reaper takes over. Log batches are repeated for at most 5 s, and for 1 s once the handler has
ended (deviation 29). Claims are not
retried: the loop claims again with `reconcile`.

## Shared code

The extraction is a refactor of hot-path code of M5 and is done first, as its own pull request:

- **In place.** `ClaimStrategy` and `OutcomeRecorder` are new classes in `dev.flowyard.worker.exec` in the `worker`
  module. No file moves; `TaskStore`, `ClaimedTask`, `FanOutPlanner`, `FanIn`, `ClaimPolicy` stay where they are.
  Tests that use package-private members (`ClaimLoop.nextStartKey` from `FairClaimIT`,
  `TaskStore.finishRunAfterCompletion` from `CompletionLockingIT`, `TaskStore` subclasses in `ClaimLoopFairPathTest`)
  keep compiling: `ClaimLoop.nextStartKey` stays as a delegate to `ClaimStrategy`.
- **`ClaimStrategy`**: one claimer's state (`startKey`, plain mode, lane, `plainUntil`) and the claim sequence
  including the second fair claim, the backstop and `nextStartKey`. The telemetry that is interleaved with the
  sequence today (one claim-duration sample per sub-claim, tail rows, fallbacks) goes through a listener with one
  callback per sub-claim, so the Java worker records exactly the samples it records now. `ClaimLoop` keeps slots,
  threads, idle backoff and reconciliation.
- **`OutcomeRecorder`**: `recordSuccess`, `recordFailure`, the release variants, the U+0000 check,
  `MAX_UNRECORDED_RELEASES` and `unrecordedReleaseDelay`, with a listener for telemetry. `TaskRunner` keeps the
  handler thread, the supervisor and the heartbeat timer.
- **No SQL changes**: `ExecutionSql` and the migrations before V17 are untouched, so `FairClaimIT`'s check that
  `CLAIM_FAIR` equals the V16 function body still passes.
- **No assertion of an existing Java test changes.** The pull request is gated by the full existing benchmark gate
  suite against `main` at the existing thresholds (gate B2).
- **The API's dependency**: `:worker` gets a plain library jar (`jar { enabled = true }`, beside the boot jar) that
  contains only the classes, without `application.yml`, so it cannot shadow the API's configuration. `api` depends on
  it and uses only `dev.flowyard.worker.exec`, constructing what it needs itself; the API's component scan
  (`dev.flowyard.api`) does not reach the worker's Spring components. A test checks that the API's context holds no
  bean from `dev.flowyard.worker` it did not create.
- **New SQL**, used only by the worker API, in its own class: the binding read, the heartbeat update and
  classification, the batched start line, the state-fenced and budgeted log insert, the lease counts, and the
  credential and session statements.

## Fair scheduling

Preserved by construction: the API calls the same `ClaimStrategy` with the same settings. The running counts that
drive the fair share are read from `task_instance` and include remote leases; weights come from `scheduling_tenant`.

One effect is new and accepted: **rotation per replica**. A worker whose claims alternate between replicas has one
rotation state on each; ties between tenants beyond one 32-tenant walk can then be served in a different order. That
is what N Java workers already have (N rotations), and the fair share of each claim is computed from the database
every time. Test 4 (claim parity) is the proof that the remote claim is the same claim; fairness follows from it, so
no separate fairness scenario runs in CI.

## Mixed fleets

- **One invariant, enforced where it can be**: every claiming worker can run every handler the API accepts. A remote
  worker proves it at registration (`HANDLERS_MISSING` otherwise); the Go worker exits when its session is refused,
  with the missing names in the log. Java workers keep relying on configuration, as today.
- **The `polyglot` profile narrows the handler set.** The Go worker runs `echo`, `sleep`, `fail.randomly` and
  `collect`. With the profile, the API is started with `FLOWYARD_HANDLERS_KNOWN=echo,sleep,fail.randomly,collect`
  (`HandlerProperties.known` replaces the built-in set), so it refuses new definitions with `http.call`. No example
  uses `http.call`. Without the profile nothing changes.
- **Stored definitions are checked when runs are created.** Handler names are validated today only when a workflow
  is registered, so a definition stored before the set was narrowed (an existing volume, a trigger pointing at an old
  version) would still create `http.call` tasks, which Go workers would dead-letter. `RunCreator`, the one path that
  creates runs (API, trigger firing and re-run all go through it), checks the expanded run's handlers, fan-out
  templates included, against the effective set before inserting anything: the API and re-run answer
  `409 HANDLER_UNAVAILABLE` naming the tasks and handlers; a trigger firing is recorded as failed with the same
  reason, like other firing errors. The check is a set lookup per task on data the creator already holds. In
  addition, at startup with a narrowed set, the API logs one warning listing the stored workflows whose latest
  version uses a handler outside the set. Refusing to start was rejected: old data that can no longer run should not
  take the whole API down, and the run-creation check already makes it harmless. With both, "every worker can run
  every task" holds on old databases too.
- **A task may move between kinds**: attempt 1 on a Java worker, attempt 2 on a Go worker after a crash. Leases, the
  reaper, retries and the dead-letter queue are shared, so this is the same as moving between two Java workers.
- **Same outputs**: the four handlers have one specification (the Java behaviour, pinned by shared vectors, see
  [Conformance](#protocol-conformance-suite)); differences are listed in the [handler table](#handlers).
- **Custom handlers in other languages, and `http.call` in Go, need routing or parity work** and are deferred. The
  routing sketch, so that M8 does not preclude it: a `pool` column on `task_instance` (from a `pool` member of the
  task definition or a handler-to-pool map on the API, default `default`), the fair functions and indexes gaining
  `pool` as their leading equality (`ix_task_instance_ready_fair` on `(pool, tenant, priority, available_at)`), the
  claim taking the claimer's pool, and the registration check becoming "covers its pool's handlers". It changes the
  hot-path claim of ADR 0010 and needs its cost gates.

## Authentication and authorization

### Credentials

- **Format**: `fyw_<name>_<secret>`. `name` is `[a-z0-9][a-z0-9-]{0,39}`; a generated secret is 32 random bytes in
  unpadded base64url (43 characters); an imported one (bootstrap) is 32 to 128 characters of that alphabet. The
  prefix makes worker credentials recognisable in secret scanners and tells them from operator tokens.
- **Storage**: table `worker_credential` with the SHA-256 digest of the secret only (256 bits of entropy, so a fast
  digest suffices). The comparison is `MessageDigest.isEqual` over digests (constant time, like `ApiTokenFilter`).
- **Lookups without database reads.** Each replica holds a snapshot of all credentials (name, digest, limits,
  expiry, revocation), reloaded every 5 s with one statement and a 2 s statement timeout; the table is capped at
  1,000 credentials. An unknown name is a map miss, not a query, so random tokens cost no database work and nothing
  grows. Revocation takes effect on every replica within 5 s; `expires_at` is compared with the clock on every
  request, so expiry is exact. `last_used_at` is written at most once per minute per credential and replica.
- **Authenticate first, throttle failures only.** The check is a map lookup and a SHA-256, so there is no database
  cost to protect and, with 256-bit secrets, no brute force to slow down. A valid token is always accepted. A failed
  check is answered `401`, and failures are counted in one token bucket per replica
  (`max-auth-failures-per-second`, 200): beyond it a failed check waits up to 1 s before its `401` is sent (bounded
  delay on a virtual thread, at most `max-auth-delayed` 100 delayed responses at once, then `429`), which slows a
  flood of bad tokens without ever refusing a good one. There is no per-address key: behind the TLS proxy every
  worker has the proxy's address, and one client sending bad tokens must not block the others. The bucket code
  follows `WebhookThrottle` (keyed there by trigger, here by replica).
- **Operator routes** (operator port, operator token): `POST /worker-credentials` with
  `{"name", "expiresAt"?, "maxLeases"?, "note"?}` returns the token once (`201`, never shown again);
  `GET /worker-credentials` lists names, `maxLeases`, `createdAt`, `expiresAt`, `revokedAt`, `lastUsedAt`, live
  sessions and live leases, never a secret or digest; `POST /worker-credentials/{name}/revoke` (idempotent). No
  update: rotation is a new credential.
- **Bootstrap**: `FLOWYARD_WORKER_API_BOOTSTRAP_TOKEN` (one full token) is inserted at startup with
  `INSERT ... ON CONFLICT (name) DO NOTHING` on every replica, for compose and CI. A restart never clears
  `revoked_at` and never replaces a digest: if the stored digest differs from the variable's, the API logs a warning
  and keeps the stored row (rotating the bootstrap credential is a revoke plus a new name). The compose default is a
  public development value (name `compose`); the API logs a banner while it is in use, like the default operator
  token's.

### Scopes and limits

Two disjoint scopes, enforced by the port split and the filter order: the operator token is valid only on the
operator port, worker credentials only on the worker port. A worker credential can do exactly what the worker API
offers: register sessions under its own name, claim, and act on the tasks its sessions hold. It cannot read runs,
definitions, other tasks' logs, the event stream, metrics or anything else.

| Limit | Default | Where set |
|---|---|---|
| `maxLeases` per credential | 256 | Column, set at creation only. |
| Live leases per session | its `concurrency` (at most 32) | Registration. |
| Requests per credential | 200 per second, burst 400, per replica (changed, deviation 21) | `flowyard.worker-api.requests-per-second` (one global default). |
| Log lines per credential | 1,000 per second, per replica (changed, deviation 23) | `flowyard.worker-api.max-log-lines-per-second`. |
| Log lines per attempt | 10,000 | `flowyard.worker-api.max-log-lines-per-attempt`. |
| Failed authentications | 200 per second per replica, then delayed (valid tokens never affected) | `flowyard.worker-api.max-auth-failures-per-second`. |

Narrower scopes (credentials restricted to tenants or handlers) need the claim to filter, which is the routing change
deferred above.

### Rotation and revocation

Rotation by overlap: create `workers-2027-01`, roll the workers to it, revoke the old one. Revocation ends the
credential's sessions on their next call (`401`); the tasks they hold are not released by the API (it cannot know
whether a handler is still running and would run it twice): their leases expire and the reaper reclaims them,
spending the attempt, as for a crashed worker. The docs say to drain workers before revoking when that matters.

Rejected requests are logged at most once per minute with a count, path and remote address, never a header or a
token (the `ApiTokenFilter` rule).

### TLS

The API speaks plain HTTP on both connectors; TLS is terminated by a reverse proxy, as for the operator port today.
Unlike the operator port, the worker port is meant to cross networks, so:

- it binds to `flowyard.worker-api.address` (default `127.0.0.1`; compose sets `0.0.0.0` inside the container and
  only `expose`s the port to the compose network, never publishing it);
- the docs make TLS mandatory as soon as the port is reachable from outside the host or a private network, and show
  the proxy configuration;
- the Go worker refuses a plain `http://` base URL unless the host is a loopback literal or
  `FLOWYARD_WORKER_API_INSECURE=true` is set (compose sets it on its private network); it requires TLS 1.2 or later,
  verifies with the system roots plus an optional CA file (`FLOWYARD_WORKER_API_CA_FILE`), never follows a redirect
  on the worker API, and never sends its credential to another origin.

Mutual TLS is left to the proxy.

## Threat model

Against today's baseline, where every worker holds database credentials that can change any row, a remote worker has
strictly less power. What a compromised credential or a buggy worker can and cannot do:

| It can | Bounded by |
|---|---|
| Claim any `READY` task and read its `input`, the run's `params` and, for a join, its children's outputs. | `maxLeases`, session caps, rates. Inputs and params are visible to every worker today; the docs repeat that secrets do not belong in them. Tenant-scoped credentials are deferred. |
| Write any valid JSON as the output of a task it holds, steering children, fan-outs and joins. | Output size limit; fan-out `maxItems` and `flowyard.limits.*` from the definition; join `maxBytes`. Outputs are untrusted data for downstream tasks, as today. |
| Fail tasks it holds, dead-lettering them after their attempts. | Each task's `maxAttempts`, but no rate: claims that return tasks and recorded outcomes are unmetered (deviation 21), so a bad credential can dead-letter the whole queue as fast as the database allows. Completing tasks with junk does the same harm, so a rate on failures alone would not help. Revocation stops it within 5 s; operators requeue from the dead-letter queue. |
| Sit on leases until they expire, delaying tasks. | `maxLeases` x (`timeout_ms` + one lease) per task, and each expiry spends an attempt. Handing a task back and claiming it again repeats that at most four times per attempt. |
| Release tasks without spending attempts. | Three since the last counted attempt, each delayed, whether by `release` or by leaving a task out of a reconciling claim's `held`; the fourth is a failed attempt. |
| Write task logs for tasks it holds. | Only while `RUNNING`; 10,000 lines per attempt; the line rate. |
| Send requests. | Body limits before parsing, rate limits, the failure throttle, the worker API's own pool with a 2 s acquire timeout. |

It cannot: touch a task it does not hold or a finished one (R1, R2), use another credential's tokens or sessions
(R2), release another worker's tasks through reconciliation (session binding), choose the lease length, delays or
attempt numbers (R4, R6), hold a claimed task past its timeout (R5), cancel, requeue, create runs or read
anything else (scopes), reach the operator routes (port split), affect the leader's loops (separate pool, no
leader-only route), or make the API fetch a URL (the API never acts on a worker-supplied URL).

## Schema (migration `V17__worker_api.sql`)

```sql
CREATE TABLE worker_credential (
    name          text        PRIMARY KEY CHECK (name ~ '^[a-z0-9][a-z0-9-]{0,39}$'),
    secret_digest bytea       NOT NULL CHECK (octet_length(secret_digest) = 32),
    max_leases    int         NOT NULL DEFAULT 256 CHECK (max_leases BETWEEN 1 AND 100000),
    note          text        CHECK (char_length(note) <= 200),
    created_at    timestamptz NOT NULL DEFAULT now(),
    expires_at    timestamptz,
    revoked_at    timestamptz,
    last_used_at  timestamptz
);

-- Remote worker sessions only. UNLOGGED: after a database crash workers register again (404 SESSION_UNKNOWN).
CREATE UNLOGGED TABLE worker_session (
    session_id  uuid        PRIMARY KEY,
    worker_id   text        NOT NULL CHECK (char_length(worker_id) BETWEEN 3 AND 141),
    credential  text        NOT NULL REFERENCES worker_credential (name),
    incarnation uuid        NOT NULL,
    kind        text        NOT NULL CHECK (kind ~ '^[a-z0-9-]{1,20}$'),
    version     text        CHECK (char_length(version) <= 40),
    handlers    text[]      NOT NULL,
    concurrency int         NOT NULL CHECK (concurrency BETWEEN 1 AND 1000),
    started_at  timestamptz NOT NULL DEFAULT now(),
    last_seen   timestamptz NOT NULL DEFAULT now(),
    ended_at    timestamptz,
    replaced_at timestamptz
);

-- At most one current session per worker id.
CREATE UNIQUE INDEX ux_worker_session_current ON worker_session (worker_id)
    WHERE ended_at IS NULL AND replaced_at IS NULL;
```

No change to `task_instance`, its indexes, the claim functions or any trigger. `last_seen` is written by heartbeats
at most once per `heartbeatMillis / 2` per session and replica. Rows whose `last_seen` is older than one hour are
deleted by the registration of any session of the same credential (no new leader loop; one was added later, see
[Worker registry](#worker-registry-get-workers)).

`V20__worker_lease_receipt.sql` adds `worker_lease_receipt` (deviation 27): one row for a lease that sent a numbered log
batch, whose attempt failed, or whose success had its lines written first (more than 10, or a fan-out source), deleted by
the leader's loop `worker-receipts`.

## The Go worker

### Language

Go, over Rust, for this module:

- **The standard library covers the worker**: an HTTP client with timeouts and TLS, JSON with exact numbers
  (`json.RawMessage`, `json.Number`), contexts for cancellation, `log/slog`, signals.
- **Contexts map onto the Java worker's interrupts one to one**: a handler's context is cancelled on a lost lease, a
  timeout, a cancellation or shutdown; a handler that ignores it keeps its slot, as a Java handler that ignores
  interrupts does. Goroutines play the role of virtual threads.
- **One third-party dependency**: the Prometheus client (`client_golang`). With tracing deferred there is no
  OpenTelemetry or gRPC in the module graph. Rust would need an async runtime, an HTTP client, TLS and JSON crates
  and a longer CI build for the same result.
- **Readable as a reference implementation**: the goal is to show that the protocol is small and language-neutral;
  Go keeps the claim loop and the supervisor close to the Java code they mirror.

The conformance suite admits a Rust worker later without changes.

### Layout

```
worker-go/
  go.mod                      module flowyard/worker-go, go 1.27
  cmd/flowyard-worker/        main: configuration, signals, wiring; subcommand `health`
  internal/config/            environment variables, validation, defaults
  internal/client/            the worker API client: auth header, TLS rules, timeouts, retries, problem decoding
  internal/runner/            claim loop, slots, supervisor (give-up, timeout, cancel), heartbeat ticker, shutdown
  internal/handler/           registry; echo, sleep, failrandomly, collect
  internal/telemetry/         Prometheus registry and buckets, slog setup
  Dockerfile
```

### Runtime model

- **Claim loop**: waits for a free slot, claims `free` tasks, starts a goroutine per task; an empty claim backs off
  `pollMillis` doubling to `maxPollMillis`, any claimed task resets it. A success that made tasks claimable (`readied`)
  ends that wait (deviation 30). After a claim error the next claim reconciles with `held`.
- **Clocks**: for each task the worker takes `received` (its monotonic clock when the claim response arrived) and
  sets `giveUpAt = received + leaseRemainingMillis - heartbeatMillis` and
  `deadline = received + timeoutRemainingMillis`. Both durations were measured on the server just before the
  response, so these bases are never later than the server's own and differ only by the response's transit time. If
  `giveUpAt` is already past when the handler would start, the task is released with `stale_claim`.
- **Heartbeat ticker** every `heartbeatMillis` renews all held leases in one call (an empty call when idle);
  `renewed` moves the task's `giveUpAt` to `callStart + leaseRemainingMillis - heartbeatMillis` (`callStart` is when
  the call was sent); any other result cancels the handler. No renewal before `giveUpAt`: the handler is cancelled
  and the task dropped, the Java give-up rule.
- **A task**: fan-in read when `hasFanIn`, the handler under a context with the deadline, then `complete` or `fail`
  with the buffered log lines. Handler log lines are flushed every second or every 50 lines and with the outcome, by
  one goroutine per task: one flush per task in flight at a time, so their order is kept, and a slow or repeated one
  holds up neither the handler nor the give-up check. The outcome is sent after the last of them (deviation 29).
- **Outputs** larger than `maxOutputBytes` or containing U+0000 are reported as failures with the Java worker's
  messages (the server checks again).
- **`401`**: a credential that was just created may take up to one snapshot reload (5 s) to appear on a replica, and
  a revoked or expired one never comes back. The worker retries a `401` with backoff (1 s doubling to 10 s) for 30 s,
  keeping its tasks under the give-up rule meanwhile, then logs the failure and exits with code 2.
- **Registration**: `WORKER_ID_IN_USE` is retried (see [Sessions](#sessions)); `HANDLERS_MISSING` and
  `PROTOCOL_VERSION` end the process with code 2.
- **Traces**: none in M8. The worker sends the task's `traceParent` as the `traceparent` header on its task calls,
  so that tracing added later on either side has the context; nothing else.

### Handlers

| Handler | Go behaviour | Difference from Java |
|---|---|---|
| `echo` | Output is the input bytes unchanged; logs `echo`. | Exact: the Java worker reads floats as `double` (to be pinned by test 18), so a Java `echo` of `0.1000000000000000055` would store `0.1`; Go stores the literal. Vectors and the oracle compare numbers as doubles. |
| `sleep` | `input.millis` integer 0 to 3,600,000; waits on the context; `{"sleptMillis": n}`; logs `sleeping n ms`. | None. |
| `fail.randomly` | `input.p` number 0 to 1, default 0.5; seeded by `FLOWYARD_WORKER_RANDOM_SEED`; messages as Java. | The random sequence differs for the same seed (different generators); only `p` 0 and 1 are compared. |
| `collect` | Same output from the fan-in; fails on a truncated fan-out with Java's message. | None. |

Error texts: the Java worker stores `<ExceptionType>: <message>` (`AttemptFailures.describe`); the Go worker sends
the message without a type. Vectors and the suite compare messages after removing a leading
`<Word>(Exception|Error): `. Error texts are diagnostics, not contract.

`http.call` is not implemented in Go in M8 (see [Deferred](#deferred-from-m8)). Reading the Java implementation for
this decision showed what a later port must match, recorded here so it is not lost: the Java policy refuses a host
name when *any* of its resolved addresses is refused and decides `allow-hosts` on the URL's host, inside the HTTP
client's DNS resolver (`HttpDestinationPolicy`, `HttpCallHandler`). A Go dial hook alone sees one address and no host
name; Go's default transport honours `HTTP(S)_PROXY` (the hook would then check the proxy, not the target) and
follows 10 redirects with its own header rules. A port must resolve through a policy resolver with the any-address
rule, dial the resolved literal with a `Control` hook as a backstop, set `Proxy: nil`, follow redirects by hand with
`http.ErrUseLastResponse`, and pass shared destination-policy vectors that include mixed-address names and a proxy
environment.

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
| `FLOWYARD_WORKER_RANDOM_SEED` | none | `fail.randomly` seed. |
| `FLOWYARD_MANAGEMENT_PORT` | 9466 | `/metrics` and `/healthz`, no authentication, never published. |

Lease, heartbeat, poll and claim limits are not configurable on the worker: they come from the session.

### Graceful shutdown

`SIGTERM` or `SIGINT`: stop claiming, let in-flight tasks finish for `shutdown-grace`, then cancel their contexts,
wait up to 1 s for each handler, release the remaining tasks (`shutdown`), end the session, exit 0. A second signal
exits at once with code 130. Compose's `stop_grace_period` is 35 s, as for the Java worker.

### Image and compose

Multi-stage `worker-go/Dockerfile`: `golang:1.27-alpine` builds a static binary (`CGO_ENABLED=0`, `-trimpath`,
version from a build argument); the final stage is `gcr.io/distroless/static-debian12:nonroot` (no shell, user
65532). Healthcheck: `["/flowyard-worker", "health"]`, which reads its own `/healthz`.

`docker-compose.yml` gains:

- on `api`: `FLOWYARD_WORKER_API_ENABLED: ${FLOWYARD_WORKER_API_ENABLED:-false}`,
  `FLOWYARD_WORKER_API_ADDRESS: 0.0.0.0`, `FLOWYARD_WORKER_API_BOOTSTRAP_TOKEN` with the public development default,
  `expose: ["8082"]`, and `FLOWYARD_HANDLERS_KNOWN: ${FLOWYARD_HANDLERS_KNOWN:-}`;
- a service `worker-go` under `profiles: [polyglot]`, built from `worker-go/Dockerfile`, with
  `FLOWYARD_WORKER_API_URL: http://api:8082`, `FLOWYARD_WORKER_API_INSECURE: "true"`, the bootstrap credential,
  `stop_grace_period: 35s`, `depends_on: api (healthy)`.

The documented command is
`FLOWYARD_WORKER_API_ENABLED=true FLOWYARD_HANDLERS_KNOWN=echo,sleep,fail.randomly,collect docker compose --profile polyglot up -d --build`
(a compose profile cannot set another service's environment, so both variables are spelled out; `scripts/polyglot.sh`
wraps the command). `--scale worker=0` runs Go only. In `compose.ha.yml` the Go worker reaches `api:8082`, which
Docker's DNS resolves to both replicas; a failed connection is redialled, so a dead replica's workers move to the
other. Prometheus gets a scrape job for `worker-go:9466/metrics`.

## Observability

**Go worker**, on its management port, the Java worker's meters with the same names and labels and the same bucket
boundaries (copied from Micrometer's defaults for these timers; no golden comparison test in M8):

| Metric | Source on the Go worker |
|---|---|
| `flowyard_claim_duration_seconds` | One sample per entry of the claim response's `claimMillis` (per sub-claim, as Java). |
| `flowyard_claimed_tasks_total`, `flowyard_claim_tail_rows_total`, `flowyard_claim_fallbacks_total` | Claim responses (`tasks`, `tailRows`, `fallback`). |
| `flowyard_task_completion_seconds` | `recordMillis` from `complete`. |
| `flowyard_heartbeats_total{result}` | Per lease: `ok`, `lost`, `error`. |
| `flowyard_worker_slots_busy` | Gauge. |
| `flowyard_task_queue_wait_seconds` | `queueWaitMillis`. |
| `flowyard_task_duration_seconds{handler, outcome}` | From the claim response's receipt to the outcome; outcomes as Java. |

Both kinds gain the common label `worker_kind` (`java`, `go`).

**API**: `flowyard_worker_api_requests_seconds{call, result}` (`result` is the task result or the HTTP status class)
and `flowyard_worker_api_rejected_total{reason}` (`unauthorized`, `auth_throttled`, `rate_limited`, `too_large`,
`invalid`, `log_budget`). No credential names as labels. Both appear in `docs/observability.md`; Grafana gets a
`worker_kind` variable on the worker panels and two panels for the worker API's requests and rejections.

**Logs**: the Go worker logs JSON through `slog` to stdout, with the Java worker's messages for the same events (lease
lost, released, gave up, handler ignores cancellation) and `worker_id`, `task_id`, `task_key`, `attempt`; never the
credential or a lease token.

## Dashboard behaviour

No dashboard change in M8. A remote worker's id contains `:`, so the run detail already shows which tasks ran on a
remote worker. The Workers page and the worker label on the run detail were added after M8 (see the
[Worker registry](#worker-registry-get-workers)); the chaos integration of remote workers is still deferred.

## Worker registry: `GET /workers`

Added after M8: the server side of a registry that holds both kinds of workers. The answer is described in
[api.md](../api.md#workers), the gauge `flowyard_workers` in [observability.md](../observability.md#api).

**Two tables, merged when read.** `worker_session` stays what it is. `worker_process` (migration
`V19__worker_process.sql`) holds the processes that use the database directly: one row per process
(`incarnation` is the key, so two processes with one worker id both show), with its kind, version, handlers, slots,
report interval and the time it was last seen. It is `UNLOGGED`, because a report carries the whole row.

**The Java worker reports itself.** `WorkerReporter` runs on one daemon thread and upserts the row at start and every
`FLOWYARD_WORKER_REPORT_INTERVAL` (10 s). It sends how long ago it started, so every stored time is the database's. Its
version is the `Implementation-Version` of the boot jar's manifest. Its lifecycle phase is one below the claim loop's:
it stops after the last task is done, so a draining worker stays `live`, and then sets `ended_at`.

The registry must never cost a task. A report uses the worker's pool for one statement, so `requiredPoolSize` stays
as it is. While the server answers, the statement is cancelled after 2 s, which is less than the pool's default connection
timeout (5 s); when the network is gone, the connection is held until the socket timeout (10 s), like every other one in
use then. A missing table (a worker newer than the
schema), a lost database or a full pool is logged once a minute and the next report tries again. Shutdown waits 2 s for
the goodbye at most; without it the worker shows as `lost`. A worker older than the registry shows as `unregistered`
while it holds tasks.

**The kind is not stored on tasks.** A `:` in a worker id means "through the worker API": the Java worker refuses
such ids and the API always builds them. That is enough to tell the two connections apart for a worker the registry
does not know, however old the task is. `connection` is taken from the table a row is in, `kind` and `version` are
what the worker said. The gauge therefore has three fixed label values (`java`, `go`, `other`); a kind chosen by a worker
never becomes a label value, or a credential could create series without limit.

**Two reads.** The registry is read with a statement timeout of 1 s (`503` beyond it). The running tasks per worker are
counted in a second transaction with a lock timeout of 500 ms, so a locked `task_instance` costs the counts and not the
list. The count reads the `RUNNING` rows through a partial index.

**Bounded by us, not by the worker.** A credential can register any number of instances, each with up to 1,000 handler
names. The list therefore shows at most 100 rows per credential and 500 in all, and 50 handler names per row with their
full number; all three limits are applied in the query, so the API never
holds more of the registry than that.

**Cleaning.** The leader loop `worker-registry` deletes, every 60 s, processes one hour after they were lost and sessions
one hour after their last heartbeat. Registration already applied the second rule to its own credential; sessions of a
credential that nobody registers with any more used to stay. The loop skips locked rows, so it cannot deadlock with a
registration that deletes the same sessions.

Rejected:

- *Java workers as rows of `worker_session`*: they have no credential, and claims count sessions for `maxLeases`.
- *`chaos_worker`*: exists only with chaos on and decides who may be killed.
- *`pg_stat_activity`*, as `GET /cluster` uses it: it cannot carry handlers, slots or a version.
- *A kind column on `task_instance`*: changes the fair claim functions and the hot path for a label.
- *An event on the stream for every change*: a client that polls every few seconds is served well enough.

## Protocol conformance suite

### The contract

`schema/worker-api.openapi.json` (OpenAPI 3.1, JSON Schema 2020-12) describes every request, response and problem. It
is the source of truth, held by one contract test in `api` with two parts:

- the routes registered on the worker port equal the operations of the document;
- every request and response of the conformance suite's raw client, and of the worker API integration tests' client,
  validates against the document (a JSON Schema validator as a test dependency). One client class does the
  validation; other tests are not instrumented.

The Go client's types are hand-written; a Go test decodes the document's examples into them with unknown fields
refused.

### Fixtures shared by both languages

`conformance/handlers/*.json`: vectors `{handler, input, fanIn?, expect: {output | error}}` for the four handlers
(valid and invalid inputs, `fail.randomly` with `p` 0 and 1, `collect` with a full and a truncated fan-in), run by a
Java test against the Java handlers and by a Go test against the Go handlers; outputs compared as JSON values with
numbers as doubles, errors after the type prefix is removed.

### Scenarios

A Gradle module `conformance` (tests only) starts PostgreSQL (Testcontainers) and the API in-process with the worker
API on and `FLOWYARD_HANDLERS_KNOWN` set to the four handlers. Workers run as subprocesses: the Go binary built by
the `worker-go` job, and the Java worker's boot jar (`:worker:bootJar`, as the API's container tests already use it)
with the same lease settings as the API's worker API, so both can receive `SIGTERM`, `SIGKILL`, `SIGSTOP` and
`SIGCONT`. Protocol-level faults a well-behaved worker never produces (a duplicate completion, a stale token, a
worker that never reports) use the raw client; lost replies use a small in-process HTTP proxy that drops a response
after forwarding its request.

Two scenario groups, each with its own API context and fleet, so that a shared CI runner's stalls cannot make a
healthy worker give up a lease where the scenario does not test that:

| Group | Scenarios | Lease / heartbeat / reaper and sweep interval |
|---|---|---|
| Fault | C2, C3, C9, C10, C12 | 3 s / 1 s / 500 ms (short, so faults resolve in seconds; their attempt counts are asserted as the fault dictates) |
| Normal | C1, C4, C6, C7, C8, C15 | 10 s / 2 s / 1 s (a stall under 8 s cannot cost a lease) |

Fleets, started once per group and awaited until every worker's session is registered (Go) or its first claim has
run (Java) before the first scenario starts:

- **Go only**: 2 Go workers of 4 slots (C2 and C3 need a survivor);
- **mixed**: 1 Java worker and 1 Go worker of 4 slots each;
- both on every pull request; **Java only** (2 Java workers of 4 slots) in a nightly run (the Java worker's own
  integration tests already pin it).

Each scenario declares its **expected end state** (task states, attempt counts or ranges, outputs, dead letters,
log line texts without worker ids, the relevant history transitions), and every fleet's run is checked against it,
not against another fleet's run. Outputs are compared across fleets only where they are deterministic (C1, C8).

Numbers are kept stable with the first version of this ADR; C5, C11, C13 and C14 were removed.

| # | Scenario | Expected end state |
|---|---|---|
| C1 | Happy DAG (`examples/etl-15.json`) | Run `SUCCEEDED`, every task attempt 1, outputs as declared (equal across fleets). |
| C2 | Crash mid-task: `SIGKILL` the worker holding a 10 s `sleep` | Task attempt 2, run `SUCCEEDED`, reclaimed within lease plus two reaper intervals plus 2 s (bound checked against database timestamps, not the test's clock). In the mixed fleet the survivor is of the other kind. |
| C3 | Pause past the lease (`SIGSTOP` 6 s during a 4 s `sleep`), then `SIGCONT` | Task attempt 2, run `SUCCEEDED` with the second attempt's output; the resumed worker's late `complete` is `lease_lost` (raw-client assertion of the same call with the old token: heartbeat, logs, complete, fail and release all `lease_lost`, nothing written); no task log line of attempt 1 after the reclaim. |
| C4 | Duplicate complete, same output then different output (raw client) | `succeeded` with `replayed: true`, then `409 OUTCOME_CONFLICT`; one `SUCCEEDED` transition in history. |
| C6 | Cancel the run during a 30 s `sleep` | Task `CANCELLED`, no output, worker metric outcome `cancelled`; the handler stopped (the worker's slot is free again) before the run's cancel time plus two heartbeat intervals plus 2 s. |
| C7 | Retries to dead letter (`fail.randomly` `p` 1, `maxAttempts` 3, `backoffMillis` 100) | Task `DEAD` with attempt 3, a dead letter with the last error, descendants `UPSTREAM_FAILED`, run `FAILED`; retry `available_at` gaps within the task's backoff bounds. |
| C8 | Fan-out and join (`examples/fanout-thumbnails.json`, `fanout-wide-200.json`) | Children materialised once, join `collect` output as declared (equal across fleets); in the mixed fleet both kinds ran children. |
| C9 | Attempt timeout (`timeoutMillis` 500, `sleep` 5,000, `maxAttempts` 2); also with the raw client that claims and keeps heartbeating without reporting | `ATTEMPT_TIMEOUT` twice, then `DEAD`; for the raw client the server recorded the timeout at a heartbeat. |
| C10 | `SIGTERM` during a long `sleep`, grace 1 s | Task back to `READY`, attempt taken back, then completed; for the Go worker `release_count` 1 and an `available_at` delayed by 500 ms; four consecutive releases by the raw client end in a counted failure. |
| C12 | Lost claim reply (the proxy drops a claim response) | No task stays `RUNNING` after the worker's next claim; attempts taken back; run `SUCCEEDED`. |
| C15 | Lost replies of `/logs` and `/complete` (eight 3 s `sleep` tasks) and of `/fail` (`fail.randomly` `p` 1, `maxAttempts` 2), dropped by the proxy; also with the raw client | Every call is repeated and answered as a replay. Each handler line and each "attempt 1 succeeded" once, every attempt 1; one failure line per attempt, one dead letter. |
| C16 | `GET /workers` over the mixed fleet (own stack, normal timings, Java report interval 1 s) | Both kinds `live` with their kind, version and slots; `SIGKILL` gives `lost`, and a restart replaces the lost entries; `SIGTERM` keeps both `live` past their expiry while they drain, then gives `ended`. |

## CI

- **`backend`** (unchanged command): the extraction's unchanged Java tests, the worker API integration tests (tests 1
  to 14), the contract test, the Java side of the handler vectors, test 18.
- **`worker-go`** (new, no Docker): `actions/setup-go` with the version from `worker-go/go.mod`; `gofmt -l` must be
  empty; `go vet ./...`; `go test -race -count=1 ./...`; `govulncheck ./...`; `go build` of the static binary,
  uploaded as an artifact; a check that the module graph (`go list -m all`) is a subset of a committed allowlist
  (`client_golang` and its dependencies).
- **`conformance`** (new, needs `worker-go`): downloads the binary and runs `./gradlew :conformance:test` with the Go
  and mixed fleets; a scheduled nightly run adds the Java fleet.
- **`smoke`**: builds the images with the `polyglot` profile, starts the stack with the worker API enabled, the
  handler set narrowed and the Java worker scaled to 0, runs `scripts/smoke.sh` (every example run completes on Go
  workers only), then scales the Java worker back to 1 and runs it again (mixed).

## Documentation

- **New `docs/polyglot-worker.md`**: what the worker API is and is not; enabling it; credentials (create, rotate,
  revoke, bootstrap); network placement, the bind address and TLS (mandatory off the host or private network); running
  the Go worker (compose, image, configuration table); mixed fleets and the handler-set rule; the protocol
  walkthrough (register, claim, heartbeat, complete, with `curl` examples); idempotency, clocks and the give-up rule
  for implementers in other languages; the conformance suite and how to run it against a new implementation; the
  handler differences table; what is deferred.
- **`docs/api.md`**: the worker credential operator routes; a pointer to the OpenAPI document for the worker routes.
- **`docs/deployment.md`**: the worker port, its address, its pool and connection counts, the proxy and TLS rules,
  HA behaviour.
- **`docs/observability.md`**: the new metrics and the `worker_kind` label.
- **`docs/execution-model.md`**: the server-side timeout for remote workers and the shared release budget.
- **`README.md` and `README.tr.md`**: the M8 row becomes Done with its scope, this ADR and the new page (Turkish in
  the Turkish file); a "Polyglot worker (M8)" section under Modules with a try-it; `worker-go/`, `conformance/` and
  `schema/worker-api.openapi.json` in the project structure; the `worker-go` and `conformance` jobs in the CI section;
  ADR 0012 in the decision record list; the status line lists M8 among the done modules.

## Benchmark gates

The database stays the bottleneck for `echo` (ADR 0004, 0005). The remote path issues the same or fewer statements
per task than the Java worker (claims batched as before; a batch's start lines in one statement; handler lines and
the outcome in one call; heartbeats batched), plus one binding read per task call, an HTTP hop and JSON work in the
API, which shares the host's CPUs with PostgreSQL in the benchmark.

| # | Gate | Kind | Measured |
|---|---|---|---|
| B2 | The Java worker and the API pay nothing: the full existing gate suite (`scripts/bench.sh --gate`, every case of ADR 0009 and 0010, F1 to F7, held snapshot) passes against `main` at the existing thresholds and kinds. Run **twice**: (a) on the extraction's pull request (part 1: the Java worker change only; the worker API does not exist yet), and (b) on the final M8 pull request with the worker API enabled and idle (no remote worker), because the later changes (second connector, filters, worker pool) live in the API process the history and settle cases measure. | Hard, manual (A10) | `scripts/bench/baseline.sh main` and `--gate --label branch`, `compare.sh` |
| B1 | Go-only tasks/s against Java-only tasks/s with the same slots (2,000 and 8,000 `echo` tasks; 4 and 8 workers of 8 slots), 5 repetitions. | Report only, with a sanity floor of 0.5x (below it the design is broken and M8 is not done) | Gate mode with `--worker-kind go` and `--worker-kind java`; tasks/s from database timestamps only |
| B3 | Chain step time on a chain probe of 30 `echo` links, 1 worker of 8 slots per kind: for each link, `child.finished_at - parent.finished_at` (the root left out). It covers the poll wait, the claim, the response's HTTP hop, the handler, the `complete` request's hop and the commit, so the remote path's whole extra cost per step is in it. p50 and p99 per kind. | Report only | A chain probe added to gate mode, per worker kind |

For B1 and B3 the bench sets the worker API's poll settings to the Java workers' values in gate mode
(`flowyard.worker-api.poll-interval` and `max-poll-interval`, sent to the Go worker as `pollMillis` and
`maxPollMillis`; the Java workers run with `max-poll-interval` 200 ms in gate mode), so the kinds differ only in
transport. The report of B1 records the API's CPU share, worker API pool waits and database wait events, so that a
later real threshold (set under Deviations after the first measurement) has a basis. Bench changes:
`compose.polyglot.yml` holds the Go service (with the bootstrap credential and the narrowed handler set for its runs);
`--worker-kind java|go|mixed`; gate mode gains the chain probe; metric scraping (`completion_buckets`) stays
Java-only because the distroless Go image has no `curl` and B1 and B3 need only database timestamps; the recovery
case keeps matching Java workers only (C2 covers remote recovery). `compare.sh` gains a `floor:0.5` kind for B1; B3
is tabled, not compared.

## Tests that must exist

Numbers are kept stable with the first version of this ADR; 5 (long poll), 15 (remote chaos), 16 (registry), 21
(Go telemetry golden test) and 23 (fairness scenario) were removed, and 20 lost its `http.call` and
destination-policy vectors.

API (`api`, Testcontainers):

1. **Ports and filters**: worker routes are `404` on the operator port and operator routes, `/error` and
   `/actuator/**` `404` on the worker port, including encoded and dot-segment spellings; the operator token is `401`
   on the worker port and a worker credential `401` on the operator port; with `allow-anonymous=true` (and no
   operator token) the worker port still requires a worker credential; with the worker API disabled no second port
   is opened; the added connector runs requests on virtual threads and has the main connector's Tomcat limits; an
   oversized header or a malformed request on the worker port (errors raised by Tomcat, `ERROR` dispatch) never
   reaches `/error`; the auto-configured `DataSource` and `JdbcConnectionDetails` are the same beans with the worker
   API on and off (N1, against Spring Boot 3.5).
2. **Credentials**: the token is returned once and never listed; only the digest is stored (SQL check); unknown name,
   wrong secret, revoked, expired and malformed tokens all give the same `401` body; revocation is effective within
   5 s on a second application context sharing the database; `expires_at` is exact per request; 10,000 requests
   with random names cause no credential query (statement count) and no growth of any map beyond its bound; a flood
   of bad tokens is delayed (then `429`) while a valid credential sent at the same time is answered at once; the
   bootstrap insert neither clears `revoked_at` nor replaces a different digest (warning logged); two credentials
   overlap during rotation; rejected requests are logged without the token.
3. **Sessions**: registration and its response values; `HANDLERS_MISSING` lists the missing names; the worker id is
   `<credential>:<instance>` whatever the body says; a Java worker id with `:` fails startup; `WORKER_ID_IN_USE`
   while live, takeover after expiry, `SESSION_REPLACED` on the old session's claim while its task calls are still
   honoured; the same incarnation gets the same session; `PROTOCOL_VERSION`; **a session id used with another valid
   credential is `404 SESSION_UNKNOWN` on every call**; a new incarnation's first claim reconciles the dead
   incarnation's leases.
3a. **Stored definitions and a narrowed handler set**: with `FLOWYARD_HANDLERS_KNOWN` narrowed, a run of a definition
   stored before (inserted with SQL) that uses `http.call`, directly or in a fan-out template, is
   `409 HANDLER_UNAVAILABLE` with no row written, through `POST /workflows/{name}/runs`, a re-run and a trigger firing
   (recorded as a failed firing); the startup warning lists the workflow; with the default set nothing changes.
4. **Claim parity**: on one database state, `ClaimStrategy` called directly and the worker API claim return the same
   rows in the same order for fair, second fair, backstop and plain mode, with one `claimMillis` entry per
   sub-claim; every `ClaimedTask` field is in the response; `input` and `params` with `9007199254740993` and
   `0.1000000000000000055` come back byte-equal to the jsonb text; `leaseRemainingMillis` and
   `timeoutRemainingMillis` are within 100 ms of the database's values; `max` capped by the batch, the session's
   live leases and `maxLeases` (`capped`); concurrent claims of one worker id on one replica are serialised.
6. **Lost replies and reconciliation**: `reconcile` with `held` releases exactly the session's unheld leases, under
   the rule of test 10;
   reconciliation from a replaced session or with another credential's session releases nothing.
7. **Heartbeat**: one statement renews all leases; `lost` after reclaim and for another worker's lease (binding);
   `cancelled`; `timeout` past `started_at + timeout_ms` records `ATTEMPT_TIMEOUT` through the retry policy; a
   duplicated lease in one batch; an empty heartbeat keeps the session live; the start line and the history entries
   match a Java worker's.
8. **Complete**: promotion and run finish as in `CompletionLockingIT`'s basic cases; replay with the same output;
   `OUTCOME_CONFLICT` with a different one, nothing changed; `lease_lost` with a stale token; `cancelled`; past the
   deadline plus grace it records `ATTEMPT_TIMEOUT`; a fan-out source materialises its children once, an invalid
   list fails with the Java message; U+0000 fails with the Java message; exact numbers stored for a plain output;
   `413` above the limit; a database outage gives `released` with `release_count` and delay as the Java path;
   `logs` written before the outcome and fenced; a 4 MiB output is checked without building a tree (heap bound).
9. **Fail**: both kinds; `LEASE_EXPIRED` refused; backoff within the task's bounds; last attempt gives `DEAD`, dead
   letter, `UPSTREAM_FAILED` descendants and run `FAILED`; error cleaned and truncated; a repeat is replayed
   (deviation 27, `WorkerApiRepeatIT`).
10. **Release**: `RELEASE_UNRECORDED` semantics (attempt taken back, `release_count + 1`, delay 500 ms, 1 s, 2 s);
    the release after the third is a counted failure; a counted attempt resets the count; reasons validated.
11. **Logs**: fenced by token, attempt, worker id and `RUNNING` (nothing appended after a success); all-or-nothing
    batch; per-call line and character limits; levels; the per-attempt budget ends with one budget line and
    `budget_exhausted`, also with concurrent batches (the in-memory count is taken atomically); the per-credential
    line rate.
12. **Fan-in**: equals the serialisation of `TaskStore.loadFanIn` for a full and a truncated fan-in; fenced; the
    in-flight read limit; refused for a `SUCCEEDED` task.
13. **Limits**: `429` with `Retry-After` per credential; `413` before parsing; duplicate and unknown members `400`;
    with the worker API's pool saturated by long transactions, a worker call fails with `503` within about 2 s and
    operator `GET /runs` and the leader's reaper pass still complete within their usual time.
14. **Contract**: routes equal the document's operations; the validating client's traffic of tests 1 to 13 validates.
17. **The extraction**: the Java worker's existing tests pass with no assertion changed; `FairClaimIT`'s text checks
    pass; `ExecutionSql` and migrations before V17 are byte-identical to `main`; the Java worker records the same
    telemetry samples per claim as before; the API's context holds no `dev.flowyard.worker` bean it did not create.
18. **Pinned Java behaviour**: `echo` of `0.1000000000000000055` and of `9007199254740993` as stored today (expected:
    the first rounded to `0.1`, the second exact), recorded before any change; the same for a fan-in and a fan-out
    child input.

Go (`worker-go`):

19. **Unit**: configuration validation and defaults; the credential never appears in logs or errors; the TLS and
    insecure-URL rules (loopback literals allowed, a name resolving to loopback not); no redirect followed on the
    worker API; clocks with a fake clock (`giveUpAt` and `deadline` from the remaining durations, renewal from the
    call's start, `stale_claim` when the lease is already too short); cancellation on each heartbeat result; a handler
    ignoring its context keeps the slot and is logged; reconcile after a claim error; idle backoff and its end by
    `readied` (deviation 30); shutdown order and exit codes; log flush order; numbered log batches repeated with the
    same number and lines, the fallback for an older replica, the give-up time, the deadline and the short window at the
    end honoured while a flush hangs, the bounded buffer (deviation 29); outputs over the limit or with U+0000 reported
    as failures.
20. **Vectors**: every `conformance/handlers` case passes (the Java side runs in `backend`).

Conformance (`conformance`):

22. Scenarios C1 to C4, C6 to C10, C12 and C15 with the Go and mixed fleets on every pull request, the Java fleet nightly,
    each checked against its declared end state.

Smoke:

24. The `polyglot` profile: every smoke workflow completes on Go workers only, then with both kinds.

## Acceptance gates

A1 to A9 run in CI on every pull request; A10 and A11 are manual and recorded in the pull requests. M8 is done when
all pass on the merge commit.

| # | Gate | Where |
|---|---|---|
| A1 | Ports, filters, fail-closed authentication, credentials and sessions (credential binding included) behave as specified | `backend`: tests 1 to 3 |
| A2 | The worker API's claim returns exactly what `ClaimStrategy` returns, numbers exact, caps applied | `backend`: test 4 |
| A3 | Every task call is fenced, bound to its worker id, idempotent as tabled, and records outcomes through the shared code; logs are state-fenced and budgeted | `backend`: tests 6 to 12 |
| A4 | Limits and the bulkhead hold | `backend`: test 13 |
| A5 | The contract test passes | `backend`: test 14 |
| A6 | The extraction changes no assertion, no SQL and no telemetry of the Java worker | `backend`: test 17 |
| A7 | Go: format, vet, race tests, vulnerability check, module graph on the allowlist, vectors equal to Java's | `worker-go`: tests 19, 20 |
| A8 | Every scenario meets its declared end state on the Go and mixed fleets | `conformance`: test 22 |
| A9 | The compose profile runs the examples on Go only and mixed | `smoke`: test 24 |
| A10 | Manual: B2 passes on the extraction's pull request and again on the final M8 pull request; B1 is at least 0.5x; B1 and B3 reports attached | `scripts/bench.sh` gate mode |
| A11 | Manual: no SQL text in `ExecutionSql` or a migration before V17 changed | review of the diff |

## Invariants kept

- ADR 0001 to 0011: no change to `task_instance`, its indexes, the claim statements and functions, completion
  locking, events, history, triggers, scheduling or the definition format. Run creation gains one check (handlers of
  the expanded run against the effective set), which refuses nothing while the set is the default one. The worker
  API calls the same code with the same SQL; its own statements are new and touch only the rows a fenced call names
  and the credential and session tables.
- History records a remote worker's transitions exactly like a Java worker's: worker API transactions leave
  `flowyard.history_cause` unset, as worker transactions do.
- The reaper, the sweep and the dead-letter requeue are unchanged and treat remote leases like any other.
- The operator API's authentication is unchanged; one route group (worker credentials) is added behind the operator
  token.
- Without the `polyglot` profile the handler set and every default are unchanged.

## Decisions on open questions

| # | Question | Decision |
|---|---|---|
| D1 | Where does the worker API live? | In `api`, on a second connector with its own bind address, authentication filter and database pool; every replica serves it. |
| D2 | HTTP and JSON or gRPC? | HTTP/1.1 and JSON with an OpenAPI 3.1 document as the contract. |
| D3 | Who executes the protocol? | The Java worker's code, with `ClaimStrategy` and `OutcomeRecorder` extracted in place in `worker` and used by `api` through a library jar. |
| D4 | How is a lost claim reply handled? | The Java worker's reconciliation (`held`), allowed only for the current session of the authenticated credential. |
| D5 | Long poll or poll? | Poll with the Java idle backoff; long poll deferred. |
| D6 | Per-task or batched heartbeats? | Batched, one statement, doubling as the session keepalive. |
| D7 | Who enforces the attempt timeout for remote workers? | The server, at heartbeats and at `complete` (with a grace of one heartbeat interval); the worker too. |
| D8 | How are tokens and sessions bound? | Token to worker id by the binding read; session to credential on every lookup; session ids only in a header. |
| D9 | Releases without an attempt? | `RELEASE_UNRECORDED` with its growing delay and the shared limit of 3, through `OutcomeRecorder`. |
| D10 | Credentials | Database-stored digests, an in-memory snapshot every 5 s, a throttle on failed checks only, operator create/list/revoke, rotation by overlap, a bootstrap that never overwrites. |
| D11 | Scopes | Worker API only; `maxLeases` per credential, `concurrency` per session, global rate defaults; tenant or handler scopes deferred with routing. |
| D12 | TLS | Terminated by a proxy; a bind address defaulting to loopback; TLS mandatory in the docs off the host or private network; the Go worker requires `https` except to loopback or with an explicit opt-in. |
| D13 | Go or Rust? | Go. |
| D14 | Which handlers? | `echo`, `sleep`, `fail.randomly`, `collect`; `http.call` deferred, the profile narrows the API's handler set. |
| D15 | Mixed fleets | Every claiming worker covers the API's handler set, checked at registration; routing by pool deferred. |
| D16 | Number exactness | Exact for inputs, params and plain outputs; fan-in and fan-out child inputs as the Java path (double); the Java worker's own reading pinned; exact decimals deferred. |
| D17 | Lease length for remote workers | The server's, sent in the session; not configurable on the worker. |
| D18 | Worker identity | `<credential>:<instance>`, one current session per worker id; Java ids may not contain `:`. |
| D19 | Fairness rotation across replicas | Per replica, no shared state; accepted. |
| D20 | Benchmark | B2 (the existing suite against `main`, on the extraction PR and on the final PR) is the only hard gate; B1 report-only with a 0.5x floor; B3 report-only. |

## Consequences

- Workers can be written in any language that speaks HTTP and JSON, run outside the database's network, and hold no
  database credentials. The Go worker shows the protocol fits in a small program.
- The trust model improves for remote workers: a leaked worker credential exposes the tasks it can claim, not the
  database. Java workers keep their database access and their speed.
- Guarantees the Java worker enforced on itself are enforced by the server for remote workers (timeout, release bound,
  output checks, log volume). The Java worker keeps enforcing them itself.
- The API carries more load when the worker API is on: its requests, a second pool of 8 connections per replica, a
  credential snapshot. Deployments that do not enable it pay nothing beyond the code.
- The `api` module depends on a library jar of `worker`; the hot-path classes now have two callers.
- A second language in the repository with its own toolchain, CI job and dependency updates; four handlers specified
  twice, held equal by shared vectors.
- With the `polyglot` profile `http.call` is unavailable; mixed fleets keep "any worker can run any task".

## Alternatives considered

- **A separate worker gateway service**: isolates the worker API from operator traffic completely and scales on its
  own. Rejected for M8: a fifth deployable with its own HA, database roles, pool sizing and release cycle; the second
  connector, its own filter and pool give the isolation that matters.
- **gRPC with server streaming** (push of claimed tasks, bidirectional heartbeats): lower latency and a typed contract.
  Rejected: arbitrary JSON values become strings or `Struct` (doubles), the API gains a second server stack and HTTP/2
  configuration, proxies need gRPC support, and `curl` stops being a debugging tool.
- **Long poll woken by the outbox reader** (the first version of this ADR): the reader reads the outbox only while an
  event stream is open, so waking waiters would need it in active mode on every replica (parsing every outbox row,
  one per heartbeat); parked requests bring a per-replica claim lock-out, orphaned leases when a parked claim fires
  after the client reconciled elsewhere, proxy timeouts and thread-pool pressure. Polling with the Java backoff has
  none of these; long poll is deferred.
- **The polyglot worker connects to PostgreSQL** and runs the same SQL: no API hop. Rejected: it gives a
  second-language program the database credentials, re-implements `AttemptFailures`, the fan-out planner, the
  completion locking order and the fair claim sequence in Go, where they would drift, and "the protocol" would be SQL.
- **A subset of handlers with a handler-filtered claim**: rejected for M8; the Java claim would have to filter too and
  the fair walk would scan past non-matching rows or need a new leading index column. Narrowing the API's handler set
  with the profile gives the same safety without touching the claim.
- **`http.call` in Go now**: rejected for M8; it is a security port (destination policy) with known divergences from
  the Java implementation and no protocol value. Its requirements are recorded under [Handlers](#handlers).
- **Moving the shared classes to `common`**: forces edits to package-private test access and imports in the Java
  tests, mixing a move with two hot-path extractions. Extracting in place and depending on a library jar keeps the
  Java tests untouched.
- **Rust**: stronger guarantees and no garbage collector; heavier dependency tree and CI build for the same small
  program, and a less direct mapping of the Java worker's interrupt model.
- **Push dispatch** (the API pushes tasks over SSE or WebSocket): needs the API to know each worker's free slots and to
  resolve lost pushes; the claim with reconciliation already solves that.
- **Claim idempotency keys**: a new table written on every claim, for a case reconciliation already handles.
- **JWT or OAuth client credentials**: issuers, signing keys and clock-bound expiry for a single relying party that can
  look a credential up itself. Static bearer credentials with digests, expiry and revocation are simpler.
- **Reusing the operator token for workers**: one secret for two very different powers.
- **Server-chosen worker ids**: ids would change on every restart; `<credential>:<instance>` with incarnations gives
  stable ids and uniqueness.
- **A comparison oracle across fleets** (the first version: the Java fleet's end state as the expected value of the
  Go fleet's): two nondeterministic runs had to agree in timing-dependent fields. Declared expected end states check
  each run on its own.

## Deferred from M8

Cut after review to keep M8 a module of size M. Each can be added later without changing what M8 builds.

| Item | Why it can wait |
|---|---|
| Claims that wait on the server (long poll) | Decided against for now. Most of the gain was the wait between two steps of a chain, and `readied` in the answer of `complete` removes that without a waiting request. What still waits for a poll: the first claim of an idle fleet (up to `max-poll-interval` for one worker, a small part of it for many), due retries, tasks that other idle workers could take, and the rare claim that misses a task just made ready (deviation 30). Build a wait that claims nothing, so that no lease can be orphaned, once a small fleet is measured to need new runs started in under 250 ms. |
| `http.call` in Go and shared destination-policy vectors | A security port with known divergences (see [Handlers](#handlers)); the profile narrows the handler set instead. |
| Routing by worker pool (custom handlers in other languages) | Changes the fair claim and its index; sketched under [Mixed fleets](#mixed-fleets). |
| Tenant- or handler-scoped credentials | Needs the claim to filter (routing). |
| Remote chaos (kill directives) and scenario C13 | The Java chaos path is unchanged; remote halt needs a worker opt-in (`FLOWYARD_CHAOS_ENABLED` on the worker, reported at registration) when it comes. |
| Database-stall scenario C11 | Shared server code; the Java chaos demo covers it. |
| Fairness scenario C14 in CI | Claim parity (test 4) proves the remote claim is the same claim; fairness can be measured in the bench. |
| A Grafana row for workers | The gauge `flowyard_workers` exists; a panel can follow. M8 kept a remote-only session table. The server side and the reports of Java workers came later: [Worker registry](#worker-registry-get-workers). |
| Tracing in Go and trace continuation through the API | The Go worker forwards `traceparent` only. |
| A golden test of metric names and buckets against the Java exposition | Buckets are copied; the names are listed in the docs. |
| Gate B4 (recovery time) | Recovery is lease plus reaper interval on both kinds by construction; C2 checks it. |
| A Java worker over the worker API | The Java worker keeps its direct path. |
| A public Go package for custom handlers | Custom handlers need routing first. |
| Mutual TLS in the API | The proxy can do it. |
| Revoke-and-release of a credential's leases | Releasing could run a still-running handler twice; the reaper path is safe. |
| Exact decimals on the Java paths (worker input, fan-in, fan-out child inputs) | A change of Java behaviour with its own pinning (test 18 records today's). |
| Configurable per-credential rates and session caps | Global defaults suffice for M8. |
| A credentials UI | Operator routes and docs suffice. |
| A Rust worker | The suite admits one later. |

## Review findings

One independent review of the first version (keep the direction, revise with changes and a smaller scope):

| # | Finding | Answer |
|---|---|---|
| F1 | Long poll rested on a false premise: the outbox reader reads only while an event stream is open; parked claims bring lock-outs, orphaned leases and proxy issues | Resolved: long poll deferred; claims return at once with the Java idle backoff; `waitMillis`, waiters, `CLAIM_IN_PROGRESS`, the server-side release on a failed write and test 5 removed. |
| F2 | Sessions not bound to the credential; session ids in URL paths; reconcile without a token could release another worker's tasks | Resolved: every session lookup includes the authenticated credential (`404 SESSION_UNKNOWN` otherwise); session ids only in `Flowyard-Session`; `/sessions/end`, keepalive merged into heartbeats; reconciliation only for the current live session. Tests 3, 6. |
| F3 | Scope beyond an M module | Resolved: the recommended cuts adopted; see [Deferred](#deferred-from-m8). |
| F4 | Cross-fleet oracle and timing bounds made the gate flaky; C14 statistical; long CI | Resolved: declared expected end states per scenario, cross-fleet comparison only for deterministic outputs (C1, C8); lease 3 s, heartbeat 1 s, reaper 500 ms; Go-only and mixed on pull requests, Java-only nightly; Java fleet as boot-jar subprocesses; C5 folded into C3, C11, C13, C14 removed. |
| F5 | Clock bases under-specified; "never earlier than the worker's own" false for Go | Resolved: `leaseRemainingMillis` and `timeoutRemainingMillis` measured just before the response; Go derives `giveUpAt` and `deadline` from them; sentence corrected. |
| F6 | Task logs not state-fenced; remote log volume unbounded | Resolved: remote insert adds `state = 'RUNNING'` and `worker_id`; success line written by the API; 10,000 lines per attempt and a per-credential line rate. Test 11. |
| F7 | "Moved unchanged, tests unchanged" could not hold; telemetry interleaved | Resolved: extraction in place in `dev.flowyard.worker.exec`, no file moves, `nextStartKey` kept as a delegate, a per-sub-claim telemetry listener; `api` uses a library jar of `:worker`; A6 reads "no assertion changed"; gated by B2. Test 17. |
| F8 | `http.call` parity in Go had known security divergences | Resolved by deferral: `http.call` not in the Go worker; the profile narrows the API's handler set; the divergences and what a port must do are recorded under [Handlers](#handlers). |
| F9 | Unauthenticated traffic could load the database and grow the negative cache | Resolved: in-memory credential snapshot reloaded every 5 s (no per-request lookup), a throttle on failed checks (revised after verification N2: authenticate first, failures only, no per-address key). Test 2. |
| F10 | Fan-in and fan-out exactness stated wrongly | Resolved: stated truthfully (fan-in is `loadFanIn`'s object, fan-out child inputs from `FanOutPlanner`, both `double` on both paths); exact for inputs, params and plain outputs; pinned by test 18; exact decimals deferred. |
| F11 | The remote release bound duplicated `RELEASE_UNRECORDED` without its delay | Resolved: every remote release is `RELEASE_UNRECORDED` with `unrecordedReleaseDelay` and the shared limit of 3 through `OutcomeRecorder`; no new SQL. Test 10. |
| F12 | Fail-closed authentication against `allow-anonymous` and the filter order unspecified | Resolved: filter order stated (`PortRouteFilter`, `ApiTokenFilter` skipping the worker port, `WorkerAuthFilter`), worker authentication independent of `allow-anonymous`, `/error` and actuator `404` on the worker port. Test 1. |
| F13 | Lease counting called index-backed; session concurrency capped only one claim | Resolved: wording corrected (the `RUNNING` partial index filtered by `worker_id`); live leases capped per session at its `concurrency` and per credential at `maxLeases`. Test 4. |
| F14 | Second connector's executor and the pool's acquire timeout | Resolved: virtual-thread executor set on the added connector; worker pool `connection-timeout` 2 s mapped to `503`; the pool is held by a non-`DataSource` holder bean (revised after verification N1). Tests 1, 13. |
| F15 | Bench gates not measurable as written; thresholds guessed | Resolved: B2 is the full existing gate suite against `main` at existing thresholds; B1 report-only with a 0.5x floor and a breakdown; B3 is a report-only chain step time that includes the HTTP hops, with poll settings equal to Java's (revised after verification N3); B4 dropped; metric scraping stays Java-only. |
| F16 | `complete` accepted past the attempt deadline | Resolved: the binding read returns the deadline; `complete` past it plus one heartbeat interval records `ATTEMPT_TIMEOUT`. Test 8. |
| F17 | R2's justification inaccurate | Resolved: reworded (`MARK_DEAD` and `CANCEL_TASKS` keep `worker_id`; safety rests on fresh tokens and token-fenced writes). |
| F18 | Statement shapes of the binding read and heartbeats unspecified | Resolved: the binding read returns the columns to rebuild `ClaimedTask`; heartbeats renew in one autocommit update and classify only missing rows; start lines best effort. |
| F19 | Bootstrap upsert could un-revoke or replace a digest | Resolved: `INSERT ... ON CONFLICT DO NOTHING`, a warning on a differing digest, banner kept. Test 2. |
| F20 | Chaos halt without worker opt-in | Moot for M8 (remote chaos deferred); the opt-in is recorded as a requirement for when it comes. |
| F21 | One claim policy, fan-in read cost, Go dependency graph, replaced sessions, NUL check memory | Resolved: `ClaimLoop`'s defaults with a startup warning on divergence; fan-in reads limited per lease; tracing deferred so the module graph is `client_golang` only, checked as a whole; task calls of replaced sessions honoured; streaming U+0000 check. |

### Verification of the revision

A second, short pass over the revised text found nine points, folded in:

| # | Point | Answer |
|---|---|---|
| N1 | A second `DataSource` bean switches off Boot's pooled datasource auto-configuration and `JdbcConnectionDetails` | The worker pool lives in a holder bean (`WorkerApiDatabase`), not a `DataSource` bean; no `@Primary`; test 1 confirms the auto-configured beans are unchanged against Spring Boot 3.5. |
| N2 | The per-address pre-authentication throttle could lock out valid workers behind the proxy | Authenticate first (in-memory snapshot); only failed checks are throttled, per replica, by delaying their `401`; a valid token is never refused. |
| N3 | B3 failed by construction (different poll backoff) and missed the HTTP hop | `flowyard.worker-api.poll-interval` and `max-poll-interval`, set by the bench to the Java values; B3 is a report-only chain step time (`child.finished_at - parent.finished_at`) that includes both hops; fixed worker count and slots. |
| N4 | Filter order undefined; `ERROR` dispatch bypassed the port filter; Tomcat limits only on the main connector | Explicit orders (`ApiTokenFilter` moves to `HIGHEST_PRECEDENCE + 10`); `PortRouteFilter` on `REQUEST` and `ERROR`; worker filters never call `sendError`; Tomcat limits copied to the added connector. |
| N5 | The 3 s lease risked flaky attempt counts; fleet sizes unstated | Short timings only for the fault group (C2, C3, C9, C10, C12); the normal group runs with lease 10 s and heartbeat 2 s; fleets started once per group and awaited; Go-only is 2 workers, mixed is one of each. |
| N6 | B2 was defined for a state that does not exist on the extraction's pull request | B2 runs twice: on the extraction PR and on the final M8 PR with the worker API enabled and idle. |
| N7 | The database log-budget count read every line of the task and raced | An in-memory counter per lease token on the replica, taken atomically; approximate across replicas by design. |
| N8 | Narrowing the handler set did not cover stored definitions | `RunCreator` checks the expanded run's handlers at run creation, trigger firing and re-run (`409 HANDLER_UNAVAILABLE`); a startup warning lists affected workflows; refusing to start rejected. Test 3a. |
| N9 | Restart under the same id; fan-in on a finished task; credential expiry and `401`; virtual-thread pinning | Registration retried until the old session expires and the first claim reconciles; fan-in requires `RUNNING`; `expires_at` checked per request and the worker's `401` behaviour specified; the claim lock is a `ReentrantLock`. Optional trims also taken: B3 report-only, the per-token fan-in read count dropped. |

## Open points to check at implementation

- Binding routes to connectors in Spring Boot 3.5 with Tomcat: the local port of the request in `PortRouteFilter`, the
  virtual-thread executor on the added connector, and that error handling on the worker port never reaches `/error`.
- That the library jar of `:worker` can be built beside the boot jar without `application.yml` and without pulling the
  worker's Spring configuration into the API.
- Micrometer's default bucket boundaries for the worker's timers in the version in use, to copy into Go.
- Whether the Java worker's Jackson configuration reads floats as `double` (test 18 records it).
- The cost of the binding read and the batched start-line insert on the chain step time (B3).
- The plan of the lease-count statement (the `RUNNING` partial index filtered by `worker_id`) with thousands of
  running tasks.
- `govulncheck`'s network access on the CI runner (vulnerability database download).
- The second Hikari pool's interaction with `IsolationGuard` and with ADR 0009's history session settings.

## Deviations

Where the implementation differs from the text above, and why.

| # | Where | Deviation | Reason |
|---|---|---|---|
| 1 | Filters | `ApiTokenFilter` keeps `HIGHEST_PRECEDENCE` and skips every request that arrived on the worker port (it checks the port itself); `PortRouteFilter` runs at `HIGHEST_PRECEDENCE + 2` and `WorkerAuthFilter` at `+ 3`, before `RequestSizeFilter` (`+ 10`), which skips requests of the worker port. | Moving the token filter broke the order other filters rely on (`InstanceHeaderFilter` at `+ 1`, `WebhookPathIT`); with the token filter skipping the worker port by its port, no filter reads a worker request before the port filter, which is what N4 asks. |
| 2 | Claim | `leaseRemainingMillis` and `timeoutRemainingMillis` are the lease and `timeout_ms` minus the time since the claim was sent, on the API's monotonic clock, not `lease_until - clock_timestamp()` read from the database. | No extra statement per claim. The lease and `started_at` the claim writes are no earlier than the send time, so the values are never later than the database's (they are shorter by at most the claim's duration). |
| 3 | Complete | The output is read into a tree (decimals as `BigDecimal`, the body bounded at 4 MiB) and checked with the shared `OutcomeRecorder.containsNul`, not with a streaming parser. To bound the heap in aggregate, at most `max-large-bodies` (4) requests with a body over 64 KiB (or of unknown length) are read at once per replica, the next is `429` with `Retry-After`, and as many fan-in reads (each answer up to `max-fan-in-bytes`) are served at once, a separate budget; both bounds are per replica, not per credential, so one credential can take every permit; the worker connector accepts `max-connections` (512) connections; the reader limits nesting to 64 levels and numbers to 1,000 digits. | The tree is what `OutcomeRecorder.success` takes; one 4 MiB body can take tens of MB of heap, so the number read at once is what has to be bounded (review of part 2, finding 2). Exactness is kept: the stored output keeps every literal. |
| 4 | Wire format | Duplicate member names are refused everywhere in a request body, inside `output` and log messages too. | Strict duplicate detection is a parser setting for the whole document; an output with duplicate members means something different in jsonb (last wins) than in most JSON readers, so refusing it is the safe side. |
| 5 | Results | Task results carry no `error` member; the stored error is read through the operator API. | The worker gets what it needs to act (`result`, `retryInMillis`, `attempt`); the error text it caused is in the task row and the task log. |
| 6 | Go worker | No third-party module: the Prometheus text exposition is written by the worker itself (`internal/telemetry`); CI checks that `go list -m all` is the main module only. `go.mod` pins the toolchain `go1.27.5`. | Four counters, a gauge and three histograms do not justify a dependency tree; the toolchain pin makes `govulncheck` clean (Go 1.27.0's standard library has fixed vulnerabilities in `net/http`, `crypto/tls`, `crypto/x509` and `encoding/json`). |
| 7 | Handler set | The run-creation check covers every task of the definition, also on a re-run whose upstream tasks are copied and never run again. | The check lives in `RunCreator.expand`, the one place every path goes through (review of part 1); refusing a re-run of a definition with an unavailable handler is the conservative side. |
| 8 | Handler set | `HandlerProperties` ignores blank names, so an empty `FLOWYARD_HANDLERS_KNOWN` (as `docker-compose.yml` passes by default) keeps the built-in set. | Compose cannot leave a variable unset; an empty name would have narrowed the set to nothing. |
| 9 | Benchmark | B1 and B3 are measured by a separate script, `scripts/bench/polyglot.sh`, with its own report and floor verdict; `bench.sh` and `compare.sh` are unchanged. | Both are report-only; the gate machinery (`compare.sh`, TSV kinds) is needed only for B2, which runs `bench.sh --gate` unchanged. Run (b) of B2 sets `FLOWYARD_WORKER_API_ENABLED=true` in the environment. |
| 10 | Observability | No Grafana changes: the `worker_kind` variable and the two worker API panels are not added. | The metrics and labels exist and are documented; editing the provisioned dashboard waits for the Workers view and its artboard (deferred), which will decide what to show. |
| 11 | Tests | Test 3a covers runs created through the API; the re-run and trigger firing variants are not automated (they take the same `RunCreator.expand`). Test 2's statement count reads `pg_stat_user_tables`. Test 4's parity compares the task keys two claims take, not two claims on one snapshot. Test 7 does not compare history entries. Automated in `WorkerApiProtectionIT` and `WorkerApiIT`: the bulkhead (`503` within about 2 s with the pool exhausted while `GET /runs` answers), revocation within 5 s under that saturation, a valid credential answered at once during a bad-token flood with `429` past `max-auth-delayed`, the request and log line rates, fan-in refused for a finished task and for a second concurrent read, the large-body bound and parallel claims within the session cap. | The remaining gaps exercise shared code covered elsewhere: `RunCreator.expand`, the claim functions and the history triggers. |
| 12 | Conformance | C3's raw-client stale-token calls are asserted in the API's integration tests (`WorkerApiIT`), not in the scenario; C6 checks that the holder logged the cancellation rather than its free slot. The API runs as a process (its boot jar), like the workers. | The scenario's pause leaves no token to replay from outside; the log line is observable for both kinds. A process API needs no Spring test context and mirrors a deployment. |
| 13 | Smoke | `scripts/polyglot-smoke.sh` runs the two fan-out examples (every task's worker kind checked), not every smoke workflow. | `scripts/smoke.sh` runs no workflow; the fan-out examples cover every handler of the profile but `fail.randomly`. |
| 14 | Java worker | The Java worker's meters gain `worker_kind="java"`; `OutcomeRecorder.Listener` gains a default `failureRecorded` callback, used only by the worker API. | The label the ADR asks for; the callback is how the API learns the retry policy's answer without changing the recorder's behaviour for the Java worker. |
| 15 | Claim | The caps are counted and the tasks claimed in one transaction under a per-credential lock: first a `ReentrantLock` per credential in the JVM (waited for up to 2 s holding no connection of the worker pool), then `pg_try_advisory_xact_lock(1179408730, hashtext(credential))`; a claim that misses either answers empty and `capped`, and the worker backs off. Claims of one credential are therefore serialised cluster-wide. A follow-up statement that fails rolls the whole claim back instead of reporting the rows taken so far. | Counting outside a lock let parallel claims pass the same count and exceed the session's `concurrency` and the credential's `maxLeases` (review of part 2, finding 3); waiting on the database lock held a pooled connection, so many claimers of one credential could starve that replica's heartbeats (verification, point A). A fleet that needs claim parallelism uses several credentials; B1 measures one credential. **Superseded by 22**: the caps hold as before, the cluster-wide serialisation does not remain. |
| 16 | Credentials | The snapshot is reloaded from the main pool, not from the worker API's own. | Workers saturating their pool must not hold off the reload, which is how a revocation reaches a replica (review of part 2, finding 4). |
| 17 | Credentials | The cap of 1,000 credentials is checked in the insert itself; concurrent creates can overshoot it by a few, and the snapshot loads every row. | A count before the insert raced, and the snapshot's former `LIMIT` would have dropped credentials silently. |
| 18 | Filters | `InstanceHeaderFilter` skips requests of the worker port. | In anonymous mode it put `X-Flowyard-Instance` on every worker-port response, `401` and `404` included, showing the container id to the worker network (verification, point B). |
| 19 | Gate B2 | The second run (final pull request, worker API enabled and idle) passed 32 of 33 gates and missed `f7.utilisation_pct` by 0.01 points: -3.01 against a limit of -3 (`main` 88.94, 88.61, 89.15; branch 88.35, 85.93, 85.04). It was accepted as noise; the threshold is unchanged. | An interleaved F7-only comparison afterwards, three rounds of three repetitions per side with alternating order, gave medians of 89.79 (`main`) and 89.60 (branch), -0.19 points, and means of 89.27 and 89.34. `main` itself had a repetition at 86.72, so dips of 2 to 3 points are not specific to the branch. In the official run `main` was measured after the branch, because the first baseline failed to start. |
| 20 | Benchmark B1 | B1's first run failed its 0.5x floor in all four cells (table below): a Go fleet stopped at 140 to 156 tasks/s whatever its size. The floor, the bench's inputs and its single credential are unchanged; the defaults and the claim were at fault and are fixed in 21 to 25. | Measured one factor at a time, 2,000 or 8,000 tasks, with the rejection counters, the worker API pool's meters, the claim's wait and transaction time and sampled wait events. Each fix exposed the next limit. |
| 21 | Limits | Claims that return at least one task and did not ask to reconcile, and calls that record an outcome, do not count against the request rate; the rate of all other calls is `requests-per-second` (200) plus one per lease of the credential's `maxLeases`, burst twice that. | First limit: 2,780 calls in 12.7 s, i.e. the 200 per second and its burst, with 1,071 `rate_limited` answers while the API and PostgreSQL were at about 75 % of one CPU. Lifting only the rate gave 547 to 623 tasks/s at 4 workers. An exempt claim takes tasks out of the queue and an exempt outcome ends an attempt, so a loop of them consumes tasks or attempts and ends with the queue; it is not slowed down (threat model). Leases bound only how many tasks are held at once, not how often they are claimed. A reconciling claim always counts: it also hands tasks back, up to three times without spending an attempt (26). An honest worker reconciles on its first claim and after a failed one. A `maxLeases` far above the default also lifts the rate. |
| 22 | Claim | Claims of one worker id are serialised (JVM lock, then the advisory lock class 1179408731), which keeps a session within its `concurrency`. While the sum over the credential's workers of the larger of leases held and live session concurrency is at most `maxLeases`, its sessions claim in parallel under the credential's lock in shared mode; beyond that sum the lock is taken exclusively and the leases are counted, as in 15. A claim that finds the sum exceeded sends the credential's claims on that replica straight to the exclusive lock for 5 s; then the sum is checked again. Registering and ending a session take the worker's lock, and the claim checks in its transaction that its session is current. A waiting claim holds no pooled connection; a lock held elsewhere is tried again (2 to 20 ms apart, up to 2 s). Registering and ending do wait in the database, holding a connection, for at most one claim transaction. Claim transactions use at most half the pool; the other half is shared by everything else, and heartbeats have no reserved share. The start lines are written after the locks are released. | Second limit: with the rate lifted, claims waited 41 ms on average for a 3.9 ms transaction (22 s of waiting per 2,000 tasks at 8 workers). After the change the wait is 0.2 ms. Parallel claims with a fitting and with an exceeding allowance, a session that comes back with fewer slots, the return to parallel claims, sessions that change during a claim, heartbeats beside many claimers in both modes and a lock held by another replica are tested in `WorkerApiIT`. |
| 23 | Logs | The first 10 lines of an attempt do not count against the credential's line rate; they are taken from the attempt's counter before the rate is asked, so calls at the same time share them. | Third limit: every short task writes a line or more, so 1,000 lines per second were also a limit of about 1,000 tasks per second. With the rate set to 200 to show it: 190 tasks/s and 2,681 `log_rate` answers before, 529 to 597 tasks/s after. |
| 24 | Logs | The worker API's inserts of task log lines commit with `synchronous_commit = off`, set inside the insert statement (no extra round trip). Claims, outcomes, releases and renewals wait for the flush as before. Lines written before an outcome are durable when the outcome is, because a flush covers all WAL before it; a crash of the database server can lose the newest lines (under a second), and "attempt N succeeded", written after its outcome, can be lost while the success is kept (no longer: 27). The Java worker's log lines stay synchronous (ADR 0005, stage 2). | Fourth limit: a task waited for three flushes, each holding one of the pool's 8 connections. The second full run therefore failed one cell (8 workers, 2,000 tasks: 0.48, repetitions from 770 down to 477): in those seconds all 8 connections waited for the WAL flush. This machine's disk does that at intervals, and a bare PostgreSQL under `pgbench` drops from 5,600 to between 2,000 and 3,500 commits per second in the same way. Alternating runs of both versions, 12 each: median 736 before, 951 after; in such a dip 510 to 525 before, 641 after. ADR 0005 found no gain for the Java worker, whose larger pools share each flush among many commits. |
| 25 | Pool | `db-pool-size` stays 8; its waits are now metered (`hikaricp_*{pool="worker-api"}`), as are the claim's wait and transaction time by mode. | Before 24, pools of 8, 12 and 16 gave medians of 602, 630 and 678 tasks/s. About 12 % does not justify 8 more connections for every replica against PostgreSQL's default of 100; a busy deployment can raise it. Running a whole `complete` on one connection was tried too and gave nothing above the noise. |
| 26 | Claim, reconciliation | A task that a reconciling claim hands back (leased to the worker id and not in `held`) follows the rule of `release`: the attempt is taken back, `release_count` goes up and the task waits 500 ms, 1 s, 2 s; the fourth hand-back or release since the last counted attempt is a failed attempt (`HANDLER_ERROR`, "no outcome after 4 claims ...") with the normal backoff and dead-letter path. The same claim therefore does not return a task it released; one it counted as failed can come back in the same answer when its backoff, drawn from 0 up, has already passed. One statement locks the rows in ascending id and checks that the session is still current, one releases, three record all retries; only a task's last attempt is recorded in a transaction of its own, as it takes the run lock first. The "handed back" warning is one per minute, credential and replica, with totals. `RELEASE_UNKNOWN_CLAIMS` and the Java worker are unchanged. | A worker that always sent `reconcile: true` with an empty `held` never finished its tasks, and since no attempt was spent they never reached the dead-letter queue; the same held for a task that kills its worker on every run. The bound is the one of `release`, with one shared counter, because it guards the same thing and a mix of both must not double it. It leaves room for honest recovery: a flapping network must lose the reply of four claims of the same task in a row to spend one attempt (twelve with the default of three attempts to dead-letter it), while the delays give other workers the chance to take the task. A worker restarted four times while holding the same task spends one attempt, which is right, as the task may be the cause; the start of each session waits for the old one to expire anyway. Not covered, as before: a claim that commits only after its client gave up and reconciled. That reconciliation finds nothing, and the claim's tasks stay `RUNNING` with nobody working on them until a later reconciliation hands them back or, usually, their lease expires, which spends an attempt. The worker sees nothing of it but the task coming back later with a higher `attempt`; the reason is in the task's error, its log and its history. The Java worker hands back only after a claim of its own process failed, never at startup, so a crash already costs an attempt there. |
| 27 | Logs, complete, fail | A repeated call is recognised on every replica. `worker_lease_receipt` (V20) holds one row per lease that needs one. A log batch with a `seq` raises the row's number in the statement that inserts its lines, so both are stored or neither; a number that does not rise writes nothing, and the lines go back to the attempt's budget and the credential's line rate. A failed attempt stores the retry policy's answer in its own transaction, and a repeat of `fail` or `complete` gets it with `replayed: true` and what is left of the delay; a replay counts against the request rate. The lookup also runs when the write itself finds the lease gone, so two equal calls at the same time are both answered. A success carries up to 10 log lines and "attempt N succeeded" into its transaction. More lines, the lines of a fan-out source, which holds the run lock, and those of every other outcome are written first, under the number 2147483647, which no worker may use; a success leaves out carried lines that are stored under it already, from an earlier call whose outcome could not be recorded. A `release` and a reconciling claim leave no receipt, also when they count as a failed attempt. The leader deletes rows after the longer of 10 minutes and two leases, never that of a running attempt. | Workers had to drop a batch on any unclear failure, and lines carried by an outcome could be stored twice when the API died between them and the outcome. Not chosen: a batch id on `task_log` (a permanent column and index entry on the largest table), numbers in memory (a repeat can reach another replica), the last token on `task_instance` (a change of the hot statements of every worker). The table is logged because a number must not survive, or be lost, without its lines. Its fill factor stays 100: with 32 attempts sending 3 or 20 batches each, 99.2 to 99.9 % of the updates were heap-only already. The receipt adds one insert to a failed attempt. A success writes none, unless its lines are written first (a fan-out source, or more than 10), and it saves the separate commit of up to 10 lines and of the success line; that line now waits for the flush with its outcome (24). **Lock order:** a failed attempt writes the receipt last, after it locked the task. One that schedules a retry locks it `FOR UPDATE`, which conflicts with the key share lock of `task_log`'s foreign key. The batch statement therefore takes that key share lock before it touches the receipt; otherwise a late batch and the failure could wait for each other. Such a batch waits for the retry, sees that the lease is gone and writes nothing. A last attempt locks the task `FOR NO KEY UPDATE` (`LOCK_TASK_AND_DESCENDANTS`), as a success does, which does not stop the batch: there is no deadlock, since the batch holds its task lock already when it waits for the receipt, but its lines can be stored just after the task became `DEAD`. |
| 28 | Complete | The answer to a success recorded now has `readied`: the tasks it made `READY`, by promotion or by a fan-out. | In B3 a chain step takes about 205 ms on both kinds because the worker that finished the parent sleeps its idle backoff with free slots. The number tells it when a claim is worth a request; it costs nothing, since the promotion already reports its rows. |
| 29 | Go worker, logs | The Go worker numbers the log batches of a task when the session offers `log-seq` and repeats a batch with the same number and lines after a transport error, `429` or `5xx`, for at most 5 s, never past the task's give-up time nor into the last 250 ms before the attempt's deadline; then it drops the batch and logs a warning. Once the handler has ended, the batch in flight and the lines beyond the 100 that the outcome carries have 1 s together; the same holds for all lines before a task is handed back at shutdown. One call of a numbered batch takes at most 3 s, so that a hanging connection leaves time for a repeat. A numbered batch answered `400 INVALID_REQUEST` is sent again without a number, unless an earlier call may have stored it. If that is accepted, the replica is an older one and nothing is numbered until the next registration. A batch without a number is sent once. At most 10,000 lines wait per task, and `budget_exhausted` ends the sending. Flushing moved from the task's supervisor to one goroutine per task. | Before 27 a batch was dropped on any error, so a short outage of a replica left holes in the task log. In the supervisor a repeat would have delayed the give-up check and the end of a finished handler, and a handler that logged 50 lines waited for the call. Log lines must not cost a finished task its success: past the deadline the server records a timeout. |
| 30 | Go worker, claim loop | A success answered with `readied` above 0 ends the idle wait of the claim loop, which claims at once and starts its backoff again. Signals are not counted: several before a claim cost that one claim, one that comes while a claim is in flight costs one more. That claim is not certain to find the tasks: for up to `claim-recheck` (100 ms) after a fair claim that saw a single open lane the server asks only that tenant and priority, and a claim that does not get its locks within 2 s answers empty. Such a task waits for the next poll, as before. The backoff after a failed claim is not cut short. | With 28 the worker that finished a parent takes the next chain step without sleeping. Claiming after every success would spend the request rate on empty claims. After a failed claim the next one reconciles, which always counts against the rate. Other idle workers are not woken, so a wide fan-out is still shared at their next poll, and new runs and due retries wait for a poll as before. |

B1 before and after, tasks/s (medians of 5 repetitions, one credential with default limits, floor 0.5x):

| Workers x 8 slots | Tasks | Java, first run | Go, first run | Ratio | Java, final | Go, final | Ratio |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 4 | 2000 | 1114.0 | 156.2 | 0.14 | 1104.3 | 811.3 | 0.73 |
| 4 | 8000 | 984.1 | 146.3 | 0.15 | 982.6 | 711.9 | 0.72 |
| 8 | 2000 | 971.8 | 139.7 | 0.14 | 1026.3 | 944.2 | 0.92 |
| 8 | 8000 | 909.1 | 141.4 | 0.16 | 1002.3 | 845.5 | 0.84 |

B3 in the final run: p50 and p99 of 203.4 and 211.5 ms for Java, 207.1 and 208.9 ms for Go. What remains between the kinds is the extra hop and the worker API's pool: each task takes about six
connections from 8 shared by the whole fleet, where every Java worker brings a pool of its own (17 in this bench), and
the claim and the outcome each still wait for a flush. A credential whose workers have more slots than its `maxLeases`
claims serially (22) and stays slower for very short tasks.
