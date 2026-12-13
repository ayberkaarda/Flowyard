#!/usr/bin/env bash
# Compares two gate measurements of scripts/bench.sh --gate (ADR 0009, "Hot-path cost and acceptance").
#   bash scripts/bench/compare.sh [--partial] build/bench/gate-baseline.tsv build/bench/gate-branch.tsv
# A and B may also name the .md reports; the .tsv next to them is read. Prints one line per metric with the ratio
# (or difference) of the medians and PASS / FAIL for the gated ones. Gates: Tasks/s medians >= 90 % of the
# baseline, rare-path elapsed medians <= 125 %, worker Lock share <= +2 pp and Lock + LWLock share <= +5 pp
# (8 workers, 8,000 tasks, median of the repetitions; the LWLock share alone is report only since ADR 0010, "Gate
# changes after a failed run"), history settle <= 3 s, lag p99 < 1 s. Fair scheduling (ADR 0010): tps85 /
# tps80 (>= 85 % / 80 % of the baseline), x2 (at most twice it), pp3 (at most 3 points below it) and the absolute
# kinds max:L, min:L and band:LO:HI on the branch value; the baseline's value of an absolute kind is for contrast.
# The two waiting gates have an exception (ADR 0010, "Gate changes after a failed run"): a share over its limit
# passes when the wait itself did not grow, that is when (branch - baseline wait per task) / the baseline's active
# session time per task is at most 2 % (Lock) or 5 % (Lock + LWLock), and only if every throughput gate passes and
# completion.p99_ms is not above the baseline's. Anything missing or not a number: the share decides. Both results
# are always printed, and the last line counts the gates passed by absolute wait.
# A report written before wait.lock_lwlock_pct existed gets it derived from its per-repetition Lock and LWLock
# shares (their sum per repetition, then the median as gate.sh takes it), marked "derived".
#
# A gate verdict needs every gate measured: a gate of the baseline or of the known list below that the branch did
# not measure fails ("not measured"), and so does a gated value that is not a number on the branch ("n/a",
# "timeout", "empty") or, for a relative kind, on the baseline. A report whose scope is partial (bench.sh
# --fair-only, --fair-cases, --rare-only, --no-fair, --no-rare, --fair-scale) or whose branch ran another claim
# policy than fair is not a gate verdict either.
# Exit status: 0 all gates PASS; 1 a gate failed (or the comparison is partial without --partial); 2 usage.
# --partial reads a partial measurement: gates not run are listed as "not run" and the status is 3 (never 0) when
# every measured gate passes, so a partial run cannot be taken for a passing gate.
set -euo pipefail

PARTIAL=0
if [ "${1:-}" = --partial ]; then PARTIAL=1; shift; fi
[ $# -eq 2 ] || { echo "usage: bash scripts/bench/compare.sh [--partial] BASELINE BRANCH (.tsv or .md)" >&2; exit 2; }
tsv() { case "$1" in *.tsv) printf '%s' "$1" ;; *) printf '%s' "${1%.*}.tsv" ;; esac; }
A="$(tsv "$1")"; B="$(tsv "$2")"
for f in "$A" "$B"; do [ -f "$f" ] || { echo "no such file: $f" >&2; exit 2; }; done

# The gates every full measurement has, whatever its worker counts and task counts (those name the throughput
# metrics, which the baseline's report lists): metric:kind.
KNOWN="wait.lock_pct:share2 wait.lock_lwlock_pct:share5 history.settle_s:max3 history.lag_p99_s:max1
rare.wide_promotion_ms:rare rare.cancel_ms:rare rare.requeue_ms:rare
backlog.throughput:tps backlog.claim_p99_ms:x2 spread.throughput:tps85 spread.claim_p99_ms:x2
many.throughput:tps80 many.first_claim_max_s:max:2 held.throughput:tps80 held.claim_p99_ms:max:20
f1.b_first_claim_s:max:0.5 f1.b_wait_p99_s:max:2 f1.b_finished_s:max:3 f4.convergence_s:max:1.5
f2.a_share:band:0.70:0.80 f6.utilisation_pct:pp3 f3.jain:min:0.98 f3.worst_deviation:max:0.15
f5.high_wait_p99_s:max:1 f7.utilisation_pct:pp3 f7.small_first_claim_max_s:max:0.5 f7.fallback_pct:max:1"

