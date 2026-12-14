# Benchmarks

Produced by `bash scripts/bench.sh` on 2026-12-14 (medians of three runs); the sections "Before and after" are from 2026-12-08.
Rerun it to get numbers for your machine;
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
| 1 | 8 | 2000 | 4.30 | 1.48 | **465** | 707 | **497** | 2939 / 4273 | 200 / 201 |
| 2 | 16 | 2000 | 3.17 | 1.60 | **631** | 1280 | **592** | 2451 / 3156 | 169 / 200 |
| 4 | 32 | 2000 | 2.50 | 1.04 | **800** | 1371 | **605** | 1721 / 2483 | 168 / 200 |
| 8 | 64 | 2000 | 2.83 | 0.53 | **706** | 1138 | **583** | 1922 / 2792 | 8 / 188 |
| 16 | 128 | 2000 | 2.79 | 0.44 | **718** | 842 | **545** | 1658 / 2705 | 12 / 164 |

Each figure is the median of its column over three runs. A 2,000-task run lasts 2 to 5 s, so the start delay of idle workers
(*first claim after*, up to 1.8 s) and the timing of single polls move these figures by tens of percent: at 8 workers the
three runs gave 644, 706 and 1,047 tasks/s.

### Long runs

One run of 8,000 `echo` tasks, tasks/s from the creation of the run to its end:

| Setting | 1 worker | 8 workers |
|---|---:|---:|
| Product defaults, 2026-12-08, two runs | 557, 606 | 639, 716 |
| Product defaults, 2026-12-14, three runs | 444, 469, 464 | 975, 959, 1,003 |
| Gate mode, 2026-12-14, median of five | 764 | 1,331 |

Gate mode (`scripts/bench.sh --gate`, see `scripts/bench/method.md`) warms the workers up with 2,000 tasks instead of 200 and
keeps them polling every 200 ms when they are idle. With 100,000 tasks waiting, 8 workers reach 1,721 tasks/s in gate mode
(median of five).

With the defaults, 8 workers are about 45 % faster than on 2026-12-08 and reach 2.1x of one worker instead of 1.05x to 1.3x:
a completion no longer reads the whole run ([ADR 0004](adr/0004-completion-without-run-lock.md), "Amendment: statement
forms"), which pays off when many finish at once. One worker is about 20 % slower. Since then every change is also recorded for
the run history (ADR 0009) and the claim shares slots between tenants (ADR 0010), and both add work to each task. How much of the
difference each of them explains was not measured.

### Before and after ADR 0005

[ADR 0005](adr/0005-event-delivery-without-per-row-notify.md) replaced `pg_notify` in the event triggers with an
unlogged outbox table that the API polls. Same machine, settings and script; "before" is the run after ADR 0004.

| Workers | Tasks/s before | Tasks/s after | From first claim, before | From first claim, after | 16 runs, before | 16 runs, after |
|---:|---:|---:|---:|---:|---:|---:|
| 1 | 290 | 436 | 312 | 710 | 284 | 624 |
| 2 | 294 | 757 | 313 | 1123 | 280 | 636 |
| 4 | 291 | 1065 | 309 | 1188 | 280 | 600 |
| 8 | 297 | 731 | 306 | 1026 | 290 | 619 |
| 16 | 294 | 973 | 300 | 1054 | 296 | 557 |

Longer runs of 8,000 `echo` tasks (`--tasks 8000 --parallel-runs 0 --chain 0 --no-recovery`), two runs each:

| Workers | Tasks/s | Tasks/s from first claim |
|---:|---:|---:|
| 1 | 557, 606 | 659, 671 |
| 8 | 639, 716 | 680, 769 |
| 8, one `/events` stream open | 783 | 852 |

An open stream that receives every event (41,006 in that run) does not slow the workers down: its cost is one
poll every 20 ms on the API's own connection.

Where the busy connections wait, sampled from `pg_stat_activity` every 50 ms during the 8-worker run of 8,000
tasks (205 samples, 33 busy connections per sample on average, against about 55 before):

| Wait event | After ADR 0004 | After ADR 0005 |
|---|---:|---:|
| `Lock:object` (`pg_database`, the `NOTIFY` queue lock) | 96 % | 0 |
| `LWLock:WALWrite` (waiting for a WAL flush another backend does, group commit) | - | 41.3 % |
| None (on CPU) | - | 38.9 % |
| `Lock:transactionid` (a row lock) | 0.1 % | 9.1 % |
| `Client:ClientRead` | - | 3.4 % |
| `LWLock:BufferContent` | - | 3.3 % |
| `IO:WALSync` | 1.7 % | 2.6 % |
| `Lock:extend` (`event_outbox`) | - | 0.2 % |

The notification queue lock is gone and throughput rose 1.5x (1 worker) to 3.7x (4 workers) on the 2,000-task
runs, 2.5x at 8 workers. It does not keep growing with the worker count: on the steadier 8,000-task runs 8 workers
reached 1.05x to 1.3x of one worker. The next limit is the WAL flush. Every task still commits four or five times
synchronously (claim, `attempt N started`, completion, `attempt N succeeded`, and the run's finish check), and
commits now share flushes (group commit, `LWLock:WALWrite`) instead of queueing for the lock one by one; under Docker
Desktop a flush is slow. Next come CPU (8 worker JVMs and PostgreSQL share 12 logical CPUs) and row-lock waits.

Committing the standalone log lines with `synchronous_commit = off` (ADR 0005, stage 2) was measured and left
out: 629 and 655 tasks/s with 1 worker, 703 and 463 with 8, i.e. no gain beyond the noise of these runs, below
the 10 % the ADR required.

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
| 30s / 10s / 5s | 15000 | 26.6 | 28.0 | 43.0 | 2 |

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

## Why throughput does not grow in step with the worker count

Before ADR 0004 every success locked its run row until commit, so the completions of one run were serialized on
that row: about 59 of 64 busy connections waited on `Lock:tuple`. A success now locks only its own row and its
direct children, and the run is finished by a separate statement after the commit, so completions of independent
tasks no longer wait for each other.

The ceiling then moved to the event triggers. Every claim, completion and log line changed rows with a trigger
that called `pg_notify`, and PostgreSQL lets only one transaction at a time hold the notification queue lock, from
just before its commit until its commit record has been flushed to the WAL: 96 % of the busy connections waited for
it, and throughput stayed near 290 tasks/s for any worker count. ADR 0005 removed `NOTIFY` from every transaction:
the triggers insert into an unlogged outbox table that the API reads with a snapshot cursor, so commits group at the
WAL flush again.

What limits throughput now is the WAL flush itself (41 % of the busy connections waited for a flush in progress when
this was sampled on 2026-12-08) and CPU. Each task costs four or five synchronous commits; on this host, with the database in a Docker Desktop VM,
that ends near 460 tasks/s with one worker and 1,000 with eight for long runs with the product defaults. Tasks that do real work (tens of
milliseconds or more) complete fewer times per second per slot and stay below this ceiling with more workers. Fewer
commits per task (for example writing the `attempt N started` line in the claim transaction) or a faster WAL
device would be the next levers; turning off synchronous commit for the log lines alone did not help measurably.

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
- Three runs, no confidence intervals: treat differences below about 10 % as noise, and more on the short runs.
- Concurrency per worker is fixed, so the worker count and the number of slots grow together.
