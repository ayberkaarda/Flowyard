package dev.flowyard.api.history;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A pass moves what was committed before it started, also while other transactions are in flight, instead of leaving
 * it for the next pass (ADR 0009, "Sequencer", step 2), and the order stays that of the definition.
 */
@Timeout(120)
class HistoryKeepsUpIT {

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

    @Test
    void aTransactionThatEndsDuringThePassDoesNotCostTheOthersACycle() throws SQLException {
        UUID run = db.bareRun(1_000_000);
        HistorySequencer sequencer = db.sequencer();
        try (Connection a = open(); Connection b = open()) {
            HistoryDb.append(a, run, "A");
            HistoryDb.append(b, run, "B");
            b.commit();
            // A holds its xid when the mark is taken, so the mark is not ripe yet; it commits during the second pause.
            sequencer.setHooks(new HistorySequencer.Hooks() {
                @Override
                public void beforeRipenPause(int attempt) {
                    if (attempt == 1) {
                        try {
                            a.commit();
                        } catch (SQLException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                }
            });
            sequencer.pass(() -> true);
        }
        assertThat(db.markers(run)).as("moved by the pass that took the mark").containsExactly("1:A", "2:B");
    }

    @Test
    void aTransactionThatStaysOpenHoldsTheHistoryBackAndIsWaitedForOnlyOnce() throws SQLException {
        UUID run = db.bareRun(1_000_000);
        HistorySequencer sequencer = db.sequencer();
        AtomicInteger pauses = new AtomicInteger();
        sequencer.setHooks(new HistorySequencer.Hooks() {
            @Override
            public void beforeRipenPause(int attempt) {
                pauses.incrementAndGet();
            }
        });
        try (Connection a = open(); Connection b = open()) {
            HistoryDb.append(a, run, "A");
            HistoryDb.append(b, run, "B");
            b.commit();
            sequencer.pass(() -> true);
            assertThat(pauses.get()).isEqualTo(HistorySequencer.RIPEN_PAUSES_MILLIS.length);
            sequencer.pass(() -> true);
            assertThat(pauses.get()).as("no further wait behind an older unripe mark")
                    .isEqualTo(HistorySequencer.RIPEN_PAUSES_MILLIS.length);
            assertThat(db.markers(run)).as("B is committed, but A may still sort before it").isEmpty();
            a.commit();
        }
        sequencer.pass(() -> true);
        sequencer.pass(() -> true);
        assertThat(db.markers(run)).containsExactly("1:A", "2:B");
    }

    @Test
    void aTermThatEndsDuringTheWaitEndsThePass() throws SQLException {
        UUID run = db.bareRun(1_000_000);
        HistorySequencer sequencer = db.sequencer();
        AtomicBoolean leading = new AtomicBoolean(true);
        AtomicInteger pauses = new AtomicInteger();
        try (Connection a = open()) {
            HistoryDb.append(a, run, "A");
            try (Connection b = open()) {
                HistoryDb.append(b, run, "B");
                b.commit();
            }
            sequencer.setHooks(new HistorySequencer.Hooks() {
                @Override
                public void beforeRipenPause(int attempt) {
                    pauses.incrementAndGet();
                    leading.set(false);
                    try {
                        a.commit();
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
            sequencer.pass(leading::get);
        }
        assertThat(pauses.get()).isEqualTo(1);
        assertThat(sequencer.pendingMarks()).as("the mark would be ripe, but was not looked at again").isEqualTo(1);
        assertThat(db.markers(run)).isEmpty();
    }

    @Test
    void anInterruptDuringTheWaitEndsThePassAndStaysSet() throws SQLException {
        UUID run = db.bareRun(1_000_000);
        HistorySequencer sequencer = db.sequencer();
        try (Connection a = open(); Connection b = open()) {
            HistoryDb.append(b, run, "B");
            b.commit();
            // B is behind a ripe mark that no pass has used yet, so a pass that went on would move it.
            sequencer.takeMark();
            sequencer.ripen();
            assertThat(sequencer.current()).isNotNull();
            HistoryDb.append(a, run, "A");
            sequencer.setHooks(new HistorySequencer.Hooks() {
                @Override
                public void beforeRipenPause(int attempt) {
                    Thread.currentThread().interrupt();
                }
            });
            sequencer.pass(() -> true);
            assertThat(Thread.interrupted()).as("the flag is kept for the scheduler").isTrue();
            assertThat(db.markers(run)).isEmpty();
            a.commit();
        }
    }

    @Test
    void keepsTheOrderAndEveryEntryWithWritersOfWhichSomeoneIsAlwaysInFlight() throws Exception {
        UUID run = db.bareRun(1_000_000);
        HistorySequencer sequencer = db.sequencer();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger written = new AtomicInteger();
        ExecutorService threads = Executors.newCachedThreadPool();
        List<Future<?>> writers = new ArrayList<>();
        try {
            for (int w = 0; w < 8; w++) {
                String writer = "w" + w;
                writers.add(threads.submit(() -> {
                    try (Connection c = open()) {
                        for (int i = 0; !stop.get(); i++) {
                            HistoryDb.append(c, run, writer + "-" + i);
                            Thread.sleep(10);
                            c.commit();
                            written.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            for (int i = 0; i < 15; i++) {
                Thread.sleep(50);
                sequencer.pass(() -> true);
            }
        } finally {
            stop.set(true);
            threads.shutdown();
        }
        assertThat(threads.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        for (Future<?> writer : writers) {
            writer.get();
        }
        assertThat(written.get()).isPositive();

        db.settle();
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM run_history WHERE run_id = ?", Integer.class, run))
                .as("every entry once").isEqualTo(written.get());
        assertThat(db.jdbc.queryForObject("SELECT max(seq) FROM run_history WHERE run_id = ?", Integer.class, run))
                .as("no gap").isEqualTo(written.get());
        assertThat(db.jdbc.queryForObject("""
                SELECT count(*) FROM (SELECT inbox_id, lag(inbox_id) OVER (ORDER BY seq) AS previous
                                      FROM run_history WHERE run_id = ?) h WHERE inbox_id < previous""",
                Integer.class, run)).as("one entry per transaction: the order is that of the inbox ids").isZero();
    }
}
