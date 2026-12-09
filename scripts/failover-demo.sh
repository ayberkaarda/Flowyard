#!/usr/bin/env bash
# Failover demo of the control plane (ADR 0007), against the stack started with the HA override:
#
#   docker compose -f docker-compose.yml -f compose.ha.yml up -d --build --wait
#   bash scripts/failover-demo.sh
#
# 1. starts a run of examples/etl-15.json (registered as "failover-demo", sleeps x10 and no random failures, so a task
#    is surely running and the run can only end in SUCCEEDED) and reads the leader from GET /cluster;
# 2. kills (SIGKILL) a worker that holds a task, then the leader API replica: the run can only finish if the other
#    replica takes over the lease reaper;
# 3. polls /cluster through the dashboard proxy and prints the time until leaderInstanceId names the other replica
#    (expected below 2 s; the script fails above 5 s) and the new epoch;
# 4. waits for the run to succeed and prints the reclaimed task's log line ("lease expired on worker ...");
# 5. brings the killed replica back and shows it listed as standby, with the epoch unchanged.
#
# Every read is retried until the API answers JSON (a proxy error page while a dead replica is being skipped is not
# an answer), for at most READ_TIMEOUT_SECONDS; every failure ends the script with a message saying what failed.
set -euo pipefail

API_URL="${API_URL:-http://127.0.0.1:3000/api}"
API_TOKEN="${FLOWYARD_API_TOKEN:-flowyard-local-dev-token-change-me}"
COMPOSE_PROJECT="${COMPOSE_PROJECT:-flowyard}"
HANDOVER_LIMIT_MS="${HANDOVER_LIMIT_MS:-5000}"
RUN_TIMEOUT_SECONDS="${RUN_TIMEOUT_SECONDS:-180}"
READ_TIMEOUT_SECONDS="${READ_TIMEOUT_SECONDS:-30}"
EXAMPLE="$(dirname "$0")/../examples/etl-15.json"

trap 'echo "failover demo: failed at line $LINENO" >&2' ERR

fail() {
  echo "failover demo: $*" >&2
  exit 1
}

# One request. Prints the body only when it is a JSON object; prints nothing for anything else (an HTML error page of
# the proxy, a refused connection, a timeout). Never fails by itself.
request() { # method path [body]
  local method="$1" path="$2" body="${3:-}" out
  if [ -n "$body" ]; then
    out="$(curl -sS --max-time 5 -X "$method" -H "Authorization: Bearer $API_TOKEN" \
      -H 'Content-Type: application/json' --data-binary "$body" "$API_URL$path" 2>/dev/null || true)"
  else
    out="$(curl -sS --max-time 5 -X "$method" -H "Authorization: Bearer $API_TOKEN" "$API_URL$path" \
      2>/dev/null || true)"
  fi
  case "$out" in
    "{"*) printf '%s' "$out" ;;
  esac
  return 0
}

# A GET, retried until it answers JSON; fails after READ_TIMEOUT_SECONDS.
get_json() { # path
  local path="$1" out deadline=$((SECONDS + READ_TIMEOUT_SECONDS))
  while :; do
    out="$(request GET "$path")"
    if [ -n "$out" ]; then
      printf '%s' "$out"
      return 0
    fi
    if [ "$SECONDS" -ge "$deadline" ]; then
      fail "GET $path gave no JSON answer within ${READ_TIMEOUT_SECONDS} s ($API_URL)"
    fi
    sleep 0.2
  done
}

# A POST, sent once (it is not idempotent); fails when the answer is not JSON.
post_json() { # path body
  local out
  out="$(request POST "$1" "$2")"
  if [ -z "$out" ]; then
    fail "POST $1 gave no JSON answer ($API_URL)"
  fi
  printf '%s' "$out"
}

# First value of a JSON string or number field (flat extraction, enough for these responses); empty when absent.
field() { # name
  { grep -o "\"$1\":\(\"[^\"]*\"\|[0-9]*\|null\)" || true; } | head -n1 | sed -E "s/^\"$1\"://; s/^\"//; s/\"$//"
}

epoch_of() {
  { grep -o '"term":{"epoch":[0-9]*' || true; } | head -n1 | sed -E 's/.*://'
}

now_ms() { date +%s%3N; }

container_of() { # hostname (container id prefix) -> full container id of this project
  docker ps -a --filter "label=com.docker.compose.project=$COMPOSE_PROJECT" --format '{{.ID}}' \
    | { grep -m1 "^$1" || true; }
}

