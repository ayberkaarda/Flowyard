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
per-repetition values of every metric, headed by the label, the claim policy the workers ran with and the scope
of the measurement (`full`, or `partial: ...` naming the options that left cases out);
`bash scripts/bench/compare.sh BASELINE.tsv BRANCH.tsv` prints the ratio (or difference) of the medians with PASS /
FAIL per gate and exits 1 when one fails. A gate verdict comes from a full measurement on both sides only:
compare.sh fails a gate that the baseline or its list of known gates has and the branch did not measure, a gated
value that is not a number (`n/a`, `timeout`, `empty`) on the branch, or on the baseline for a relative kind, a
branch measured with another claim policy than `fair`, and a partial measurement. `--partial` reads a partial one
(gates not run are listed as "not run") and then exits 3, never 0.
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
  - *Waiting* (`share2` / `share5`, gates: Lock share at most +2, Lock + LWLock share at most +5 percentage
    points): one psql session in the postgres container samples
    `pg_stat_activity` every 100 ms (a `DO` loop that commits every tick, so it holds no snapshot) for the
    backends with `application_name = 'flowyard-worker'` and `state = 'active'`, from the moment the run is
    visible until it has finished. Reported: the share of those samples with `wait_event_type = 'Lock'`
    (`wait.lock_pct`), with `'LWLock'` (`wait.lwlock_pct`, report only), with either (`wait.lock_lwlock_pct`), and
    the sample count. The LWLock share alone was a gate (+5 points) until ADR 0010's gate run 5: the probe run is
    commit-bound (`LWLock:WALWrite`), so waits removed elsewhere reappear there, and `main` in its fast mode (a w8-only run) against the gate baseline failed
    it (Lock -6.08, LWLock +5.85, both together -0.44 points). `compare.sh` derives `wait.lock_lwlock_pct` for
    older reports from their per-repetition Lock and LWLock shares. The log of the run also names the eight most
    frequent waits (`LWLock:WALWrite` and so on), for reading only.
    The gate on a share has one exception, because a share also rises when the other work per task falls. A share over
    its limit passes if the wait itself did not grow: `(branch wait per task - baseline wait per task) / baseline
    active session time per task` is at most 2 % for Lock and 5 % for Lock + LWLock. Wait per task is samples of that
    kind x (run time / ticks) / tasks, the medians over the repetitions; the real interval is used because ticks come
    late (113 to 121 ms instead of 100). gate.sh records it as `wait.active_ms_per_task`, `wait.lock_ms_per_task` and
    `wait.lock_lwlock_ms_per_task`, with `wait.ticks`. The exception needs every throughput gate to pass, `completion.p99_ms`
    not above the baseline's, and a number in every repetition of every figure it uses; otherwise the share decides, as
    for a report without these figures. compare.sh always prints both results ("PASS by absolute wait (share +17.33 pp is over
    +5; absolute wait ...)") and counts such passes in its last line. What the exception can hide is in ADR 0010, "Gate
    changes after a failed run".
  - *Completion latency* (report only, except that the p99 can rule the exception above out): the worker's `flowyard.task.completion` timer (Prometheus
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
  `\timing` over `BEGIN` .. `COMMIT`. The wide promotion and the requeue take their statements from the
  `ExecutionSql.java` of the tree under test, so a baseline is measured with its own SQL. The SQL of the cancel is
  copied into `scripts/bench/gate.sh`: when those Java statements change, change it there too.
- Smaller sizes for a quick check: `--repeat 1 --gate-tasks "100 400" --parallel-runs 4 --parallel-tasks 100
  --rare-children 200 --rare-tasks 1000`.

### Fair scheduling cases (ADR 0010)

Added after the throughput cases, with the largest worker count; everything above is unchanged. `--no-fair` skips
them; `--fair-only` runs only them and `--fair-cases "LIST"` (of `backlog spread many held f1 f2 f3 f5 f7`) only
some of them, for probing. Those runs are partial (see above) and give no gate verdict. Every existing case runs in one workflow, so on the branch it runs in one tenant and measures the cost of the
fair claim where it buys nothing. The new cases run on both sides; on the baseline (no `scheduling_tenant`) the
fairness scenarios run as several workflows in one first-in, first-out order and are reported for contrast.

The workers run the claim policy of `FYBENCH_WORKER_CLAIM_POLICY` (`FLOWYARD_WORKER_CLAIM_POLICY`, default `fair`;
code without ADR 0010 ignores it). Gate mode refuses any other value unless `--ab` is given, for an A/B of the
policy on one build, and writes the policy into the report (`fifo (no scheduling_tenant)` on the baseline).

