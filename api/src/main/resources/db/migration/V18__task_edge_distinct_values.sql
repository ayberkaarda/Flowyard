-- The completion reads the edges of one task: its children by (run_id, parent_key) and their parents by
-- (run_id, child_key). Both indexes of task_edge start with run_id. When the statistics come from many small runs, the
-- planner expects about one edge per run, the two indexes look equally good, and it may read every edge of a large run
-- for one task (ADR 0004, "Amendment: statement forms").
--
-- These settings replace the sampled number of distinct values: a run is taken to have up to 10,000 edges (a
-- negative value is a fraction of the rows), a task key two, so the index that holds both columns is always the
-- cheaper one. They change estimates only, take a lock that blocks neither reads nor writes, and take effect with the
-- ANALYZE below; later (auto)analyzes keep them. Without any statistics the planner's defaults already choose right.
ALTER TABLE task_edge
    ALTER COLUMN run_id SET (n_distinct = -0.0001),
    ALTER COLUMN parent_key SET (n_distinct = -0.5),
    ALTER COLUMN child_key SET (n_distinct = -0.5);

ANALYZE task_edge;
