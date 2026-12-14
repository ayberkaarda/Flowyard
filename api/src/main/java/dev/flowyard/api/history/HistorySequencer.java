package dev.flowyard.api.history;

import dev.flowyard.api.leader.LeaderTask;
import dev.flowyard.api.leader.Term;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The leader's history sequencer {@value #LOOP} (ADR 0009, "Settling" and "Sequencer"). It moves each finished
 * transaction of a run from {@code run_history_inbox} into {@code run_history}, numbered in the order of the
 * transaction's last inbox id, and only the part of a run's history that can no longer change.
 *
 * <p>A <em>mark</em> {@code (V, N)} is taken by two statements on the sequencer's one dedicated connection:
 * {@code V := nextval(inbox sequence)}, then {@code N := pg_current_xact_id()} in a transaction of its own. It is ripe
 * in a later snapshot of that connection whose {@code xmin > N}: every transaction with xid {@code <= N} has finished,
 * and every transaction whose last id is {@code <= V} has an xid {@code <= N}. A transaction is moved when its xid is
 * {@code <= N} and its last id {@code <= V} for a ripe mark, lowest last id first. Marks live in memory and die with
 * the connection; a sequencer on a hot standby fails to take one and moves nothing.
 *
 * <p>Each unit is one transaction on one run under the run's history lock (a {@code try} advisory lock); the pinned
 * target in {@code run_history_meta} lets any replica continue a run's work. A plain object: tests create several on
 * one database.
 */
public class HistorySequencer implements LeaderTask {

    public static final String LOOP = "history-sequencer";
    public static final String APPLICATION_NAME = "flowyard-history";

    /** Marks kept while unripe; when full, no new mark is taken until one ripens. */
    static final int MAX_MARKS = 64;

    /**
     * Pauses while a pass waits for its own mark to ripen, 75 ms in all. Under load a mark is never ripe when it is
     * taken, because some writer is always in flight; most finish within milliseconds. Without the wait every entry
     * would stay for one more whole cycle. The short wait leaves time to process runs on the sequencer's thread.
     */
    static final long[] RIPEN_PAUSES_MILLIS = {5, 10, 20, 40};

    private static final Logger log = LoggerFactory.getLogger(HistorySequencer.class);
    private static final UUID ZERO = new UUID(0, 0);

    /** A mark: {@code v} drawn first, {@code n} after it, {@code takenAt} for the settle-lag gauge. */
    public record Mark(long v, long n, long takenAtNanos) {
    }

    /** What one unit did. */
    public enum UnitResult {
        /** Another unit on this run can do more. */
        PROGRESS,
        /** Nothing left for the current mark. */
        IDLE,
        /** Another sequencer holds the run's history lock. */
        BUSY
    }

    /** Test hooks; no-ops in production. */
    public interface Hooks {

        Hooks NONE = new Hooks() {
        };

        /** In {@link #takeMark}, after {@code V} was drawn and before {@code N} is taken. */
        default void betweenVAndN(long v) {
        }

        /** In a pass, before each pause for its own mark to ripen; {@code attempt} counts from 0. */
        default void beforeRipenPause(int attempt) {
        }

        /** Inside a unit, after the history lock was taken and before anything was read. */
        default void afterLock(UUID runId) {
        }
    }

    private final Callable<Connection> connections;
    private final HistoryProperties properties;
    private final HistoryMetrics metrics;
    private final Deque<Mark> marks = new ArrayDeque<>();
    private volatile Hooks hooks = Hooks.NONE;
    private Connection connection;
    private JdbcClient jdbc;
    private TransactionTemplate tx;
    private Mark current;
    private UUID cursor = ZERO;
    private long gaugesAtNanos;

    /**
     * @param connections opens the sequencer's dedicated connection (held until it fails or the term ends)
     */
    public HistorySequencer(Callable<Connection> connections, HistoryProperties properties, HistoryMetrics metrics) {
        this.connections = connections;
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
        return properties.sequencerInterval();
    }

    @Override
    public void termStarted(Term term) {
        metrics.registerLeaderGauges();
    }

    /** Removes the gauges and, off the elector thread, closes the connection (dropping its marks). */
    @Override
    public void termEnded(Term term, Executor worker) {
        metrics.removeLeaderGauges();
        worker.execute(this::close);
    }

