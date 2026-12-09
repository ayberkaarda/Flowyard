package dev.flowyard.api.chaos;

import dev.flowyard.api.leader.AdvisoryLocks;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/** Chaos tables of migration V10. Every statement is static SQL with bound values. */
@Repository
class ChaosRepository {

    /** Lock wait allowed for the busy-slot count; a stalled task table must not hang the status read. */
    private static final String STATUS_LOCK_TIMEOUT = "500ms";
    /** lock_not_available (lock_timeout) and query_canceled (statement_timeout). */
    private static final Set<String> GAVE_UP_WAITING = Set.of("55P03", "57014");

    record LiveWorker(String workerId, UUID incarnation, OffsetDateTime lastSeen, Integer busySlots) {
    }

    record ChaosEvent(long id, String kind, String target, Integer seconds, OffsetDateTime ts) {
    }

    /** Another action was accepted less than {@code min-interval} ago, by any replica. */
    static final class GateClosedException extends RuntimeException {
        private final long retryAfterSeconds;

        GateClosedException(long retryAfterSeconds) {
            super(null, null, false, false);
            this.retryAfterSeconds = retryAfterSeconds;
        }

        long retryAfterSeconds() {
            return retryAfterSeconds;
        }
    }

    static final String GATE_LOCK = "SELECT pg_advisory_xact_lock(" + AdvisoryLocks.CLASS + ", "
            + AdvisoryLocks.CHAOS_GATE + ")";

