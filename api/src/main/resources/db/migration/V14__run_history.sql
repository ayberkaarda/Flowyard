-- Run history and re-run from a node (ADR 0009).
--
-- Every recorded change of a run is written, in the transaction that makes it, into the logged inbox below through
-- flowyard_history_append. A leader-only sequencer (HistorySequencer) later moves each finished transaction of a run
-- into run_history with gap-free seq and tx numbers, in the order of each transaction's last inbox id for the run.
-- No grants or revokes: the runtime role gets the default table privileges of every other table (and USAGE on the
-- sequence); the functions run with the caller's rights.

-- Written by the execution transactions through flowyard_history_append. Logged: this is the durable copy. No
-- foreign keys (an FK check would lock the run row in every hot transaction). One index: the primary key, which
-- keeps the rows of one transaction of one run together.
CREATE SEQUENCE run_history_inbox_id_seq AS bigint CACHE 1;  -- CACHE 1: ids in real-time order of nextval

CREATE TABLE run_history_inbox (
    run_id   uuid        NOT NULL,
    xid      xid8        NOT NULL,       -- top-level transaction id of the writer
    id       bigint      NOT NULL,       -- nextval, drawn after the transaction has its xid
    kind     text        NOT NULL,
    task_id  uuid,
    task_key text,
    cause    text,
    ts       timestamptz NOT NULL,
    data     jsonb,                      -- the entry's data; null for TASK_STATE, stored in the columns below
    -- TASK_STATE as typed columns (cheaper to write than a jsonb object; the sequencer builds the same object)
    t_state           text,
    t_previous_state  text,
    t_attempt         int,
    t_worker_id       text,
    t_error           text,              -- cut to 4,000 characters
    t_error_truncated boolean,
    t_lease_until     timestamptz,
    t_available_at    timestamptz,
    t_ended_attempt   int,               -- attemptEnded, when the previous state was RUNNING
    t_ended_worker_id text,
    t_ended_outcome   text,
    t_ended_failure   text,
    CONSTRAINT pk_run_history_inbox PRIMARY KEY (run_id, xid, id),
    CONSTRAINT ck_run_history_inbox_kind CHECK (kind IN ('RUN_CREATED', 'RUN_STATE', 'TASK_STATE', 'FAN_OUT_EXPANDED')),
    CONSTRAINT ck_run_history_inbox_data CHECK (data IS NOT NULL OR (kind = 'TASK_STATE' AND t_state IS NOT NULL))
);

-- Rows are moved out within a second or two; vacuum after every 5,000 deleted rows, without throttling.
ALTER TABLE run_history_inbox SET (autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = 5000,
                                   autovacuum_vacuum_cost_delay = 0);

-- Finished transactions waiting for their turn, one row per (run, transaction). Written by the sequencer only.
CREATE TABLE run_history_pending (
    run_id  uuid   NOT NULL,
    last_id bigint NOT NULL,             -- highest inbox id of the transaction for this run: the sort key
    xid     xid8   NOT NULL,
    entries int    NOT NULL,
    CONSTRAINT pk_run_history_pending PRIMARY KEY (run_id, last_id)
);

ALTER TABLE run_history_pending SET (autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = 5000,
                                     autovacuum_vacuum_cost_delay = 0);

-- Append-only: rows are inserted with their final numbers by the sequencer and deleted only by retention.
CREATE TABLE run_history (
    run_id       uuid        NOT NULL,
    seq          bigint      NOT NULL CHECK (seq >= 1),   -- entry number, gap-free per run
    tx           bigint      NOT NULL CHECK (tx >= 1),    -- transaction number, gap-free per run
    tx_end       boolean     NOT NULL,                    -- last entry of its transaction
    inbox_id     bigint      NOT NULL,                    -- diagnostics and tests only
    kind         text        NOT NULL,
    task_id      uuid,
    task_key     text,
    cause        text,
    ts           timestamptz NOT NULL,
    data         jsonb,                                   -- null for TASK_STATE: stored in the columns below
    sequenced_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    -- TASK_STATE as the inbox stores it, copied unchanged by the move; readers build the documented data object with
    -- flowyard_history_entry_data (a jsonb object per entry would double the WAL the move writes)
    t_state           text,
    t_previous_state  text,
    t_attempt         int,
    t_worker_id       text,
    t_error           text,
    t_error_truncated boolean,
    t_lease_until     timestamptz,
    t_available_at    timestamptz,
    t_ended_attempt   int,
    t_ended_worker_id text,
    t_ended_outcome   text,
    t_ended_failure   text,
    CONSTRAINT pk_run_history PRIMARY KEY (run_id, seq),
    CONSTRAINT ck_run_history_data CHECK (data IS NOT NULL OR (kind = 'TASK_STATE' AND t_state IS NOT NULL))
);

