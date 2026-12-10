package dev.flowyard.api.history;

import dev.flowyard.api.leader.LeaderTask;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The leader's history retention loop {@value #LOOP} (ADR 0009, "Retention"). The clock is the history's own rest:
 * {@code last_entry_at}, set whenever the sequencer moves or discards an entry of the run. Runs are preselected
 * without locks (stored entries, old {@code last_entry_at}, run at rest); one batch is one transaction that waits for
 * no lock: the run row {@code FOR SHARE SKIP LOCKED}, the history lock with {@code try}, then a fresh statement decides
 * (at rest, no inbox and no pending row, still old) and at most {@code prune-batch} entries are deleted from the
 * lowest stored {@code seq} on, {@code first_seq} advancing by the rows deleted. A plain object; two may run at once.
 */
public class HistoryPruner implements LeaderTask {

    public static final String LOOP = "history-pruner";

    private static final Logger log = LoggerFactory.getLogger(HistoryPruner.class);

    static final String CANDIDATES = """
            SELECT m.run_id FROM run_history_meta m JOIN run r ON r.id = m.run_id
            WHERE m.first_seq < m.next_seq AND m.last_entry_at < now() - :retentionMillis * interval '1 millisecond'
              AND r.state IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
              AND NOT EXISTS (SELECT 1 FROM task_instance t
                              WHERE t.run_id = r.id AND t.state IN ('PENDING', 'READY', 'RUNNING'))
            ORDER BY m.last_entry_at LIMIT :limit""";

    static final int PAGE = 500;

    /** One keyset page of the preselection, ordered by (last_entry_at, run_id). */
    static final String CANDIDATES_PAGE = """
            SELECT m.run_id, m.last_entry_at FROM run_history_meta m JOIN run r ON r.id = m.run_id
            WHERE m.first_seq < m.next_seq AND m.last_entry_at < now() - :retentionMillis * interval '1 millisecond'
              AND (CAST(:afterAt AS timestamptz) IS NULL OR (m.last_entry_at, m.run_id) > (:afterAt, :afterId))
              AND r.state IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
              AND NOT EXISTS (SELECT 1 FROM task_instance t
                              WHERE t.run_id = r.id AND t.state IN ('PENDING', 'READY', 'RUNNING'))
            ORDER BY m.last_entry_at, m.run_id LIMIT :limit""";

    static final String LOCK_RUN = "SELECT id FROM run WHERE id = :runId FOR SHARE SKIP LOCKED";

    /** Step 3: the decision, in a statement whose snapshot follows both locks. */
    static final String DECIDE = """
            SELECT m.first_seq, m.next_seq FROM run_history_meta m JOIN run r ON r.id = m.run_id
            WHERE m.run_id = :runId AND m.first_seq < m.next_seq
              AND m.last_entry_at < now() - :retentionMillis * interval '1 millisecond'
              AND r.state IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
              AND NOT EXISTS (SELECT 1 FROM task_instance t
                              WHERE t.run_id = r.id AND t.state IN ('PENDING', 'READY', 'RUNNING'))
              AND NOT EXISTS (SELECT 1 FROM run_history_inbox i WHERE i.run_id = r.id)
              AND NOT EXISTS (SELECT 1 FROM run_history_pending p WHERE p.run_id = r.id)""";

    static final String DELETE = """
            DELETE FROM run_history WHERE run_id = :runId AND seq >= :firstSeq AND seq < :firstSeq + :batch""";

    static final String ADVANCE = """
            UPDATE run_history_meta SET first_seq = first_seq + :deleted,
                   pruned_at = CASE WHEN first_seq + :deleted >= next_seq THEN now() ELSE pruned_at END
            WHERE run_id = :runId""";

    static final String ORPHANS = """
            SELECT m.run_id FROM run_history_meta m WHERE NOT EXISTS (SELECT 1 FROM run r WHERE r.id = m.run_id)
            LIMIT 100""";

    /** Test hooks around the steps of one batch; no-ops in production. */
    public interface Hooks {

        Hooks NONE = new Hooks() {
        };

        /** After the run row is locked, before the history lock is tried. */
        default void afterRunLock(UUID runId) {
        }

        /** After both locks, before the deciding statement. */
        default void beforeDecision(UUID runId) {
        }
    }

    /** Outcome of one batch. */
    public enum Batch {
        /** Entries were deleted and more are stored. */
        MORE,
        /** The run's stored entries are all deleted. */
        DONE,
        /** The run row or its history lock was busy. */
        BUSY,
        /** The fresh decision said no (live again, a late entry, or nothing stored). */
        NOT_ELIGIBLE
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final HistoryProperties properties;
    private final HistoryMetrics metrics;
    private volatile Hooks hooks = Hooks.NONE;

    public HistoryPruner(JdbcClient jdbc, TransactionTemplate tx, HistoryProperties properties,
            HistoryMetrics metrics) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.properties = properties;
        this.metrics = metrics;
    }

