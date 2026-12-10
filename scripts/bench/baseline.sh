#!/usr/bin/env bash
# Gate measurement of another commit (the baseline of ADR 0009's cost gates) with the current bench files.
#   bash scripts/bench/baseline.sh main build/bench/gate-baseline.md [more bench.sh options]
# Exports <git-ref> with git archive into build/bench/baseline-src (replaced on every call), copies the current
# scripts/bench.sh and scripts/bench/ over it, applies scripts/bench/completion-timer.patch (the completion timer
# in the worker; skipped when the ref already has it) and runs bash scripts/bench.sh --gate --label baseline there.
# Reads git only (no checkout, branch or worktree). Uses compose project fybench like bench.sh itself.
set -euo pipefail

[ $# -ge 2 ] || { echo "usage: bash scripts/bench/baseline.sh <git-ref> <out.md> [bench.sh options]" >&2; exit 2; }
REF="$1"; OUT="$2"; shift 2

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
SRC="build/bench/baseline-src"
case "$OUT" in /*|[A-Za-z]:*) ;; *) OUT="$ROOT/$OUT" ;; esac

sha="$(git rev-parse --short "$REF^{commit}")"
echo "[baseline] exporting $REF ($sha) to $SRC" >&2
rm -rf "$SRC"
mkdir -p "$SRC"
# No CRLF conversion: the export is built in Linux containers and its shell scripts run in bash.
git -c core.autocrlf=false archive --format=tar "$REF" | tar -x -C "$SRC"
printf '%s (%s)\n' "$sha" "$REF" >"$SRC/.bench-ref"

cp scripts/bench.sh "$SRC/scripts/bench.sh"
mkdir -p "$SRC/scripts/bench"
cp scripts/bench/*.sh scripts/bench/*.yml scripts/bench/*.md scripts/bench/*.patch "$SRC/scripts/bench/"

if grep -q 'flowyard.task.completion' "$SRC/worker/src/main/java/dev/flowyard/worker/exec/WorkerTelemetry.java"; then
  echo "[baseline] $REF already has the completion timer" >&2
else
  echo "[baseline] applying scripts/bench/completion-timer.patch" >&2
  tmp="$(mktemp)"
  tr -d '\r' <scripts/bench/completion-timer.patch >"$tmp"
  if command -v patch >/dev/null 2>&1; then
    patch -p1 -d "$SRC" --forward --batch <"$tmp" >&2
  else
    git apply --directory="$SRC" --unsafe-paths "$tmp"
  fi
  rm -f "$tmp"
fi

cd "$SRC"
exec bash scripts/bench.sh --gate --label baseline --out "$OUT" "$@"