echo "== Cluster before =="
cluster="$(get_json /cluster)"
leader="$(printf '%s' "$cluster" | field leaderInstanceId)"
epoch="$(printf '%s' "$cluster" | epoch_of)"
replicas="$(printf '%s' "$cluster" | { grep -o '"instanceId":"[^"]*","role"' || true; } | wc -l | tr -d ' ')"
echo "leader: $leader  epoch: $epoch  replicas: $replicas"
if [ -z "$leader" ] || [ "$leader" = "null" ] || [ "$replicas" -lt 2 ]; then
  fail "need two API replicas with a leader (start the stack with compose.ha.yml)"
fi

echo "== 1. Start a run =="
definition="$(sed -E 's/"name": "etl-nightly"/"name": "failover-demo"/; s/("millis": )([0-9]+)/\1\20/g; s/"p": [0-9.]+/"p": 0/g' "$EXAMPLE")"
post_json /workflows "$definition" > /dev/null
run_id="$(post_json /workflows/failover-demo/runs '{}' | field id)"
if [ -z "$run_id" ]; then
  fail "the run was not created"
fi
echo "run: $run_id"

victim_task="" victim_worker=""
for _ in $(seq 1 100); do
  running="$(get_json "/runs/$run_id" | { grep -o '"id":"[^"]*","key":"[^"]*","taskKey":"[^"]*","handler":"[^"]*","state":"RUNNING"[^}]*"workerId":"[^"]*"' || true; } | head -n1)"
  if [ -n "$running" ]; then
    victim_task="$(printf '%s' "$running" | field id)"
    victim_worker="$(printf '%s' "$running" | field workerId)"
    break
  fi
  sleep 0.2
done
if [ -z "$victim_worker" ]; then
  fail "no running task found within 20 s"
fi
worker_container="$(container_of "${victim_worker%-*}")"
leader_container="$(container_of "$leader")"
if [ -z "$worker_container" ] || [ -z "$leader_container" ]; then
  fail "no container found for worker $victim_worker or API replica $leader in project $COMPOSE_PROJECT"
fi
echo "task $victim_task runs on worker $victim_worker (container ${worker_container:0:12})"

echo "== 2. Kill the worker, then the leader =="
docker kill "$worker_container" > /dev/null
docker kill "$leader_container" > /dev/null
killed_at="$(now_ms)"
echo "killed worker ${worker_container:0:12} and leader $leader (SIGKILL)"

echo "== 3. Handover =="
new_leader="" new_epoch="" answers=0 other=0
while :; do
  elapsed=$(( $(now_ms) - killed_at ))
  cluster="$(request GET /cluster)"
  if [ -n "$cluster" ]; then
    answers=$((answers + 1))
    candidate="$(printf '%s' "$cluster" | field leaderInstanceId)"
    if [ -n "$candidate" ] && [ "$candidate" != "null" ] && [ "$candidate" != "$leader" ]; then
      new_leader="$candidate"
      new_epoch="$(printf '%s' "$cluster" | epoch_of)"
      break
    fi
  else
    other=$((other + 1))
  fi
  if [ "$elapsed" -gt "$HANDOVER_LIMIT_MS" ]; then
    fail "no new leader after ${elapsed} ms (limit ${HANDOVER_LIMIT_MS} ms; $answers JSON answers, $other others)"
  fi
  sleep 0.05
done
handover=$(( $(now_ms) - killed_at ))
echo "new leader: $new_leader  epoch: $epoch -> $new_epoch  handover: ${handover} ms (seen through the proxy;" \
  "$answers JSON answers, $other non-JSON)"

echo "== 4. The run =="
deadline=$((SECONDS + RUN_TIMEOUT_SECONDS))
state=""
while [ "$SECONDS" -lt "$deadline" ]; do
  state="$(request GET "/runs/$run_id" | field state)"
  case "$state" in SUCCEEDED|FAILED|CANCELLED) break ;; esac
  sleep 1
done
echo "run $run_id: ${state:-no answer} ($(( ($(now_ms) - killed_at) / 1000 )) s after the kill)"
get_json "/tasks/$victim_task/logs?limit=50" \
  | { grep -o '"message":"[^"]*lease expired on worker[^"]*"' || true; } \
  | sed -E 's/^"message":"//; s/"$//; s/^/reclaimed: /'
if [ "$state" != "SUCCEEDED" ]; then
  fail "the run ended in '${state:-no answer}' within ${RUN_TIMEOUT_SECONDS} s, not SUCCEEDED"
fi

echo "== 5. The killed replica comes back =="
for _ in $(seq 1 30); do
  if [ "$(docker inspect -f '{{.State.Running}}' "$leader_container")" = "true" ]; then
    break
  fi
  sleep 1
done
if [ "$(docker inspect -f '{{.State.Running}}' "$leader_container")" != "true" ]; then
  # A container stopped with docker kill counts as stopped by hand: its restart policy does not apply.
  echo "restarting $leader (docker start)"
  docker start "$leader_container" > /dev/null
fi
docker start "$worker_container" > /dev/null
back=""
for _ in $(seq 1 120); do
  cluster="$(request GET /cluster)"
  if printf '%s' "$cluster" | grep -q "\"instanceId\":\"$leader\",\"role\":\"standby\""; then
    back="$cluster"
    break
  fi
  sleep 1
done
if [ -z "$back" ]; then
  fail "the killed replica $leader did not come back as standby within 120 s"
fi
final_epoch="$(printf '%s' "$back" | epoch_of)"
echo "$leader is back as standby; leader $(printf '%s' "$back" | field leaderInstanceId), epoch $final_epoch"
if [ "$final_epoch" != "$new_epoch" ]; then
  fail "the epoch moved again ($new_epoch -> $final_epoch)"
fi
echo "failover demo passed: handover ${handover} ms, run SUCCEEDED"
