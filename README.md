# Flowyard

Flowyard is a fault-tolerant workflow engine that runs DAGs of dependent tasks across a pool of workers, using PostgreSQL as its only infrastructure. It survives worker crashes without losing or duplicating work, retries with exponential backoff, parks poison tasks in a dead-letter queue, and shows all of it live. Kill a worker mid-run and watch the engine detect the missed heartbeat, reclaim the task and finish the workflow.

> Status: early development. The skeleton (services, schema, CI) is in place; the features below are being built phase by phase, see the [Roadmap](#roadmap).

## Features

- DAG definitions (JSON via the API), validated for cycles and versioned.
- Durable queue on PostgreSQL using `SELECT ... FOR UPDATE SKIP LOCKED`, with no Redis or broker required.
- Leases and heartbeats; expired leases are reclaimed by a reaper, and stale writes are rejected with fencing tokens.
- Per-task retry policy: max attempts, exponential backoff with full jitter, and a per-attempt timeout.
- Dead-letter queue with manual requeue from the UI.
- Live dashboard: DAG graph, run list, task detail and a streaming log view over SSE.

Non-goals: arbitrary code upload or sandboxing (task handlers are registered in worker code), and exactly-once delivery. We provide at-least-once delivery plus idempotency keys.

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

Design decisions are recorded in [docs/adr](docs/adr).

## Tech stack

- Java 21 and Spring Boot 3
- Gradle multi-module build: `api`, `worker`, `common`
- PostgreSQL 16 with Flyway migrations
- React, TypeScript, Vite and React Flow for the dashboard
- Docker Compose for the local environment

## Quick start

```sh
docker compose up --build
```

Then open:

- Dashboard: http://localhost:3000
- API health: http://localhost:8080/actuator/health

To check a running stack from the command line:

```sh
scripts/smoke.sh
```

## Repository layout

- `api/` - control plane: REST API, scheduler, lease reaper, event stream
- `worker/` - worker application with the task handler registry
- `common/` - code shared by the api and worker modules
- `web/` - React dashboard
- `scripts/` - helper scripts such as the smoke test
- `docs/adr/` - architecture decision records

## Roadmap

- [x] P0 - Skeleton: monorepo, Gradle modules, Vite web app, Compose with Postgres, Flyway V1, CI
- [x] P1 - Definitions and runs: DAG validation, versioned definitions, run creation, root tasks ready
- [x] P2 - Claiming and execution: worker claim loop, handler registry, completion, child promotion
- [ ] P3 - Leases, heartbeat, retries, DLQ: reaper, jittered backoff, fencing tokens, DLQ endpoints
- [ ] P4 - Event stream and dashboard: LISTEN/NOTIFY to SSE, React Flow graph, task drawer, DLQ page
- [ ] P5 - Observability and hardening: OpenTelemetry traces, metrics, Grafana dashboard, graceful shutdown, benchmark

## License

TBD
