-- Flowyard core schema: workflow definitions, runs, task instances, DAG edges, logs, dead letters.

-- Versioned workflow definitions (DAG stored as jsonb).
CREATE TABLE workflow_def (
    id          uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    name        text        NOT NULL,
    version     int         NOT NULL CHECK (version > 0),
    definition  jsonb       NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_workflow_def_name_version UNIQUE (name, version)
);

-- One execution of a workflow definition.
CREATE TABLE run (
    id              uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    workflow_def_id uuid        NOT NULL REFERENCES workflow_def (id),
    state           text        NOT NULL DEFAULT 'PENDING',
    params          jsonb       NOT NULL DEFAULT '{}'::jsonb,
    created_at      timestamptz NOT NULL DEFAULT now(),
    finished_at     timestamptz,
    CONSTRAINT ck_run_state CHECK (state IN ('PENDING', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELLED'))
);

CREATE INDEX ix_run_workflow_def ON run (workflow_def_id);

-- One node of a run's DAG; the unit workers claim, lease and complete.
CREATE TABLE task_instance (
    id              uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    run_id          uuid        NOT NULL REFERENCES run (id) ON DELETE CASCADE,
    task_key        text        NOT NULL,
    handler         text        NOT NULL,
    state           text        NOT NULL DEFAULT 'PENDING',
    attempt         int         NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    max_attempts    int         NOT NULL DEFAULT 3 CHECK (max_attempts >= 1),
    available_at    timestamptz NOT NULL DEFAULT now(),
    lease_until     timestamptz,
    lease_token     uuid,
    worker_id       text,
    idempotency_key text,
    input           jsonb,
    output          jsonb,
    error           text,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_task_instance_run_key UNIQUE (run_id, task_key),
    CONSTRAINT ck_task_instance_state CHECK (state IN (
        'PENDING', 'READY', 'RUNNING', 'SUCCEEDED',
        'FAILED_RETRYABLE', 'DEAD', 'CANCELLED', 'UPSTREAM_FAILED'))
);

-- Claim query: oldest available READY task first (FOR UPDATE SKIP LOCKED).
CREATE INDEX ix_task_instance_ready ON task_instance (available_at) WHERE state = 'READY';

-- Lease reaper: RUNNING tasks whose lease has expired.
CREATE INDEX ix_task_instance_lease ON task_instance (lease_until) WHERE state = 'RUNNING';

-- DAG edges of a run, expressed with task keys.
CREATE TABLE task_edge (
    run_id     uuid NOT NULL REFERENCES run (id) ON DELETE CASCADE,
    parent_key text NOT NULL,
    child_key  text NOT NULL,
    CONSTRAINT pk_task_edge PRIMARY KEY (run_id, parent_key, child_key),
    CONSTRAINT ck_task_edge_no_self_loop CHECK (parent_key <> child_key),
    CONSTRAINT fk_task_edge_parent FOREIGN KEY (run_id, parent_key)
        REFERENCES task_instance (run_id, task_key) ON DELETE CASCADE,
    CONSTRAINT fk_task_edge_child FOREIGN KEY (run_id, child_key)
        REFERENCES task_instance (run_id, task_key) ON DELETE CASCADE
);

-- Reverse lookup: parents of a given child (scheduler promotion check).
CREATE INDEX ix_task_edge_child ON task_edge (run_id, child_key);

-- Append-only log lines emitted by handlers.
CREATE TABLE task_log (
    id               bigserial   PRIMARY KEY,
    task_instance_id uuid        NOT NULL REFERENCES task_instance (id) ON DELETE CASCADE,
    attempt          int         NOT NULL,
    ts               timestamptz NOT NULL DEFAULT now(),
    level            text        NOT NULL,
    message          text        NOT NULL
);

CREATE INDEX ix_task_log_task ON task_log (task_instance_id, id);

-- Tasks that exhausted their attempts; removed on manual requeue.
CREATE TABLE dead_letter (
    task_instance_id uuid        PRIMARY KEY REFERENCES task_instance (id) ON DELETE CASCADE,
    reason           text        NOT NULL,
    moved_at         timestamptz NOT NULL DEFAULT now()
);
