-- Indexes for task execution (claim, completion, scheduler safety sweep).

-- Safety sweep: runs that still have tasks waiting for their parents.
CREATE INDEX ix_task_instance_pending ON task_instance (run_id) WHERE state = 'PENDING';

-- Safety sweep: runs that have not finished yet.
CREATE INDEX ix_run_running ON run (created_at) WHERE state = 'RUNNING';
