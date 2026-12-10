package dev.flowyard.api.history;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** ADR 0009 tests 1, 2, 3 and 5: the stored order is the order of each transaction's last id, whatever the schedule. */
@Timeout(300)
class HistoryOrderIT {

    /**
     * One thread per task for loops that run until told to stop: the common pool has only {@code cores - 1} threads,
     * so on a four-core runner four endless writers left none for the sequencer's passes.
     */
    private static final Executor THREADS = task -> Thread.ofPlatform().daemon().start(task);

    private HistoryDb db;

    @BeforeEach
    void setUp() {
        db = HistoryDb.create();
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private Connection open() throws SQLException {
        Connection c = db.connect();
        c.setAutoCommit(false);
        return c;
    }

    private void passUntilIdle(HistorySequencer sequencer) throws SQLException {
        sequencer.ripen();
        for (UUID run : sequencer.discover(1000)) {
            while (sequencer.unit(run) == HistorySequencer.UnitResult.PROGRESS) {
                // keep going
            }
        }
    }

    @Test
    void aLateLowTransactionSortsFirstInBothSchedules() throws SQLException {
        for (boolean passInBetween : new boolean[] {false, true}) {
            UUID run = db.bareRun(1_000_000);
            try (Connection a = open(); Connection b = open()) {
                HistoryDb.append(a, run, "A");
                HistoryDb.append(b, run, "B");
                b.commit();
                if (passInBetween) {
                    HistorySequencer sequencer = db.sequencer();
                    sequencer.pass(() -> true);
                    sequencer.pass(() -> true);
                    assertThat(db.markers(run)).as("the first passes move nothing while A is open").isEmpty();
                }
                a.commit();
            }
            db.settle();
            assertThat(db.markers(run)).containsExactly("1:A", "2:B");
        }
    }

    @Test
    void anOpenTransactionWritingPastTheMarkMovesWholeAfterTheOtherOne() throws SQLException {
        UUID run = db.bareRun(1_000_000);
        HistorySequencer sequencer = db.sequencer();
        try (Connection a = open(); Connection b = open()) {
            HistoryDb.append(a, run, "A");
            HistoryDb.append(b, run, "B");
            b.commit();
            sequencer.takeMark();
            HistoryDb.append(a, run, "A");
            a.commit();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (db.markers(run).size() < 3 && System.nanoTime() < deadline) {
            passUntilIdle(sequencer);
            List<String> stored = db.markers(run);
            assertThat(stored.stream().filter(m -> m.endsWith(":A")).count()).as("A is stored whole or not at all")
                    .isIn(0L, 2L);
            if (db.markers(run).size() < 3) {
                sequencer.takeMark();
            }
        }
        assertThat(db.markers(run)).containsExactly("1:B", "2:A", "2:A");
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (var st = c.createStatement()) {
            st.execute(sql);
        }
    }

    /** Waits until {@code mark} is ripe on the sequencer's connection, then runs units without taking a newer mark. */
    private void unitsUnder(HistorySequencer sequencer, HistorySequencer.Mark mark) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (sequencer.ripen() == null || sequencer.current().n() < mark.n()) {
            assertThat(System.nanoTime()).as("mark ripens").isLessThan(deadline);
            Thread.sleep(5);
        }
        for (UUID run : sequencer.discover(1000)) {
            while (sequencer.unit(run) == HistorySequencer.UnitResult.PROGRESS) {
                // under this mark only
            }
        }
    }

    /**
     * L2 against the production mark: writers that run between the mark's two statements. B held its xid before the
     * mark and writes last (highest id), W starts and commits in the window. Drawn V first, both have ids above V and
     * wait for a later mark; drawn N first (the mutant), B (xid below N, id below V) would be admitted before W.
     */
    @Test
    void writersBetweenTheTwoStatementsOfAMarkAreNotAdmittedByIt() throws Exception {
        UUID run = db.bareRun(1_000_000);
        HistorySequencer sequencer = db.sequencer();
        try (Connection b = open(); Connection w = open()) {
            exec(b, "SELECT pg_current_xact_id()");
            sequencer.setHooks(new HistorySequencer.Hooks() {
                @Override
                public void betweenVAndN(long v) {
                    try {
                        HistoryDb.append(w, run, "W");
                        w.commit();
                        HistoryDb.append(b, run, "B");
                        b.commit();
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
            HistorySequencer.Mark mark = sequencer.takeMark();
            sequencer.setHooks(HistorySequencer.Hooks.NONE);
            unitsUnder(sequencer, mark);
            assertThat(db.markers(run)).as("nothing written after V is admitted by the mark").isEmpty();
        }
        db.settle();
        assertThat(db.markers(run)).containsExactly("1:W", "2:B");
    }

    /** A pass whose discovery returned a full batch of runs continues at once instead of waiting the interval. */
    @Test
    void aFullBatchOfRunsContinuesInTheSamePass() throws Exception {
        List<UUID> runs = List.of(db.bareRun(1_000_000), db.bareRun(1_000_000), db.bareRun(1_000_000));
        for (UUID run : runs) {
            try (Connection c = db.connect()) {
                HistoryDb.append(c, run, "x");
            }
        }
        HistoryProperties d = HistoryProperties.defaults();
        HistorySequencer sequencer = db.sequencer(new HistoryProperties(d.sequencerInterval(), 1, 500, 20,
                1_000_000, d.retention(), d.pruneInterval(), d.pruneBatch(), d.pageMax()));
        HistorySequencer.Mark mark = sequencer.takeMark();
        while (sequencer.ripen() == null || sequencer.current().n() < mark.n()) {
            Thread.sleep(5);
        }
        sequencer.pass(() -> true);
        for (UUID run : runs) {
            assertThat(db.markers(run)).as("every run of a one-run batch size in one pass").containsExactly("1:x");
        }
    }

    /** ADR test 2, the C/D schedule: admission by finished xid without V would move D before C. */
    @Test
    void aFinishedTransactionAboveVWaitsForAnOpenOneThatSortsBeforeIt() throws Exception {
        UUID run = db.bareRun(1_000_000);
        HistorySequencer sequencer = db.sequencer();
        try (Connection d = open(); Connection c = open()) {
            exec(d, "SELECT pg_current_xact_id()");          // D: low xid
            HistorySequencer.Mark mark = sequencer.takeMark();
            HistoryDb.append(c, run, "C");                    // C: xid above N, id above V
            HistoryDb.append(d, run, "D");                    // D: xid below N, higher id
            d.commit();
            unitsUnder(sequencer, mark);                      // ripe: C's xid is above N
            assertThat(db.markers(run)).as("D is finished but its last id is above V").isEmpty();
            // Staged by the unit that could not move it: kept as a pending row (the move writes the staged
            // transactions it does not pick), so the next mark moves it without staging it again.
            assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_pending WHERE run_id = ?", Long.class,
                    run)).as("D waits as a pending row").isEqualTo(1L);
            c.commit();
        }
        db.settle();
        assertThat(db.markers(run)).containsExactly("1:C", "2:D");
    }

    /** The append function evaluates the transaction's xid before it draws the id. */
    @Test
    void theInboxWritersTakeTheXidBeforeTheId() {
        for (String function : List.of("flowyard_history_append", "flowyard_history_task_state",
                "flowyard_history_task_states")) {
            String body = db.jdbc.queryForObject("SELECT pg_get_functiondef(?::regproc)", String.class, function);
            int xid = body.indexOf("pg_current_xact_id()");
            int id = body.indexOf("nextval(");
            assertThat(xid).as(function).isPositive();
            assertThat(id).as(function).isGreaterThan(xid);
            assertThat(body.substring(xid, id)).as(function).contains(";");   // its own statement, before nextval
        }
    }

    @Test
    void theCapBetweenTheEntriesOfOneTransactionDropsItWhole() throws SQLException {
        UUID run = db.bareRun(2);
        HistorySequencer sequencer = db.sequencer();
        try (Connection a = open(); Connection b = open()) {
            HistoryDb.append(a, run, "A");
            HistoryDb.append(b, run, "B");
            b.commit();
            sequencer.takeMark();
            HistoryDb.append(a, run, "A");
            a.commit();
        }
        db.settle();
        assertThat(db.markers(run)).containsExactly("1:B");
        Map<String, Object> meta = db.jdbc.queryForMap("SELECT truncated_after_seq, dropped_count, next_seq "
                + "FROM run_history_meta WHERE run_id = ?", run);
        assertThat(meta).containsEntry("truncated_after_seq", 1L).containsEntry("dropped_count", 2L)
                .containsEntry("next_seq", 2L);
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_inbox WHERE run_id = ?", Long.class, run))
                .isZero();
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_pending WHERE run_id = ?", Long.class,
                run)).isZero();
    }

    @Test
    void aDependencyOverALowerIdKeepsItsCauseFirst() throws Exception {
        for (boolean passes : new boolean[] {false, true}) {
            UUID run = db.bareRun(1_000_000);
            UUID taskA = task(run, "a");
            UUID taskB = task(run, "b");
            HistorySequencer sequencer = db.sequencer();
            try (Connection t1 = open(); Connection t2 = open()) {
                update(t2, taskA, "READY");                 // T2's entry for A: the lowest id
                update(t1, taskB, "READY");                 // T1 holds B
                CompletableFuture<Void> blocked = CompletableFuture.runAsync(() -> {
                    try {
                        update(t2, taskB, "RUNNING");       // waits for T1
                        t2.commit();
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                });
                Thread.sleep(300);
                if (passes) {
                    sequencer.pass(() -> true);
                }
                t1.commit();
                blocked.get(10, TimeUnit.SECONDS);
            }
            if (passes) {
                sequencer.pass(() -> true);
            }
            db.settle();
            List<String> order = db.jdbc.queryForList("SELECT tx || ':' || task_key || ':' || (flowyard_history_entry_data(h) ->> 'state') "
                    + "FROM run_history h WHERE run_id = ? ORDER BY seq", String.class, run);
            assertThat(order).containsExactly("1:b:READY", "2:a:READY", "2:b:RUNNING");
        }
    }

    private UUID task(UUID run, String key) {
        return db.jdbc.queryForObject("INSERT INTO task_instance (run_id, task_key, handler, state) "
                + "VALUES (?, ?, 'echo', 'PENDING') RETURNING id", UUID.class, run, key);
    }

    private static void update(Connection c, UUID task, String state) throws SQLException {
        try (var ps = c.prepareStatement("UPDATE task_instance SET state = ? WHERE id = ?")) {
            ps.setString(1, state);
            ps.setObject(2, task);
            ps.executeUpdate();
        }
    }

    /**
     * Test 5: many writers committing or rolling back random state changes on the rows of two runs, some transactions
     * spanning both, while two sequencers with their own marks pass at random. Afterwards every run's history is
     * gap-free, contiguous per transaction, chained per task, and equal to the order computed offline from a copy of
     * every committed inbox row.
     */
    @RepeatedTest(2)
    void theStoredOrderIsTheOfflineOrderUnderStress() throws Exception {
        db.admin().execute("""
                CREATE TABLE inbox_copy AS SELECT * FROM run_history_inbox WITH NO DATA;
                CREATE FUNCTION copy_inbox() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN INSERT INTO inbox_copy SELECT NEW.*; RETURN NULL; END $$;
                CREATE TRIGGER copy_inbox AFTER INSERT ON run_history_inbox FOR EACH ROW EXECUTE FUNCTION copy_inbox();
                GRANT SELECT, INSERT ON inbox_copy TO flowyard_app;
                """);
        List<UUID> runs = List.of(db.bareRun(1_000_000), db.bareRun(1_000_000));
        Map<UUID, List<UUID>> tasks = new HashMap<>();
        for (UUID run : runs) {
            List<UUID> ids = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                ids.add(task(run, "t" + i));
            }
            tasks.put(run, ids);
        }
        String[] states = {"PENDING", "READY", "RUNNING", "SUCCEEDED"};
        AtomicBoolean stop = new AtomicBoolean();
        List<CompletableFuture<Void>> work = new ArrayList<>();
        for (int w = 0; w < 6; w++) {
            work.add(CompletableFuture.runAsync(() -> {
                Random random = ThreadLocalRandom.current();
                try (Connection c = open()) {
                    for (int i = 0; i < 120; i++) {
                        try {
                            int changes = 1 + random.nextInt(3);
                            for (int k = 0; k < changes; k++) {
                                List<UUID> pick = tasks.get(runs.get(random.nextInt(2)));
                                update(c, pick.get(random.nextInt(pick.size())), states[random.nextInt(4)]);
                            }
                            if (random.nextInt(5) == 0) {
                                c.rollback();
                            } else {
                                c.commit();
                            }
                        } catch (SQLException e) {
                            c.rollback();   // deadlock between two random multi-row writers: aborted, fine
                        }
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            }));
        }
        HistorySequencer one = db.sequencer();
        HistorySequencer two = db.sequencer();
        for (HistorySequencer s : List.of(one, two)) {
            work.add(CompletableFuture.runAsync(() -> {
                Random random = ThreadLocalRandom.current();
                while (!stop.get()) {
                    s.pass(() -> true);
                    try {
                        Thread.sleep(random.nextInt(20));
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }));
        }
        CompletableFuture.allOf(work.subList(0, 6).toArray(CompletableFuture[]::new)).get(240, TimeUnit.SECONDS);
        stop.set(true);
        CompletableFuture.allOf(work.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
        db.settle();
        for (UUID run : runs) {
            List<Map<String, Object>> stored = db.jdbc.queryForList("SELECT seq, tx, tx_end, inbox_id, task_id, "
                    + "flowyard_history_entry_data(h) ->> 'state' AS state, "
                    + "flowyard_history_entry_data(h) ->> 'previousState' AS previous FROM run_history h "
                    + "WHERE run_id = ? ORDER BY seq", run);
            List<Map<String, Object>> copy = db.jdbc.queryForList("SELECT xid::text AS xid, id FROM inbox_copy "
                    + "WHERE run_id = ?", run);
            Map<String, Long> last = new HashMap<>();
            for (Map<String, Object> row : copy) {
                last.merge((String) row.get("xid"), (Long) row.get("id"), Math::max);
            }
            List<Long> offline = copy.stream().sorted(Comparator
                    .comparing((Map<String, Object> r) -> last.get((String) r.get("xid")))
                    .thenComparing(r -> (Long) r.get("id"))).map(r -> (Long) r.get("id")).toList();
            assertThat(stored.stream().map(r -> (Long) r.get("inbox_id")).toList()).isEqualTo(offline);
            long tx = 1;
            Map<UUID, String> lastState = new HashMap<>();
            for (int i = 0; i < stored.size(); i++) {
                Map<String, Object> r = stored.get(i);
                assertThat(r.get("seq")).isEqualTo((long) i + 1);
                assertThat(r.get("tx")).isEqualTo(tx);
                if ((Boolean) r.get("tx_end")) {
                    tx++;
                }
                UUID task = (UUID) r.get("task_id");
                if (lastState.containsKey(task)) {
                    assertThat(r.get("previous")).as("per-task chain").isEqualTo(lastState.get(task));
                }
                lastState.put(task, (String) r.get("state"));
            }
            assertThat(stored).isNotEmpty();
        }
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_pending", Long.class)).isZero();
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history_inbox", Long.class)).isZero();
    }

    /**
     * Test 5, liveness: writers on one run faster than one unit's budget, one unit per pass, a sequencer handover
     * midway: the stored history keeps growing while the writers are active (the pinned target is never replaced).
     */
    @Test
    void aBusyRunAdvancesWhileItsWritersAreActiveAcrossAHandover() throws Exception {
        UUID run = db.bareRun(10_000_000);
        AtomicBoolean stop = new AtomicBoolean();
        List<CompletableFuture<Void>> writers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            writers.add(CompletableFuture.runAsync(() -> {
                try (Connection c = open()) {
                    while (!stop.get()) {
                        for (int i = 0; i < 5; i++) {
                            HistoryDb.append(c, run, "w");
                        }
                        c.commit();
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            }, THREADS));
        }
        HistoryProperties small = db.properties(20, 10_000_000, 1);
        List<Integer> advancesPerSequencer = new ArrayList<>();
        List<Long> observed = new ArrayList<>();
        List<String> phases = new ArrayList<>();
        for (HistorySequencer sequencer : List.of(db.sequencer(small), db.sequencer(small))) {
            AtomicBoolean phase = new AtomicBoolean(true);
            CompletableFuture<Void> passes = CompletableFuture.runAsync(() -> {
                while (phase.get()) {
                    sequencer.pass(phase::get);
                }
            }, THREADS);
            int advances = 0;
            long last = db.jdbc.queryForObject("SELECT next_seq - 1 FROM run_history_meta WHERE run_id = ?",
                    Long.class, run);
            // Until a few advances were seen (deadline generous for a slow, shared runner). The writers outpace the
            // sequencer with K = 20, so each pinned target lies further ahead than the last: lingering in a phase would
            // only grow the backlog the next sequencer starts with, not test more.
            long until = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            while (advances < 3 && System.nanoTime() < until) {
                long now = db.jdbc.queryForObject("SELECT next_seq - 1 FROM run_history_meta WHERE run_id = ?",
                        Long.class, run);
                if (now > last) {
                    advances++;
                    observed.add(now);
                    last = now;
                }
                Thread.sleep(20);
            }
            phase.set(false);
            passes.get(60, TimeUnit.SECONDS);
            advancesPerSequencer.add(advances);
            phases.add(db.jdbc.queryForMap("SELECT (SELECT count(*) FROM run_history_inbox WHERE run_id = ?) AS inbox, "
                    + "(SELECT count(*) FROM run_history_pending WHERE run_id = ?) AS pending, next_seq, "
                    + "staged_xid::text AS staged, target_xid::text AS target, settled_id, "
                    + "pg_snapshot_xmax(pg_current_snapshot())::text AS now FROM run_history_meta WHERE run_id = ?", run, run, run)
                    .toString());
            sequencer.close();   // handover: the next sequencer continues the pinned target
        }
        stop.set(true);
        CompletableFuture.allOf(writers.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
        assertThat(advancesPerSequencer).as("lastSeq advanced while the writers were active, before and after the "
                + "handover: " + observed + " " + phases).allMatch(n -> n >= 2);
        db.settle();
        long total = db.jdbc.queryForObject("SELECT count(*) FROM run_history WHERE run_id = ?", Long.class, run);
        assertThat(total).isEqualTo(db.jdbc.queryForObject("SELECT next_seq - 1 FROM run_history_meta "
                + "WHERE run_id = ?", Long.class, run));
    }
}
