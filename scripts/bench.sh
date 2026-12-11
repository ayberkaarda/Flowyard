#!/usr/bin/env bash
# Throughput, claim latency and crash recovery benchmark for a compose stack (project "fybench").
# Needs bash, curl and docker compose; all measurements are taken from database timestamps.
set -euo pipefail

usage() {
  cat <<'EOF'
Usage: bash scripts/bench.sh [options]

Starts postgres, api and worker as compose project "fybench" (api on 127.0.0.1:18080), then for each
worker count runs a warm-up, a throughput run of N independent echo tasks in one run, the same N tasks
spread over R concurrent runs, and a chain probe, and finally the crash recovery test with 2 workers.
Prints a Markdown table and writes a report.

Options:
  --workers "LIST"        Worker counts, space or comma separated (default "1 2 4 8 16")
  --tasks N               Independent echo tasks per throughput run (default 2000)
  --warmup N              Echo tasks of the warm-up run before each measurement, 0 = none (default 200; gate
                          mode: 2000 per worker count)
  --parallel-runs R       Also run the same task count split over R concurrent runs, 0 = skip (default 16)
  --chain N               Length of the sequential chain probe for claim latency, 0 = none (default 30)
  --concurrency N         FLOWYARD_WORKER_CONCURRENCY per worker (default 8)
  --recovery-sleep-ms N   Duration of the sleep task killed in the recovery test (default 15000)
  --no-recovery           Skip the recovery test
  --out FILE              Report file (default build/bench/benchmarks.md)
  --timeout SECONDS       Maximum wait for one run to finish (default 900)
  --no-build              Use the images already built for project fybench
  --keep                  Leave the stack running (default: docker compose -p fybench down -v)
  -h, --help              Show this help

Gate mode (ADR 0009, see scripts/bench/method.md, "Gate mode"):
  --gate                  Instead of the table above: throughput of --gate-tasks echo tasks and of
                          --parallel-runs runs splitting --parallel-tasks tasks, per worker count (default
                          workers "1 8"), the wait sampler, completion timer, WAL and history check during the
                          largest run, then the rare-path transactions; medians over --repeat repetitions.
                          Writes --out (default build/bench/gate-LABEL.md) and the medians next to it (.tsv).
  --label NAME            Name of the measurement, e.g. baseline or branch (default "gate")
  --repeat N              Repetitions per case (default 5)
  --max-poll-interval D   Gate mode: the workers' idle poll backoff bound (FLOWYARD_WORKER_MAX_POLL_INTERVAL,
                          default 200ms, i.e. no backoff above the 200ms poll interval; "2s" is the product default)
  --gate-tasks "LIST"     Task counts of the single-run throughput cases (default "2000 8000")
  --parallel-tasks N      Tasks split over the --parallel-runs concurrent runs (default 2000)
  --rare-children N       Children of the wide-promotion fixture (default 2000)
  --rare-tasks N          Tasks of the cancel and requeue fixtures (default 10000)
  --rare-no-meta          Do not give the fixture runs a run_history_meta row when that table exists
  --rare-only             Gate mode: run only the rare-path probes (throughput and probe run skipped)
  --no-rare               Skip the rare paths
  --no-fair               Skip the fair scheduling cases (ADR 0010; they run with the largest worker count)
  --backlog-tasks N       Tasks of the large-backlog case, inserted directly (default 100000)
  --spread-tasks N        Tasks of the spread, many-tenants and held-snapshot cases (default 2000)
  --spread-runs N         Workflows (tenants) of the spread and held-snapshot cases (default 64)
  --many-runs N           Workflows (tenants) of the many-tenants case (default 300)
  --fair-repeat N         Repetitions of the fairness scenarios F1 to F7 (default 3)
  --fair-scale F          Scales the task counts of F1 to F7 (default 1; e.g. 0.05 for a quick smoke run)
  --fair-only             Gate mode: run only the fair scheduling cases (throughput cases and rare paths skipped)
  --fair-cases "LIST"     Fair scheduling cases to run: backlog spread many held f1 f2 f3 f5 f7 (default all)
  --ab                    Gate mode: allow a claim policy other than fair (FYBENCH_WORKER_CLAIM_POLICY=fifo), for an
                          A/B of the policy on one build; without it gate mode refuses one

