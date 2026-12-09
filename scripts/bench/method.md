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

## Gate mode

`bash scripts/bench.sh --gate --label NAME --out build/bench/gate-NAME.md` measures the cost gates of ADR 0009
("Hot-path cost and acceptance"). It writes the report and, next to it, `gate-NAME.tsv` with the median and the
per-repetition values of every metric; `bash scripts/bench/compare.sh BASELINE.tsv BRANCH.tsv` prints the ratio
(or difference) of the medians with PASS / FAIL per gate and exits 1 when one fails.
`bash scripts/bench/baseline.sh <git-ref> <out.md>` exports `<git-ref>` with `git archive` into
`build/bench/baseline-src`, copies the current bench files and `scripts/bench/completion-timer.patch` over it and
runs gate mode there with `--label baseline`. Both runs use compose project `fybench`; run them one after the other
on an otherwise idle machine.

- **Throughput** (`tps`, gate: branch median at least 90 % of the baseline): for each worker count (default 1 and
  8), `--repeat` (default 5) repetitions of single runs of 2,000 and 8,000 independent `echo` tasks and of 16
  concurrent runs splitting 2,000 tasks, after one warm-up of 2,000 tasks per worker count. Tasks/s as in the table
  above (`run.created_at` to `run.finished_at`). Two settings keep the short cases measurable:
  - The workers' idle poll backoff is bounded at 200 ms (`--max-poll-interval`, compose variable
    `FYBENCH_WORKER_MAX_POLL_INTERVAL`, product default 2 s), for the baseline and the branch alike. Backed off to
    2 s, a worker claims a new run 0.2 to 2.2 s after it was created, as long as a whole 2,000-task run on 8
    workers: that case swung between about 550 and 1,400 tasks/s on one commit. The delay of the first claim is
    reported per case as `first_claim_s.*` (report only).
  - The warm-up is 2,000 tasks (it was 200): with 200, the first repetition after scaling to 8 workers ran 15 to
    25 % slower than the next ones (JIT), which a median over three repetitions did not always absorb.
- **Probe run**: the largest task count with the largest worker count (8 workers, 8,000 tasks), every repetition.
  - *Waiting* (`share2` / `share5`, gates: Lock share at most +2, LWLock share at most +5 percentage points): one psql session in the postgres container samples
    `pg_stat_activity` every 100 ms (a `DO` loop that commits every tick, so it holds no snapshot) for the
    backends with `application_name = 'flowyard-worker'` and `state = 'active'`, from the moment the run is
    visible until it has finished. Reported: the share of those samples with `wait_event_type = 'Lock'` and with
    `'LWLock'`, and the sample count.
  - *Completion latency* (report only): the worker's `flowyard.task.completion` timer (Prometheus
    `flowyard_task_completion_seconds`), which times the store call that records a success: the completion
    transaction with its retries and the run finish check after it. The bench scrapes every worker container
    (`curl` on the management port 9465) before and after the run, sums the histogram buckets and interpolates
    p50 / p99 from the delta like `histogram_quantile`. "n/a" when the endpoint or the timer is missing.
  - *WAL* (report only): `pg_stat_wal.wal_bytes` delta over the run window divided by the task count (read 2 s
    after the run, since backends flush these statistics at most once a second), and the same from
    `pg_current_wal_lsn()`.
  - *History* (only when `run_history_meta` exists, otherwise "n/a"): the run's history must reach
    `next_seq - 1 = 2 N + 2` (RUN_CREATED, `READY -> RUNNING` and `RUNNING -> SUCCEEDED` per task, one RUN_STATE)
    with no inbox row left. *Settle* (`max3`, gate: median at most 3 s) is `max(run_history.sequenced_at) -
    run.finished_at`, the moment the last entry was moved, so the polling interval of the script does not add to
    it; *lag p99* (`max1`, gate: below 1 s) is the p99 of `sequenced_at - ts` over the run's entries; a history
    still incomplete after 60 s is reported as `timeout` and fails. Report only: `n_dead_tup` of
    `run_history_inbox` at the end.
  - A run with a retried task is flagged in the log; such a repetition should be discarded.
- **Rare paths** (`rare`, gate: branch median at most 125 % of the baseline): after the throughput cases the
  workers are scaled to 0 and, per repetition, three fixture runs are inserted directly with SQL: a parent
  `RUNNING` with 2,000 `PENDING` children (wide promotion), a `RUNNING` run with a running root and 9,999
  `PENDING` children (cancel), and a `FAILED` run with a `DEAD` root, its dead-letter row and 9,999
  `UPSTREAM_FAILED` children (requeue). When `run_history_meta` exists each fixture run gets its meta row, as a
  run created by the API would (`--rare-no-meta` leaves it out). After `VACUUM ANALYZE`, waiting for an empty
  history inbox (when present) and a `CHECKPOINT`, each path runs the statements of the Java code
  (`TaskStore.succeed` without fan-out: `LOCK_COMPLETION`, `COMPLETE_SUCCEEDED`, `PROMOTE_CHILDREN`;
  `RunCancellation.cancel`; `DeadLetters.requeue`) in one psql transaction; cancel and requeue start with
  `set_config('flowyard.history_cause', ...)` like the branch does. The elapsed time is the sum of psql's
  `\timing` over `BEGIN` .. `COMMIT`. The SQL is copied into `scripts/bench/gate.sh`: when the Java statements
  change, change it there too.
- Smaller sizes for a quick check: `--repeat 1 --gate-tasks "100 400" --parallel-runs 4 --parallel-tasks 100
  --rare-children 200 --rare-tasks 1000`.
