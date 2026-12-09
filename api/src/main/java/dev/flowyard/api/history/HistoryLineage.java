package dev.flowyard.api.history;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The database lineage check of ADR 0009 ("Settling"), run at API start before it serves and before any loop runs.
 * The persisted cursors ({@code staged_xid}, targets, pending rows) are xids of the cluster that wrote the inbox. A
 * physical recovery keeps them valid; a logical restore lands in a cluster with its own xid counter. When the stored
 * {@code system_identifier} differs from the cluster's (or none is stored: the first start after V14), the API
 * <em>rebases</em> in one transaction: an exclusive lock on the inbox (no writer can insert; the lock waits for the
 * writers in flight), pending rows deleted and cursors reset, the whole inbox sequenced by its stored
 * {@code (run_id, xid)} groups (every transaction in it is finished), the cursors reset again, the inbox sequence
 * checked to be above every imported id, the new identifier stored.
 */
public class HistoryLineage {

    private static final Logger log = LoggerFactory.getLogger(HistoryLineage.class);

    static final String CLUSTER = "SELECT system_identifier::text FROM pg_control_system()";
    static final String STORED = "SELECT system_identifier FROM run_history_lineage";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final HistoryProperties properties;

    public HistoryLineage(JdbcClient jdbc, TransactionTemplate tx, HistoryProperties properties) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.properties = properties;
    }

    /** Checks the lineage and rebases when it changed; returns true when it rebased. */
    public boolean check() {
        String cluster = jdbc.sql(CLUSTER).query(String.class).single();
        if (cluster.equals(jdbc.sql(STORED).query(String.class).optional().orElse(null)) && !cursorsAhead()) {
            return false;
        }
        Boolean rebased = tx.execute(status -> {
            jdbc.sql("LOCK TABLE run_history_inbox IN EXCLUSIVE MODE").update();
            String stored = jdbc.sql(STORED).query(String.class).optional().orElse(null);
            if (cluster.equals(stored) && !cursorsAhead()) {
                return false;   // another replica rebased first
            }
            log.warn("Run history: database lineage {} differs from the stored one ({}); rebasing the history "
                    + "cursors", cluster, stored == null ? "none" : stored);
            rebase();
            jdbc.sql("DELETE FROM run_history_lineage").update();
            jdbc.sql("INSERT INTO run_history_lineage (system_identifier) VALUES (:id)").param("id", cluster).update();
            return true;
        });
        return Boolean.TRUE.equals(rebased);
    }

    /**
     * A persisted xid cursor at or above the cluster's next xid: the cursors come from another xid counter although
     * the identifier matches (a restore into a clone of the source cluster that is behind the dump).
     */
    static final String CURSORS_AHEAD = """
            SELECT coalesce(greatest((SELECT max(staged_xid) FROM run_history_meta),
                                     (SELECT max(target_xid) FROM run_history_meta),
                                     (SELECT max(xid) FROM run_history_pending)) >= pg_current_xact_id(), false)""";

    private boolean cursorsAhead() {
        return Boolean.TRUE.equals(jdbc.sql(CURSORS_AHEAD).query(Boolean.class).single());
    }

    static final String RESET = """
            UPDATE run_history_meta SET staged_xid = '0', settled_id = 0, target_xid = NULL, target_id = NULL
            WHERE staged_xid <> '0' OR settled_id <> 0 OR target_xid IS NOT NULL""";

    /** Must run under the exclusive inbox lock: every inbox row is then committed by a finished transaction. */
    private void rebase() {
        jdbc.sql("DELETE FROM run_history_pending").update();
        jdbc.sql(RESET).update();
        String maxXid = (String) jdbc.sql("SELECT max(xid)::text AS x FROM run_history_inbox").query().singleRow()
                .get("x");
        if (maxXid != null) {
            long all = Long.parseLong(maxXid);
            HistoryUnits units = new HistoryUnits(jdbc, properties.sequencerBatchRows());
            List<UUID> runs = jdbc.sql("SELECT DISTINCT run_id FROM run_history_inbox ORDER BY run_id")
                    .query(UUID.class).list();
            long moved = 0;
            for (UUID run : runs) {
                moved += sequenceAll(units, run, all);
            }
            log.warn("Run history rebase: sequenced {} imported inbox entries of {} runs", moved, runs.size());
            jdbc.sql(RESET).update();
        }
        // The sequence must hand out ids above every imported one (pg_restore normally restores its value).
        long next = jdbc.sql("SELECT nextval('run_history_inbox_id_seq')").query(Long.class).single();
        Object highest = jdbc.sql("SELECT greatest((SELECT max(inbox_id) FROM run_history), "
                + "(SELECT max(id) FROM run_history_inbox)) AS h").query().singleRow().get("h");
        if (highest != null && next <= ((Number) highest).longValue()) {
            jdbc.sql("SELECT setval('run_history_inbox_id_seq', :v)")
                    .param("v", ((Number) highest).longValue() + 1).query().listOfRows();
        }
    }

    /** Sequences every inbox row of one run with a mark that admits everything; returns the entries moved. */
    private long sequenceAll(HistoryUnits units, UUID run, long allXids) {
        long moved = 0;
        HistoryUnits.Meta meta = units.meta(run).orElse(null);
        if (meta == null || meta.truncatedAfterSeq() != null) {
            long[] counts;
            do {
                counts = units.discard(run, meta != null);
            } while (counts[0] + counts[1] > 0);
            return 0;
        }
        long staged = meta.stagedXid();
        while (staged < allXids) {
            staged = units.stage(run, staged, allXids);
        }
        units.settle(run, Long.MAX_VALUE);
        while (true) {
            HistoryUnits.Meta now = units.meta(run).orElseThrow();
            if (now.truncatedAfterSeq() != null) {
                long[] counts;
                do {
                    counts = units.discard(run, true);
                } while (counts[0] + counts[1] > 0);
                return moved;
            }
            HistoryUnits.Moved m = units.move(run, now, Long.MAX_VALUE);
            if (m.moved() == 0) {
                return moved;
            }
            moved += m.moved();
        }
    }
}