Environment: FYBENCH_API_PORT (default 18080), FLOWYARD_API_TOKEN (default: a throwaway bench token).
EOF
}

WORKERS="1 2 4 8 16"
TASKS=2000
WARMUP=200
CHAIN=30
PARALLEL_RUNS=16
CONCURRENCY=8
RECOVERY_SLEEP_MS=15000
RECOVERY=1
OUT="build/bench/benchmarks.md"
RUN_TIMEOUT=900
BUILD=1
KEEP=0
GATE=0
LABEL="gate"
REPEAT=5
MAX_POLL="200ms"
WARMUP_SET=0
GATE_TASKS="2000 8000"
PARALLEL_TASKS=2000
RARE_CHILDREN=2000
RARE_TASKS=10000
RARE_META=1
RARE=1
FAIR=1
BACKLOG_TASKS=100000
SPREAD_TASKS=2000
SPREAD_RUNS=64
MANY_RUNS=300
FAIR_REPEAT=3
FAIR_SCALE=1
FAIR_ONLY=0
FAIR_CASES=all
AB=0
WORKERS_SET=0
OUT_SET=0

while [ $# -gt 0 ]; do
  case "$1" in
    --workers) WORKERS="${2//,/ }"; WORKERS_SET=1; shift 2 ;;
    --tasks) TASKS="$2"; shift 2 ;;
    --warmup) WARMUP="$2"; WARMUP_SET=1; shift 2 ;;
    --chain) CHAIN="$2"; shift 2 ;;
    --parallel-runs) PARALLEL_RUNS="$2"; shift 2 ;;
    --concurrency) CONCURRENCY="$2"; shift 2 ;;
    --recovery-sleep-ms) RECOVERY_SLEEP_MS="$2"; shift 2 ;;
    --no-recovery) RECOVERY=0; shift ;;
    --out) OUT="$2"; OUT_SET=1; shift 2 ;;
    --timeout) RUN_TIMEOUT="$2"; shift 2 ;;
    --no-build) BUILD=0; shift ;;
    --keep) KEEP=1; shift ;;
    --gate) GATE=1; shift ;;
    --label) LABEL="$2"; shift 2 ;;
    --repeat) REPEAT="$2"; shift 2 ;;
    --max-poll-interval) MAX_POLL="$2"; shift 2 ;;
    --gate-tasks) GATE_TASKS="${2//,/ }"; shift 2 ;;
    --parallel-tasks) PARALLEL_TASKS="$2"; shift 2 ;;
    --rare-children) RARE_CHILDREN="$2"; shift 2 ;;
    --rare-tasks) RARE_TASKS="$2"; shift 2 ;;
    --rare-no-meta) RARE_META=0; shift ;;
    --rare-only) RARE_ONLY=1; shift ;;
    --no-rare) RARE=0; shift ;;
    --no-fair) FAIR=0; shift ;;
    --backlog-tasks) BACKLOG_TASKS="$2"; shift 2 ;;
    --spread-tasks) SPREAD_TASKS="$2"; shift 2 ;;
    --spread-runs) SPREAD_RUNS="$2"; shift 2 ;;
    --many-runs) MANY_RUNS="$2"; shift 2 ;;
    --fair-repeat) FAIR_REPEAT="$2"; shift 2 ;;
    --fair-scale) FAIR_SCALE="$2"; shift 2 ;;
    --fair-only) FAIR_ONLY=1; RARE=0; shift ;;
    --fair-cases) FAIR_CASES="${2//,/ }"; shift 2 ;;
    --ab) AB=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown option: $1 (see --help)" >&2; exit 2 ;;
  esac
done