-- One row per run that records history. Inserted by RunCreator in the creation transaction; afterwards changed only
-- under the run's history lock (sequencer, pruner).
CREATE TABLE run_history_meta (
    run_id              uuid        PRIMARY KEY,
    next_seq            bigint      NOT NULL DEFAULT 1,
    next_tx             bigint      NOT NULL DEFAULT 1,
    first_seq           bigint      NOT NULL DEFAULT 1,   -- lowest seq still stored (= next_seq when none)
    max_entries         bigint      NOT NULL,             -- the cap, fixed at creation from the configuration
    staged_xid          xid8        NOT NULL DEFAULT '0', -- every transaction of this run up to here is staged
    settled_id          bigint      NOT NULL DEFAULT 0,   -- staged transactions with last_id <= this may be moved
    target_xid          xid8,                             -- the ripe mark (N, V) this run is staged towards;
    target_id           bigint,                           -- both null when none is pinned
    truncated_after_seq bigint,                           -- last retained seq; set once, never cleared
    dropped_count       bigint      NOT NULL DEFAULT 0,
    last_entry_at       timestamptz,                      -- when the sequencer last moved or discarded an entry
    pruned_at           timestamptz,                      -- when a prune last emptied the run (informational)
    CONSTRAINT ck_run_history_meta_target CHECK ((target_xid IS NULL) = (target_id IS NULL))
);

-- The pruner's preselection: histories with stored entries, by the rest of their last entry.
CREATE INDEX ix_run_history_meta_rest ON run_history_meta (last_entry_at) WHERE first_seq < next_seq;

-- The database lineage the xid cursors above belong to (at most one row; see ADR 0009, Settling).
CREATE TABLE run_history_lineage (
    one               boolean PRIMARY KEY DEFAULT true CHECK (one),
    system_identifier text    NOT NULL                   -- pg_control_system().system_identifier
);

-- Re-run origin (one row per re-run), like trigger_firing for triggers.
CREATE TABLE run_rerun (
    run_id          uuid        PRIMARY KEY REFERENCES run (id) ON DELETE CASCADE,
    source_run_id   uuid        REFERENCES run (id) ON DELETE SET NULL,
    from_task_key   text        NOT NULL,
    from_task_id    uuid        NOT NULL,
    request_key     text,
    request_hash    bytea       NOT NULL,
    params_override jsonb,
    copied_count    int         NOT NULL,
    rerun_count     int         NOT NULL,
    run_count       int         NOT NULL,
    dropped_count   int         NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE UNIQUE INDEX ux_run_rerun_request ON run_rerun (source_run_id, request_key) WHERE request_key IS NOT NULL;
CREATE INDEX ix_run_rerun_source ON run_rerun (source_run_id, created_at DESC);

-- Copied rows of a re-run point at the row they were copied from (no FK, no default: no table rewrite).
ALTER TABLE task_instance ADD COLUMN copied_from_task_id uuid;

-- Writer of the inbox for all kinds but TASK_STATE (those have their own two trigger functions below). The transaction's xid is evaluated first (assigning one if the transaction has none
-- yet), the id is drawn after it: "xid before id" is a premise of the settling rule.
CREATE FUNCTION flowyard_history_append(p_run_id uuid, p_kind text, p_task_id uuid, p_task_key text,
                                        p_ts timestamptz, p_data jsonb) RETURNS void
    LANGUAGE plpgsql
