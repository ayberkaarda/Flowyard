package dev.flowyard.api.trigger;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Access to {@code trigger_def} and {@code trigger_firing} (migration V13). */
@Repository
public class TriggerRepository {

    /** One trigger row (both kinds; the columns of the other kind are null). */
    public record TriggerRow(UUID id, String name, String kind, String workflowName, Integer workflowVersion,
            String params, boolean enabled, String description, String cronExpression, String timezone,
            String missedRunPolicy, Integer catchUpLimit, OffsetDateTime nextFireAt, byte[] secretEnc,
            byte[] secretKeyId, String secretHint, int secretRevision, OffsetDateTime secretRotatedAt,
            byte[] previousSecretEnc, byte[] previousSecretKeyId, OffsetDateTime previousSecretUntil,
            String bodyParam, String mappings, Integer rateLimitPerMinute, OffsetDateTime createdAt,
            OffsetDateTime updatedAt, String tenant, Integer priority) {

        public boolean isCron() {
            return "CRON".equals(kind);
        }

        public boolean isWebhook() {
            return "WEBHOOK".equals(kind);
        }
    }

    /** One firing row. */
    public record FiringRow(long id, UUID triggerId, String source, OffsetDateTime scheduledFor, String outcome,
            String reason, Integer missedCount, boolean missedCountCapped, UUID runId, Long leaderEpoch,
            OffsetDateTime firedAt) {
    }

    /** A firing row to insert (its id and fired_at come from the database). */
    public record NewFiring(UUID triggerId, String source, Instant scheduledFor, byte[] dedupeKey, String outcome,
            String reason, Integer missedCount, boolean missedCountCapped, UUID runId, Long leaderEpoch) {
    }

    static final String COLUMNS = """
            id, name, kind, workflow_name, workflow_version, params::text AS params, enabled, description,
            cron_expression, timezone, missed_run_policy, catch_up_limit, next_fire_at, secret_enc, secret_key_id,
            secret_hint, secret_revision, secret_rotated_at, previous_secret_enc, previous_secret_key_id,
            previous_secret_until, body_param, mappings::text AS mappings, rate_limit_per_minute, created_at,
            updated_at, tenant, priority""";

    static final String FIRING_COLUMNS = """
            id, trigger_id, source, scheduled_for, outcome, reason, missed_count, missed_count_capped, run_id,
            leader_epoch, fired_at""";

    private final JdbcClient jdbc;

