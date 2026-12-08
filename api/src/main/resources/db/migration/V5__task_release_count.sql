-- Releases of a task whose outcome could not be recorded because the database failed, since its last counted
-- attempt. A worker hands such a task back at most a few times (with a growing delay); after that the attempt
-- counts as failed, so a write that keeps failing cannot re-run a task without bound.
ALTER TABLE task_instance
    ADD COLUMN release_count int NOT NULL DEFAULT 0 CHECK (release_count >= 0);
