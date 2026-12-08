# Benchmarks

Produced by `bash scripts/bench.sh` on 2026-12-08. Rerun it to get numbers for your machine;
they depend far more on the host and on Docker than on Flowyard itself.

## Machine

- Host: AMD Ryzen 5 7600 6-Core Processor, 12 logical CPUs, 31 GiB RAM, MINGW64_NT-10.0-26300 3.6.9-b4195d69.x86_64 x86_64
- Docker: Docker Desktop, kernel 6.18.33.2-microsoft-standard-WSL2, 12 CPUs, 15.2 GiB for containers
- Docker Engine 29.10.1, Docker Compose version v5.8.1

## Settings

- Worker counts: 1 2 4 8 16 (`docker compose --scale worker=N`), concurrency 8 per worker
  (`FLOWYARD_WORKER_CONCURRENCY`), so slots = workers x 8; pool 17 connections per worker.
- Throughput run: 2000 independent `echo` tasks in one run; warm-up of 200 tasks before each one.
- Concurrent runs: the same 2000 tasks split over 16 runs started back to back.
- Claim latency probe: a chain of 30 `echo` tasks, each depending on the previous one.
- Lease 30s, heartbeat 10s, reaper every 5s, safety sweep every 5s, poll interval 200ms (backs off to 2s when idle)
  (the defaults of `docker-compose.yml`).
- One PostgreSQL 16 container with `max_connections=400`, otherwise default settings.

## Throughput and claim latency

| Workers | Slots | Tasks | Wall (s) | First claim after (s) | Tasks/s | Tasks/s from first claim | Tasks/s, 16 runs | Queue wait p50 / p99 (ms) | Claim latency p50 / p99 (ms) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 8 | 2000 | 6.90 | 0.50 | **290** | 312 | **284** | 3680 / 6832 | 199 / 199 |
| 2 | 16 | 2000 | 6.81 | 0.42 | **294** | 313 | **280** | 3576 / 6722 | 189 / 199 |
| 4 | 32 | 2000 | 6.86 | 0.39 | **291** | 309 | **280** | 3570 / 6741 | 10 / 187 |
| 8 | 64 | 2000 | 6.72 | 0.18 | **297** | 306 | **290** | 3334 / 6510 | 6 / 162 |
| 16 | 128 | 2000 | 6.81 | 0.16 | **294** | 300 | **296** | 3249 / 6505 | 7 / 124 |

### Before and after ADR 0004

[ADR 0004](adr/0004-completion-without-run-lock.md) removed the run lock from the success path. Same machine,
same settings, same script; "before" is the previous run of this page.

| Workers | Tasks/s before | Tasks/s after | Tasks/s, 16 runs, before | Tasks/s, 16 runs, after |
|---:|---:|---:|---:|---:|
| 1 | 278 | 290 | 178 | 284 |
| 2 | 271 | 294 | 241 | 280 |
| 4 | 272 | 291 | 236 | 280 |
| 8 | 273 | 297 | 258 | 290 |
| 16 | 259 | 294 | 224 | 296 |

Where the busy connections wait, sampled from `pg_stat_activity` during one 8-worker run of 8,000 `echo` tasks
(about 55 busy connections per sample):

| Wait event | Before | After |
|---|---:|---:|
| `Lock:tuple` (the run row) | ~59 of 64 | 0 |
| `Lock:transactionid` (any row lock) | - | 0.1 % |
| `Lock:object` (`pg_database`, the `NOTIFY` queue lock) | - | 96 % |
| `IO:WALSync` | ~1 | 1.7 % |

The run-row waits are gone, and 16 concurrent runs now go as fast as one run (they were up to 35 % slower).
Single-run throughput rose by about 8 % at 1 to 8 workers and 14 % at 16, which is close to noise: the ceiling
did not go away, it moved to the next serialisation point (see below). The ADR's target of 1.5x at 8 workers
is not reached.

## Recovery after a worker crash

| Lease / heartbeat / reaper | Sleep task (ms) | Kill to lease expiry (s) | Kill to reclaimed (s) | Kill to run SUCCEEDED (s) | Attempts |
|---|---:|---:|---:|---:|---:|
| 30s / 10s / 5s | 15000 | 26.6 | 29.0 | 44.0 | 2 |

## Method

`scripts/bench.sh` starts `postgres`, `api` and `worker` as compose project `fybench` with
`scripts/bench/compose.bench.yml` (API on `127.0.0.1:18080`, `web` not started) and builds the images from the
working tree. Every number comes from database timestamps, which one clock writes (`clock_timestamp()` in
PostgreSQL), so the polling of the script does not add to them.