    public TriggerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The database clock ({@code clock_timestamp()}), the shared clock of every trigger decision. */
    public Instant now() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
    }

    /** Sets the firing timeouts for the rest of the current transaction (values in milliseconds). */
    public void setLocalTimeouts(long statementMillis, long idleMillis, Long lockMillis) {
        jdbc.sql("SET LOCAL statement_timeout = " + statementMillis).update();
        jdbc.sql("SET LOCAL idle_in_transaction_session_timeout = " + idleMillis).update();
        if (lockMillis != null) {
            jdbc.sql("SET LOCAL lock_timeout = " + lockMillis).update();
        }
    }

    public Optional<TriggerRow> find(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM trigger_def WHERE id = :id").param("id", id)
                .query(TriggerRow.class).optional();
    }

    /**
     * Locks the row ({@code FOR UPDATE}); with {@code skipLocked} a row another transaction holds is not waited for
     * (empty result). {@code lock=false} only reads (a test hook that bypasses the lock).
     */
    public Optional<TriggerRow> lock(UUID id, boolean skipLocked, boolean lock) {
        String suffix = !lock ? "" : skipLocked ? " FOR UPDATE SKIP LOCKED" : " FOR UPDATE";
        return jdbc.sql("SELECT " + COLUMNS + " FROM trigger_def WHERE id = :id" + suffix).param("id", id)
                .query(TriggerRow.class).optional();
    }

    public List<TriggerRow> list(String kind, String workflow, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM trigger_def WHERE (CAST(:kind AS text) IS NULL OR kind = :kind) "
                        + "AND (CAST(:workflow AS text) IS NULL OR workflow_name = :workflow) ORDER BY name LIMIT :limit")
                .param("kind", kind).param("workflow", workflow).param("limit", limit)
                .query(TriggerRow.class).list();
    }

    public long count() {
        return jdbc.sql("SELECT count(*) FROM trigger_def").query(Long.class).single();
    }

    /** Serializes creations, so the {@code max-triggers} check and the insert are one decision. */
    public void lockCreation() {
        jdbc.sql("SELECT pg_advisory_xact_lock(1179408708, 8)").query().listOfRows();
    }

    /** A due trigger and its cursor, the position of the scan. */
    public record Due(UUID id, OffsetDateTime nextFireAt) {
    }

    /**
     * Enabled cron triggers whose cursor is due at {@code now}, by {@code (next_fire_at, id)} after the given position
     * (null: from the start), so a pass pages through the whole due set instead of re-reading its oldest rows.
     */
    public List<Due> dueAfter(Instant now, OffsetDateTime afterNext, UUID afterId, int limit) {
        return jdbc.sql("""
                        SELECT id, next_fire_at FROM trigger_def
                        WHERE kind = 'CRON' AND enabled AND next_fire_at <= :now
                          AND (CAST(:afterNext AS timestamptz) IS NULL
                               OR (next_fire_at, id) > (CAST(:afterNext AS timestamptz), CAST(:afterId AS uuid)))
                        ORDER BY next_fire_at, id LIMIT :limit""")
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("afterNext", afterNext).param("afterId", afterId).param("limit", limit)
                .query(Due.class).list();
    }

    /** Enabled cron triggers whose cursor is due, oldest first. */
    public List<UUID> dueIds(Instant now, int limit) {
        return jdbc.sql("""
                        SELECT id FROM trigger_def WHERE kind = 'CRON' AND enabled AND next_fire_at <= :now
                        ORDER BY next_fire_at LIMIT :limit""")
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC)).param("limit", limit)
                .query(UUID.class).list();
    }

    /** {@code max(now - next_fire_at)} over enabled cron triggers, 0 when none is due (seconds). */
    public double overdueSeconds() {
        Double value = jdbc.sql("""
                        SELECT coalesce(extract(epoch FROM clock_timestamp() - min(next_fire_at))::float8, 0)
                        FROM trigger_def WHERE kind = 'CRON' AND enabled AND next_fire_at <= clock_timestamp()""")
                .query(Double.class).single();
        return value == null ? 0 : Math.max(0, value);
    }

    /** Trigger counts by kind and enabled. */
    public List<Map<String, Object>> countsByKindAndState() {
        return jdbc.sql("SELECT kind, enabled, count(*) AS n FROM trigger_def GROUP BY kind, enabled").query()
                .listOfRows();
    }

    /** Moves the cursor; never touches {@code updated_at} (no {@code trigger.changed}). */
    public void moveCursor(UUID id, Instant nextFireAt) {
        jdbc.sql("UPDATE trigger_def SET next_fire_at = :next WHERE id = :id")
                .param("next", nextFireAt == null ? null : OffsetDateTime.ofInstant(nextFireAt, ZoneOffset.UTC))
                .param("id", id).update();
    }

    public FiringRow insertFiring(NewFiring f) {
        return jdbc.sql("""
                        INSERT INTO trigger_firing (trigger_id, source, scheduled_for, dedupe_key, outcome, reason,
                                                    missed_count, missed_count_capped, run_id, leader_epoch)
                        VALUES (:triggerId, :source, :scheduledFor, :dedupeKey, :outcome, :reason, :missedCount,
                                :capped, :runId, :epoch)
                        RETURNING\s""" + FIRING_COLUMNS)
                .param("triggerId", f.triggerId())
                .param("source", f.source())
                .param("scheduledFor", f.scheduledFor() == null ? null
                        : OffsetDateTime.ofInstant(f.scheduledFor(), ZoneOffset.UTC))
                .param("dedupeKey", f.dedupeKey())
                .param("outcome", f.outcome())
                .param("reason", f.reason())
                .param("missedCount", f.missedCount())
                .param("capped", f.missedCountCapped())
                .param("runId", f.runId())
                .param("epoch", f.leaderEpoch())
                .query(FiringRow.class).single();
    }

    public Optional<FiringRow> findByDedupeKey(UUID triggerId, byte[] dedupeKey) {
        return jdbc.sql("SELECT " + FIRING_COLUMNS + " FROM trigger_firing WHERE trigger_id = :id AND dedupe_key = :key")
                .param("id", triggerId).param("key", dedupeKey).query(FiringRow.class).optional();
    }

    /** Firings of the last minute that count against the webhook rate limit, and the oldest of them. */
    public record RecentFirings(long count, OffsetDateTime oldest) {
    }

    public RecentFirings recentRateLimited(UUID triggerId, Instant now) {
        return jdbc.sql("""
                        SELECT count(*) AS count, min(fired_at) AS oldest FROM trigger_firing
                        WHERE trigger_id = :id AND fired_at > :since AND source IN ('SCHEDULE', 'CATCH_UP', 'WEBHOOK')""")
                .param("id", triggerId)
                .param("since", OffsetDateTime.ofInstant(now.minusSeconds(60), ZoneOffset.UTC))
                .query(RecentFirings.class).single();
    }

    /** Newest first, ids below {@code beforeId} when given. */
    public List<FiringRow> firings(UUID triggerId, Long beforeId, int limit) {
        return jdbc.sql("SELECT " + FIRING_COLUMNS + " FROM trigger_firing WHERE trigger_id = :id "
                        + "AND (CAST(:before AS bigint) IS NULL OR id < :before) ORDER BY id DESC LIMIT :limit")
                .param("id", triggerId).param("before", beforeId).param("limit", limit)
                .query(FiringRow.class).list();
    }

    /** The newest firing of each of the given triggers. */
    public List<FiringRow> lastFirings(List<UUID> triggerIds) {
        if (triggerIds.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("SELECT f.* FROM unnest(CAST(string_to_array(:ids, ',') AS uuid[])) AS t(id) CROSS JOIN LATERAL (SELECT "
                        + FIRING_COLUMNS + " FROM trigger_firing WHERE trigger_id = t.id ORDER BY id DESC LIMIT 1) f")
                .param("ids", String.join(",", triggerIds.stream().map(UUID::toString).toList()))
                .query(FiringRow.class).list();
    }
}
