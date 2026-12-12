#!/usr/bin/env bash
# Smoke test of the polyglot profile (ADR 0012 test 24): runs the fan-out examples on the running stack and checks
# that they succeed. With --go-only every task must have run on a remote worker (a worker id with ':'); with --mixed
# both kinds must appear across the runs. Needs curl, grep and sed.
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
  definition="$(grep -v '"\$schema"' "examples/$example.json" | sed "0,/\"name\": *\"$example\"/s//\"name\": \"$name\"/")"
  printf '%s' "$definition" | curl -fsS "${auth[@]}" -X POST "$API_URL/workflows" --data-binary @- > /dev/null
  run="$(curl -fsS "${auth[@]}" -X POST "$API_URL/workflows/$name/runs" -d '{}' \
    | grep -o '"id" *: *"[0-9a-f-]*"' | head -1 | sed 's/.*"\([0-9a-f-]*\)"$/\1/')"
  state=RUNNING
  for _ in $(seq 1 180); do
    state="$(curl -fsS "${auth[@]}" "$API_URL/runs/$run" | grep -o '"state" *: *"[A-Z_]*"' | head -1 \
      | sed 's/.*"\([A-Z_]*\)"$/\1/')"
    [ "$state" != "RUNNING" ] && [ "$state" != "PENDING" ] && break
    sleep 1
  done
  if [ "$state" != "SUCCEEDED" ]; then
    echo "$example: run $run ended $state" >&2
    exit 1
  fi
  ids="$(curl -fsS "${auth[@]}" "$API_URL/runs/$run" | grep -o '"workerId" *: *"[^"]*"' \
    | sed 's/.*: *"\([^"]*\)"$/\1/' | sort -u)"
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
