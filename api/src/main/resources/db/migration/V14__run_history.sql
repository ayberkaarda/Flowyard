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
    data     jsonb       NOT NULL,
    CONSTRAINT pk_run_history_inbox PRIMARY KEY (run_id, xid, id),
    CONSTRAINT ck_run_history_inbox_kind CHECK (kind IN ('RUN_CREATED', 'RUN_STATE', 'TASK_STATE', 'FAN_OUT_EXPANDED'))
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
    data         jsonb       NOT NULL,
    sequenced_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT pk_run_history PRIMARY KEY (run_id, seq)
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

-- The only writer of the inbox. The transaction's xid is evaluated first (assigning one if the transaction has none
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

-- V9's task trigger function, plus one TASK_STATE entry per state change: the resulting row fields (NEW), the values
-- written for the lease and availability, and the attempt that ended (from OLD) with its outcome. The failure reason
-- comes from the transaction-local setting flowyard.history_failure, bound by the single-row failure statements of
-- AttemptFailures; '' (a pooled connection after a transaction that set it) counts as unset.
CREATE OR REPLACE FUNCTION flowyard_notify_task() RETURNS trigger
    LANGUAGE plpgsql
AS $$
DECLARE
    payload text;
    failure text;
    outcome text;
BEGIN
    IF OLD.state IS DISTINCT FROM NEW.state THEN
        payload := json_build_object(
            'type', 'task.state_changed',
            'runId', NEW.run_id,
            'taskId', NEW.id,
            'taskKey', NEW.task_key,
            'state', NEW.state,
            'previousState', OLD.state,
            'attempt', NEW.attempt,
            'workerId', NEW.worker_id,
            'leaseUntil', flowyard_iso(NEW.lease_until),
            'availableAt', flowyard_iso(NEW.available_at),
            'error', left(NEW.error, 1000),
            'ts', flowyard_iso(NEW.updated_at))::text;
        IF OLD.state = 'RUNNING' THEN
            failure := nullif(current_setting('flowyard.history_failure', true), '');
            outcome := CASE
                WHEN NEW.state = 'SUCCEEDED' THEN 'SUCCEEDED'
                WHEN NEW.state = 'READY' AND NEW.attempt < OLD.attempt THEN 'RELEASED'
                WHEN NEW.state = 'READY' AND failure IS NOT NULL THEN 'RETRY'
                WHEN NEW.state = 'READY' THEN 'ENDED_UNRECORDED'
                ELSE NEW.state END;
            IF outcome NOT IN ('RETRY', 'DEAD') THEN
                failure := NULL;
            END IF;
        END IF;
        PERFORM flowyard_history_append(NEW.run_id, 'TASK_STATE', NEW.id, NEW.task_key, NEW.updated_at,
            jsonb_build_object(
                'state', NEW.state,
                'previousState', OLD.state,
                'attempt', NEW.attempt,
                'workerId', NEW.worker_id,
                'error', left(NEW.error, 4000),
                'errorTruncated', coalesce(char_length(NEW.error) > 4000, false),
                'leaseUntil', flowyard_iso(NEW.lease_until),
                'availableAt', flowyard_iso(NEW.available_at),
                'attemptEnded', CASE WHEN OLD.state = 'RUNNING' THEN jsonb_build_object(
                    'attempt', OLD.attempt, 'workerId', OLD.worker_id, 'outcome', outcome, 'failure', failure) END));
    ELSIF NEW.state = 'RUNNING' THEN
        payload := json_build_object(
            'type', 'task.lease_renewed',
            'runId', NEW.run_id,
            'taskId', NEW.id,
            'taskKey', NEW.task_key,
            'workerId', NEW.worker_id,
            'leaseUntil', flowyard_iso(NEW.lease_until),
            'ts', flowyard_iso(clock_timestamp()))::text;
    ELSE
        RETURN NULL;
    END IF;
    IF octet_length(payload) > 7900 THEN
        -- Task keys are short and validated; only a pathological error text gets here. Drop it.
        payload := (payload::jsonb - 'error' || jsonb_build_object('error', NULL, 'truncated', true))::text;
    END IF;
    INSERT INTO event_outbox (payload) VALUES (payload);
    RETURN NULL;
END $$;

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
