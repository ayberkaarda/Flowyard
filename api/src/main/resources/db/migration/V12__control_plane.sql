-- Highly available control plane (ADR 0007).
--
-- Leader election: every API replica holds one dedicated connection (application_name flowyard-control/<instanceId>)
-- and competes for the session-level advisory lock (1179408708, 1). The holder is the leader. Taking the lock starts a
-- term: the elector increments the epoch of the single row below, on its own connection and in a statement of its
-- own. The epoch is the leader's fencing token for its job loops and the handover counter. There is no instance table
-- and no heartbeat write: the replicas are the sessions of pg_stat_activity, the leader is the one holding the lock in
-- pg_locks.
CREATE TABLE control_plane_leader (
    id          smallint    PRIMARY KEY CHECK (id = 1),
    epoch       bigint      NOT NULL,
    instance_id text        CHECK (char_length(instance_id) BETWEEN 1 AND 40),
    acquired_at timestamptz
);

INSERT INTO control_plane_leader (id, epoch) VALUES (1, 0);

-- leader.changed on the event stream, like every other event (ADR 0005): an outbox row written by the transaction that
-- starts the term, no NOTIFY. No runId: every stream receives it.
CREATE FUNCTION flowyard_notify_leader() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    INSERT INTO event_outbox (payload) VALUES (json_build_object(
        'type', 'leader.changed',
        'epoch', NEW.epoch,
        'instanceId', NEW.instance_id,
        'ts', flowyard_iso(NEW.acquired_at))::text);
    RETURN NULL;
END $$;

CREATE TRIGGER control_plane_leader_notify
    AFTER UPDATE OF epoch ON control_plane_leader
    FOR EACH ROW WHEN (NEW.epoch <> OLD.epoch) EXECUTE FUNCTION flowyard_notify_leader();

-- Single-use stream tickets, shared by every replica. A ticket is a random nonce with a MAC; only the SHA-256 digest
-- of the ticket is stored, never the ticket. Redeeming deletes the row, so a ticket opens one stream on whichever
-- replica it reaches. UNLOGGED: a database crash invalidates outstanding tickets (an API restart did before), and
-- issuing or redeeming one writes no WAL.
CREATE UNLOGGED TABLE event_ticket (
    digest     bytea       PRIMARY KEY CHECK (octet_length(digest) = 32),
    expires_at timestamptz NOT NULL
);

CREATE INDEX ix_event_ticket_expires ON event_ticket (expires_at);
