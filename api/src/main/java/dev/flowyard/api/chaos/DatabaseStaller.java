package dev.flowyard.api.chaos;

import dev.flowyard.api.leader.AdvisoryLocks;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The database stall: on its own connection outside the pool, terminates the workers' backends, then holds an
 * {@code ACCESS EXCLUSIVE} lock on {@code task_instance} for N seconds inside a transaction that is rolled back.
 * Every bound is enforced by the database as well: {@code pg_sleep} ends the hold, {@code statement_timeout} caps
 * each statement, and an API that dies mid-stall closes the connection, which releases the lock.
 *
 * <p>At most one stall runs at a time across every API replica (ADR 0007): the stall's connection holds the session
 * advisory lock {@code (CLASS, CHAOS_STALL)} from before the action is accepted until the stall ends, and
 * {@link #inProgress()} asks {@code pg_locks} whether any session holds it, so every replica reports the same and the
 * database clears it when the stalling replica dies. The stall never touches the election connections (it terminates
 * {@code flowyard-worker*} backends only) and the leader's probe does not read {@code task_instance}, so a stall does
 * not cost the leadership.
 */
@Component
class DatabaseStaller {

    static final String TARGET = "task_instance";
    /** Application name prefix of worker connections (worker application.yml). */
    static final String WORKER_APPLICATION_PREFIX = "flowyard-worker";

    private static final Logger log = LoggerFactory.getLogger(DatabaseStaller.class);
    private static final String LOCK_TIMEOUT = "5s";

    static final String TRY_SLOT = "SELECT pg_try_advisory_lock(" + AdvisoryLocks.CLASS + ", "
            + AdvisoryLocks.CHAOS_STALL + ")";
    static final String SLOT_HELD = "SELECT EXISTS (SELECT 1 FROM pg_locks l WHERE "
            + AdvisoryLocks.heldInThisDatabase(AdvisoryLocks.CHAOS_STALL) + ")";

    /** The stall slot: the open stall connection that holds the slot lock. Closing it frees the slot. */
    static final class Slot implements AutoCloseable {
        private final Connection connection;

        private Slot(Connection connection) {
            this.connection = connection;
        }

        @Override
        public void close() {
            try {
                connection.close();
            } catch (SQLException e) {
                // the session ends anyway
            }
        }
    }

    private final JdbcConnectionDetails database;
    private final JdbcClient jdbc;

    DatabaseStaller(JdbcConnectionDetails database, JdbcClient jdbc) {
        this.database = database;
        this.jdbc = jdbc;
    }

    /**
     * Opens the stall connection and takes the cluster-wide stall slot on it; {@code null} while another stall (of
     * any replica) has not finished.
     */
    Slot tryBegin() {
        Connection c = null;
        try {
            c = connect();
            boolean granted;
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(TRY_SLOT)) {
                rs.next();
                granted = rs.getBoolean(1);
            }
            if (!granted) {
                c.close();
                return null;
            }
            return new Slot(c);
        } catch (SQLException e) {
            if (c != null) {
                new Slot(c).close();
            }
            throw new IllegalStateException("could not open the stall connection: " + e.getMessage(), e);
        }
    }

    /** Whether any session holds the stall slot. */
    boolean inProgress() {
        return Boolean.TRUE.equals(jdbc.sql(SLOT_HELD).query(Boolean.class).single());
    }

    /** Runs the stall on a background thread, which closes the slot's connection when it ends. */
    void start(Slot slot, int seconds) {
        Thread.ofVirtual().name("chaos-database-stall").start(() -> {
            try (slot) {
                stall(slot.connection, seconds);
            } catch (SQLException | RuntimeException e) {
                log.warn("Chaos: database stall ended early: {}", e.getMessage());
            }
        });
    }

    private Connection connect() throws SQLException {
        Properties props = new Properties();
        if (database.getUsername() != null) {
            props.setProperty("user", database.getUsername());
        }
        if (database.getPassword() != null) {
            props.setProperty("password", database.getPassword());
        }
        props.setProperty("ApplicationName", "flowyard-chaos");
        props.setProperty("connectTimeout", "5");
        props.setProperty("socketTimeout", Integer.toString(ChaosProperties.MAX_STALL_SECONDS + 30));
        return DriverManager.getConnection(database.getJdbcUrl(), props);
    }

    private static void stall(Connection c, int seconds) throws SQLException {
        c.setAutoCommit(false);
        try {
            setLocal(c, "lock_timeout", LOCK_TIMEOUT);
            setLocal(c, "statement_timeout", (seconds + 10) + "s");
            int terminated = terminateWorkerBackends(c);
            long start = System.nanoTime();
            try (Statement s = c.createStatement()) {
                s.execute("LOCK TABLE task_instance IN ACCESS EXCLUSIVE MODE");
            }
            log.warn("Chaos: terminated {} worker connection(s); task_instance locked for {} s", terminated,
                    seconds);
            try (PreparedStatement sleep = c.prepareStatement("SELECT pg_sleep(?)")) {
                sleep.setInt(1, seconds);
                sleep.execute();
            }
            log.warn("Chaos: database stall over after {} ms", (System.nanoTime() - start) / 1_000_000);
        } finally {
            c.rollback();
        }
    }

    private static void setLocal(Connection c, String name, String value) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT set_config(?, ?, true)")) {
            s.setString(1, name);
            s.setString(2, value);
            s.execute();
        }
    }

    /**
     * Terminates every backend of this database whose application name starts with {@code flowyard-worker}. The
     * runtime role may only signal backends of its own role (API and workers share it); others are not touched.
     */
    private static int terminateWorkerBackends(Connection c) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                SELECT count(*) FILTER (WHERE pg_terminate_backend(pid))
                FROM pg_stat_activity
                WHERE datname = current_database() AND pid <> pg_backend_pid() AND usename = current_user
                  AND starts_with(application_name, ?)""")) {
            s.setString(1, WORKER_APPLICATION_PREFIX);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }
}
