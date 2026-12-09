-- The run history row trigger of V14 before the statement-level task-state trigger replaced it: HistoryBulkEquivalenceIT
-- installs it in a second database and compares the histories the two produce.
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
