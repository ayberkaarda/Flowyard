# Gate mode of scripts/bench.sh (ADR 0009, "Hot-path cost and acceptance"). Sourced by bench.sh after its helpers
# (dc, sql, log, register, new_run, start_run, wait_run, independent_tasks, machine) are defined; run it with
#   bash scripts/bench.sh --gate --label baseline --out build/bench/gate-baseline.md
# It writes the Markdown report to --out and the machine-readable medians next to it (same name, .tsv), which
# scripts/bench/compare.sh reads.

# Median of the numeric words on stdin; "n/a" when there is none.
median() {
  tr ' ' '\n' | { grep -E '^-?[0-9]+(\.[0-9]+)?$' || true; } | sort -g |
    awk '{ a[NR] = $1 } END {
      if (NR == 0) { print "n/a"; exit }
      if (NR % 2) print a[(NR + 1) / 2]; else printf "%.3f\n", (a[NR / 2] + a[NR / 2 + 1]) / 2 }'
}

declare -A GVALS=()   # metric -> space separated values, one per repetition
declare -A GKIND=()   # metric -> gate kind (see compare.sh)
GORDER=()

# Median of a metric's repetitions; "timeout" when any repetition timed out and "empty" when any had no window to
# measure (gates that must fail, not repetitions to drop).
gmedian() { # metric
  case " ${GVALS[$1]} " in
    *" timeout "*) echo timeout ;;
    *" empty "*) echo empty ;;
    *) printf '%s' "${GVALS[$1]}" | median ;;
  esac
}

gadd() { # metric kind value
  if [ -z "${GKIND[$1]+x}" ]; then GKIND[$1]="$2"; GORDER+=("$1"); fi
  GVALS[$1]+="${GVALS[$1]:+ }$3"
}

psql_script() { # extra psql args...; script on stdin, unaligned output without headers
  dc exec -T postgres psql -U postgres -d flowyard -X -A -t -q -F '|' -v ON_ERROR_STOP=1 "$@" -f - | tr -d '\r'
}

has_history() { [ "$(sql "SELECT to_regclass('public.run_history_meta') IS NOT NULL")" = t ]; }

# Bucket counts of flowyard_task_completion_seconds summed over every worker container: "le count" lines.
completion_buckets() {
  local cid
  for cid in $(dc ps -q worker); do
    docker exec "$cid" curl -fsS "http://localhost:${FYBENCH_WORKER_MGMT_PORT:-9465}/actuator/prometheus" 2>/dev/null |
      grep '^flowyard_task_completion_seconds_bucket' || true
  done | awk '{
      if (match($0, /le="[^"]*"/)) {
        le = substr($0, RSTART + 4, RLENGTH - 5); if (le == "+Inf") le = "1e308"
        sum[le] += $NF
      } }
    END { for (le in sum) print le, sum[le] }' | sort -g
}

# p50 and p99 in ms (histogram_quantile style interpolation) of the bucket delta between two snapshots.
completion_quantiles() { # before-file after-file
  awk 'NR == FNR { before[$1] = $2; next } { print $1, $2 - before[$1] }' "$1" "$2" |
    awk '{ le[NR] = $1; c[NR] = $2 } END {
      total = c[NR]
      if (NR == 0 || total <= 0) { print "n/a|n/a|0"; exit }
      split("0.5 0.99", qs, " ")
      for (k = 1; k <= 2; k++) {
        rank = qs[k] * total; prev = 0; prevc = 0; v = "n/a"
        for (i = 1; i <= NR; i++) {
          if (c[i] >= rank) {
            if (le[i] + 0 >= 1e300) { v = prev * 1000 }
            else if (c[i] == prevc) { v = le[i] * 1000 }
            else { v = (prev + (le[i] - prev) * (rank - prevc) / (c[i] - prevc)) * 1000 }
            break
          }
          prev = le[i]; prevc = c[i]
        }
        out[k] = (v == "n/a") ? v : sprintf("%.2f", v)
      }
      printf "%s|%s|%d\n", out[1], out[2], total }'
}

# Samples pg_stat_activity every 100 ms while the run of workflow $1 exists and is not finished. One psql session,
# committing every tick so it holds no snapshot. Prints "ticks|active samples|Lock %|LWLock %|Lock + LWLock %".
sample_waits() { # workflow name
  psql_script <<SQL
CREATE TEMP TABLE bench_tick (tick int);
CREATE TEMP TABLE bench_sample (tick int, wait_type text, wait_name text);
DO \$\$
DECLARE
  n int := 0;
  st text;
  next_at timestamptz := clock_timestamp();
  deadline timestamptz := clock_timestamp() + make_interval(secs => $RUN_TIMEOUT);
BEGIN
  LOOP
    SELECT r.state INTO st FROM run r JOIN workflow_def d ON d.id = r.workflow_def_id WHERE d.name = '$1' LIMIT 1;
    EXIT WHEN st IN ('SUCCEEDED', 'FAILED', 'CANCELLED') OR clock_timestamp() > deadline;
    IF st IS NOT NULL THEN
      n := n + 1;
      PERFORM pg_stat_clear_snapshot();
      INSERT INTO bench_tick VALUES (n);
      INSERT INTO bench_sample
        SELECT n, coalesce(wait_event_type, 'CPU'), coalesce(wait_event, '-') FROM pg_stat_activity
        WHERE application_name = 'flowyard-worker' AND state = 'active';
    END IF;
    COMMIT;
    next_at := greatest(next_at + interval '100 milliseconds', clock_timestamp());
    PERFORM pg_sleep(extract(epoch FROM next_at - clock_timestamp())::float8);
  END LOOP;
END \$\$;
SELECT (SELECT count(*) FROM bench_tick), count(*),
       coalesce(round(100.0 * count(*) FILTER (WHERE wait_type = 'Lock') / nullif(count(*), 0), 2)::text, 'n/a'),
       coalesce(round(100.0 * count(*) FILTER (WHERE wait_type = 'LWLock') / nullif(count(*), 0), 2)::text, 'n/a'),
       coalesce(round(100.0 * count(*) FILTER (WHERE wait_type IN ('Lock', 'LWLock')) / nullif(count(*), 0), 2)::text,
                'n/a')
FROM bench_sample;
-- Last, for reading only: the gates' line above is already out if this fails.
SELECT 'names ' || coalesce(string_agg(wait_type || ':' || wait_name || ' ' || pct || '%', ', ' ORDER BY pct DESC, wait_name), 'n/a')
FROM (SELECT wait_type, wait_name, round(100.0 * count(*) / sum(count(*)) OVER (), 2) AS pct FROM bench_sample
      GROUP BY 1, 2 ORDER BY count(*) DESC LIMIT 8) x;
SQL
}

# Waits until the history of run $1 (N root tasks) is complete; prints "settle s|lag p99 s|lastSeq".
history_check() { # run id, task count
  local run="$1" expected=$((2 * $2 + 2)) deadline=$((SECONDS + 60)) state=""
  while [ "$SECONDS" -lt "$deadline" ]; do
    state="$(sql "SELECT coalesce((SELECT next_seq - 1 FROM run_history_meta WHERE run_id = '$run'), -1),
                         EXISTS (SELECT 1 FROM run_history_inbox WHERE run_id = '$run')")"
    [ "$state" = "$expected|f" ] && break
    sleep 0.5
  done
  if [ "$state" != "$expected|f" ]; then
    log "history of run $run not complete after 60 s (lastSeq|inbox rows left: $state, expected $expected)"
    printf 'timeout|n/a|%s\n' "${state%%|*}"
    return
  fi
  # The history became complete when its last entry was moved: max(sequenced_at), independent of this polling.
  sql "SELECT round(extract(epoch FROM max(h.sequenced_at) - r.finished_at)::numeric, 3),
              round(percentile_cont(0.99) WITHIN GROUP (ORDER BY extract(epoch FROM h.sequenced_at - h.ts))::numeric, 3),
              $expected
       FROM run_history h JOIN run r ON r.id = h.run_id WHERE h.run_id = '$run' GROUP BY r.finished_at"
}

