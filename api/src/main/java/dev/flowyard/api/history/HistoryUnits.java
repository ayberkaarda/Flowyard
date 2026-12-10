package dev.flowyard.api.history;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The statements of one sequencer unit (ADR 0009, "Sequencer"), run inside the caller's transaction on the caller's
 * connection: the history lock, the meta row, discard, stage and move. Shared by {@link HistorySequencer} (one unit
 * per transaction, under a ripe mark) and {@link HistoryLineage} (the rebase after a logical restore, which admits
 * everything under an exclusive inbox lock). Every statement reads or writes at most {@code K + G} rows: the deletes
 * take their keys as arrays ({@code = ANY (ARRAY(...))}), index conditions whatever the table statistics, so the
 * planner cannot turn them into a join over the whole inbox.
 */
final class HistoryUnits {

    /** Class of the per-run history lock {@code (HISTORY_CLASS, hashtext(run))}: "FLYH" in ASCII. */
    static final int HISTORY_CLASS = 1179408712;

    static final String TRY_LOCK = "SELECT pg_try_advisory_xact_lock(" + HISTORY_CLASS + ", hashtext(CAST(:runId AS text)))";

    static final String READ_META = """
            SELECT next_seq, next_tx, max_entries, staged_xid::text AS staged_xid, settled_id,
                   target_xid::text AS target_xid, target_id, truncated_after_seq
            FROM run_history_meta WHERE run_id = :runId""";

    static final String DISCARD_PENDING = """
            WITH d AS (DELETE FROM run_history_pending p
                       WHERE p.run_id = :runId
                         AND p.last_id = ANY (ARRAY(SELECT q.last_id FROM run_history_pending q
                                                   WHERE q.run_id = :runId ORDER BY q.last_id LIMIT :k))
                       RETURNING 1)
            SELECT count(*) FROM d""";

    static final String DISCARD_INBOX = """
            WITH d AS (DELETE FROM run_history_inbox i
                       WHERE i.run_id = :runId
                         AND i.ctid = ANY (ARRAY(SELECT v.ctid FROM run_history_inbox v WHERE v.run_id = :runId
                                                 ORDER BY v.xid, v.id LIMIT :k))
                       RETURNING 1)
            SELECT count(*) FROM d""";

    static final String DISCARDED = """
            UPDATE run_history_meta SET dropped_count = dropped_count + :n, last_entry_at = now()
            WHERE run_id = :runId""";

    static final String PIN = """
            UPDATE run_history_meta SET target_xid = CAST(:n AS xid8), target_id = :v WHERE run_id = :runId""";

    /**
     * The next {@code K} entries of the run with {@code staged_xid < xid <= N}, in primary-key order (by the xid8
     * column, not its text: the output name differs so that ORDER BY cannot bind to it).
     */
    static final String STAGE_SLICE = """
            SELECT i.xid::text AS txid, i.id FROM run_history_inbox i
            WHERE i.run_id = :runId AND i.xid > CAST(:staged AS xid8) AND i.xid <= CAST(:n AS xid8)
            ORDER BY i.run_id, i.xid, i.id LIMIT :k""";

    /** One transaction of the run, aggregated on its own (a slice that held a single, incomplete transaction). */
    static final String STAGE_ONE = """
            SELECT max(id) AS last_id, count(*) AS entries FROM run_history_inbox
            WHERE run_id = :runId AND xid = CAST(:xid AS xid8)""";

    static final String INSERT_PENDING = """
            INSERT INTO run_history_pending (run_id, last_id, xid, entries)
            SELECT :runId, d.last_id, CAST(d.xid AS xid8), d.entries
            FROM unnest(CAST(:lastIds AS bigint[]), CAST(:xids AS text[]), CAST(:entries AS int[])) AS d(last_id, xid, entries)""";

    static final String STAGED = """
            UPDATE run_history_meta SET staged_xid = CAST(:staged AS xid8) WHERE run_id = :runId""";

    static final String SETTLED = """
            UPDATE run_history_meta SET settled_id = greatest(settled_id, :settled), target_xid = NULL, target_id = NULL
            WHERE run_id = :runId""";

    static final String HAS_SETTLED_PENDING = """
            SELECT EXISTS (SELECT 1 FROM run_history_pending WHERE run_id = :runId AND last_id <= :settled)""";

