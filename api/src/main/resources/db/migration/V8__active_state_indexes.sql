-- Metric gauges (StateGauges): the per-state counts refreshed every few seconds cover only the states a task or run
-- passes through on its way to a terminal state. These partial indexes hold exactly those rows, so the frequent
-- count reads an index whose size follows the work in flight, not the history of finished runs.
CREATE INDEX ix_task_instance_active_state ON task_instance (state)
    WHERE state IN ('PENDING', 'READY', 'RUNNING', 'FAILED_RETRYABLE');

CREATE INDEX ix_run_active_state ON run (state) WHERE state IN ('PENDING', 'RUNNING');
