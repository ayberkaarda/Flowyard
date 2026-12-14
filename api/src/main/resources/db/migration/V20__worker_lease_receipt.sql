-- What a worker of the worker API already did with a lease (ADR 0012, deviation 27): the number of its last log batch
-- and the answer to a failed attempt, so that a repeated call is recognised on every replica. Rows live for minutes.
-- Logged, not UNLOGGED: the batch number commits with its lines, so a database crash keeps both or neither.
CREATE TABLE worker_lease_receipt (
    lease_token  uuid        PRIMARY KEY,
    task_id      uuid        NOT NULL,   -- no foreign key: a deleted task's row is cleaned up by age
    worker_id    text        NOT NULL,
    attempt      int         NOT NULL,
    log_seq      int         NOT NULL DEFAULT 0,
    outcome      text        CHECK (outcome IN ('retry_scheduled', 'dead')),
    max_attempts int,
    retry_at     timestamptz,
    -- Set when the row is inserted and when the outcome is recorded, not by every batch: a batch changes no indexed
    -- column.
    touched_at   timestamptz NOT NULL DEFAULT now()
);

-- The cleanup reads the oldest rows first.
CREATE INDEX ix_worker_lease_receipt_touched ON worker_lease_receipt (touched_at);

-- Every row is deleted again: vacuum by the number of dead rows, not by a share of a table that is usually small.
ALTER TABLE worker_lease_receipt
    SET (autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = 5000);
