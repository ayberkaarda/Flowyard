#!/usr/bin/env bash
# Smoke test for a running compose stack: api health must be UP, the API must refuse a request without the
# operator token and answer one with it, and web must serve 200.
set -euo pipefail

API_URL="${API_URL:-http://localhost:8080}"
# Same default as docker-compose.yml.
API_TOKEN="${FLOWYARD_API_TOKEN:-flowyard-local-dev-token-change-me}"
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

anonymous_status="$(curl -s -o /dev/null -w '%{http_code}' "$API_URL/runs?size=1" || true)"
if [ "$anonymous_status" != "401" ]; then
  echo "api answered HTTP ${anonymous_status:-none} without a token at $API_URL/runs (expected 401)" >&2
  exit 1
fi
echo "api without token: HTTP 401"

authorized_status="$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $API_TOKEN"   "$API_URL/runs?size=1" || true)"
if [ "$authorized_status" != "200" ]; then
  echo "api answered HTTP ${authorized_status:-none} with the token at $API_URL/runs (expected 200)" >&2
  exit 1
fi
echo "api with token: HTTP 200"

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
