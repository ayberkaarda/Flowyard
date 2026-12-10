-- Fair scheduling between tenants (ADR 0010).

-- Run and task rows: tenant and priority. Added with constant defaults (no table rewrite: existing rows read
-- ('default', 5) from the catalog), then the defaults are dropped, so an insert that omits the columns gets them
-- from the BEFORE INSERT triggers below and never a placeholder. The checks are NOT VALID: existing rows hold the
-- constants, and validating would scan task_instance under the ALTER's exclusive lock. New rows are checked.
ALTER TABLE run
    ADD COLUMN tenant   text COLLATE "C" NOT NULL DEFAULT 'default',
    ADD COLUMN priority smallint         NOT NULL DEFAULT 5;
ALTER TABLE run ALTER COLUMN tenant DROP DEFAULT, ALTER COLUMN priority DROP DEFAULT;
ALTER TABLE run
    ADD CONSTRAINT ck_run_tenant   CHECK (tenant ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$') NOT VALID,
    ADD CONSTRAINT ck_run_priority CHECK (priority BETWEEN 0 AND 9) NOT VALID;

ALTER TABLE task_instance
    ADD COLUMN tenant   text COLLATE "C" NOT NULL DEFAULT 'default',
    ADD COLUMN priority smallint         NOT NULL DEFAULT 5;
ALTER TABLE task_instance ALTER COLUMN tenant DROP DEFAULT, ALTER COLUMN priority DROP DEFAULT;
ALTER TABLE task_instance ADD CONSTRAINT ck_task_instance_priority CHECK (priority BETWEEN 0 AND 9) NOT VALID;

-- Upgrade window: inserts by code that does not set the columns. NOT NULL is checked after BEFORE triggers; the
-- WHEN clause is false for current code, so it calls no function. To be dropped in a later version.
CREATE FUNCTION flowyard_run_scheduling() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    SELECT coalesce(NEW.tenant, d.definition #>> '{scheduling,tenant}', d.name),
           coalesce(NEW.priority, (d.definition #>> '{scheduling,priority}')::smallint, 5)
      INTO NEW.tenant, NEW.priority
      FROM workflow_def d WHERE d.id = NEW.workflow_def_id;
    RETURN NEW;
END $$;
CREATE TRIGGER run_scheduling BEFORE INSERT ON run FOR EACH ROW
    WHEN (NEW.tenant IS NULL OR NEW.priority IS NULL) EXECUTE FUNCTION flowyard_run_scheduling();

CREATE FUNCTION flowyard_task_scheduling() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    SELECT coalesce(NEW.tenant, r.tenant), coalesce(NEW.priority, r.priority)
      INTO NEW.tenant, NEW.priority FROM run r WHERE r.id = NEW.run_id;
    RETURN NEW;
END $$;
CREATE TRIGGER task_instance_scheduling BEFORE INSERT ON task_instance FOR EACH ROW
    WHEN (NEW.tenant IS NULL OR NEW.priority IS NULL) EXECUTE FUNCTION flowyard_task_scheduling();

-- The fair claim's index. An operator may have built it CONCURRENTLY beforehand; a failed concurrent build leaves an
-- invalid index of this name, which IF NOT EXISTS would silently keep, so that case stops the migration.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
               WHERE c.relname = 'ix_task_instance_ready_fair' AND NOT i.indisvalid) THEN
        RAISE EXCEPTION 'ix_task_instance_ready_fair exists but is invalid; drop it and migrate again';
    END IF;
END $$;
CREATE INDEX IF NOT EXISTS ix_task_instance_ready_fair
    ON task_instance (tenant, priority, available_at) WHERE state = 'READY';

-- Runs by tenant (the runs list filter).
CREATE INDEX ix_run_tenant ON run (tenant, created_at DESC);

-- Weights. A tenant without a row has weight 1.
CREATE TABLE scheduling_tenant (
    tenant      text COLLATE "C" PRIMARY KEY CHECK (tenant ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$'),
    weight      int  NOT NULL CHECK (weight BETWEEN 1 AND 100),
    description text CHECK (char_length(description) <= 500),
    created_at  timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at  timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- tenant.changed on the event stream: an outbox row in the changing transaction (ADR 0005). On delete the weight is
-- the one that now applies (1).
CREATE FUNCTION flowyard_notify_tenant() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        INSERT INTO event_outbox (payload) VALUES (json_build_object(
            'type', 'tenant.changed', 'tenant', OLD.tenant, 'weight', 1, 'change', 'deleted',
            'ts', flowyard_iso(clock_timestamp()))::text);
    ELSE
        INSERT INTO event_outbox (payload) VALUES (json_build_object(
            'type', 'tenant.changed', 'tenant', NEW.tenant, 'weight', NEW.weight,
            'change', CASE WHEN TG_OP = 'INSERT' THEN 'created' ELSE 'updated' END,
            'ts', flowyard_iso(NEW.updated_at))::text);
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER scheduling_tenant_notify AFTER INSERT OR UPDATE OR DELETE ON scheduling_tenant
    FOR EACH ROW EXECUTE FUNCTION flowyard_notify_tenant();

-- Triggers: optional overrides (null: fall back to the definition).
ALTER TABLE trigger_def
    ADD COLUMN tenant   text COLLATE "C" CHECK (tenant ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$'),
    ADD COLUMN priority smallint CHECK (priority BETWEEN 0 AND 9);

-- trigger.changed gains the two fields (additive); otherwise the function of V13 unchanged.
CREATE OR REPLACE FUNCTION flowyard_notify_trigger() RETURNS trigger
    LANGUAGE plpgsql
AS $$
DECLARE
    rec    trigger_def;
    change text;
BEGIN
    IF TG_OP = 'DELETE' THEN
        rec := OLD;
        change := 'deleted';
    ELSE
        rec := NEW;
        IF TG_OP = 'INSERT' THEN
            change := 'created';
        ELSIF OLD.enabled AND NOT NEW.enabled THEN
            change := 'paused';
        ELSIF NOT OLD.enabled AND NEW.enabled THEN
            change := 'resumed';
        ELSIF OLD.secret_revision IS DISTINCT FROM NEW.secret_revision THEN
            change := 'secret_rotated';
        ELSE
            change := 'updated';
        END IF;
    END IF;
    INSERT INTO event_outbox (payload) VALUES (json_build_object(
        'type', 'trigger.changed',
        'triggerId', rec.id,
        'name', rec.name,
        'kind', rec.kind,
        'change', change,
        'enabled', rec.enabled,
        'nextFireAt', flowyard_iso(rec.next_fire_at),
        'tenant', rec.tenant,
        'priority', rec.priority,
        'ts', flowyard_iso(CASE WHEN TG_OP = 'DELETE' THEN clock_timestamp() ELSE rec.updated_at END))::text);
    RETURN NULL;
END $$;

-- The fairness chart and the overview. UNLOGGED: a crash loses at most an hour of chart; sampling writes no WAL.
CREATE UNLOGGED TABLE scheduling_sample (
    ts             timestamptz      NOT NULL,
    tenant         text COLLATE "C" NOT NULL,
    weight         int              NOT NULL,
    running        int              NOT NULL,
    available      int              NOT NULL,   -- capped at ready-count-cap per tenant
    delayed        int              NOT NULL,   -- READY with available_at in the future, capped likewise
    oldest_wait_ms bigint,                      -- now() - oldest available_at; null when nothing is available
    -- Available rows per priority lane, {"<priority>": count}, each capped at ready-count-cap; lanes with none absent.
    available_by_priority jsonb     NOT NULL,
    CONSTRAINT pk_scheduling_sample PRIMARY KEY (ts, tenant)
);
