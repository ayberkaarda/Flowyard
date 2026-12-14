package dev.flowyard.api.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.logging.Logger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * The event outbox of ADR 0005 against a real PostgreSQL 16: the snapshot cursor (exactly once, no gaps, order of
 * dependent changes, rollbacks, long transactions), the reader (reconnect, stall, idle mode, two readers) and the
 * cleaner (retention never deletes an undelivered row, concurrent cleaners).
 *
 * <p>Own container without an application context, so no other reader or cleaner touches the outbox. Events here
 * are written straight into {@code event_outbox}, as the triggers do; {@code EventContractIT} covers the triggers.
 * Rows of different tests do not interfere: every cursor and reader starts at the current snapshot.
 */
@Timeout(120)
class EventOutboxIT {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int PROBE_ROWS = 8;

    static {
        POSTGRES.start();
    }

    @BeforeAll
    static void migrate() throws SQLException {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        try (Connection c = connect(); Statement s = c.createStatement()) {
            // Stands for task rows: a change that waits for another change of the same row depends on it.
            s.execute("CREATE TABLE outbox_probe (id int PRIMARY KEY, version int NOT NULL)");
            s.execute("INSERT INTO outbox_probe SELECT g, 0 FROM generate_series(1, " + PROBE_ROWS + ") g");
        }
    }