    /**
     * One pass: take a mark when the inbox has rows, give it a moment to ripen ({@link #RIPEN_PAUSES_MILLIS}), promote
     * the newest ripe mark, then work through up to {@code sequencer-batch-runs} runs, at most
     * {@code sequencer-max-units} units each. A pass that stopped at a limit continues at once, within a time budget, so a
     * backlog does not wait for the interval.
     */
    @Override
    public synchronized void pass(BooleanSupplier proceed) {
        if (!proceed.getAsBoolean()) {
            return;
        }
        try {
            open();
            boolean marked = inboxHasRows() && marks.size() < MAX_MARKS;
            if (marked) {
                takeMark();
            }
            ripen();
            if (marked && !awaitOwnMark(proceed)) {
                return;
            }
            gauges();
            long budget = System.nanoTime() + Math.max(Duration.ofSeconds(5).toNanos(),
                    5 * properties.sequencerInterval().toNanos());
            boolean limited;
            do {
                limited = false;
                List<UUID> runs = discover(properties.sequencerBatchRuns());
                // A full batch means more runs are waiting: continue at once (within the budget) like a unit limit.
                limited = runs.size() >= properties.sequencerBatchRuns();
                for (UUID run : runs) {
                    if (!proceed.getAsBoolean()) {
                        return;
                    }
                    limited |= work(run, properties.sequencerMaxUnits());
                    cursor = run;
                }
                ripen();
            } while (limited && proceed.getAsBoolean() && System.nanoTime() - budget < 0);
        } catch (RuntimeException | SQLException e) {
            metrics.failure();
            log.warn("History sequencer pass failed: {}", e.getMessage());
            close();
        }
    }

