package dev.flowyard.api.scheduling;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** {@code scheduling_tenant} (weights) and {@code scheduling_sample} (the sampler's series), ADR 0010. */
@Repository
public class SchedulingRepository {

    /** A weight row. */
    public record TenantRow(String tenant, int weight, String description, OffsetDateTime createdAt,
            OffsetDateTime updatedAt) {
    }

    /** One tenant in one sample; {@code availableByPriority} is JSON text {"priority": count}. */
    public record SampleRow(OffsetDateTime ts, String tenant, int weight, int running, int available, int delayed,
            Long oldestWaitMs, String availableByPriority) {
    }

    /**
     * One sample: a row per tenant with a lane or a running task. The lanes come from a skip scan of
     * {@code ix_task_instance_ready_fair}, plus the pass marker row; each lane's available and delayed counts stop at {@code :cap} (a
     * {@code LIMIT} inside the count) and so do the tenant's sums, so a sample costs at most {@code cap} index entries
     * per lane and direction, whatever the backlog. The running counts read the RUNNING rows once. Parameters:
     * {@code cap}.
     */
    static final String SAMPLE = """
            INSERT INTO scheduling_sample (ts, tenant, weight, running, available, delayed, oldest_wait_ms,
                                           available_by_priority)
            WITH RECURSIVE lanes(tenant, priority) AS (
                    (SELECT t.tenant, t.priority FROM task_instance t WHERE t.state = 'READY'
                     ORDER BY t.tenant, t.priority LIMIT 1)
                UNION ALL
                    SELECT n.tenant, n.priority FROM lanes l
                    CROSS JOIN LATERAL (
                        SELECT t.tenant, t.priority FROM task_instance t
                        WHERE t.state = 'READY' AND (t.tenant, t.priority) > (l.tenant, l.priority)
                        ORDER BY t.tenant, t.priority LIMIT 1) n),
            lane_counts AS MATERIALIZED (
                SELECT l.tenant, l.priority,
                       (SELECT count(*) FROM (
                            SELECT 1 FROM task_instance t
                            WHERE t.state = 'READY'
                              AND (t.tenant, t.priority, t.available_at) >= (l.tenant, l.priority, '-infinity')
                              AND (t.tenant, t.priority, t.available_at) <= (l.tenant, l.priority, now())
                            LIMIT :cap) a) AS available,
                       (SELECT count(*) FROM (
                            SELECT 1 FROM task_instance t
                            WHERE t.state = 'READY'
                              AND (t.tenant, t.priority, t.available_at) > (l.tenant, l.priority, now())
                              AND (t.tenant, t.priority, t.available_at) <= (l.tenant, l.priority, 'infinity')
                            LIMIT :cap) d) AS delayed,
                       (SELECT t.available_at FROM task_instance t
                        WHERE t.state = 'READY'
                          AND (t.tenant, t.priority, t.available_at) >= (l.tenant, l.priority, '-infinity')
                          AND (t.tenant, t.priority, t.available_at) <= (l.tenant, l.priority, now())
                        ORDER BY t.tenant, t.priority, t.available_at LIMIT 1) AS head_at
                FROM lanes l),
            running AS MATERIALIZED (
                SELECT tenant, count(*) AS n FROM task_instance WHERE state = 'RUNNING' GROUP BY tenant),
            per_tenant AS (
                SELECT c.tenant, sum(c.available) AS available, sum(c.delayed) AS delayed, min(c.head_at) AS head_at,
                       coalesce(jsonb_object_agg(c.priority::text, c.available) FILTER (WHERE c.available > 0),
                                '{}'::jsonb) AS by_priority
                FROM lane_counts c GROUP BY c.tenant),
            all_tenants AS (
                SELECT tenant FROM per_tenant UNION SELECT tenant FROM running)
            SELECT now(), a.tenant, coalesce(w.weight, 1), coalesce(r.n, 0),
                   least(coalesce(p.available, 0), :cap), least(coalesce(p.delayed, 0), :cap),
                   (EXTRACT(EPOCH FROM (now() - p.head_at)) * 1000)::bigint,
                   coalesce(p.by_priority, '{}'::jsonb)
            FROM all_tenants a
            LEFT JOIN per_tenant p ON p.tenant = a.tenant
            LEFT JOIN running r ON r.tenant = a.tenant
            LEFT JOIN scheduling_tenant w ON w.tenant = a.tenant
            UNION ALL
            SELECT now(), '', 0, 0, 0, 0, NULL, '{}'::jsonb
            RETURNING ts, tenant, weight, running, available, delayed, oldest_wait_ms,
                      available_by_priority::text AS available_by_priority""";

    /**
     * Tenant of the row every pass writes besides one row per tenant ({@value}): the pass happened, so an idle system
     * reads as a recent sample with no tenant rather than as the last busy one.
     */
    public static final String PASS_MARKER = "";

    /** One sample: its time ({@code null} when there is none) and its tenant rows (without the pass marker). */
    public record Sample(OffsetDateTime ts, List<SampleRow> rows) {
    }

    static final String PRUNE =
            "DELETE FROM scheduling_sample WHERE ts < now() - :retentionMillis * interval '1 millisecond'";

    private static final String SAMPLE_COLUMNS = """
            ts, tenant, weight, running, available, delayed, oldest_wait_ms,
            available_by_priority::text AS available_by_priority""";

    private final JdbcClient jdbc;

    public SchedulingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Writes one sample (always at least its pass marker); returns the tenant rows written. */
    public List<SampleRow> sample(int cap) {
        return jdbc.sql(SAMPLE).param("cap", cap).query(SampleRow.class).list().stream()
                .filter(r -> !PASS_MARKER.equals(r.tenant())).toList();
    }

    /** Deletes the samples older than {@code retentionMillis}. */
    public int prune(long retentionMillis) {
        return jdbc.sql(PRUNE).param("retentionMillis", retentionMillis).update();
    }

    /** The latest sample; an idle pass is a sample with no tenant row. */
    public Sample latest() {
        List<SampleRow> rows = jdbc.sql("SELECT " + SAMPLE_COLUMNS + " FROM scheduling_sample "
                        + "WHERE ts = (SELECT max(ts) FROM scheduling_sample) ORDER BY tenant")
                .query(SampleRow.class)
                .list();
        OffsetDateTime ts = rows.isEmpty() ? null : rows.get(0).ts();
        return new Sample(ts, rows.stream().filter(r -> !PASS_MARKER.equals(r.tenant())).toList());
    }

    /** Every sample row of the last {@code minutes}, oldest first, pass markers ({@link #PASS_MARKER}) included. */
    public List<SampleRow> since(int minutes) {
        return jdbc.sql("SELECT " + SAMPLE_COLUMNS + " FROM scheduling_sample "
                        + "WHERE ts >= now() - :minutes * interval '1 minute' ORDER BY ts, tenant")
                .param("minutes", minutes)
                .query(SampleRow.class)
                .list();
    }

    public List<TenantRow> tenants() {
        return jdbc.sql("SELECT tenant, weight, description, created_at, updated_at FROM scheduling_tenant "
                        + "ORDER BY tenant")
                .query(TenantRow.class)
                .list();
    }

    public Optional<TenantRow> tenant(String tenant) {
        return jdbc.sql("SELECT tenant, weight, description, created_at, updated_at FROM scheduling_tenant "
                        + "WHERE tenant = :tenant")
                .param("tenant", tenant)
                .query(TenantRow.class)
                .optional();
    }

    /** Inserts or updates a weight row (one row lock, nothing else). */
    public TenantRow upsert(String tenant, int weight, String description) {
        return jdbc.sql("""
                        INSERT INTO scheduling_tenant (tenant, weight, description)
                        VALUES (:tenant, :weight, :description)
                        ON CONFLICT (tenant) DO UPDATE SET weight = EXCLUDED.weight,
                            description = EXCLUDED.description, updated_at = clock_timestamp()
                        RETURNING tenant, weight, description, created_at, updated_at""")
                .param("tenant", tenant)
                .param("weight", weight)
                .param("description", description)
                .query(TenantRow.class)
                .single();
    }

    /** Deletes a weight row; {@code false} when there was none. */
    public boolean delete(String tenant) {
        return jdbc.sql("DELETE FROM scheduling_tenant WHERE tenant = :tenant").param("tenant", tenant).update() > 0;
    }
}