if [ "$GATE" = 1 ]; then
  [ "$WORKERS_SET" = 1 ] || WORKERS="1 8"
  [ "$WARMUP_SET" = 1 ] || WARMUP=2000
  # A worker backed off to 2 s claims a new run up to 2 s late, which is as long as a 2,000-task run itself.
  export FYBENCH_WORKER_MAX_POLL_INTERVAL="$MAX_POLL"
  case "$MAX_POLL" in ''|*[!0-9a-z]*) echo "--max-poll-interval: a duration such as 200ms or 2s" >&2; exit 2 ;; esac
  [ "$OUT_SET" = 1 ] || OUT="build/bench/gate-$LABEL.md"
  case "$LABEL" in ''|*[!A-Za-z0-9._-]*) echo "--label: letters, digits, '.', '_' and '-' only" >&2; exit 2 ;; esac
  # The worker's claim policy (ADR 0010; ignored by code without it). A leftover FYBENCH_WORKER_CLAIM_POLICY=fifo
  # would measure the branch as FIFO, so gate mode measures fair unless an A/B is asked for.
  CLAIM_POLICY="${FYBENCH_WORKER_CLAIM_POLICY:-fair}"
  if [ "$CLAIM_POLICY" != fair ] && [ "$AB" != 1 ]; then
    echo "gate mode measures the fair claim policy; FYBENCH_WORKER_CLAIM_POLICY=$CLAIM_POLICY needs --ab" >&2
    exit 2
  fi
  export FYBENCH_WORKER_CLAIM_POLICY="$CLAIM_POLICY"
fi
case "$FAIR_SCALE" in ''|*[!0-9.]*) echo "--fair-scale: a positive number such as 1 or 0.05" >&2; exit 2 ;; esac
for n in $BACKLOG_TASKS $SPREAD_TASKS $SPREAD_RUNS $MANY_RUNS $FAIR_REPEAT; do
  case "$n" in ''|*[!0-9]*|0) echo "not a positive integer: $n" >&2; exit 2 ;; esac
done
for n in $REPEAT $GATE_TASKS $PARALLEL_TASKS $RARE_CHILDREN $RARE_TASKS $TASKS $WARMUP $CHAIN $PARALLEL_RUNS $CONCURRENCY $RECOVERY_SLEEP_MS $RUN_TIMEOUT $WORKERS; do
  case "$n" in ''|*[!0-9]*) echo "not a non-negative integer: $n" >&2; exit 2 ;; esac
done
[ "$TASKS" -ge 1 ] || { echo "--tasks must be at least 1" >&2; exit 2; }
[ "$REPEAT" -ge 1 ] || { echo "--repeat must be at least 1" >&2; exit 2; }
[ "$RARE_TASKS" -ge 2 ] && [ "$RARE_CHILDREN" -ge 1 ] || { echo "--rare-tasks must be at least 2, --rare-children 1" >&2; exit 2; }

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
# Git Bash on Windows: keep arguments such as /actuator/health away from path conversion.
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'

export FYBENCH_API_PORT="${FYBENCH_API_PORT:-18080}"
export FYBENCH_WORKER_CONCURRENCY="$CONCURRENCY"
export FYBENCH_DB_POOL_SIZE=$((2 * CONCURRENCY + 1))
export FLOWYARD_API_TOKEN="${FLOWYARD_API_TOKEN:-fybench-throwaway-operator-token-0123456789}"
API="http://127.0.0.1:${FYBENCH_API_PORT}"
# Same values as docker-compose.yml (not overridden by the bench override).
LEASE="30s"; HEARTBEAT="10s"; REAPER="5s"; SWEEP="5s"; POLL="200ms (backs off to 2s when idle)"

dc() { docker compose -p fybench -f docker-compose.yml -f scripts/bench/compose.bench.yml "$@"; }
sql() { dc exec -T postgres psql -U postgres -d flowyard -X -A -t -q -F '|' -v ON_ERROR_STOP=1 -c "$1" | tr -d '\r'; }
log() { printf '[bench %s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }

cleanup() {
  if [ "$KEEP" = 1 ]; then
    log "stack kept running (docker compose -p fybench down -v to remove it)"
  else
    log "tearing down"
    dc down -v --remove-orphans >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

api_post() { # path, body on stdin; prints the response body
  curl -fsS -X POST -H "Authorization: Bearer $FLOWYARD_API_TOKEN" -H 'Content-Type: application/json' \
    --data-binary @- "$API$1"
}

# Registers workflow $1 from the task list $2 (JSON array body without brackets).
register() { printf '{"name":"%s","tasks":[%s]}' "$1" "$2" | api_post /workflows >/dev/null; }

# Registers workflow $1 from the task list $2 and starts a run; prints the run id.
start_run() { register "$1" "$2"; new_run "$1"; }

new_run() { # workflow name; prints the run id
  local name="$1" resp id
  resp="$(printf '{}' | api_post "/workflows/$name/runs")"
  id="$(printf '%s' "$resp" | grep -o '"id" *: *"[0-9a-f-]*"' | head -1 | sed 's/.*"\([0-9a-f-]*\)"$/\1/')"
  [ -n "$id" ] || { echo "could not read the run id from: $resp" >&2; exit 1; }
  printf '%s' "$id"
}

wait_run() { # run id; fails unless the run SUCCEEDED
  local id="$1" deadline=$((SECONDS + RUN_TIMEOUT)) state=""
  while [ "$SECONDS" -lt "$deadline" ]; do
    state="$(sql "SELECT state FROM run WHERE id = '$id'")"
    case "$state" in
      SUCCEEDED) return 0 ;;
      FAILED|CANCELLED) echo "run $id ended $state" >&2; exit 1 ;;
    esac
    sleep 1
  done
  echo "run $id not finished after ${RUN_TIMEOUT}s (state $state)" >&2
  exit 1
}

