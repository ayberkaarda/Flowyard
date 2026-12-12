#!/usr/bin/env bash
# Smoke test of the polyglot profile (ADR 0012 test 24): runs the fan-out examples on the running stack and checks
# that they succeed. With --go-only every task must have run on a remote worker (a worker id with ':'); with --mixed
# both kinds must appear across the runs. Needs curl and jq.
#   bash scripts/polyglot-smoke.sh --go-only | --mixed
set -euo pipefail
cd "$(dirname "$0")/.."

MODE="${1:---go-only}"
API_URL="${API_URL:-http://localhost:8080}"
API_TOKEN="${FLOWYARD_API_TOKEN:-flowyard-local-dev-token-change-me}"
auth=(-H "Authorization: Bearer $API_TOKEN" -H "Content-Type: application/json")
workers=""

for example in fanout-thumbnails fanout-wide-200; do
  name="${example}-smoke-$RANDOM$RANDOM"
  jq --arg name "$name" 'del(."$schema") | .name = $name' "examples/$example.json" > "/tmp/$name.json"
  curl -fsS "${auth[@]}" -X POST "$API_URL/workflows" --data-binary "@/tmp/$name.json" > /dev/null
  run="$(curl -fsS "${auth[@]}" -X POST "$API_URL/workflows/$name/runs" -d '{}' | jq -r .id)"
  state=RUNNING
  for _ in $(seq 1 180); do
    state="$(curl -fsS "${auth[@]}" "$API_URL/runs/$run" | jq -r .state)"
    [ "$state" != "RUNNING" ] && [ "$state" != "PENDING" ] && break
    sleep 1
  done
  if [ "$state" != "SUCCEEDED" ]; then
    echo "$example: run $run ended $state" >&2
    exit 1
  fi
  ids="$(curl -fsS "${auth[@]}" "$API_URL/runs/$run" | jq -r '.tasks[].workerId // empty' | sort -u)"
  workers="$workers"$'\n'"$ids"
  echo "$example: SUCCEEDED on $(echo "$ids" | wc -l) worker(s)"
done

remote="$(echo "$workers" | grep -c ':' || true)"
local="$(echo "$workers" | grep -v '^$' | grep -vc ':' || true)"
case "$MODE" in
  --go-only)
    if [ "$local" -ne 0 ] || [ "$remote" -eq 0 ]; then
      echo "expected only remote workers, got:$workers" >&2
      exit 1
    fi ;;
  --mixed)
    if [ "$local" -eq 0 ] || [ "$remote" -eq 0 ]; then
      echo "expected both kinds of worker, got:$workers" >&2
      exit 1
    fi ;;
  *) echo "usage: $0 --go-only | --mixed" >&2; exit 2 ;;
esac
echo "polyglot smoke test passed ($MODE)"
