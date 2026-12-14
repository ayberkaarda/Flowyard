-- Worker registry (ADR 0012): presence of the worker processes that use the database directly (Java workers). Remote
-- workers have worker_session. A writer upserts its whole row with every report, so the table is UNLOGGED: after a
-- database crash it fills again within one report interval.
CREATE UNLOGGED TABLE worker_process (
    incarnation   uuid        PRIMARY KEY,   -- one row per process: two processes with one worker id both show
    worker_id     text        NOT NULL CHECK (char_length(worker_id) BETWEEN 1 AND 200),
    kind          text        NOT NULL CHECK (kind ~ '^[a-z0-9-]{1,20}$'),
    version       text        CHECK (char_length(version) <= 40),
    handlers      text[]      NOT NULL,
    concurrency   int         NOT NULL CHECK (concurrency >= 1),
    report_millis int         NOT NULL CHECK (report_millis > 0),
    started_at    timestamptz NOT NULL,
    last_seen     timestamptz NOT NULL DEFAULT now(),
    ended_at      timestamptz
);
-- No index on last_seen: the table holds one row per recent process, and an index would keep reports from being HOT.
