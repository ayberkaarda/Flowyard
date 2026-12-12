#!/usr/bin/env bash
# The polyglot measurements of ADR 0012, report only (B2, the hard gate, is scripts/bench.sh --gate against main):
#   B1  tasks/s of a Go-only fleet against a Java-only fleet with the same slots: 2,000 and 8,000 independent echo
#       tasks, 4 and 8 workers of 8 slots, --repeat repetitions; medians and their ratio, with a sanity floor of 0.5x.
#   B3  chain step time: a chain of --chain echo tasks on 1 worker of 8 slots per kind; for each link
#       child.finished_at - parent.finished_at (poll wait, claim, the response's hop, the handler, the complete
#       request's hop and the commit); p50 and p99 per kind.
# Both kinds poll with the same settings (200 ms, no idle backoff). Every number comes from database timestamps.
#   bash scripts/bench/polyglot.sh [--repeat N] [--tasks "2000 8000"] [--workers "4 8"] [--chain 30] [--out FILE]
set -euo pipefail

REPEAT=5
TASKS="2000 8000"
WORKERS="4 8"
CHAIN=30
OUT="build/bench/polyglot.md"
while [ $# -gt 0 ]; do
  case "$1" in
    --repeat) REPEAT="$2"; shift 2 ;;
    --tasks) TASKS="${2//,/ }"; shift 2 ;;
    --workers) WORKERS="${2//,/ }"; shift 2 ;;
    --chain) CHAIN="$2"; shift 2 ;;
    --out) OUT="$2"; shift 2 ;;
    -h|--help) sed -n '2,10p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
export FYBENCH_API_PORT="${FYBENCH_API_PORT:-18080}"
export FYBENCH_WORKER_CONCURRENCY=8
export FYBENCH_DB_POOL_SIZE=17
export FYBENCH_WORKER_POLL_INTERVAL=200ms
export FYBENCH_WORKER_MAX_POLL_INTERVAL=200ms
export FLOWYARD_API_TOKEN="${FLOWYARD_API_TOKEN:-fybench-throwaway-operator-token-0123456789}"
export FLOWYARD_WORKER_API_ENABLED=true
export FLOWYARD_HANDLERS_KNOWN=echo,sleep,fail.randomly,collect
API="http://127.0.0.1:${FYBENCH_API_PORT}"

dc() { docker compose -p fybench -f docker-compose.yml -f scripts/bench/compose.bench.yml \
  -f scripts/bench/compose.polyglot.yml --profile polyglot "$@"; }
sql() { dc exec -T postgres psql -U postgres -d flowyard -X -A -t -q -F '|' -v ON_ERROR_STOP=1 -c "$1" | tr -d '\r'; }
log() { printf '[polyglot %s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }
trap 'dc down -v --remove-orphans >/dev/null 2>&1 || true' EXIT

post() { curl -fsS -X POST -H "Authorization: Bearer $FLOWYARD_API_TOKEN" -H 'Content-Type: application/json' \
  --data-binary @- "$API$1"; }
run_of() { # name tasks-json; prints the run id
  local resp id
  printf '{"name":"%s","tasks":[%s]}' "$1" "$2" | post /workflows >/dev/null
  resp="$(printf '{}' | post "/workflows/$1/runs")"
  # sed reads its whole input: under pipefail a "| head -1" ends the script when the response lists many task ids.
  id="$(printf '%s' "$resp" | grep -o '"id" *: *"[0-9a-f-]*"' | sed -n '1s/.*"\([0-9a-f-]*\)"$/\1/p')"
  [ -n "$id" ] || { echo "could not read the run id of $1" >&2; exit 1; }
  printf '%s' "$id"
}
wait_run() {
  local id="$1" state=""
  for _ in $(seq 1 1800); do
    state="$(sql "SELECT state FROM run WHERE id = '$id'")"
    [ "$state" = SUCCEEDED ] && return 0
    case "$state" in FAILED|CANCELLED) echo "run $id ended $state" >&2; exit 1 ;; esac
    sleep 1
  done
  echo "run $id did not finish" >&2; exit 1
}
independent() { local i out=""; for ((i = 0; i < $1; i++)); do out+="${out:+,}{\"key\":\"t$i\",\"handler\":\"echo\",\"input\":{\"i\":$i}}"; done; printf '%s' "$out"; }
chain() { local i out='{"key":"c0","handler":"echo","input":{"i":0}}'; for ((i = 1; i < $1; i++)); do out+=",{\"key\":\"c$i\",\"handler\":\"echo\",\"dependsOn\":[\"c$((i - 1))\"],\"input\":{\"i\":$i}}"; done; printf '%s' "$out"; }
median() { tr ' ' '\n' | grep -E '^[0-9.]+$' | sort -g | awk '{a[NR]=$1} END {if (NR==0) {print "n/a"; exit} if (NR%2) print a[(NR+1)/2]; else printf "%.1f\n", (a[NR/2]+a[NR/2+1])/2}'; }

