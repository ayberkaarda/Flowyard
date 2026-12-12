package dev.flowyard.api.workerapi;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The {@code worker_credential} table (ADR 0012). */
public class CredentialRepository {

    /** Credentials a deployment may hold; the snapshot of every replica holds all of them. */
    public static final int MAX_CREDENTIALS = 1000;

    /** One credential as the snapshot and the operator routes see it; never the secret. */
    public record Credential(String name, byte[] secretDigest, int maxLeases, String note, OffsetDateTime createdAt,
            OffsetDateTime expiresAt, OffsetDateTime revokedAt, OffsetDateTime lastUsedAt) {
    }

    /** A credential with its live sessions and leases, for {@code GET /worker-credentials}. */
    public record Listed(String name, int maxLeases, String note, OffsetDateTime createdAt, OffsetDateTime expiresAt,
            OffsetDateTime revokedAt, OffsetDateTime lastUsedAt, long liveSessions, long liveLeases) {
    }

    private static final String COLUMNS = """
            name, secret_digest, max_leases, note, created_at, expires_at, revoked_at, last_used_at""";

    private final JdbcClient jdbc;

    public CredentialRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Every credential, for the snapshot. The snapshot's repository runs on a template with a query timeout, so a
     * stalled database cannot hold the reload.
     */
    public List<Credential> all() {
        return jdbc.sql("SELECT " + COLUMNS + " FROM worker_credential ORDER BY name")
                .query(Credential.class).list();
    }

    public long count() {
        return jdbc.sql("SELECT count(*) FROM worker_credential").query(Long.class).single();
    }

    public Optional<Credential> find(String name) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM worker_credential WHERE name = :name").param("name", name)
                .query(Credential.class).optional();
    }

    /**
     * Inserts a credential while fewer than {@link #MAX_CREDENTIALS} exist; false when the name is taken or the table
     * is full (nothing changed). Concurrent creates can overshoot the cap by a few; the snapshot loads every row, so
     * none is ever dropped.
     */
    public boolean insert(String name, byte[] digest, int maxLeases, String note, OffsetDateTime expiresAt) {
        return jdbc.sql("""
                INSERT INTO worker_credential (name, secret_digest, max_leases, note, expires_at)
                SELECT CAST(:name AS text), CAST(:digest AS bytea), CAST(:maxLeases AS int), CAST(:note AS text),
                       CAST(:expiresAt AS timestamptz)
                WHERE (SELECT count(*) FROM worker_credential) < :max
                ON CONFLICT (name) DO NOTHING""")
                .param("max", MAX_CREDENTIALS)
                .param("name", name).param("digest", digest).param("maxLeases", maxLeases).param("note", note)
                .param("expiresAt", expiresAt).update() == 1;
    }

    /** Marks the credential revoked (idempotent); false when it does not exist. */
    public boolean revoke(String name) {
        return jdbc.sql("""
                UPDATE worker_credential SET revoked_at = coalesce(revoked_at, now()) WHERE name = :name""")
                .param("name", name).update() == 1;
    }

    public void touch(String name) {
        jdbc.sql("UPDATE worker_credential SET last_used_at = now() WHERE name = :name").param("name", name).update();
    }

    public List<Listed> list() {
        return jdbc.sql("""
                SELECT c.name, c.max_leases, c.note, c.created_at, c.expires_at, c.revoked_at, c.last_used_at,
                       (SELECT count(*) FROM worker_session s WHERE s.credential = c.name AND s.ended_at IS NULL
                          AND s.replaced_at IS NULL AND s.last_seen > now() - interval '1 minute') AS live_sessions,
                       (SELECT count(*) FROM task_instance t WHERE t.state = 'RUNNING'
                          AND t.worker_id LIKE c.name || ':%') AS live_leases
                FROM worker_credential c ORDER BY c.name""")
                .query(Listed.class).list();
    }
}
