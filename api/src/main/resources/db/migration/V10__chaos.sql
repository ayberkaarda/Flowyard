-- Chaos actions (docs/chaos.md). The tables exist in every deployment but are only written while chaos is enabled
-- (FLOWYARD_CHAOS_ENABLED=true on the API and the workers).

-- A worker process is one incarnation: a random id drawn at its start. A restarted worker keeps its worker id (in
-- docker it is <hostname>-1 again) but gets a new incarnation, so a command meant for the process that was killed
-- can never reach the one that replaced it.

-- Commands to workers. A worker's chaos poller deletes its worker id's row (single use) about every 500 ms and halts
-- only when the row is for its own incarnation and had not expired yet. One pending command per worker id; the
-- primary key is the poller's index.
CREATE TABLE chaos_command (
    worker_id   text        PRIMARY KEY CHECK (char_length(worker_id) BETWEEN 1 AND 200),
    incarnation uuid        NOT NULL,
    kind        text        NOT NULL CHECK (kind IN ('halt')),
    created_at  timestamptz NOT NULL DEFAULT now(),
    expires_at  timestamptz NOT NULL
);

-- Workers whose chaos poller is running, refreshed every few seconds: the only workers a kill may target. The row
-- holds the current incarnation of the worker id; a kill removes it, so a killed process is no target any more.
CREATE TABLE chaos_worker (
    worker_id   text        PRIMARY KEY CHECK (char_length(worker_id) BETWEEN 1 AND 200),
    incarnation uuid        NOT NULL,
    last_seen   timestamptz NOT NULL
);

-- Every chaos action that was accepted, for the dashboard's timeline.
CREATE TABLE chaos_event (
    id      bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind    text        NOT NULL CHECK (kind IN ('worker.kill', 'database.stall')),
    target  text        NOT NULL CHECK (char_length(target) BETWEEN 1 AND 200),
    seconds int         CHECK (seconds BETWEEN 1 AND 60),
    ts      timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX ix_chaos_event_ts ON chaos_event (ts);

-- chaos.injected on the event stream, written into the outbox in the same transaction as the chaos_event row, like
-- every other event (V9). No runId: every stream receives it.
CREATE FUNCTION flowyard_notify_chaos() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    INSERT INTO event_outbox (payload) VALUES (json_build_object(
        'type', 'chaos.injected',
        'id', NEW.id,
        'kind', NEW.kind,
        'target', NEW.target,
        'seconds', NEW.seconds,
        'ts', flowyard_iso(NEW.ts))::text);
    RETURN NULL;
END $$;

CREATE TRIGGER chaos_event_notify
    AFTER INSERT ON chaos_event
    FOR EACH ROW EXECUTE FUNCTION flowyard_notify_chaos();
