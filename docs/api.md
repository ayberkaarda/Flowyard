# HTTP API

The API listens on port 8080. The web dashboard reaches it under `/api` (nginx and the Vite dev proxy strip the
prefix), so `GET /api/runs/{id}` in the browser is `GET /runs/{id}` here. Errors are
[RFC 7807](https://www.rfc-editor.org/rfc/rfc7807) problem details (`application/problem+json`) with a `type` of
`urn:flowyard:problem:{invalid-workflow|not-found|bad-request|conflict|payload-too-large|internal}`.
Timestamps are ISO-8601 strings.

## REST

| Endpoint | Response |
|---|---|
| `POST /workflows` | Registers a definition ([workflow-definition.md](workflow-definition.md)); `201` new version, `200` unchanged |
| `GET /workflows` | `{items: [{name, latestVersion, versionCount, updatedAt}]}` |
| `GET /workflows/{name}` | `{name, latest, versions: [{id, version, createdAt}]}` |
| `GET /workflows/{name}/versions/{v}` | One stored version |
| `POST /workflows/{name}/runs` | Optional body `{"params": {...}, "version": 2}`; `201` with the run (as `GET /runs/{id}`) |
| `GET /runs?page=0&size=20&workflow=` | `{items: [{id, workflowName, workflowVersion, state, createdAt, finishedAt, taskCounts}], page, size, total}`, newest first, `size` at most 100 |
| `GET /runs/{id}` | `{id, workflow: {id, name, version}, state, params, createdAt, finishedAt, taskCounts, tasks, edges}` |
| `GET /tasks/{id}` | Task detail with `attempts` |
| `GET /tasks/{id}/logs?afterId=&limit=` | `{items: [{id, attempt, ts, level, message}], nextAfterId}` |
| `GET /dlq?page=0&size=20` | Dead-lettered tasks ([execution-model.md](execution-model.md#dead-letter-queue)) |
| `POST /dlq/{taskId}/requeue` | `{taskId, state, attempt, runId, runState}`; `409` when not dead-lettered |
| `GET /events?runId=` | Server-sent events, see below |

### Tasks in `GET /runs/{id}`

`tasks` are in definition order; `edges` are `{parent, child}` task keys; `taskCounts` maps state to count.

```json
{"id": "6f0c...", "key": "load", "taskKey": "load", "handler": "echo", "state": "RUNNING",
 "attempt": 1, "maxAttempts": 3, "availableAt": "...", "leaseUntil": "...", "workerId": "worker-1",
 "idempotencyKey": "...", "input": {}, "output": null, "error": null,
 "createdAt": "...", "updatedAt": "...", "startedAt": "...", "finishedAt": null}
```

`key` and `taskKey` hold the same value. `startedAt` is the last time the task became `RUNNING` (its current or
latest attempt); `finishedAt` is set when it reaches `SUCCEEDED`, `DEAD`, `CANCELLED` or `UPSTREAM_FAILED` and
cleared when it leaves that state again (a dead-letter requeue). A database trigger maintains both and sets
`updatedAt` to `clock_timestamp()` on every state change, so the three agree with the event timestamps.

### `GET /tasks/{id}`

The task fields above plus `runId`, and `attempts`, one entry per attempt number that wrote log lines:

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

## Event stream: `GET /events`

`GET /events` streams changes of all runs; `GET /events?runId={uuid}` only those of one run. The response is
`text/event-stream`. It starts with `retry: 3000` and a `: connected` comment, then sends events:

```
id: 42
event: task.state_changed
data: {"runId":"...","taskId":"...","taskKey":"b","state":"RUNNING","previousState":"READY","attempt":1,...}

```

`id` is a sequence number of the API instance (monotonic, restarts at 1 with the instance; events of one stream
are in commit order). A `: keepalive` comment is sent every 15 s (`FLOWYARD_EVENTS_KEEPALIVE`) so proxies keep the
connection open and a dead client is noticed.

| Event | Data |
|---|---|
| `task.state_changed` | `{runId, taskId, taskKey, state, previousState, attempt, workerId, leaseUntil, availableAt, error, ts}` |
| `task.lease_renewed` | `{runId, taskId, taskKey, workerId, leaseUntil, ts}`: one per heartbeat of a running task |
| `task.log` | `{runId, taskId, taskKey, id, attempt, ts, level, message, truncated}` |
| `run.state_changed` | `{runId, state, previousState, ts}`; also on run creation, with `previousState: null` |
| `run.finished` | `{runId, state, ts}`: sent right after a `run.state_changed` to `SUCCEEDED`, `FAILED` or `CANCELLED` |
| `stream.resync` | `{ts}`: the server's database listener reconnected and events may have been lost; reload |

`ts` is ISO-8601 in UTC with milliseconds and comes from the same clock as the rows: the timestamp the change
wrote, taken with `clock_timestamp()` (the moment of the change, not the start of its transaction). It equals the
task's `updatedAt` (and `startedAt`/`finishedAt` where they changed) for `task.state_changed`, the run's
`finishedAt` for `run.state_changed`/`run.finished` to a terminal state (its `createdAt` on creation), and the
log line's `ts` for `task.log`, each cut to milliseconds. A lease renewal and a run re-opened by a requeue write no
timestamp column, so their `ts` is `clock_timestamp()` at the change; `stream.resync` carries the API's clock. `error` is cut to 1,000 characters. A `task.log` message is cut until the notification fits below
PostgreSQL's 8,000-byte `NOTIFY` limit (2,000 characters at most); `truncated` then is `true` and the whole line is
available from `GET /tasks/{id}/logs`. A retry is a single `RUNNING -> READY` change with the error set; tasks
created with a run (roots `READY`, the rest `PENDING`) produce no task events, so load `GET /runs/{id}` first and
apply events on top.

There is no replay: `Last-Event-ID` is ignored. A client that reconnects (EventSource does so by itself) should
reload the run, as it should after `stream.resync`.

### How it works

Migration `V4__event_notifications.sql` adds triggers that call `pg_notify('flowyard_events', json)`:

- `task_instance`, after an update that changes `state` (state event) or only `lease_until` of a `RUNNING` task
  (lease event);
- `run`, after insert and after a change of `state`;
- `task_log`, after insert.

PostgreSQL delivers notifications when the transaction commits, in commit order, and drops them on rollback, so
the stream never shows a change that did not happen. Each API instance keeps one dedicated connection outside
the pool that `LISTEN`s on the channel and waits for notifications with a timeout. When that connection breaks it
is re-opened with a doubling backoff (200 ms up to 5 s), the channel is listened to again and every stream gets
`stream.resync`. An idle connection is probed with `SELECT 1` every 10 s.

Notifications go to an in-memory hub that numbers them and offers each to the queue of every matching stream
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
typically below 20 ms.

| Property (`flowyard.events.*`) | Environment | Default |
|---|---|---|
| `enabled` | - | true |
| `keepalive` | `FLOWYARD_EVENTS_KEEPALIVE` | 15s |
| `queue-capacity` | `FLOWYARD_EVENTS_QUEUE_CAPACITY` | 1024 |
| `max-subscribers` | `FLOWYARD_EVENTS_MAX_SUBSCRIBERS` | 1000 |
