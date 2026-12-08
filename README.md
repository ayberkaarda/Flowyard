<div align="center">

# Flowyard

**A fault-tolerant workflow engine that runs DAGs of dependent tasks across a pool of workers, with PostgreSQL as its only infrastructure: kill a worker mid-run and the engine notices the missed heartbeat, reclaims the task and finishes the workflow.**

English | [Türkçe](README.tr.md)

[![CI](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml/badge.svg)](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

<img src="docs/images/app/01-run-live.png" alt="Flowyard dashboard showing a live run of the 15-task etl-nightly workflow: the DAG laid out left to right with 8 tasks succeeded, join-orders-customers running and the rest pending, a task panel with the remaining lease time and idempotency key, and a live log following the running attempt" width="900">

</div>

> **Pre-release.** Phases 0 to 4 are done: versioned workflow definitions with cycle detection, runs, the SKIP LOCKED claim loop, fenced completion and child promotion, heartbeated leases, the lease reaper, retries with full-jitter backoff, the dead-letter queue with requeue, the live event stream and the React dashboard, plus operator-token authentication and run cancellation, all covered by integration, container and browser end-to-end tests. Next is Phase 5: observability (OpenTelemetry, a Grafana dashboard) and benchmarks. See [Project status](#project-status).

**Worth a look:**

- **PostgreSQL is the queue.** No Redis, no broker: a worker claims up to `concurrency` ready tasks in one `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT n)` statement, so enqueue, state changes and child promotion share one transaction and there is no dual write. A test runs 1,000 independent tasks on 8 workers and checks that every task executed exactly once ([ADR-0001](docs/adr/0001-postgres-skip-locked-queue.md), [Claim](docs/execution-model.md#claim)).
- **Fencing tokens on every write.** Each claim issues a fresh `lease_token`; heartbeats, completions, failures and even task log lines are written `WHERE id = ? AND lease_token = ?`, so a worker that lost its lease can never overwrite the outcome of the current holder or append to the next attempt's log ([ADR-0002](docs/adr/0002-lease-fencing-tokens.md), [Fencing](docs/execution-model.md#fencing)).
- **Lease loss is judged on the worker's own clock.** Heartbeats renew the lease; if no renewal succeeded for `lease - heartbeat interval`, the worker gives the task up before the lease can expire, so a hung database connection cannot leave a zombie handler running next to its replacement ([Heartbeats](docs/execution-model.md#heartbeats)).
- **Child promotion under a run-row lock.** Every completion locks the run row first, so two parents finishing at the same moment cannot both miss their shared child. A bounded safety sweep re-applies the same idempotent rules for anything a crashed worker left half done ([Completion and promotion](docs/execution-model.md#completion-and-promotion), [Safety sweep](docs/execution-model.md#safety-sweep)).
- **A real kill test.** `KillWorkerContainerIT` runs two worker processes in containers, sends `SIGKILL` to the one running a long task and asserts that the other one takes it over within lease + reaper interval and that the run succeeds. With the test's short lease the task is reclaimed about 3.3 s after the kill ([Tests](docs/execution-model.md#tests)).
- **Cycle errors that name the cycle.** Definitions are validated with Kahn's algorithm, and the tasks it cannot order are searched for the actual loops, so the `400` says `dependency cycle: a -> b -> c -> a` instead of just "invalid" ([Validation](docs/workflow-definition.md#validation)).
- **Live updates straight from the database.** Triggers write every state change, lease renewal and log line into an event outbox table in the same transaction; the API reads the committed rows every 20 ms, so the stream never shows a change that rolled back, and changes that depend on each other arrive in commit order. The API fans them out over Server-Sent Events, and the browser opens the stream with a single-use ticket that expires after 30 s, so the operator token never appears in a URL. The browser end-to-end test measures delivery from the database timestamp to arrival in the page and asserts a 95th percentile below 300 ms; recent CI runs measured a median of 4 to 6 ms and a 95th percentile of 13 to 35 ms ([Event stream](docs/api.md#event-stream-get-events), [ADR-0003](docs/adr/0003-sse-over-websockets.md)).
- **Locked down by default.** Every route needs the operator token and the API refuses to start without one. `http.call` refuses loopback, private, link-local and other internal destinations unless allowed, and checks the address the host name actually resolved to, the one the connection is opened to, so DNS rebinding cannot slip past it; every redirect hop is checked again. The API and the worker connect to PostgreSQL as a non-superuser role that can only read and write rows ([Authentication](docs/api.md#authentication), [http.call destinations](docs/workflow-definition.md#httpcall-destinations-and-redirects), [Database roles](docs/deployment.md#database-roles)).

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

The event stream in this diagram is in place; the OpenTelemetry pipeline is the target design and arrives in Phase 5.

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

The example uses `fail.randomly`, so some runs retry and a few may dead-letter a task. To see crash recovery, run more workers (`docker compose up --scale worker=3`) and `docker kill` one of them while a run is in progress. Every endpoint and event is listed in [docs/api.md](docs/api.md).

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
- **web:** pnpm and Node 22, `pnpm install --frozen-lockfile`, then lint, tests and build.
- **smoke:** after both, `docker compose up --wait` brings up the whole stack and `scripts/smoke.sh` checks it.
- **e2e:** after smoke, the stack is started again and the Playwright tests run headless Chromium against it: a run to success with live updates and latency measurement, a rejected cycle, and a cancelled run.

A pull request is merged only when CI is green.

## Security notes

Flowyard is pre-release. It is safe to run on your own machine and is hardened for more, but it has a single operator and no user accounts:

- **Token authentication, fail closed.** Every route except the health checks needs `Authorization: Bearer <token>`, compared in constant time. The API refuses to start without a token or with one shorter than 24 characters, and logs a loud warning while the compose default is in use. The event stream accepts a single-use ticket instead, so the token never travels in a URL ([Authentication](docs/api.md#authentication)).
- **Small network surface.** Compose binds the API and the dashboard to `127.0.0.1`; PostgreSQL and the worker's actuator are not published at all. To serve other machines, put a TLS reverse proxy in front ([Network exposure](docs/deployment.md#network-exposure)).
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
| P5 | Observability and hardening: OpenTelemetry traces and metrics, Grafana dashboard, benchmarks | Next |

Optional modules may follow P5, among them a highly available scheduler with leader election; they are not scheduled yet.

### Known limitations

- **One operator token.** There are no user accounts, roles or per-user audit; whoever holds the token can do everything (see [Security notes](#security-notes)).
- **At-least-once, not exactly-once.** A worker that loses its lease, or whose run is cancelled, can still have caused side effects before it noticed; handlers must be idempotent, which is what idempotency keys are for.
- **One API instance.** The event hub, the stream tickets, the lease reaper and the safety sweep live in a single API process. A second instance would run the reaper and the sweep again (safe, since every change is fenced and re-checked, but redundant), and its event-stream ids and tickets are its own. There is no leader election; high availability is a possible optional module.
- **No metrics or tracing yet.** Logs are the only telemetry until Phase 5.
- **Throughput is bounded by one PostgreSQL instance.** Claiming polls the database with an adaptive interval; it has not been benchmarked yet (Phase 5).
- **No event replay.** A client that reconnects to the event stream reloads the run instead of resuming from `Last-Event-ID`.
- **Handlers are compiled into the worker.** There is no code upload, by design.

## Project structure

```text
Flowyard/
├── api/                   Control plane: REST API, authentication, event stream, safety sweep, lease reaper, Flyway migrations
├── worker/                Worker: claim loop, heartbeats, task runner, handler registry, built-in handlers
├── common/                Shared execution SQL, retry policy, backoff, lease reaper, dead letters, cancellation, workflow validation
├── web/                   React dashboard (Vite, React Flow) and Playwright end-to-end tests
├── examples/              Example workflow definitions (etl-15.json)
├── scripts/               smoke.sh for a running stack, database role setup
├── docs/                  API, deployment, execution model, definition format, ADRs, screenshots
├── .github/workflows/     CI: backend, web, compose smoke test, end-to-end tests
├── docker-compose.yml     PostgreSQL, api, worker and web
└── build.gradle.kts       Gradle multi-module build
```

## Documentation

| Document | Contents |
|---|---|
| [docs/api.md](docs/api.md) | HTTP API: authentication and tickets, REST endpoints, run cancellation, the event stream and its events |
| [docs/deployment.md](docs/deployment.md) | Docker Compose deployment: secrets to change, network exposure, database access and roles, restarts |
| [docs/workflow-definition.md](docs/workflow-definition.md) | Definition format, built-in handlers, `http.call` destinations and redirects, validation and error codes, limits, versioning, endpoints, run creation |
| [docs/execution-model.md](docs/execution-model.md) | Claim, heartbeats, attempt timeout, fencing, completion and promotion, retry policy, lease reaper, dead-letter queue, cancel, safety sweep, shutdown, settings, tests |
| [docs/adr/](docs/adr/) | Architecture decision records: [0001](docs/adr/0001-postgres-skip-locked-queue.md) PostgreSQL SKIP LOCKED as the task queue, [0002](docs/adr/0002-lease-fencing-tokens.md) leases, heartbeats and fencing tokens, [0003](docs/adr/0003-sse-over-websockets.md) Server-Sent Events for the live dashboard |

## Contributing

This is a personal portfolio project and is not open for outside contributions at the moment; issues and suggestions are welcome. The workflow is one branch per change, small focused commits, and green CI before merge.

## License

Released under the [MIT License](LICENSE).