AS $$
DECLARE
    tx xid8;
BEGIN
    tx := pg_current_xact_id();
    INSERT INTO run_history_inbox (run_id, xid, id, kind, task_id, task_key, cause, ts, data)
    VALUES (p_run_id, tx, nextval('run_history_inbox_id_seq'), p_kind, p_task_id, p_task_key,
            nullif(current_setting('flowyard.history_cause', true), ''), p_ts, p_data);
END $$;

-- TASK_STATE: one entry per task state change, with the resulting row fields (NEW), the values written for the lease
-- and availability, and the attempt that ended (from OLD) with its outcome. The failure reason comes from the
-- transaction-local setting flowyard.history_failure, bound by the single-row failure statements of AttemptFailures;
-- '' (a pooled connection after a transaction that set it) counts as unset. V9's row trigger keeps writing the events.
--
-- Two writers split the transitions by kind, so each change is recorded exactly once:
--   * the bulk kinds (into PENDING, UPSTREAM_FAILED or CANCELLED, or out of PENDING or UPSTREAM_FAILED: promotions,
--     cancel, upstream failure, requeue resets, sweep repairs) by a statement-level trigger from the statement's
--     transition tables, one INSERT ... SELECT for all its rows, ids drawn in ascending task id;
--   * every other change (claims, completions, retries, releases, dead letters, a requeued task) by a row trigger that
--     fires only when the state changed: these statements change one row (a claim batch a few), and a heartbeat, which
--     changes no state, records nothing and pays only the transition capture and an early exit.
-- Both run at the end of the UPDATE that made the change, while its row locks are held, and read the transaction's xid
-- before drawing an id (the UPDATE already gave the transaction its xid).
CREATE FUNCTION flowyard_history_task_state() RETURNS trigger
    LANGUAGE plpgsql
AS $$
DECLARE
    tx      xid8;
    failure text;
BEGIN
    tx := pg_current_xact_id();
    IF OLD.state = 'RUNNING' THEN
        failure := nullif(current_setting('flowyard.history_failure', true), '');
    END IF;
    INSERT INTO run_history_inbox (run_id, xid, id, kind, task_id, task_key, cause, ts, t_state, t_previous_state,
                                   t_attempt, t_worker_id, t_error, t_error_truncated, t_lease_until, t_available_at,
                                   t_ended_attempt, t_ended_worker_id, t_ended_outcome, t_ended_failure)
    VALUES (NEW.run_id, tx, nextval('run_history_inbox_id_seq'), 'TASK_STATE', NEW.id, NEW.task_key,
            nullif(current_setting('flowyard.history_cause', true), ''), NEW.updated_at, NEW.state, OLD.state,
            NEW.attempt, NEW.worker_id, left(NEW.error, 4000), char_length(NEW.error) > 4000, NEW.lease_until,
            NEW.available_at,
            CASE WHEN OLD.state = 'RUNNING' THEN OLD.attempt END,
            CASE WHEN OLD.state = 'RUNNING' THEN OLD.worker_id END,
            CASE WHEN OLD.state <> 'RUNNING' THEN NULL
                 WHEN NEW.state = 'SUCCEEDED' THEN 'SUCCEEDED'
                 WHEN NEW.state = 'READY' AND NEW.attempt < OLD.attempt THEN 'RELEASED'
                 WHEN NEW.state = 'READY' AND failure IS NOT NULL THEN 'RETRY'
                 WHEN NEW.state = 'READY' THEN 'ENDED_UNRECORDED'
                 ELSE NEW.state END,
            CASE WHEN OLD.state <> 'RUNNING' THEN NULL
                 WHEN NEW.state = 'DEAD' THEN failure
                 WHEN NEW.state = 'READY' AND NEW.attempt >= OLD.attempt THEN failure END);
    RETURN NULL;
END $$;