    /**
     * Moves staged transactions with {@code last_id <= settled_id}, lowest first, whole, until {@code K} entries are
     * reached (at least one transaction). The candidates are the run's pending rows and the transactions this unit
     * staged ({@code :fLast}, {@code :fXid}, {@code :fEntries}, never written to the pending table): the result is the
     * same as inserting those first and moving from the pending table alone, but a transaction staged and moved by
     * the same unit costs no pending row. Staged transactions not picked become pending rows. A transaction whose last
     * entry would exceed the run's cap, and every later one, is deleted without being inserted. {@code TASK_STATE}
     * keeps its typed columns; readers build its data object ({@code flowyard_history_entry_data}).
     */
    static final String MOVE = """
            WITH f AS (SELECT f.last_id, CAST(f.xid AS xid8) AS xid, f.entries
                       FROM unnest(CAST(:fLast AS bigint[]), CAST(:fXid AS text[]), CAST(:fEntries AS int[]))
                            AS f(last_id, xid, entries)),
            c AS ((SELECT last_id, xid, entries FROM run_history_pending
                   WHERE run_id = :runId AND last_id <= :settled ORDER BY last_id LIMIT :k)
                  UNION ALL
                  SELECT last_id, xid, entries FROM f WHERE last_id <= :settled),
            p AS (SELECT last_id, xid, entries, sum(entries) OVER (ORDER BY last_id) AS upto
                  FROM (SELECT last_id, xid, entries FROM c ORDER BY last_id LIMIT :k) d),
            picked AS (SELECT last_id, xid, upto - entries AS before, row_number() OVER (ORDER BY last_id) AS g,
                              :nextSeq + upto - 1 <= :maxEntries AS keep
                       FROM p WHERE upto - entries < :k),
            gone AS (DELETE FROM run_history_pending d
                     WHERE d.run_id = :runId AND d.last_id = ANY (ARRAY(SELECT last_id FROM picked))),
            later AS (INSERT INTO run_history_pending (run_id, last_id, xid, entries)
                      SELECT :runId, f.last_id, f.xid, f.entries FROM f
                      WHERE f.last_id <> ALL (ARRAY(SELECT last_id FROM picked))),
            moved AS (DELETE FROM run_history_inbox i
                      WHERE i.run_id = :runId AND i.xid = ANY (ARRAY(SELECT xid FROM picked))
                      RETURNING i.xid, i.id, i.kind, i.task_id, i.task_key, i.cause, i.ts, i.data, i.t_state,
                                i.t_previous_state, i.t_attempt, i.t_worker_id, i.t_error, i.t_error_truncated,
                                i.t_lease_until, i.t_available_at, i.t_ended_attempt, i.t_ended_worker_id,
                                i.t_ended_outcome, i.t_ended_failure),
            ins AS (INSERT INTO run_history (run_id, seq, tx, tx_end, inbox_id, kind, task_id, task_key, cause, ts, data,
                                             t_state, t_previous_state, t_attempt, t_worker_id, t_error,
                                             t_error_truncated, t_lease_until, t_available_at, t_ended_attempt,
                                             t_ended_worker_id, t_ended_outcome, t_ended_failure)
                    SELECT :runId, :nextSeq + p.before + row_number() OVER (PARTITION BY m.xid ORDER BY m.id) - 1,
                           :nextTx + p.g - 1, m.id = p.last_id, m.id, m.kind, m.task_id, m.task_key, m.cause, m.ts,
                           m.data, m.t_state, m.t_previous_state, m.t_attempt, m.t_worker_id, m.t_error,
                           m.t_error_truncated, m.t_lease_until, m.t_available_at, m.t_ended_attempt,
                           m.t_ended_worker_id, m.t_ended_outcome, m.t_ended_failure
                    FROM moved m JOIN picked p ON p.xid = m.xid WHERE p.keep
                    RETURNING seq, tx, kind, extract(epoch FROM sequenced_at - ts) AS lag)
            SELECT (SELECT count(*) FROM moved) AS moved, (SELECT count(*) FROM ins) AS inserted,
                   (SELECT max(seq) FROM ins) AS last_seq, (SELECT max(tx) FROM ins) AS last_tx,
                   (SELECT string_agg(kind || '=' || n, ',') FROM (SELECT kind, count(*) AS n FROM ins GROUP BY kind) k)
                       AS kinds,
                   (SELECT string_agg(round(lag, 4)::text, ',') FROM ins) AS lags""";