    public void setHooks(Hooks hooks) {
        this.hooks = hooks;
    }

    @Override
    public String loopName() {
        return LOOP;
    }

    @Override
    public Duration interval() {
        return properties.pruneInterval();
    }

    @Override
    public void pass(BooleanSupplier proceed) {
        long deleted = 0;
        if (!properties.retention().isZero()) {
            // Keyset pages over (last_entry_at, run_id) until a short page, the end of the term or the time budget:
            // every eligible run is looked at once per pass, a busy one does not hide the ones behind it.
            long budget = System.nanoTime() + Math.min(Duration.ofMinutes(5).toNanos(),
                    properties.pruneInterval().toNanos() / 2);
            java.time.OffsetDateTime afterAt = null;
            UUID afterId = new UUID(0, 0);
            List<Map<String, Object>> page;
            do {
                page = jdbc.sql(CANDIDATES_PAGE).param("retentionMillis", properties.retention().toMillis())
                        .param("afterAt", afterAt).param("afterId", afterId).param("limit", PAGE)
                        .query().listOfRows();
                for (Map<String, Object> row : page) {
                    UUID run = (UUID) row.get("run_id");
                    afterAt = (java.time.OffsetDateTime) row.get("last_entry_at");
                    afterId = run;
                    Batch batch;
                    do {
                        if (!proceed.getAsBoolean() || System.nanoTime() - budget > 0) {
                            return;
                        }
                        long[] count = {0};
                        batch = batch(run, count);
                        deleted += count[0];
                    } while (batch == Batch.MORE);
                }
            } while (page.size() == PAGE);
        }
        if (proceed.getAsBoolean()) {
            deleted += orphans(proceed);
        }
        if (deleted > 0) {
            log.debug("Pruned {} run history entries", deleted);
        }
    }

    /** The unlocked preselection. */
    public List<UUID> candidates(int limit) {
        return jdbc.sql(CANDIDATES).param("retentionMillis", properties.retention().toMillis())
                .param("limit", limit).query(UUID.class).list();
    }

    /** One batch on one run; {@code deleted[0]} receives the entries deleted. */
    public Batch batch(UUID runId, long[] deleted) {
        Batch result = tx.execute(status -> {
            if (jdbc.sql(LOCK_RUN).param("runId", runId).query().listOfRows().isEmpty()) {
                return Batch.BUSY;
            }
            hooks.afterRunLock(runId);
            if (!Boolean.TRUE.equals(jdbc.sql(HistoryUnits.TRY_LOCK).param("runId", runId)
                    .query(Boolean.class).single())) {
                return Batch.BUSY;
            }
            hooks.beforeDecision(runId);
            List<Map<String, Object>> decision = jdbc.sql(DECIDE).param("runId", runId)
                    .param("retentionMillis", properties.retention().toMillis()).query().listOfRows();
            if (decision.isEmpty()) {
                return Batch.NOT_ELIGIBLE;
            }
            long firstSeq = HistoryUnits.num(decision.getFirst().get("first_seq"));
            long nextSeq = HistoryUnits.num(decision.getFirst().get("next_seq"));
            int n = jdbc.sql(DELETE).param("runId", runId).param("firstSeq", firstSeq)
                    .param("batch", properties.pruneBatch()).update();
            jdbc.sql(ADVANCE).param("runId", runId).param("deleted", n).update();
            deleted[0] = n;
            return firstSeq + n >= nextSeq || n == 0 ? Batch.DONE : Batch.MORE;
        });
        metrics.pruned(deleted[0]);
        return result;
    }

    /** History of runs that no longer exist: entries in batches, then pending and meta rows. */
    long orphans(BooleanSupplier proceed) {
        long deleted = 0;
        for (UUID run : jdbc.sql(ORPHANS).query(UUID.class).list()) {
            if (!proceed.getAsBoolean()) {
                break;
            }
            Long n = tx.execute(status -> {
                if (!Boolean.TRUE.equals(jdbc.sql(HistoryUnits.TRY_LOCK).param("runId", run)
                        .query(Boolean.class).single())) {
                    return 0L;
                }
                long gone = jdbc.sql("""
                        DELETE FROM run_history WHERE run_id = :runId AND seq IN (
                            SELECT seq FROM run_history WHERE run_id = :runId ORDER BY seq LIMIT :batch)""")
                        .param("runId", run).param("batch", properties.pruneBatch()).update();
                if (gone < properties.pruneBatch()) {
                    jdbc.sql("DELETE FROM run_history_pending WHERE run_id = :runId").param("runId", run).update();
                    jdbc.sql("DELETE FROM run_history_meta WHERE run_id = :runId").param("runId", run).update();
                }
                return (long) gone;
            });
            deleted += n == null ? 0 : n;
        }
        metrics.pruned(deleted);
        return deleted;
    }
}
