#!/usr/bin/env bash
# Smoke test for a running compose stack: api health must be UP and web must serve 200.
set -euo pipefail

API_URL="${API_URL:-http://localhost:8080}"
WEB_URL="${WEB_URL:-http://localhost:3000}"
TIMEOUT_SECONDS="${SMOKE_TIMEOUT:-90}"

deadline=$((SECONDS + TIMEOUT_SECONDS))
health=""
until [ "$SECONDS" -ge "$deadline" ]; do
  health="$(curl -fsS "$API_URL/actuator/health" 2>/dev/null || true)"
  if printf '%s' "$health" | grep -q '"status":"UP"'; then
    echo "api health: UP"
    break
  fi
  sleep 3
done

if ! printf '%s' "$health" | grep -q '"status":"UP"'; then
  echo "api health did not reach UP within ${TIMEOUT_SECONDS}s (last: ${health:-no response})" >&2
  exit 1
fi

web_status=""
until [ "$SECONDS" -ge "$deadline" ]; do
  web_status="$(curl -s -o /dev/null -w '%{http_code}' "$WEB_URL/" || true)"
  [ "$web_status" = "200" ] && break
  sleep 3
done

if [ "$web_status" != "200" ]; then
  echo "web returned HTTP ${web_status:-none} at $WEB_URL/" >&2
  exit 1
fi
echo "web: HTTP 200"
echo "smoke test passed"