# One throughput run of N independent echo tasks; the probe run (largest worker count and task count) also gets
# the wait sampler, the completion timer delta, WAL and the history check.
gate_throughput() { # workers tasks rep probe(0|1)
  local w="$1" n="$2" rep="$3" probe="$4" name="gate-w$1-n$2-r$3" run tps retries first
  local sfile tb ta wal0 lsn0 wal1 lsn1 spid=""
  if [ "$probe" = 1 ]; then
    sfile="$(mktemp)"; tb="$(mktemp)"; ta="$(mktemp)"
    completion_buckets >"$tb"
    IFS='|' read -r wal0 lsn0 <<<"$(sql "SELECT wal_bytes, pg_current_wal_lsn() FROM pg_stat_wal")"
    sample_waits "$name" >"$sfile" &
    spid=$!
    sleep 1   # let the sampler session start before the run exists
  fi
  run="$(start_run "$name" "$(independent_tasks "$n")")"
  wait_run "$run"
  IFS='|' read -r tps retries first <<<"$(sql "
    SELECT round((count(*) / extract(epoch FROM r.finished_at - r.created_at))::numeric, 1),
           count(*) FILTER (WHERE t.attempt > 1),
           round(extract(epoch FROM min(t.started_at) - r.created_at)::numeric, 3)
    FROM run r JOIN task_instance t ON t.run_id = r.id WHERE r.id = '$run' GROUP BY r.id")"
  gadd "first_claim_s.w$w.n$n" info "$first"
  [ "$retries" = 0 ] || log "warning: $retries task(s) of run $run were retried (the gate expects none; discard this repetition)"
  gadd "throughput.w$w.n$n" tps "$tps"
  log "w$w n$n rep $rep: $tps tasks/s"
  [ "$probe" = 1 ] || return 0

  wait "$spid" || log "the wait sampler failed"
  local ticks active lock lwlock locks
  IFS='|' read -r ticks active lock lwlock locks <<<"$(grep -v '^names ' "$sfile" | tail -1)"
  # Gates: Lock share and Lock + LWLock share. The LWLock share alone is report only: at the commit ceiling it
  # rises whenever Lock waits fall (ADR 0010, "Gate changes after a failed run").
  gadd "wait.lock_pct" share2 "${lock:-n/a}"
  gadd "wait.lwlock_pct" info "${lwlock:-n/a}"
  gadd "wait.lock_lwlock_pct" share5 "${locks:-n/a}"
  gadd "wait.samples" info "${active:-n/a}"
  # The waits themselves, in ms of session time per task: samples x the real sampling interval (run time / ticks) /
  # tasks. compare.sh needs them when a share is over its limit; "n/a" there means the share decides.
  local per_active per_lock per_locks
  read -r per_active per_lock per_locks <<<"$(awk -v t="${ticks:-}" -v a="${active:-}" -v l="${lock:-}" -v b="${locks:-}" \
    -v n="$n" -v tps="$tps" 'function num(v) { return v ~ /^[0-9]+(\.[0-9]+)?$/ }
    BEGIN {
      if (!(num(t) && num(a) && num(l) && num(b) && num(tps)) || t <= 0 || a <= 0 || tps <= 0) { print "n/a n/a n/a"; exit }
      ms = a * (1000 * n / tps / t) / n; printf "%.3f %.4f %.4f\n", ms, ms * l / 100, ms * b / 100 }')"
  gadd "wait.ticks" info "${ticks:-n/a}"
  gadd "wait.active_ms_per_task" info "$per_active"
  gadd "wait.lock_ms_per_task" info "$per_lock"
  gadd "wait.lock_lwlock_ms_per_task" info "$per_locks"
  log "waits: $ticks ticks, $active active samples, Lock ${lock}%, LWLock ${lwlock}%, Lock + LWLock ${locks}%"
  log "wait $(grep '^names ' "$sfile" || echo 'names n/a')"   # the gates need only the types; the names are for reading

  local hist="n/a|n/a|n/a" settle lag lastseq
  if has_history; then hist="$(history_check "$run" "$n")"; fi
  IFS='|' read -r settle lag lastseq <<<"$hist"
  gadd "history.settle_s" max3 "$settle"
  gadd "history.lag_p99_s" max1 "$lag"
  [ "$lastseq" = n/a ] || log "history: lastSeq $lastseq, complete ${settle}s after finish, lag p99 ${lag}s"

  sleep 2   # pg_stat_wal is flushed by each backend at most once a second
  completion_buckets >"$ta"
  local p50 p99 count
  if [ -s "$tb" ] || [ -s "$ta" ]; then
    IFS='|' read -r p50 p99 count <<<"$(completion_quantiles "$tb" "$ta")"
  else
    p50="n/a"; p99="n/a"; count=0
  fi
  gadd "completion.p50_ms" info "$p50"
  gadd "completion.p99_ms" info "$p99"
  log "completion transaction: p50 $p50 ms, p99 $p99 ms over $count completions"

  IFS='|' read -r wal1 lsn1 <<<"$(sql "SELECT wal_bytes, pg_current_wal_lsn() FROM pg_stat_wal")"
  gadd "wal.bytes_per_task" info "$(awk -v a="$wal0" -v b="$wal1" -v n="$n" 'BEGIN { printf "%.0f", (b - a) / n }')"
  gadd "wal.lsn_bytes_per_task" info "$(sql "SELECT round(pg_wal_lsn_diff('$lsn1', '$lsn0') / $n)")"
  if has_history; then
    gadd "history.inbox_dead_tup" info "$(sql "SELECT n_dead_tup FROM pg_stat_user_tables WHERE relname = 'run_history_inbox'")"
  else
    gadd "history.inbox_dead_tup" info "n/a"
  fi
  rm -f "$sfile" "$tb" "$ta"
}

gate_parallel() { # workers rep
  local w="$1" rep="$2" per ids=() id in_list tps i
  per=$(( (PARALLEL_TASKS + PARALLEL_RUNS - 1) / PARALLEL_RUNS ))
  register "gate-par-w$w-r$rep" "$(independent_tasks "$per")"
  for ((i = 0; i < PARALLEL_RUNS; i++)); do ids+=("$(new_run "gate-par-w$w-r$rep")"); done
  for id in "${ids[@]}"; do wait_run "$id"; done
  in_list="'$(printf '%s' "${ids[*]}" | sed "s/ /','/g")'"
  tps="$(sql "SELECT round((count(*) / extract(epoch FROM max(r.finished_at) - min(r.created_at)))::numeric, 1)
              FROM run r JOIN task_instance t ON t.run_id = r.id WHERE r.id IN ($in_list)")"
  gadd "throughput.w$w.runs$PARALLEL_RUNS" tps "$tps"
  log "w$w $PARALLEL_RUNS runs x $per rep $rep: $tps tasks/s"
}

# ---- Rare paths: fixture rows inserted directly, then the statements of the Java code in one timed transaction.

