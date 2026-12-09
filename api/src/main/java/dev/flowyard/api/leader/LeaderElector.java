package dev.flowyard.api.leader;

import dev.flowyard.api.leader.LeaderListener.LossReason;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.context.ApplicationListener;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.ContextClosedEvent;

/**
 * Leader election of the control plane (ADR 0007). One connection per replica, outside the pool, competes for the
 * session advisory lock {@code (AdvisoryLocks.CLASS, AdvisoryLocks.LEADER)}; the holder is the leader.
 *
 * <ul>
 *   <li>Taking the lock starts a term: {@code control_plane_leader.epoch} is incremented on this connection (its
 *       trigger writes {@code leader.changed} into the outbox).</li>
 *   <li>The leader probes every {@code probe-interval}: it reads the epoch, which proves the session (a session lock
 *       is only lost with its session, and the driver never reconnects behind the application's back) and that no
 *       one else started a term ({@link LossReason#DEPOSED} otherwise).</li>
 *   <li>The connection sets {@code idle_session_timeout}: a leader that stops probing (frozen, partitioned, host
 *       lost) is disconnected by the server, which releases the lock. The leader itself stops acting
 *       {@code demote-after} after the send time of its last successful probe ({@link Term#isCurrent()}), so it
 *       stands down before the lock can go to someone else.</li>
 * </ul>
 *
 * Listeners run on the elector thread ({@value #THREAD_NAME}) and only schedule or cancel. The elector connection
 * runs no execution SQL, so nothing here takes part in the lock order of ADR 0004. On shutdown the term ends and the
 * connection closes first, when the context starts closing, before event streams end and requests drain, so a
 * standby takes over while this replica still answers.
 */
public class LeaderElector implements Leadership, SmartLifecycle, ApplicationListener<ContextClosedEvent> {

    static final String THREAD_NAME = "leader-elector";
    /** Application name prefix of election connections; the rest is the instance id. */
    public static final String APPLICATION_PREFIX = "flowyard-control/";

    private static final Logger log = LoggerFactory.getLogger(LeaderElector.class);
    private static final long MIN_BACKOFF_MILLIS = 200;
    private static final long MAX_BACKOFF_MILLIS = 2_000;
    /** SQLSTATE of an unknown configuration parameter: the server predates idle_session_timeout (PostgreSQL 14). */
    private static final String UNDEFINED_OBJECT = "42704";

    static final String TRY_LOCK = "SELECT pg_try_advisory_lock(" + AdvisoryLocks.CLASS + ", "
            + AdvisoryLocks.LEADER + ")";
    static final String START_TERM = """
            UPDATE control_plane_leader SET epoch = epoch + 1, instance_id = ?, acquired_at = clock_timestamp()
            WHERE id = 1 RETURNING epoch, acquired_at""";
    static final String PROBE = "SELECT epoch FROM control_plane_leader WHERE id = 1";

    private final JdbcConnectionDetails database;
    private final LeaderProperties properties;
    private final String instanceId;
    private final List<LeaderListener> listeners;
    private final LongSupplier clock;
    private final Object lock = new Object();
    private final Map<LossReason, Counter> losses = new EnumMap<>(LossReason.class);
    private final Counter acquisitions;

    private volatile boolean running;
    private volatile boolean probesSuspended;
    private volatile Thread thread;
    private volatile Connection connection;
    private volatile Term term;
    private volatile RuntimeException fatal;
    private volatile CountDownLatch firstAttempt = new CountDownLatch(1);

    public LeaderElector(JdbcConnectionDetails database, LeaderProperties properties, String instanceId,
            List<LeaderListener> listeners, MeterRegistry registry) {
        this(database, properties, instanceId, listeners, registry, System::nanoTime);
    }