    static final String MOVED = """
            UPDATE run_history_meta
            SET next_seq = next_seq + :inserted,
                next_tx = CASE WHEN :inserted > 0 THEN :lastTx + 1 ELSE next_tx END,
                last_entry_at = CASE WHEN :moved > 0 THEN now() ELSE last_entry_at END,
                truncated_after_seq = CASE WHEN :moved > :inserted THEN coalesce(truncated_after_seq,
                                                                                 next_seq + :inserted - 1)
                                           ELSE truncated_after_seq END,
                dropped_count = dropped_count + (:moved - :inserted)
            WHERE run_id = :runId""";

    /** The run's history state as the unit reads it after taking the lock. */
    record Meta(long nextSeq, long nextTx, long maxEntries, long stagedXid, long settledId, Long targetXid,
            Long targetId, Long truncatedAfterSeq) {
    }

    /** What one move did; {@code kinds} and {@code lags} feed the metrics after commit. */
    record Moved(long moved, long inserted, Map<String, Long> kinds, List<Double> lags) {

        static final Moved NONE = new Moved(0, 0, Map.of(), List.of());
    }

    private final JdbcClient jdbc;
    private final int k;

    HistoryUnits(JdbcClient jdbc, int k) {
        this.jdbc = jdbc;
        this.k = k;
    }

    boolean tryLock(UUID runId) {
        return Boolean.TRUE.equals(jdbc.sql(TRY_LOCK).param("runId", runId).query(Boolean.class).single());
    }

    Optional<Meta> meta(UUID runId) {
        return jdbc.sql(READ_META).param("runId", runId).query().listOfRows().stream().findFirst().map(r -> new Meta(
                num(r.get("next_seq")), num(r.get("next_tx")), num(r.get("max_entries")),
                Long.parseLong((String) r.get("staged_xid")), num(r.get("settled_id")),
                r.get("target_xid") == null ? null : Long.parseLong((String) r.get("target_xid")),
                r.get("target_id") == null ? null : num(r.get("target_id")),
                r.get("truncated_after_seq") == null ? null : num(r.get("truncated_after_seq"))));
    }

    /** Deletes up to {@code K} pending and {@code K} inbox rows of the run; returns {@code {pending, inbox}}. */
    long[] discard(UUID runId, boolean recorded) {
        long pending = jdbc.sql(DISCARD_PENDING).param("runId", runId).param("k", k).query(Long.class).single();
        long inbox = jdbc.sql(DISCARD_INBOX).param("runId", runId).param("k", k).query(Long.class).single();
        if (recorded && inbox > 0) {
            jdbc.sql(DISCARDED).param("runId", runId).param("n", inbox).update();
        }
        return new long[] {pending, inbox};
    }

    void pin(UUID runId, long n, long v) {
        jdbc.sql(PIN).param("runId", runId).param("n", Long.toString(n)).param("v", v).update();
    }

    /**
     * Staged transactions not yet in the pending table, as the arrays of {@link #INSERT_PENDING} and {@link #MOVE}:
     * {@code last_id}, xid as text and entry count, in xid order.
     */
    record Fresh(String lastIds, String xids, String entries, int count) {

        static final Fresh NONE = new Fresh("{}", "{}", "{}", 0);
    }

    /** One staging step: the new {@code staged_xid} and the transactions it staged, not yet written anywhere. */
    record Staged(long stagedXid, Fresh fresh) {
    }

    /**
     * One staging step towards {@code n}: stages the finished transactions of the next slice into the pending table
     * and returns the new {@code staged_xid}, which is {@code n} once no entry with {@code xid <= n} is left unstaged.
     */
    long stage(UUID runId, long stagedXid, long n) {
        Staged staged = stageDeferred(runId, stagedXid, n);
        insertPending(runId, staged.fresh());
        return staged.stagedXid();
    }