    /**
     * Waits briefly until the mark this pass took is ripe. Only when it is the one mark left: an older unripe mark
     * means that a transaction has been open for a whole cycle, and waiting would delay work on ripe marks. The
     * wait decides when a mark is looked at again, never whether it counts as ripe, and no transaction is open meanwhile.
     * False when the term ended or the thread was interrupted: the pass ends without touching the database again.
     */
    private boolean awaitOwnMark(BooleanSupplier proceed) throws SQLException {
        for (int attempt = 0; attempt < RIPEN_PAUSES_MILLIS.length && marks.size() == 1; attempt++) {
            hooks.beforeRipenPause(attempt);
            try {
                Thread.sleep(RIPEN_PAUSES_MILLIS[attempt]);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (!proceed.getAsBoolean()) {
                return false;
            }
            ripen();
        }
        return true;
    }

    /** Runs up to {@code maxUnits} units on one run; true when it stopped at the limit with work left. */
    boolean work(UUID run, int maxUnits) {
        for (int i = 0; i < maxUnits; i++) {
            UnitResult result = unit(run);
            if (result != UnitResult.PROGRESS) {
                return false;
            }
        }
        return true;
    }

    /** Takes a mark: {@code V} first, then {@code N} in a transaction of its own (two autocommit statements). */
    public synchronized Mark takeMark() throws SQLException {
        open();
        long v = jdbc.sql("SELECT nextval('run_history_inbox_id_seq')").query(Long.class).single();
        hooks.betweenVAndN(v);
        long n = Long.parseLong(jdbc.sql("SELECT pg_current_xact_id()::text").query(String.class).single());
        Mark mark = new Mark(v, n, System.nanoTime());
        marks.addLast(mark);
        return mark;
    }

    /**
     * Promotes the newest mark that is ripe in a fresh snapshot of this connection to the current mark; it and the
     * older ones leave the list. Returns the current mark (null when none was ever ripe on this connection).
     */
    public synchronized Mark ripen() throws SQLException {
        open();
        if (!marks.isEmpty()) {
            long xmin = Long.parseLong(jdbc.sql("SELECT pg_snapshot_xmin(pg_current_snapshot())::text")
                    .query(String.class).single());
            while (!marks.isEmpty() && marks.peekFirst().n() < xmin) {
                current = marks.removeFirst();
            }
        }
        return current;
    }

    /** The current (ripe) mark, or null. */
    public synchronized Mark current() {
        return current;
    }

    /** Unripe marks held now. */
    public synchronized int pendingMarks() {
        return marks.size();
    }

    /** Runs with inbox or pending rows, from the discovery cursor on (wrapping around), at most {@code limit}. */
    public synchronized List<UUID> discover(int limit) throws SQLException {
        open();
        Set<UUID> found = new LinkedHashSet<>(discoverAfter(cursor, limit));
        if (found.size() < limit && !ZERO.equals(cursor)) {
            for (UUID run : discoverAfter(ZERO, limit)) {
                if (found.size() >= limit) {
                    break;
                }
                found.add(run);
            }
        }
        return new ArrayList<>(found);
    }

    static final String DISCOVER = """
            WITH RECURSIVE i AS (
                (SELECT run_id FROM run_history_inbox WHERE run_id > :after ORDER BY run_id LIMIT 1)
                UNION ALL
                SELECT (SELECT x.run_id FROM run_history_inbox x WHERE x.run_id > i.run_id ORDER BY x.run_id LIMIT 1)
                FROM i WHERE i.run_id IS NOT NULL),
            p AS (
                (SELECT run_id FROM run_history_pending WHERE run_id > :after ORDER BY run_id LIMIT 1)
                UNION ALL
                SELECT (SELECT x.run_id FROM run_history_pending x WHERE x.run_id > p.run_id ORDER BY x.run_id LIMIT 1)
                FROM p WHERE p.run_id IS NOT NULL)
            SELECT run_id FROM (
                (SELECT run_id FROM i WHERE run_id IS NOT NULL LIMIT :limit)
                UNION
                (SELECT run_id FROM p WHERE run_id IS NOT NULL LIMIT :limit)) u
            ORDER BY run_id LIMIT :limit""";

    private List<UUID> discoverAfter(UUID after, int limit) {
        return jdbc.sql(DISCOVER).param("after", after).param("limit", limit).query(UUID.class).list();
    }

    /**
     * One unit on one run, in one transaction (ADR 0009, "Sequencer", unit steps 1 to 7): history lock, meta row,
     * discard or stage towards the pinned target, settle, move.
     */
    public synchronized UnitResult unit(UUID runId) {
        long start = System.nanoTime();
        HistoryUnits.Moved[] moved = {HistoryUnits.Moved.NONE};
        long[] discarded = {0, 0};
        UnitResult result;
        try {
            open();
            Mark mark = current;
            HistoryUnits units = new HistoryUnits(jdbc, properties.sequencerBatchRows());
            result = tx.execute(status -> {
                jdbc.sql("SET LOCAL statement_timeout = '30s'").update();
                if (!units.tryLock(runId)) {
                    return UnitResult.BUSY;
                }
                hooks.afterLock(runId);
                HistoryUnits.Meta meta = units.meta(runId).orElse(null);
                if (meta == null || meta.truncatedAfterSeq() != null) {
                    long[] counts = units.discard(runId, meta != null);
                    discarded[0] = counts[1];
                    discarded[1] = meta == null ? 0 : 1;
                    return counts[0] + counts[1] > 0 ? UnitResult.PROGRESS : UnitResult.IDLE;
                }
                boolean progress = false;
                Long targetXid = meta.targetXid();
                Long targetId = meta.targetId();
                if (targetXid == null && mark != null
                        && (mark.n() > meta.stagedXid() || mark.v() > meta.settledId())) {
                    units.pin(runId, mark.n(), mark.v());
                    targetXid = mark.n();
                    targetId = mark.v();
                }
                long settled = meta.settledId();
                HistoryUnits.Fresh fresh = HistoryUnits.Fresh.NONE;
                if (targetXid != null) {
                    long staged = meta.stagedXid();
                    if (staged < targetXid) {
                        HistoryUnits.Staged step = units.stageDeferred(runId, staged, targetXid);
                        staged = step.stagedXid();
                        fresh = step.fresh();
                        progress = true;
                    }
                    if (staged >= targetXid) {
                        units.settle(runId, targetId);
                        settled = Math.max(settled, targetId);
                        progress = true;
                    }
                }
                // The move also writes the staged transactions it does not pick as pending rows, so it runs
                // whenever this unit staged any.
                if (fresh.count() > 0 || units.hasSettledPending(runId, settled)) {
                    moved[0] = units.move(runId, meta, settled, fresh);
                    progress |= moved[0].moved() > 0;
                }
                return progress ? UnitResult.PROGRESS : UnitResult.IDLE;
            });
        } catch (RuntimeException | SQLException e) {
            metrics.failure();
            log.warn("History sequencer unit for run {} failed: {}", runId, e.getMessage());
            if (!valid()) {
                close();
            }
            return UnitResult.IDLE;
        }
        metrics.unit(System.nanoTime() - start);
        HistoryUnits.Moved m = moved[0];
        m.kinds().forEach(metrics::sequenced);
        m.lags().forEach(metrics::lag);
        metrics.discarded("truncated", m.moved() - m.inserted());
        metrics.discarded(discarded[1] == 1 ? "truncated" : "unrecorded", discarded[0]);
        return result;
    }

    /**
     * Test helper ({@code settle()} of the ADR's tests): takes a mark, waits until it is ripe and runs units on every
     * run with work until none is left. Fails after {@code timeout}.
     */
    public synchronized void settle(Duration timeout) throws SQLException {
        Mark mark = takeMark();
        long deadline = System.nanoTime() + timeout.toNanos();
        while (current == null || current.n() < mark.n()) {
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("mark " + mark + " not ripe after " + timeout);
            }
            ripen();
            if (current == null || current.n() < mark.n()) {
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted");
                }
            }
        }
        boolean any;
        do {
            any = false;
            cursor = ZERO;
            for (UUID run : discover(Integer.MAX_VALUE / 2)) {
                while (unit(run) == UnitResult.PROGRESS) {
                    any = true;
                }
            }
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("not settled after " + timeout);
            }
        } while (any);
    }

    private boolean inboxHasRows() {
        return !jdbc.sql("SELECT 1 FROM run_history_inbox LIMIT 1").query().listOfRows().isEmpty();
    }

    static final String INBOX_OLDEST = """
            WITH RECURSIVE i AS (
                (SELECT run_id FROM run_history_inbox ORDER BY run_id LIMIT 1)
                UNION ALL
                SELECT (SELECT x.run_id FROM run_history_inbox x WHERE x.run_id > i.run_id ORDER BY x.run_id LIMIT 1)
                FROM i WHERE i.run_id IS NOT NULL)
            SELECT coalesce(extract(epoch FROM clock_timestamp() - min(
                       (SELECT x.ts FROM run_history_inbox x WHERE x.run_id = r.run_id ORDER BY x.xid, x.id LIMIT 1))),
                   0)::float8
            FROM (SELECT run_id FROM i WHERE run_id IS NOT NULL LIMIT 1000) r""";

    /** The leader gauges, refreshed at most once a second. */
    private void gauges() {
        long now = System.nanoTime();
        if (now - gaugesAtNanos < 1_000_000_000L) {
            return;
        }
        gaugesAtNanos = now;
        Mark oldest = marks.peekFirst();
        metrics.settleLag(oldest == null ? 0 : (now - oldest.takenAtNanos()) / 1e9);
        Double oldestInbox = jdbc.sql(INBOX_OLDEST).query(Double.class).single();
        metrics.inboxOldest(oldestInbox == null ? 0 : Math.max(0, oldestInbox));
    }

    private void open() throws SQLException {
        if (connection != null) {
            return;
        }
        try {
            Connection opened = connections.call();
            opened.setAutoCommit(true);
            SingleConnectionDataSource ds = new SingleConnectionDataSource(opened, true);
            connection = opened;
            jdbc = JdbcClient.create(ds);
            tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            throw new SQLException("cannot open the sequencer connection: " + e.getMessage(), e);
        }
    }

    private boolean valid() {
        try {
            return connection != null && connection.isValid(2);
        } catch (SQLException e) {
            return false;
        }
    }

    /** Closes the connection and drops every mark taken on it (they are only valid on that connection). */
    public synchronized void close() {
        marks.clear();
        current = null;
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException e) {
                log.debug("Closing the sequencer connection: {}", e.getMessage());
            }
        }
        connection = null;
        jdbc = null;
        tx = null;
    }
}
