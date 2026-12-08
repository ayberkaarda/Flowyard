-- Tasks of a run that have not succeeded (ADR 0004). Serves the post-commit run finish check
-- (FINISH_RUN_IF_SUCCEEDED: "no task of this run is left that is not SUCCEEDED") and the ordered lock of the open
-- tasks taken by the dead-letter requeue and the safety sweep, without scanning every task of a large run.
CREATE INDEX ix_task_instance_open ON task_instance (run_id) WHERE state <> 'SUCCEEDED';
