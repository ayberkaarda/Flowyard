package dev.flowyard.api.history;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.common.execution.DeadLetters;
import dev.flowyard.common.execution.RunCancellation;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * ADR 0009 test 11: a backlog far larger than {@code work_mem} (300,000 entries for one run, 50,000 across 500 others,
 * a 10,000-task cancel, a requeue with two entries per descendant, a run that staged its whole backlog before its
 * first move crossed the cap) is worked off in units of bounded cost: the staging, move and discard statements use
 * index access only and their buffer counts do not grow with the backlog; every unit commits, a killed pass loses
 * nothing, reads stay fast.
 */
@Timeout(900)
class HistoryBacklogIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int K = 1000;
    /** A 500-entry page reads its entries and a few index pages, however long the run's history or backlog is. */
    private static final long READ_BUFFERS = 300;

    @Test
    void aLargeBacklogIsWorkedOffInBoundedUnits() throws Exception {
        try (HistoryDb db = HistoryDb.create()) {
            JdbcTemplate admin = db.admin();
            new HistoryLineage(db.client, db.tx, HistoryProperties.defaults()).check();
            UUID big = db.bareRun(10_000_000);
            for (int i = 0; i < 3000; i++) {
                append(db, big, 100);
            }
            List<UUID> small = new ArrayList<>();
            for (int i = 0; i < 500; i++) {
                UUID run = db.bareRun(10_000_000);
                small.add(run);
                append(db, run, 100);
            }
            // A 10,000-task cancel: one transaction of 10,002 entries.
            UUID cancelled = db.bareRun(10_000_000);
            db.jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state) SELECT ?, 't' || g, 'echo', "
                    + "'READY' FROM generate_series(1, 10000) g", cancelled);
            db.tx.execute(s -> new RunCancellation(db.client).cancel(cancelled));
            // A requeue whose descendants also hang below another dead root: two entries per descendant.
            UUID requeued = db.bareRun(10_000_000);
            db.jdbc.update("UPDATE run SET state = 'FAILED' WHERE id = ?", requeued);
            db.jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state, attempt) VALUES "
                    + "(?, 'r1', 'echo', 'DEAD', 1), (?, 'r2', 'echo', 'DEAD', 1)", requeued, requeued);
            db.jdbc.update("INSERT INTO task_instance (run_id, task_key, handler, state) SELECT ?, 'd' || g, 'echo', "
                    + "'UPSTREAM_FAILED' FROM generate_series(1, 2000) g", requeued);
            db.jdbc.update("INSERT INTO task_edge (run_id, parent_key, child_key) SELECT ?, p, 'd' || g "
                    + "FROM generate_series(1, 2000) g CROSS JOIN (VALUES ('r1'), ('r2')) v(p)", requeued);
            UUID r1 = db.jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND task_key = 'r1'",
                    UUID.class, requeued);
            db.jdbc.update("INSERT INTO dead_letter (task_instance_id, reason) VALUES (?, 'HANDLER_ERROR')", r1);
            db.tx.execute(s -> new DeadLetters(db.client).requeue(r1));
            // A run with a small cap that stages its whole backlog before its first move crosses the cap.
            UUID capped = db.bareRun(1000);
            for (int i = 0; i < 200; i++) {
                append(db, capped, 100);
            }
            long total = db.jdbc.queryForObject("SELECT count(*) FROM run_history_inbox", Long.class);
            assertThat(total).isGreaterThan(370_000);
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_inbox WHERE run_id = ?", Long.class,
                    requeued)).as("two entries per descendant in one transaction").isGreaterThan(4000);

            HistorySequencer sequencer = db.sequencer(db.properties(K, 200_000, 20));
            HistorySequencer.Mark mark = sequencer.takeMark();
            while (sequencer.ripen() == null || sequencer.current().n() < mark.n()) {
                Thread.sleep(5);
            }
            // Stage the capped run completely first.
            db.tx.execute(s -> {
                HistoryUnits units = new HistoryUnits(db.client, K);
                units.pin(capped, mark.n(), mark.v());
                long staged = 0;
                while (staged < mark.n()) {
                    staged = units.stage(capped, staged, mark.n());
                }
                return null;
            });
            Map<String, Long> full = explainAll(db, admin, big, capped, mark);

            // Work 90 % of the big run off, killing the sequencer's connection once in the middle.
            int units = 0;
            boolean killed = false;
            List<Long> reads = new ArrayList<>();
            List<Long> readBuffers = new ArrayList<>();
            while (db.jdbc.queryForObject("SELECT count(*) FROM run_history_inbox WHERE run_id = ?", Long.class, big)
                    > 30_000) {
                assertThat(sequencer.unit(big)).isNotEqualTo(HistorySequencer.UnitResult.BUSY);
                units++;
                if (!killed && units == 20) {
                    admin.queryForList("SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                            + "WHERE application_name = 'flowyard-history' AND datname = current_database()");
                    killed = true;
                    sequencer.unit(big);   // fails, counted, connection dropped
                    sequencer = db.sequencer(db.properties(K, 200_000, 20));
                    sequencer.takeMark();
                    HistorySequencer s = sequencer;
                    while (s.ripen() == null) {
                        Thread.sleep(5);
                    }
                }
                long t0 = System.nanoTime();
                db.historyService().page(big, 0, 500);
                reads.add(System.nanoTime() - t0);
                // Once the run has history (an empty table is legitimately scanned), vacuumed and analyzed as
                // autovacuum keeps it: the moves delete faster than its naptime, and the inbox probe of the page
                // would otherwise walk the dead index entries of the moved rows.
                if (units % 10 == 1 && db.jdbc.queryForObject("SELECT next_seq > 1 FROM run_history_meta "
                        + "WHERE run_id = ?", Boolean.class, big)) {
                    admin.execute("VACUUM (ANALYZE) run_history, run_history_inbox");
                    readBuffers.add(explain(db, HistoryService.PAGE, Map.of("runId", big, "afterSeq", 0L,
                            "limit", 500)));
                }
            }
            // The read's cost is checked by its plan and buffers above; the wall clock is only a coarse median
            // (a single read on a busy runner can exceed any tight bound).
            assertThat(readBuffers).as("history read buffers, every 10 units").hasSizeGreaterThan(10)
                    .allMatch(b -> b < READ_BUFFERS);
            reads.sort(null);
            assertThat(Duration.ofNanos(reads.get(reads.size() / 2))).as("median history read").isLessThan(
                    Duration.ofMillis(100));
            HistorySequencer.Mark late = sequencer.takeMark();
            while (sequencer.ripen() == null || sequencer.current().n() < late.n()) {
                Thread.sleep(5);
            }
            Map<String, Long> tenth = explainAll(db, admin, big, capped, late);
            for (String statement : full.keySet()) {
                long bound = 60L * (K + 100);
                assertThat(full.get(statement)).as(statement + " buffers at 100 %").isLessThan(bound);
                assertThat(tenth.get(statement)).as(statement + " buffers at 10 %").isLessThan(bound);
            }

            sequencer.settle(Duration.ofMinutes(5));
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_inbox", Long.class)).isZero();
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_pending", Long.class)).isZero();
            assertThat(db.jdbc.queryForObject("SELECT next_seq - 1 FROM run_history_meta WHERE run_id = ?", Long.class,
                    big)).isEqualTo(300_000);
            assertThat(db.jdbc.queryForObject("SELECT count(DISTINCT tx) FROM run_history WHERE run_id = ?",
                    Long.class, cancelled)).isEqualTo(1);
            Map<String, Object> cap = db.jdbc.queryForMap("SELECT truncated_after_seq, dropped_count FROM "
                    + "run_history_meta WHERE run_id = ?", capped);
            assertThat(cap.get("truncated_after_seq")).isEqualTo(1000L);
            assertThat(cap.get("dropped_count")).isEqualTo(19_000L);
            for (UUID run : small.subList(0, 10)) {
                assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history WHERE run_id = ?", Long.class,
                        run)).isEqualTo(100);
            }
        }
    }

    private static void append(HistoryDb db, UUID run, int n) {
        db.jdbc.queryForList("SELECT flowyard_history_append(?, 'RUN_STATE', NULL, NULL, clock_timestamp(), "
                + "'{\"state\": \"RUNNING\"}') FROM generate_series(1, ?)", run, n);
    }

    /** Buffers of the staging, move and discard statements (rolled back), asserting index access only. */
    private Map<String, Long> explainAll(HistoryDb db, JdbcTemplate admin, UUID big, UUID capped,
            HistorySequencer.Mark mark) {
        Map<String, Long> buffers = new java.util.LinkedHashMap<>();
        long staged = Long.parseLong(db.jdbc.queryForObject("SELECT staged_xid::text FROM run_history_meta "
                + "WHERE run_id = ?", String.class, big));
        buffers.put("stage", explain(db, HistoryUnits.STAGE_SLICE, Map.of("runId", big, "staged",
                Long.toString(staged), "n", Long.toString(mark.n()), "k", K)));
        // A move needs staged, settled descriptors: stage one slice and settle in the explaining transaction.
        buffers.put("move", db.tx.execute(s -> {
            HistoryUnits units = new HistoryUnits(db.client, K);
            units.stage(big, staged, mark.n());
            HistoryUnits.Meta meta = units.meta(big).orElseThrow();
            long b = explainIn(db.client, HistoryUnits.MOVE, Map.of("runId", big, "settled", Long.MAX_VALUE, "k", K,
                    "fLast", "{}", "fXid", "{}", "fEntries", "{}", "nextSeq", meta.nextSeq(), "nextTx", meta.nextTx(),
                    "maxEntries", meta.maxEntries()));
            s.setRollbackOnly();
            return b;
        }));
        buffers.put("discardPending", explain(db, HistoryUnits.DISCARD_PENDING, Map.of("runId", capped, "k", K)));
        buffers.put("discardInbox", explain(db, HistoryUnits.DISCARD_INBOX, Map.of("runId", capped, "k", K)));
        return buffers;
    }

    private static long explain(HistoryDb db, String sql, Map<String, Object> params) {
        return db.tx.execute(s -> {
            long b = explainIn(db.client, sql, params);
            s.setRollbackOnly();
            return b;
        });
    }

    private static long explainIn(JdbcClient client, String sql, Map<String, Object> params) {
        String plan = client.sql("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql).params(params)
                .query(String.class).single();
        try {
            JsonNode root = MAPPER.readTree(plan).get(0).get("Plan");
            List<String> seqScans = new ArrayList<>();
            walk(root, seqScans);
            assertThat(seqScans).as("sequential scans in\n" + plan).isEmpty();
            // Data-modifying CTEs that nothing reads run after the main plan: add every init plan (an upper bound).
            long total = blocks(root);
            for (JsonNode child : root.path("Plans")) {
                if ("InitPlan".equals(child.path("Parent Relationship").asText())) {
                    total += blocks(child);
                }
            }
            return total;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long blocks(JsonNode node) {
        return node.path("Shared Hit Blocks").asLong() + node.path("Shared Read Blocks").asLong()
                + node.path("Shared Dirtied Blocks").asLong();
    }

    private static void walk(JsonNode node, List<String> seqScans) {
        // The inbox and the history are never scanned sequentially. The pending table holds one row per staged
        // transaction; the planner may scan it when it is tiny, which is bounded as long as the scan reads few rows.
        if ("Seq Scan".equals(node.path("Node Type").asText())) {
            String relation = node.path("Relation Name").asText();
            long scanned = node.path("Actual Rows").asLong() * Math.max(1, node.path("Actual Loops").asLong())
                    + node.path("Rows Removed by Filter").asLong();
            if (relation.equals("run_history_inbox") || relation.equals("run_history")
                    || (relation.equals("run_history_pending") && scanned > 10L * K)) {
                seqScans.add(relation + " (" + scanned + " rows)");
            }
        }
        for (JsonNode child : node.path("Plans")) {
            walk(child, seqScans);
        }
    }
}