independent_tasks() { # count
  local i out=""
  for ((i = 0; i < $1; i++)); do out+="${out:+,}{\"key\":\"t$i\",\"handler\":\"echo\",\"input\":{\"i\":$i}}"; done
  printf '%s' "$out"
}

chain_tasks() { # length
  local i out='{"key":"c0","handler":"echo","input":{"i":0}}'
  for ((i = 1; i < $1; i++)); do out+=",{\"key\":\"c$i\",\"handler\":\"echo\",\"dependsOn\":[\"c$((i - 1))\"],\"input\":{\"i\":$i}}"; done
  printf '%s' "$out"
}

machine() {
  local cpu mem os
  cpu="$(grep -m1 'model name' /proc/cpuinfo 2>/dev/null | sed -e 's/.*: *//' -e 's/ *$//' || true)"
  [ -n "$cpu" ] || cpu="$(sysctl -n machdep.cpu.brand_string 2>/dev/null || echo unknown)"
  mem="$(awk '/MemTotal/ {printf "%.0f GiB", $2 / 1048576}' /proc/meminfo 2>/dev/null || true)"
  os="$(uname -srm)"
  printf -- '- Host: %s, %s logical CPUs, %s RAM, %s\n' "$cpu" "$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo '?')" \
    "${mem:-unknown}" "$os"
  printf -- '- Docker: %s\n' "$(docker info --format '{{.OperatingSystem}}, kernel {{.KernelVersion}}, {{.NCPU}} CPUs, {{.MemTotal}}' 2>/dev/null | awk -F', ' '{ $NF = sprintf("%.1f GiB for containers", $NF / 1073741824) } 1' OFS=', ' || echo unknown)"
  printf -- '- Docker Engine %s, %s\n' "$(docker version --format '{{.Server.Version}}' 2>/dev/null || echo '?')" \
    "$(docker compose version 2>/dev/null | head -1)"
}

if [ "$GATE" = 1 ]; then
  # shellcheck source=bench/gate.sh
  . scripts/bench/gate.sh
  gate_main
  exit 0
fi

# ---------------------------------------------------------------------------------------------------------------
log "settings: workers [$WORKERS], tasks $TASKS, warm-up $WARMUP, chain $CHAIN, concurrency $CONCURRENCY per worker"
log "lease $LEASE, heartbeat $HEARTBEAT, reaper every $REAPER, sweep every $SWEEP, poll $POLL"
first_workers="${WORKERS%% *}"
if [ "$BUILD" = 1 ]; then
  log "building images (project fybench)"
  dc build api worker >&2
fi
log "starting postgres, api and $first_workers worker(s) on $API"
dc up -d --wait --wait-timeout 300 --scale "worker=$first_workers" postgres api worker >&2