    LeaderElector(JdbcConnectionDetails database, LeaderProperties properties, String instanceId,
            List<LeaderListener> listeners, MeterRegistry registry, LongSupplier clock) {
        this.database = database;
        this.properties = properties;
        this.instanceId = new InstanceId(instanceId).value();
        this.listeners = List.copyOf(listeners);
        this.clock = clock;
        Gauge.builder("flowyard.leader", this, elector -> elector.isLeader() ? 1 : 0)
                .description("1 while this replica's leadership term is current, else 0")
                .tag("instance_id", this.instanceId)
                .register(registry);
        Gauge.builder("flowyard.leader.epoch", this, elector -> {
                    Term current = elector.currentTerm();
                    return current == null ? 0 : current.epoch();
                })
                .description("Epoch of this replica's current leadership term, 0 on a standby")
                .register(registry);
        this.acquisitions = Counter.builder("flowyard.leader.acquisitions")
                .description("Leadership terms this replica started")
                .register(registry);
        for (LossReason reason : LossReason.values()) {
            losses.put(reason, Counter.builder("flowyard.leader.losses")
                    .description("Leadership terms this replica lost, by reason")
                    .tag("reason", reason.label())
                    .register(registry));
        }
    }

    @Override
    public Term term() {
        return term;
    }

    @Override
    public String instanceId() {
        return instanceId;
    }

    public LeaderProperties properties() {
        return properties;
    }

