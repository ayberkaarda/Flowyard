-- Event outbox (ADR 0005): the event triggers insert a row into event_outbox instead of calling pg_notify. A
-- transaction that issues NOTIFY takes a database-wide lock from just before its commit until its commit record is
-- flushed, so notifying commits went through one at a time; inserting a row takes no such lock. The API reads the
-- outbox with a snapshot cursor (OutboxEventReader) and deletes old rows (OutboxCleaner).
--
-- UNLOGGED: events are ephemeral by contract (no replay). A crash empties the table and also breaks the API's
-- reader connection, which tells every stream to resync. Rows are deleted about 30 s after they were written.
--
-- id comes from an identity sequence with CACHE 1 (the default; the ordering argument of the reader needs ids
-- handed out in real-time order). xid is the writing transaction's top-level id (xid8, never wraps); the reader
-- delivers a row in the first poll whose snapshot sees that transaction as completed.
CREATE UNLOGGED TABLE event_outbox (
    id         bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    xid        xid8        NOT NULL DEFAULT pg_current_xact_id(),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    payload    text        NOT NULL
);

CREATE INDEX ix_event_outbox_xid ON event_outbox (xid);

-- Rows live seconds; vacuum after every 5,000 deleted rows, without throttling.
ALTER TABLE event_outbox SET (autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = 5000,
                              autovacuum_vacuum_cost_delay = 0);

-- The event functions of V4, unchanged except that the payload goes into the outbox. The payloads keep their
-- limits (error at 1,000 characters, a log message cut to fit 7,900 bytes and 2,000 characters at most, with
-- "truncated"): they are part of the documented event contract, although the outbox has no size limit.
CREATE OR REPLACE FUNCTION flowyard_notify_task() RETURNS trigger
    LANGUAGE plpgsql
AS $$
DECLARE
    payload text;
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

CREATE OR REPLACE FUNCTION flowyard_notify_run() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    INSERT INTO event_outbox (payload) VALUES (json_build_object(
        'type', 'run.state_changed',
        'runId', NEW.id,
        'state', NEW.state,
        'previousState', CASE WHEN TG_OP = 'UPDATE' THEN OLD.state END,
        'ts', flowyard_iso(CASE WHEN TG_OP = 'INSERT' THEN NEW.created_at
                                ELSE coalesce(NEW.finished_at, clock_timestamp()) END))::text);
    RETURN NULL;
END $$;

CREATE OR REPLACE FUNCTION flowyard_notify_log() RETURNS trigger
    LANGUAGE plpgsql
AS $$
DECLARE
    task_run uuid;
    key      text;
    chars    int := 2000;
    payload  text;
BEGIN
    SELECT run_id, task_key INTO task_run, key FROM task_instance WHERE id = NEW.task_instance_id;
    LOOP
        payload := json_build_object(
            'type', 'task.log',
            'runId', task_run,
            'taskId', NEW.task_instance_id,
            'taskKey', key,
            'id', NEW.id,
            'attempt', NEW.attempt,
            'ts', flowyard_iso(NEW.ts),
            'level', NEW.level,
            'message', left(NEW.message, chars),
            'truncated', char_length(NEW.message) > chars)::text;
        EXIT WHEN octet_length(payload) <= 7900 OR chars = 0;
        chars := chars / 4;
    END LOOP;
    INSERT INTO event_outbox (payload) VALUES (payload);
    RETURN NULL;
END $$;
