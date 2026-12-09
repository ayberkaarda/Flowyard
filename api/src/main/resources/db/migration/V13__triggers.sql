-- Triggers (ADR 0008): cron schedules and webhooks that start runs.
--
-- trigger_def holds both kinds. A firing (a cron slot, a webhook delivery, a manual fire) happens in one
-- transaction that locks the trigger row first; the unique constraints of trigger_firing are the backstop, so a slot
-- or a delivery never starts two runs, whichever replica (or two of them, for a few seconds) fires it.
CREATE TABLE trigger_def (
    id                     uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    name                   text        NOT NULL UNIQUE CHECK (name ~ '^[a-z0-9][a-z0-9._-]{0,62}$'),
    kind                   text        NOT NULL CHECK (kind IN ('CRON', 'WEBHOOK')),
    workflow_name          text        NOT NULL CHECK (char_length(workflow_name) BETWEEN 1 AND 200),
    workflow_version       int         CHECK (workflow_version > 0),         -- null: latest at fire time
    params                 jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(params) = 'object'),
    enabled                boolean     NOT NULL DEFAULT true,
    description            text        CHECK (char_length(description) <= 500),
    -- CRON
    cron_expression        text        CHECK (char_length(cron_expression) <= 200), -- as entered; normalized on read
    timezone               text,
    missed_run_policy      text        CHECK (missed_run_policy IN ('SKIP', 'RUN_ONCE', 'RUN_ALL')),
    catch_up_limit         int         CHECK (catch_up_limit BETWEEN 1 AND 100),
    next_fire_at           timestamptz,                                      -- earliest slot not yet handled
    -- WEBHOOK
    secret_enc             bytea,                                            -- nonce(12) || ciphertext || tag(16)
    secret_key_id          bytea       CHECK (octet_length(secret_key_id) = 8),
    secret_hint            text,                                             -- last 4 characters of the secret
    secret_revision        int         NOT NULL DEFAULT 0,                   -- +1 on every rotation
    secret_rotated_at      timestamptz,
    previous_secret_enc    bytea,
    previous_secret_key_id bytea       CHECK (octet_length(previous_secret_key_id) = 8),
    previous_secret_until  timestamptz,
    body_param             text        CHECK (body_param ~ '^[A-Za-z_][A-Za-z0-9_]{0,63}$'),
    mappings               jsonb       NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(mappings) = 'object'),
    rate_limit_per_minute  int         CHECK (rate_limit_per_minute BETWEEN 1 AND 600),
    created_at             timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at             timestamptz NOT NULL DEFAULT clock_timestamp(), -- user changes only, never firings
    CONSTRAINT ck_trigger_def_cron CHECK (kind <> 'CRON' OR (cron_expression IS NOT NULL AND timezone IS NOT NULL
        AND missed_run_policy IS NOT NULL AND catch_up_limit IS NOT NULL AND secret_enc IS NULL)),
    CONSTRAINT ck_trigger_def_webhook CHECK (kind <> 'WEBHOOK' OR (secret_enc IS NOT NULL
        AND secret_key_id IS NOT NULL AND rate_limit_per_minute IS NOT NULL AND cron_expression IS NULL
        AND next_fire_at IS NULL))
);

-- The leader's scan: enabled cron triggers by due time.
CREATE INDEX ix_trigger_def_due ON trigger_def (next_fire_at) WHERE kind = 'CRON' AND enabled;

CREATE TABLE trigger_firing (
    id                  bigserial   PRIMARY KEY,
    trigger_id          uuid        NOT NULL REFERENCES trigger_def (id) ON DELETE CASCADE,
    source              text        NOT NULL CHECK (source IN ('SCHEDULE', 'CATCH_UP', 'MANUAL', 'WEBHOOK')),
    scheduled_for       timestamptz,                                  -- the cron slot; null for MANUAL and WEBHOOK
    dedupe_key          bytea       CHECK (octet_length(dedupe_key) = 32),   -- WEBHOOK only
    outcome             text        NOT NULL CHECK (outcome IN ('STARTED', 'SKIPPED', 'FAILED')),
    reason              text        CHECK (char_length(reason) <= 1000),
    missed_count        int         CHECK (missed_count >= 1),       -- slots this row stands for (missed rows only)
    missed_count_capped boolean     NOT NULL DEFAULT false,          -- the count stopped at its cap ("or more")
    run_id              uuid        UNIQUE REFERENCES run (id) ON DELETE SET NULL,
    leader_epoch        bigint,                                       -- term that wrote a SCHEDULE/CATCH_UP row
    fired_at            timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT uq_trigger_firing_slot UNIQUE (trigger_id, scheduled_for),
    CONSTRAINT uq_trigger_firing_delivery UNIQUE (trigger_id, dedupe_key),
    CONSTRAINT ck_trigger_firing_run CHECK (run_id IS NULL OR outcome = 'STARTED')
);

-- History pages (newest first) and the webhook rate limit (firings of the last minute).
CREATE INDEX ix_trigger_firing_trigger ON trigger_firing (trigger_id, id DESC);
CREATE INDEX ix_trigger_firing_recent ON trigger_firing (trigger_id, fired_at);

-- trigger.changed on the event stream (ADR 0005 style: an outbox row in the changing transaction, no NOTIFY). Only
-- user changes: the firing loop moves next_fire_at without touching updated_at, and a secret re-wrap keeps both.
CREATE FUNCTION flowyard_notify_trigger() RETURNS trigger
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
        'ts', flowyard_iso(CASE WHEN TG_OP = 'DELETE' THEN clock_timestamp() ELSE rec.updated_at END))::text);
    RETURN NULL;
END $$;

CREATE TRIGGER trigger_def_notify AFTER INSERT OR DELETE ON trigger_def
    FOR EACH ROW EXECUTE FUNCTION flowyard_notify_trigger();
CREATE TRIGGER trigger_def_notify_update AFTER UPDATE ON trigger_def
    FOR EACH ROW WHEN (OLD.updated_at IS DISTINCT FROM NEW.updated_at OR OLD.enabled IS DISTINCT FROM NEW.enabled)
    EXECUTE FUNCTION flowyard_notify_trigger();

-- trigger.fired: one per firing row, complete at insert (the row is inserted once, with its final values, after the
-- run and after the cursor move of the same transaction, so name, kind and next_fire_at are the committed ones).
CREATE FUNCTION flowyard_notify_firing() RETURNS trigger
    LANGUAGE plpgsql
AS $$
DECLARE
    def trigger_def;
BEGIN
    SELECT * INTO def FROM trigger_def WHERE id = NEW.trigger_id;
    INSERT INTO event_outbox (payload) VALUES (json_build_object(
        'type', 'trigger.fired',
        'triggerId', NEW.trigger_id,
        'triggerName', def.name,
        'kind', def.kind,
        'firingId', NEW.id,
        'source', NEW.source,
        'scheduledFor', flowyard_iso(NEW.scheduled_for),
        'outcome', NEW.outcome,
        'reason', NEW.reason,
        'runId', NEW.run_id,
        'missedCount', NEW.missed_count,
        'missedCountCapped', NEW.missed_count_capped,
        'leaderEpoch', NEW.leader_epoch,
        'nextFireAt', flowyard_iso(def.next_fire_at),
        'ts', flowyard_iso(NEW.fired_at))::text);
    RETURN NULL;
END $$;

CREATE TRIGGER trigger_firing_notify AFTER INSERT ON trigger_firing
    FOR EACH ROW EXECUTE FUNCTION flowyard_notify_firing();
