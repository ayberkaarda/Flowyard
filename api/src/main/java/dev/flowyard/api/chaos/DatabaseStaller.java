package dev.flowyard.api.chaos;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.stereotype.Component;

/**
 * The database stall: on its own connection outside the pool, terminates the workers' backends, then holds an
 * {@code ACCESS EXCLUSIVE} lock on {@code task_instance} for N seconds inside a transaction that is rolled back.
 * Every bound is enforced by the database as well: {@code pg_sleep} ends the hold, {@code statement_timeout} caps
 * each statement, and an API that dies mid-stall closes the connection, which releases the lock. At most one stall
 * runs at a time.
 */
@Component
class DatabaseStaller {

    static final String TARGET = "task_instance";
    /** Application name prefix of worker connections (worker application.yml). */
    static final String WORKER_APPLICATION_PREFIX = "flowyard-worker";

    private static final Logger log = LoggerFactory.getLogger(DatabaseStaller.class);
    private static final String LOCK_TIMEOUT = "5s";

    private final JdbcConnectionDetails database;
    private final AtomicBoolean busy = new AtomicBoolean();

    DatabaseStaller(JdbcConnectionDetails database) {
        this.database = database;
    }

    /** Claims the single stall slot; false while another stall has not finished. */
    boolean tryBegin() {
        return busy.compareAndSet(false, true);
    }

    /** Gives the slot back without stalling (the action was refused after {@link #tryBegin()}). */
    void abandon() {
        busy.set(false);
    }

    boolean inProgress() {
        return busy.get();
    }

    /** Runs the stall on a background thread and frees the slot when it ends. Call after {@link #tryBegin()}. */
    void start(int seconds) {
        Thread.ofVirtual().name("chaos-database-stall").start(() -> {
            try {
                stall(seconds);
            } catch (SQLException | RuntimeException e) {
                log.warn("Chaos: database stall ended early: {}", e.getMessage());
            } finally {
                busy.set(false);
            }
        });
    }

    private void stall(int seconds) throws SQLException {
        Properties props = new Properties();
        if (database.getUsername() != null) {
            props.setProperty("user", database.getUsername());
        }
        if (database.getPassword() != null) {
            props.setProperty("password", database.getPassword());
        }
        props.setProperty("ApplicationName", "flowyard-chaos");
        props.setProperty("connectTimeout", "5");
        props.setProperty("socketTimeout", Integer.toString(seconds + 30));
        try (Connection c = DriverManager.getConnection(database.getJdbcUrl(), props)) {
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