hdr() { sed -n "s/^# $2\t//p" "$1" | head -1; }

awk -F'\t' -v la="$(hdr "$A" label)" -v lb="$(hdr "$B" label)" -v partial="$PARTIAL" -v known="$(printf '%s' "$KNOWN" | tr '\n' ' ')" \
    -v scope_a="$(hdr "$A" scope)" -v scope_b="$(hdr "$B" scope)" -v policy_b="$(hdr "$B" claim_policy)" '
  function num(v) { return v ~ /^-?[0-9]+(\.[0-9]+)?$/ }
  function relative(k) { return k ~ /^(tps|tps85|tps80|rare|share2|share5|x2|pp3)$/ }
  function absolute(k) { return k ~ /^(max|min|band):/ || k == "max3" || k == "max1" }
  function gated(k) { return relative(k) || absolute(k) }
  # The decided gates, by metric (older reports used other kind names): Lock +2 pp, Lock + LWLock +5 pp, settle
  # <= 3 s. The LWLock share alone was a gate (share5) until gate run 5 of ADR 0010; report only now.
  function fixkind(m, k) {
    if (m == "wait.lock_pct") return "share2"
    if (m == "wait.lwlock_pct") return "info"
    if (m == "wait.lock_lwlock_pct") return "share5"
    if (m == "history.settle_s") return "max3"
    if (m == "history.lag_p99_s") return "max1"
    return k
  }
  function add(m) { if (!(m in seen)) { seen[m] = 1; order[++n] = m } }
  # Median of comma-separated repetitions as gate.sh takes it: numeric values only, the middle one, or the mean of
  # the two middle ones; "n/a" when none is numeric.
  function median(s,   v, x, c, i, j, t) {
    c = 0; split(s, v, ",")
    for (i in v) if (num(v[i])) x[++c] = v[i] + 0
    if (c == 0) return "n/a"
    for (i = 2; i <= c; i++) { t = x[i]; for (j = i - 1; j >= 1 && x[j] > t; j--) x[j + 1] = x[j]; x[j + 1] = t }
    return (c % 2) ? sprintf("%.2f", x[(c + 1) / 2]) : sprintf("%.3f", (x[c / 2] + x[c / 2 + 1]) / 2)
  }
  # Lock + LWLock share of a report that predates the metric, from the per-repetition values of the two shares.
  function derived(lk, lw,   p, q, i, np, s) {
    np = split(lk, p, ","); if (split(lw, q, ",") != np) return "n/a"
    s = ""
    for (i = 1; i <= np; i++) s = s (i > 1 ? "," : "") ((num(p[i]) && num(q[i])) ? sprintf("%.2f", p[i] + q[i]) : "n/a")
    return median(s)
  }
  # True when every repetition of a comma-separated list is a number (a median would hide a missing one).
  function allnum(s,   v, i, c) { c = split(s, v, ","); for (i = 1; i <= c; i++) if (!num(v[i])) return 0; return c > 0 }
  function reps(s,   v) { return split(s, v, ",") }
  # Why the figures of metric m cannot be used, or "".
  function unusable(m) {
    if (!(m in va_)) return "baseline report has no " m
    if (!(m in vb_)) return "branch report has no " m
    if (!allnum(va_[m])) return "baseline " m " is not a number in every repetition"
    if (!allnum(vb_[m])) return "branch " m " is not a number in every repetition"
    if (reps(va_[m]) != reps(va_["wait.samples"])) return "baseline " m " lacks repetitions"
    if (reps(vb_[m]) != reps(vb_["wait.samples"])) return "branch " m " lacks repetitions"
    return ""
  }
  # Verdict of a waiting gate: share difference d against pp points, then the exception on the wait itself.
  function waiting(m, d, pp,   w, why, rel, abs_) {
    w = (m == "wait.lock_pct") ? "wait.lock_ms_per_task" : "wait.lock_lwlock_ms_per_task"
    why = unusable(w); if (why == "") why = unusable("wait.active_ms_per_task")
    if (why == "" && median(va_["wait.active_ms_per_task"]) + 0 <= 0) why = "baseline active time per task is 0"
    if (why == "") {
      rel = 100 * (mid(vb_[w]) - mid(va_[w])) / mid(va_["wait.active_ms_per_task"])
      abs_ = sprintf("absolute wait %+.2f %%, limit +%d %%", rel, pp)
    } else abs_ = "absolute wait n/a: " why
    if (d <= pp) return "PASS (share <= +" pp " pp; " abs_ ")"
    if (why == "" && rel > pp) why = "the wait itself grew"
    else if (why == "" && tpsbad != "") why = tpsbad
    else if (why == "") {
      why = unusable("completion.p99_ms")
      if (why == "" && mid(vb_["completion.p99_ms"]) > mid(va_["completion.p99_ms"])) why = "completion.p99_ms is above the baseline"
    }
    if (why == "") { byabs++; return sprintf("PASS by absolute wait (share %+.2f pp is over +%d; %s)", d, pp, abs_) }
    if (abs_ ~ /n\/a/) return sprintf("FAIL (share %+.2f pp is over +%d; %s)", d, pp, abs_)
    return sprintf("FAIL (share %+.2f pp is over +%d; %s; no exception: %s)", d, pp, abs_, why)
  }
  # Median without rounding.
  function mid(s,   v, c, i, j, t) {
    c = split(s, v, ","); for (i = 1; i <= c; i++) v[i] += 0
    for (i = 2; i <= c; i++) { t = v[i]; for (j = i - 1; j >= 1 && v[j] > t; j--) v[j + 1] = v[j]; v[j + 1] = t }
    return (c % 2) ? v[(c + 1) / 2] : (v[c / 2] + v[c / 2 + 1]) / 2
  }
  /^#/ || $1 == "metric" { next }
  NR == FNR { a[$1] = $3; ka[$1] = fixkind($1, $2); va_[$1] = $4; next }
  {
    add($1); kind[$1] = fixkind($1, $2); b[$1] = $3; inb[$1] = 1; vb_[$1] = $4
    if ($1 == "wait.lwlock_pct") add("wait.lock_lwlock_pct")
  }
  END {
    # Lock + LWLock share derived for a report written before gate.sh measured it.
    W = "wait.lock_lwlock_pct"
    if (!(W in a) && ("wait.lock_pct" in va_) && ("wait.lwlock_pct" in va_)) {
      a[W] = derived(va_["wait.lock_pct"], va_["wait.lwlock_pct"]); ka[W] = "share5"; dera = 1
    }
    if (!(W in inb) && ("wait.lock_pct" in vb_) && ("wait.lwlock_pct" in vb_)) {
      b[W] = derived(vb_["wait.lock_pct"], vb_["wait.lwlock_pct"]); inb[W] = 1; kind[W] = "share5"; derb = 1
    }
    # Gates of the baseline and of the known list that the branch does not have, after the branch metrics.
    for (m in ka) if (gated(ka[m]) && !(m in inb)) { add(m); kind[m] = ka[m] }
    nk = split(known, kl, /[ \n]+/)
    for (i = 1; i <= nk; i++) {
      if (kl[i] == "") continue
      m = kl[i]; sub(/:.*/, "", m); k = kl[i]; sub(/^[^:]*:/, "", k)
      if (!(m in inb)) { add(m); if (!(m in kind)) kind[m] = k }
    }
    # The first throughput gate that does not pass (or was not measured) rules the waiting exception out.
    tpsbad = ""; tpsgates = 0; byabs = 0
    for (i = 1; i <= n && tpsbad == ""; i++) {
      m = order[i]; k = kind[m]
      if (k !~ /^tps(85|80)?$/) continue
      tpsgates++; lim = (k == "tps85") ? 0.85 : (k == "tps80") ? 0.80 : 0.90
      if (!(m in inb)) tpsbad = m " was not measured"
      else if (!(m in a) || !num(a[m]) || !num(b[m]) || a[m] <= 0 || !allnum(va_[m]) || !allnum(vb_[m]))
        tpsbad = m " is not a number in every repetition"
      else if (b[m] / a[m] < lim) tpsbad = m " fails its gate"
    }
    if (tpsbad == "" && tpsgates == 0) tpsbad = "no throughput gate was measured"
    printf "%-34s %-10s %12s %12s %12s  %s\n", "metric", "kind", la, lb, "B vs A", "gate"
    fails = 0; notrun = 0; measured = 0
    for (i = 1; i <= n; i++) {
      m = order[i]; k = kind[m]; va = (m in a) ? a[m] : "-"; vb = (m in inb) ? b[m] : "-"; cmp = "-"; verdict = ""
      if (!(m in inb)) {
        # A gate the branch did not measure.
        if (partial) { verdict = "not run"; notrun++ } else verdict = "FAIL (not measured)"
      } else if (gated(k) && !num(vb)) {
        verdict = "FAIL (branch " vb ")"
      } else if (relative(k) && !num(va)) {
        verdict = "FAIL (baseline " va ")"
      } else if (k == "tps" || k == "tps85" || k == "tps80" || k == "rare" || k == "info") {
        if (num(va) && num(vb) && va != 0) cmp = sprintf("%.1f %%", 100 * vb / va)
        if (k == "tps")  verdict = (vb / va >= 0.90) ? "PASS (>= 90 %)" : "FAIL (>= 90 %)"
        if (k == "tps85") verdict = (vb / va >= 0.85) ? "PASS (>= 85 %)" : "FAIL (>= 85 %)"
        if (k == "tps80") verdict = (vb / va >= 0.80) ? "PASS (>= 80 %)" : "FAIL (>= 80 %)"
        if (k == "rare") verdict = (vb / va <= 1.25) ? "PASS (<= 125 %)" : "FAIL (<= 125 %)"
      } else if (k == "share2" || k == "share5") {
        pp = (k == "share2") ? 2 : 5
        cmp = sprintf("%+.2f pp", vb - va)
        verdict = waiting(m, vb - va, pp)
      } else if (k == "x2") {
        # Fair scheduling (ADR 0010): a claim latency at most twice that of the baseline (plain claim) on the same host.
        if (va != 0) cmp = sprintf("%.1f %%", 100 * vb / va)
        verdict = ((vb <= 2 * va) ? "PASS" : "FAIL") " (<= 200 %)"
      } else if (k == "pp3") {
        # Fair scheduling (ADR 0010): a utilisation at most 3 percentage points below the baseline.
        cmp = sprintf("%+.2f pp", vb - va)
        verdict = ((va - vb <= 3) ? "PASS" : "FAIL") " (>= -3 pp)"
      } else if (k ~ /^(max|min|band):/) {
        # Absolute fair-scheduling gates, on the branch value alone (gate.sh evaluates them too).
        split(k, g, ":")
        ok = (g[1] == "max") ? (vb <= g[2]) : (g[1] == "min") ? (vb >= g[2]) : (vb >= g[2] && vb <= g[3])
        verdict = (ok ? "PASS" : "FAIL") " (" k ")"
      } else if (k == "max3" || k == "max1") {
        verdict = ((k == "max3" ? vb <= 3 : vb < 1) ? "PASS" : "FAIL") (k == "max3" ? " (<= 3 s)" : " (< 1 s)")
      }
      if (verdict ~ /^FAIL/) fails++
      if (verdict ~ /^(PASS|FAIL)/) measured++
      printf "%-34s %-10s %12s %12s %12s  %s\n", m, k, va, vb, cmp, verdict
    }
    printf "\n"
    if (dera || derb) printf "%s derived from the per-repetition Lock and LWLock shares of the %s\n", W,
      (dera && derb) ? "baseline and the branch" : dera ? "baseline" : "branch"
    if (policy_b != "" && policy_b != "fair") {
      printf "branch measured with claim policy \"%s\", not fair: not a gate verdict\n", policy_b; fails++
    }
    part = (scope_a ~ /^partial/ || scope_b ~ /^partial/)
    if (part) printf "partial measurement (baseline: %s; branch: %s)\n", scope_a, scope_b
    exc = byabs ? sprintf(" (%d by absolute wait although the share is over its limit)", byabs) : ""
    if (fails) { printf "%d gate(s) FAILED%s\n", fails, byabs ? "; of the others " byabs " passed only by absolute wait" : ""; exit 1 }
    if (partial || part) {
      printf "PARTIAL: %d measured gate(s) PASS%s, %d gate(s) not run; not a gate verdict%s\n", measured, exc, notrun,
        partial ? "" : " (rerun the full gate, or pass --partial to read it)"
      exit partial ? 3 : 1
    }
    printf "all %d gates PASS%s\n", measured, exc
    exit 0
  }' "$A" "$B"
