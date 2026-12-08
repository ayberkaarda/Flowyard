# Workflow definition format

A workflow is a JSON document describing a DAG of tasks. Register it with `POST /workflows`;
start it with `POST /workflows/{name}/runs`. A complete 15-task example lives in
[`examples/etl-15.json`](../examples/etl-15.json).

```json
{
  "name": "nightly-report",
  "tasks": [
    { "key": "fetch",   "handler": "http.call", "input": { "method": "GET", "url": "https://example.org/" } },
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
| `http.call` | `url` (required, http/https, public addresses only unless allowed, see below); `method` (default `GET`); `body` (a string is sent as-is, any other JSON value as `application/json`); `headers` (object of strings; `Host`, `Connection`, `Content-Length`, `Expect`, `Upgrade`, `Transfer-Encoding`, `TE`, `Trailer`, `Keep-Alive` and `Proxy-*` are refused, as are control characters in values); `timeoutMillis` (default 10000, at most 300000, covers the whole exchange including redirects and the response body). | `{"status": n, "body": ...}`: the body as JSON when it parses, otherwise text. A body that is not valid UTF-8 or contains a NUL character is stored as base64 with `"bodyEncoding": "base64"`; JSON whose strings contain NUL is kept as raw text. Bodies over `flowyard.worker.http-max-response-bytes` (default 1 MiB) are cut to that size, stored as text (or base64) and marked `"truncated": true`. |

`http.call` sends the idempotency key as an `Idempotency-Key` header and treats a status of 400 or above as
a failure. `fail.randomly` draws from an injected random source; set `flowyard.worker.random-seed`
(`FLOWYARD_WORKER_RANDOM_SEED`) on a worker to make its sequence reproducible.

### http.call destinations and redirects

A workflow definition chooses the URL, so the worker refuses destinations inside its own network unless an
operator allows them. Refused by default, by the address the host name resolves to:

- unspecified (`0.0.0.0/8`, `::`), loopback (`127.0.0.0/8`, `::1`);
- private (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `fc00::/7`, `fec0::/10`);
- link-local (`169.254.0.0/16`, including cloud metadata at `169.254.169.254`, and `fe80::/10`);
- shared address space / CGNAT (`100.64.0.0/10`), `192.0.0.0/24`, `198.18.0.0/15`, `240.0.0.0/4` and
  broadcast, multicast (`224.0.0.0/4`, `ff00::/8`);
- IPv6 addresses that embed one of these IPv4 addresses (IPv4-mapped, IPv4-compatible, IPv4-translated /
  SIIT `::ffff:0:0/96`, NAT64 `64:ff9b::/96`, 6to4 `2002::/16`, ISATAP interface identifiers
  `::0:5efe:a.b.c.d` and `::200:5efe:a.b.c.d`);
- local-use NAT64 (`64:ff9b:1::/48`) and Teredo (`2001::/32`), refused outright. NAT64 prefixes chosen by
  a network operator cannot be recognised; on networks that use one, block that prefix at the network level.

A host name with several addresses is refused when any of them is refused. The check is made inside the
HTTP client's DNS resolution, on the very addresses the connection is then opened to, so a name cannot
resolve to a public address for the check and to an internal one for the connection (DNS rebinding).
Alternative spellings (`2130706433`, `127.1`, `[::ffff:7f00:1]`) resolve to the same addresses and are
refused the same way. The error names the host, the address and the settings that would allow it:

```
http.call to localhost blocked: it resolves to 127.0.0.1, loopback address; allow it with
flowyard.worker.http.allow-hosts (FLOWYARD_WORKER_HTTP_ALLOW_HOSTS) or flowyard.worker.http.allow-cidrs
(FLOWYARD_WORKER_HTTP_ALLOW_CIDRS)
```

Operators opt specific internal targets in on the worker:

| Property | Environment | Meaning |
|---|---|---|
| `flowyard.worker.http.allow-hosts` | `FLOWYARD_WORKER_HTTP_ALLOW_HOSTS` | Comma-separated host names (or IP literals) matched exactly, case-insensitively, against the URL host; any address they resolve to is allowed. |
| `flowyard.worker.http.allow-cidrs` | `FLOWYARD_WORKER_HTTP_ALLOW_CIDRS` | Comma-separated addresses or CIDR ranges (`10.20.0.0/16`, `fd00::/8`, `127.0.0.1`) that may be reached although they are not public. |
| `flowyard.worker.http.max-redirects` | `FLOWYARD_WORKER_HTTP_MAX_REDIRECTS` | Redirects followed per call (default 5, at most 20). |

Both lists are empty by default. Allow as little as possible: an allowed host can be called with any method,
path and body by anyone who can submit a workflow.

Redirects (`301`, `302`, `303`, `307`, `308`) are followed by the handler itself, up to `max-redirects`
(more fail the attempt with `too many redirects`), and every hop is checked against the destination
policy again. `303`, and `301`/`302` after a method other than `GET` or `HEAD`, continue as `GET` without a
body; `307` and `308` keep method and body within the origin. Refused, failing the attempt:

- a redirect from `https` to `http` (the request and the response would travel in clear text);
- a `307` or `308` that would send the request body to another origin (without a body it is followed).

Headers depend on the origin (scheme, host and port):

- redirects within the origin of the original URL keep every header;
- once a redirect leaves that origin, only `Accept`, `Accept-Language`, `User-Agent` and, while a body is
  still sent, `Content-Type` go on. Every other header set by the task, including `Authorization`,
  `Cookie` and `Idempotency-Key`, is dropped for the rest of the call.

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