# Creates the three fixture runs of one repetition; prints "wide_run|wide_parent|wide_token|cancel_run|
# cancel_root|requeue_run|requeue_root|meta". The wide run: parent "p" RUNNING (lease far ahead, so the reaper
# leaves it), RARE_CHILDREN PENDING children. The cancel run: RUNNING, root RUNNING and RARE_TASKS - 1 PENDING
# children. The requeue run: FAILED, root DEAD with its dead-letter row and RARE_TASKS - 1 UPSTREAM_FAILED
# children. With ADR 0009's tables present each run also gets its run_history_meta row (RARE_META=1), as a run
# created by the API would.
rare_fixtures() { # rep
  psql_script -v rep="$1" -v children="$RARE_CHILDREN" -v tasks="$RARE_TASKS" -v meta="$RARE_META" <<'SQL'
INSERT INTO workflow_def (name, version, definition) VALUES ('bench-rare-fixture', 1, '{"tasks":[]}')
ON CONFLICT DO NOTHING;
SELECT id AS wf FROM workflow_def WHERE name = 'bench-rare-fixture' AND version = 1 \gset
CREATE FUNCTION pg_temp.bench_meta(r uuid, enabled boolean) RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
  IF NOT enabled OR to_regclass('public.run_history_meta') IS NULL THEN RETURN false; END IF;
  EXECUTE 'INSERT INTO run_history_meta (run_id, max_entries) VALUES ($1, 1000000000) ON CONFLICT DO NOTHING' USING r;
  RETURN true;
END $$;

-- (a) wide promotion
BEGIN;
INSERT INTO run (workflow_def_id, state) VALUES (:'wf', 'RUNNING') RETURNING id AS wide_run \gset
SELECT pg_temp.bench_meta(:'wide_run', :meta = 1) AS has_meta \gset
INSERT INTO task_instance (run_id, task_key, handler, state, attempt, lease_token, lease_until, worker_id,
                           started_at, input)
VALUES (:'wide_run', 'p', 'echo', 'RUNNING', 1, gen_random_uuid(), now() + interval '1 day', 'bench-fixture',
        now(), '{}')
RETURNING id AS wide_parent, lease_token AS wide_token \gset
INSERT INTO task_instance (run_id, task_key, handler, state, input)
SELECT :'wide_run', 'c' || i, 'echo', 'PENDING', jsonb_build_object('i', i) FROM generate_series(1, :children) i;
INSERT INTO task_edge (run_id, parent_key, child_key)
SELECT :'wide_run', 'p', 'c' || i FROM generate_series(1, :children) i;
COMMIT;

-- (b) cancel
BEGIN;
INSERT INTO run (workflow_def_id, state) VALUES (:'wf', 'RUNNING') RETURNING id AS cancel_run \gset
SELECT pg_temp.bench_meta(:'cancel_run', :meta = 1) AS ignored \gset
INSERT INTO task_instance (run_id, task_key, handler, state, attempt, lease_token, lease_until, worker_id,
                           started_at, input)
VALUES (:'cancel_run', 't0', 'echo', 'RUNNING', 1, gen_random_uuid(), now() + interval '1 day', 'bench-fixture',
        now(), '{}')
RETURNING id AS cancel_root \gset
INSERT INTO task_instance (run_id, task_key, handler, state, input)
SELECT :'cancel_run', 't' || i, 'echo', 'PENDING', jsonb_build_object('i', i) FROM generate_series(1, :tasks - 1) i;
INSERT INTO task_edge (run_id, parent_key, child_key)
SELECT :'cancel_run', 't0', 't' || i FROM generate_series(1, :tasks - 1) i;
COMMIT;

-- (c) dead-letter requeue
BEGIN;
INSERT INTO run (workflow_def_id, state, finished_at) VALUES (:'wf', 'FAILED', now()) RETURNING id AS requeue_run \gset
SELECT pg_temp.bench_meta(:'requeue_run', :meta = 1) AS ignored \gset
INSERT INTO task_instance (run_id, task_key, handler, state, attempt, max_attempts, error, started_at, finished_at,
                           input)
VALUES (:'requeue_run', 'd0', 'echo', 'DEAD', 3, 3, 'bench fixture', now(), now(), '{}')
RETURNING id AS requeue_root \gset
INSERT INTO dead_letter (task_instance_id, reason, last_error, attempts)
VALUES (:'requeue_root', 'attempts exhausted', 'bench fixture', 3);
INSERT INTO task_instance (run_id, task_key, handler, state, finished_at, input)
SELECT :'requeue_run', 'd' || i, 'echo', 'UPSTREAM_FAILED', now(), jsonb_build_object('i', i)
FROM generate_series(1, :tasks - 1) i;
INSERT INTO task_edge (run_id, parent_key, child_key)
SELECT :'requeue_run', 'd0', 'd' || i FROM generate_series(1, :tasks - 1) i;
COMMIT;

SELECT :'wide_run', :'wide_parent', :'wide_token', :'cancel_run', :'cancel_root', :'requeue_run', :'requeue_root',
       :'has_meta';
SQL
}

# Before each timed transaction: the sequencer (when present) has drained, then a checkpoint, so every path
# starts from the same state (full-page images on first touch, no leftover inbox work).
rare_settle() {
  if has_history; then
    local deadline=$((SECONDS + 60))
    until [ "$(sql "SELECT EXISTS (SELECT 1 FROM run_history_inbox)")" = f ] || [ "$SECONDS" -ge "$deadline" ]; do
      sleep 0.5
    done
  fi
  sql "CHECKPOINT" >/dev/null
}

# Runs the timed script on stdin; prints "elapsed ms|check" (sum of \timing over BEGIN..COMMIT, and the
# verification line printed after it).
rare_timed() { # psql args...
  local out
  out="$(psql_script "$@")"
  awk -F'|' '/^Time: / { split($0, t, " "); ms += t[2]; next } /^CHECK/ { check = $0 }
    END { printf "%.2f|%s\n", ms, check }' <<<"$out"
}

