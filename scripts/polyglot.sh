#!/usr/bin/env bash
# Starts the stack with the Go worker (ADR 0012): the worker API enabled, the handler set narrowed to what every worker
# runs, and the polyglot profile. Extra arguments go to `docker compose up` (for example --scale worker=0 for a Go-only
# fleet). Stop with: docker compose --profile polyglot down
set -euo pipefail
cd "$(dirname "$0")/.."
export FLOWYARD_WORKER_API_ENABLED=true
export FLOWYARD_HANDLERS_KNOWN="${FLOWYARD_HANDLERS_KNOWN:-echo,sleep,fail.randomly,collect}"
exec docker compose --profile polyglot up -d --build --wait "$@"
