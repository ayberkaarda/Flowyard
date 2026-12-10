package dev.flowyard.api.history;

import static org.assertj.core.api.Assertions.assertThat;

import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.DeadLetters;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.worker.exec.ClaimedTask;
import dev.flowyard.worker.exec.TaskStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;

/** ADR 0009 tests 12 (truncation) and 13 (retention). */
@Timeout(300)
class HistoryRetentionIT {

    private HistoryDb db;
    private JdbcTemplate admin;

    @BeforeEach
    void setUp() {
        db = HistoryDb.create();
        admin = db.admin();
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private HistoryPruner pruner(int batch) {
        HistoryProperties d = HistoryProperties.defaults();
        return new HistoryPruner(db.client, db.tx, new HistoryProperties(d.sequencerInterval(),
                d.sequencerBatchRuns(), d.sequencerBatchRows(), d.sequencerMaxUnits(), d.maxEntriesPerRun(),
                Duration.ofHours(1), d.pruneInterval(), batch, d.pageMax()),
                new HistoryMetrics(new SimpleMeterRegistry()));
    }

    /** {@code n} entries in transactions of {@code per}. */
    private void write(UUID run, int n, int per) {
        for (int i = 0; i < n; i += per) {
            db.jdbc.queryForList("SELECT flowyard_history_append(?, 'RUN_STATE', NULL, NULL, clock_timestamp(), "
                    + "jsonb_build_object('marker', g::text)) FROM generate_series(1, ?) g", run, Math.min(per, n - i));
        }
    }

    private Map<String, Object> meta(UUID run) {
        return db.jdbc.queryForMap("SELECT first_seq, next_seq, truncated_after_seq, dropped_count, pruned_at, "
                + "last_entry_at FROM run_history_meta WHERE run_id = ?", run);
    }

    private void restAndAge(UUID run) {
        admin.update("UPDATE run SET state = 'SUCCEEDED' WHERE id = ? AND state = 'RUNNING'", run);
        db.settle();   // the RUN_STATE entry of that change
        admin.update("UPDATE run_history_meta SET last_entry_at = now() - interval '31 days' WHERE run_id = ?", run);
    }

    @Test
    void theCapCutsAtATransactionEndWhicheverSequencerCrossesIt() throws Exception {
        UUID run = db.bareRun(1000);
        write(run, 800, 100);
        write(run, 300, 300);   // a cancel-like transaction crossing the cap
        write(run, 200, 50);
        HistorySequencer low = db.sequencer(db.properties(500, 1000, 20));
        HistorySequencer high = db.sequencer(db.properties(500, 2000, 20));
        CompletableFuture<Void> a = CompletableFuture.runAsync(() -> race(low));
        CompletableFuture<Void> b = CompletableFuture.runAsync(() -> race(high));
        CompletableFuture.allOf(a, b).get(120, TimeUnit.SECONDS);
        db.settle();
        Map<String, Object> meta = meta(run);
        assertThat(meta.get("truncated_after_seq")).isEqualTo(800L);
        assertThat(meta.get("next_seq")).isEqualTo(801L);
        assertThat(meta.get("dropped_count")).isEqualTo(500L);
        assertThat(db.jdbc.queryForObject("SELECT bool_and(tx_end) FROM run_history WHERE run_id = ? AND seq = 800",
                Boolean.class, run)).isTrue();
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_inbox WHERE run_id = ?", Long.class, run))
                .isZero();
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_pending WHERE run_id = ?", Long.class,
                run)).isZero();
        // A tail written after truncation is discarded, counted, and restarts the retention clock.
        admin.update("UPDATE run_history_meta SET last_entry_at = now() - interval '31 days' WHERE run_id = ?", run);
        write(run, 10, 10);
        db.settle();
        assertThat(meta(run).get("dropped_count")).isEqualTo(510L);
        assertThat(((java.sql.Timestamp) meta(run).get("last_entry_at")).toInstant())
                .isAfter(java.time.Instant.now().minusSeconds(60));
    }

    private static void race(HistorySequencer sequencer) {
        for (int i = 0; i < 40; i++) {
            sequencer.pass(() -> true);
        }
    }

    @Test
    void batchesAdvanceFirstSeqAndTheRestStaysReadable() {
        UUID run = db.bareRun(1_000_000);
        write(run, 12_000, 1000);
        db.settle();
        restAndAge(run);
        HistoryPruner pruner = pruner(5000);
        long[] n = {0};
        assertThat(pruner.batch(run, n)).isEqualTo(HistoryPruner.Batch.MORE);
        assertThat(meta(run)).containsEntry("first_seq", 5001L).containsEntry("pruned_at", null);
        HistoryService.Page page = db.historyService().page(run, 0, 10);
        assertThat(page.gap()).isTrue();
        assertThat(page.replayable()).isFalse();
        assertThat(page.entries()).contains("\"seq\" : 5001");
        assertThat(pruner.batch(run, n)).isEqualTo(HistoryPruner.Batch.MORE);
        assertThat(meta(run).get("first_seq")).isEqualTo(10001L);
        assertThat(pruner.batch(run, n)).isEqualTo(HistoryPruner.Batch.DONE);
        assertThat(meta(run).get("first_seq")).isEqualTo(12002L);   // 12,000 + the RUN_STATE of the rest
        assertThat(meta(run).get("pruned_at")).isNotNull();
        HistoryService.Page empty = db.historyService().page(run, 3, 10);
        assertThat(empty.gap()).isTrue();
        assertThat(empty.hasMore()).isFalse();
        assertThat(empty.nextAfterSeq()).isEqualTo(12001L);
        assertThat(empty.entries()).isEqualTo("[]");
    }

    @Test
    void aLateSiblingKeepsAnOldFailedRunUntilItsEntryHasRested() throws Exception {
        String wf = db.register("""
                {"name": "late-%s", "tasks": [{"key": "a", "handler": "echo", "maxAttempts": 1},
                                              {"key": "b", "handler": "echo"}]}""".formatted(UUID.randomUUID()
                .toString().substring(0, 8)));
        UUID run = db.start(wf);
        TaskStore store = new TaskStore(db.client, db.tx, new AttemptFailures(db.client, new Random(1)));
        ClaimedTask a = store.claim("w1", 1, Duration.ofSeconds(30)).getFirst();
        ClaimedTask b = store.claim("w2", 1, Duration.ofSeconds(30)).getFirst();
        store.fail(a.taskKey().equals("a") ? a : b, FailureKind.HANDLER_ERROR, "x");
        db.settle();
        admin.update("UPDATE run_history_meta SET last_entry_at = now() - interval '31 days' WHERE run_id = ?", run);
        HistoryPruner pruner = pruner(5000);
        assertThat(pruner.candidates(10)).as("a FAILED run with a working sibling is never locked")
                .doesNotContain(run);
        store.succeed(a.taskKey().equals("a") ? b : a, "{}");
        // The sibling's entry is still in the inbox: the run is at rest and old, but not prunable.
        assertThat(pruner.candidates(10)).contains(run);
        long[] n = {0};
        assertThat(pruner.batch(run, n)).isEqualTo(HistoryPruner.Batch.NOT_ELIGIBLE);
        // Sequenced concurrently with the batch (between the run lock and the history lock): the fresh decision
        // sees the new last_entry_at.
        // The batch's run lock holds an xid, so the concurrent sequencer uses a mark that ripened before it.
        HistorySequencer concurrent = db.sequencer();
        concurrent.takeMark();
        while (concurrent.ripen() == null || concurrent.pendingMarks() > 0) {
            Thread.sleep(5);
        }
        pruner.setHooks(new HistoryPruner.Hooks() {
            @Override
            public void afterRunLock(UUID runId) {
                while (concurrent.unit(runId) == HistorySequencer.UnitResult.PROGRESS) {
                    // sequence the sibling's entry while the batch holds the run row
                }
            }
        });
        assertThat(pruner.batch(run, n)).isEqualTo(HistoryPruner.Batch.NOT_ELIGIBLE);
        pruner.setHooks(HistoryPruner.Hooks.NONE);
        assertThat(n[0]).isZero();
        admin.update("UPDATE run_history_meta SET last_entry_at = now() - interval '31 days' WHERE run_id = ?", run);
        assertThat(pruner.batch(run, n)).isEqualTo(HistoryPruner.Batch.DONE);
        assertThat(n[0]).isEqualTo(meta(run).get("next_seq").equals(0L) ? 0 : (Long) meta(run).get("next_seq") - 1);
    }

    @Test
    void aRequeueBetweenBatchesStopsThePruningAndItsTailIsPrunedLater() {
        String wf = db.register("""
                {"name": "rq-%s", "tasks": [{"key": "a", "handler": "echo", "maxAttempts": 1}]}"""
                .formatted(UUID.randomUUID().toString().substring(0, 8)));
        UUID run = db.start(wf);
        TaskStore store = new TaskStore(db.client, db.tx, new AttemptFailures(db.client, new Random(1)));
        store.fail(store.claim("w1", 1, Duration.ofSeconds(30)).getFirst(), FailureKind.HANDLER_ERROR, "x");
        db.settle();
        admin.update("UPDATE run_history_meta SET last_entry_at = now() - interval '31 days' WHERE run_id = ?", run);
        HistoryPruner pruner = pruner(2);
        long[] n = {0};
        assertThat(pruner.batch(run, n)).isEqualTo(HistoryPruner.Batch.MORE);
        UUID task = db.jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ?", UUID.class, run);
        db.tx.execute(s -> new DeadLetters(db.client).requeue(task));
        assertThat(pruner.batch(run, n)).isEqualTo(HistoryPruner.Batch.NOT_ELIGIBLE);
        store.succeed(store.claim("w1", 1, Duration.ofSeconds(30)).getFirst(), "{}");
        db.settle();
        HistoryService.Page suffix = db.historyService().page(run, 0, 100);
        assertThat(suffix.recorded()).isTrue();
        assertThat(suffix.replayable()).isFalse();
        assertThat(suffix.complete()).isTrue();
        admin.update("UPDATE run_history_meta SET last_entry_at = now() - interval '31 days' WHERE run_id = ?", run);
        HistoryPruner.Batch last;
        do {
            last = pruner.batch(run, n);
        } while (last == HistoryPruner.Batch.MORE);
        assertThat(last).isEqualTo(HistoryPruner.Batch.DONE);
        assertThat(meta(run).get("first_seq")).isEqualTo(meta(run).get("next_seq"));
    }

    @Test
    void orphansAreRemovedAndTwoPrunersDeleteEachRowOnce() throws Exception {
        UUID orphan = db.bareRun(1_000_000);
        write(orphan, 50, 50);
        db.settle();
        admin.update("DELETE FROM run WHERE id = ?", orphan);
        assertThat(pruner(5000).orphans(() -> true)).isEqualTo(50);
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_meta WHERE run_id = ?", Long.class,
                orphan)).isZero();
        UUID run = db.bareRun(1_000_000);
        write(run, 3000, 500);
        db.settle();
        restAndAge(run);
        AtomicLong deleted = new AtomicLong();
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Void>> pruners = List.of(1, 2).stream().map(i -> CompletableFuture.runAsync(() -> {
            HistoryPruner p = pruner(100);
            try {
                start.await();
            } catch (InterruptedException e) {
                return;
            }
            for (int k = 0; k < 200; k++) {
                long[] n = {0};
                HistoryPruner.Batch batch = p.batch(run, n);
                deleted.addAndGet(n[0]);
                if (batch == HistoryPruner.Batch.DONE || batch == HistoryPruner.Batch.NOT_ELIGIBLE) {
                    break;
                }
            }
        })).toList();
        start.countDown();
        CompletableFuture.allOf(pruners.toArray(CompletableFuture[]::new)).get(120, TimeUnit.SECONDS);
        assertThat(deleted.get()).isEqualTo(3001);
        assertThat(meta(run).get("first_seq")).isEqualTo(3002L);
    }

    @Test
    void retentionZeroKeepsHistoryButStillRemovesOrphans() {
        UUID kept = db.bareRun(1_000_000);
        UUID orphan = db.bareRun(1_000_000);
        write(kept, 5, 5);
        write(orphan, 5, 5);
        db.settle();
        restAndAge(kept);
        admin.update("DELETE FROM run WHERE id = ?", orphan);
        HistoryProperties d = HistoryProperties.defaults();
        new HistoryPruner(db.client, db.tx, new HistoryProperties(d.sequencerInterval(), d.sequencerBatchRuns(),
                d.sequencerBatchRows(), d.sequencerMaxUnits(), d.maxEntriesPerRun(), Duration.ZERO,
                d.pruneInterval(), d.pruneBatch(), d.pageMax()), new HistoryMetrics(new SimpleMeterRegistry()))
                .pass(() -> true);
        assertThat(meta(kept).get("first_seq")).isEqualTo(1L);
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history WHERE run_id = ?", Long.class, orphan))
                .isZero();
    }

    /** Locks, both orders: the pruner waits for no lock and blocks no worker of another run. */
    @Test
    void aPrunerBatchWaitsForNoLockAndBlocksOnlyARequeueOfItsRun() throws Exception {
        String wf = db.register("""
                {"name": "lk-%s", "tasks": [{"key": "a", "handler": "echo", "maxAttempts": 1}, {"key": "b",
                 "handler": "echo", "dependsOn": ["a"]}]}""".formatted(UUID.randomUUID().toString().substring(0, 8)));
        UUID old = db.start(wf);
        UUID other = db.start(wf);
        TaskStore store = new TaskStore(db.client, db.tx, new AttemptFailures(db.client, new Random(1)));
        ClaimedTask first = store.claim("w1", 1, Duration.ofSeconds(30)).getFirst();
        UUID oldRun = first.runId();
        UUID otherRun = oldRun.equals(old) ? other : old;
        store.fail(first, FailureKind.HANDLER_ERROR, "x");
        db.settle();
        admin.update("UPDATE run_history_meta SET last_entry_at = now() - interval '31 days' WHERE run_id = ?",
                oldRun);
        CountDownLatch inBatch = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HistoryPruner pruner = pruner(1);
        pruner.setHooks(new HistoryPruner.Hooks() {
            @Override
            public void beforeDecision(UUID runId) {
                inBatch.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        CompletableFuture<HistoryPruner.Batch> batch = CompletableFuture.supplyAsync(() -> pruner.batch(oldRun,
                new long[1]));
        assertThat(inBatch.await(10, TimeUnit.SECONDS)).isTrue();
        // A completion of another run proceeds while the batch is open.
        ClaimedTask a = store.claim("w2", 1, Duration.ofSeconds(30)).getFirst();
        assertThat(a.runId()).isEqualTo(otherRun);
        assertThat(store.succeed(a, "{}")).isTrue();
        // A requeue of the pruned run waits for the batch.
        UUID dead = db.jdbc.queryForObject("SELECT id FROM task_instance WHERE run_id = ? AND state = 'DEAD'",
                UUID.class, oldRun);
        CompletableFuture<Object> requeue = CompletableFuture.supplyAsync(() -> db.tx.execute(s ->
                new DeadLetters(db.client).requeue(dead)));
        Thread.sleep(500);
        assertThat(requeue).isNotDone();
        release.countDown();
        assertThat(batch.get(10, TimeUnit.SECONDS)).isEqualTo(HistoryPruner.Batch.MORE);
        requeue.get(10, TimeUnit.SECONDS);
        // The other order: a sequencer unit (or a worker's run lock) held first makes the batch end at once.
        pruner.setHooks(HistoryPruner.Hooks.NONE);
        admin.update("UPDATE run SET state = 'FAILED' WHERE id = ?", oldRun);
        try (Connection held = db.connect()) {
            held.setAutoCommit(false);
            held.createStatement().execute("SELECT pg_advisory_xact_lock(" + HistoryUnits.HISTORY_CLASS
                    + ", hashtext('" + oldRun + "'))");
            long t0 = System.nanoTime();
            HistoryPruner.Batch busy = pruner.batch(oldRun, new long[1]);
            assertThat(busy).isIn(HistoryPruner.Batch.BUSY, HistoryPruner.Batch.NOT_ELIGIBLE);
            assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(1));
            held.rollback();
        }
        try (Connection held = db.connect()) {
            held.setAutoCommit(false);
            held.createStatement().execute("SELECT id FROM run WHERE id = '" + oldRun + "' FOR NO KEY UPDATE");
            assertThat(pruner.batch(oldRun, new long[1])).isEqualTo(HistoryPruner.Batch.BUSY);
            held.rollback();
        }
    }
}