ROWS=()
for w in $WORKERS; do
  log "scaling to $w worker(s)"
  dc up -d --wait --wait-timeout 300 --no-recreate --scale "worker=$w" postgres api worker >&2
  if [ "$WARMUP" -gt 0 ]; then
    log "warm-up: $WARMUP tasks"
    wait_run "$(start_run "bench-warmup-w$w" "$(independent_tasks "$WARMUP")")"
  fi
  log "throughput: $TASKS independent echo tasks"
  run="$(start_run "bench-throughput-w$w" "$(independent_tasks "$TASKS")")"
  wait_run "$run"
  IFS='|' read -r wall start tps dtps qp50 qp99 <<<"$(sql "
    SELECT round(extract(epoch FROM r.finished_at - r.created_at)::numeric, 2),
           round(extract(epoch FROM min(t.started_at) - r.created_at)::numeric, 2),
           round((count(*) / extract(epoch FROM r.finished_at - r.created_at))::numeric, 0),
           round((count(*) / extract(epoch FROM r.finished_at - min(t.started_at)))::numeric, 0),
           round(percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM t.started_at - t.available_at) * 1000)::numeric, 0),
           round(percentile_cont(0.99) WITHIN GROUP (ORDER BY extract(epoch FROM t.started_at - t.available_at) * 1000)::numeric, 0)
    FROM run r JOIN task_instance t ON t.run_id = r.id
    WHERE r.id = '$run' GROUP BY r.id")"
  ptps="-"
  if [ "$PARALLEL_RUNS" -gt 0 ]; then
    per=$(( (TASKS + PARALLEL_RUNS - 1) / PARALLEL_RUNS ))
    log "throughput: $PARALLEL_RUNS concurrent runs of $per tasks"
    register "bench-parallel-w$w" "$(independent_tasks "$per")"
    ids=()
    for ((i = 0; i < PARALLEL_RUNS; i++)); do ids+=("$(new_run "bench-parallel-w$w")"); done
    for id in "${ids[@]}"; do wait_run "$id"; done
    in_list="'$(printf '%s' "${ids[*]}" | sed "s/ /','/g")'"
    ptps="**$(sql "
      SELECT round((count(*) / extract(epoch FROM max(r.finished_at) - min(r.created_at)))::numeric, 0)
      FROM run r JOIN task_instance t ON t.run_id = r.id WHERE r.id IN ($in_list)")**"
  fi
  cp50="-"; cp99="-"
  if [ "$CHAIN" -gt 1 ]; then
    log "claim latency probe: chain of $CHAIN tasks"
    crun="$(start_run "bench-chain-w$w" "$(chain_tasks "$CHAIN")")"
    wait_run "$crun"
    # The root's available_at is the run creation, so only promoted tasks (c1..) count.
    IFS='|' read -r cp50 cp99 <<<"$(sql "
      SELECT round(percentile_cont(0.5) WITHIN GROUP (ORDER BY ms)::numeric, 0),
             round(percentile_cont(0.99) WITHIN GROUP (ORDER BY ms)::numeric, 0)
      FROM (SELECT extract(epoch FROM started_at - available_at) * 1000 AS ms
            FROM task_instance WHERE run_id = '$crun' AND task_key <> 'c0') s")"
  fi
  row="| $w | $((w * CONCURRENCY)) | $TASKS | $wall | $start | **$tps** | $dtps | $ptps | $qp50 / $qp99 | $cp50 / $cp99 |"
  log "result: $row"
  ROWS+=("$row")
done

