-- Live event stream: triggers publish compact JSON on the channel 'flowyard_events' (pg_notify). The API holds
-- one LISTEN connection, fans events out in memory and streams them as server-sent events (GET /events).
-- Notifications are delivered at commit, in commit order, and dropped on rollback.
--
-- One clock: an event's ts is the timestamp the change wrote to its row, taken with clock_timestamp() (the moment
-- of the change, not the start of the transaction): task_instance.updated_at for state changes, run.finished_at /
-- created_at for runs, task_log.ts for log lines. Only a lease renewal, which writes no timestamp of its own besides
-- the new lease_until, uses clock_timestamp() directly.

-- When a task last started running and when it reached a terminal state (cheap to keep here, read by the API).
ALTER TABLE task_instance
    ADD COLUMN started_at  timestamptz,
    ADD COLUMN finished_at timestamptz;

-- ISO-8601 in UTC with milliseconds, e.g. 2026-12-08T10:15:30.123Z.
CREATE FUNCTION flowyard_iso(t timestamptz) RETURNS text
    LANGUAGE sql STABLE PARALLEL SAFE
AS $$ SELECT to_char(t AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"') $$;

-- On a state change: updated_at becomes clock_timestamp() (overriding the statement's now(), the transaction
-- start), and started_at / finished_at follow it. A task that leaves a terminal state again (dead-letter requeue)
-- loses its finished_at.
CREATE FUNCTION flowyard_task_times() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    NEW.updated_at := clock_timestamp();
    IF NEW.state = 'RUNNING' THEN
        NEW.started_at := NEW.updated_at;
        NEW.finished_at := NULL;
    ELSIF NEW.state IN ('SUCCEEDED', 'DEAD', 'CANCELLED', 'UPSTREAM_FAILED') THEN
        NEW.finished_at := NEW.updated_at;
    ELSE
        NEW.finished_at := NULL;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER task_instance_times
    BEFORE UPDATE OF state ON task_instance
    FOR EACH ROW
    WHEN (OLD.state IS DISTINCT FROM NEW.state)
EXECUTE FUNCTION flowyard_task_times();

-- task.state_changed on every state change; task.lease_renewed when only the lease of a RUNNING task moved
-- (heartbeat: one tiny event per renewal). The error is cut to 1000 characters, far below the 8000-byte limit.
CREATE FUNCTION flowyard_notify_task() RETURNS trigger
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
    PERFORM pg_notify('flowyard_events', payload);
    RETURN NULL;
END $$;

CREATE TRIGGER task_instance_notify
    AFTER UPDATE ON task_instance
    FOR EACH ROW
    WHEN (OLD.state IS DISTINCT FROM NEW.state OR OLD.lease_until IS DISTINCT FROM NEW.lease_until)
EXECUTE FUNCTION flowyard_notify_task();

-- A run created or finishing takes its created_at / finished_at from clock_timestamp(), like task rows.
CREATE FUNCTION flowyard_run_times() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        NEW.created_at := clock_timestamp();
    ELSIF NEW.finished_at IS NOT NULL THEN
        NEW.finished_at := clock_timestamp();
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER run_times_insert
    BEFORE INSERT ON run
    FOR EACH ROW
EXECUTE FUNCTION flowyard_run_times();

CREATE TRIGGER run_times_update
    BEFORE UPDATE OF state ON run
    FOR EACH ROW
    WHEN (OLD.state IS DISTINCT FROM NEW.state)
EXECUTE FUNCTION flowyard_run_times();

-- run.state_changed when a run is created (previousState null) or changes state. ts is the run's created_at on
-- creation, its finished_at when it finishes, and clock_timestamp() for other changes (a run re-opened by a
-- requeue has no timestamp column for that).
CREATE FUNCTION flowyard_notify_run() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    PERFORM pg_notify('flowyard_events', json_build_object(
        'type', 'run.state_changed',
        'runId', NEW.id,
        'state', NEW.state,
        'previousState', CASE WHEN TG_OP = 'UPDATE' THEN OLD.state END,
        'ts', flowyard_iso(CASE WHEN TG_OP = 'INSERT' THEN NEW.created_at
                                ELSE coalesce(NEW.finished_at, clock_timestamp()) END))::text);
    RETURN NULL;
END $$;

CREATE TRIGGER run_notify_insert
    AFTER INSERT ON run
    FOR EACH ROW
EXECUTE FUNCTION flowyard_notify_run();

CREATE TRIGGER run_notify_update
    AFTER UPDATE OF state ON run
    FOR EACH ROW
    WHEN (OLD.state IS DISTINCT FROM NEW.state)
EXECUTE FUNCTION flowyard_notify_run();

-- Log lines are stamped at the moment they are written, not at the start of their transaction.
ALTER TABLE task_log ALTER COLUMN ts SET DEFAULT clock_timestamp();

-- task.log for every log line. The message is cut until the payload fits below the 8000-byte NOTIFY limit
-- (multi-byte characters and JSON escapes make the byte size larger than the character count); the event then
-- carries "truncated": true and the full line stays readable through GET /tasks/{id}/logs.
CREATE FUNCTION flowyard_notify_log() RETURNS trigger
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
    PERFORM pg_notify('flowyard_events', payload);
    RETURN NULL;
END $$;

CREATE TRIGGER task_log_notify
    AFTER INSERT ON task_log
    FOR EACH ROW
EXECUTE FUNCTION flowyard_notify_log();
