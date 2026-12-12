-- Worker API (ADR 0012): credentials of remote workers and their sessions. No change to task_instance.

-- One row per worker credential. Only the SHA-256 digest of the secret is stored; the token fyw_<name>_<secret> is
-- shown once, when the credential is created. Rotation is a new credential plus a revoke of the old one.
CREATE TABLE worker_credential (
    name          text        PRIMARY KEY CHECK (name ~ '^[a-z0-9][a-z0-9-]{0,39}$'),
    secret_digest bytea       NOT NULL CHECK (octet_length(secret_digest) = 32),
    max_leases    int         NOT NULL DEFAULT 256 CHECK (max_leases BETWEEN 1 AND 100000),
    note          text        CHECK (char_length(note) <= 200),
    created_at    timestamptz NOT NULL DEFAULT now(),
    expires_at    timestamptz,
    revoked_at    timestamptz,
    last_used_at  timestamptz
);

-- Remote worker sessions only. UNLOGGED: after a database crash workers register again (404 SESSION_UNKNOWN).
-- worker_id is <credential>:<instance>.
CREATE UNLOGGED TABLE worker_session (
    session_id  uuid        PRIMARY KEY,
    worker_id   text        NOT NULL CHECK (char_length(worker_id) BETWEEN 3 AND 141),
    credential  text        NOT NULL REFERENCES worker_credential (name),
    incarnation uuid        NOT NULL,
    kind        text        NOT NULL CHECK (kind ~ '^[a-z0-9-]{1,20}$'),
    version     text        CHECK (char_length(version) <= 40),
    handlers    text[]      NOT NULL,
    concurrency int         NOT NULL CHECK (concurrency BETWEEN 1 AND 1000),
    started_at  timestamptz NOT NULL DEFAULT now(),
    last_seen   timestamptz NOT NULL DEFAULT now(),
    ended_at    timestamptz,
    replaced_at timestamptz
);

-- At most one current session per worker id.
CREATE UNIQUE INDEX ux_worker_session_current ON worker_session (worker_id)
    WHERE ended_at IS NULL AND replaced_at IS NULL;

CREATE INDEX ix_worker_session_credential ON worker_session (credential, last_seen);