    /** Seconds until the window of the newest accepted action closes, if it is still open. */
    static final String GATE_REMAINING = """
            SELECT extract(epoch FROM ts + :intervalMillis * interval '1 millisecond' - clock_timestamp())::float8
            FROM chaos_event
            WHERE ts > clock_timestamp() - :intervalMillis * interval '1 millisecond'
            ORDER BY ts DESC LIMIT 1""";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    ChaosRepository(JdbcClient jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /**
     * Workers whose chaos poller reported within {@code liveness}, with the number of tasks they hold a live lease
     * on. While the task table is locked (a stall) the count is {@code null} instead of waiting for the lock: the
     * worker list itself never touches {@code task_instance}.
     */
    List<LiveWorker> liveWorkers(Duration liveness) {
        try {
            return tx.execute(status -> {
                jdbc.sql("SELECT set_config('lock_timeout', :timeout, true)").param("timeout", STATUS_LOCK_TIMEOUT)
                        .query().singleValue();
                return jdbc.sql("""
                                SELECT w.worker_id, w.incarnation, w.last_seen,
                                       (SELECT count(*) FROM task_instance t
                                        WHERE t.state = 'RUNNING' AND t.worker_id = w.worker_id
                                          AND t.lease_until > now())::int AS busy_slots
                                FROM chaos_worker w
                                WHERE w.last_seen > now() - :liveMillis * interval '1 millisecond'
                                ORDER BY w.worker_id
                                LIMIT 100""")
                        .param("liveMillis", liveness.toMillis())
                        .query((rs, i) -> new LiveWorker(rs.getString("worker_id"),
                                rs.getObject("incarnation", UUID.class), rs.getObject("last_seen", OffsetDateTime.class),
                                rs.getInt("busy_slots")))
                        .list();
            });
        } catch (DataAccessException e) {
            if (!gaveUpWaiting(e)) {
                throw e;
            }
            return jdbc.sql("""
                            SELECT worker_id, incarnation, last_seen FROM chaos_worker
                            WHERE last_seen > now() - :liveMillis * interval '1 millisecond'
                            ORDER BY worker_id
                            LIMIT 100""")
                    .param("liveMillis", liveness.toMillis())
                    .query((rs, i) -> new LiveWorker(rs.getString("worker_id"),
                            rs.getObject("incarnation", UUID.class), rs.getObject("last_seen", OffsetDateTime.class),
                            null))
                    .list();
        }
    }

    /** Whether the database gave up waiting (lock or statement timeout), whatever Spring translated it to. */
    static boolean gaveUpWaiting(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null
                    && GAVE_UP_WAITING.contains(sql.getSQLState())) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /** The current incarnation of a worker id, if it reported within {@code liveness}. */
    Optional<UUID> liveIncarnation(String workerId, Duration liveness) {
        return jdbc.sql("""
                        SELECT incarnation FROM chaos_worker
                        WHERE worker_id = :workerId
                          AND last_seen > now() - :liveMillis * interval '1 millisecond'""")
                .param("workerId", workerId)
                .param("liveMillis", liveness.toMillis())
                .query(UUID.class)
                .optional();
    }

    List<ChaosEvent> recentEvents(int limit) {
        return jdbc.sql("SELECT id, kind, target, seconds, ts FROM chaos_event ORDER BY id DESC LIMIT :limit")
                .param("limit", limit)
                .query(ChaosRepository::event)
                .list();
    }

    /**
     * Queues a single-use halt command for one incarnation of a worker and records the event, in one transaction:
     * the {@code chaos.injected} event exists exactly when the command does. The incarnation's presence row is
     * removed in the same transaction (it is checked to be still current and live under the row lock), so a killed
     * process is no target any more, and its poller does not report it again while the command is pending. Returns
     * {@code null}, writing nothing, when that incarnation is no longer the live one. Expired commands, workers gone
     * for a day and events older than a week are removed on the way.
     */
    ChaosEvent queueKill(String workerId, UUID incarnation, Duration ttl, Duration liveness, Duration minInterval) {
        return tx.execute(status -> {
            housekeeping();
            int removed = jdbc.sql("""
                            DELETE FROM chaos_worker
                            WHERE worker_id = :workerId AND incarnation = :incarnation
                              AND last_seen > now() - :liveMillis * interval '1 millisecond'""")
                    .param("workerId", workerId)
                    .param("incarnation", incarnation)
                    .param("liveMillis", liveness.toMillis())
                    .update();
            if (removed == 0) {
                return null;
            }
            passGate(minInterval);
            jdbc.sql("""
                            INSERT INTO chaos_command (worker_id, incarnation, kind, expires_at)
                            VALUES (:workerId, :incarnation, 'halt', now() + :ttlMillis * interval '1 millisecond')
                            ON CONFLICT (worker_id) DO UPDATE
                            SET incarnation = EXCLUDED.incarnation, kind = EXCLUDED.kind,
                                created_at = EXCLUDED.created_at, expires_at = EXCLUDED.expires_at""")
                    .param("workerId", workerId)
                    .param("incarnation", incarnation)
                    .param("ttlMillis", ttl.toMillis())
                    .update();
            return insertEvent("worker.kill", workerId, null);
        });
    }

    /** Records a stall; its {@code chaos.injected} event commits with it, before the stall begins. */
    ChaosEvent recordStall(String target, int seconds, Duration minInterval) {
        return tx.execute(status -> {
            housekeeping();
            passGate(minInterval);
            return insertEvent("database.stall", target, seconds);
        });
    }

    /**
     * The cluster-wide rate limit (ADR 0007): under the transaction advisory lock {@code (CLASS, CHAOS_GATE)}, refuses
     * with {@link GateClosedException} when an action was accepted less than {@code minInterval} ago. The caller then
     * inserts its own event in the same transaction, so the lock covers check and insert; a refused or failed action
     * rolls back and does not move the window. Touches chaos tables only (no task or run row).
     */
    private void passGate(Duration minInterval) {
        jdbc.sql(GATE_LOCK).query().singleValue();
        if (minInterval.isZero()) {
            return;
        }
        jdbc.sql(GATE_REMAINING).param("intervalMillis", minInterval.toMillis()).query(Double.class).optional()
                .ifPresent(remaining -> {
                    throw new GateClosedException(Math.max(1, (long) Math.ceil(remaining)));
                });
    }

    private ChaosEvent insertEvent(String kind, String target, Integer seconds) {
        return jdbc.sql("""
                        INSERT INTO chaos_event (kind, target, seconds) VALUES (:kind, :target, :seconds)
                        RETURNING id, kind, target, seconds, ts""")
                .param("kind", kind)
                .param("target", target)
                .param("seconds", seconds, java.sql.Types.INTEGER)
                .query(ChaosRepository::event)
                .single();
    }

    private void housekeeping() {
        jdbc.sql("DELETE FROM chaos_command WHERE expires_at < now()").update();
        jdbc.sql("DELETE FROM chaos_worker WHERE last_seen < now() - interval '1 day'").update();
        jdbc.sql("DELETE FROM chaos_event WHERE ts < now() - interval '7 days'").update();
    }

    private static ChaosEvent event(java.sql.ResultSet rs, int row) throws SQLException {
        Integer seconds = rs.getObject("seconds", Integer.class);
        return new ChaosEvent(rs.getLong("id"), rs.getString("kind"), rs.getString("target"), seconds,
                rs.getObject("ts", OffsetDateTime.class));
    }
}