    @BeforeEach
    void emptyOutbox() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("DELETE FROM event_outbox");
        }
    }

    static Connection connect() throws SQLException {
        Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
        c.setAutoCommit(true);
        return c;
    }

    static Connection begin() throws SQLException {
        Connection c = connect();
        c.setAutoCommit(false);
        return c;
    }

    /** Writes one event as the triggers do: {@code {"type":"probe","name":...}}. */
    static void event(Connection c, String name) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("INSERT INTO event_outbox (payload) VALUES (?)")) {
            s.setString(1, "{\"type\":\"probe\",\"name\":\"" + name + "\"}");
            s.executeUpdate();
        }
    }

    /** Changes probe row {@code row} and writes an event carrying its new version, in one statement each. */
    static void change(Connection c, int row, String name) throws SQLException {
        int version;
        try (PreparedStatement s = c.prepareStatement(
                "UPDATE outbox_probe SET version = version + 1 WHERE id = ? RETURNING version")) {
            s.setInt(1, row);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                version = rs.getInt(1);
            }
        }
        try (PreparedStatement s = c.prepareStatement("INSERT INTO event_outbox (payload) VALUES (?)")) {
            s.setString(1, "{\"type\":\"probe\",\"name\":\"" + name + "\",\"row\":" + row + ",\"version\":"
                    + version + "}");
            s.executeUpdate();
        }
    }

    static long xid(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT pg_current_xact_id()::text")) {
            rs.next();
            return Long.parseLong(rs.getString(1));
        }
    }

    static List<String> names(List<OutboxCursor.Row> rows) {
        return rows.stream().map(r -> {
            try {
                return MAPPER.readTree(r.payload()).path("name").asText();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }).toList();
    }

    static long outboxCount(String name) throws SQLException {
        try (Connection c = connect(); PreparedStatement s = c.prepareStatement(
                "SELECT count(*) FROM event_outbox WHERE payload::json->>'name' = ?")) {
            s.setString(1, name);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ cursor ----

    /** ADR 0005 test 1: a row with a lower id whose transaction commits later is delivered later, not skipped. */
    @Test
    void lateCommitIsDeliveredAfterItsCommitNotSkipped() throws Exception {
        try (Connection reader = connect(); Connection a = begin(); Connection b = begin()) {
            OutboxCursor cursor = OutboxCursor.open(reader);
            event(a, "A");
            event(b, "B");
            b.commit();
            assertThat(names(cursor.poll())).containsExactly("B");
            a.commit();
            assertThat(names(cursor.poll())).containsExactly("A");
            assertThat(cursor.poll()).isEmpty();
        }
    }

    /**
     * ADR 0005 test 2: T2 gets its xid first, T1 changes row X and commits, T2 then changes X and commits while an
     * unrelated transaction with an xid between them stays open. X's events arrive in T1, T2 order, each once.
     */
    @Test
    void dependentChangesKeepTheirOrderUnderXidInversion() throws Exception {
        try (Connection reader = connect(); Connection t2 = begin(); Connection between = begin();
                Connection t1 = begin()) {
            OutboxCursor cursor = OutboxCursor.open(reader);
            long x2 = xid(t2);
            long xb = xid(between);
            long x1 = xid(t1);
            assertThat(x2).isLessThan(xb);
            assertThat(xb).isLessThan(x1);
            event(between, "unrelated");
            assertThat(cursor.poll()).isEmpty();

            change(t1, 1, "T1");
            assertThat(cursor.poll()).isEmpty();
            t1.commit();
            List<String> delivered = new ArrayList<>(names(cursor.poll()));
            assertThat(delivered).containsExactly("T1");

            change(t2, 1, "T2");
            assertThat(cursor.poll()).isEmpty();
            t2.commit();
            delivered.addAll(names(cursor.poll()));
            assertThat(delivered).containsExactly("T1", "T2");

            assertThat(cursor.poll()).isEmpty();
            between.commit();
            assertThat(names(cursor.poll())).containsExactly("unrelated");
            assertThat(cursor.poll()).isEmpty();
        }
    }

    /** ADR 0005 test 3: a rolled-back transaction leaves no event; a rolled-back savepoint only its own. */
    @Test
    void rollbacksAndSavepointRollbacksDeliverOnlyWhatCommitted() throws Exception {
        try (Connection reader = connect(); Connection w = begin()) {
            OutboxCursor cursor = OutboxCursor.open(reader);
            event(w, "rolled-back");
            w.rollback();
            assertThat(cursor.poll()).isEmpty();

            event(w, "kept-1");
            var savepoint = w.setSavepoint();
            event(w, "lost");
            w.rollback(savepoint);
            event(w, "kept-2");
            var inner = w.setSavepoint();
            event(w, "kept-3");
            w.releaseSavepoint(inner);
            w.commit();
            assertThat(names(cursor.poll())).containsExactly("kept-1", "kept-2", "kept-3");
            assertThat(cursor.poll()).isEmpty();
        }
    }

    /** ADR 0005 test 4: a long open writer delays only its own events; they arrive after its commit. */
    @Test
    void longWriterDelaysOnlyItsOwnEvents() throws Exception {
        try (Connection reader = connect(); Connection longWriter = begin(); Connection other = connect()) {
            OutboxCursor cursor = OutboxCursor.open(reader);
            event(longWriter, "long-1");
            List<String> delivered = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                event(other, "short-" + i);
                Thread.sleep(20);
                delivered.addAll(names(cursor.poll()));
                assertThat(delivered).as("poll %d", i).endsWith("short-" + i).doesNotContain("long-1");
            }
            event(longWriter, "long-2");
            longWriter.commit();
            delivered.addAll(names(cursor.poll()));
            assertThat(delivered).hasSize(12).endsWith("long-1", "long-2");
            assertThat(cursor.poll()).isEmpty();
        }
    }

    /**
     * ADR 0005 test 5: many threads commit or roll back transactions with several events after random delays while
     * the cursor polls. Delivered equals committed (no gaps, no duplicates), per-thread order and per-row version
     * order are kept.
     */
    @RepeatedTest(3)
    void concurrentWritersAreDeliveredExactlyOnceInDependencyOrder() throws Exception {
        int threads = 12;
        int transactions = 40;
        Set<String> committed = ConcurrentHashMap.newKeySet();
        List<String> delivered = new ArrayList<>();
        AtomicBoolean writing = new AtomicBoolean(true);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try (Connection reader = connect()) {
            OutboxCursor cursor = OutboxCursor.open(reader);
            List<Future<?>> writers = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int thread = t;
                writers.add(pool.submit(() -> {
                    ThreadLocalRandom random = ThreadLocalRandom.current();
                    try (Connection c = begin()) {
                        for (int tx = 0; tx < transactions; tx++) {
                            List<String> mine = new ArrayList<>();
                            int events = 1 + random.nextInt(4);
                            try {
                                for (int e = 0; e < events; e++) {
                                    String name = thread + ":" + tx + ":" + e;
                                    if (random.nextInt(3) == 0) {
                                        change(c, 1 + random.nextInt(PROBE_ROWS), name);
                                    } else {
                                        event(c, name);
                                    }
                                    mine.add(name);
                                    if (random.nextInt(4) == 0) {
                                        Thread.sleep(random.nextInt(15));
                                    }
                                }
                            } catch (SQLException deadlock) {
                                // Two writers changed the same probe rows in opposite order: one is rolled back.
                                assertThat(deadlock.getSQLState()).isEqualTo("40P01");
                                c.rollback();
                                continue;
                            }
                            if (random.nextInt(5) == 0) {
                                c.rollback();
                            } else {
                                c.commit();
                                committed.addAll(mine);
                            }
                        }
                    }
                    return null;
                }));
            }
            Future<?> done = pool.submit(() -> {
                for (Future<?> w : writers) {
                    w.get();
                }
                writing.set(false);
                return null;
            });
            List<JsonNode> payloads = new ArrayList<>();
            while (writing.get()) {
                for (OutboxCursor.Row row : cursor.poll()) {
                    payloads.add(MAPPER.readTree(row.payload()));
                }
                Thread.sleep(ThreadLocalRandom.current().nextInt(3));
            }
            done.get();
            for (OutboxCursor.Row row : cursor.poll()) {
                payloads.add(MAPPER.readTree(row.payload()));
            }
            assertThat(cursor.poll()).isEmpty();
            payloads.forEach(p -> delivered.add(p.path("name").asText()));

            assertThat(delivered).doesNotHaveDuplicates();
            assertThat(new HashSet<>(delivered)).isEqualTo(committed);
            // Per thread: transaction and statement order.
            Map<String, int[]> lastPerThread = new HashMap<>();
            for (String name : delivered) {
                String[] parts = name.split(":");
                int[] pos = {Integer.parseInt(parts[1]), Integer.parseInt(parts[2])};
                int[] last = lastPerThread.put(parts[0], pos);
                if (last != null) {
                    assertThat(pos[0] > last[0] || (pos[0] == last[0] && pos[1] > last[1]))
                            .as("thread %s: %s after %d:%d", parts[0], name, last[0], last[1]).isTrue();
                }
            }
            // Per row: versions strictly increasing (rolled-back versions are reused, so they never appear).
            Map<Integer, Integer> lastVersion = new HashMap<>();
            for (JsonNode p : payloads) {
                if (p.has("row")) {
                    Integer previous = lastVersion.put(p.path("row").asInt(), p.path("version").asInt());
                    if (previous != null) {
                        assertThat(p.path("version").asInt()).as("row %s", p.path("row")).isGreaterThan(previous);
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------------------------------------ reader ----

    static EventsProperties properties(Duration cleanupInterval) {
        return properties(cleanupInterval, Duration.ofMillis(200));
    }

    static EventsProperties properties(Duration cleanupInterval, Duration idlePollInterval) {
        return new EventsProperties(true, Duration.ofSeconds(15), 100_000, 10, Duration.ofMillis(50),
                Duration.ofMillis(500), Duration.ofMillis(20), idlePollInterval, Duration.ofSeconds(30),
                cleanupInterval, 10_000, 10);
    }

    /** Index and sequential scans of event_outbox so far, by any session (statistics are flushed within 1 s). */
    static long outboxScans() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT coalesce(seq_scan, 0) + coalesce(idx_scan, 0) FROM pg_stat_user_tables "
                        + "WHERE relname = 'event_outbox'")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static final JdbcConnectionDetails DATABASE = new JdbcConnectionDetails() {
        @Override
        public String getUsername() {
            return POSTGRES.getUsername();
        }

        @Override
        public String getPassword() {
            return POSTGRES.getPassword();
        }

        @Override
        public String getJdbcUrl() {
            return POSTGRES.getJdbcUrl();
        }
    };

    /** A reader with its own hub and meter registry, started and awaited. */
    static final class TestReader implements AutoCloseable {
        final EventHub hub;
        final OutboxEventReader reader;
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();

        TestReader(EventsProperties properties) throws InterruptedException {
            this(properties, DATABASE);
        }

        TestReader(EventsProperties properties, JdbcConnectionDetails database) throws InterruptedException {
            hub = new EventHub(properties);
            hub.start();
            reader = new OutboxEventReader(database, hub, MAPPER, properties, registry);
            reader.start();
            awaitListening();
        }

        void awaitListening() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!reader.isListening() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(reader.isListening()).isTrue();
        }

        @Override
        public void close() {
            reader.stop();
            hub.stop();
        }
    }

    /** Collects a subscription's events. */
    static final class Received {
        final List<StreamEvent> events = new CopyOnWriteArrayList<>();
        private final Subscription subscription;

        Received(Subscription subscription) {
            this.subscription = subscription;
        }

        StreamEvent await(Duration timeout, Predicate<StreamEvent> match) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            for (StreamEvent e : events) {
                if (match.test(e)) {
                    return e;
                }
            }
            while (System.nanoTime() < deadline) {
                StreamEvent e = subscription.next(Math.max(1, deadline - System.nanoTime()));
                if (e != null) {
                    events.add(e);
                    if (match.test(e)) {
                        return e;
                    }
                }
            }
            throw new AssertionError("no matching event within " + timeout + "; received " + events);
        }

        void drainFor(Duration time) throws InterruptedException {
            long deadline = System.nanoTime() + time.toNanos();
            while (System.nanoTime() < deadline) {
                StreamEvent e = subscription.next(Math.max(1, deadline - System.nanoTime()));
                if (e != null) {
                    events.add(e);
                }
            }
        }

        List<String> names() {
            return events.stream().filter(e -> e.name().equals("probe")).map(e -> {
                try {
                    return MAPPER.readTree(e.data()).path("name").asText();
                } catch (Exception ex) {
                    throw new AssertionError(ex);
                }
            }).toList();
        }

        long resyncs() {
            return events.stream().filter(e -> e.name().equals("stream.resync")).count();
        }
    }

    static Predicate<StreamEvent> named(String name) {
        return e -> e.name().equals("probe") && e.data().contains("\"name\":\"" + name + "\"");
    }

    /** ADR 0005 test 6: the reader's connection is killed; streams get stream.resync and events flow again. */
    @Test
    void readerReconnectsAndTellsStreamsToResync() throws Exception {
        try (TestReader r = new TestReader(properties(Duration.ofSeconds(10)));
                Connection c = connect()) {
            Received received = new Received(r.hub.subscribe(null));
            event(c, "before");
            received.await(Duration.ofSeconds(5), named("before"));

            try (Statement s = c.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity "
                        + "WHERE application_name = 'flowyard-events'");
            }
            received.await(Duration.ofSeconds(10), e -> e.name().equals("stream.resync"));
            r.awaitListening();
            event(c, "after");
            received.await(Duration.ofSeconds(5), named("after"));
            assertThat(received.names()).containsExactly("before", "after");
            assertThat(received.resyncs()).isEqualTo(1);
            assertThat(r.registry.counter("flowyard.events.resync").count()).isEqualTo(1.0);
        }
    }

    /**
     * ADR 0005 test 6, at startup: a stream opened before the reader's first connection misses what completed until
     * then, as after a reconnect, so it gets stream.resync too. Deterministic: the reader starts after the event.
     */
    @Test
    void streamOpenBeforeTheFirstConnectionIsToldToResync() throws Exception {
        EventsProperties properties = properties(Duration.ofSeconds(10));
        EventHub hub = new EventHub(properties);
        hub.start();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        OutboxEventReader reader = new OutboxEventReader(DATABASE, hub, MAPPER, properties, registry);
        try (Connection c = connect()) {
            Received received = new Received(hub.subscribe(null));
            event(c, "missed");
            reader.start();
            received.await(Duration.ofSeconds(10), e -> e.name().equals("stream.resync"));
            event(c, "after");
            received.await(Duration.ofSeconds(5), named("after"));
            assertThat(received.names()).containsExactly("after");
            assertThat(received.resyncs()).isEqualTo(1);
            assertThat(registry.counter("flowyard.events.resync").count()).isEqualTo(1.0);
        } finally {
            reader.stop();
            hub.stop();
        }
    }

    /** ADR 0005 test 7: a reader that cannot poll for longer than half the cleanup interval says so. */
    @Test
    void stalledReaderTellsStreamsToResync() throws Exception {
        // Cleanup interval 2 s: a gap of more than 1 s between two polls is a stall.
        try (TestReader r = new TestReader(properties(Duration.ofSeconds(2))); Connection locker = begin()) {
            Received received = new Received(r.hub.subscribe(null));
            Thread.sleep(200);
            try (Statement s = locker.createStatement()) {
                s.execute("LOCK TABLE event_outbox IN ACCESS EXCLUSIVE MODE");
            }
            event(locker, "during-stall");
            Thread.sleep(1_500);
            locker.commit();
            received.await(Duration.ofSeconds(5), e -> e.name().equals("stream.resync"));
            assertThat(received.names()).containsExactly("during-stall");
            // The batch first, then the resync.
            assertThat(received.events.getLast().name()).isEqualTo("stream.resync");
            assertThat(r.reader.isListening()).isTrue();
        }
    }

    /**
     * ADR 0005 test 9, first half: rows that completed more than one idle snapshot interval before a stream opened
     * are skipped; the stream gets the next event within the short interval.
     */
    @Test
    void idleReaderSkipsOlderRowsAndWakesForANewStream() throws Exception {
        try (TestReader r = new TestReader(properties(Duration.ofSeconds(10))); Connection c = connect()) {
            event(c, "unseen");
            // Longer than the idle interval (200 ms here): the snapshot moved past the row.
            Thread.sleep(600);
            Received received = new Received(r.hub.subscribe(null));
            Thread.sleep(100);
            long start = System.nanoTime();
            event(c, "seen");
            received.await(Duration.ofSeconds(2), named("seen"));
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(millis).isLessThan(250);
            received.drainFor(Duration.ofMillis(200));
            assertThat(received.names()).containsExactly("seen");
            assertThat(r.registry.timer("flowyard.events.poll").count()).isPositive();
        }
    }

    /**
     * ADR 0005 test 9, second half: a stream opened while the reader is idle may receive what completed since the
     * reader's last idle snapshot (at most one idle interval of history), as one contiguous stretch in order,
     * followed by everything after it; never a gap. Deterministic: the idle interval is 4.9 s and all of this
     * happens within it, so the reader does not move its snapshot in between.
     */
    @Test
    void streamOpenedWhileIdleGetsAContiguousTailWithoutAGap() throws Exception {
        try (TestReader r = new TestReader(properties(Duration.ofSeconds(10), Duration.ofMillis(4_900)));
                Connection c = connect()) {
            event(c, "before-1");
            event(c, "before-2");
            Thread.sleep(100);
            Received received = new Received(r.hub.subscribe(null));
            event(c, "after");
            received.await(Duration.ofSeconds(2), named("after"));
            received.drainFor(Duration.ofMillis(200));
            assertThat(received.names()).containsExactly("before-1", "before-2", "after");
        }
    }

    /**
     * ADR 0005 test 9, the edge of idle mode: a stream opens and its client loads its state after the reader saw no
     * subscriber, but before the reader's idle snapshot is taken. What completes in between is in neither the loaded
     * state nor, if the reader adopts that snapshot, any later poll. Deterministic: the driver below runs the whole
     * interleaving right before it hands the idle snapshot query to PostgreSQL.
     */
    @Test
    void streamOpenedDuringAnIdleSnapshotMissesNothing() throws Exception {
        AtomicReference<Received> opened = new AtomicReference<>();
        AtomicReference<Long> loaded = new AtomicReference<>();
        try (SnapshotGate gate = new SnapshotGate();
                TestReader r = new TestReader(properties(Duration.ofSeconds(10)), gate); Connection c = connect()) {
            gate.beforeNextSnapshot(() -> {
                assertThat(r.hub.subscriberCount()).isZero();
                opened.set(new Received(r.hub.subscribe(null)));
                loaded.set(outboxCount("after-load"));
                event(c, "after-load");
                return null;
            });
            Received received = opened.get();
            assertThat(loaded.get()).as("the client loaded its state before the change").isZero();
            event(c, "later");
            received.await(Duration.ofSeconds(2), named("later"));
            assertThat(received.names()).containsSubsequence("after-load", "later");
            assertThat(received.names()).doesNotHaveDuplicates();
            assertThat(received.resyncs()).isZero();
        }
    }

    /** Opens the reader's connection and can run a step right before its next snapshot-only query. */
    static final class SnapshotGate implements JdbcConnectionDetails, Driver, AutoCloseable {
        private static final String PREFIX = "gated:";
        private final AtomicReference<FutureTask<Void>> step = new AtomicReference<>();

        SnapshotGate() throws SQLException {
            DriverManager.registerDriver(this);
        }

        /** Returns once the step has run, on the reader's thread. */
        void beforeNextSnapshot(Callable<Void> action) throws Exception {
            FutureTask<Void> task = new FutureTask<>(action);
            step.set(task);
            task.get(10, TimeUnit.SECONDS);
        }

        @Override
        public String getUsername() {
            return POSTGRES.getUsername();
        }

        @Override
        public String getPassword() {
            return POSTGRES.getPassword();
        }

        @Override
        public String getJdbcUrl() {
            return PREFIX + POSTGRES.getJdbcUrl();
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) {
                return null;
            }
            Connection target = DriverManager.getConnection(url.substring(PREFIX.length()), info);
            return intercept(Connection.class, (method, args) -> {
                Object result = method.invoke(target, args);
                return method.getName().equals("createStatement") ? gated((Statement) result) : result;
            });
        }

        private Statement gated(Statement target) {
            return intercept(Statement.class, (method, args) -> {
                if (method.getName().equals("executeQuery") && OutboxCursor.SNAPSHOT.equals(args[0])) {
                    FutureTask<Void> task = step.getAndSet(null);
                    if (task != null) {
                        task.run();
                    }
                }
                return method.invoke(target, args);
            });
        }

        private interface Call {
            Object invoke(Method method, Object[] args) throws ReflectiveOperationException;
        }

        private static <T> T intercept(Class<T> type, Call call) {
            return type.cast(Proxy.newProxyInstance(SnapshotGate.class.getClassLoader(), new Class<?>[] {type},
                    (proxy, method, args) -> {
                        try {
                            return call.invoke(method, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    }));
        }

        @Override
        public boolean acceptsURL(String url) {
            return url.startsWith(PREFIX);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public void close() throws SQLException {
            DriverManager.deregisterDriver(this);
        }
    }

    /** Idle mode reads no outbox row and dispatches nothing: only the snapshot moves. */
    @Test
    void idleReaderNeverReadsOrDispatchesRows() throws Exception {
        try (TestReader r = new TestReader(properties(Duration.ofSeconds(10))); Connection c = connect()) {
            // Statistics of earlier sessions (setup, other tests) are flushed within a second.
            Thread.sleep(1_500);
            long scansBefore = outboxScans();
            for (int i = 0; i < 10; i++) {
                event(c, "idle-" + i);
                Thread.sleep(100);
            }
            // Several idle snapshots (every 200 ms) passed, and the reader's statistics were flushed.
            Thread.sleep(1_500);
            assertThat(outboxScans()).as("scans of event_outbox while idle").isEqualTo(scansBefore);
            assertThat(r.hub.publishedCount()).as("events dispatched while idle").isZero();
            assertThat(r.registry.timer("flowyard.events.poll").count()).isZero();
            assertThat(r.registry.summary("flowyard.events.batch.size").count()).isZero();

            // The same probe sees the reader's scans once a stream is open.
            Received received = new Received(r.hub.subscribe(null));
            event(c, "active");
            received.await(Duration.ofSeconds(2), named("active"));
            Thread.sleep(1_500);
            assertThat(outboxScans()).isGreaterThan(scansBefore);
        }
    }

    /** ADR 0005 test 10: two readers on one database both deliver every event, keeping per-row order. */
    @Test
    void twoReadersBothDeliverEveryEventInRowOrder() throws Exception {
        try (TestReader first = new TestReader(properties(Duration.ofSeconds(10)));
                TestReader second = new TestReader(properties(Duration.ofSeconds(10)))) {
            Received one = new Received(first.hub.subscribe(null));
            Received two = new Received(second.hub.subscribe(null));
            Set<String> committed = ConcurrentHashMap.newKeySet();
            ExecutorService pool = Executors.newFixedThreadPool(6);
            try {
                List<Future<?>> writers = new ArrayList<>();
                for (int t = 0; t < 6; t++) {
                    int thread = t;
                    writers.add(pool.submit(() -> {
                        ThreadLocalRandom random = ThreadLocalRandom.current();
                        try (Connection c = begin()) {
                            for (int tx = 0; tx < 30; tx++) {
                                String name = thread + ":" + tx;
                                change(c, 1 + random.nextInt(PROBE_ROWS), name);
                                Thread.sleep(random.nextInt(5));
                                c.commit();
                                committed.add(name);
                            }
                        }
                        return null;
                    }));
                }
                for (Future<?> w : writers) {
                    w.get();
                }
            } finally {
                pool.shutdownNow();
            }
            try (Connection c = connect()) {
                event(c, "end");
            }
            for (Received received : List.of(one, two)) {
                received.await(Duration.ofSeconds(10), named("end"));
                List<String> names = new ArrayList<>(received.names());
                names.remove("end");
                assertThat(names).doesNotHaveDuplicates();
                assertThat(new HashSet<>(names)).isEqualTo(committed);
                Map<Integer, Integer> lastVersion = new HashMap<>();
                for (StreamEvent e : received.events) {
                    JsonNode data = MAPPER.readTree(e.data());
                    if (data.has("row")) {
                        Integer previous = lastVersion.put(data.path("row").asInt(), data.path("version").asInt());
                        if (previous != null) {
                            assertThat(data.path("version").asInt()).isGreaterThan(previous);
                        }
                    }
                }
                assertThat(received.resyncs()).isZero();
            }
        }
    }

    // ----------------------------------------------------------------------------------------------- cleaner ----

    static OutboxCleaner cleaner(Duration retention, int batch, int maxBatches) {
        EventsProperties properties = new EventsProperties(true, Duration.ofSeconds(15), 1024, 10,
                Duration.ofMillis(50), Duration.ofMillis(500), Duration.ofMillis(20), Duration.ofMillis(200),
                retention, Duration.ofSeconds(2), batch, maxBatches);
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword()));
        return new OutboxCleaner(jdbc, properties, new SimpleMeterRegistry());
    }

    /**
     * ADR 0005 test 8: rows older than the retention and completed in the cleaner's previous snapshot are deleted;
     * a row older than the retention whose transaction was still open at that snapshot survives the pass and is
     * delivered.
     */
    @Test
    void retentionNeverDeletesARowTheReaderCannotHaveSeen() throws Exception {
        OutboxCleaner cleaner = cleaner(Duration.ofSeconds(1), 10_000, 10);
        try (Connection reader = connect(); Connection c = connect(); Connection late = begin()) {
            OutboxCursor cursor = OutboxCursor.open(reader);
            event(c, "old");
            event(late, "late");
            assertThat(names(cursor.poll())).containsExactly("old");
            Thread.sleep(1_200);

            assertThat(cleaner.pass()).as("first pass only takes its snapshot").isZero();
            late.commit();
            assertThat(cleaner.pass()).as("deletes 'old' only").isEqualTo(1);
            assertThat(outboxCount("old")).isZero();
            assertThat(outboxCount("late")).isOne();
            assertThat(names(cursor.poll())).containsExactly("late");

            assertThat(cleaner.pass()).as("'late' was completed in the previous snapshot").isEqualTo(1);
            assertThat(outboxCount("late")).isZero();
        }
    }

    /** ADR 0005 test 8: rows younger than the retention stay, whatever their snapshot. */
    @Test
    void retentionKeepsYoungRows() throws Exception {
        OutboxCleaner cleaner = cleaner(Duration.ofSeconds(30), 10_000, 10);
        try (Connection c = connect()) {
            event(c, "young");
            cleaner.pass();
            cleaner.pass();
            assertThat(outboxCount("young")).isOne();
        }
    }

    /** ADR 0005 test 8: two cleaners deleting concurrently neither block each other nor deadlock. */
    @Test
    void concurrentCleanersDeleteEverythingOnceWithoutBlocking() throws Exception {
        int rows = 30_000;
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO event_outbox (payload) SELECT '{\"type\":\"probe\",\"name\":\"bulk\"}' "
                    + "FROM generate_series(1, " + rows + ")");
        }
        OutboxCleaner one = cleaner(Duration.ZERO, 500, 1_000);
        OutboxCleaner two = cleaner(Duration.ZERO, 500, 1_000);
        one.pass();
        two.pass();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Long> a = pool.submit(one::pass);
            Future<Long> b = pool.submit(two::pass);
            long deleted = a.get(60, TimeUnit.SECONDS) + b.get(60, TimeUnit.SECONDS);
            assertThat(deleted).isEqualTo(rows);
        } finally {
            pool.shutdownNow();
        }
        assertThat(outboxCount("bulk")).isZero();
    }

    /** A pass deletes at most batch x max-batches rows; the following passes finish a larger backlog. */
    @Test
    void onePassDeletesAtMostMaxBatchesOfRows() throws Exception {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute("INSERT INTO event_outbox (payload) SELECT '{\"type\":\"probe\",\"name\":\"backlog\"}' "
                    + "FROM generate_series(1, 2500)");
        }
        OutboxCleaner cleaner = cleaner(Duration.ZERO, 500, 2);
        assertThat(cleaner.pass()).isZero();
        assertThat(cleaner.pass()).isEqualTo(1_000);
        assertThat(cleaner.pass()).isEqualTo(1_000);
        assertThat(cleaner.pass()).isEqualTo(500);
        assertThat(outboxCount("backlog")).isZero();
    }

    /**
     * The cleaner runs on its own thread, so a pass held up by a large backlog cannot delay the scheduler that runs
     * the lease reaper and the sweep: while a pass is blocked, other scheduled work goes on.
     */
    @Test
    void cleanerRunsOnItsOwnThread() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> passThread = new AtomicReference<>();
        EventsProperties properties = new EventsProperties(true, Duration.ofSeconds(15), 1024, 10,
                Duration.ofMillis(50), Duration.ofMillis(500), Duration.ofMillis(20), Duration.ofMillis(200),
                Duration.ofSeconds(30), Duration.ofSeconds(2), 10_000, 10);
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword()));
        OutboxCleaner blocking = new OutboxCleaner(jdbc, properties, new SimpleMeterRegistry()) {
            @Override
            long pass() {
                passThread.set(Thread.currentThread().getName());
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return 0;
            }
        };
        ThreadPoolTaskScheduler shared = new ThreadPoolTaskScheduler();
        shared.setPoolSize(1);
        shared.initialize();
        try {
            blocking.start();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(passThread.get()).isEqualTo(OutboxCleaner.THREAD_NAME);
            CountDownLatch reaperTick = new CountDownLatch(1);
            shared.schedule(reaperTick::countDown, java.time.Instant.now());
            assertThat(reaperTick.await(2, TimeUnit.SECONDS)).as("shared scheduler tick while a pass is blocked")
                    .isTrue();
        } finally {
            release.countDown();
            blocking.stop();
            shared.shutdown();
        }
        assertThat(blocking.isRunning()).isFalse();
    }

    /** Startup fails on poll intervals that would let the cleaner overtake a healthy reader. */
    @Test
    void invalidIntervalsAreRejected() {
        assertThatIllegalArgumentException().isThrownBy(() -> new EventsProperties(
                true, Duration.ofSeconds(15), 1024, 10, Duration.ofMillis(50), Duration.ofMillis(500),
                Duration.ofSeconds(1), Duration.ofMillis(200), Duration.ofSeconds(30), Duration.ofSeconds(2), 1, 10));
        assertThatIllegalArgumentException().isThrownBy(() -> new EventsProperties(
                true, Duration.ofSeconds(15), 1024, 10, Duration.ofMillis(50), Duration.ofMillis(500),
                Duration.ofMillis(20), Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(10), 1, 10));
        assertThatIllegalArgumentException().isThrownBy(() -> new EventsProperties(
                true, Duration.ofSeconds(15), 1024, 10, Duration.ofMillis(50), Duration.ofMillis(500),
                Duration.ofMillis(20), Duration.ofMillis(200), Duration.ofSeconds(30), Duration.ofSeconds(1), 1, 10));
    }
}
