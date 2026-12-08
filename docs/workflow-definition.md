# Workflow definition format

A workflow is a JSON document describing a DAG of tasks. Register it with `POST /workflows`;
start it with `POST /workflows/{name}/runs`. A complete 15-task example lives in
[`examples/etl-15.json`](../examples/etl-15.json).

```json
{
  "name": "nightly-report",
  "tasks": [
    { "key": "fetch",   "handler": "http.call", "input": { "method": "GET", "url": "http://api:8080/actuator/health" } },
    { "key": "wait",    "handler": "sleep",     "input": { "millis": 500 } },
    { "key": "publish", "handler": "echo",      "dependsOn": ["fetch", "wait"], "maxAttempts": 5,
      "idempotencyKey": "{workflow}:{runId}:{taskKey}", "backoffMillis": 500, "maxBackoffMillis": 10000,
      "timeoutMillis": 30000 }
  ]
}
```

## Fields

| Field | Required | Meaning |
|---|---|---|
| `name` | yes | Workflow name, `[A-Za-z0-9][A-Za-z0-9._-]{0,99}` (used in URLs). |
| `tasks` | yes | At least one task, at most `max-tasks` (see [Limits](#limits)). |
| `tasks[].key` | yes | Unique within the workflow, same pattern as `name`. |
| `tasks[].handler` | yes | Handler that executes the task. Built-ins: `sleep`, `http.call`, `fail.randomly`, `echo`. |
| `tasks[].dependsOn` | no | Keys of tasks that must succeed first, at most `max-depends-on`. Omitted or empty means a root task. |
| `tasks[].input` | no | Any JSON value, passed to the handler unchanged (see [Built-in handlers](#built-in-handlers)), at most `max-input-bytes` when serialized. |
| `tasks[].maxAttempts` | no | 1 to 100, default 3. Executions before the task is dead-lettered; every failed attempt before the last is retried after a backoff. |
| `tasks[].backoffMillis` | no | 0 to 3,600,000, default 1000. Base of the retry backoff. |
| `tasks[].maxBackoffMillis` | no | 0 to 3,600,000, default 60000. Cap of the retry backoff. The delay after attempt `n` is drawn uniformly from `[0, min(maxBackoffMillis, backoffMillis * 2^n)]`. |
| `tasks[].timeoutMillis` | no | 1 to 86,400,000, default 3,600,000 (one hour). An attempt running longer is interrupted and counts as a failed attempt. |
| `tasks[].idempotencyKey` | no | Template rendered once per run. Placeholders: `{runId}`, `{workflow}`, `{taskKey}`. Default `{runId}:{taskKey}`. |

Unknown fields are rejected, so a typo such as `depends_on` fails loudly instead of being ignored.

## Built-in handlers

A task's `input` is handed to its handler unchanged; invalid input fails the attempt with a message naming
the field. Every handler also receives the run `params`, the attempt number (1 for the first execution)
and the task's idempotency key, and can write lines to the task log.

| Handler | Input | Output |
|---|---|---|
| `echo` | Any JSON value. | The input, unchanged. |
| `sleep` | `millis`: integer, 0 to 3,600,000 (required). | `{"sleptMillis": n}` |
| `fail.randomly` | `p`: failure probability 0.0 to 1.0 (default 0.5). | `{"failed": false}`; fails with `RandomFailureException` otherwise. |
| `http.call` | `url` (required, http/https); `method` (default `GET`); `body` (a string is sent as-is, any other JSON value as `application/json`); `headers` (object of strings); `timeoutMillis` (default 10000, at most 300000, covers the whole exchange including the response body). | `{"status": n, "body": ...}`: the body as JSON when it parses, otherwise text. Bodies over `flowyard.worker.http-max-response-bytes` (default 1 MiB) are cut to that size, stored as text and marked `"truncated": true`. |

`http.call` sends the idempotency key as an `Idempotency-Key` header and treats a status of 400 or above as
a failure. `fail.randomly` draws from an injected random source; set `flowyard.worker.random-seed`
(`FLOWYARD_WORKER_RANDOM_SEED`) on a worker to make its sequence reproducible.

How tasks are claimed, executed and completed is described in [execution-model.md](execution-model.md).

## Validation

All problems are collected and returned together as `400` with `application/problem+json`
(RFC 7807). Each entry of `violations` has a `code`, a `path` into the submitted document and a
`message`:

| Code | Example message |
|---|---|
| `INVALID_FIELD` | `tasks[0].maxAttempts`: maxAttempts must be between 1 and 100 |
| `INVALID_CHARACTER` | `tasks[0].input.msg[1]`: contains the character U+0000, which cannot be stored (PostgreSQL rejects it; also checked in run `params`, as a `400` bad request) |
| `EMPTY_WORKFLOW` | workflow must contain at least one task |
| `LIMIT_EXCEEDED` | `tasks[3].dependsOn`: task has 120 dependencies; the limit is 100 |
| `DUPLICATE_KEY` | duplicate task key 'a' (first used at tasks[0]) |
| `UNKNOWN_HANDLER` | unknown handler 'teleport'; known handlers: [echo, fail.randomly, http.call, sleep] |
| `MISSING_DEPENDENCY` | task 'b' depends on unknown task 'ghost' |
| `SELF_DEPENDENCY` | task 'b' depends on itself |
| `CYCLE` | dependency cycle: a -> b -> c -> a |

Cycles are found with Kahn's algorithm; the tasks it cannot order are then searched for the actual
loops. Arrows follow execution order (`a -> b` means `b` depends on `a`) and each cycle starts at the
task defined first. Every group of mutually dependent tasks (strongly connected component) yields at
least one correct cycle path; when several loops overlap inside one group, not all of them are listed.
Up to 10 cycles are reported; if more exist, one extra `CYCLE` violation says so ("only the first 10
cycles are listed; more exist among the N tasks that cannot be ordered").

```json
{
  "type": "urn:flowyard:problem:invalid-workflow",
  "title": "Invalid workflow definition",
  "status": 400,
  "detail": "tasks: dependency cycle: a -> b -> c -> a",
  "instance": "/workflows",
  "violations": [
    { "code": "CYCLE", "path": "tasks", "message": "dependency cycle: a -> b -> c -> a" }
  ]
}
```

The accepted handler set is the built-in list from `common` (`BuiltInHandlers`). Set
`flowyard.handlers.known` to replace it or `flowyard.handlers.additional` to extend it
(environment: `FLOWYARD_HANDLERS_KNOWN`, `FLOWYARD_HANDLERS_ADDITIONAL`, comma-separated).

## Limits

Set under `flowyard.limits` (or the matching `FLOWYARD_LIMITS_*` environment variables):

| Property | Default | Applies to |
|---|---|---|
| `max-body-bytes` | 1048576 | Any request body. Larger bodies get `413` problem+json (`urn:flowyard:problem:payload-too-large`) before parsing. |
| `max-tasks` | 10000 | Tasks per workflow. |
| `max-depends-on` | 100 | Entries in one task's `dependsOn`. |
| `max-edges` | 50000 | Dependencies summed over all tasks, i.e. `task_edge` rows per run. |
| `max-input-bytes` | 65536 | Serialized size of one task's `input`. |

Except for the body size, exceeding a limit is a `LIMIT_EXCEEDED` violation in the usual `400`
response. Graph checks (missing references, cycles) are skipped when the dependency limits are exceeded.

## Errors

Every error is `application/problem+json`. Malformed bodies give `400` naming the field, e.g.
`tasks[0].depends_on: unknown field`; unknown workflows and runs give `404`; a registration that still
loses a version race after retries gives `409`; anything unexpected gives `500` with a generic detail
(the cause is only logged).

## Versioning

Definitions are stored per name with an increasing `version`, with defaults filled in
(`dependsOn: []`, `maxAttempts: 3`, `backoffMillis: 1000`, `maxBackoffMillis: 60000`,
`timeoutMillis: 3600000`).

- Posting a new name creates version 1 (`201 Created`).
- Posting an existing name with a different definition creates the next version (`201 Created`).
- Posting a definition identical to the latest version (compared as JSON, ignoring key order and
  whitespace) creates nothing and returns that version with `200 OK`.

Concurrent posts for the same name are serialized with a transaction-scoped advisory lock under
READ COMMITTED; a unique-key conflict on `(name, version)` is retried up to three times.

## Endpoints

| Method and path | Result |
|---|---|
| `POST /workflows` | `201`/`200` with `{id, name, version, createdAt, definition}`; `Location: /workflows/{name}/versions/{version}` |
| `GET /workflows` | `{items: [{name, latestVersion, versionCount, updatedAt}]}` |
| `GET /workflows/{name}` | `{name, latest, versions: [{id, version, createdAt}]}`, newest version first |
| `GET /workflows/{name}/versions/{version}` | One stored version |
| `POST /workflows/{name}/runs` | Optional body `{"params": {...}, "version": 2}`; `201` with the run graph, `Location: /runs/{id}` |
| `GET /runs/{id}` | Run, `taskCounts`, `tasks` (definition order) and `edges` (`{parent, child}`) |
| `GET /runs?page=0&size=20&workflow=name` | Recent runs, newest first, `size` at most 100 |
| `GET /dlq?page=0&size=20` | Dead-lettered tasks, newest first (see [execution-model.md](execution-model.md#dead-letter-queue)) |
| `POST /dlq/{taskId}/requeue` | Requeues a dead-lettered task; `409` if it is not in the dead-letter queue |

## Run creation

In one transaction the API inserts the run as `RUNNING`, one `task_instance` per task (tasks without
dependencies `READY` with `available_at = now()`, all others `PENDING`, `attempt = 0`,
`max_attempts`, backoff, timeout and `input` from the definition, idempotency key rendered) and then one `task_edge`
row per dependency. `attempt = 0` means "never started"; each claim by a worker increments it.
A run always uses the definition version it was created from, so registering a
new version never changes runs that already exist.