-- Note: an UPDATE that mixed both kinds would draw the ids of its row-trigger changes before those of its bulk
-- changes (AFTER ROW triggers fire before AFTER STATEMENT ones), not in task id order; each change is still recorded
-- exactly once and deterministically. No statement mixes them today.
CREATE TRIGGER task_instance_history_state
    AFTER UPDATE ON task_instance
    FOR EACH ROW
    WHEN (OLD.state IS DISTINCT FROM NEW.state
          AND NOT (NEW.state IN ('PENDING', 'UPSTREAM_FAILED', 'CANCELLED')
                   OR OLD.state IN ('PENDING', 'UPSTREAM_FAILED')))
EXECUTE FUNCTION flowyard_history_task_state();

-- The statement trigger plans its join of the two transition tables once per session and reuses the plan; a plan made
-- for a one-row statement is a nested loop, quadratic for 10,000 rows. Nested loops are therefore turned off for that
-- one statement (and restored), and only once the statement holds a bulk-kind change.
CREATE FUNCTION flowyard_history_task_states() RETURNS trigger
    LANGUAGE plpgsql
AS $$
DECLARE
    tx       xid8;
    cause    text;
    failure  text;
    nestloop text;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM changed_new WHERE state IN ('PENDING', 'UPSTREAM_FAILED', 'CANCELLED'))
       AND NOT EXISTS (SELECT 1 FROM changed_old WHERE state IN ('PENDING', 'UPSTREAM_FAILED')) THEN
        RETURN NULL;
    END IF;
    tx := pg_current_xact_id();
    cause := nullif(current_setting('flowyard.history_cause', true), '');
    failure := nullif(current_setting('flowyard.history_failure', true), '');
    nestloop := current_setting('enable_nestloop');
    PERFORM set_config('enable_nestloop', 'off', true);
    INSERT INTO run_history_inbox (run_id, xid, id, kind, task_id, task_key, cause, ts, t_state, t_previous_state,
                                   t_attempt, t_worker_id, t_error, t_error_truncated, t_lease_until, t_available_at,
                                   t_ended_attempt, t_ended_worker_id, t_ended_outcome, t_ended_failure)
    SELECT c.run_id, tx, nextval('run_history_inbox_id_seq'), 'TASK_STATE', c.id, c.task_key, cause, c.updated_at,
           c.state, c.previous_state, c.attempt, c.worker_id, left(c.error, 4000), char_length(c.error) > 4000,
           c.lease_until, c.available_at, c.ended_attempt, c.ended_worker_id, c.ended_outcome, c.ended_failure
    FROM (SELECT n.run_id, n.id, n.task_key, n.updated_at, n.state, o.state AS previous_state, n.attempt,
                 n.worker_id, n.error, n.lease_until, n.available_at,
                 CASE WHEN o.state = 'RUNNING' THEN o.attempt END AS ended_attempt,
                 CASE WHEN o.state = 'RUNNING' THEN o.worker_id END AS ended_worker_id,
                 CASE WHEN o.state <> 'RUNNING' THEN NULL
                      WHEN n.state = 'SUCCEEDED' THEN 'SUCCEEDED'
                      WHEN n.state = 'READY' AND n.attempt < o.attempt THEN 'RELEASED'
                      WHEN n.state = 'READY' AND failure IS NOT NULL THEN 'RETRY'
                      WHEN n.state = 'READY' THEN 'ENDED_UNRECORDED'
                      ELSE n.state END AS ended_outcome,
                 CASE WHEN o.state <> 'RUNNING' THEN NULL
                      WHEN n.state = 'DEAD' THEN failure
                      WHEN n.state = 'READY' AND n.attempt >= o.attempt THEN failure END AS ended_failure
          FROM changed_new n JOIN changed_old o ON o.id = n.id
          WHERE o.state IS DISTINCT FROM n.state
            AND (n.state IN ('PENDING', 'UPSTREAM_FAILED', 'CANCELLED') OR o.state IN ('PENDING', 'UPSTREAM_FAILED'))
          ORDER BY n.id
          OFFSET 0) c;
    PERFORM set_config('enable_nestloop', nestloop, true);
    RETURN NULL;
END $$;

