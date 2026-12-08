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

A worker records each success in one transaction that first locks the task's run row (`SELECT ... FOR NO KEY UPDATE`, so promotion of children and the run's completion
check cannot race), then checks whether the run has other unfinished tasks and commits with a `NOTIFY` for the
event stream. Completions of one run are therefore serialized on that row, and each holds it through a WAL flush.
Sampling `pg_stat_activity` during an 8-worker run of 8,000 tasks showed about 59 of 64 busy connections waiting
on `Lock:tuple` (the run row), one in `IO:WALSync`, and the PostgreSQL container at one full core. Splitting the
work over several runs does not help much either, because the claim takes the oldest `available_at` first, so
the tasks in flight at any moment mostly belong to one or two runs. More workers only add slots that wait on the
same row: the ceiling here is a per-run commit rate of roughly 250 to 300 completions per second, not the worker
count. The lock is held only while a completion is recorded, so tasks that do real work (tens of milliseconds or
more each) complete fewer times per second per slot and can use more workers before they reach that ceiling.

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
