package dev.flowyard.api.workers;

import dev.flowyard.api.leader.LeaderTask;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The leader's loop {@value #LOOP} (ADR 0012, "Worker registry"): every minute it deletes the rows of
 * {@code worker_process} and {@code worker_session} that nobody reported for an hour, in batches. Registration deletes
 * old sessions too, but only those of its own credential. Rows locked by someone else wait for the next pass, so the
 * loop and a registration that deletes the same sessions cannot deadlock; two replicas at once are harmless.
 */
@Component
public class WorkerRegistryCleaner implements LeaderTask {

    public static final String LOOP = "worker-registry";
    static final int BATCH = 1_000;

    private static final Logger log = LoggerFactory.getLogger(WorkerRegistryCleaner.class);

    /** The hour begins when the process counts as lost, so a process that reports rarely keeps its row. */
    static final String DELETE_PROCESSES = """
            DELETE FROM worker_process WHERE incarnation = ANY (ARRAY(
                SELECT incarnation FROM worker_process
                WHERE last_seen + report_millis * interval '3 milliseconds' < now() - interval '1 hour'
                LIMIT :batch FOR UPDATE SKIP LOCKED))""";

    /** The same rule as registration: a replaced or ended session still answers task calls for an hour. */
    static final String DELETE_SESSIONS = """
            DELETE FROM worker_session WHERE session_id = ANY (ARRAY(
                SELECT session_id FROM worker_session WHERE last_seen < now() - interval '1 hour'
                LIMIT :batch FOR UPDATE SKIP LOCKED))""";

    private final JdbcClient jdbc;

    public WorkerRegistryCleaner(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String loopName() {
        return LOOP;
    }

    @Override
    public Duration interval() {
        return Duration.ofMinutes(1);
    }

    @Override
    public void pass(BooleanSupplier proceed) {
        int deleted = delete(DELETE_PROCESSES, proceed) + delete(DELETE_SESSIONS, proceed);
        if (deleted > 0) {
            log.debug("Deleted {} old rows of the worker registry", deleted);
        }
    }

    private int delete(String sql, BooleanSupplier proceed) {
        int deleted = 0;
        int n = BATCH;
        while (n == BATCH && proceed.getAsBoolean()) {
            n = jdbc.sql(sql).param("batch", BATCH).update();
            deleted += n;
        }
        return deleted;
    }
}