CREATE TRIGGER task_instance_history_states
    AFTER UPDATE ON task_instance
    REFERENCING OLD TABLE AS changed_old NEW TABLE AS changed_new
    FOR EACH STATEMENT
EXECUTE FUNCTION flowyard_history_task_states();

-- V9's run trigger function, plus one RUN_STATE entry per state change (none on insert: RunCreator writes
-- RUN_CREATED).
CREATE OR REPLACE FUNCTION flowyard_notify_run() RETURNS trigger
    LANGUAGE plpgsql
AS $$
DECLARE
    ts timestamptz;
BEGIN
    ts := CASE WHEN TG_OP = 'INSERT' THEN NEW.created_at ELSE coalesce(NEW.finished_at, clock_timestamp()) END;
    INSERT INTO event_outbox (payload) VALUES (json_build_object(
        'type', 'run.state_changed',
        'runId', NEW.id,
        'state', NEW.state,
        'previousState', CASE WHEN TG_OP = 'UPDATE' THEN OLD.state END,
        'ts', flowyard_iso(ts))::text);
    IF TG_OP = 'UPDATE' THEN
        PERFORM flowyard_history_append(NEW.id, 'RUN_STATE', NULL, NULL, ts,
            jsonb_build_object('state', NEW.state, 'previousState', OLD.state));
    END IF;
    RETURN NULL;
END $$;

-- FAN_OUT_EXPANDED: one entry per (run, fan-out) among the rows one INSERT statement created, captured from the
-- children insert every worker version makes (INSERT_FAN_OUT_TASKS). Nothing during run creation, which lists its
-- rows in RUN_CREATED (RunCreator sets flowyard.history_creating for that). Fires on inserts only.
CREATE FUNCTION flowyard_history_children() RETURNS trigger
    LANGUAGE plpgsql
AS $$
DECLARE
    f record;
BEGIN
    IF nullif(current_setting('flowyard.history_creating', true), '') IS NOT NULL THEN
        RETURN NULL;
    END IF;
    FOR f IN
        SELECT b.run_id, b.fan_out_key, count(*) AS n, min(b.created_at) AS ts,
               jsonb_agg(jsonb_build_object('taskId', b.id, 'key', b.task_key, 'index', b.fan_out_index)
                         ORDER BY b.fan_out_index) AS tasks
        FROM born b WHERE b.fan_out_key IS NOT NULL
        GROUP BY b.run_id, b.fan_out_key
        ORDER BY b.run_id, b.fan_out_key
    LOOP
        PERFORM flowyard_history_append(f.run_id, 'FAN_OUT_EXPANDED', NULL, NULL, f.ts,
            jsonb_build_object('fanOut', f.fan_out_key, 'count', f.n, 'tasks', f.tasks));
    END LOOP;
    RETURN NULL;
END $$;

CREATE TRIGGER task_instance_history_children
    AFTER INSERT ON task_instance
    REFERENCING NEW TABLE AS born
    FOR EACH STATEMENT
EXECUTE FUNCTION flowyard_history_children();

-- The data object of a history entry: its stored jsonb, or for TASK_STATE the object built from the typed columns
-- (ADR 0009, "Entries"). Used by every reader of run_history, so the API shows the documented object.
CREATE FUNCTION flowyard_history_entry_data(i run_history) RETURNS jsonb
    LANGUAGE sql STABLE PARALLEL SAFE
AS $$
SELECT coalesce(i.data, jsonb_build_object(
    'state', i.t_state,
    'previousState', i.t_previous_state,
    'attempt', i.t_attempt,
    'workerId', i.t_worker_id,
    'error', i.t_error,
    'errorTruncated', coalesce(i.t_error_truncated, false),
    'leaseUntil', flowyard_iso(i.t_lease_until),
    'availableAt', flowyard_iso(i.t_available_at),
    'attemptEnded', CASE WHEN i.t_ended_outcome IS NOT NULL THEN jsonb_build_object(
        'attempt', i.t_ended_attempt,
        'workerId', i.t_ended_worker_id,
        'outcome', i.t_ended_outcome,
        'failure', i.t_ended_failure) END))
$$;
