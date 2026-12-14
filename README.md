<div align="center">

# Flowyard

**A fault-tolerant workflow engine that runs DAGs of dependent tasks across a pool of workers, with PostgreSQL as its only infrastructure: kill a worker mid-run and the engine notices the missed heartbeat, reclaims the task and finishes the workflow.**

English | [Türkçe](README.tr.md)

[![CI](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml/badge.svg)](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

<img src="docs/images/app/01-run-live.png" alt="Flowyard dashboard showing a live run of the 15-task etl-nightly workflow: the DAG laid out left to right with 8 tasks succeeded, join-orders-customers running and the rest pending, a task panel with the remaining lease time and idempotency key, and a live log following the running attempt" width="900">

</div>

> **Pre-release.** Phases 0 to 5 are done: versioned workflow definitions with cycle detection, runs, the SKIP LOCKED claim loop, fenced completion and child promotion, heartbeated leases, the lease reaper, retries with full-jitter backoff, the dead-letter queue with requeue, the live event stream and the React dashboard, operator-token authentication and run cancellation, and in Phase 5 Prometheus metrics, OpenTelemetry traces, a Grafana dashboard, a benchmark and task completion without the run lock, all covered by integration, container and browser end-to-end tests. The event outbox of ADR-0005 has since replaced per-row `NOTIFY`. All nine optional modules are done as well: workflow-as-code with YAML, TypeScript and a JSON Schema (M1), cron and webhook triggers (M2), dynamic fan-out/fan-in (M3), run replay and re-run from a node (M4), fair scheduling between tenants (M5), a highly available control plane (M6), chaos actions (M7), a polyglot worker in Go speaking an HTTP worker API (M8) and the claim plan view (M9); see [Modules](#modules). See [Project status](#project-status).

**Worth a look:**

- **PostgreSQL is the queue.** No Redis, no broker: a worker claims up to `concurrency` ready tasks in one `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT n)` statement, so enqueue, state changes and child promotion share one transaction and there is no dual write. A test runs 1,000 independent tasks on 8 workers and checks that every task executed exactly once ([ADR-0001](docs/adr/0001-postgres-skip-locked-queue.md), [Claim](docs/execution-model.md#claim)).
- **Fencing tokens on every write.** Each claim issues a fresh `lease_token`; heartbeats, completions, failures and even task log lines are written `WHERE id = ? AND lease_token = ?`, so a worker that lost its lease can never overwrite the outcome of the current holder or append to the next attempt's log ([ADR-0002](docs/adr/0002-lease-fencing-tokens.md), [Fencing](docs/execution-model.md#fencing)).
- **Lease loss is judged on the worker's own clock.** Heartbeats renew the lease; if no renewal succeeded for `lease - heartbeat interval`, the worker gives the task up before the lease can expire, so a hung database connection cannot leave a zombie handler running next to its replacement ([Heartbeats](docs/execution-model.md#heartbeats)).
- **Completion without the run lock.** A successful completion locks only its own row and its direct children, in ascending `id` in one statement, then promotes the children in a separate statement whose snapshot is taken after those locks, so two parents finishing at the same moment cannot both miss their shared child. Whether the run is finished is checked after the commit, so the last of several concurrent finishers always sees every success. Deterministic and stress tests cover the races (sibling parents, two last finishers, cancel against completion, a randomized mix checked for deadlocks), and a bounded safety sweep re-applies the same idempotent rules for anything a crashed worker left half done ([ADR-0004](docs/adr/0004-completion-without-run-lock.md), [Completion and promotion](docs/execution-model.md#completion-and-promotion), [Safety sweep](docs/execution-model.md#safety-sweep)).
- **One trace from request to every task.** The API stores the W3C `traceparent` of the run-creation span with every task, and each worker starts the attempt's span as its child, so one trace reaches from `POST /workflows/{name}/runs` to every task attempt on whichever worker it ran, across retries. Metrics (queue depth, claim latency, task duration, retries, heartbeats, busy slots) are served on a separate management port that is never published on the host ([Observability](#observability), [docs/observability.md](docs/observability.md)).
- **A real kill test.** `KillWorkerContainerIT` runs two worker processes in containers, sends `SIGKILL` to the one running a long task and asserts that the other one takes it over within lease + reaper interval and that the run succeeds. With the test's short lease the task is reclaimed about 3.3 s after the kill ([Tests](docs/execution-model.md#tests)).
- **Cycle errors that name the cycle.** Definitions are validated with Kahn's algorithm, and the tasks it cannot order are searched for the actual loops, so the `400` says `dependency cycle: a -> b -> c -> a` instead of just "invalid" ([Validation](docs/workflow-definition.md#validation)).
- **Live updates straight from the database.** Triggers write every state change, lease renewal and log line into an event outbox table in the same transaction; the API reads the committed rows every 20 ms, so the stream never shows a change that rolled back, and changes that depend on each other arrive in commit order. The API fans them out over Server-Sent Events, and the browser opens the stream with a single-use ticket that expires after 30 s, so the operator token never appears in a URL. The browser end-to-end test measures delivery from the database timestamp to arrival in the page and asserts a 95th percentile below 300 ms; recent CI runs measured a median of 4 to 6 ms and a 95th percentile of 13 to 35 ms ([Event stream](docs/api.md#event-stream-get-events), [ADR-0003](docs/adr/0003-sse-over-websockets.md)).
- **Locked down by default.** Every route needs the operator token and the API refuses to start without one. `http.call` refuses loopback, private, link-local and other internal destinations unless allowed, and checks the address the host name actually resolved to, the one the connection is opened to, so DNS rebinding cannot slip past it; every redirect hop is checked again. The API and the worker connect to PostgreSQL as a non-superuser role that can only read and write rows ([Authentication](docs/api.md#authentication), [http.call destinations](docs/workflow-definition.md#httpcall-destinations-and-redirects), [Database roles](docs/deployment.md#database-roles)).
- **Fan-out materialised atomically.** A task can return a list, and the engine creates one child per item plus the joins that wait for them. The children, their edges and the `run.graph_extended` event are written in the same transaction as the source's fenced success, so there is no half-expanded state: a lost lease, a crash or a rollback leaves no children, and a stale and a current completion cannot both create them. That completion takes the run lock first, which keeps it from deadlocking a cancel; every other completion stays lock-free ([ADR-0006](docs/adr/0006-dynamic-fan-out.md), [Fan-out](#dynamic-fan-out-and-fan-in-m3)).
- **A control plane that survives its leader.** Any number of API replicas; the one holding a PostgreSQL session advisory lock runs the reaper, the sweep and the outbox cleanup. When it is killed with `SIGKILL` the lock goes with its session and another replica took over after 1,053 ms and 798 ms in the container test (199 ms seen through the proxy in the demo); a frozen leader stands down on its own clock before the database ends its session, at most 7 s. Stream tickets live in the database as digests, so a ticket works on every replica and opens exactly one stream ([ADR-0007](docs/adr/0007-highly-available-control-plane.md), [HA control plane](#highly-available-control-plane-m6)).

## Demo

<img src="docs/images/app/demo.webp" alt="Recording of the Flowyard dashboard: a run starts, task nodes turn green as they succeed, a worker is killed mid-task, its task is reclaimed by another worker after the lease expires, and the run finishes" width="900">

The recording shows the real dashboard against a running stack: a worker is killed while it runs a task, the lease reaper hands the task to another worker, and the run still finishes.

## Features

- **Workflow definitions.** DAGs as JSON through the REST API, validated (unknown fields, limits, duplicate keys, unknown handlers, missing dependencies, cycles) with every problem returned at once as RFC 7807 `problem+json`, and versioned: an identical re-post creates nothing, a changed one creates the next version.
- **Runs.** A run is created in one transaction from a fixed definition version; root tasks start `READY`, the rest `PENDING`, and children are promoted as their parents succeed.
- **Durable queue on PostgreSQL.** `SELECT ... FOR UPDATE SKIP LOCKED` claims, an adaptive poll interval, one virtual thread per task.
- **Leases and heartbeats.** 30 s leases renewed every 10 s by default; a lease reaper in the API reclaims tasks of workers that stopped heartbeating, and stale writes are rejected by fencing tokens.
- **Retry policy per task.** `maxAttempts`, exponential backoff with full jitter (`backoffMillis`, `maxBackoffMillis`) and a per-attempt `timeoutMillis`.
- **Dead-letter queue.** Tasks that run out of attempts are parked with their reason and last error, their descendants are marked `UPSTREAM_FAILED`, and `POST /dlq/{taskId}/requeue` gives them a fresh start and re-opens the run.
- **Idempotency keys.** A per-task template (`{workflow}:{runId}:{taskKey}`) rendered once per run and passed to handlers; `http.call` sends it as an `Idempotency-Key` header.
- **Built-in handlers.** `echo`, `sleep`, `http.call` and `fail.randomly` (seedable, for chaos runs).
- **Graceful shutdown.** A stopping worker stops claiming, gives in-flight tasks a grace period, then releases the rest with a fenced update.
- **Run cancellation.** `POST /runs/{id}/cancel` cancels the run and every unfinished task in one transaction; a running attempt is fenced out and its result discarded ([Cancel](docs/execution-model.md#cancel)).
- **Live event stream.** An event outbox table, written by triggers in the same transaction and read by the API with a snapshot cursor, fanned out over Server-Sent Events with bounded per-client queues, keepalives and a resync signal after a reader reconnect ([docs/api.md](docs/api.md#event-stream-get-events)).
- **Dashboard.** React app with the live DAG graph, run list, task inspector with per-attempt history and live log, workflow versions, a definition editor that shows rejected cycles, the dead-letter page, cancel and requeue actions, and a dark theme.
- **Workers in one list.** Java workers and remote workers report to one registry. The Workers page shows how many slots are free, which worker went silent and which handlers are missing on some worker ([docs/api.md](docs/api.md#workers)).
- **Workers in other languages.** An optional HTTP API lets workers run without database access, using credentials that can be revoked. A Go worker is included. It can safely repeat a call whose answer was lost, and it normally asks for the next step of a chain at once instead of waiting for its poll ([docs/polyglot-worker.md](docs/polyglot-worker.md)).
- **Fair scheduling.** Worker slots are shared between tenants by weight, so a large run cannot starve the others; priority orders work inside a tenant, and a Scheduling page shows who held the pool ([docs/scheduling.md](docs/scheduling.md)).
- **Operator token.** One bearer token guards every API route and the dashboard sign-in; health checks stay open ([Authentication](docs/api.md#authentication)).

Non-goals: arbitrary code upload or sandboxing (task handlers are registered in worker code), and exactly-once delivery. Flowyard provides at-least-once delivery plus idempotency keys.

## Architecture

```mermaid
flowchart LR
  subgraph Clients
    UI["Web dashboard<br/>React + TS + React Flow"]
    CLI["REST client / CLI"]
  end
  subgraph Control["Control plane (Spring Boot)"]
    API["REST API<br/>workflows, runs, DLQ"]
    SCH["Scheduler<br/>promotes ready tasks"]
    REAP["Lease reaper<br/>reclaims expired leases"]
    SSE["Event stream<br/>SSE fan-out"]
  end
  subgraph Data["PostgreSQL"]
    T1[("workflow_def")]
    T2[("run / task_instance")]
    T3[("task_log")]
    T4[("dead_letter")]
  end
  subgraph Workers["Worker pool (N replicas)"]
    W1["Worker 1"]
    W2["Worker 2"]
    W3["Worker N"]
  end
  OTEL["OTel collector → Prometheus / Tempo / Grafana"]

  UI -- REST --> API
  CLI -- REST --> API
  UI -- SSE --> SSE
  API --> T1 & T2
  SCH --> T2
  REAP --> T2
  W1 & W2 & W3 -- "claim (SKIP LOCKED), heartbeat, complete" --> T2
  W1 & W2 & W3 -- logs --> T3
  T2 -- "event outbox" --> SSE
  SCH -- "attempts exhausted" --> T4
  Control -.-> OTEL
  Workers -.-> OTEL
```

Everything in this diagram is in place. The observability containers start only with the `observability` compose profile: traces go through the OTel collector to Tempo, and Prometheus scrapes the metrics directly from the management ports ([Observability](#observability)).

**Critical path: claim, heartbeat, crash, reclaim**

```mermaid
sequenceDiagram
  participant W1 as Worker 1
  participant DB as PostgreSQL
  participant R as Lease reaper
  participant W2 as Worker 2
  W1->>DB: UPDATE task SET state=RUNNING, lease_until=now()+30s ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT 1)
  loop every 10s
    W1->>DB: heartbeat: lease_until = now()+30s WHERE id=? AND lease_token=?
  end
  Note over W1: process crashes
  R->>DB: find RUNNING tasks with lease_until < now()
  R->>DB: state=READY, attempt+1, available_at=now()+backoff(attempt)
  W2->>DB: claim (SKIP LOCKED) gets the task with a new lease_token
  W2->>DB: complete WHERE lease_token = new token (old token writes are rejected)
  DB-->>R: outbox row task.state_changed → SSE → dashboard turns node green
```

All SQL that changes execution state lives in the `common` module, and the retry policy, the lease reaper and the dead-letter requeue are implemented there once, so the API and the workers give a failure the same meaning wherever it is detected. The full model is in [docs/execution-model.md](docs/execution-model.md); the decisions behind it are in [docs/adr/](docs/adr/).

## Screenshots

Taken from the running stack (`docker compose up`) in a headless browser.

### Live run

A run in progress: the DAG fills in from the event stream, the selected task shows its remaining lease and idempotency key, and the live log follows the running attempt.

![Live run of the etl-nightly workflow](docs/images/app/01-run-live.png)

### Live run, dark theme

The same view in the dark theme.

![Live run in the dark theme](docs/images/app/02-run-live-dark.png)

### Runs

Recent runs, newest first, with state, per-task progress dots, start time and duration, filterable by state and workflow and updated live.

![Runs list](docs/images/app/03-runs.png)

### Dead letters

Tasks that ran out of attempts, here an `http.call` to a private address refused by the destination policy, with the last error, attempt history, blocked downstream tasks and a requeue action.

![Dead-letter queue](docs/images/app/04-dead-letters.png)

### Workflows

Registered workflows with their version history and the stored definition of the selected version.

![Workflows and versions](docs/images/app/05-workflows.png)

### Rejected cycle

Registering a definition that contains a loop: the `400` problem response names the cycle, the editor highlights the lines that form it and the loop is drawn.

![Workflow registration rejected because of a dependency cycle](docs/images/app/06-register-cycle.png)

### Cancelled run

A run cancelled while a task was running: unfinished tasks become `Cancelled` and the log records that the running attempt was fenced out.

![Cancelled run](docs/images/app/07-run-cancelled.png)

### Sign in

The dashboard asks for the operator token and keeps it only in the current browser tab.

![Sign-in screen](docs/images/app/08-sign-in.png)

### Worker killed, task reclaimed

The worker running `reconcile` was killed: attempt 1 is marked reclaimed after its lease ran out, and attempt 2 is running on the other worker.

![Run with a task reclaimed from a killed worker](docs/images/app/09-run-retry.png)

### Design system

Colour tokens for every task state, typography (IBM Plex Sans and Mono) and the shared components, from the design phase.

![Design system](docs/images/design/10-design-system.png)

## Modules

Optional modules built on top of the core engine. Each one has its own decision record or document, and none of them changes the guarantees of the core.

### Workflow-as-code (M1)

Definitions can be written as commented YAML or typed TypeScript and compiled to the JSON the API takes, with the SDK and `flowyard` CLI in `sdk/ts`. The compiler is strict on purpose: it accepts only YAML that every YAML version reads the same way (`on`, `0755` or `1e5` unquoted are refused with the fix, anchors and tags are refused, nothing is ever expanded), never adds defaults and keeps numbers exactly, so the same workflow in YAML, TypeScript or JSON registers as the same version. A JSON Schema generated from the Java model gives editors completion and inline errors, and `POST /workflows?dryRun=true` checks everything else (handlers, limits, cycles) without writing. Every example exists in all three notations, and CI proves that they compile to the same JSON and that the API stores them as the same version ([ADR-0011](docs/adr/0011-workflow-as-code.md), [docs/workflow-as-code.md](docs/workflow-as-code.md)).

In the dashboard, the Register page takes YAML as well as JSON, compiles it in the browser and marks every refusal on its line; *Check* runs the dry run and shows whether registering would create the workflow, make a new version or change nothing. The Workflows page shows, copies and downloads a stored version as JSON or YAML, with numbers kept exactly.

Try it: build the SDK (`cd sdk/ts && pnpm install && pnpm build`), then `FLOWYARD_TOKEN=... node sdk/ts/dist/cli/main.js register examples/yaml/fanout-thumbnails.flowyard.yaml`; registering `examples/fanout-thumbnails.json` afterwards reports the same version, unchanged.

![Register page: a fanout-thumbnails definition written as YAML in the editor, checked against the API: passed, registering would make version 2, with the stored form the API would keep shown as YAML with defaults filled in](docs/images/app/17-workflow-as-code.png)

### Triggers (M2)

A trigger starts a run without an operator calling the run endpoint: a cron schedule or a signed webhook, pointed at a workflow (the latest version or a pinned one) with static run `params`. Schedules are fired by the leader replica in the configured IANA time zone, with a missed-run policy (`SKIP`, `RUN_ONCE` by default, or `RUN_ALL` up to a catch-up limit) and a fixed rule for daylight-saving gaps and repeats. A webhook is called at `POST /hooks/{triggerId}` with its own HMAC-SHA256 secret instead of the operator token, so the sending system never holds a credential that can do everything; the secret is shown once, encrypted at rest and rotated with a 24-hour grace period. Every firing locks the trigger row and is backed by a unique key, so a schedule slot or a delivery starts at most one run, even across a leader handover or a retried request.

Try it: cron triggers work on the default stack. Webhooks are available only with a wrapping key for their secrets, the same on every API replica:

```sh
FLOWYARD_TRIGGERS_SECRET_KEY=$(openssl rand -base64 32) docker compose up -d --build --wait
```

Open *Triggers* in the dashboard, press *New trigger* and create a cron or a webhook trigger; [Sign a webhook request](docs/triggers.md#sign-a-webhook-request) shows how to call a webhook with `openssl` or Node.js.

![Triggers page: four triggers, three enabled and one paused, cron schedules in UTC, Europe/Istanbul and Europe/Berlin with their next fire times, a webhook trigger limited to 60 requests per minute, and the last firing of each with a link to the run it started](docs/images/app/14-triggers.png)

Cron syntax, missed runs, time zones, signing, secret rotation, limits and status codes: [docs/triggers.md](docs/triggers.md). Exactly-once firing, scheduling on the leader and the webhook security model: [ADR-0008](docs/adr/0008-triggers.md).

### Dynamic fan-out and fan-in (M3)

A task entry with a `fanOut` block is a template: when its source task succeeds, the engine creates one child per item of the list at `fanOut.path` in the source's output, keyed `resize[0]`, `resize[1]`, ..., and every task that lists the fan-out key in `dependsOn` becomes a join that waits for all of them and receives their outputs in index order. The children are created in the source's success transaction, so the graph grows exactly once and never half way; the dashboard adds them live, inline up to 8 children and as a group with counts and an expandable dot matrix beyond that. Limits are checked statically at registration (`maxItems`, at most 1,000 by default), so a definition can never grow a run past its row and edge bounds.

Try it: register [`examples/fanout-thumbnails.json`](examples/fanout-thumbnails.json) (six items) and start a run of `fanout-thumbnails`, as in the [Quick start](#quick-start); [`fanout-wide-200.json`](examples/fanout-wide-200.json) shows the group node and [`fanout-flaky.json`](examples/fanout-flaky.json) a dead child, the blocked join and the requeue path.

![A 200-child fan-out in progress: the source has succeeded, the group node shows its children as a dot matrix coloured by state, the join waits with 36 of 200 in, and the inspector shows one child with its index, template and rendered input](docs/images/app/12-fan-out.png)

Syntax: [Fan-out and fan-in](docs/workflow-definition.md#fan-out-and-fan-in). Design, locking and the interleavings checked: [ADR-0006](docs/adr/0006-dynamic-fan-out.md).

### Run replay (M4)

Every run records each change of its state, of its tasks' states and each fan-out expansion, written in the same transaction as the change into a logged append-only inbox, with no extra lock, commit or round trip on the hot path. A leader-only sequencer numbers finished transactions in a causal order that depends only on the committed data: the changes of one task appear exactly in order, a transaction is never split, and every change comes after the changes it depended on; two unrelated changes promise nothing about which committed first, and the scrubber says so. The dashboard replays a run on its graph one transaction at a time, also while it is still running, with play, speed, keyboard stepping and a deep link to every position. From any task of a run that has come to rest, *Re-run from here* starts a new run of the same workflow version that copies the outputs of every task that succeeded outside the chosen task's descendants, re-runs the chosen task and everything after it, and runs again what failed; the request is idempotent with an `Idempotency-Key`.

Try it: start a run of [`examples/fanout-flaky.json`](examples/fanout-flaky.json) as in the [Quick start](#quick-start), open it, press *Replay* next to *Live* and step through it with the arrow keys. When the run has finished, select a task and press *Re-run from here* to see which tasks are copied, re-run, run again or dropped before creating the new run.

![Replay of a failed thumbnails run at change 5 of 10: resize[1] has failed attempt 1 and is ready for attempt 2 while its siblings run, the readout shows the failed attempt with its error, the task drawer shows resize[1] as of that change, and the scrubber marks failed attempts](docs/images/app/15-replay.png)

The scrubber, keys, deep links, retention, the re-run plan, idempotency, settings, metrics and troubleshooting: [docs/replay.md](docs/replay.md). Recording, the ordering proof, the sequencer and the re-run contract: [ADR-0009](docs/adr/0009-run-replay.md).

### Fair scheduling (M5)

Every run has a tenant (by default its workflow name) and a priority from 0 to 9. When a worker has free slots, it gives them to the tenants that have work waiting by weight, one at a time to the tenant with the lowest running count divided by its weight, so a run that makes 20,000 tasks ready at once no longer keeps a 50-task run of another tenant waiting behind it. Every claim computes this from the task rows alone, in the same single `SKIP LOCKED` statement, without a dispatcher, a shared counter or a dependency on the leader, and it never comes back empty while unlocked tasks are available. Priority orders work only inside a tenant, so setting every task to 9 gains nothing over other tenants. Tenant and priority are set on the start request, a trigger or the workflow definition's `scheduling` block; weights are set per tenant (1 to 100). There is no preemption: a tenant above its share loses slots as its tasks finish. `flowyard.worker.claim-policy=fifo` returns to the previous claim. The dashboard's *Scheduling* page shows running slots per tenant against each tenant's fair share, with weights editable in place, and Grafana has a *Tenants* row.

Try it: start two workflows with different names, one with a large fan-out such as [`examples/fanout-wide-200.json`](examples/fanout-wide-200.json) and one small, then open *Scheduling* in the dashboard and raise one tenant's weight.

![Scheduling page: five tenants with weights 3, 2, 1, 1 and 1 share 8 worker slots, the stacked chart shows running tasks per tenant over 15 minutes with the selected tenant's fair share as a dashed line, and the table shows running, available and oldest wait per tenant with a bar of actual against fair share](docs/images/app/16-scheduling.png)

Tenants, priority, the fair share, configuration, endpoints, metrics, the Scheduling page and limits: [docs/scheduling.md](docs/scheduling.md). The claim statement, its bounds and the tests: [ADR-0010](docs/adr/0010-fair-scheduling.md).

### Highly available control plane (M6)

The API can run as several replicas. Exactly one, the holder of a PostgreSQL session advisory lock, runs the lease reaper, the safety sweep, the outbox cleanup and the database gauges; every replica serves REST and event streams behind the dashboard's proxy, without sticky sessions. Leadership is an optimisation, not a safety argument: the reaper and the sweep stay correct when two replicas overlap, so a handover only delays work, and the dashboard shows the leader and every handover.

Try it:

```sh
docker compose -f docker-compose.yml -f compose.ha.yml up -d --build --wait
bash scripts/failover-demo.sh
```

The demo starts a run, kills a worker that holds a task and then the leader replica, prints how long the other replica took to take over and waits until its reaper has reclaimed the task and the run has succeeded. With the override the API is reached through the proxy at http://127.0.0.1:3000/api.

![Internals page with the control-plane card: epoch 7, the leader since 12:49:48, two replicas listed as leader and standby, and the last handover between them with the 0.4 s gap the dashboard saw](docs/images/app/13-control-plane.png)

Setup and rules for several replicas: [Several API replicas](docs/deployment.md#several-api-replicas), [`GET /cluster`](docs/api.md#cluster). Election, timing, split brain and measured handovers: [ADR-0007](docs/adr/0007-highly-available-control-plane.md).

### Chaos actions (M7)

The dashboard can break the system on purpose: kill a worker in the middle of a task, or stall the database for 1 to 15 s, then follow the recovery on a timeline (last heartbeat, kill, lease expiry, reclaim, new claim, run finished) with the measured times. A kill is a single-use command the worker polls for and carries out by halting itself, the same as `kill -9`; no Docker socket is involved.

Chaos is **off by default** because these actions are destructive by design: with it off every `/chaos/` route is `404` and the controls are hidden. It is a demo and test feature and must never be enabled in production. When on, it still needs the operator token and accepts at most one action per 2 s across all replicas. Try it with two workers:

```sh
FLOWYARD_CHAOS_ENABLED=true docker compose up -d --build --wait --scale worker=2
```

Start a run of `examples/etl-15.json`, open it in the dashboard, pick the busy worker in the *Chaos* panel and press *Kill worker*.

![Chaos timeline of a run whose worker was killed: last heartbeat, worker killed, lease ran out, reaper reclaimed the task, restarted worker claimed it, run succeeded, with the time to detect the dead worker, to the new claim and until the run finished](docs/images/app/10-chaos-timeline.png)

Actions, settings and abuse resistance: [docs/chaos.md](docs/chaos.md).

### Polyglot worker (M8)

Workers can be written in any language that speaks HTTP and JSON. The API serves a small worker API on its own port, with its own credentials and its own database pool, and runs the Java worker's own claim and outcome code for every call: the same fair claim, the same completion transaction, the same retry policy. The server decides everything that protects state (lease length, heartbeat interval, attempt timeout, retries, the release bound, output checks), every task call is fenced by its lease token and bound to the worker that claimed it, and a remote worker holds no database credentials. `worker-go/` is a worker written in Go with no third-party dependency; it runs `echo`, `sleep`, `fail.randomly` and `collect` with the Java behaviour, pinned by handler vectors both languages run. A conformance suite runs crash, pause, duplicate-completion, cancellation, retry, fan-out, timeout, shutdown and lost-reply scenarios against Go-only and mixed fleets.

Log, `fail` and `complete` calls can be repeated after a lost answer. When a completion makes other tasks ready, the worker normally asks for them at once, so a step of a chain takes about 7 ms instead of 207 ms. The *Workers* page lists remote and Java workers together.

![Workers page of a mixed fleet: six live workers, three Java and three Go, and one lost Java worker; a bar shows 29 slots busy, 19 free and 8 gone with the lost worker, the list shows state, busy slots, uptime and last contact per worker, and the Handlers card warns that the Go workers lack http.call](docs/images/app/18-workers.png)

Try it:

```sh
bash scripts/polyglot.sh --scale worker=0
```

Protocol, credentials, TLS, mixed fleets and how to write a worker in another language: [docs/polyglot-worker.md](docs/polyglot-worker.md), [ADR-0012](docs/adr/0012-polyglot-worker.md).

### Claim plan view (M9)

The *Internals* page runs the worker's claim query under `EXPLAIN (ANALYZE, BUFFERS)` and shows the plan, its timings and buffer counts, and whether the claim uses the partial index over `READY` tasks, so it touches only claimable rows however much history the table holds. The capture runs inside a transaction that is always rolled back: nothing stays claimed or locked. The same data is served by `GET /internals/claim-plan`.

![Internals page: the claim uses the partial index ix_task_instance_ready with 1,000 tasks ready, 0.06 ms to find the next task, and the plan tree with rows, times and buffers next to the claim query](docs/images/app/11-claim-plan.png)

Response and safeguards: [Internals](docs/api.md#internals-get-internalsclaim-plan).

## Tech stack

| Component | Path | Stack |
|---|---|---|
| api | [`api`](api) | Java 21, Spring Boot 3.5 (virtual threads), JDBC, Flyway migrations; REST API, safety sweep, lease reaper |
| worker | [`worker`](worker) | Java 21, Spring Boot 3.5; claim loop, heartbeats, handler registry, built-in handlers |
| common | [`common`](common) | Execution SQL, retry policy, backoff, lease reaper, dead-letter requeue, workflow validation |
| database | [`docker-compose.yml`](docker-compose.yml) | PostgreSQL 16, the only stateful dependency |
| web | [`web`](web) | React 19, TypeScript 6, Vite 8, React Flow (`@xyflow/react`) with dagre layout, TanStack Query, React Router; Vitest and ESLint |
| tests | | JUnit 5, Testcontainers (PostgreSQL and real worker containers) |
| build and CI | [`build.gradle.kts`](build.gradle.kts), [`.github/workflows`](.github/workflows) | Gradle multi-module build, pnpm, Docker Compose, GitHub Actions |

## Quick start

**Requirements:** Docker with Docker Compose. For building outside containers: JDK 21, and Node.js 22.12 or later with pnpm for the dashboard.

Every API route needs the operator token, read from `FLOWYARD_API_TOKEN`. Compose falls back to a documented development default that the API accepts with a loud warning; set your own before anyone else can reach the stack (the default and the other secrets are listed in [docs/deployment.md](docs/deployment.md#secrets-to-change)):

```sh
git clone https://github.com/ayberkaarda/Flowyard.git
cd Flowyard
export FLOWYARD_API_TOKEN="$(openssl rand -base64 32)"   # at least 24 characters
docker compose up --build
```

This starts PostgreSQL, the API on http://localhost:8080, one worker and the dashboard on http://localhost:3000, where you sign in with the same token. Both ports are bound to `127.0.0.1`. `scripts/smoke.sh` checks a running stack (API health `UP`, `401` without the token, `200` with it, dashboard `200`).

Register the 15-task example workflow, start a run and follow it:

```sh
AUTH="Authorization: Bearer $FLOWYARD_API_TOKEN"

# Register (201 for a new version, 200 if the definition is unchanged)
curl -s -X POST http://localhost:8080/workflows -H "$AUTH" \
  -H 'Content-Type: application/json' --data @examples/etl-15.json

# Start a run of the latest version; the body is optional
curl -s -X POST http://localhost:8080/workflows/etl-nightly/runs -H "$AUTH" \
  -H 'Content-Type: application/json' -d '{"params": {}}'

# Run state, task counts, tasks and edges (use the id returned above)
curl -s -H "$AUTH" http://localhost:8080/runs/<run-id>

# Recent runs, and the dead-letter queue
curl -s -H "$AUTH" 'http://localhost:8080/runs?page=0&size=20'
curl -s -H "$AUTH" 'http://localhost:8080/dlq?page=0&size=20'

# Requeue a dead-lettered task
curl -s -X POST -H "$AUTH" http://localhost:8080/dlq/<task-id>/requeue

# Cancel a run that has not finished (409 if it already has)
curl -s -X POST -H "$AUTH" http://localhost:8080/runs/<run-id>/cancel
```

Follow the event stream of one run. A client that can send headers may use the token directly; the browser uses a single-use ticket, valid for 30 s:

```sh
# With the token
curl -N -H "$AUTH" "http://localhost:8080/events?runId=<run-id>"

# With a ticket, as the dashboard does
TICKET=$(curl -s -X POST -H "$AUTH" http://localhost:8080/events/tickets | sed 's/.*"ticket":"\([^"]*\)".*/\1/')
curl -N "http://localhost:8080/events?ticket=$TICKET&runId=<run-id>"
```

The example uses `fail.randomly`, so some runs retry and a few may dead-letter a task. To see crash recovery, run more workers (`docker compose up --scale worker=3`) and `docker kill` one of them while a run is in progress. Every endpoint and event is listed in [docs/api.md](docs/api.md). Fan-out examples, chaos actions, the claim plan view and the two-replica setup are described under [Modules](#modules).

## Observability

The `observability` compose profile adds an OpenTelemetry collector, Tempo, Prometheus and Grafana with a provisioned dashboard:

```sh
docker compose --profile observability up -d
docker compose --profile observability up -d --scale worker=3   # several workers
```

Grafana is on http://localhost:3001 (anonymous viewer, the *Flowyard* dashboard is the home page; admin login `admin` / `GRAFANA_ADMIN_PASSWORD`) and Prometheus on http://localhost:9090, both bound to `127.0.0.1`. Without the profile none of these containers exist and tracing is off; the metrics are always served.

- **Metrics.** The API and every worker serve `/actuator/prometheus` on a separate management port (API `9464`, worker `9465`) that has no authentication and is therefore never published on the host; only Prometheus on the compose network reaches it. The golden metrics: queue depth (`flowyard_tasks{state}`, `flowyard_runs{state}`, `flowyard_dead_letters`), claim latency (`flowyard_claim_duration_seconds`), queue wait (`flowyard_task_queue_wait_seconds`), task duration by handler and outcome (`flowyard_task_duration_seconds`), throughput (`flowyard_claimed_tasks_total`), retries and reclaims (`flowyard_retries_scheduled_total{kind}`, `flowyard_reaper_reclaimed_total`), heartbeats (`flowyard_heartbeats_total{result}`) and busy slots (`flowyard_worker_slots_busy`).
- **Traces.** One trace per run-creation request: the HTTP span, the `run create` transaction, and under it one `task <key>` span per attempt on the workers, with the claim and completion statements as children. Search them in Grafana under Explore, data source *Tempo*.

<img src="docs/images/app/grafana.png" alt="Flowyard Grafana dashboard under load: stat panels for running tasks, ready backlog, dead letters, retries per second, claim latency p99 and active workers; queue depth by state and throughput graphs; task duration by handler, claim latency and queue wait; heartbeats, retries and reclaims, busy slots per worker; the live event rate, tasks and runs by state, and a table of recent traces" width="900">

Every metric, the example PromQL queries, the trace layout and the tracing switches are in [docs/observability.md](docs/observability.md).

## Benchmarks

`scripts/bench.sh` starts PostgreSQL, the API and the workers as a separate compose project and measures from database timestamps. `echo` does no work, so the numbers show what it costs to coordinate a task. Measured on 14 December 2026 on one desktop machine (Docker Desktop on Windows, 8 slots per worker, one PostgreSQL 16 container). The figures are medians of three runs, or five for the warm workers; the recovery was measured once.

**Long runs.** Once the workers are busy, the number of tasks per second shows what the engine can do.

| 8,000 tasks in one run | 1 worker | 8 workers |
|---|---:|---:|
| Product defaults, workers just started | 464 | 975 |
| Warm workers that poll every 200 ms | 764 | 1,331 |

With 100,000 tasks waiting, 8 warm workers reach 1,721 tasks/s.

**Short bursts.** 2,000 tasks that arrive while the workers are idle take 2 to 5 s. Up to 1.8 s of that is the wait for the first poll, so these figures differ a lot from run to run.

| Workers | Slots | Tasks/s | Tasks/s, 16 runs | Claim latency p50 / p99 (ms) |
|---:|---:|---:|---:|---:|
| 1 | 8 | 465 | 497 | 200 / 201 |
| 2 | 16 | 631 | 592 | 169 / 200 |
| 4 | 32 | 800 | 605 | 168 / 200 |
| 8 | 64 | 706 | 583 | 8 / 188 |
| 16 | 128 | 718 | 545 | 12 / 164 |

**Recovery.** A worker is killed during a 15 s task, with a 30 s lease, a 10 s heartbeat and a 5 s reaper interval. Its lease ends 26.6 s after the kill, another worker has the task after 28.0 s, and the run succeeds after 43.0 s.

Throughput does not grow in step with the workers. Every task commits four or five times, and on one host PostgreSQL's write-ahead log and the processor set the limit. Tasks that do real work stay below it. Compared with an older measurement, eight workers are about 45 % faster and one worker is about 20 % slower; that comparison and the earlier versions are in [docs/benchmarks.md](docs/benchmarks.md).

```sh
bash scripts/bench.sh                                   # full run: 1, 2, 4, 8 and 16 workers, plus recovery
bash scripts/bench.sh --workers "1 2" --tasks 200 --no-recovery   # quick check
```

The machine, every setting, the method, the before-and-after numbers and the caveats are in [docs/benchmarks.md](docs/benchmarks.md).

## Running tests

```sh
./gradlew build                     # all modules, unit and integration tests, plus containerTest
./gradlew build -x containerTest    # skip the slower tests that start worker containers
./gradlew :api:containerTest        # only the container tests (the kill-worker test)

cd web
pnpm install
pnpm lint && pnpm test && pnpm build
pnpm exec playwright install chromium   # once
pnpm e2e                                # browser end-to-end tests against a running stack
```

Integration tests start PostgreSQL with Testcontainers, so Docker must be running. Tests tagged `container` run real worker boot jars in `eclipse-temurin:21-jre` containers; they live in the separate `containerTest` task, which `check` and `build` include. The end-to-end tests run headless Chromium against http://localhost:3000 (`E2E_BASE_URL`) and sign in with `FLOWYARD_API_TOKEN`.

## CI

One workflow, `ci`, runs on pull requests and on pushes to `main`, with a read-only token:

- **backend:** JDK 21 and `./gradlew build`, including the container tests.
- **web:** pnpm and Node 22, the SDK installed and built first (the dashboard links it), then `pnpm install --frozen-lockfile`, lint, tests and build.
- **sdk:** on Node 22.18.0 and 24, the SDK's lint, type check, tests and build, then the example twins: type-checked, compiled from a clean checkout and compared with the committed JSON.
- **smoke:** after those, `docker compose up --wait` brings up the whole stack, `scripts/smoke.sh` checks it and the SDK's contract tests register every example twin against it; then the `polyglot` profile runs the fan-out examples on Go workers only and on a mixed fleet.
- **e2e:** after smoke, the stack is started again and the Playwright tests run headless Chromium against it: a run to success with live updates and latency measurement, a rejected cycle, and a cancelled run.
- **worker-go:** the Go worker: `gofmt`, `go vet`, race tests, `govulncheck`, a module graph without third-party modules, a static build.
- **conformance:** the protocol conformance scenarios with Go-only and mixed fleets (Java-only in the nightly `conformance-nightly` workflow).
- **bench-smoke:** on pushes to `main`, a tiny `scripts/bench.sh` run (1 and 2 workers, 200 tasks) proves the benchmark still works; runner numbers are not comparable.

A pull request is merged only when CI is green.

## Security notes

Flowyard is pre-release. It is safe to run on your own machine and is hardened for more, but it has a single operator and no user accounts:

- **Token authentication, fail closed.** Every route except the health checks needs `Authorization: Bearer <token>`, compared in constant time. The API refuses to start without a token or with one shorter than 24 characters, and logs a loud warning while the compose default is in use. The event stream accepts a single-use ticket instead, so the token never travels in a URL ([Authentication](docs/api.md#authentication)).
- **Small network surface.** Compose binds the API and the dashboard to `127.0.0.1`; PostgreSQL and the unauthenticated metrics ports are not published at all, and the observability profile binds Grafana and Prometheus to `127.0.0.1` too. To serve other machines, put a TLS reverse proxy in front ([Network exposure](docs/deployment.md#network-exposure)).
- **Least-privilege database roles.** Migrations run as a schema owner, the API and the worker as a role that can only read and write rows; neither is a superuser ([Database roles](docs/deployment.md#database-roles)).
- **`http.call` destination policy.** Loopback, private, link-local (including cloud metadata), CGNAT and other non-public addresses, and IPv6 forms that embed them, are refused. The check runs on the addresses the connection is opened to, every redirect hop is checked again, `https` to `http` redirects are refused and credentials headers are dropped when a redirect leaves the origin. Internal targets are opted in on the worker with `FLOWYARD_WORKER_HTTP_ALLOW_HOSTS` and `FLOWYARD_WORKER_HTTP_ALLOW_CIDRS` ([http.call destinations](docs/workflow-definition.md#httpcall-destinations-and-redirects)).
- **Limits.** Request bodies are capped before parsing, definitions are validated strictly (unknown fields rejected, limits on tasks, dependencies, edges and input size), `http.call` responses and timeouts are capped, the event stream bounds tickets, subscribers and per-client queues, and unexpected errors return a generic `500` without internals.

A security review of the whole stack was carried out and its findings were fixed. Whoever holds the token can do everything the API offers; there are no roles or per-user permissions yet.

## Project status

| Phase | Scope | Status |
|---|---|---|
| P0 | Skeleton: Gradle modules, Vite web app, Compose with PostgreSQL, Flyway, CI | Done |
| P1 | Definitions and runs: validation with named cycles, versioned definitions, run creation | Done |
| P2 | Claiming and execution: single-statement SKIP LOCKED claim, handler registry, fenced completion, child promotion under a run-row lock, 1,000 tasks x 8 workers exactly-once test | Done |
| P3 | Leases, retries, DLQ: heartbeat renewal with deadline-based loss detection, lease reaper, full-jitter backoff, dead-letter queue with requeue, kill-worker container test | Done |
| P4 | Live event stream (`LISTEN/NOTIFY` to SSE with tickets) and the dashboard: DAG graph, runs, task inspector, workflows, dead-letter page, browser end-to-end tests; plus operator-token authentication, run cancellation, the `http.call` destination policy and restricted database roles | Done |
| P5 | Observability and performance: Prometheus metrics on a management port, OpenTelemetry traces from request to every task, Grafana dashboard, throughput and recovery benchmark, task completion without the run lock (ADR-0004) | Done |
| Outbox | Event outbox instead of `pg_notify` in worker transactions, lifting the `NOTIFY` throughput ceiling (ADR-0005) | Done |

Optional modules ([Modules](#modules)):

| Module | Scope | Status |
|---|---|---|
| M2 | Triggers: cron schedules with a missed-run policy and signed webhooks that start runs, at most one run per schedule slot or delivery (ADR-0008, [docs/triggers.md](docs/triggers.md)) | Done |
| M3 | Dynamic fan-out/fan-in: children created from a task's output in its success transaction, joins with fan-in data, live graph growth (ADR-0006) | Done |
| M4 | Run replay: a per-run history in causal order, a scrubber that replays live and finished runs, and an idempotent re-run from any task that reuses upstream outputs (ADR-0009, [docs/replay.md](docs/replay.md)) | Done |
| M5 | Fair scheduling: per-tenant weighted fair share of worker slots, priority within a tenant, a Scheduling page and a fairness chart (ADR-0010, [docs/scheduling.md](docs/scheduling.md)) | Done |
| M6 | Highly available control plane: several API replicas, leader election through a PostgreSQL advisory lock, shared stream tickets, failover demo (ADR-0007) | Done |
| M7 | Chaos actions: kill a worker or stall the database from the dashboard, recovery timeline ([docs/chaos.md](docs/chaos.md)) | Done |
| M9 | Claim plan view: `EXPLAIN ANALYZE` of the claim query on the Internals page | Done |
| M1 | Workflow-as-code: a strict YAML profile and a TypeScript builder compiled to the JSON definition, a JSON Schema generated from the Java model, a `flowyard` CLI, a dry run, and YAML with Check on the dashboard's Register and Workflows pages (ADR-0011, [docs/workflow-as-code.md](docs/workflow-as-code.md)) | Done |
| M8 | Polyglot worker: an HTTP worker API on its own port with worker credentials, run on the Java worker's claim and outcome code; a Go worker with `echo`, `sleep`, `fail.randomly` and `collect`; shared handler vectors and a protocol conformance suite over Go-only and mixed fleets (ADR-0012, [docs/polyglot-worker.md](docs/polyglot-worker.md)) | Done |

### Known limitations

- **One operator token.** There are no user accounts, roles or per-user audit; whoever holds the token can do everything (see [Security notes](#security-notes)).
- **At-least-once, not exactly-once.** A worker that loses its lease, or whose run is cancelled, can still have caused side effects before it noticed; handlers must be idempotent, which is what idempotency keys are for.
- **Leader handover leaves a gap.** With several API replicas, reclaims of crashed workers' tasks wait while the leader changes: about a second when it dies, at most 7 s when it freezes. The election needs a direct connection or a session-mode pooler, and the HA override file needs Docker Compose 2.24 or later (`ports: !reset []`) ([Several API replicas](docs/deployment.md#several-api-replicas)).
- **Fan-out has no failure tolerance and no nesting.** A join runs only when every child succeeded; one dead child fails the run until it is requeued. A fan-out cannot be sourced from another fan-out, and a fan-out has no parent other than its source ([ADR-0006](docs/adr/0006-dynamic-fan-out.md)).
- **Chaos is demo-grade.** It is meant for a local stack: the API and the workers share one database role, so anyone with the application's database credentials could queue a halt without the token or the rate limit. Keep it off outside demos ([Abuse resistance](docs/chaos.md#abuse-resistance)).
- **Throughput is bounded by commits.** Each task commits four or five times synchronously, so on the benchmark host long runs end between about 450 and 1,300 tasks/s, depending on the number of workers and their settings ([docs/benchmarks.md](docs/benchmarks.md)).
- **Claiming polls.** Workers poll the database with an adaptive interval (200 ms, backing off to 2 s when idle), so a task that becomes ready while all workers are idle waits up to one poll interval. The Go worker skips that wait for tasks that its own completion made ready; the Java worker does not.
- **No event replay.** A client that reconnects to the event stream reloads the run instead of resuming from `Last-Event-ID`.
- **Handlers are compiled into the worker.** There is no code upload, by design.

## Project structure

```text
Flowyard/
├── api/                   Control plane: REST API, authentication, event stream, safety sweep, lease reaper, Flyway migrations
├── worker/                Worker: claim loop, heartbeats, task runner, handler registry, built-in handlers
├── worker-go/             Go worker speaking the worker API: claim loop, supervisor, four handlers, metrics
├── conformance/           Protocol conformance scenarios and the handler vectors shared by the Java and Go workers
├── common/                Shared execution SQL, retry policy, backoff, lease reaper, dead letters, cancellation, workflow validation
├── web/                   React dashboard (Vite, React Flow) and Playwright end-to-end tests
├── examples/              Example workflow definitions as JSON, with YAML (yaml/) and TypeScript (ts/) twins
├── sdk/ts/                TypeScript SDK and flowyard CLI: YAML profile, builder, exact JSON model
├── schema/                JSON Schema of a definition (generated), the worker API's OpenAPI document, the conformance corpora
├── scripts/               smoke.sh for a running stack, bench.sh benchmark, failover-demo.sh, database role setup
├── observability/         OTel collector, Prometheus, Tempo and Grafana configuration and dashboard
├── docs/                  API, deployment, execution model, definition format, observability, benchmarks, chaos, ADRs, screenshots
├── .github/workflows/     CI: backend, web, SDK, compose smoke and contract tests, end-to-end tests, benchmark smoke run
├── docker-compose.yml     PostgreSQL, api, worker and web, plus the observability profile
├── compose.ha.yml         Override for two API replicas and two workers
└── build.gradle.kts       Gradle multi-module build
```

## Documentation

| Document | Contents |
|---|---|
| [docs/api.md](docs/api.md) | HTTP API: authentication and tickets, REST endpoints, run cancellation, the event stream and its events |
| [docs/deployment.md](docs/deployment.md) | Docker Compose deployment: secrets to change, network exposure, database access and roles, restarts |
| [docs/workflow-definition.md](docs/workflow-definition.md) | Definition format, built-in handlers, `http.call` destinations and redirects, validation and error codes, limits, versioning, endpoints, run creation |
| [docs/execution-model.md](docs/execution-model.md) | Claim, heartbeats, attempt timeout, fencing, completion and promotion, retry policy, lease reaper, dead-letter queue, cancel, safety sweep, shutdown, settings, tests |
| [docs/observability.md](docs/observability.md) | The `observability` profile, management ports, every metric, example PromQL queries, trace layout, switching tracing on and off |
| [docs/benchmarks.md](docs/benchmarks.md) | Throughput, claim latency and recovery numbers, before and after ADR-0004, method, why throughput does not grow with workers, caveats |
| [docs/adr/](docs/adr/) | Architecture decision records: [0001](docs/adr/0001-postgres-skip-locked-queue.md) PostgreSQL SKIP LOCKED as the task queue, [0002](docs/adr/0002-lease-fencing-tokens.md) leases, heartbeats and fencing tokens, [0003](docs/adr/0003-sse-over-websockets.md) Server-Sent Events for the live dashboard, [0004](docs/adr/0004-completion-without-run-lock.md) task completion without the run lock, [0005](docs/adr/0005-event-delivery-without-per-row-notify.md) event delivery without per-row `NOTIFY`, [0006](docs/adr/0006-dynamic-fan-out.md) dynamic fan-out and fan-in, [0007](docs/adr/0007-highly-available-control-plane.md) highly available control plane, [0008](docs/adr/0008-triggers.md) cron and webhook triggers, [0009](docs/adr/0009-run-replay.md) run replay and re-run from a node, [0010](docs/adr/0010-fair-scheduling.md) fair scheduling between tenants, [0011](docs/adr/0011-workflow-as-code.md) workflow-as-code, [0012](docs/adr/0012-polyglot-worker.md) polyglot worker |
| [docs/chaos.md](docs/chaos.md) | Chaos actions: turning them on, worker kill and database stall, events and timeline, abuse resistance, settings, tests |
| [docs/triggers.md](docs/triggers.md) | Cron and webhook triggers: cron syntax, missed-run policies, time zones and daylight saving, webhook mappings and signing, secret and wrapping-key rotation, limits, status codes |
| [docs/replay.md](docs/replay.md) | Run replay and re-run from a node: what is recorded, what the order means, live and at-rest runs, the scrubber, keys and deep links, retention and truncation, the re-run plan, idempotency, limits, settings, metrics, troubleshooting |
| [docs/workflow-as-code.md](docs/workflow-as-code.md) | Workflow-as-code: the YAML profile and what it refuses, the TypeScript builder, the `flowyard` CLI and its exit codes, editor support, registering from CI |
| [docs/polyglot-worker.md](docs/polyglot-worker.md) | Polyglot worker: the worker API and its protocol, worker credentials and rotation, TLS and network placement, mixed fleets and the handler set, writing a worker in another language, the conformance suite, the Go worker's settings |
| [docs/scheduling.md](docs/scheduling.md) | Fair scheduling: tenants, priority and weights, how the fair share works, priority within a tenant, settings and the `fifo` policy, endpoints, metrics and the Tenants Grafana row, the Scheduling page, limits |

## Contributing

This is a personal portfolio project and is not open for outside contributions at the moment; issues and suggestions are welcome. The workflow is one branch per change, small focused commits, and green CI before merge.

## License

Released under the [MIT License](LICENSE).
