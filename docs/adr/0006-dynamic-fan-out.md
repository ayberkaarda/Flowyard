# ADR 0006: Dynamic fan-out / fan-in

Status: Accepted (backend implemented; see [Implementation notes](#implementation-notes))

## Context

Optional module M3: "a task returns N items, engine spawns N child tasks and a join task; graph grows live in
the UI". Today the task graph of a run is fixed at run creation: `RunService.create` inserts every
`task_instance` and `task_edge` row in one transaction, and everything else relies on that:

- ADR 0004: completions take no run lock; the lock order is run row, then task rows in ascending `id` in one
  locking statement; `LOCK_COMPLETION` finds a task's children through `task_edge` and "relies on the run's edges
  being committed together with its tasks". Cancel, requeue and the sweep assume that after their locking
  statement no unfinished row of the run exists that they did not lock.
- ADR 0005: events are outbox rows written in the transaction that makes the change; the reader forwards any
  payload with a `type` and routes it by `runId`. Tasks created with a run produce no task events.
- Handlers receive `input` and run `params` only. No task reads another task's output.
- The web merges `GET /runs/{id}` with live events per task (`web/src/events/merge.ts`) and lays the graph out
  from its shape only (`web/src/features/dag/layout.ts`); an event for a task it does not know is dropped.

Fan-out adds rows to a running graph. The design below keeps every statement of ADR 0004 and the outbox reader
of ADR 0005 as they are, and adds one new kind of completion.

## Decision

1. **A fan-out is a task entry with a `fanOut` block** (`from`, `path`, `maxItems`). It is a template, not a
   row: at run creation it creates no `task_instance`. Its handler, `input` and retry settings describe each
   child.
2. **A join is an ordinary task that lists the fan-out key in `dependsOn`.** It exists from run creation, with a
   static edge `from -> join` (the *structural edge*). Zero, one or several joins per fan-out are allowed.
3. **Children are materialised by the worker inside the success transaction of the source task** (`from`):
   the fenced success, the child rows (`READY`), their edges (`from -> child`, `child -> join`), one
   `run.graph_extended` outbox row and the promotion commit together or not at all. There is no intermediate
   state and no second step that can be lost.
4. **A completion that materialises takes the run lock first.** It joins the "rare multi-row paths" of ADR 0004
   (lock order 1). Completions of children, of joins and of every task without a fan-out stay lock-free.
5. **Join semantics are the existing dependency rules.** A join is promoted when the source and every child
   have succeeded; an empty list promotes it in the source's transaction; a `DEAD` child makes it
   `UPSTREAM_FAILED` and the run `FAILED`. No tolerance setting in this version.
6. **Fan-in data**: a join's handler receives the children's outputs in index order (`TaskContext.fanIn`),
   loaded by the worker when the attempt starts; a new built-in handler `collect` returns them.
7. **One new event, `run.graph_extended`**, and additive fields on `GET /runs/{id}` (`fanOuts`, `tasks[].fanOut`,
   `edges[].fanOut`). Nothing existing changes shape. See [Contract](#contract).
8. **The dashboard shows one stop per fan-out** before it expands, individual stops for up to 8 children, and a
   group node with counts (expandable to a dot matrix) beyond that.

## Definition syntax

```json
{
  "name": "thumbnails",
  "tasks": [
    { "key": "list",    "handler": "echo", "input": { "items": [ { "name": "a.png", "millis": 300 } ] } },
    { "key": "resize",  "handler": "sleep", "fanOut": { "from": "list", "path": "$.items", "maxItems": 50 },
      "input": { "millis": "${item.millis}" }, "maxAttempts": 3 },
    { "key": "collect", "handler": "collect", "dependsOn": ["resize"] },
    { "key": "publish", "handler": "echo", "dependsOn": ["collect"], "input": { "message": "done" } }
  ]
}
```

| Field | Required | Meaning |
|---|---|---|
| `tasks[].fanOut.from` | yes | Key of the task whose output holds the items. Must be an ordinary task. |
| `tasks[].fanOut.path` | no | Where the array is in that output: `$` (default, the output itself) or `$.a.b`. Members match `[A-Za-z0-9_-]{1,64}`, at most 8. No wildcards, filters or indexes. |
| `tasks[].fanOut.maxItems` | no | 1 to `max-fan-out-items`, default 100 (or the limit, when lower). More items fail the source attempt. |

Every other task field keeps its meaning and applies to each child. Stored definitions are normalised with
`path` and `maxItems` filled in.

**Substitution in the template `input`** (string values only, never object keys; single pass, the result is
never scanned again):

- A string that is exactly `${item}`, `${item.a.b}` or `${index}` is replaced by that JSON value with its type
  (an object stays an object, `300` stays a number).
- Inside a longer string (`"https://example.org/img/${item.name}"`) the value must be a string, number or
  boolean and is inserted as text. `${index}` is the zero-based position.
- `$${` is a literal `${`. Any other `${...}` is a validation error.
- A path that an item does not have, or an object, array or `null` inside a longer string, fails the source
  attempt (see [Materialisation](#materialisation)); nothing is silently replaced by `null` or `""`.

**Child keys** are `<fanOutKey>[<index>]`, for example `resize[0]`. Definition keys cannot contain brackets, so a
child key never collides with a static one. `idempotencyKey` of a fan-out task accepts `{index}` in addition to
the existing placeholders; `{taskKey}` renders as the child key, so the default `{runId}:{taskKey}` is unique per
child and stable (the children are derived once, from the recorded output).

### Validation

New rules in `WorkflowValidator`, reported with the existing codes unless stated:

| Rule | Code |
|---|---|
| `fanOut.from` missing, blank or not a valid key; `path` outside the grammar; `maxItems` out of range | `INVALID_FIELD` |
| `fanOut.from` names an unknown task / the task itself | `MISSING_DEPENDENCY` / `SELF_DEPENDENCY` |
| A fan-out task has a non-empty `dependsOn` (its only parent is `from`) | `INVALID_FIELD` |
| `fanOut.from` names another fan-out task (nested fan-out) | `NESTED_FAN_OUT` (new) |
| Unknown `${...}` placeholder in a fan-out `input`, or `{index}` in the `idempotencyKey` of an ordinary task | `INVALID_FIELD` |
| Fan-out disabled (`max-fan-out-items` is 0) | `INVALID_FIELD` |
| Tasks: ordinary tasks + sum of `maxItems` over all fan-outs exceeds `max-run-tasks` | `LIMIT_EXCEEDED` |
| Edges: static edges + structural edges + sum of `maxItems x (1 + joins)` exceeds `max-edges` | `LIMIT_EXCEEDED` |

The cycle check is unchanged: a fan-out task takes part with `[from]` as its dependencies, so
`list -> resize -> collect -> list` is reported as any other cycle. A task may depend on several fan-outs and on
ordinary tasks at once. `${...}` in the `input` of an ordinary task stays plain text.

Why the two restrictions: a child with a second parent would be inserted while that parent may be completing;
the parent's `LOCK_COMPLETION` cannot lock a row that is not committed yet, so the child could miss its
promotion (the race ADR 0004 closed). Authors make the source depend on those tasks instead. Nested fan-out
multiplies the row bound and needs a spec on every child; it is left out until someone needs it.

### Limits

Under `flowyard.limits` (`FLOWYARD_LIMITS_*`):

| Property | Default | Applies to |
|---|---|---|
| `max-fan-out-items` | 1000 | Upper bound of `fanOut.maxItems`. `0` rejects every definition with a fan-out. |
| `max-run-tasks` | 10000 | Worst-case `task_instance` rows of one run (see the rule above). |
| `max-fan-in-bytes` | 1048576 | Sum of the serialized child outputs handed to a join. |
| `max-input-bytes` (existing) | 65536 | Also the size of each rendered child `input`; this is the item size limit. |

The bounds are static: a registered definition can never grow a run beyond `max-run-tasks` rows and `max-edges`
edges, so no row count is taken at run time and two fan-outs of one run cannot race past a limit. Run creation
applies the limits in force then: `maxItems` is clamped to `max-fan-out-items`, and a definition whose bound no
longer fits is refused with `400` (`bad-request`, naming the limit). The effective `maxItems`,
`max-input-bytes` and `max-fan-in-bytes` are stamped on the rows (below), so workers need no limit settings.

## Schema (migration `V11__dynamic_fan_out.sql`)

```sql
ALTER TABLE task_instance
    ADD COLUMN fan_out             jsonb,        -- source rows: the fan-outs to materialise on success
    ADD COLUMN fan_out_expanded_at timestamptz,  -- source rows: set by the materialising completion
    ADD COLUMN fan_in              jsonb,        -- join rows: {"keys": ["resize"], "maxBytes": 1048576}
    ADD COLUMN fan_out_key         text,         -- child rows: key of their fan-out
    ADD COLUMN fan_out_index       int,          -- child rows: position of their item
    ADD CONSTRAINT ck_task_instance_fan_out_child CHECK ((fan_out_key IS NULL) = (fan_out_index IS NULL)),
    ADD CONSTRAINT ck_task_instance_fan_out_expanded
        CHECK (fan_out IS NULL OR state <> 'SUCCEEDED' OR fan_out_expanded_at IS NOT NULL);
CREATE UNIQUE INDEX ux_task_instance_fan_out_child
    ON task_instance (run_id, fan_out_key, fan_out_index) WHERE fan_out_key IS NOT NULL;
```

All columns are nullable without defaults (no table rewrite). The second check makes invariant I8 a database
rule: a completion that does not materialise (a worker from before this change, or a future code path) cannot
mark a source `SUCCEEDED`; it fails loudly as "output could not be stored" instead of promoting a join over
children that were never created. Workers are upgraded before the first definition with a fan-out is registered.

`fan_out` is an array, one entry per fan-out sourced from the task, written by the API at run creation and read
by the worker (record `FanOutSpec`, internal to the backend):

```json
[{"v": 1, "key": "resize", "path": ["items"], "maxItems": 50, "maxInputBytes": 65536, "handler": "sleep",
  "input": {"millis": "${item.millis}"}, "maxAttempts": 3, "backoffMillis": 1000, "maxBackoffMillis": 60000,
  "timeoutMillis": 3600000, "idempotencyKey": "6f0c...:{taskKey}", "joins": ["collect"]}]
```

`{runId}` and `{workflow}` are already rendered in `idempotencyKey`; the worker fills `{taskKey}` and `{index}`.

## Run creation

`RunService.create`, still one transaction: ordinary tasks as today; no row for a fan-out task; for every
fan-out one structural edge `from -> join` per join (deduplicated against an explicit dependency); `fan_out`
on source rows and `fan_in` on join rows. A join is `PENDING` (it has a parent). `CLAIM` additionally returns
`t.fan_out::text` and `t.fan_in::text` (`ClaimedTask.fanOut`, `ClaimedTask.fanIn`).

## Materialisation

For a claimed task with `fanOut != null`, after the handler returned:

0. **Plan, before any transaction** (`FanOutPlanner` in `worker`, pure): read the array at `path` from the
   output, render each child's key, input and idempotency key. Any violation (no array at the path, more than
   `maxItems` items, a rendered input over `maxInputBytes` or with a NUL character, a missing item member) is a
   failed attempt: `HANDLER_ERROR`, error `fan-out 'resize': $.items holds 1200 items; the limit is 50`, under
   the normal retry policy (a flaky upstream may return a valid list next time; a deterministic one ends in the
   dead-letter queue, where the output problem is visible and a requeue starts over).
1. `LOCK_RUN`.
2. `LOCK_COMPLETION` (unchanged; it locks the source and its direct children, which include every join through
   the structural edge).
3. `COMPLETE_SUCCEEDED_FAN_OUT`: `COMPLETE_SUCCEEDED` plus `fan_out_expanded_at = clock_timestamp()`. Zero rows:
   roll back, lease lost, nothing created.
4. Per fan-out, three statements whatever the item count, plus one log line:
   - `INSERT_FAN_OUT_TASKS`: `INSERT INTO task_instance (...) SELECT ... FROM jsonb_to_recordset(CAST(:children
     AS jsonb)) AS c(idx int, task_key text, idempotency_key text, input jsonb)` with `state = 'READY'`,
     `attempt = 0`, `available_at = created_at = updated_at = clock_timestamp()`, the template's handler and retry
     settings, `fan_out_key`, `fan_out_index = c.idx` and the source's `trace_parent` (the run's trace context,
     so one trace still spans the run). A plain insert: a duplicate key is an error, never `ON CONFLICT`.
   - `INSERT_FAN_OUT_EDGES`: `from -> child` for every child and `child -> join` for every child and join.
   - `INSERT_FAN_OUT_EVENT`: one `event_outbox` row, built in SQL from the inserted rows (see Contract).
   - `INSERT_LOG_LOCKED` on the source: `fan-out 'resize': 12 tasks created`.
5. `PROMOTE_CHILDREN` (unchanged). It runs after step 4 and sees the new edges: a join with at least one child is
   not promoted; with an empty list its parents have all succeeded and it becomes `READY` here.
6. Commit. Post-commit finish check as today; it is skipped only when the task has a static child or created
   at least one child (`locked > 1 || created > 0`).

All new SQL lives in `ExecutionSql`. A transient error retries the whole transaction as today (`withRetry`).

Children are born `READY` with one parent that is `SUCCEEDED` in the same commit, so I1 holds from their first
visible moment and no promotion is owed to them. From then on they are ordinary tasks: claim, heartbeat, retry,
dead letter, reaper, cancel, requeue and events need no change.

### Why the run lock

Without it the materialising completion can deadlock a cancel. Cancel holds the run row, and its
`LOCK_UNFINISHED_TASKS` waits on the source row; the completion commits; the cancel's locking statement finishes
on its old snapshot and never sees the children, but `CANCEL_TASKS` (new snapshot) updates them, taking their
row locks late and in scan order. A worker that claimed child `c` meanwhile and completes it holds `c` and waits
for the join `J`, which the cancel locked as `PENDING`; the cancel waits for `c`. The ascending-`id` rule cannot
help because the rows did not exist when the cancel ordered its locks. The same holds for the sweep and requeue.

With `LOCK_RUN` first, the paths that lock "all open rows" and the path that creates rows are serialized by the
run row: either the cancel runs first (the completion then waits holding nothing, and its fenced update matches
no row), or it starts its locking statement after the children are committed and locks them in order. The
completion requests the run row while holding no task row, so the order of ADR 0004 is intact:

1. Run row: last-attempt failure, cancel, requeue, sweep, **and a completion that materialises a fan-out**.
2. Task rows in ascending `id` in one locking statement; later statements change only those rows, the run row,
   **or rows the transaction inserted itself** (invisible to everyone else until commit, so nobody can wait on
   them).
3. Single-row writers unchanged.

Cost: one run-lock acquisition per source task, held for a few statements. The hot path (children) is untouched.

## Invariants

I1 to I7 of ADR 0004 stay as written. New:

- I8. A task with `fan_out` is `SUCCEEDED` if and only if `fan_out_expanded_at` is set, and the children and
  edges of its fan-outs were committed by that same transaction. Children of a fan-out exist only below a
  `SUCCEEDED` source. Because `SUCCEEDED` is terminal, a fan-out is materialised at most once and its child set
  never changes.
- I9. The children of fan-out `f` have keys `f[0] .. f[n-1]`, `fan_out_index` `0 .. n-1` without gaps, in the
  order of the items.
- I10. A join has an edge from the source and, once the fan-out is materialised, from every child; so it is
  `READY` or later only when the fan-out is materialised and every child has succeeded (I1).

## Interleavings checked

- **Run finishing before the fan-out exists.** The finish check needs every task `SUCCEEDED`. Before the
  source's commit the source is not; after it the children exist in the same snapshot. With an empty list and
  no other open task the run is complete and the post-commit check finishes it. The join is not needed for
  this; it only orders the fan-in.
- **Retry of the source.** A failed or reaped attempt never reaches step 3, so no children exist; the next
  attempt's output decides. A source cannot run again after children exist (I8). The handler may run several
  times (at-least-once), the children derive from the one recorded output.
- **Stale worker and the current lease holder both complete the source.** Both lock the source row in step 2;
  the second finds the fence gone in step 3 and rolls back before inserting. Children once.
- **Crash or error after step 3.** The transaction rolls back: source still `RUNNING`, no children, no event;
  the reaper or the worker's failure path takes over as for any lost completion.
- **Cancel vs materialising completion.** Serialized by the run row (above). Completion first: the cancel locks
  and cancels the children with everything else (I6). Cancel first: nothing is created.
- **Co-parent P of join J completes while source S materialises.** Both lock J; ADR 0004's sibling argument
  applies unchanged. Whoever is second sees the other's commit; J still has unfinished children, so it is not
  promoted by either, and the last child to succeed promotes it.
- **Children completing concurrently (wide fan-in).** Each locks J; the last to obtain it sees all others and
  promotes once. Completions of one fan-out's children therefore serialize on J's row, as ADR 0004 states for
  wide fan-ins. With the limit of 1,000 children this is accepted; a fan-out without a join does not serialize.
- **Last-attempt failure of F (another parent of J) vs S.** Both take the run row. S first: J gets its child
  edges, then F marks J `UPSTREAM_FAILED`; the children still run, like any independent branch. F first: J is
  already `UPSTREAM_FAILED`; S materialises all the same, so a later requeue of F finds a complete graph.
- **Child dead-lettered.** `MARK_DESCENDANTS_UPSTREAM_FAILED` reaches J through `child -> J`; run `FAILED`;
  siblings finish. Requeue of the child resets J to `PENDING`; its success promotes J.
- **Source dead-lettered** (handler failure or an invalid list on the last attempt). J and everything below are
  `UPSTREAM_FAILED` through the structural edge; no children. Requeue restarts the source; it materialises then.
- **Sweep.** `PROMOTE_RUN` and the finish statements see only committed rows and edges, so a run in the middle
  of a fan-out has nothing to repair; a lost finish check after the last child is repaired as today.
- **Reaper.** Unchanged; a child whose worker died is retried like any task.

## Fan-in

When a claimed task has `fanIn`, the worker loads, before the handler starts and without locks (the task is
`RUNNING`, so every child is `SUCCEEDED` and its output final):

```sql
SELECT fan_out_key, fan_out_index, id, output::text FROM task_instance
WHERE run_id = :runId AND fan_out_key = ANY (:keys) ORDER BY fan_out_key, fan_out_index
```

and passes `TaskContext.fanIn` (an empty object for other tasks):

```json
{"resize": {"count": 2, "truncated": false,
            "items": [{"index": 0, "taskId": "...", "output": {"sleptMillis": 300}},
                      {"index": 1, "taskId": "...", "output": {"sleptMillis": 120}}]}}
```

When the serialized outputs of all listed fan-outs exceed `maxBytes`, every `output` is left out and `truncated`
is `true`; the references remain. Built-in handler `collect` (added to `BuiltInHandlers`): output
`{"<fanOutKey>": {"count": n, "outputs": [...]}}` in index order; it fails the attempt when `truncated`. `input`
of a join is passed unchanged, as for every task.

## Security

- The item list comes from a handler output, which may be a remote server's response (`http.call`). It can
  choose how many children exist and what their inputs contain, within `maxItems` and `max-input-bytes`. It
  cannot choose the handler, the retry settings or the keys, and substituted text is never interpreted again.
- A template such as `"url": "${item.url}"` lets that response choose the URLs the worker calls. Every child
  call passes the `http.call` destination policy like any other, so internal addresses stay refused, but headers
  written in the template (an `Authorization` value) would be sent to a host the response picked.
  `docs/workflow-definition.md` must say: substitute into the path or the body, not into the host, when the
  source is not trusted.
- Rendered inputs are checked for U+0000 like outputs. Child keys are a validated key plus an integer, so they
  are safe in logs and events. The `run.graph_extended` payload is bounded by `maxItems` (about 150 bytes per
  child, 150 kB at the limit); the worst-case rows and edges of a run are bounded at registration.
- No new endpoint, and nothing reachable without the operator token.

## Contract

Shared by the backend and the web implementation. Additive only: an older dashboard ignores the new fields and
the new event name, and keeps working for workflows without a fan-out.

### `GET /runs/{id}`, `POST /workflows/{name}/runs`, `POST /runs/{id}/cancel`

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

(Task objects are shortened here; every existing field stays.)

- `tasks[].fanOut`: `null` for a task of the definition, `{key, index}` for a materialised child. Template
  entries are never in `tasks`; they are in `fanOuts`.
- `tasks` order: definition order, the children of a fan-out at the position of its definition entry, ascending
  `index`. `edges` keep their order rule with the same positions.
- `edges[].fanOut`: the fan-out key on a structural edge (`from -> join`, present from run creation and never
  removed), otherwise `null`. An edge that is also an explicit dependency carries `null`. Clients treat a missing
  field as `null`.
- `fanOuts`: one entry per fan-out of the definition, in definition order; `[]` without any. `expanded` is
  `false` and `count` `null` until the source has succeeded; then `true` and the number of children (0 for an
  empty list). `joins` are the keys of the tasks that depend on the fan-out.
- `taskCounts` counts rows, so it grows when a fan-out expands (also in `GET /runs`).
- `GET /tasks/{id}` adds `fanOut` with the same meaning.

### Event `run.graph_extended`

Sent once per fan-out, when it is materialised (also with `count: 0`):

```
event: run.graph_extended
data: {"runId":"6f0c...","fanOut":"resize","source":"list","joins":["collect"],"count":2,"handler":"sleep",
       "maxAttempts":3,"tasks":[{"id":"b1...","key":"resize[0]","index":0,"idempotencyKey":"6f0c...:resize[0]"},
       {"id":"b2...","key":"resize[1]","index":1,"idempotencyKey":"6f0c...:resize[1]"}],"ts":"2026-12-09T10:15:30.123Z"}
```

- `tasks` are in index order. Each is a new task in state `READY`, `attempt` 0, `maxAttempts` and `handler` from
  the event, `availableAt`, `createdAt` and `updatedAt` equal to `ts`, everything else `null`,
  `fanOut: {key: <fanOut>, index}`.
- The edges added are exactly `source -> task.key` for every task and `task.key -> join` for every task and
  every entry of `joins`. They are not listed.
- `ts` is `clock_timestamp()` when the event row is written, not earlier than any child's `updatedAt`.
- Order: the event is written by the transaction that completes the source, after the source's
  `task.state_changed` to `SUCCEEDED` and before the join's `PENDING -> READY` of an empty fan-out. Every event
  of a child comes from a later transaction and therefore arrives later (ADR 0005, dependent changes).
- Payload row: `{"type": "run.graph_extended", ...}` inserted into `event_outbox` by `INSERT_FAN_OUT_EVENT`
  (`json_build_object` with `json_agg(... ORDER BY fan_out_index)`, `'[]'` for none, `flowyard_iso` for `ts`).
  No trigger, no change to `OutboxEventReader`, `EventHub` or `EventController`.
- No other event changes. Children produce `task.state_changed`, `task.lease_renewed` and `task.log` like any
  task; there is still no event for the creation of the tasks of a new run.

### Workflow definition responses

`POST /workflows` and `GET /workflows/...` return the fan-out task with `fanOut: {from, path, maxItems}` filled
in and `dependsOn: []`. New violation code `NESTED_FAN_OUT`; clients show unknown codes with their message.

## Dashboard behaviour

Data (`web/src/events`, `web/src/api`):

- `RunTask.fanOut`, `RunEdge.fanOut`, `RunDetail.fanOuts` in `types.ts` and `normalize.ts` (missing means
  `null` / `[]`).
- `run.graph_extended` in `EVENT_NAMES` and `parseEvent`; `applyGraphExtended(run, event)` in `merge.ts`:
  appends the tasks that are not present yet (by `id`) at the position rule of the contract, appends the edges,
  sets `expanded` and `count`, recomputes `taskCounts`. Applying it twice, or after a snapshot that already
  holds the children, changes nothing. The runs list adds `count` to its `READY` bucket.
- A `task.state_changed` for a task the cached run does not hold triggers one debounced refetch of that run
  instead of being dropped (a snapshot taken just before the fan-out, with the event missed). `mergeRunSnapshot`
  already keeps tasks by `id`; tasks only in the cache and not in the fresh snapshot are dropped as today.

View model (new pure function, for example `web/src/features/dag/graphView.ts`): from `tasks`, `edges`,
`fanOuts` and the set of fan-outs the user expanded it returns the nodes and edges to draw. Layout and
`DagView` consume only this.

- Structural edges (`fanOut != null`) are never drawn.
- **Not expanded yet**: one placeholder stop per fan-out (node id `fanout:<key>`, which no task key can equal),
  dashed, labelled with the key and "waits for `<from>`"; edges `from -> placeholder -> each join`. It shows
  blocked when the source is `DEAD`, `UPSTREAM_FAILED` or `CANCELLED`.
- **Expanded, 1 to 8 children** (`INLINE_MAX = 8`): the children as normal stops in place of the placeholder.
- **Expanded, 0 children**: the placeholder stays as a solid, done stop labelled `x0`.
- **Expanded, more than 8 children**: one group node: key, `x<count>`, a bar segmented by display state, and
  counts ("37 running, 2 retrying, 80 done"). Its state is the most urgent among its children (dead, retry,
  running, ready, pending, succeeded). Edges `from -> group -> each join`, drawn done when every child succeeded
  and active while any runs. Click (or Enter) expands it in place into a dot matrix, one small dot per child in
  index order coloured by state; a dot selects that task for the inspector like a stop does; a second control
  collapses it. The choice is kept per fan-out while the page is open. A selected child inside a collapsed group
  keeps the group highlighted.

Layout stability (`layout.ts`):

- The layout input is the view model's shape, not the raw task list, so state changes of children never run the
  layout again, and a collapsed group of 1,000 costs one node.
- A fan-out always occupies exactly one rank between its source and its joins, whether placeholder, inline
  children or group. Materialising or expanding therefore never changes the column of any other stop; only
  vertical positions may move. Columns come from the rank, with a column as wide as its widest node (the dot
  matrix is wider than a disc), not from rounding `x`. A fan-out whose `maxItems` exceeds the inline limit gets
  a group-wide column from the start, so materialising never moves a stop horizontally; only a user opening a
  dot matrix may widen its column and push later columns to the right.
- Inline children are placed top to bottom by `index`: after the layout, the vertical slots it gave to the
  children of one fan-out are reassigned in index order.
- Moved stops animate to their new position (about 250 ms, none with `prefers-reduced-motion`); new stops fade
  in. The viewport does not jump: the scroll position is kept relative to the source stop.
- Live updates of a large run are applied to the cache at most once per animation frame.

The visual design of the placeholder, the group node and the dot matrix follows the existing metro-map tokens.

## Tests that must exist

Validator (`WorkflowValidatorTest`): every rule of the table; cycle through a fan-out; both static bounds at
their edge; substitution grammar (`$${`, unknown placeholder, exact vs embedded).

Planner (`FanOutPlannerTest`): typed and embedded substitution; keys and idempotency keys; path lookup; each
violation message; no second pass over substituted text; NUL in a rendered input.

Worker integration (`FanOutIT`, real PostgreSQL, sweep disabled unless stated; locking cases beside
`CompletionLockingIT`):

1. Three items: three `READY` children with keys, inputs, idempotency keys, `trace_parent`, `fan_out_index`,
   the edges, join `PENDING`; children succeed; join `READY` once; `fanIn` in index order; run `SUCCEEDED` once.
2. Empty list: join `READY` in the source's transaction; without a join and as the last task the post-commit
   check finishes the run.
3. Atomicity: a failure injected after step 3 (for example a conflicting row) rolls everything back: source
   `RUNNING`, no child, edge or outbox row; a later attempt materialises once.
4. Exactly once: two completions of the source race (stale and current lease); one child set, one event.
   Reaper on an expired source vs its late completion: one outcome.
5. Invalid output (no array, too many items, input too large, missing member): failed attempt with the message,
   retry, then `DEAD`, join `UPSTREAM_FAILED`, run `FAILED`, no children; requeue, valid output, materialised.
6. Cancel vs materialising completion, deterministic in both orders: completion uncommitted, the cancel waits
   on the run row, then cancels every child (I6); cancel first, the completion writes nothing. Stress with
   children that finish at once: no SQLSTATE `40P01`, `pg_stat_database.deadlocks` unchanged.
7. Co-parent of the join completes during materialisation, both orders: join promoted only by the last child.
8. Wide fan-in: 200 children completed concurrently, repeated: join `READY` once, one `PENDING -> READY` event.
9. Dead child: join `UPSTREAM_FAILED`, run `FAILED`, siblings finish; requeue the child: join `PENDING`, then
   `READY`, run re-opened and `SUCCEEDED`.
10. Last-attempt failure of another parent of the join vs materialisation, both orders.
11. Sweep during a fan-out changes nothing; a skipped finish check after the last child is repaired by one pass.
12. Independence: with the run row locked by another session a child's completion returns and the source's
    completion waits.
13. The check constraint rejects `COMPLETE_SUCCEEDED` on a row with `fan_out`.
14. The randomized mix of ADR 0004 (test 11) with fan-outs in the random DAGs: no deadlock, I1 to I10 at rest.
15. Benchmark rerun without fan-out: throughput within noise of `docs/benchmarks.md`.

API (`RunApiIT`, `WorkflowApiIT`, `EventContractIT`, `EventStreamIT`): response shapes before and after
expansion including order and the structural edge; limits at registration and at run creation; golden payload of
`run.graph_extended` (two children and none); stream order source `SUCCEEDED`, `run.graph_extended`, child
events; the existing contract tests unchanged.

Web: `parseEvent`; `applyGraphExtended` idempotent and in order, with snapshot merge in both arrival orders;
unknown-task refetch; view model for each presentation and for the hidden structural edge; layout: other stops
keep their column when a fan-out expands, children ordered by index, child state changes do not re-run the
layout. Playwright `fanout.spec.ts` (two workers): the six-child example grows without a reload and the run
succeeds; the wide example shows a group with its count, expands to dots, and a dot opens the inspector.

## Examples

- `examples/fanout-thumbnails.json`: `list` (`echo`, six items with `name` and `millis`), `resize` (`sleep`,
  `${item.millis}`), `collect`, `publish`. The inline presentation.
- `examples/fanout-flaky.json`: eight items with a failure probability each, `fail.randomly` with `${item.p}`,
  `maxAttempts` 2: retries, usually a dead child, the join blocked, and the requeue path.
- `examples/fanout-wide-200.json`: 200 items written out in the file, `sleep` children, `maxItems` 200: the
  group node and the dot matrix. No generator handler is added for it.

`docs/workflow-definition.md`, `docs/execution-model.md` and `docs/api.md` are updated with the sections above.

## Consequences

- The task graph of a run is no longer fixed at creation, but it changes at one point only, under the run lock,
  and every other path keeps its assumptions.
- A source task's completion is heavier: the run lock, up to 1,000 rows and their edges, one large event. It
  happens once per fan-out.
- Children of one fan-out with a join complete one at a time (the join's row). Expect roughly single-run
  throughput for them, not the multi-worker figure.
- The structural edge stays in `task_edge` and in the API; clients must not draw it.
- Handlers gain `fanIn`; existing handlers ignore it. Data still does not flow between ordinary tasks.
- Old workers cannot complete a fan-out source (check constraint), so mixed versions fail loudly.

## Alternatives considered

- **Materialise after the commit** (the API scheduler or a second worker step reads the output and creates the
  children): needs a "materialising" state so the run cannot finish and the join cannot be promoted in the gap,
  a repair path for a crash in the gap, and a guard against doing it twice. Atomic materialisation needs none.
- **No run lock, cancel re-locks until it finds no new row**: rows that appear later have arbitrary ids, so the
  re-lock breaks the ascending order and the deadlock above remains.
- **A placeholder row for the fan-out task**: gives the UI a node for free, but needs a state that is neither
  claimable nor finished and special cases in the finish check, cancel and the sweep.
- **`fanOut` nested in the source task with an inline `join`**: one entry describes three tasks; the join could
  not have other dependencies or dependents declared the usual way.
- **Children with further parents, nested fan-out**: see Validation.
- **Failure tolerance on the join** (`minSuccess`): a join running below a `DEAD` child breaks I1 and I5 and
  changes what a `FAILED` run means; a separate decision if wanted.
- **Runtime row counting for the limits**: racy between two fan-outs of a run unless it takes the run lock
  before the handler output is known to be valid; the static bound is exact enough and checked at registration.
- **Event from a trigger on insert**: a row trigger writes one event per child, a statement trigger cannot tell
  a fan-out from a run creation without more state. An explicit insert by the materialiser is one row.
- **No new event, clients refetch on an unknown task**: the graph would grow one round trip late and after the
  first child event; kept only as the safety net.
- **Listing every edge in the event**: three times the payload for information the rule already gives.

## Implementation notes

- Code: `FanOut`, `FanOutSpec`, `FanInSpec`, `FanOutTemplate` (substitution grammar, shared by the validator and the
  worker) and the new statements of `ExecutionSql` in `common`; `FanOutPlanner`, `FanIn`, `TaskStore.succeed` and
  the `collect` handler in `worker`; run creation and the read model in `RunService`; migration
  `V11__dynamic_fan_out.sql` as specified.
- `TaskDefinition.hasFanOut()` is deliberately not named like a bean getter: an `isFanOut()` would be serialized
  into stored definitions as `"fanOut": false`.
- `INSERT_FAN_OUT_TASKS` takes one `clock_timestamp()` per statement, so `availableAt`, `createdAt` and `updatedAt`
  of the children of one fan-out are equal; the event's `ts` is taken later and is not earlier than any of them.
- A failure to load a join's fan-in because the database is unreachable releases the attempt without spending it
  (like any outcome that cannot be recorded); any other failure to load it fails the attempt.
- A source output that cannot be planned is recorded as a failed attempt by `TaskRunner` before the success
  transaction; `TaskStore.succeed(task, output)` plans by itself and throws `FanOutPlanner.FanOutException`.
- Lock-order tests (`FanOutIT`): the cancel vs materialisation interleaving is checked deterministically in both
  orders (the cancel must be waiting on the run row, and the completion must hold it), and the deadlock of "Why
  the run lock" is reproduced deterministically: the cancel's statements are issued one by one with the join
  given the highest id, so a child's completion holds the child and waits for the join. A completion chosen as
  the deadlock victim retries (`40P01` is transient) and hides the deadlock, so the test asserts on
  `pg_stat_database.deadlocks`. Without the run lock it records deadlocks; with it none.
- Mutation checks run during implementation: materialising outside the success transaction fails the atomicity
  test; dropping the run lock of the materialising completion fails four `FanOutIT` cases (including the
  deterministic deadlock); a finish check that ignores unexpanded fan-outs fails the run-completion test.
- The fan-in size is summed in SQL (`FAN_IN_BYTES`) before anything is loaded; over the limit only the references
  are read (`LOAD_FAN_IN_REFERENCES`), so a large fan-in cannot exhaust the worker's memory.
- A fan-out `idempotencyKey` without `{taskKey}` or `{index}` is rejected (`INVALID_FIELD`): every child would get
  the same key.
- To issue the cancel's statements one by one, `RunCancellation.LOCK_UNFINISHED_TASKS`, `CANCEL_TASKS` and
  `CANCEL_RUN` are public.