RECOVERY_ROW=""
if [ "$RECOVERY" = 1 ]; then
  log "recovery: 2 workers, one sleep task of ${RECOVERY_SLEEP_MS} ms, SIGKILL the worker holding it"
  dc up -d --wait --wait-timeout 300 --no-recreate --scale worker=2 postgres api worker >&2
  rrun="$(start_run "bench-recovery" "{\"key\":\"long\",\"handler\":\"sleep\",\"input\":{\"millis\":$RECOVERY_SLEEP_MS},\"backoffMillis\":0,\"maxAttempts\":3}")"
  holder=""
  deadline=$((SECONDS + 60))
  until [ -n "$holder" ] || [ "$SECONDS" -ge "$deadline" ]; do
    holder="$(sql "SELECT worker_id FROM task_instance WHERE run_id = '$rrun' AND state = 'RUNNING'")"
    [ -n "$holder" ] || sleep 0.5
  done
  [ -n "$holder" ] || { echo "the recovery task was never claimed" >&2; exit 1; }
  victim=""
  for cid in $(dc ps -q worker); do
    host="$(docker inspect -f '{{.Config.Hostname}}' "$cid")"
    case "$holder" in "$host"-*) victim="$cid" ;; esac
  done
  [ -n "$victim" ] || { echo "no worker container matches worker id $holder" >&2; exit 1; }
  sleep 2
  log "SIGKILL worker $holder"
  docker kill -s KILL "$victim" >/dev/null
  sleep 1
  # Daemon clock, the same clock as the database container (microseconds are enough for PostgreSQL).
  killed_at="$(docker inspect -f '{{.State.FinishedAt}}' "$victim" | sed -E 's/(\.[0-9]{6})[0-9]*/\1/')"
  lease_s="$(sql "SELECT round(extract(epoch FROM lease_until - '$killed_at'::timestamptz)::numeric, 1)
                 FROM task_instance WHERE run_id = '$rrun'")"
  wait_run "$rrun"
  IFS='|' read -r reclaim_s done_s attempts new_holder <<<"$(sql "
    SELECT round(extract(epoch FROM t.started_at - '$killed_at'::timestamptz)::numeric, 1),
           round(extract(epoch FROM r.finished_at - '$killed_at'::timestamptz)::numeric, 1),
           t.attempt, t.worker_id
    FROM run r JOIN task_instance t ON t.run_id = r.id WHERE r.id = '$rrun'")"
  [ "$new_holder" != "$holder" ] || { echo "the task finished on the killed worker" >&2; exit 1; }
  RECOVERY_ROW="| $LEASE / $HEARTBEAT / $REAPER | $RECOVERY_SLEEP_MS | $lease_s | $reclaim_s | $done_s | $attempts |"
  log "recovery: reclaimed after ${reclaim_s}s, run SUCCEEDED after ${done_s}s (attempt $attempts)"
fi

# ---------------------------------------------------------------------------------------------------------------
TABLE="| Workers | Slots | Tasks | Wall (s) | First claim after (s) | Tasks/s | Tasks/s from first claim | Tasks/s, $PARALLEL_RUNS runs | Queue wait p50 / p99 (ms) | Claim latency p50 / p99 (ms) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|"
for r in "${ROWS[@]}"; do TABLE+=$'\n'"$r"; done
RTABLE=""
if [ -n "$RECOVERY_ROW" ]; then
  RTABLE="| Lease / heartbeat / reaper | Sleep task (ms) | Kill to lease expiry (s) | Kill to reclaimed (s) | Kill to run SUCCEEDED (s) | Attempts |
|---|---:|---:|---:|---:|---:|
$RECOVERY_ROW"
fi

echo
echo "$TABLE"
[ -z "$RTABLE" ] || { echo; echo "$RTABLE"; }

mkdir -p "$(dirname "$OUT")"
{
  echo "# Benchmarks"
  echo
  echo "Produced by \`bash scripts/bench.sh\` on $(date -u +%Y-%m-%d). Rerun it to get numbers for your machine;"
  echo "they depend far more on the host and on Docker than on Flowyard itself."
  echo
  echo "## Machine"
  echo
  machine
  echo
  echo "## Settings"
  echo
  echo "- Worker counts: $WORKERS (\`docker compose --scale worker=N\`), concurrency $CONCURRENCY per worker"
  echo "  (\`FLOWYARD_WORKER_CONCURRENCY\`), so slots = workers x $CONCURRENCY; pool $FYBENCH_DB_POOL_SIZE connections per worker."
  echo "- Throughput run: $TASKS independent \`echo\` tasks in one run; warm-up of $WARMUP tasks before each one."
  [ "$PARALLEL_RUNS" -eq 0 ] || echo "- Concurrent runs: the same $TASKS tasks split over $PARALLEL_RUNS runs started back to back."
  echo "- Claim latency probe: a chain of $CHAIN \`echo\` tasks, each depending on the previous one."
  echo "- Lease $LEASE, heartbeat $HEARTBEAT, reaper every $REAPER, safety sweep every $SWEEP, poll interval $POLL"
  echo "  (the defaults of \`docker-compose.yml\`)."
  echo "- One PostgreSQL 16 container with \`max_connections=400\`, otherwise default settings."
  echo
  echo "## Throughput and claim latency"
  echo
  echo "$TABLE"
  echo
  if [ -n "$RTABLE" ]; then
    echo "## Recovery after a worker crash"
    echo
    echo "$RTABLE"
    echo
  fi
  cat scripts/bench/method.md
} >"$OUT"
log "report written to $OUT"
