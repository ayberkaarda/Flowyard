package dev.flowyard.worker.chaos;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Picks up chaos commands for this worker (docs/chaos.md). Runs only when chaos is enabled on the worker, on one
 * platform thread with its own database connection (outside the pool, so the pool's sizing for heartbeats is not
 * touched):
 *
 * <ul>
 *   <li>every {@code poll-interval} (500 ms) one statement on the {@code chaos_command} primary key deletes the
 *       command for this worker id, if any: a command is single-use whether it is carried out or not;</li>
 *   <li>a command for this process's {@link #incarnation()} that had not expired halts the process at once
 *       ({@link Halter}, {@code Runtime.halt(137)}): no shutdown hooks, no lease release, no graceful stop, like
 *       {@code kill -9}. A command for another incarnation (the process this one replaced after a restart, which
 *       keeps the worker id) is dropped;</li>
 *   <li>every {@code report-interval} (5 s) it records its worker id and incarnation in {@code chaos_worker}, which is
 *       how the API knows which workers are live and may be targeted. It does not while a kill for it is pending,
 *       so a killed process never re-appears as a target.</li>
 * </ul>
 *
 * A failing database (a stall, a restart) is only logged, at most once per minute, and the loop goes on.
 */
public final class ChaosCommandPoller {

    /** How a halt is carried out; the real one never returns. Tests substitute their own. */
    @FunctionalInterface
    public interface Halter {
        void halt(int status);
    }

    /** Opens the poller's own connection. */
    @FunctionalInterface
    public interface ConnectionFactory {
        Connection open() throws SQLException;
    }

    public static final int HALT_STATUS = 137;

    private static final Logger log = LoggerFactory.getLogger(ChaosCommandPoller.class);
    private static final long LOG_EVERY_NANOS = Duration.ofMinutes(1).toNanos();

    /**
     * Takes the command and, with a live one, the presence row of the incarnation it halts. The kill removed that row
     * already, but a report that overlapped it did not see the command yet and wrote the row again.
     */
    static final String TAKE_COMMAND = """
            WITH taken AS (
                DELETE FROM chaos_command WHERE worker_id = ?
                RETURNING worker_id, kind, incarnation, expires_at > now() AS live),
            gone AS (
                DELETE FROM chaos_worker w USING taken
                WHERE w.worker_id = taken.worker_id AND w.incarnation = taken.incarnation AND taken.live)
            SELECT kind, incarnation = ? AS mine, live FROM taken""";
    static final String REPORT = """
            INSERT INTO chaos_worker (worker_id, incarnation, last_seen)
            SELECT ?, ?, now()
            WHERE NOT EXISTS (SELECT 1 FROM chaos_command WHERE worker_id = ? AND incarnation = ?)
            ON CONFLICT (worker_id) DO UPDATE SET incarnation = EXCLUDED.incarnation, last_seen = EXCLUDED.last_seen""";

    private final String workerId;
    private final UUID incarnation = UUID.randomUUID();
    private final ConnectionFactory connections;
    private final Halter halter;
    private final Duration pollInterval;
    private final Duration reportInterval;

    private volatile boolean running;
    private volatile Thread thread;
    private Connection connection;
    private long lastReport;
    private boolean reported;
    private long lastErrorLog;
    private boolean errorLogged;

    public ChaosCommandPoller(String workerId, ConnectionFactory connections, Halter halter, Duration pollInterval,
            Duration reportInterval) {
        this.workerId = workerId;
        this.connections = connections;
        this.halter = halter;
        this.pollInterval = pollInterval;
        this.reportInterval = reportInterval;
    }

    /** Random id of this process, drawn once: a restart with the same worker id is a new incarnation. */
    public UUID incarnation() {
        return incarnation;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        thread = Thread.ofPlatform().name("chaos-command-poller").daemon().start(this::loop);
        log.warn("Chaos is enabled on worker {} (incarnation {}): it halts when the API sends it a kill command",
                workerId, incarnation);
    }

    public synchronized void stop() {
        running = false;
        Thread t = thread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        thread = null;
    }

    private void loop() {
        try {
            while (running) {
                pollOnce();
                try {
                    Thread.sleep(pollInterval);
                } catch (InterruptedException e) {
                    return;
                }
            }
        } finally {
            closeConnection();
        }
    }

    /**
     * One iteration: take the command for this worker id and halt on a live one for this incarnation; otherwise
     * report presence when due.
     */
    public void pollOnce() {
        try {
            Connection c = connection();
            boolean halt = false;
            try (PreparedStatement s = c.prepareStatement(TAKE_COMMAND)) {
                s.setString(1, workerId);
                s.setObject(2, incarnation);
                try (ResultSet rs = s.executeQuery()) {
                    while (rs.next()) {
                        boolean mine = rs.getBoolean("mine");
                        if ("halt".equals(rs.getString("kind")) && mine && rs.getBoolean("live")) {
                            halt = true;
                        } else {
                            log.info("Chaos: dropped a {} command ({})", rs.getString("kind"),
                                    mine ? "expired" : "meant for an earlier incarnation of this worker id");
                        }
                    }
                }
            }
            if (halt) {
                log.error("Chaos: halting worker {} (incarnation {}) now on operator request (exit {}, no cleanup, "
                        + "leases are left to expire)", workerId, incarnation, HALT_STATUS);
                halter.halt(HALT_STATUS);
                return;
            }
            long now = System.nanoTime();
            if (!reported || now - lastReport >= reportInterval.toNanos()) {
                try (PreparedStatement s = c.prepareStatement(REPORT)) {
                    s.setString(1, workerId);
                    s.setObject(2, incarnation);
                    s.setString(3, workerId);
                    s.setObject(4, incarnation);
                    s.executeUpdate();
                }
                reported = true;
                lastReport = now;
            }
        } catch (SQLException | RuntimeException e) {
            closeConnection();
            long now = System.nanoTime();
            if (!errorLogged || now - lastErrorLog >= LOG_EVERY_NANOS) {
                errorLogged = true;
                lastErrorLog = now;
                log.warn("Chaos command poll failed ({}); retrying", e.getMessage());
            }
        }
    }

    private Connection connection() throws SQLException {
        if (connection == null) {
            connection = connections.open();
            connection.setAutoCommit(true);
        }
        return connection;
    }

    private void closeConnection() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // The connection is replaced either way.
            }
            connection = null;
        }
    }
}
