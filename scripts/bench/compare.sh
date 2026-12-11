#!/usr/bin/env bash
# Compares two gate measurements of scripts/bench.sh --gate (ADR 0009, "Hot-path cost and acceptance").
#   bash scripts/bench/compare.sh build/bench/gate-baseline.tsv build/bench/gate-branch.tsv
# A and B may also name the .md reports; the .tsv next to them is read. Prints one line per metric with the ratio
# (or difference) of the medians and PASS / FAIL for the gated ones; exits 1 when any gate fails. Gates: Tasks/s
# medians >= 90 % of the baseline, rare-path elapsed medians <= 125 %, worker Lock share <= +2 pp and LWLock share
# <= +5 pp (8 workers, 8,000 tasks, median of the repetitions), history settle <= 3 s, lag p99 < 1 s. Fair
# scheduling (ADR 0010): tps85 / tps80 (>= 85 % / 80 % of the baseline), x2 (at most twice it), pp3 (at most 3
# points below it) and the
# absolute kinds max:L, min:L and band:LO:HI on the branch value; a baseline without them reports n/a.
set -euo pipefail

[ $# -eq 2 ] || { echo "usage: bash scripts/bench/compare.sh BASELINE BRANCH (.tsv or .md)" >&2; exit 2; }
tsv() { case "$1" in *.tsv) printf '%s' "$1" ;; *) printf '%s' "${1%.*}.tsv" ;; esac; }
A="$(tsv "$1")"; B="$(tsv "$2")"
for f in "$A" "$B"; do [ -f "$f" ] || { echo "no such file: $f" >&2; exit 2; }; done

awk -F'\t' -v la="$(sed -n 's/^# label\t//p' "$A")" -v lb="$(sed -n 's/^# label\t//p' "$B")" '
  function num(v) { return v ~ /^-?[0-9]+(\.[0-9]+)?$/ }
  FNR == 1 || FNR == 2 { next }
  NR == FNR { a[$1] = $3; next }
  { order[++n] = $1; kind[$1] = $2; b[$1] = $3
    # The decided gates, by metric (older reports used other kind names): Lock +2 pp, LWLock +5 pp, settle <= 3 s.
    if ($1 == "wait.lock_pct") kind[$1] = "share2"
    if ($1 == "wait.lwlock_pct") kind[$1] = "share5"
    if ($1 == "history.settle_s") kind[$1] = "max3"
    if ($1 == "history.lag_p99_s") kind[$1] = "max1" }
  END {
    printf "%-34s %-10s %12s %12s %12s  %s\n", "metric", "kind", la, lb, "B vs A", "gate"
    fails = 0
    for (i = 1; i <= n; i++) {
      m = order[i]; k = kind[m]; va = (m in a) ? a[m] : "n/a"; vb = b[m]; cmp = "-"; verdict = ""
      if (k == "tps" || k == "tps85" || k == "tps80" || k == "rare" || k == "info") {
        if (num(va) && num(vb) && va != 0) cmp = sprintf("%.1f %%", 100 * vb / va)
        if (k == "tps")  verdict = (cmp == "-") ? "n/a" : ((vb / va >= 0.90) ? "PASS (>= 90 %)" : "FAIL (>= 90 %)")
        if (k == "tps85") verdict = (cmp == "-") ? "n/a" : ((vb / va >= 0.85) ? "PASS (>= 85 %)" : "FAIL (>= 85 %)")
        if (k == "tps80") verdict = (cmp == "-") ? "n/a" : ((vb / va >= 0.80) ? "PASS (>= 80 %)" : "FAIL (>= 80 %)")
        if (k == "rare") verdict = (cmp == "-") ? "n/a" : ((vb / va <= 1.25) ? "PASS (<= 125 %)" : "FAIL (<= 125 %)")
      } else if (k == "share2" || k == "share5") {
        pp = (k == "share2") ? 2 : 5
        if (num(va) && num(vb)) {
          cmp = sprintf("%+.2f pp", vb - va)
          verdict = ((vb - va <= pp) ? "PASS" : "FAIL") " (<= +" pp " pp)"
        } else verdict = "n/a"
      } else if (k == "x2") {
        # Fair scheduling (ADR 0010): a claim latency at most twice that of the baseline (plain claim) on the same host.
        if (num(va) && num(vb) && va != 0) {
          cmp = sprintf("%.1f %%", 100 * vb / va)
          verdict = ((vb <= 2 * va) ? "PASS" : "FAIL") " (<= 200 %)"
        } else verdict = "n/a"
      } else if (k == "pp3") {
        # Fair scheduling (ADR 0010): a utilisation at most 3 percentage points below the baseline.
        if (num(va) && num(vb)) {
          cmp = sprintf("%+.2f pp", vb - va)
          verdict = ((va - vb <= 3) ? "PASS" : "FAIL") " (>= -3 pp)"
        } else verdict = "n/a"
      } else if (k ~ /^(max|min|band):/) {
        # Absolute fair-scheduling gates, on the branch value alone (gate.sh evaluates them too).
        split(k, g, ":")
        if (num(vb)) {
          ok = (g[1] == "max") ? (vb <= g[2]) : (g[1] == "min") ? (vb >= g[2]) : (vb >= g[2] && vb <= g[3])
          verdict = (ok ? "PASS" : "FAIL") " (" k ")"
        } else if (vb == "timeout") verdict = "FAIL (incomplete)"
        else verdict = "n/a"
      } else if (k == "max3" || k == "max1") {
        lim = (k == "max3") ? 3 : 1
        if (num(vb)) verdict = ((k == "max3" ? vb <= lim : vb < lim) ? "PASS" : "FAIL") (k == "max3" ? " (<= 3 s)" : " (< 1 s)")
        else if (vb == "timeout") verdict = "FAIL (incomplete)"
        else verdict = "n/a"
      }
      if (verdict ~ /^FAIL/) fails++
      printf "%-34s %-10s %12s %12s %12s  %s\n", m, k, va, vb, cmp, verdict
    }
    printf "\n%s\n", fails ? fails " gate(s) FAILED" : "all measured gates PASS"
    exit fails ? 1 : 0
  }' "$A" "$B"