    /**
     * Starts the election thread and waits (bounded) for its first attempt, so a single replica leads by the time
     * the context is up. Fails when the server cannot end silent sessions (PostgreSQL before 14).
     */
    @Override
    public void start() {
        synchronized (lock) {
            if (running) {
                return;
            }
            running = true;
            fatal = null;
            firstAttempt = new CountDownLatch(1);
            thread = Thread.ofPlatform().name(THREAD_NAME).daemon().start(this::loop);
        }
        try {
            firstAttempt.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        RuntimeException failure = fatal;
        if (failure != null) {
            stop();
            throw failure;
        }
    }

    /** Ends the term (listeners first), then closes the connection, which releases the lock at once. */
    @Override
    public void stop() {
        Thread t;
        synchronized (lock) {
            if (!running) {
                return;
            }
            running = false;
            endTerm(LossReason.SHUTDOWN);
            t = thread;
            thread = null;
        }
        closeQuietly(connection);
        if (t != null) {
            t.interrupt();
            try {
                t.join(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        log.info("Leader election stopped");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** The context is closing: give leadership up before anything else stops. */
    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
        stop();
    }

    /** Test hook: while suspended the elector sends nothing, like a frozen process. */
    void suspendProbes(boolean suspended) {
        probesSuspended = suspended;
    }

    private void loop() {
        long backoff = MIN_BACKOFF_MILLIS;
        while (running) {
            Connection c = null;
            try {
                c = connect();
                connection = c;
                backoff = MIN_BACKOFF_MILLIS;
                elect(c);
            } catch (Deposed e) {
                lose(LossReason.DEPOSED);
            } catch (SQLException | RuntimeException e) {
                if (isUnsupported(e)) {
                    fatal = new IllegalStateException("The leader election needs idle_session_timeout (PostgreSQL 14 "
                            + "or later; 16 is supported): " + e.getMessage(), e);
                    firstAttempt.countDown();
                    return;
                }
                lose(LossReason.CONNECTION);
                if (running) {
                    log.warn("Leader election connection failed ({}); reconnecting in {} ms", e.getMessage(), backoff);
                }
            } catch (InterruptedException e) {
                lose(LossReason.SHUTDOWN);
                return;
            } finally {
                connection = null;
                closeQuietly(c);
                firstAttempt.countDown();
            }
            if (!running) {
                return;
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                return;
            }
            backoff = Math.min(backoff * 2, MAX_BACKOFF_MILLIS);
        }
    }

    private void elect(Connection c) throws SQLException, InterruptedException {
        while (running) {
            if (probesSuspended) {
                Thread.sleep(20);
                continue;
            }
            long sent = clock.getAsLong();
            Term held = term;
            if (held == null) {
                tryAcquire(c, sent);
                firstAttempt.countDown();
                Thread.sleep(properties.acquireInterval().toMillis());
            } else {
                long epoch = probe(c);
                if (epoch != held.epoch()) {
                    throw new Deposed();
                }
                held.probed(sent);
                Thread.sleep(properties.probeInterval().toMillis());
            }
        }
    }

    private void tryAcquire(Connection c, long sent) throws SQLException {
        boolean locked;
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(TRY_LOCK)) {
            rs.next();
            locked = rs.getBoolean(1);
        }
        if (!locked) {
            return;
        }
        long epoch;
        Instant acquiredAt;
        try (PreparedStatement s = c.prepareStatement(START_TERM)) {
            s.setString(1, instanceId);
            try (ResultSet rs = s.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("control_plane_leader has no row (migration V12 missing?)");
                }
                epoch = rs.getLong(1);
                Timestamp at = rs.getTimestamp(2);
                acquiredAt = at == null ? null : at.toInstant();
            }
        }
        synchronized (lock) {
            if (!running) {
                // Stopping: the connection is closed right after, which releases the lock.
                return;
            }
            Term started = new Term(epoch, instanceId, acquiredAt, properties.demoteAfter(), clock, sent);
            term = started;
            acquisitions.increment();
            log.info("Leadership acquired: epoch {} (instance {})", epoch, instanceId);
            for (LeaderListener listener : listeners) {
                try {
                    listener.onAcquired(started);
                } catch (RuntimeException e) {
                    log.error("Leader listener failed on acquisition", e);
                }
            }
        }
    }

    private static long probe(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(PROBE)) {
            if (!rs.next()) {
                throw new SQLException("control_plane_leader has no row");
            }
            return rs.getLong(1);
        }
    }

    private void lose(LossReason reason) {
        synchronized (lock) {
            endTerm(reason);
        }
    }

    /** Ends the held term, if any, and tells the listeners. Call with {@link #lock} held. */
    private void endTerm(LossReason reason) {
        Term ended = term;
        if (ended == null) {
            return;
        }
        term = null;
        ended.end();
        losses.get(reason).increment();
        log.warn("Leadership lost ({}): epoch {}", reason.label(), ended.epoch());
        for (LeaderListener listener : listeners) {
            try {
                listener.onLost(ended, reason);
            } catch (RuntimeException e) {
                log.error("Leader listener failed on loss", e);
            }
        }
    }

    private Connection connect() throws SQLException {
        Properties props = new Properties();
        if (database.getUsername() != null) {
            props.setProperty("user", database.getUsername());
        }
        if (database.getPassword() != null) {
            props.setProperty("password", database.getPassword());
        }
        props.setProperty("ApplicationName", APPLICATION_PREFIX + instanceId);
        props.setProperty("tcpKeepAlive", "true");
        props.setProperty("connectTimeout", "5");
        props.setProperty("socketTimeout", Integer.toString(properties.socketTimeoutSeconds()));
        Connection c = DriverManager.getConnection(database.getJdbcUrl(), props);
        try {
            c.setAutoCommit(true);
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            try (Statement s = c.createStatement()) {
                s.execute("SET idle_session_timeout = '" + properties.sessionTimeout().toMillis() + "ms'");
            }
            return c;
        } catch (SQLException | RuntimeException e) {
            closeQuietly(c);
            throw e;
        }
    }

    private static boolean isUnsupported(Throwable e) {
        return e instanceof SQLException sql && UNDEFINED_OBJECT.equals(sql.getSQLState());
    }

    private static void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.close();
            } catch (SQLException | RuntimeException ignored) {
                // closing anyway
            }
        }
    }

    /** The epoch row names a term this replica did not start. */
    private static final class Deposed extends RuntimeException {
        Deposed() {
            super("deposed", null, false, false);
        }
    }
}