# The text of statement $1 of the tree under test (a text block of ExecutionSql.java) with its named parameters
# bound to psql variables: a baseline is measured with its own statements, not with a copy of the branch's.
java_sql() { # constant name
  local file=common/src/main/java/dev/flowyard/common/execution/ExecutionSql.java text
  text="$(tr -d '\r' <"$file" | awk -v n="$1" '
    !on && $0 ~ ("String " n " = \"\"\"$") { on = 1; next }
    on { last = sub(/""";$/, ""); print; if (last) exit }')"
  [ -n "$text" ] || { echo "statement $1 not found in $file" >&2; return 1; }
  printf '%s;\n' "$text" | sed -E -e "s/:runId\b/:'run'/g" -e "s/:taskKey\b/:'key'/g" -e "s/:leaseToken\b/:'token'/g" \
    -e "s/:output\b/:'output'/g" -e "s/:id\b/:'id'/g"
}

# (a) TaskStore.succeed without fan-out: LOCK_COMPLETION, COMPLETE_SUCCEEDED, PROMOTE_CHILDREN.
rare_wide() { # run parent token
  local lock complete promote
  # Callers run this in $(...), where set -e is off: without the returns the transaction would be timed without the
  # statement that could not be read.
  lock="$(java_sql LOCK_COMPLETION)" || return 1
  complete="$(java_sql COMPLETE_SUCCEEDED)" || return 1
  promote="$(java_sql PROMOTE_CHILDREN)" || return 1
  rare_timed -v run="$1" -v id="$2" -v token="$3" -v key=p -v output='{"echo":true}' <<SQL
\\o /dev/null
\\timing on
BEGIN;
$lock
$complete
$promote
COMMIT;
\\timing off
\\o
SELECT 'CHECK', count(*) FILTER (WHERE state = 'READY') || ' promoted, parent '
                || coalesce(max(state) FILTER (WHERE task_key = :'key'), 'missing')
FROM task_instance WHERE run_id = :'run';
SQL
}

# (b) RunCancellation.cancel: LOCK_RUN, state read, LOCK_UNFINISHED_TASKS, FINISH_RUN_IF_SUCCEEDED, CANCEL_TASKS,
# the log line of the RUNNING task (INSERT_LOG_LOCKED), CANCEL_RUN.
rare_cancel() { # run root
  rare_timed -v run="$1" -v root="$2" <<'SQL'
\o /dev/null
\timing on
BEGIN;
SELECT set_config('flowyard.history_cause', 'CANCEL', true);
SELECT id FROM run WHERE id = :'run' FOR NO KEY UPDATE;
SELECT state FROM run WHERE id = :'run';
SELECT id, state, attempt, worker_id FROM task_instance
WHERE run_id = :'run' AND state IN ('PENDING', 'READY', 'RUNNING', 'FAILED_RETRYABLE')
ORDER BY id
FOR UPDATE;
UPDATE run r
SET state = 'SUCCEEDED', finished_at = now()
WHERE r.id = :'run' AND r.state = 'RUNNING'
  AND NOT EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state <> 'SUCCEEDED');
UPDATE task_instance
SET state = 'CANCELLED', lease_token = NULL, lease_until = NULL, updated_at = now()
WHERE run_id = :'run' AND state IN ('PENDING', 'READY', 'RUNNING', 'FAILED_RETRYABLE');
INSERT INTO task_log (task_instance_id, attempt, level, message)
VALUES (:'root', 1, 'WARN', 'attempt 1 cancelled while running on worker bench-fixture; the worker stops the '
        || 'handler at its next heartbeat and discards its result, but a side effect already under way may still '
        || 'complete');
UPDATE run SET state = 'CANCELLED', finished_at = now()
WHERE id = :'run' AND state IN ('PENDING', 'RUNNING');
COMMIT;
\timing off
\o
SELECT 'CHECK', (SELECT state FROM run WHERE id = :'run') || ', '
       || count(*) FILTER (WHERE state = 'CANCELLED') || ' cancelled' FROM task_instance WHERE run_id = :'run';
SQL
}

# (c) DeadLetters.requeue: TASK_RUN, LOCK_RUN, LOCK_OPEN_TASKS, state read, LOCK_DEAD_LETTERED, REQUEUE_TASK,
# DELETE_DEAD_LETTER, RESET_UPSTREAM_FAILED_DESCENDANTS, UPSTREAM_FAILED_RUN (until 0: once here), REOPEN_RUN,
# INSERT_LOG_LOCKED, the two reads after it.
rare_requeue() { # run root
  rare_timed -v run="$1" -v task="$2" <<'SQL'
\o /dev/null
\timing on
BEGIN;
SELECT set_config('flowyard.history_cause', 'REQUEUE', true);
SELECT t.run_id, r.state AS run_state
FROM task_instance t JOIN run r ON r.id = t.run_id
WHERE t.id = :'task';
SELECT id FROM run WHERE id = :'run' FOR NO KEY UPDATE;
SELECT id FROM task_instance
WHERE run_id = :'run' AND state <> 'SUCCEEDED'
ORDER BY id
FOR NO KEY UPDATE;
SELECT state FROM run WHERE id = :'run';
SELECT t.task_key, t.attempt FROM task_instance t
WHERE t.id = :'task' AND t.state = 'DEAD'
  AND EXISTS (SELECT 1 FROM dead_letter d WHERE d.task_instance_id = t.id)
FOR UPDATE;
UPDATE task_instance
SET state = 'READY', attempt = 0, release_count = 0, available_at = now(), error = NULL, output = NULL,
    lease_until = NULL, lease_token = NULL, worker_id = NULL, updated_at = now()
WHERE id = :'task' AND state = 'DEAD';
DELETE FROM dead_letter WHERE task_instance_id = :'task';
WITH RECURSIVE descendants(task_key) AS (
    SELECT e.child_key FROM task_edge e WHERE e.run_id = :'run' AND e.parent_key = 'd0'
    UNION
    SELECT e.child_key FROM task_edge e JOIN descendants d ON e.parent_key = d.task_key
    WHERE e.run_id = :'run')
UPDATE task_instance t
SET state = 'PENDING', updated_at = now()
WHERE t.run_id = :'run' AND t.state = 'UPSTREAM_FAILED'
  AND t.task_key IN (SELECT task_key FROM descendants);
UPDATE task_instance c
SET state = 'UPSTREAM_FAILED', updated_at = now()
WHERE c.run_id = :'run' AND c.state IN ('PENDING', 'READY')
  AND EXISTS (SELECT 1 FROM task_edge e
              JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
              WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                AND p.state IN ('DEAD', 'UPSTREAM_FAILED'));
UPDATE run r
SET state = 'RUNNING', finished_at = NULL
WHERE r.id = :'run' AND r.state = 'FAILED'
  AND NOT EXISTS (SELECT 1 FROM task_instance t WHERE t.run_id = r.id AND t.state = 'DEAD');
INSERT INTO task_log (task_instance_id, attempt, level, message)
VALUES (:'task', 0, 'INFO', 'requeued from the dead-letter queue after 3 attempts; attempt counter reset');
SELECT state, attempt FROM task_instance WHERE id = :'task';
SELECT state FROM run WHERE id = :'run';
COMMIT;
\timing off
\o
SELECT 'CHECK', (SELECT state FROM run WHERE id = :'run') || ', '
       || count(*) FILTER (WHERE state = 'PENDING') || ' pending' FROM task_instance WHERE run_id = :'run';
SQL
}

gate_rare() { # rep
  local wr wp wt cr ct rr rt meta res
  IFS='|' read -r wr wp wt cr ct rr rt meta <<<"$(rare_fixtures "$1" | tail -1)"
  [ -n "$rt" ] || { echo "could not create the rare-path fixtures" >&2; exit 1; }
  RARE_META_USED="$meta"
  sql "VACUUM ANALYZE run, task_instance, task_edge, dead_letter" >/dev/null
  rare_settle; res="$(rare_wide "$wr" "$wp" "$wt")"
  gadd "rare.wide_promotion_ms" rare "${res%%|*}"; log "rare rep $1: wide promotion ${res%%|*} ms (${res#*|CHECK|})"
  rare_settle; res="$(rare_cancel "$cr" "$ct")"
  gadd "rare.cancel_ms" rare "${res%%|*}"; log "rare rep $1: cancel ${res%%|*} ms (${res#*|CHECK|})"
  rare_settle; res="$(rare_requeue "$rr" "$rt")"
  gadd "rare.requeue_ms" rare "${res%%|*}"; log "rare rep $1: requeue ${res%%|*} ms (${res#*|CHECK|})"
}

# ---- Fair scheduling cases (ADR 0010, "Cost gates"). Everything above is unchanged; these cases run after the
# throughput cases with the largest worker count. Gate kinds added here: "tps85" and "tps80" (branch median at least
# 85 % / 80 % of the baseline), "pp3" (at most 3 percentage points below the baseline), and the absolute kinds
# "max:LIMIT", "min:LIMIT" and "band:LO:HI", which this script evaluates itself in the report ("Absolute gates").

has_fair() { [ "$(sql "SELECT to_regclass('public.scheduling_tenant') IS NOT NULL")" = t ]; }

# Bucket counts of histogram $1 (e.g. flowyard_claim_duration_seconds) summed over every worker container.
worker_buckets() { # metric
  local cid
  for cid in $(dc ps -q worker); do
    docker exec "$cid" curl -fsS "http://localhost:${FYBENCH_WORKER_MGMT_PORT:-9465}/actuator/prometheus" 2>/dev/null |
      grep "^${1}_bucket" || true
  done | awk '{
      if (match($0, /le="[^"]*"/)) {
        le = substr($0, RSTART + 4, RLENGTH - 5); if (le == "+Inf") le = "1e308"
        sum[le] += $NF
      } }
    END { for (le in sum) print le, sum[le] }' | sort -g
}

# A counter summed over every worker container (0 when absent, as on a baseline without it).
worker_counter() { # metric
  local cid
  for cid in $(dc ps -q worker); do
    docker exec "$cid" curl -fsS "http://localhost:${FYBENCH_WORKER_MGMT_PORT:-9465}/actuator/prometheus" 2>/dev/null |
      grep "^${1} " || true
  done | awk '{ s += $NF } END { printf "%.0f\n", s }'
}

# Snapshot of the claim histogram and the fair-claim counters into directory $1 (the busy window starts or ends).
claim_snapshot() { # dir
  mkdir -p "$1"
  worker_buckets flowyard_claim_duration_seconds >"$1/claim"
  worker_counter flowyard_claim_fallbacks_total >"$1/fallbacks"
  worker_counter flowyard_claim_tail_rows_total >"$1/tail"
}

# Records the claim p50 / p99 (ms) between two snapshots of one case, and the fallback and tail counters.
claim_report() { # case before-dir after-dir p99-kind
  local p50 p99 count fb tail
  IFS='|' read -r p50 p99 count <<<"$(completion_quantiles "$2/claim" "$3/claim")"
  fb=$(( $(cat "$3/fallbacks") - $(cat "$2/fallbacks") ))
  tail=$(( $(cat "$3/tail") - $(cat "$2/tail") ))
  gadd "$1.claim_p50_ms" info "$p50"
  gadd "$1.claim_p99_ms" "$4" "$p99"
  gadd "$1.claims" info "$count"
  gadd "$1.fallbacks" info "$fb"
  gadd "$1.tail_rows" info "$tail"
  log "$1: claim p50 $p50 ms, p99 $p99 ms over $count claims; fallbacks $fb, tail rows $tail"
}

# Lanes walked by one fair claim now (EXPLAIN ANALYZE of the claim plan endpoint); n/a without fair scheduling.
lanes_walked() {
  has_fair || { echo n/a; return; }
  curl -fsS -H "Authorization: Bearer $FLOWYARD_API_TOKEN" "$API/internals/claim-plan?policy=fair" 2>/dev/null |
    grep -o '"lanesWalked" *: *[0-9]*' | grep -o '[0-9]*$' || echo n/a
}

# A run of workflow $1 (registered with one task so the definition exists) with $3 READY tasks inserted directly:
# handler $2 with input $4. The insert omits tenant and priority: on the branch the run takes the workflow name as
# tenant and the tasks the run's values (the insert triggers of V15); on the baseline the columns do not exist.
# Optional $5: a priority, set on the run (branch only). Prints the run id.
fixture_run() { # workflow handler count input [priority]
  register "$1" "{\"key\":\"seed\",\"handler\":\"echo\"}"
  local cols="" vals=""
  if [ -n "${5:-}" ] && has_fair; then cols=", priority"; vals=", $5"; fi
  # One transaction: a committed RUNNING run without its tasks would be finished by the sweep as SUCCEEDED.
  psql_script <<SQL | tail -1
BEGIN;
INSERT INTO run (id, workflow_def_id, state, params$cols)
SELECT gen_random_uuid(), d.id, 'RUNNING', '{}'$vals FROM workflow_def d WHERE d.name = '$1'
RETURNING id \gset
INSERT INTO task_instance (run_id, task_key, handler, state, attempt, max_attempts, available_at, idempotency_key,
                           input)
SELECT :'id', 't' || g, '$2', 'READY', 0, 3, clock_timestamp(), :'id' || ':t' || g, '$4'::jsonb
FROM generate_series(1, $3) g;
COMMIT;
SELECT :'id';
SQL
}

cancel_run() { # run id
  printf '{}' | api_post "/runs/$1/cancel" >/dev/null 2>&1 || true
}

wait_started() { # run id; waits for its first claim
  local deadline=$((SECONDS + 60))
  while [ "$SECONDS" -lt "$deadline" ]; do
    [ "$(sql "SELECT count(*) > 0 FROM task_instance WHERE run_id = '$1' AND started_at IS NOT NULL")" = t ] && return 0
    sleep 0.2
  done
  log "run $1 not started after 60 s"
}

# Large backlog: one run of BACKLOG_TASKS echo tasks.
gate_backlog() { # rep
  local name="gate-backlog-r$1" run before after tps
  before="$(mktemp -d)"; after="$(mktemp -d)"
  claim_snapshot "$before"
  run="$(fixture_run "$name" echo "$BACKLOG_TASKS" '{}')"
  wait_run "$run"
  claim_snapshot "$after"
  tps="$(sql "SELECT round((count(*) / extract(epoch FROM max(t.finished_at) - min(t.available_at)))::numeric, 1)
              FROM task_instance t WHERE t.run_id = '$run'")"
  gadd "backlog.throughput" tps "$tps"
  log "backlog rep $1: $BACKLOG_TASKS tasks, $tps tasks/s"
  claim_report backlog "$before" "$after" x2
  rm -rf "$before" "$after"
}

# Spread over K workflows (K runs of SPREAD_TASKS / K echo tasks, one tenant each on the branch). $3: a held
# REPEATABLE READ snapshot for the duration (1) or not (0). Prints nothing; records the case's metrics.
gate_spread() { # case runs rep held
  local case="$1" k="$2" rep="$3" held="$4" per ids=() id in_list tps i before after hpid="" lanes first
  per=$(( (SPREAD_TASKS + k - 1) / k ))
  for ((i = 0; i < k; i++)); do register "gate-$case-r$rep-$i" "$(independent_tasks "$per")"; done
  if [ "$held" = 1 ]; then
    dc exec -T postgres psql -U postgres -d flowyard -X -q -c \
      "BEGIN ISOLATION LEVEL REPEATABLE READ; SELECT count(*) FROM run; SELECT pg_sleep($RUN_TIMEOUT); COMMIT;" \
      >/dev/null 2>&1 &
    hpid=$!
    sleep 1
  fi
  before="$(mktemp -d)"; after="$(mktemp -d)"
  claim_snapshot "$before"
  # Lanes walked: the largest of samples taken while the runs are created (run creation paces the case, so the
  # backlog may be drained by the time the last run exists).
  local sample
  lanes=n/a
  for ((i = 0; i < k; i++)); do
    ids+=("$(new_run "gate-$case-r$rep-$i")")
    if (( i % 8 == 7 )); then
      sample="$(lanes_walked)"
      if [ "$sample" != n/a ] && { [ "$lanes" = n/a ] || [ "$sample" -gt "$lanes" ]; }; then lanes="$sample"; fi
    fi
  done
  for id in "${ids[@]}"; do wait_run "$id"; done
  claim_snapshot "$after"
  if [ -n "$hpid" ]; then
    sql "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE query LIKE '%pg_sleep($RUN_TIMEOUT)%'
         AND pid <> pg_backend_pid()" >/dev/null
    wait "$hpid" 2>/dev/null || true
  fi
  in_list="'$(printf '%s' "${ids[*]}" | sed "s/ /','/g")'"
  IFS='|' read -r tps first <<<"$(sql "
    SELECT round((sum(n) / extract(epoch FROM max(fin) - min(cr)))::numeric, 1), round(max(fc)::numeric, 3)
    FROM (SELECT count(*) AS n, max(t.finished_at) AS fin, r.created_at AS cr,
                 extract(epoch FROM min(t.started_at) - r.created_at) AS fc
          FROM run r JOIN task_instance t ON t.run_id = r.id WHERE r.id IN ($in_list) GROUP BY r.id) x")"
  local kind p99kind
  case "$case" in
    spread) kind=tps85; p99kind=x2 ;;
    many) kind=tps80; p99kind=info ;;
    held) kind=tps80; p99kind="max:20" ;;
  esac
  gadd "$case.throughput" "$kind" "$tps"
  [ "$case" = many ] && gadd "many.first_claim_max_s" "max:2" "$first"
  gadd "$case.lanes_walked" info "$lanes"
  log "$case rep $rep: $k runs x $per, $tps tasks/s, slowest first claim ${first}s, lanes walked $lanes"
  claim_report "$case" "$before" "$after" "$p99kind"
  if [ "$held" = 1 ]; then
    gadd "held.buffers_per_claim" info "$(curl -fsS -H "Authorization: Bearer $FLOWYARD_API_TOKEN" \
      "$API/internals/claim-plan$(has_fair && echo '?policy=fair')" 2>/dev/null |
      grep -o '"Shared Hit Blocks" *: *[0-9]*' | head -1 | grep -o '[0-9]*$' || echo n/a)"
  fi
  rm -rf "$before" "$after"
}

SLEEP_INPUT='{"millis": 100}'

# Slot-seconds of each run in the window [lo, hi] (SQL timestamps); "run|seconds" lines.
slot_seconds() { # in-list lo hi
  sql "SELECT t.run_id, round(sum(extract(epoch FROM least(t.finished_at, $3) - greatest(t.started_at, $2)))::numeric, 3)
       FROM task_instance t WHERE t.run_id IN ($1) AND t.started_at < $3 AND t.finished_at > $2
       GROUP BY t.run_id"
}

# Sets a weight on the tenant of run $1 (branch only).
set_weight() { # run weight
  has_fair || return 0
  sql "INSERT INTO scheduling_tenant (tenant, weight) SELECT tenant, $2 FROM run WHERE id = '$1'
       ON CONFLICT (tenant) DO UPDATE SET weight = EXCLUDED.weight" >/dev/null
}

wait_rest() { # in-list; waits until no task of these runs is open
  local deadline=$((SECONDS + RUN_TIMEOUT))
  while [ "$SECONDS" -lt "$deadline" ]; do
    [ "$(sql "SELECT count(*) FROM task_instance WHERE run_id IN ($1) AND state IN ('READY', 'RUNNING', 'PENDING')")" = 0 ] && return 0
    sleep 1
  done
  log "runs ($1) not at rest after ${RUN_TIMEOUT}s"
}

scaled() { awk -v n="$1" -v f="$FAIR_SCALE" 'BEGIN { v = int(n * f); print (v < 1) ? 1 : v }'; }

# F1 starvation and F4 convergence.
gate_f1() { # rep
  local a b in_list first wait99 done conv
  a="$(fixture_run "gate-f1a-r$1" sleep "$(scaled 20000)" "$SLEEP_INPUT")"
  wait_started "$a"; sleep 5
  b="$(fixture_run "gate-f1b-r$1" sleep "$(scaled 200)" "$SLEEP_INPUT")"
  wait_run "$b"
  cancel_run "$a"
  IFS='|' read -r first wait99 done <<<"$(sql "
    SELECT round(extract(epoch FROM min(t.started_at) - r.created_at)::numeric, 3),
           round(percentile_cont(0.99) WITHIN GROUP (ORDER BY extract(epoch FROM t.started_at - t.available_at))::numeric, 3),
           round(extract(epoch FROM max(t.finished_at) - r.created_at)::numeric, 3)
    FROM task_instance t JOIN run r ON r.id = t.run_id WHERE r.id = '$b' GROUP BY r.created_at")"
  # F4: the first 100 ms tick after B's creation at which B holds at least 90 % of its fair half of the slots.
  conv="$(sql "
    WITH r AS (SELECT created_at FROM run WHERE id = '$b'),
         ticks AS (SELECT g AS ts FROM r, generate_series(r.created_at, r.created_at + interval '30 s', interval '100 ms') g)
    SELECT coalesce(round(extract(epoch FROM min(k.ts) - (SELECT created_at FROM r))::numeric, 3)::text, 'timeout')
    FROM ticks k
    WHERE (SELECT count(*) FROM task_instance t WHERE t.run_id = '$b' AND t.started_at <= k.ts
             AND (t.finished_at IS NULL OR t.finished_at > k.ts)) >= 0.9 * least($((WORKER_SLOTS / 2)), $(scaled 200))")"
  gadd "f1.b_first_claim_s" "max:0.5" "$first"
  gadd "f1.b_wait_p99_s" "max:2" "$wait99"
  gadd "f1.b_finished_s" "max:3" "$done"
  gadd "f4.convergence_s" "max:1.5" "$conv"
  log "F1 rep $1: B first claim ${first}s, wait p99 ${wait99}s, finished ${done}s; F4 convergence ${conv}s"
  wait_rest "'$a','$b'"
}

# A fairness window shorter than this (or negative: the tenants never were backlogged together, as on the baseline
# or with a small --fair-scale) gives no share to judge. Its metrics read "empty", which fails a gate like "timeout".
MIN_WINDOW_S=3
window_ok() { # seconds
  awk -v w="$1" -v m="$MIN_WINDOW_S" 'BEGIN { print (w ~ /^-?[0-9.]+$/ && w + 0 >= m) ? 1 : 0 }'
}

# Busy slot-seconds of the runs over the window [lo, hi] as a percentage of all slots (window length in seconds).
utilisation() { # in-list lo hi seconds
  slot_seconds "$1" "$2" "$3" | awk -F'|' -v w="$4" -v s="$WORKER_SLOTS" '{ b += $2 } END { printf "%.2f\n", 100 * b / (s * w) }'
}

# F2 weights and F6 utilisation; F3 four tenants. $2: weights, space separated.
gate_weights() { # case rep weights...
  local case="$1" rep="$2"; shift 2
  local ids=() w i in_list lo hi n=$(( $# )) per
  per="$(scaled "$([ "$case" = f2 ] && echo 6000 || echo 4000)")"
  i=0
  for w in "$@"; do
    ids+=("$(fixture_run "gate-$case-r$rep-$i" sleep "$per" "$SLEEP_INPUT")")
    set_weight "${ids[$i]}" "$w"
    i=$((i + 1))
  done
  in_list="'$(printf '%s' "${ids[*]}" | sed "s/ /','/g")'"
  wait_rest "$in_list"
  # Window: from 2 s after the last tenant's first claim (the fixtures are created one after the other, so the
  # first tenant runs alone on the whole pool for a while: all of them are backlogged only from the last one's first
  # claim on) to 1 s before the first tenant stops being backlogged (its last claim).
  IFS='|' read -r lo hi <<<"$(sql "
    SELECT quote_literal(max(f) + interval '2 s') || '::timestamptz',
           quote_literal(min(l) - interval '1 s') || '::timestamptz'
    FROM (SELECT min(started_at) AS f, max(started_at) AS l FROM task_instance
          WHERE run_id IN ($in_list) GROUP BY run_id) x")"
  local secs total window util wok
  secs="$(slot_seconds "$in_list" "$lo" "$hi")"
  total="$(printf '%s\n' "$secs" | awk -F'|' '{ s += $2 } END { print s + 0 }')"
  window="$(sql "SELECT extract(epoch FROM $hi - $lo)")"
  wok="$(window_ok "$window")"
  # F6 utilisation has its own window: from 2 s after the first claim to 1 s before the first tenant stops being
  # backlogged (its last claim), the formula of the original gate. Every slot has work in it under either policy:
  # on the branch both tenants share it, on the baseline (one FIFO) it is A's drain alone. It leaves out the lone
  # tail of the tenant that finishes last, which costs what the plain claim costs and would dilute the difference.
  local ulo uhi uwin
  IFS='|' read -r ulo uhi <<<"$(sql "
    SELECT quote_literal(min(f) + interval '2 s') || '::timestamptz',
           quote_literal(min(l) - interval '1 s') || '::timestamptz'
    FROM (SELECT min(started_at) AS f, max(started_at) AS l FROM task_instance
          WHERE run_id IN ($in_list) GROUP BY run_id) x")"
  uwin="$(sql "SELECT extract(epoch FROM $uhi - $ulo)")"
  if [ "$(window_ok "$uwin")" = 1 ]; then util="$(utilisation "$in_list" "$ulo" "$uhi" "$uwin")"; else util=empty; fi
  # Report only: the whole drain, 2 s after the first claim to 1 s before the last claim of all the runs.
  local dlo dhi dwin drain=empty
  IFS='|' read -r dlo dhi <<<"$(sql "
    SELECT quote_literal(min(started_at) + interval '2 s') || '::timestamptz',
           quote_literal(max(started_at) - interval '1 s') || '::timestamptz'
    FROM task_instance WHERE run_id IN ($in_list)")"
  dwin="$(sql "SELECT extract(epoch FROM $dhi - $dlo)")"
  if [ "$(window_ok "$dwin")" = 1 ]; then drain="$(utilisation "$in_list" "$dlo" "$dhi" "$dwin")"; fi
  if [ "$case" = f2 ]; then
    local share
    if [ "$wok" = 1 ]; then
      share="$(printf '%s\n' "$secs" | awk -F'|' -v a="${ids[0]}" -v t="$total" '
        $1 == a { s = $2 } END { if (t > 0) printf "%.3f\n", s / t; else print "empty" }')"
    else
      share=empty
    fi
    gadd "f2.a_share" "band:0.70:0.80" "$share"
    gadd "f6.utilisation_pct" pp3 "$util"
    gadd "f6.drain_utilisation_pct" info "$drain"
    log "F2 rep $rep: A's share $share (weight 3 of 4) over ${window}s, utilisation ${util}% over ${uwin}s" \
      "(whole drain ${drain}%)"
  else
    local jain=empty worst=empty
    if [ "$wok" = 1 ]; then
      IFS='|' read -r jain worst <<<"$(printf '%s\n' "$secs" | awk -F'|' -v t="$total" -v list="${ids[*]}" -v ws="$*" '
        BEGIN { n = split(list, id, " "); split(ws, wt, " "); for (i = 1; i <= n; i++) { W += wt[i]; idx[id[i]] = i } }
        { got[idx[$1]] = $2 }
        END {
          if (t <= 0) { print "empty|empty"; exit }
          for (i = 1; i <= n; i++) { x = (got[i] / t) / (wt[i] / W); s += x; q += x * x; d = (x > 1 ? x - 1 : 1 - x); if (d > worst) worst = d }
          printf "%.4f|%.3f\n", (s * s) / (n * q), worst }')"
    fi
    gadd "f3.jain" "min:0.98" "$jain"
    gadd "f3.worst_deviation" "max:0.15" "$worst"
    log "F3 rep $rep: Jain $jain, worst deviation from fair share $worst over ${window}s, utilisation ${util}%"
  fi
}

# F5 priority inside one tenant (on the baseline the same runs in one FIFO, for contrast).
gate_f5() { # rep
  local name="gate-f5-r$1" a b wait99
  a="$(fixture_run "$name" sleep "$(scaled 5000)" "$SLEEP_INPUT" 5)"
  wait_started "$a"; sleep 3
  b="$(psql_script <<SQL | tail -1
INSERT INTO run (id, workflow_def_id, state, params$(has_fair && echo ', priority'))
SELECT gen_random_uuid(), d.id, 'RUNNING', '{}'$(has_fair && echo ', 9') FROM workflow_def d WHERE d.name = '$name'
RETURNING id \gset
INSERT INTO task_instance (run_id, task_key, handler, state, attempt, max_attempts, available_at, idempotency_key, input)
SELECT :'id', 'h' || g, 'sleep', 'READY', 0, 3, clock_timestamp(), :'id' || ':h' || g, '$SLEEP_INPUT'::jsonb
FROM generate_series(1, $(scaled 100)) g;
SELECT :'id';
SQL
)"
  wait_run "$b"
  cancel_run "$a"
  wait99="$(sql "SELECT round(percentile_cont(0.99) WITHIN GROUP (ORDER BY extract(epoch FROM started_at - available_at))::numeric, 3)
                 FROM task_instance WHERE run_id = '$b'")"
  gadd "f5.high_wait_p99_s" "max:1" "$wait99"
  log "F5 rep $1: priority 9 run's queue wait p99 ${wait99}s"
  wait_rest "'$a','$b'"
}

# F7 small tenants at the head of a large backlog.
gate_f7() { # rep
  local a ids=() i in_list before after util first fb claims lo hi secs total window
  a="$(fixture_run "gate-f7a-r$1" sleep "$(scaled 20000)" "$SLEEP_INPUT")"
  wait_started "$a"
  before="$(mktemp -d)"; after="$(mktemp -d)"
  claim_snapshot "$before"
  for ((i = 0; i < 50; i++)); do
    ids+=("$(fixture_run "gate-f7s-r$1-$i" sleep 3 "$SLEEP_INPUT")")
    sleep 0.2
  done
  in_list="'$(printf '%s' "${ids[*]}" | sed "s/ /','/g")'"
  wait_rest "$in_list"
  claim_snapshot "$after"
  IFS='|' read -r lo hi <<<"$(sql "SELECT quote_literal(min(created_at)) || '::timestamptz',
                                          quote_literal(max(created_at)) || '::timestamptz' FROM run WHERE id IN ($in_list)")"
  cancel_run "$a"
  secs="$(slot_seconds "$in_list,'$a'" "$lo" "$hi")"
  total="$(printf '%s\n' "$secs" | awk -F'|' '{ s += $2 } END { print s + 0 }')"
  window="$(sql "SELECT extract(epoch FROM $hi - $lo)")"
  util="$(awk -v b="$total" -v w="$window" -v s="$WORKER_SLOTS" 'BEGIN { if (w <= 0) print "empty"; else printf "%.2f", 100 * b / (s * w) }')"
  first="$(sql "SELECT round(max(fc)::numeric, 3) FROM (SELECT extract(epoch FROM min(t.started_at) - r.created_at) AS fc
                FROM run r JOIN task_instance t ON t.run_id = r.id WHERE r.id IN ($in_list) GROUP BY r.id) x")"
  fb=$(( $(cat "$after/fallbacks") - $(cat "$before/fallbacks") ))
  IFS='|' read -r _ _ claims <<<"$(completion_quantiles "$before/claim" "$after/claim")"
  gadd "f7.utilisation_pct" pp3 "$util"
  gadd "f7.small_first_claim_max_s" "max:0.5" "$first"
  gadd "f7.fallback_pct" "max:1" "$(awk -v f="$fb" -v c="$claims" 'BEGIN { if (c > 0) printf "%.2f", 100 * f / c; else print "n/a" }')"
  log "F7 rep $1: utilisation ${util}%, slowest small first claim ${first}s, fallbacks $fb of $claims claims"
  wait_rest "'$a'"
  rm -rf "$before" "$after"
}

# FAIR_CASES (--fair-cases): the cases to run, default all of backlog spread many held f1 f2 f3 f5 f7.
fair_case() { case " ${FAIR_CASES:-all} " in *" all "*|*" $1 "*) return 0 ;; *) return 1 ;; esac; }

gate_fair_cases() {
  local rep
  for ((rep = 1; rep <= REPEAT; rep++)); do
    fair_case backlog && gate_backlog "$rep"
    fair_case spread && gate_spread spread "$SPREAD_RUNS" "$rep" 0
    fair_case many && gate_spread many "$MANY_RUNS" "$rep" 0
    fair_case held && gate_spread held "$SPREAD_RUNS" "$rep" 1
  done
  log "fairness scenarios (sleep 100 ms, $WORKER_SLOTS slots), $FAIR_REPEAT repetition(s)"
  for ((rep = 1; rep <= FAIR_REPEAT; rep++)); do
    fair_case f1 && gate_f1 "$rep"
    fair_case f2 && gate_weights f2 "$rep" 3 1
    fair_case f3 && gate_weights f3 "$rep" 1 1 2 4
    fair_case f5 && gate_f5 "$rep"
    fair_case f7 && gate_f7 "$rep"
  done
  return 0
}

# Evaluates the absolute gate kinds of the branch ("max:L", "min:L", "band:LO:HI"); one Markdown table.
absolute_gates() {
  local m k v verdict out="| Metric | Gate | Median | Verdict |
|---|---|---:|---|"
  for m in "${GORDER[@]}"; do
    k="${GKIND[$m]}"
    case "$k" in max:*|min:*|band:*) ;; *) continue ;; esac
    v="$(gmedian "$m")"
    verdict="$(awk -v v="$v" -v k="$k" 'BEGIN {
      n = split(k, p, ":")
      if (v !~ /^-?[0-9]+(\.[0-9]+)?$/) { print (v == "timeout" ? "FAIL (incomplete)" : v == "empty" ? "FAIL (empty window)" : "FAIL (n/a)"); exit }
      if (p[1] == "max") ok = (v + 0 <= p[2] + 0)
      else if (p[1] == "min") ok = (v + 0 >= p[2] + 0)
      else ok = (v + 0 >= p[2] + 0 && v + 0 <= p[3] + 0)
      print ok ? "PASS" : "FAIL" }')"
    out+=$'\n'"| \`$m\` | $k | $v | $verdict |"
  done
  printf '%s\n' "$out"
}

# "full", or "partial: ..." naming the options that left cases out or scaled them down. compare.sh does not give an
# overall PASS to a partial measurement.
run_scope() {
  local parts=()
  [ "${RARE_ONLY:-0}" = 1 ] && parts+=("--rare-only")
  [ "${FAIR_ONLY:-0}" = 1 ] && parts+=("--fair-only")
  [ "$FAIR" = 1 ] || parts+=("--no-fair")
  [ "$RARE" = 1 ] || [ "${FAIR_ONLY:-0}" = 1 ] || parts+=("--no-rare")
  [ "${FAIR_CASES:-all}" = all ] || parts+=("--fair-cases $FAIR_CASES")
  [ "$FAIR_SCALE" = 1 ] || parts+=("--fair-scale $FAIR_SCALE")
  if [ "${#parts[@]}" -eq 0 ]; then echo full; else local IFS=,; echo "partial: ${parts[*]}"; fi
}

gate_main() {
  local w n rep probe_w probe_n max_n=0 started_workers
  for n in $GATE_TASKS; do
    if [ "$n" -gt "$max_n" ]; then max_n="$n"; fi
  done
  probe_w="${WORKERS##* }"; probe_n="$max_n"
  RARE_META_USED="f"
  log "gate mode '$LABEL': workers [$WORKERS], tasks [$GATE_TASKS], $PARALLEL_RUNS runs of $PARALLEL_TASKS, $REPEAT repetition(s)"
  log "probe run (sampler, timer, WAL, history): $probe_w worker(s), $probe_n tasks; rare paths: $RARE_CHILDREN children, $RARE_TASKS tasks"
  if [ "$BUILD" = 1 ]; then
    log "building images (project fybench)"
    dc build api worker >&2
  fi
  started_workers="${WORKERS%% *}"
  dc up -d --wait --wait-timeout 300 --scale "worker=$started_workers" postgres api worker >&2

  for w in $WORKERS; do
    [ "${RARE_ONLY:-0}" = 1 ] && break   # --rare-only: only the rare-path probes
    [ "${FAIR_ONLY:-0}" = 1 ] && break   # --fair-only: only the fair scheduling cases
    log "scaling to $w worker(s)"
    dc up -d --wait --wait-timeout 300 --no-recreate --scale "worker=$w" postgres api worker >&2
    if [ "$WARMUP" -gt 0 ]; then
      log "warm-up: $WARMUP tasks"
      wait_run "$(start_run "gate-warmup-w$w" "$(independent_tasks "$WARMUP")")"
    fi
    for ((rep = 1; rep <= REPEAT; rep++)); do
      for n in $GATE_TASKS; do
        probe=0
        if [ "$w" = "$probe_w" ] && [ "$n" = "$probe_n" ]; then probe=1; fi
        gate_throughput "$w" "$n" "$rep" "$probe"
      done
      [ "$PARALLEL_RUNS" -eq 0 ] || gate_parallel "$w" "$rep"
    done
  done

  if [ "$FAIR" = 1 ] && [ "${RARE_ONLY:-0}" != 1 ]; then
    log "fair scheduling cases (ADR 0010) with $probe_w worker(s)$(has_fair || echo '; no scheduling_tenant: baseline, fair gates n/a')"
    dc up -d --wait --wait-timeout 300 --no-recreate --scale "worker=$probe_w" postgres api worker >&2
    WORKER_SLOTS=$((probe_w * CONCURRENCY))
    gate_fair_cases
  fi

  if [ "$RARE" = 1 ]; then
    log "rare paths: stopping the workers (fixtures must not be claimed)"
    dc up -d --wait --wait-timeout 300 --no-recreate --scale worker=0 postgres api worker >&2
    for ((rep = 1; rep <= REPEAT; rep++)); do gate_rare "$rep"; done
  fi

  # ---- report
  local tsv="${OUT%.*}.tsv" m med table policy scope
  # The claim policy the workers ran with: the fair claim needs scheduling_tenant (a baseline without it claims FIFO).
  if has_fair; then policy="${FYBENCH_WORKER_CLAIM_POLICY:-fair}"; else policy="fifo (no scheduling_tenant)"; fi
  scope="$(run_scope)"
  mkdir -p "$(dirname "$OUT")"
  {
    printf '# label\t%s\n' "$LABEL"
    printf '# claim_policy\t%s\n' "$policy"
    printf '# scope\t%s\n' "$scope"
    printf 'metric\tkind\tmedian\tvalues\n'
    for m in "${GORDER[@]}"; do
      med="$(gmedian "$m")"
      printf '%s\t%s\t%s\t%s\n' "$m" "${GKIND[$m]}" "$med" "${GVALS[$m]// /,}"
    done
  } >"$tsv"
  table="| Metric | Gate kind | Median | Repetitions |
|---|---|---:|---|"
  for m in "${GORDER[@]}"; do
    table+=$'\n'"| \`$m\` | ${GKIND[$m]} | $(gmedian "$m") | ${GVALS[$m]// /, } |"
  done
  echo
  echo "$table"
  {
    echo "# Gate measurement: $LABEL"
    echo
    echo "Produced by \`bash scripts/bench.sh --gate\` on $(date -u +%Y-%m-%d) at commit" \
      "\`$(cat .bench-ref 2>/dev/null || git rev-parse --short HEAD 2>/dev/null || echo unknown)\`."
    echo "Compare two reports with \`bash scripts/bench/compare.sh BASELINE.tsv BRANCH.tsv\`."
    echo
    echo "## Machine"
    echo
    machine
    echo
    echo "## Settings"
    echo
    echo "- Workers [$WORKERS] x concurrency $CONCURRENCY; throughput runs of [$GATE_TASKS] independent \`echo\` tasks;"
    echo "  $PARALLEL_RUNS concurrent runs splitting $PARALLEL_TASKS tasks; warm-up $WARMUP tasks per worker count."
    echo "- Worker idle poll backoff bounded at $MAX_POLL (FLOWYARD_WORKER_MAX_POLL_INTERVAL)."
    echo "- Claim policy: $policy. Scope: $scope."
    echo "- $REPEAT repetition(s); every value is the median over them."
    echo "- Probe run ($probe_w workers, $probe_n tasks): wait sampler, completion timer, WAL, history check."
    echo "- Rare paths: wide promotion of $RARE_CHILDREN children, cancel and requeue of $RARE_TASKS-task runs;"
    echo "  fixtures with a run_history_meta row: $RARE_META_USED."
    echo
    echo "## Results"
    echo
    echo "$table"
    echo
    echo "Gate kinds: \`tps\` (branch median >= 90 % of baseline), \`rare\` (<= 125 %), \`share2\` / \`share5\` (Lock /"
    echo "Lock + LWLock share at most +2 / +5 percentage points, or no growth of the wait itself, see method.md), \`max3\` / \`max1\` (branch value <= 3 s / < 1 s),"
    echo "\`info\` (report only)."
    if [ "$FAIR" = 1 ]; then
      echo "Fair scheduling (ADR 0010): \`tps85\` / \`tps80\` (>= 85 % / 80 % of baseline), \`x2\` (at most twice the"
      echo "baseline), \`pp3\` (at most 3 percentage points below baseline), and the absolute kinds below, evaluated on"
      echo "this measurement alone. \`empty\`: a fairness window under 3 s (fails like \`timeout\`)."
      echo
      echo "## Absolute gates"
      echo
      if has_fair; then absolute_gates; else echo "n/a: no \`scheduling_tenant\` (a baseline; the scenarios above are for contrast)."; fi
    fi
  } >"$OUT"
  log "report written to $OUT, medians to $tsv"
}
