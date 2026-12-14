# HTTP API

The API listens on port 8080. The web dashboard reaches it under `/api` (nginx and the Vite dev proxy strip the
prefix), so `GET /api/runs/{id}` in the browser is `GET /runs/{id}` here. Errors are
[RFC 7807](https://www.rfc-editor.org/rfc/rfc7807) problem details (`application/problem+json`) with a `type` of
`urn:flowyard:problem:{invalid-workflow|not-found|bad-request|conflict|payload-too-large|unauthorized|`
`method-not-allowed|not-acceptable|unsupported-media-type|too-many-requests|unavailable|internal}`. Errors raised by
the framework itself (a path or query parameter of the wrong type, an unknown route, a wrong verb or media type) use
the same types; a conversion error names the parameter (`parameter 'id' has an invalid value`) without echoing the
value or Java types. A query parameter containing U+0000 (`%00`) is a `400` bad request (PostgreSQL text cannot
hold it); in the path Tomcat refuses it with its own `400` page. Timestamps are ISO-8601 strings.

The API may run as several replicas behind one proxy ([deployment.md](deployment.md#several-api-replicas)); every
route works on every replica. Every response to a request that passed authentication carries
`X-Flowyard-Instance: <instanceId>`, the replica that answered (rejected requests do not carry it).

## Authentication

Every route requires the operator token: `Authorization: Bearer <token>`. The token is set with
`FLOWYARD_API_TOKEN` (property `flowyard.security.api-token`) and must be at least 24 characters without
whitespace; `docker-compose.yml` defaults it to `flowyard-local-dev-token-change-me`, so change it
(`export FLOWYARD_API_TOKEN=$(openssl rand -base64 32)`) before the stack is reachable by anyone else. There is a
single token and no user accounts; whoever holds it can do everything the API offers.

- A missing, malformed or wrong token is `401` problem+json, `type` `urn:flowyard:problem:unauthorized`, with
  `WWW-Authenticate: Bearer` and no detail about what was wrong. The scheme name is case-insensitive, the token is
  compared in constant time.
- Open without the token: only `GET` and `HEAD` of `/actuator/health`, `/actuator/health/liveness` and
  `/actuator/health/readiness` (exact paths), and `POST /hooks/<lower-case canonical UUID>` (a webhook, signed per
  trigger, see [Webhooks](#webhooks)). Every other path, verb or spelling (trailing slash, other case,
  percent-encoding, `;` parameters, dot segments, other actuator endpoints) needs the token; the check runs before
  any other filter, so an unauthenticated request body is never read.
- The browser's `EventSource` cannot send headers, so `GET /events` also accepts a ticket, see
  [below](#tickets).
- Fail closed: the API refuses to start without a token, or with one shorter than 24 characters. Only
  `FLOWYARD_ALLOW_ANONYMOUS=true` (`flowyard.security.allow-anonymous`) without any token starts it with every route
  open, after a loud warning in the log; when a token is configured as well, the token wins. The compose default
  token is accepted (the one-command demo keeps working) but logged as a loud warning at startup.
- Rejected requests are logged at `WARN`, at most one line per minute: the number rejected since the last line and
  the latest method, path and client address. Headers, the query string and presented tokens are never logged.
- Cross-site requests from a browser cannot add the header, so a page on another origin cannot start or cancel runs
  through a user's browser; CORS stays disabled.

The web dashboard asks for the token on its sign-in screen, keeps it in `sessionStorage` and sends it on every
request.

### Tickets

`POST /events/tickets` (with the token) returns `201` and `{"ticket": "<43 url-safe characters>", "expiresAt":
"..."}`. `GET /events?ticket=<ticket>&runId=` then opens the stream without a header. A ticket opens one stream,
once, within 30 s (`FLOWYARD_EVENTS_TICKET_TTL`); an unknown, used or expired ticket is `401` problem+json before
the stream starts. A ticket is valid on every API replica and single use across them: it is a 128-bit random nonce
with a 128-bit MAC (keyed from the operator token, so a forged or malformed ticket is refused without touching the
database), stored in the database (its SHA-256 digest only) and deleted by the one stream it opens, on whichever
replica. Expiry follows the database clock; a database crash invalidates outstanding tickets. At most 10,000
unexpired tickets exist (`429` beyond); when the database cannot be reached, issuing or redeeming a ticket is `503`
`unavailable`, not `401`. Fetch a new ticket before every (re)connect. A client that can send headers may also call
`GET /events` with the token instead.

## REST

| Endpoint | Response |
|---|---|
| `POST /workflows` | Registers a definition ([workflow-definition.md](workflow-definition.md)); `201` new version, `200` unchanged. `application/json` (or `application/*+json`) only: YAML media types get `415` with a pointer to the compiler ([workflow-as-code.md](workflow-as-code.md)) |
| `POST /workflows?dryRun=true` | Validates exactly like a registration and writes nothing: `200` `{name, outcome, version, definition}` with `outcome` `new-workflow`, `new-version` or `unchanged`; the same `400` as a registration when invalid; any `dryRun` value other than `true` or `false` is a `400`, see [Dry run](#dry-run) |
| `GET /workflows` | `{items: [{name, latestVersion, versionCount, updatedAt}]}` |
| `GET /workflows/{name}` | `{name, latest, versions: [{id, version, createdAt}]}` |
| `GET /workflows/{name}/versions/{v}` | One stored version |
| `POST /workflows/{name}/runs` | Optional body `{"params": {...}, "version": 2}`; `201` with the run (as `GET /runs/{id}`) |
| `GET /runs?page=0&size=20&workflow=&trigger=` | `{items: [{id, workflowName, workflowVersion, state, createdAt, finishedAt, taskCounts}], page, size, total}`, newest first, `size` at most 100; `trigger={id}` only runs that trigger started |
| `GET /runs/{id}` | `{id, workflow: {id, name, version}, state, params, createdAt, finishedAt, taskCounts, tasks, edges, fanOuts, trigger}`; `trigger` is `{id, name, kind, firingId, source, scheduledFor}` for a run a trigger started, else `null` |
| `POST /runs/{id}/cancel` | `200` with the cancelled run (as `GET /runs/{id}`); `409` when the run already finished, `404` when unknown |
| `GET /tasks/{id}` | Task detail with `attempts` |
| `GET /tasks/{id}/logs?afterId=&limit=` | `{items: [{id, attempt, ts, level, message}], nextAfterId}` |
| `GET /dlq?page=0&size=20` | Dead-lettered tasks ([execution-model.md](execution-model.md#dead-letter-queue)) |
| `POST /dlq/{taskId}/requeue` | `{taskId, state, attempt, runId, runState}`; `409` when not dead-lettered |
| `POST /events/tickets` | `201` `{ticket, expiresAt}`, see [Tickets](#tickets) |
| `GET /events?ticket=&runId=` | Server-sent events, see below |
| `GET /chaos` | `{enabled, minIntervalMillis, maxStallSeconds, workers, events}`, see [Chaos](#chaos) |
| `POST /chaos/workers/{workerId}/kill?incarnation=` | `202` `{id, kind, target, seconds, ts}`; `404` when chaos is off or the worker (incarnation) is not live |
| `POST /chaos/database/stall?seconds=5` | `202` `{id, kind, target, seconds, ts}`; `404` when chaos is off |
| `GET /internals/claim-plan` | Plan of the claim query, see [Internals](#internals-get-internalsclaim-plan) |
| `GET /cluster` | Control-plane replicas, leader and term, see [Cluster](#cluster) |
| `GET /workers` | `{sampledAt, truncated, workers}`: worker processes, their state and what they hold, see [Workers](#workers) |
| `/triggers...`, `POST /hooks/{triggerId}` | Cron and webhook triggers, see [Triggers](#triggers) |

### Dry run

`POST /workflows?dryRun=true` takes the same body, token and limits as a registration and runs the same checks
(parsing, validation, input sizes, U+0000), then reads the latest version of the name without a lock and reports
what a registration would do:

```json
{"name": "fanout-thumbnails", "outcome": "unchanged", "version": 3, "definition": {"name": "fanout-thumbnails", "tasks": []}}
```

`version` is 1 for `new-workflow`, the latest plus one for `new-version` and the latest for `unchanged`;
`definition` is the stored form the registration would produce (defaults filled in). Nothing is written, so no
version is created and no trigger sees one. The answer is advisory: a concurrent registration can change it. The
parameter must be exactly `true` or `false`; `?dryRun`, `?dryRun=`, `?dryRun=1`, `?dryRun=yes` and a repeated
parameter are `400` and write nothing ([ADR 0011](adr/0011-workflow-as-code.md)).

### Tasks in `GET /runs/{id}`

`tasks` are in definition order; `edges` are `{parent, child, fanOut}` task keys; `taskCounts` maps state to count.

```json
{"id": "6f0c...", "key": "load", "taskKey": "load", "handler": "echo", "state": "RUNNING",
 "attempt": 1, "maxAttempts": 3, "availableAt": "...", "leaseUntil": "...", "workerId": "worker-1",
 "idempotencyKey": "...", "hasOutput": false, "error": null,
 "createdAt": "...", "updatedAt": "...", "startedAt": "...", "finishedAt": null, "fanOut": null}
```

Task `input` and `output` are not part of the run: outputs can be large (an HTTP response body), and the run is
read often, so the response size stays bounded by the task count. `hasOutput` says whether `GET /tasks/{id}` has
an output to show.

`key` and `taskKey` hold the same value. `startedAt` is the last time the task became `RUNNING` (its current or
latest attempt); `finishedAt` is set when it reaches `SUCCEEDED`, `DEAD`, `CANCELLED` or `UPSTREAM_FAILED` and
cleared when it leaves that state again (a dead-letter requeue). A database trigger maintains both and sets
`updatedAt` to `clock_timestamp()` on every state change, so the three agree with the event timestamps.

### Fan-out in `GET /runs/{id}`

A run of a workflow with a fan-out ([workflow-definition.md](workflow-definition.md#fan-out-and-fan-in),
[ADR 0006](adr/0006-dynamic-fan-out.md)) grows while it runs: when the source task succeeds, its children are
added. The same shape is returned by `POST /workflows/{name}/runs` and `POST /runs/{id}/cancel`:

```json
{"id": "6f0c...", "workflow": {"id": "...", "name": "thumbnails", "version": 1}, "state": "RUNNING",
 "taskCounts": {"SUCCEEDED": 1, "READY": 2, "PENDING": 2},
 "tasks": [
   {"id": "a1...", "key": "list", "taskKey": "list", "handler": "echo", "state": "SUCCEEDED", "fanOut": null},
   {"id": "b1...", "key": "resize[0]", "taskKey": "resize[0]", "handler": "sleep", "state": "READY",
    "fanOut": {"key": "resize", "index": 0}},
   {"id": "b2...", "key": "resize[1]", "taskKey": "resize[1]", "handler": "sleep", "state": "READY",
    "fanOut": {"key": "resize", "index": 1}},
   {"id": "c1...", "key": "collect", "taskKey": "collect", "handler": "collect", "state": "PENDING", "fanOut": null},
   {"id": "d1...", "key": "publish", "taskKey": "publish", "handler": "echo", "state": "PENDING", "fanOut": null}],
 "edges": [
   {"parent": "list", "child": "resize[0]", "fanOut": null},
   {"parent": "list", "child": "resize[1]", "fanOut": null},
   {"parent": "list", "child": "collect", "fanOut": "resize"},
   {"parent": "resize[0]", "child": "collect", "fanOut": null},
   {"parent": "resize[1]", "child": "collect", "fanOut": null},
   {"parent": "collect", "child": "publish", "fanOut": null}],
 "fanOuts": [
   {"key": "resize", "from": "list", "path": "$.items", "handler": "sleep", "maxAttempts": 3, "maxItems": 50,
    "joins": ["collect"], "expanded": true, "count": 2}]}
```

(Task objects shortened; every field above stays.)

- `tasks[].fanOut`: `null` for a task of the definition, `{key, index}` for a fan-out child (key `<fanOut>[<index>]`).
  Fan-out entries themselves are never in `tasks`; they are in `fanOuts`.
- `tasks` order: definition order, the children of a fan-out at the position of its definition entry, ascending
  `index`. `edges` are ordered by child, then parent, with the same positions.
- `edges[].fanOut`: the fan-out key on a *structural edge* (`from -> join`, present from run creation and never
  removed; it orders the join after the source before the children exist), otherwise `null`. An edge that is also
  an explicit dependency carries `null`. Clients do not draw structural edges and treat a missing field as `null`.
- `fanOuts`: one entry per fan-out of the definition, in definition order; `[]` without any. `expanded` is `false`
  and `count` `null` until the source has succeeded; then `true` and the number of children (`0` for an empty
  list). `maxItems` is the value in force for this run. `joins` are the tasks that depend on the fan-out.
- `taskCounts` counts rows, so it grows when a fan-out expands (also in `GET /runs`).
- `GET /tasks/{id}` adds `fanOut` with the same meaning.

### `GET /tasks/{id}`

The task fields above (including `fanOut`) plus `runId`, `input`, `output`, and `attempts`, one entry per attempt
number that wrote log lines:

```json
{"attempts": [
  {"attempt": 1, "firstTs": "...", "lastTs": "...", "logLines": 2, "workerId": "worker-1",
   "outcome": "FAILED", "reason": "HANDLER_ERROR"},
  {"attempt": 2, "firstTs": "...", "lastTs": "...", "logLines": 3, "workerId": "worker-2",
   "outcome": "SUCCEEDED", "reason": null}]}
```

The summary is read from the lines the worker and the retry policy write (`attempt N started on worker W`,
`attempt N succeeded`, `attempt N of M failed (REASON): ...`). `outcome` is `SUCCEEDED`, `FAILED` (retried),
`DEAD` (last attempt, dead-lettered), `RUNNING` (current attempt of a running task) or `null` when the log does
not say (for example a lease released on shutdown, or a lost log line: log writes are best effort). After a
dead-letter requeue attempt numbers start at 1 again, and lines of both cycles fall into the same entry.

### `GET /tasks/{id}/logs`

Lines with `id > afterId` (default 0), oldest first, at most `limit` (default 200, at most 1000). `nextAfterId` is
the id to pass next: the last returned id, or `afterId` again when there is nothing new (`null` if none was
given). An unknown task is `404`.

### `POST /runs/{id}/cancel`

Stops a run that has not finished: the run and every `PENDING`, `READY` or `RUNNING` task become `CANCELLED` in one
transaction; tasks that already finished keep their state. A running attempt is fenced out and its result discarded
(see [execution-model.md](execution-model.md#cancel)); a side effect its handler already started may still
complete. The usual `task.state_changed`, `run.state_changed` and `run.finished` events are emitted. Cancelling a
run that is `SUCCEEDED`, `FAILED` or already `CANCELLED` is `409`; tasks of a cancelled run cannot be requeued from
the dead-letter queue (`409`).

### Chaos

Off by default; [chaos.md](chaos.md) explains the actions, the switch (`FLOWYARD_CHAOS_ENABLED` on the API and the
workers) and their limits. Like every route they need the operator token, and chaos is never on while the API runs
without one (`FLOWYARD_ALLOW_ANONYMOUS`).

`GET /chaos` always answers `200`, also during a stall; with chaos off it is `{"enabled": false,
"stallInProgress": false, "minIntervalMillis": 2000, "maxStallSeconds": 15, "workers": [], "events": []}` and clients
hide their chaos controls. With chaos off every request below `/chaos/` is `404`, whatever its verb or parameters.
With chaos on:

```json
{"enabled": true, "stallInProgress": false, "minIntervalMillis": 2000, "maxStallSeconds": 15,
 "workers": [{"workerId": "worker-7f3a", "incarnation": "0f9c...", "lastSeen": "...", "busySlots": 2}],
 "events": [{"id": 3, "kind": "worker.kill", "target": "worker-7f3a", "seconds": null, "ts": "..."}]}
```

`workers` are the workers whose chaos poller reported within the last 15 s (only they can be killed). `incarnation`
identifies the worker process: a restart keeps the worker id but gets a new incarnation, and a killed incarnation
leaves the list at once. `busySlots` counts the tasks they hold a live lease on and is `null` while a stall holds the
task table; `stallInProgress` is `true` from an accepted stall until its lock is released. `events` are the latest
50 accepted actions, newest first.

| Action | Accepted | Refused |
|---|---|---|
| `POST /chaos/workers/{workerId}/kill?incarnation=` | `202`; that incarnation halts within about 500 ms (exit status 137, leases left to expire); without `incarnation`, the current live one | `404` chaos off, no live worker with this id, or `incarnation` is not the live one (for example already killed); `400` id longer than 200 characters or with control characters, `incarnation` not a UUID |
| `POST /chaos/database/stall?seconds=N` | `202`; worker connections are terminated and `task_instance` is locked for `N` s | `404` chaos off; `400` `N` outside 1 to 15; `409` a stall is still running |

Both are limited to one accepted action per 2 s per deployment, across every API replica
(`FLOWYARD_CHAOS_MIN_INTERVAL`); a request within that window is `429` `too-many-requests` with `Retry-After` in
seconds, and refused requests of any kind do not count. `409` and `stallInProgress` refer to a stall started by any
replica. The `202` body is the recorded event: `{id, kind, target, seconds, ts}` with `kind` `worker.kill`
(`target` the worker id, `seconds` `null`) or `database.stall` (`target` `task_instance`). The same event is
streamed as `chaos.injected`.

### Cluster

`GET /cluster` (operator token) shows the control-plane replicas ([execution-model.md](execution-model.md#control-plane),
[ADR 0007](adr/0007-highly-available-control-plane.md)):

```json
{"servedBy": "a1b2c3d4e5f6",
 "leaderInstanceId": "0f9e8d7c6b5a",
 "term": {"epoch": 7, "instanceId": "0f9e8d7c6b5a", "since": "2026-12-09T10:15:30.123Z"},
 "instances": [{"instanceId": "0f9e8d7c6b5a", "role": "leader", "connectedAt": "..."},
               {"instanceId": "a1b2c3d4e5f6", "role": "standby", "connectedAt": "..."}],
 "timing": {"acquireIntervalMillis": 1000, "demoteAfterMillis": 4000, "sessionTimeoutMillis": 6000}}
```

- `servedBy`: the replica that answered.
- `instances`: the replicas whose election connection is open, leader first, at most 50; `connectedAt` is when that
  connection was opened. A replica that is gone disappears when its database session ends.
- `leaderInstanceId`: the replica holding the leader lock now; `null` while nobody does (an election is under way).
- `term`: the last term that began (`null` before the first). Right after a takeover it can still name the previous
  leader for a moment, so show `leaderInstanceId` for "who" and `term` for the epoch and the time.
- One read with a 1 s statement timeout; `503` `unavailable` when the database cannot answer. With
  `flowyard.leader.enabled=false`, `instances` holds only this replica as `leader` and `term` is `null`.

A dashboard reads `/cluster` when a stream opens, on `leader.changed` and every 5 s. An API without the endpoint
answers `404`.

### Workers

`GET /workers` (operator token, operator port) lists the worker processes the database knows
([ADR 0012](adr/0012-polyglot-worker.md#worker-registry-get-workers)):

```json
{"sampledAt": "2026-12-14T10:15:30.123Z", "truncated": false, "workers": [
  {"workerId": "compose:go-1", "connection": "worker-api", "kind": "go", "version": "0.12.0",
   "credential": "compose", "state": "live", "duplicateId": false, "concurrency": 8, "runningTasks": 3,
   "handlers": ["collect", "echo", "fail.randomly", "sleep"], "handlerCount": 4, "startedAt": "...",
   "lastSeenAt": "...", "lastSeenAgoMillis": 4200, "expiresAfterMillis": 30000, "endedAt": null},
  {"workerId": "worker-1", "connection": "database", "kind": "java", "version": "0.1.0-SNAPSHOT", "credential": null,
   "state": "live", "duplicateId": false, "concurrency": 8, "runningTasks": 2,
   "handlers": ["collect", "echo", "fail.randomly", "http.call", "sleep"], "handlerCount": 5, "startedAt": "...",
   "lastSeenAt": "...", "lastSeenAgoMillis": 6100, "expiresAfterMillis": 30000, "endedAt": null},
  {"workerId": "worker-old", "connection": "database", "kind": null, "version": null, "credential": null,
   "state": "unregistered", "duplicateId": false, "concurrency": null, "runningTasks": 2, "handlers": null,
   "handlerCount": null, "startedAt": null, "lastSeenAt": null, "lastSeenAgoMillis": null,
   "expiresAfterMillis": null, "endedAt": null}]}
```

| `state` | Meaning |
|---|---|
| `live` | Seen within `expiresAfterMillis`. |
| `lost` | Not seen for longer, without having said goodbye (killed, paused or cut off). It turns `live` again when it is heard from, and is listed for 15 minutes otherwise. |
| `ended` | Ended its registration itself, at `endedAt`. Listed for 15 minutes. |
| `unregistered` | Holds `RUNNING` tasks, but the registry has no row to show for it: a Java worker older than this feature, or a busy remote worker after a database crash or failover, until its next claim. Everything the registry would supply is `null`. |

- **Who is registered.** Remote workers are, through their session. Java workers report themselves at start and every
  `FLOWYARD_WORKER_REPORT_INTERVAL` (default `10s`), and say goodbye once they have drained, so a worker that is
  shutting down stays `live` until its last task is done. A Java worker older than this feature does not report: it is
  listed as `unregistered` while it holds tasks and is absent while it is idle.
- `connection`: `worker-api` for remote workers, `database` for workers that use PostgreSQL directly. It follows from
  where the worker is known, never from what it says. For remote workers `kind` and `version` are labels they chose.
- `handlers`: the first 50 names in sorted order; `handlerCount` is how many the worker registered.
- `expiresAfterMillis`: the silence after which the worker counts as lost: three report intervals for a Java worker, three
  heartbeat intervals for a session, by the `flowyard.worker-api.heartbeat-interval` of the replica that answers, so all
  replicas need the same one.
  Compare it with `lastSeenAgoMillis`: both are measured on the database's clock, so a client needs no synchronised one.
- `runningTasks`: the `RUNNING` tasks stored under the worker id, those of a lost worker included until the reaper takes
  them back. It is `null` when they could not be counted, for example during a [database stall](#chaos): the count waits
  at most 500 ms for the table's lock and runs at most 1 s. Unregistered workers are missing from that answer.
- `duplicateId`: `true` when more than one live process reports this id. Each has its own entry, and `runningTasks` is the
  same in all of them, because a task stores the id only.
- A lost or ended process is left out once a process with the same id that started later is live (a restart), and so is
  a session that another one replaced.
- Order: live, unregistered, lost, ended; in each of them workers of the database first, then by `workerId`. At most 100
  registered entries per credential (its live ones first), so one credential with many instances does not push the other
  workers out, and at most 500 in all. `truncated` says that there were more.
- `503` `unavailable` when the registry cannot be read. Its query may run for 1 s; the count follows with the times above,
  and an answer that had to be cut can need one more query of up to 1 s. Each of them first needs a connection of the API's
  pool, for which it waits up to the pool's `connection-timeout` (30 s by default), so with the pool used up the answer
  can take that much longer. A rolled-back or older API answers `404`.

### Worker credentials

Credentials of remote workers ([polyglot-worker.md](polyglot-worker.md), ADR 0012), on the operator port with the
operator token. A worker credential is valid only on the worker port; the operator token never is.

| Route | Answer |
|---|---|
| `POST /worker-credentials` with `{"name", "expiresAt"?, "maxLeases"?, "note"?}` | `201` with `token` (shown once), `409` when the name exists or 1,000 credentials exist, `400` for a name outside `[a-z0-9][a-z0-9-]{0,39}`, `maxLeases` outside 1 to 100,000, a past `expiresAt` |
| `GET /worker-credentials` | `{"credentials": [...]}`: name, `maxLeases`, note, `createdAt`, `expiresAt`, `revokedAt`, `lastUsedAt`, `liveSessions`, `liveLeases`; never a secret or digest |
| `POST /worker-credentials/{name}/revoke` | `200` with `revokedAt` (idempotent), `404` for an unknown name |

The worker API itself (`/worker/v1/*`, on its own port) is described by
[`schema/worker-api.openapi.json`](../schema/worker-api.openapi.json).

A run whose stored definition uses a handler outside the server's handler set (`flowyard.handlers.known` narrowed
after it was registered) is refused when it is created: `409` with `code` `HANDLER_UNAVAILABLE`, naming the tasks.
Re-runs answer the same; a trigger firing records it as a failed firing.

### Internals: `GET /internals/claim-plan`

Shows how PostgreSQL executes the worker's claim right now: the result of
`EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)` of the claim's row selection, the exact text workers use
(`ExecutionSql.CLAIM_CANDIDATES`) with `LIMIT 1`:

```sql
SELECT id FROM task_instance
    WHERE state = 'READY' AND available_at <= now()
    ORDER BY available_at
    LIMIT 1
    FOR UPDATE SKIP LOCKED
```

```json
{"query": "SELECT id FROM task_instance ...",
 "plan": {"Plan": {"Node Type": "Limit", "Actual Rows": 1, "Plans": [{"Node Type": "LockRows", "Plans": [
            {"Node Type": "Index Scan", "Index Name": "ix_task_instance_ready", "Shared Hit Blocks": 4, ...}]}]},
          "Planning": {"Shared Hit Blocks": 12, ...}, "Planning Time": 0.21, "Execution Time": 0.05},
 "usesPartialIndex": true, "partialIndexes": ["ix_task_instance_ready"], "indexesUsed": ["ix_task_instance_ready"],
 "readyCount": 5000, "planningTimeMs": 0.21, "executionTimeMs": 0.05, "capturedAt": "..."}
```

- `plan` is the object PostgreSQL returns inside its JSON array, unchanged: node tree under `Plan`/`Plans` with
  actual rows, timings and buffer counts.
- `partialIndexes` are the partial indexes of `task_instance` whose predicate is exactly `state = 'READY'`, found in
  the catalog (so a renamed index is still recognised); `indexesUsed` are the indexes of every index scan node in the
  plan; `usesPartialIndex` says whether the two meet. `false` on a real queue means the claim scans more than it
  should (for example stale statistics: `ANALYZE task_instance`). With an almost empty table the planner may
  legitimately pick a sequential scan.
- `readyCount` is the number of `READY` tasks at the time of the capture.

`ANALYZE` executes the statement, so it is run inside a transaction that is always rolled back, with a 5 s statement
timeout and a 1 s lock timeout. The selection updates nothing and writes no event; it may lock one `READY` row for the
moment until the rollback, which concurrent claimers skip (`SKIP LOCKED`) like any other claimer's row. Nothing
stays claimed or locked afterwards. The statement is a constant: the endpoint takes no parameters and no request
input reaches SQL. One capture runs at a time (`429` while one is running); `503` `unavailable` when it cannot finish
within its timeouts (for example during a chaos stall).

### Triggers

Cron schedules and webhooks that start runs (ADR 0008). All `/triggers` routes need the operator token;
`POST /hooks/{id}` does not and exists only when webhooks are available. Timestamps are ISO-8601 UTC with
milliseconds. With `FLOWYARD_TRIGGERS_ENABLED=false` every route below answers `404` (rows are kept).

| Endpoint | Request | Response |
|---|---|---|
| `GET /triggers?kind=&workflow=` | - | `200` `{"items": [Trigger...], "webhooksAvailable": true}` sorted by name; `webhooksAvailable` is true only with enforced authentication and `FLOWYARD_TRIGGERS_SECRET_KEY` |
| `POST /triggers` | Trigger input | `201` Trigger, `Location: /triggers/{id}`; a `WEBHOOK` adds `"secret": "fys_..."` (only here) |
| `GET /triggers/{id}` | - | `200` Trigger with `"upcoming"` (next 5 slots; empty for webhooks and paused triggers) |
| `PUT /triggers/{id}` | Trigger input; `kind` must equal the stored kind | `200` Trigger |
| `DELETE /triggers/{id}` | - | `204`; its history is deleted, runs stay |
| `POST /triggers/{id}/pause`, `/resume` | - | `200` Trigger; idempotent (no event when nothing changes) |
| `POST /triggers/{id}/fire` | optional `{"params": {...}}` merged over the static params | `201` `{"firing": Firing, "run": {"id", "state": "RUNNING"}}`, `run` `null` when run creation failed; works while paused; `409` for a webhook trigger when webhooks are unavailable; `503` (`Retry-After: 1`) when the trigger is busy |
| `POST /triggers/{id}/secret` | - | `200` `{"secret", "secretHint", "secretRevision", "previousSecretValidUntil"}`; `409` for a cron trigger or when webhooks are unavailable |
| `GET /triggers/{id}/firings?beforeId=&limit=50` | - | `200` `{"items": [Firing...], "nextBeforeId"}` newest first, `limit` at most 200 |
| `POST /triggers/preview` | `{"expression", "timezone", "count": 5}` | `200` `{"normalized", "minIntervalSeconds", "nextFireTimes"}`; `400` with the parse or interval error |
| `POST /hooks/{triggerId}` | signed body, see [Webhooks](#webhooks) | `202`/`200` WebhookResult; `400 401 404 409 413 415 429 503` |

Trigger input (unknown fields are refused, `400` names the field, e.g. `cron.expression: ...`; a taken name or more
than `max-triggers` triggers is `409`):

```json
{"name": "nightly-etl", "kind": "CRON", "enabled": true, "description": null,
 "workflow": {"name": "etl", "version": null}, "params": {"region": "eu"},
 "cron": {"expression": "0 2 * * *", "timezone": "Europe/Istanbul", "missedRunPolicy": "RUN_ONCE",
          "catchUpLimit": 10}}
{"name": "on-push", "kind": "WEBHOOK", "workflow": {"name": "build"}, "params": {},
 "webhook": {"bodyParam": "payload", "mappings": {"ref": "/ref"}, "rateLimitPerMinute": 60}}
```

- `name`: `^[a-z0-9][a-z0-9._-]{0,62}$`, unique. `workflow.version` `null`: the latest version at fire time; the
  workflow (and a pinned version) must exist when the trigger is saved.
- `cron.expression`: 5 fields (seconds `0` prepended), 6 fields with seconds, or `@yearly @annually @monthly @weekly
  @daily @midnight @hourly`; it must fire at least once and never more often than `min-cron-interval` (10 s), checked
  exactly from the time-of-day fields, across midnight and across the zone's DST gaps. `timezone`: a region-based IANA
  id (`UTC` is the only fixed offset). `missedRunPolicy` `SKIP | RUN_ONCE | RUN_ALL` (default `RUN_ONCE`),
  `catchUpLimit` 1 to 100 (default 10).
- `webhook.bodyParam` (default `payload`, `null` for none) receives the whole body; `mappings` (at most 50) set params
  from RFC 6901 JSON Pointers (`null` when the pointer does not resolve). Run params: static `params` < `bodyParam` <
  `mappings`. `rateLimitPerMinute` 1 to 600 (default 60).
- Creating a `WEBHOOK` trigger needs operator authentication and `FLOWYARD_TRIGGERS_SECRET_KEY`; otherwise `400`
  ("webhook triggers need operator authentication and FLOWYARD_TRIGGERS_SECRET_KEY").

Trigger object:

```json
{"id": "3b9e2f4a-...", "name": "nightly-etl", "kind": "CRON", "enabled": true, "description": "...",
 "workflow": {"name": "etl", "version": null}, "params": {"region": "eu"},
 "cron": {"expression": "0 2 * * *", "normalized": "0 0 2 * * *", "timezone": "Europe/Istanbul",
          "missedRunPolicy": "RUN_ONCE", "catchUpLimit": 10, "nextFireAt": "2026-12-10T23:00:00.000Z"},
 "webhook": null, "lastFiring": Firing or null, "createdAt": "...", "updatedAt": "..."}
```

A webhook trigger has `"cron": null` and `"webhook": {"path": "/hooks/<id>", "available", "secretReadable",
"bodyParam", "mappings", "rateLimitPerMinute", "secretHint", "secretRevision", "secretRotatedAt",
"previousSecretValidUntil"}`. `nextFireAt` `null`: the expression never fires again. Firing object:

```json
{"id": 813, "triggerId": "3b9e...", "source": "CATCH_UP", "scheduledFor": "2026-12-08T23:00:00.000Z",
 "firedAt": "2026-12-09T00:12:07.031Z", "outcome": "STARTED", "reason": null, "runId": "a7d1...",
 "missedCount": 3, "missedCountCapped": false, "leaderEpoch": 7}
```

`source` `SCHEDULE | CATCH_UP | MANUAL | WEBHOOK`, `outcome` `STARTED | SKIPPED | FAILED`; `reason` `missed`,
`catch-up limit` or `backlog too large` for skipped slots (source `CATCH_UP`), the run creation error for `FAILED`.
`missedCount`: slots the row stands for (missed rows only; 1 for each `RUN_ALL` catch-up run); `missedCountCapped`
when it stopped at 10,000. `leaderEpoch` only for rows the schedule loop wrote.

**Schedules.** The control-plane leader fires due slots every second; a slot is fired once, by the database (row
lock and unique key), even when two replicas lead for a moment. A slot older than `misfire-threshold` (60 s) when the
leader gets to it is *missed* and handled by the policy: `SKIP` records one `SKIPPED` row, `RUN_ONCE` runs the latest
missed slot once, `RUN_ALL` runs each (the oldest beyond `catchUpLimit` are recorded as one `SKIPPED` row). Paused time
is never caught up. Wall times follow the zone: a wall time that occurs twice fires once (the first), one that does not
exist (spring forward) is shifted by the gap; use `UTC` for strict spacing. `next_fire_at` changes only on creation,
an expression or zone change, and a resume.

### Webhooks

```
POST /hooks/{triggerId}                      (through the dashboard: /api/hooks/{triggerId})
Content-Type: application/json
X-Flowyard-Timestamp: 1765275330             (unix seconds, at most 12 digits)
X-Flowyard-Signature: v1=<64 lowercase hex>  (HMAC-SHA256 with the secret, over timestamp + "." + raw body)
```

```sh
ts=$(date +%s); body='{"ref":"refs/heads/main"}'
sig=$(printf '%s.%s' "$ts" "$body" | openssl dgst -sha256 -hmac "$SECRET" -hex | sed 's/^.* //')
curl -X POST http://127.0.0.1:3000/api/hooks/$TRIGGER_ID -H 'Content-Type: application/json' \
  -H "X-Flowyard-Timestamp: $ts" -H "X-Flowyard-Signature: v1=$sig" -d "$body"
```

- Up to 4 comma-separated `v1=` values are accepted (sign with the old and new secret during a rotation). The secret
  (`fys_` + 43 characters) is shown once, at creation or rotation; a rotated secret stays valid for 24 h.
- The timestamp must be within 5 minutes of the database clock. A delivery is identified by the hash of the signed
  bytes: the same timestamp and body again (a retry, or a copy signed with the other secret) answer `200` with the
  first result and `"duplicate": true` when the retry is signed with a currently valid secret (otherwise `401`); a
  sender that wants two runs of the same body uses a new timestamp.
- Result: `202` `{"triggerId", "firingId", "outcome": "STARTED" | "FAILED", "runId", "reason", "duplicate": false}`.
  Errors (problem+json, nothing recorded): `401` for any authentication failure (unknown id, cron trigger, wrong or
  malformed signature, stale timestamp, unreadable secret; one identical body), `413` above 64 KiB, `415` when the
  body is not `application/json` or `*/*+json`, `400` for invalid JSON or U+0000, `409` when paused, `429` with
  `Retry-After` when `rateLimitPerMinute` is reached (counted cluster-wide; manual firings do not count) or when one
  replica receives more than 20 requests per second for a trigger, `503` with `Retry-After: 1` when the trigger is
  busy. An empty body is JSON `null`; a whitespace-only body is `400`. A trigger whose current secret cannot be
  decrypted answers `401` even to its previous secret.
- Only the exact spelling `POST /hooks/<lower-case UUID>` is open (through the proxy: `/api/hooks/<id>` without a
  query string); any other verb or spelling needs the operator token and gets `404` or `405` (`403`/`404` from the
  proxy).
- Webhooks exist only when operator authentication is enforced and `FLOWYARD_TRIGGERS_SECRET_KEY` is set (base64 of
  32 random bytes, `openssl rand -base64 32`; the example values of the documentation are refused). Otherwise
  `/hooks/*` is `404`, existing webhook triggers are listed with `webhook.available: false` and their `secret` and
  `fire` routes answer `409`. For a key rotation set the new key and `FLOWYARD_TRIGGERS_SECRET_KEY_PREVIOUS` to the
  old one on every replica; the leader re-wraps every secret (`flowyard_trigger_secrets_stale` reaches 0), then the
  previous key can go. A secret under a key in neither setting answers `401` and shows `secretReadable: false` until
  it is rotated (the rotation then keeps no previous secret: `previousSecretValidUntil: null`).

## Run history

Every run created by this version records its state changes ([ADR 0009](adr/0009-run-replay.md)). The history is
an ordered list of entries, each the change of one row (`RUN_CREATED`, `RUN_STATE`, `TASK_STATE`,
`FAN_OUT_EXPANDED`). Entries are numbered `seq` (gap-free per run) and grouped by `tx`, the database transaction that
made them; `txEnd: true` marks the last entry of a transaction. The order is causal per run, not commit order:
the changes of one task (and of the run) appear exactly in the order they were committed, the entries of one
transaction are consecutive, and an entry comes after every change it was recorded as having seen. The order of two
unrelated transactions says nothing about which committed first, and `ts` is not monotonic along the list.

A leader-only sequencer moves finished transactions into the history, normally within a second. Reads never wait for
it: `caughtUp: false` says that entries of the run are still waiting. Lease renewals and log lines are not recorded.

### `GET /runs/{id}/history?afterSeq=0&limit=500`

`afterSeq` default 0, `limit` 1 to `flowyard.history.page-max` (2000). One snapshot, no lock.

```json
{"runId": "6f0c...", "recorded": true, "replayable": true, "runState": "RUNNING",
 "live": true, "caughtUp": false, "complete": false,
 "firstSeq": 1, "lastSeq": 42, "lastTx": 30, "truncatedAfterSeq": null, "droppedCount": 0, "prunedAt": null,
 "entries": [
   {"seq": 1, "tx": 1, "txEnd": true, "kind": "RUN_CREATED", "ts": "2026-12-09T10:15:30.120Z", "cause": null,
    "taskId": null, "taskKey": null,
    "data": {"state": "RUNNING", "workflow": {"id": "0a1b...", "name": "thumbnails", "version": 1},
             "params": {}, "origin": {"kind": "API"},
             "tasks": [{"taskId": "a1...", "key": "list", "state": "READY", "fanOut": null, "copiedFromTaskId": null}]}},
   {"seq": 2, "tx": 2, "txEnd": true, "kind": "TASK_STATE", "ts": "...", "cause": null,
    "taskId": "a1...", "taskKey": "list",
    "data": {"state": "RUNNING", "previousState": "READY", "attempt": 1, "workerId": "worker-1", "error": null,
             "errorTruncated": false, "leaseUntil": "...", "availableAt": "...", "attemptEnded": null}}],
 "nextAfterSeq": 2, "hasMore": true, "gap": false}
```

- Page with `afterSeq = nextAfterSeq` until `hasMore` is false; never use `lastSeq` as a cursor. A page may end
  inside a transaction; a transaction is complete for the client once it holds its `txEnd` entry.
- `recorded`: the run has a history (created after the upgrade). `replayable`: `firstSeq` is 1 and something is
  stored, so states can be folded. `lastSeq`/`lastTx`: numbers issued so far, also when retention deleted them.
- `live`: the run is not at rest. At rest means `SUCCEEDED`, `FAILED` or `CANCELLED` with no task `PENDING`, `READY`
  or `RUNNING` (a `FAILED` run stays live while independent tasks finish). `caughtUp`: no unsequenced entry of the
  run. `complete`: `!live && caughtUp && !hasMore`; it turns `false` again after a dead-letter requeue.
- `gap: true`: retention deleted entries the cursor had not passed; the page starts at `firstSeq`. Drop any partial
  transaction and do not fold across a gap. A fully pruned history answers `entries: []`, `gap: true`,
  `nextAfterSeq = lastSeq`, `hasMore: false`.
- `truncatedAfterSeq`: the last entry kept when the per-run cap (`max-entries-per-run`, 200,000, fixed when the run
  is created) was reached, always a transaction end; `droppedCount` counts what came later.
- `TASK_STATE.data`: the row's `state`, `attempt`, `workerId` and `error` after the change, the `leaseUntil` and
  `availableAt` written by it (lease renewals are not recorded), and `attemptEnded` when a running attempt ended:
  `{attempt, workerId, outcome, failure}` with `outcome` one of `SUCCEEDED`, `RETRY` (`failure`: `HANDLER_ERROR`,
  `ATTEMPT_TIMEOUT`, `LEASE_EXPIRED`), `DEAD`, `CANCELLED`, `RELEASED` (attempt not counted) and
  `ENDED_UNRECORDED` (attempt counted, no reason recorded: a counted release, or a retry by an older worker).
- `cause`: `CANCEL`, `REQUEUE`, `REAPER`, `SWEEP` for the changes of those paths, else `null`.
- `FAN_OUT_EXPANDED.data`: `{fanOut, count, tasks: [{taskId, key, index}]}`, in the transaction of the source's
  success; a fan-out without one there expanded to zero children.
- `404` unknown run, `400` bad parameters, `503` with `Retry-After: 1` on a statement timeout.

Live replay: open `GET /events?runId=` and treat every event, `stream.resync` and a reconnect as a wake-up only;
page again on every wake-up (debounced) and at least every 2 s while `complete` is `false`.

### `GET /runs/{id}/history/snapshot?tx=N`

The run folded up to the end of transaction `N`: `{runId, tx, seq, ts, runState, workflow, tasks: [{id, key,
state, attempt, workerId, error, fanOut, copiedFromTaskId, createdTx, lastChangeTx}], edges: [{parent, child,
fanOut}], fanOuts: [{key, expanded, count}]}`, tasks in the order of `GET /runs/{id}`. Folding rule: start from
`RUN_CREATED.tasks` (attempt 0), add children at `FAN_OUT_EXPANDED` (`READY`), copy `state`, `attempt`, `workerId`
and `error` of each `TASK_STATE`, take the run state from `RUN_CREATED`/`RUN_STATE`. `409` when the history is not
replayable, `400` when `N < 1` or `N > lastTx`.

### Re-run from a node

`GET /runs/{id}/rerun-preview?fromTask={key}` shows the plan of a re-run of a run at rest from one of its rows (a
task of the definition or a fan-out child such as `resize[3]`); `POST /runs/{id}/rerun` creates it. Every row of the
source gets one plan: `RERUN` (the selected row and its descendants), `DROP` (fan-out children whose source is
re-run; the fan-out materialises again), `COPY` (every other row that succeeded: inserted `SUCCEEDED` with the
source's input and output, never executed) and `RUN` (every other row: dead, upstream-failed or cancelled rows run
again). The new run uses the source's exact workflow version and its params with the request's `params` merged
over them (top-level keys; copied outputs were computed with the source's params).

```json
{"sourceRunId": "6f0c...", "sourceState": "FAILED", "allowed": true, "reason": null,
 "fromTask": {"taskId": "c1...", "key": "collect", "fanOut": null},
 "workflow": {"id": "0a1b...", "name": "thumbnails", "version": 1, "latestVersion": 2},
 "paramsNote": "outputs of copied tasks were computed with the source run's params",
 "counts": {"COPY": 3, "RERUN": 2, "RUN": 1, "DROP": 0},
 "size": {"tasks": 6, "edges": 5, "maxRunTasks": 10000, "maxEdges": 50000},
 "tasks": [{"key": "list", "sourceTaskId": "a1...", "sourceState": "SUCCEEDED", "plan": "COPY",
            "initialState": "SUCCEEDED"}]}
```

`allowed: false` with `reason` when the source is not at rest or the new run would exceed `max-run-tasks` or
`max-edges` (rows to insert plus, for every fan-out that can still expand, `min(maxItems, max-fan-out-items)`).
`404` unknown run or re-run disabled (`FLOWYARD_RERUN_ENABLED=false`), `400` unknown `fromTask`.

`POST /runs/{id}/rerun` with `{"fromTask": "collect", "params": {...}}` and an optional `Idempotency-Key` header (1
to 200 visible ASCII characters) answers `201` (or `200` with `"duplicate": true` for a key already used with the
same body) and `Location: /runs/{newId}`: `{"run": <GET /runs/{id}>, "rerun": {sourceRunId, fromTaskKey, fromTaskId,
copied, rerun, run, dropped, createdAt}, "duplicate": false}`. Requests are the same when `fromTask` and the
`params` value are equal as stored (`1` and `1.0` differ; numbers are kept exactly; absent, `null` and `{}` params
are the same). Errors in order: `400` malformed key, unknown fields, `params` not an object or containing U+0000;
`404`; `409` key used with a different body; `400` unknown `fromTask`; `409` source not at rest; `400` limits;
`413` body too large; `503` (`Retry-After: 1`) when the source run stays locked.

`GET /runs/{id}` and `GET /runs` add `rerun` (the origin of a re-run, else `null`), `reruns` (the newest 20 re-runs
of the run), `history` (`{recorded, replayable, firstSeq, lastSeq, lastTx, truncatedAfterSeq}`) and
`tasks[].copiedFrom` (`{runId, taskId}` for a copied row); `GET /tasks/{id}` adds `copiedFrom`; `GET
/runs?rerunOf={id}` lists the re-runs of a run. The event `run.rerun_created` (`{runId, sourceRunId, fromTaskKey,
copied, rerun, run, dropped, ts}`) reaches unfiltered streams and streams filtered on either run.

## Event stream: `GET /events`

`GET /events?ticket=` streams changes of all runs; `GET /events?ticket=&runId={uuid}` only those of one run (see
[Tickets](#tickets)). The response is
`text/event-stream`. It starts with `retry: 3000` and a `: connected` comment, then sends events:

```
id: 42
event: task.state_changed
data: {"runId":"...","taskId":"...","taskKey":"b","state":"RUNNING","previousState":"READY","attempt":1,...}

```

`id` is a sequence number of the API replica that serves the stream (monotonic, restarts at 1 with the replica; a
reconnect may land on another replica, so clients reload instead of resuming by id). Changes that depend on
each other arrive in the order they were committed: a change to a row after an earlier change to it, or a change
made after another one was visible to it (the run finishing after its last task), is always sent later. Two
concurrent changes that did not see each other may arrive in either order. A `: keepalive` comment is sent every 15 s (`FLOWYARD_EVENTS_KEEPALIVE`) so proxies keep the
connection open and a dead client is noticed.

| Event | Data |
|---|---|
| `task.state_changed` | `{runId, taskId, taskKey, state, previousState, attempt, workerId, leaseUntil, availableAt, error, ts}` |
| `task.lease_renewed` | `{runId, taskId, taskKey, workerId, leaseUntil, ts}`: one per heartbeat of a running task |
| `task.log` | `{runId, taskId, taskKey, id, attempt, ts, level, message, truncated}` |
| `run.state_changed` | `{runId, state, previousState, ts}`; also on run creation, with `previousState: null` |
| `run.finished` | `{runId, state, ts}`: sent right after a `run.state_changed` to `SUCCEEDED`, `FAILED` or `CANCELLED` |
| `run.graph_extended` | `{runId, fanOut, source, joins, count, handler, maxAttempts, tasks: [{id, key, index, idempotencyKey}], ts}`: a fan-out was materialised, see below |
| `stream.resync` | `{ts}`: the server's event reader connected late, reconnected or fell behind and events may have been lost; reload |
| `chaos.injected` | `{id, kind, target, seconds, ts}`: a chaos action was accepted ([chaos.md](chaos.md)); no `runId`, so every stream receives it |
| `leader.changed` | `{epoch, instanceId, ts}`: a control-plane term began on replica `instanceId` ([Cluster](#cluster)); no `runId`, so every stream receives it |
| `trigger.fired` | `{triggerId, triggerName, kind, firingId, source, scheduledFor, outcome, reason, runId, missedCount, missedCountCapped, leaderEpoch, nextFireAt, ts}`: a firing row was written (every field of the Firing object, `ts` = `firedAt`); sent after its run's `run.state_changed` |
| `trigger.changed` | `{triggerId, name, kind, change, enabled, nextFireAt, ts}`: `change` is `created`, `updated`, `paused`, `resumed`, `deleted` or `secret_rotated`; only user changes, never firings |

A stream filtered with `runId` receives that run's events (including `trigger.fired` for that run) and the broadcast
events `stream.resync`, `chaos.injected` and `leader.changed`; `trigger.changed` and `trigger.fired` of other runs (or
without a run) go to unfiltered streams only. No event carries secret material.

`ts` is ISO-8601 in UTC with milliseconds and comes from the same clock as the rows: the timestamp the change
wrote, taken with `clock_timestamp()` (the moment of the change, not the start of its transaction). It equals the
task's `updatedAt` (and `startedAt`/`finishedAt` where they changed) for `task.state_changed`, the run's
`finishedAt` for `run.state_changed`/`run.finished` to a terminal state (its `createdAt` on creation), and the
log line's `ts` for `task.log`, each cut to milliseconds. A lease renewal and a run re-opened by a requeue write no
timestamp column, so their `ts` is `clock_timestamp()` at the change; `stream.resync` carries the API's clock. `error` is cut to 1,000 characters. A `task.log` message is cut until the event fits in 7,900 bytes
(2,000 characters at most; limits kept from the time events went through `NOTIFY`); `truncated` then is `true` and
the whole line is available from `GET /tasks/{id}/logs`. A retry is a single `RUNNING -> READY` change with the error set; tasks
created with a run (roots `READY`, the rest `PENDING`) produce no task events, so load `GET /runs/{id}` first and
apply events on top.

### `run.graph_extended`

Sent once per fan-out when its source succeeds and its children are created (also with `count: 0`):

```
event: run.graph_extended
data: {"runId":"6f0c...","fanOut":"resize","source":"list","joins":["collect"],"count":2,"handler":"sleep",
       "maxAttempts":3,"tasks":[{"id":"b1...","key":"resize[0]","index":0,"idempotencyKey":"6f0c...:resize[0]"},
       {"id":"b2...","key":"resize[1]","index":1,"idempotencyKey":"6f0c...:resize[1]"}],"ts":"2026-12-09T10:15:30.123Z"}
```

- `tasks` are in index order. Each is a new task in state `READY`, `attempt` 0, `maxAttempts` and `handler` from the
  event, `availableAt`, `createdAt` and `updatedAt` equal to `ts`, everything else `null`, `fanOut: {key, index}`.
- The edges added are exactly `source -> task.key` for every task and `task.key -> join` for every task and every
  entry of `joins`; they are not listed.
- `ts` is `clock_timestamp()` when the event row is written, not earlier than any child's `updatedAt`.
- Order: it is written by the transaction that completes the source, after the source's `task.state_changed` to
  `SUCCEEDED` and before a join's `PENDING -> READY` of an empty fan-out. Every event of a child comes from a later
  transaction and arrives later. A client that holds a snapshot taken before the extension and missed the event
  sees a `task.state_changed` for an unknown task: it should reload the run.
- No other event changes: children produce `task.state_changed`, `task.lease_renewed` and `task.log` like any task,
  and their creation itself has no task event.

There is no replay: `Last-Event-ID` is ignored. A client that reconnects (EventSource does so by itself) should
reload the run, as it should after `stream.resync`. Events that arrive before that answer should wait for it and be
applied on top: the state shown until then misses the events between the two streams, and an answer may be older than
an event that overtook it. A read sent before the stream opened does not count as the reload.

### How it works

Migration `V4__event_notifications.sql` adds the event triggers and `V9__event_outbox.sql` makes them write each
event as a row of the `event_outbox` table ([ADR 0005](adr/0005-event-delivery-without-per-row-notify.md)):

- `task_instance`, after an update that changes `state` (state event) or only `lease_until` of a `RUNNING` task
  (lease event);
- `run`, after insert and after a change of `state`;
- `task_log`, after insert;
- `chaos_event`, after insert (`V10__chaos.sql`);
- `control_plane_leader`, after an update of the epoch (`V12__control_plane.sql`): `leader.changed`, written in the
  transaction that starts the term.

The row is part of the transaction that made the change, so it becomes visible when that transaction commits and
never for a rollback: the stream never shows a change that did not happen. The triggers used to call `pg_notify`;
a transaction that notifies holds a database-wide lock from just before its commit until its commit record is
flushed, which let only one worker commit at a time.

Each API instance reads the outbox on one dedicated connection outside the pool. While at least one stream is open
it polls every 20 ms; without streams it only moves its read position every 500 ms and reads nothing. The read
position is the snapshot of the previous poll, not a row id: a poll returns the rows whose transaction has completed
since then, in id order, so a transaction that wrote early and committed late is delivered when it commits instead
of being skipped, and each event is delivered exactly once. When the connection breaks it is re-opened with a
doubling backoff (200 ms up to 5 s), and every stream gets `stream.resync`; the same happens to streams
already open at the reader's first connection, when two polls were
more than half the cleanup interval apart, or after a database restart (the outbox is `UNLOGGED`, events are not
kept across a crash). Several API replicas each read every event and number them on their own. A stream that was
connected to a replica that died receives `leader.changed` only if it reconnected before the new term's event was
read, so clients also read `GET /cluster` whenever a stream opens.

The control-plane leader's cleaner deletes outbox rows older than 30 s, every 10 s, and only rows whose transaction
had already completed at its previous pass (a new leader's first pass deletes nothing), so it never deletes a row a healthy reader has not read yet. If no API
runs, workers keep writing rows; the first pass after the API starts removes them in batches, and
`flowyard_events_outbox_oldest_seconds` shows the backlog. The cleaner runs on its own thread and deletes at most
100,000 rows per pass (`outbox-cleanup-batch` x `outbox-cleanup-max-batches`), so a backlog never delays the
lease reaper. Several API instances must use the same `FLOWYARD_EVENTS_OUTBOX_CLEANUP_INTERVAL`: each reader's
stall threshold is half of its own interval, and a shorter interval on another instance would let its cleaner
delete rows before a slower reader noticed.

A stream opened while no other stream was open may also receive events that completed up to 500 ms (the idle
interval) before it opened; they arrive as one contiguous stretch in order, never with a gap.

Events go to an in-memory hub that numbers them and offers each to the queue of every matching stream
without blocking. Queues are bounded (`FLOWYARD_EVENTS_QUEUE_CAPACITY`, default 1,024): a client that falls that
far behind is disconnected instead of growing the server's memory or slowing the others; it reconnects and
reloads. Each stream is written by its own request thread, a virtual thread, with blocking writes and a flush
per batch, so thousands of idle streams cost little. Streams end at once on shutdown. At most
`FLOWYARD_EVENTS_MAX_SUBSCRIBERS` (default 1,000) streams are open per instance; more get `503` with
`Retry-After`.

Responses carry `Cache-Control: no-cache` and `X-Accel-Buffering: no`; the nginx configuration of the web image
also disables proxy buffering for `/api/events`.

`EventStreamIT` runs a diamond workflow on in-process workers while subscribed to `/events?runId=`, asserts the
per-task sequence (`READY -> RUNNING -> SUCCEEDED`, lease renewals, `run.finished`) and that the 95th percentile of
delivery latency (receive time minus `ts`, corrected for the container's clock offset) is below 300 ms; it is
typically below 40 ms (one poll interval of up to 20 ms plus the poll itself).

| Property (`flowyard.events.*`) | Environment | Default |
|---|---|---|
| `enabled` | - | true |
| `flowyard.security.ticket-ttl` | `FLOWYARD_EVENTS_TICKET_TTL` | 30s |
| `keepalive` | `FLOWYARD_EVENTS_KEEPALIVE` | 15s |
| `queue-capacity` | `FLOWYARD_EVENTS_QUEUE_CAPACITY` | 1024 |
| `max-subscribers` | `FLOWYARD_EVENTS_MAX_SUBSCRIBERS` | 1000 |
| `poll-interval` | `FLOWYARD_EVENTS_POLL_INTERVAL` | 20ms |
| `idle-poll-interval` | `FLOWYARD_EVENTS_IDLE_POLL_INTERVAL` | 500ms |
| `outbox-retention` | `FLOWYARD_EVENTS_OUTBOX_RETENTION` | 30s |
| `outbox-cleanup-interval` | `FLOWYARD_EVENTS_OUTBOX_CLEANUP_INTERVAL` | 10s (at least 2s) |
| `outbox-cleanup-batch` | - | 10000 |
| `outbox-cleanup-max-batches` | - | 10 |
| `reconnect-min-backoff` / `reconnect-max-backoff` | - | 200ms / 5s |

Startup fails unless `poll-interval` and `idle-poll-interval` are below half of `outbox-cleanup-interval`.