- **Tasks/s**: one run of independent `echo` tasks (all roots, `READY` at creation). Wall time is
  `run.finished_at - run.created_at`, from the start of the transaction that creates the run and its tasks to
  the moment the last completion marks it `SUCCEEDED`; tasks/s is the task count divided by it. Before each
  measurement a warm-up run lets newly started workers load and compile their code paths.
- **First claim after**: `min(started_at) - run.created_at`. Workers that found nothing to do back off their
  polling up to 2 s, so a burst that arrives on idle workers waits for the next poll; on short runs this start
  delay is a large share of the wall time. *Tasks/s from first claim* leaves it out
  (`count / (run.finished_at - min(started_at))`) and shows the drain rate once workers are busy.
- **Tasks/s, R runs**: the same task count split over R runs of independent `echo` tasks, created back to back;
  the count divided by `max(finished_at) - min(created_at)` over those runs.
- **Queue wait p50 / p99**: `task_instance.started_at - available_at` over the tasks of the throughput run, i.e.
  how long a task waited in the backlog before a worker claimed it. With every task ready at once this mostly
  measures how fast the backlog drains, not the cost of one claim.
- **Claim latency p50 / p99**: the same difference over a chain of `echo` tasks, each depending on the previous
  one, run on otherwise idle workers. A child becomes `READY` (with `available_at = now()`) in the transaction
  that completes its parent, so the value is the time from "task ready" to "a worker holds it": the poll
  interval (200 ms, backing off to 2 s while idle) plus the claim statement. The root task is left out.
  The worker also exports `flowyard_claim_duration_seconds` (the claim statement alone) and
  `flowyard_task_queue_wait_seconds` for Grafana; the benchmark does not read them, so it needs no
  observability profile.
- **Recovery**: with 2 workers, a run with one `sleep` task (`backoffMillis: 0`, so the retry is not delayed).
  Once a worker holds it, that worker's container gets `SIGKILL`. Kill time is the container's `FinishedAt`
  (Docker daemon clock, the clock of the database container too). *Kill to lease expiry* is the `lease_until`
  the killed worker last wrote, minus the kill time. *Kill to reclaimed* ends at the `started_at`
  of the attempt on the surviving worker, after the lease expired and the reaper put the task back to `READY`;
  *kill to run SUCCEEDED* adds that second, complete execution of the sleep. The expected reclaim time is the
  lease left at the kill (up to 30 s from the last heartbeat) plus up to one reaper interval (5 s) plus a poll.
  The bench override sets `restart: "no"` on workers: a worker restarted in the same container keeps its worker
  id and would hand the task back at once instead of waiting for the reaper.

## Why throughput does not grow with the worker count

Before ADR 0004 every success locked its run row until commit, so the completions of one run were serialized on
that row: about 59 of 64 busy connections waited on `Lock:tuple`. A success now locks only its own row and its
direct children, and the run is finished by a separate statement after the commit, so completions of independent
tasks no longer wait for each other.

The ceiling did not move, because a second serialisation point sits right behind the first. Every claim,
completion and log line changes rows with an event trigger, so its transaction issues `NOTIFY`. PostgreSQL lets
only one transaction at a time hold the notification queue lock, from just before its commit until its commit
record has been flushed to the WAL. With the run lock gone, 96 % of the busy connections wait for that lock
(`Lock:object` on `pg_database`), and notifying commits go through one at a time, each waiting for its own WAL
flush. A task costs four of them (the claim, the `attempt N started` log line, the completion and the
`attempt N succeeded` log line), about 1,200 per second at 300 tasks/s on this host, whatever the worker count.

Removing it is a separate decision that ADR 0004 leaves open: publish events from an outbox table tailed by the
API instead of `pg_notify` inside the worker's transactions, and write best-effort log lines with
`synchronous_commit = off`. Tasks that do real work (tens of milliseconds or more) complete fewer times per second
per slot and stay below this ceiling with more workers.

## Caveats

- One PostgreSQL container on the same host as the workers: the database, not the workers, sets the ceiling.
  Every claim, completion and promotion is a write transaction, and `echo` does no work, so this measures the
  coordination overhead per task, the worst case for a database-backed queue.
- Docker Desktop on Windows or macOS runs containers in a VM with its own CPU and memory share and a slower
  file system; a Linux host with native Docker gives different (usually higher) numbers. The CI job
  `bench-smoke` runs a tiny version on a GitHub-hosted runner, which shares and throttles its CPUs; it checks
  that the benchmark works, its numbers are not comparable.
- All workers and the database share the host's CPUs, so more workers eventually compete with PostgreSQL for
  them; past that point adding workers lowers throughput.
- Single runs, no repetitions or confidence intervals: treat differences below about 10 % as noise.
- Concurrency per worker is fixed, so the worker count and the number of slots grow together.
