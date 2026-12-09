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

# Median of a metric's repetitions; "timeout" when any repetition timed out (a gate that must fail).
gmedian() { # metric
  case " ${GVALS[$1]} " in *" timeout "*) echo timeout ;; *) printf '%s' "${GVALS[$1]}" | median ;; esac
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
# committing every tick so it holds no snapshot. Prints "ticks|active samples|Lock %|LWLock %".
sample_waits() { # workflow name
  psql_script <<SQL
CREATE TEMP TABLE bench_tick (tick int);
CREATE TEMP TABLE bench_sample (tick int, wait_type text);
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
        SELECT n, coalesce(wait_event_type, 'CPU') FROM pg_stat_activity
        WHERE application_name = 'flowyard-worker' AND state = 'active';
    END IF;
    COMMIT;
    next_at := greatest(next_at + interval '100 milliseconds', clock_timestamp());
    PERFORM pg_sleep(extract(epoch FROM next_at - clock_timestamp())::float8);
  END LOOP;
END \$\$;
SELECT (SELECT count(*) FROM bench_tick), count(*),
       coalesce(round(100.0 * count(*) FILTER (WHERE wait_type = 'Lock') / nullif(count(*), 0), 2)::text, 'n/a'),
       coalesce(round(100.0 * count(*) FILTER (WHERE wait_type = 'LWLock') / nullif(count(*), 0), 2)::text, 'n/a')
FROM bench_sample;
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
  local ticks active lock lwlock
  IFS='|' read -r ticks active lock lwlock <<<"$(tail -1 "$sfile")"
  gadd "wait.lock_pct" share2 "${lock:-n/a}"
  gadd "wait.lwlock_pct" share5 "${lwlock:-n/a}"
  gadd "wait.samples" info "${active:-n/a}"
  log "waits: $ticks ticks, $active active samples, Lock ${lock}%, LWLock ${lwlock}%"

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

# (a) ExecutionSql.LOCK_COMPLETION, COMPLETE_SUCCEEDED, PROMOTE_CHILDREN (TaskStore.succeed without fan-out).
rare_wide() { # run parent token
  rare_timed -v run="$1" -v id="$2" -v token="$3" <<'SQL'
\o /dev/null
\timing on
BEGIN;
SELECT id FROM task_instance
WHERE run_id = :'run'
  AND (id = :'id' OR task_key IN (SELECT e.child_key FROM task_edge e
                                WHERE e.run_id = :'run' AND e.parent_key = 'p'))
ORDER BY id
FOR NO KEY UPDATE;
UPDATE task_instance
SET state = 'SUCCEEDED', output = CAST('{"echo":true}' AS jsonb), error = NULL, lease_until = NULL,
    updated_at = now()
WHERE id = :'id' AND lease_token = :'token' AND state = 'RUNNING';
UPDATE task_instance c
SET state = 'READY', available_at = now(), updated_at = now()
WHERE c.run_id = :'run' AND c.state = 'PENDING'
  AND c.task_key IN (SELECT e.child_key FROM task_edge e
                     WHERE e.run_id = :'run' AND e.parent_key = 'p')
  AND NOT EXISTS (SELECT 1 FROM task_edge e
                  JOIN task_instance p ON p.run_id = e.run_id AND p.task_key = e.parent_key
                  WHERE e.run_id = c.run_id AND e.child_key = c.task_key
                    AND p.state <> 'SUCCEEDED');
COMMIT;
\timing off
\o
SELECT 'CHECK', count(*) FILTER (WHERE state = 'READY') || ' promoted' FROM task_instance WHERE run_id = :'run';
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

  if [ "$RARE" = 1 ]; then
    log "rare paths: stopping the workers (fixtures must not be claimed)"
    dc up -d --wait --wait-timeout 300 --no-recreate --scale worker=0 postgres api worker >&2
    for ((rep = 1; rep <= REPEAT; rep++)); do gate_rare "$rep"; done
  fi

  # ---- report
  local tsv="${OUT%.*}.tsv" m med table
  mkdir -p "$(dirname "$OUT")"
  {
    printf '# label\t%s\n' "$LABEL"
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
    echo "LWLock share at most +2 / +5 percentage points), \`max3\` / \`max1\` (branch value <= 3 s / < 1 s), \`info\` (report only)."
  } >"$OUT"
  log "report written to $OUT, medians to $tsv"
}