    /**
     * {@link #stage} without the pending rows: the caller must pass {@code fresh} to {@link #move} in the same
     * transaction, which moves the ones it can and writes the others as pending rows.
     */
    Staged stageDeferred(UUID runId, long stagedXid, long n) {
        List<Map<String, Object>> slice = jdbc.sql(STAGE_SLICE).param("runId", runId)
                .param("staged", Long.toString(stagedXid)).param("n", Long.toString(n)).param("k", k)
                .query().listOfRows();
        if (slice.isEmpty()) {
            jdbc.sql(STAGED).param("runId", runId).param("staged", Long.toString(n)).update();
            return new Staged(n, Fresh.NONE);
        }
        Map<Long, long[]> groups = new LinkedHashMap<>();   // xid -> {last_id, entries}, in xid order
        for (Map<String, Object> row : slice) {
            long[] group = groups.computeIfAbsent(Long.parseLong((String) row.get("txid")), x -> new long[2]);
            group[0] = Math.max(group[0], num(row.get("id")));
            group[1]++;
        }
        boolean whole = slice.size() < k;
        List<Long> xids = new ArrayList<>(groups.keySet());
        if (!whole) {
            long last = xids.removeLast();
            if (xids.isEmpty()) {
                Map<String, Object> one = jdbc.sql(STAGE_ONE).param("runId", runId).param("xid", Long.toString(last))
                        .query().singleRow();
                groups.put(last, new long[] {num(one.get("last_id")), num(one.get("entries"))});
                xids.add(last);
            }
        }
        StringBuilder lastIds = new StringBuilder("{");
        StringBuilder xidText = new StringBuilder("{");
        StringBuilder entries = new StringBuilder("{");
        for (int i = 0; i < xids.size(); i++) {
            String sep = i == 0 ? "" : ",";
            long[] group = groups.get(xids.get(i));
            lastIds.append(sep).append(group[0]);
            xidText.append(sep).append(xids.get(i));
            entries.append(sep).append(group[1]);
        }
        long staged = whole ? n : xids.getLast();
        jdbc.sql(STAGED).param("runId", runId).param("staged", Long.toString(staged)).update();
        return new Staged(staged, new Fresh(lastIds.append('}').toString(), xidText.append('}').toString(),
                entries.append('}').toString(), xids.size()));
    }

    private void insertPending(UUID runId, Fresh fresh) {
        if (fresh.count() > 0) {
            jdbc.sql(INSERT_PENDING).param("runId", runId).param("lastIds", fresh.lastIds())
                    .param("xids", fresh.xids()).param("entries", fresh.entries()).update();
        }
    }

    /** The target is reached: transactions with {@code last_id <= v} may move; the pinned target is cleared. */
    void settle(UUID runId, long v) {
        jdbc.sql(SETTLED).param("runId", runId).param("settled", v).update();
    }

    boolean hasSettledPending(UUID runId, long settled) {
        return Boolean.TRUE.equals(jdbc.sql(HAS_SETTLED_PENDING).param("runId", runId).param("settled", settled)
                .query(Boolean.class).single());
    }

    Moved move(UUID runId, Meta meta, long settled) {
        return move(runId, meta, settled, Fresh.NONE);
    }

    /** {@link #MOVE} over the pending rows and {@code fresh}; the unpicked part of {@code fresh} becomes pending. */
    Moved move(UUID runId, Meta meta, long settled, Fresh fresh) {
        Map<String, Object> r = jdbc.sql(MOVE).param("runId", runId).param("settled", settled).param("k", k)
                .param("fLast", fresh.lastIds()).param("fXid", fresh.xids()).param("fEntries", fresh.entries())
                .param("nextSeq", meta.nextSeq()).param("nextTx", meta.nextTx())
                .param("maxEntries", meta.maxEntries()).query().singleRow();
        long moved = num(r.get("moved"));
        long inserted = num(r.get("inserted"));
        if (moved == 0) {
            return Moved.NONE;
        }
        jdbc.sql(MOVED).param("runId", runId).param("inserted", inserted).param("moved", moved)
                .param("lastTx", r.get("last_tx") == null ? 0L : num(r.get("last_tx"))).update();
        Map<String, Long> kinds = new LinkedHashMap<>();
        if (r.get("kinds") != null) {
            for (String part : ((String) r.get("kinds")).split(",")) {
                int eq = part.indexOf('=');
                kinds.put(part.substring(0, eq), Long.parseLong(part.substring(eq + 1)));
            }
        }
        List<Double> lags = new ArrayList<>();
        if (r.get("lags") != null) {
            for (String part : ((String) r.get("lags")).split(",")) {
                lags.add(Double.parseDouble(part));
            }
        }
        return new Moved(moved, inserted, kinds, lags);
    }

    static long num(Object value) {
        return ((Number) value).longValue();
    }
}