# Compose refuses --scale for a service that is not among those being started, so the other kind is removed first.
fleet() { # kind workers
  local service=worker other=worker-go
  [ "$1" = java ] || { service=worker-go; other=worker; }
  dc rm -sf "$other" >&2
  dc up -d --wait --wait-timeout 300 --scale "$service=$2" postgres api "$service" >&2
}

log "building images"
dc build api worker worker-go >&2
declare -A TPS=()
CHAIN_ROWS=""
for kind in java go; do
  for w in $WORKERS; do
    fleet "$kind" "$w"
    wait_run "$(run_of "warm-$kind-$w-$RANDOM" "$(independent 2000)")"
    for n in $TASKS; do
      values=""
      for ((r = 1; r <= REPEAT; r++)); do
        id="$(run_of "b1-$kind-$w-$n-$r-$RANDOM" "$(independent "$n")")"
        wait_run "$id"
        tps="$(sql "SELECT round($n / extract(epoch FROM finished_at - created_at)::numeric, 1) FROM run WHERE id = '$id'")"
        values+=" $tps"
        log "$kind, $w workers, $n tasks, repetition $r: $tps tasks/s"
      done
      TPS["$kind,$w,$n"]="$(echo "$values" | median)"
    done
  done
  fleet "$kind" 1
  id="$(run_of "b3-$kind-$RANDOM" "$(chain "$CHAIN")")"
  wait_run "$id"
  steps="$(sql "SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY ms)::numeric(10,1) || '|' ||
                       percentile_cont(0.99) WITHIN GROUP (ORDER BY ms)::numeric(10,1)
                FROM (SELECT extract(epoch FROM c.finished_at - p.finished_at) * 1000 AS ms
                      FROM task_instance c JOIN task_edge e ON e.run_id = c.run_id AND e.child_key = c.task_key
                      JOIN task_instance p ON p.run_id = c.run_id AND p.task_key = e.parent_key
                      WHERE c.run_id = '$id') s")"
  CHAIN_ROWS+="| $kind | ${steps%%|*} | ${steps##*|} |"$'\n'
done

mkdir -p "$(dirname "$OUT")"
{
  echo "# Polyglot worker measurements (ADR 0012, report only)"
  echo
  echo "Generated $(date -u +%Y-%m-%dT%H:%M:%SZ); $REPEAT repetitions; both kinds poll every 200 ms."
  echo
  echo "## B1: tasks/s, Go-only against Java-only (floor 0.5x)"
  echo
  echo "| Workers x 8 slots | Tasks | Java tasks/s | Go tasks/s | Go / Java | Floor |"
  echo "|---:|---:|---:|---:|---:|---|"
  floor=PASS
  for w in $WORKERS; do
    for n in $TASKS; do
      j="${TPS[java,$w,$n]}"; g="${TPS[go,$w,$n]}"
      ratio="$(awk -v a="$j" -v b="$g" 'BEGIN { if (a > 0) printf "%.2f", b / a; else print "n/a" }')"
      verdict="$(awk -v r="$ratio" 'BEGIN { print (r + 0 >= 0.5) ? "PASS" : "FAIL" }')"
      [ "$verdict" = PASS ] || floor=FAIL
      echo "| $w | $n | $j | $g | $ratio | $verdict |"
    done
  done
  echo
  echo "Sanity floor: $floor. Record the API's CPU share, worker API pool waits and database wait events beside this"
  echo "report when a real threshold is to be set (ADR 0012, Deviations). The Go workers share one credential, whose"
  echo "claims the worker API serialises cluster-wide (one claim at a time per credential), so B1 includes that cost."
  echo
  echo "## B3: chain step time (ms), $CHAIN links, 1 worker of 8 slots"
  echo
  echo "| Kind | p50 | p99 |"
  echo "|---|---:|---:|"
  printf '%s' "$CHAIN_ROWS"
} > "$OUT"
log "report: $OUT"
[ "$floor" = PASS ]
