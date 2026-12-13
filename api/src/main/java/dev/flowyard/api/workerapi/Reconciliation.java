package dev.flowyard.api.workerapi;

import dev.flowyard.api.workerapi.SessionService.Session;
import dev.flowyard.common.execution.AttemptFailures;
import dev.flowyard.common.execution.AttemptFailures.FailedAttempt;
import dev.flowyard.common.execution.FailureKind;
import dev.flowyard.worker.exec.ClaimedTask;
import dev.flowyard.worker.exec.OutcomeRecorder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The first half of a reconciling claim (ADR 0012, deviation 26): hands back the tasks leased to the session's worker
 * id that the worker says it does not run, because the reply of the claim was lost or an earlier process of the same
 * id died. The rule is the one of a {@code release}: the attempt is taken back, {@code release_count} goes up and the
 * task waits a growing delay; once it was released {@link OutcomeRecorder#MAX_UNRECORDED_RELEASES} times since its
 * last counted attempt, it is a failed attempt under the retry policy. So neither a worker that claims and hands back
 * in a loop nor a task that kills its worker every time can go on for ever.
 *
 * <p>All rows are locked by one statement in ascending id and changed by one statement per kind of outcome. Only a
 * last attempt is recorded in a transaction of its own, after the others: it takes the run lock before any task row.
 * Every write carries the lease token, so a completion, a heartbeat or the reaper that got there first wins.
 */
final class Reconciliation {

    /** The error of a counted hand-back, stored on the task and in the dead-letter queue. */
    static final String ERROR = "no outcome after " + (OutcomeRecorder.MAX_UNRECORDED_RELEASES + 1)
            + " claims: each time the worker reported that it does not run the task (it restarted, or the claim's "
            + "answer did not reach it)";

    private static final Logger log = LoggerFactory.getLogger(Reconciliation.class);
    private static final Duration LOG_WINDOW = Duration.ofMinutes(1);

    /**
     * The leases the worker does not list, locked. Only for the worker's current session: one that was replaced since
     * the call looked it up must not hand back what its successor claimed.
     */
    private static final String LOCK_UNHELD = """
            SELECT t.id, t.run_id, t.task_key, t.lease_token, t.attempt, t.max_attempts, t.release_count
            FROM task_instance t
            WHERE t.worker_id = :w AND t.state = 'RUNNING' AND NOT (t.id = ANY (CAST(:held AS uuid[])))
              AND EXISTS (SELECT 1 FROM worker_session s
                          WHERE s.session_id = :s AND s.ended_at IS NULL AND s.replaced_at IS NULL)
            ORDER BY t.id
            FOR NO KEY UPDATE OF t""";

    /** {@code RELEASE_UNRECORDED} for many tasks, each with its own delay. */
    private static final String RELEASE_UNHELD = """
            UPDATE task_instance t
            SET state = 'READY', available_at = now() + r.delay * interval '1 millisecond', lease_until = NULL,
                lease_token = NULL, worker_id = NULL, attempt = GREATEST(t.attempt - 1, 0),
                release_count = t.release_count + 1, updated_at = now()
            FROM unnest(CAST(:ids AS uuid[]), CAST(:tokens AS uuid[]), CAST(:delays AS bigint[]))
                AS r(id, token, delay)
            WHERE t.id = r.id AND t.lease_token = r.token AND t.state = 'RUNNING'""";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AttemptFailures failures;
    private final Consumer<ClaimedTask> lastAttempt;
    /** Per credential, so that a noisy one cannot hide the reports about another. */
    private final Map<String, Report> reports = new ConcurrentHashMap<>();

    /** @param lastAttempt records the failure of a task's last attempt, as for any other outcome of the worker API */
    Reconciliation(JdbcClient jdbc, TransactionTemplate tx, Consumer<ClaimedTask> lastAttempt) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.failures = new AttemptFailures(jdbc, new Random());
        this.lastAttempt = lastAttempt;
    }

    private record Unheld(ClaimedTask task) {

        boolean spent() {
            return task.releases() >= OutcomeRecorder.MAX_UNRECORDED_RELEASES;
        }

        boolean last() {
            return task.attempt() >= task.maxAttempts();
        }
    }

    /** Hands back every task leased to the session's worker that is not in {@code held}. */
    void handBack(Session session, List<UUID> held) {
        List<Unheld> tasks = tx.execute(status -> {
            List<Unheld> unheld = lockUnheld(session, held);
            release(unheld.stream().filter(t -> !t.spent()).map(Unheld::task).toList());
            failures.recordRetries(unheld.stream().filter(t -> t.spent() && !t.last()).map(Unheld::task)
                    .map(t -> new FailedAttempt(t.runId(), t.id(), t.leaseToken())).toList(),
                    FailureKind.HANDLER_ERROR, ERROR);
            return unheld;
        });
        tasks.stream().filter(t -> t.spent() && t.last()).map(Unheld::task).forEach(lastAttempt);
        if (!tasks.isEmpty()) {
            reports.computeIfAbsent(session.credential(), c -> new Report())
                    .add(session, tasks.size(), tasks.stream().filter(Unheld::spent).count());
        }
    }

    private List<Unheld> lockUnheld(Session session, List<UUID> held) {
        return jdbc.sql(LOCK_UNHELD)
                .param("w", session.workerId()).param("s", session.sessionId())
                .param("held", WorkerApiService.uuidArray(held))
                .query((rs, n) -> new Unheld(new ClaimedTask(rs.getObject("id", UUID.class),
                        rs.getObject("run_id", UUID.class), rs.getString("task_key"), null, rs.getInt("attempt"),
                        rs.getInt("max_attempts"), rs.getObject("lease_token", UUID.class), null, null, null, 0,
                        rs.getInt("release_count"), 0, null, null, null)))
                .list();
    }

    private void release(List<ClaimedTask> tasks) {
        if (tasks.isEmpty()) {
            return;
        }
        List<String> delays = new ArrayList<>();
        for (ClaimedTask task : tasks) {
            delays.add(Long.toString(OutcomeRecorder.unrecordedReleaseDelay(task.releases()).toMillis()));
        }
        jdbc.sql(RELEASE_UNHELD)
                .param("ids", WorkerApiService.uuidArray(tasks.stream().map(ClaimedTask::id).toList()))
                .param("tokens", WorkerApiService.uuidArray(tasks.stream().map(ClaimedTask::leaseToken).toList()))
                .param("delays", delays.stream().collect(Collectors.joining(",", "{", "}")))
                .update();
    }

    /** At most one warning per minute and credential, with the totals since the one before. */
    private static final class Report {

        private long next = System.nanoTime();
        private long calls;
        private long tasks;
        private long counted;

        synchronized void add(Session session, int handedBack, long failed) {
            calls++;
            tasks += handedBack;
            counted += failed;
            long now = System.nanoTime();
            if (now - next < 0) {
                return;
            }
            log.warn("Workers of credential {} handed back {} claimed task(s) they do not run in {} claim(s) since the "
                    + "last report (at most one per {} s), {} of them as a failed attempt; latest: {}",
                    session.credential(), tasks, calls, LOG_WINDOW.toSeconds(), counted, session.workerId());
            next = now + LOG_WINDOW.toNanos();
            calls = 0;
            tasks = 0;
            counted = 0;
        }
    }
}
