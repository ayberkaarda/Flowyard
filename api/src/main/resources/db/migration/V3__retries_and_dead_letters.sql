-- Retry policy per task, attempt timeouts and dead-letter details.

-- Backoff (full jitter between 0 and min(cap, base * 2^attempt)) and per-attempt timeout, copied from the
-- workflow definition at run creation. Defaults match the definition defaults.
ALTER TABLE task_instance
    ADD COLUMN backoff_base_ms int NOT NULL DEFAULT 1000 CHECK (backoff_base_ms >= 0),
    ADD COLUMN backoff_cap_ms  int NOT NULL DEFAULT 60000 CHECK (backoff_cap_ms >= 0),
    ADD COLUMN timeout_ms      int NOT NULL DEFAULT 3600000 CHECK (timeout_ms > 0);

-- What the task looked like when it was dead-lettered.
ALTER TABLE dead_letter
    ADD COLUMN last_error text,
    ADD COLUMN attempts   int NOT NULL DEFAULT 0;

-- DLQ listing, newest first.
CREATE INDEX ix_dead_letter_moved_at ON dead_letter (moved_at DESC);

-- Safety sweep: runs that still contain a DEAD task (few rows, so a small partial index).
CREATE INDEX ix_task_instance_dead ON task_instance (run_id) WHERE state = 'DEAD';