- *Claim latency*: the worker's `flowyard_claim_duration_seconds` histogram, scraped from every worker container
  and summed like the completion timer, snapshotted when a case starts and when its last run finishes, so the
  percentiles cover the busy window of the case (the timer also times empty idle polls). The
  `flowyard_claim_fallbacks_total` and `flowyard_claim_tail_rows_total` counters are scraped the same way (0 on the
  baseline). The histogram counts every claim the loop sends: fair claims, plain-mode lane claims and backstop
  claims alike (the baseline has only the plain claim). *Lanes walked* comes from
  `GET /internals/claim-plan?policy=fair` (the `Recursive Union` rows of `EXPLAIN ANALYZE`), the largest of samples
  taken every 8 run creations, since the worker cannot see it; `n/a` on the baseline. The spread cases are paced by
  run creation, so it often reads 0 there (report only).
- **Large backlog** (`tps`, claim p99 `x2`: at most twice the baseline's): one run of
  100,000 `echo` tasks (`--backlog-tasks`) inserted directly with SQL (no API request carries 100,000 tasks); tasks/s
  is the count over `max(finished_at) - min(available_at)`.
- **Spread** (`tps85`, claim p99 `x2`: at most twice the baseline's on the same host; it was `max:5` ms before the
  first gate run, see ADR 0010, deviation 20 and "Gate changes after a failed run"): 2,000 `echo` tasks as 64 runs
  of 64 workflows (`--spread-runs`). Claim p50 is reported only.
- **Many tenants** (`tps80`, slowest first claim `max:2` s): the same with 300 workflows (`--many-runs`).
- **Held snapshot** (`tps80`, claim p99 `max:20` ms): the spread case while one psql session holds a
  `REPEATABLE READ` snapshot for its whole duration (both sides); buffers of one claim reported.
- **Fairness** (`--fair-repeat`, default 3 repetitions, medians; tasks are `sleep` of 100 ms inserted with SQL, so
  the slots are the bottleneck; times from database timestamps):
  - F1 (`max:0.5`, `max:2`, `max:3` s): A has 20,000 tasks; B's 200 tasks are created 5 s after A's first claim.
    B's first claim after its creation, B's queue wait p99, B finished after its creation. A is then cancelled.
  - F4 (`max:1.5` s): in F1, the first 100 ms tick after B's creation at which B runs at least 90 % of half the
    slots.
  - F2 (`band:0.70:0.80`): A (weight 3) and B (weight 1), 6,000 tasks each, inserted one after the other. A's share
    of the slot-seconds in the window from 2 s after the last tenant's first claim to 1 s before the first of them
    stops being backlogged (its last claim), i.e. while both are backlogged. On the baseline (one FIFO) the tenants
    never are, so the window is negative there.
  - F6 (`pp3`): in F2, busy slot-seconds over slots x window, in its own window: from 2 s after the first claim to
    1 s before the first tenant stops being backlogged. On the branch that is the period the tenants share the
    pool (plus the moment before B's first claim, inside the first 2 s); on the baseline it is A's drain alone. Both
    are periods with a backlogged pool, so the comparison is the fair claim with two tenants against the plain
    claim. The lone tail of the tenant that finishes last is left out: it is single-lane work that costs what the
    plain claim costs and would dilute the difference. The whole drain (2 s after the first claim to 1 s before the
    last) is reported as `f6.drain_utilisation_pct` (report only).
  - F3 (`min:0.98`, `max:0.15`): weights 1, 1, 2 and 4, 4,000 tasks each; Jain's index of measured over fair share
    and the largest relative deviation from the fair share, over F2's kind of window.
  - A fairness window shorter than 3 s (or negative) has no share to judge: F2, F3 and F6 then read `empty`, which,
    like `timeout`, fails the gate (a median over the repetitions is `empty` if any repetition is). Small
    `--fair-scale` values give empty windows.
  - F5 (`max:1` s): one workflow with 5,000 priority 5 tasks; 100 priority 9 tasks of the same workflow 3 s later;
    their queue wait p99.
  - F7 (`pp3`, `max:0.5` s, `max:1` %): A has 20,000 tasks; 50 workflows with 3 tasks each are created one every
    200 ms. Utilisation over the window of their creation, the slowest first claim of a small workflow, and fair
    claims followed by the fallback as a share of all claims.
- `compare.sh` gives a verdict for every new kind: `tps85` / `tps80` (branch median at least 85 % / 80 % of the
  baseline), `x2` (at most twice the baseline), `pp3` (at most 3 percentage points below the baseline) and the
  absolute kinds (`max:L`, `min:L`, `band:LO:HI`, on the branch value alone; the baseline's value is for contrast
  and may be `n/a` or `empty`). `gate.sh` also lists the absolute ones in the report's "Absolute gates" table.
- F7's fallback share counts only fallback claims that returned tasks (an idle poll is not a fallback).
- A quick smoke run of these cases: `--repeat 1 --fair-repeat 1 --fair-scale 0.05 --backlog-tasks 2000
  --many-runs 70 --no-rare`.
