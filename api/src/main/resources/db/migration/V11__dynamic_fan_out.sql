-- Dynamic fan-out / fan-in (ADR 0006). All columns are nullable without defaults, so no table rewrite.
--
-- fan_out             source rows: the fan-outs (FanOutSpec array) the worker materialises when the task succeeds
-- fan_out_expanded_at source rows: set by the materialising completion, in the transaction that creates the children
-- fan_in              join rows: {"keys": [...], "maxBytes": n}, the fan-outs whose children's outputs the join gets
-- fan_out_key         child rows: key of their fan-out
-- fan_out_index       child rows: position of their item
--
-- The second check makes invariant I8 a database rule: a completion that does not materialise (a worker from before
-- this change, or a future code path) cannot mark a source SUCCEEDED; it fails loudly instead of promoting a join
-- over children that were never created.
ALTER TABLE task_instance
    ADD COLUMN fan_out             jsonb,
    ADD COLUMN fan_out_expanded_at timestamptz,
    ADD COLUMN fan_in              jsonb,
    ADD COLUMN fan_out_key         text,
    ADD COLUMN fan_out_index       int,
    ADD CONSTRAINT ck_task_instance_fan_out_child CHECK ((fan_out_key IS NULL) = (fan_out_index IS NULL)),
    ADD CONSTRAINT ck_task_instance_fan_out_expanded
        CHECK (fan_out IS NULL OR state <> 'SUCCEEDED' OR fan_out_expanded_at IS NOT NULL);

-- One child per index; also serves the fan-in load (run, fan-out key, index order).
CREATE UNIQUE INDEX ux_task_instance_fan_out_child
    ON task_instance (run_id, fan_out_key, fan_out_index) WHERE fan_out_key IS NOT NULL;
