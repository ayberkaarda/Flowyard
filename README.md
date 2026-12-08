<div align="center">

# Flowyard

**A fault-tolerant workflow engine that runs DAGs of dependent tasks across a pool of workers, with PostgreSQL as its only infrastructure: kill a worker mid-run and the engine notices the missed heartbeat, reclaims the task and finishes the workflow.**

English | [Türkçe](README.tr.md)

[![CI](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml/badge.svg)](https://github.com/ayberkaarda/Flowyard/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

<img src="docs/images/design/01-run-detail.png" alt="Design mockup of the Flowyard run detail view: the workflow DAG with tasks coloured by state, a run header with task counts, and a live event and log panel" width="900">

</div>

> **Pre-release.** The engine core works end to end: versioned workflow definitions with cycle detection, runs, the SKIP LOCKED claim loop, fenced completion and child promotion, heartbeated leases, the lease reaper, retries with full-jitter backoff and the dead-letter queue with requeue, all through the REST API and covered by integration and container tests. The live event stream and the dashboard are being built now (Phase 4), so the images below are design mockups of that dashboard, not screenshots. See [Project status](#project-status).

**Worth a look:**

- **PostgreSQL is the queue.** No Redis, no broker: a worker claims up to `concurrency` ready tasks in one `UPDATE ... WHERE id IN (SELECT ... FOR UPDATE SKIP LOCKED LIMIT n)` statement, so enqueue, state changes and child promotion share one transaction and there is no dual write. A test runs 1,000 independent tasks on 8 workers and checks that every task executed exactly once ([ADR-0001](docs/adr/0001-postgres-skip-locked-queue.md), [Claim](docs/execution-model.md#claim)).
- **Fencing tokens on every write.** Each claim issues a fresh `lease_token`; heartbeats, completions, failures and even task log lines are written `WHERE id = ? AND lease_token = ?`, so a worker that lost its lease can never overwrite the outcome of the current holder or append to the next attempt's log ([ADR-0002](docs/adr/0002-lease-fencing-tokens.md), [Fencing](docs/execution-model.md#fencing)).
- **Lease loss is judged on the worker's own clock.** Heartbeats renew the lease; if no renewal succeeded for `lease - heartbeat interval`, the worker gives the task up before the lease can expire, so a hung database connection cannot leave a zombie handler running next to its replacement ([Heartbeats](docs/execution-model.md#heartbeats)).
- **Child promotion under a run-row lock.** Every completion locks the run row first, so two parents finishing at the same moment cannot both miss their shared child. A bounded safety sweep re-applies the same idempotent rules for anything a crashed worker left half done ([Completion and promotion](docs/execution-model.md#completion-and-promotion), [Safety sweep](docs/execution-model.md#safety-sweep)).
- **A real kill test.** `KillWorkerContainerIT` runs two worker processes in containers, sends `SIGKILL` to the one running a long task and asserts that the other one takes it over within lease + reaper interval and that the run succeeds. With the test's short lease the task is reclaimed about 3.3 s after the kill ([Tests](docs/execution-model.md#tests)).
- **Cycle errors that name the cycle.** Definitions are validated with Kahn's algorithm, and the tasks it cannot order are searched for the actual loops, so the `400` says `dependency cycle: a -> b -> c -> a` instead of just "invalid" ([Validation](docs/workflow-definition.md#validation)).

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
- **In progress:** a live event stream (PostgreSQL `LISTEN/NOTIFY` fanned out over Server-Sent Events) and the React dashboard with the DAG graph, run list, task inspector and dead-letter page ([ADR-0003](docs/adr/0003-sse-over-websockets.md)).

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
  T2 -- "LISTEN / NOTIFY" --> SSE
  SCH -- "attempts exhausted" --> T4
  Control -.-> OTEL
  Workers -.-> OTEL
```

The event stream and the OpenTelemetry pipeline in this diagram are the target design; they arrive in Phases 4 and 5.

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
  DB-->>R: NOTIFY task_changed → SSE → dashboard turns node green
```

All SQL that changes execution state lives in the `common` module, and the retry policy, the lease reaper and the dead-letter requeue are implemented there once, so the API and the workers give a failure the same meaning wherever it is detected. The full model is in [docs/execution-model.md](docs/execution-model.md); the decisions behind it are in [docs/adr/](docs/adr/).

## Design preview

These are design mockups of the dashboard being built in Phase 4; real screenshots will replace them once it ships.

### Run detail

The workflow DAG laid out left to right, every task coloured by state, with the run header, task counts and the live event and log panel.

![Run detail mockup](docs/images/design/01-run-detail.png)

### Run detail, dark theme

The same view in the dark theme.

![Run detail dark theme mockup](docs/images/design/02-run-detail-dark.png)

### Runs

Recent runs, newest first, with workflow and version, state, task progress and duration, filterable by workflow.

![Runs list mockup](docs/images/design/03-runs.png)

### Dead letters

Dead-lettered tasks with their run, workflow version, failure reason, last error and attempt count, and a requeue action per task.

![Dead letters mockup](docs/images/design/04-dead-letters.png)

### Workflows

Registered workflows with their latest version, version history and the stored definition.

![Workflows mockup](docs/images/design/05-workflows.png)

### Rejected cycle

A definition rejected with `400`: the validation violations, including the named dependency cycle.

![Rejected workflow cycle mockup](docs/images/design/06-workflow-cycle-rejected.png)

### Task inspector

One task in detail: state, attempts, lease holder, idempotency key, input, output, last error and its log lines per attempt.

![Task inspector mockup](docs/images/design/07-task-inspector.png)

### Chaos timeline

A worker killed mid-run: the missed heartbeats, the lease expiring, the reaper reclaiming the task and another worker finishing it.

![Chaos timeline mockup](docs/images/design/08-chaos-timeline.png)

### Empty and loading states

What each page shows before there is data and while it loads.

![Empty and loading states mockup](docs/images/design/09-empty-loading-states.png)

### Design system

Colour tokens for every task state, typography (IBM Plex Sans and Mono) and the shared components.

![Design system mockup](docs/images/design/10-design-system.png)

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

```sh
git clone https://github.com/ayberkaarda/Flowyard.git
cd Flowyard
docker compose up --build
```

This starts PostgreSQL, the API on http://localhost:8080, one worker and the dashboard on http://localhost:3000. `scripts/smoke.sh` checks a running stack (API health `UP`, dashboard `200`).

Register the 15-task example workflow, start a run and follow it:

```sh
# Register (201 for a new version, 200 if the definition is unchanged)
curl -s -X POST http://localhost:8080/workflows \
  -H 'Content-Type: application/json' --data @examples/etl-15.json

# Start a run of the latest version; the body is optional
curl -s -X POST http://localhost:8080/workflows/etl-nightly/runs \
  -H 'Content-Type: application/json' -d '{"params": {}}'

# Run state, task counts, tasks and edges (use the id returned above)
curl -s http://localhost:8080/runs/<run-id>

# Recent runs, and the dead-letter queue
curl -s 'http://localhost:8080/runs?page=0&size=20'
curl -s 'http://localhost:8080/dlq?page=0&size=20'

# Requeue a dead-lettered task
curl -s -X POST http://localhost:8080/dlq/<task-id>/requeue
```

The example uses `fail.randomly`, so some runs retry and a few may dead-letter a task. To see crash recovery, run more workers (`docker compose up --scale worker=3`) and `docker kill` one of them while a run is in progress. Every endpoint is listed in [docs/workflow-definition.md](docs/workflow-definition.md#endpoints).

## Running tests

```sh
./gradlew build                     # all modules, unit and integration tests, plus containerTest
./gradlew build -x containerTest    # skip the slower tests that start worker containers
./gradlew :api:containerTest        # only the container tests (the kill-worker test)

cd web
pnpm install
pnpm lint && pnpm test && pnpm build
```

Integration tests start PostgreSQL with Testcontainers, so Docker must be running. Tests tagged `container` run real worker boot jars in `eclipse-temurin:21-jre` containers; they live in the separate `containerTest` task, which `check` and `build` include.

## CI

One workflow, `ci`, runs on pull requests and on pushes to `main`, with a read-only token:

- **backend:** JDK 21 and `./gradlew build`, including the container tests.
- **web:** pnpm and Node 22, `pnpm install --frozen-lockfile`, then lint, tests and build.
- **smoke:** after both, `docker compose up --wait` brings up the whole stack and `scripts/smoke.sh` checks it.

A pull request is merged only when CI is green.

## Security notes

Flowyard is pre-release and is meant to run on a trusted network only, such as your own machine:

- **No authentication yet.** Anyone who can reach the API can register workflows, start runs and requeue dead-lettered tasks.
- **`http.call` can reach any host.** A workflow definition chooses the URL, so the worker will call any address it can reach, including internal services. There is no allowlist yet.
- **Default credentials.** The Compose file uses fixed development credentials for PostgreSQL and publishes its port.
- **What is in place:** request bodies are size-capped before parsing, definitions are validated strictly (unknown fields rejected, limits on tasks, edges and input size), `http.call` responses are capped, and unexpected errors return a generic `500` without internals.

A security review is in progress; its findings will be fixed before the project is called ready.

## Project status

| Phase | Scope | Status |
|---|---|---|
| P0 | Skeleton: Gradle modules, Vite web app, Compose with PostgreSQL, Flyway, CI | Done |
| P1 | Definitions and runs: validation with named cycles, versioned definitions, run creation | Done |
| P2 | Claiming and execution: single-statement SKIP LOCKED claim, handler registry, fenced completion, child promotion under a run-row lock, 1,000 tasks x 8 workers exactly-once test | Done |
| P3 | Leases, retries, DLQ: heartbeat renewal with deadline-based loss detection, lease reaper, full-jitter backoff, dead-letter queue with requeue, kill-worker container test | Done |
| P4 | Live event stream (`LISTEN/NOTIFY` to SSE) and the dashboard: DAG graph, runs, task inspector, dead-letter page | In progress |
| P5 | Observability and hardening: OpenTelemetry traces and metrics, Grafana dashboard, benchmark | Planned |

Optional modules may follow P5; they are not scheduled yet.

### Known limitations

- **No authentication or authorization**, and no outbound allowlist for `http.call` (see [Security notes](#security-notes)).
- **At-least-once, not exactly-once.** A worker that loses its lease can still have caused side effects before it noticed; handlers must be idempotent, which is what idempotency keys are for.
- **One API instance runs the reaper and the sweep.** Two instances would both run them; that is safe (every change is fenced and re-checked) but redundant. There is no leader election.
- **Throughput is bounded by one PostgreSQL instance.** Claiming polls the database with an adaptive interval; it has not been benchmarked yet (Phase 5).
- **No live updates yet.** Until Phase 4 ships, run state is read through the REST API, and the dashboard is a shell.
- **Handlers are compiled into the worker.** There is no code upload, by design.

## Project structure

```text
Flowyard/
├── api/                   Control plane: REST API, safety sweep, lease reaper, Flyway migrations
├── worker/                Worker: claim loop, heartbeats, task runner, handler registry, built-in handlers
├── common/                Shared execution SQL, retry policy, backoff, lease reaper, dead letters, workflow validation
├── web/                   React dashboard (Vite, React Flow)
├── examples/              Example workflow definitions (etl-15.json)
├── scripts/               smoke.sh for a running stack
├── docs/                  Execution model, definition format, ADRs, design mockups
├── .github/workflows/     CI: backend, web, compose smoke test
├── docker-compose.yml     PostgreSQL, api, worker and web
└── build.gradle.kts       Gradle multi-module build
```

## Documentation

| Document | Contents |
|---|---|
| [docs/workflow-definition.md](docs/workflow-definition.md) | Definition format, built-in handlers, validation and error codes, limits, versioning, endpoints, run creation |
| [docs/execution-model.md](docs/execution-model.md) | Claim, heartbeats, attempt timeout, fencing, completion and promotion, retry policy, lease reaper, dead-letter queue, safety sweep, shutdown, settings, tests |
| [docs/adr/](docs/adr/) | Architecture decision records: [0001](docs/adr/0001-postgres-skip-locked-queue.md) PostgreSQL SKIP LOCKED as the task queue, [0002](docs/adr/0002-lease-fencing-tokens.md) leases, heartbeats and fencing tokens, [0003](docs/adr/0003-sse-over-websockets.md) Server-Sent Events for the live dashboard |

## Contributing

This is a personal portfolio project and is not open for outside contributions at the moment; issues and suggestions are welcome. The workflow is one branch per change, small focused commits, and green CI before merge.

## License

Released under the [MIT License](LICENSE).
