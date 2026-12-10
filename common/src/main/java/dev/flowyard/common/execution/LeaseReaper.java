package dev.flowyard.common.execution;

import dev.flowyard.common.execution.AttemptFailures.FailedAttempt;
import dev.flowyard.common.execution.AttemptFailures.Outcome;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reclaims tasks whose lease expired: the worker crashed, was killed or lost the database long enough to stop
 * heartbeating. An expired lease counts as a failed attempt ({@link FailureKind#LEASE_EXPIRED}) and goes through
 * the same {@link AttemptFailures} policy as a handler failure: retry after backoff, or dead-letter when no
 * attempts are left.
 *
 * <p>Candidates are read without locks; each is then handled in its own transaction that re-checks, under the task
 * row lock (and the run lock on the last attempt), that the lease is still the one observed and still expired. A worker whose heartbeat lands
 * first keeps its task; one that heartbeats after the reaper finds its token gone and abandons the attempt.
 */
public final class LeaseReaper {

    private static final System.Logger log = System.getLogger(LeaseReaper.class.getName());

    /** Totals of one pass. */
    public record Reaped(int retried, int dead, int skipped, int failed) {

        public int total() {
            return retried + dead;
        }
    }

    public record Expired(UUID id, UUID runId, UUID leaseToken, String workerId, int attempt) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final AttemptFailures failures;
    private final int batchSize;
    private final int maxBatches;

    /**
     * @param batchSize  candidates read per query
     * @param maxBatches upper bound of batches per {@link #reap()} call, so one pass has bounded work
     */
    public LeaseReaper(JdbcClient jdbc, TransactionTemplate tx, AttemptFailures failures, int batchSize,
            int maxBatches) {
        if (batchSize < 1 || maxBatches < 1) {
            throw new IllegalArgumentException("batch size and batch count must be positive");
        }
        this.jdbc = jdbc;
        this.tx = tx;
        this.failures = failures;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
    }

    /**
     * Reaps expired leases, batch by batch, until a batch is not full or {@code maxBatches} were handled. Each task
     * is handled in its own transaction; a task that cannot be reaped is counted in {@code failed} and skipped.
     */
    public Reaped reap() {
        return reap(() -> true);
    }

    /**
     * Like {@link #reap()}, but asks {@code proceed} before every batch and before every task: once it answers
     * false the pass ends, so a caller that stops being entitled to the work (a control-plane leader whose term
     * ended) does at most the unit already in flight.
     */
    public Reaped reap(BooleanSupplier proceed) {
        int retried = 0;
        int dead = 0;
        int skipped = 0;
        int failed = 0;
        for (int batch = 0; batch < maxBatches && proceed.getAsBoolean(); batch++) {
            List<Expired> expired = jdbc.sql(ExecutionSql.EXPIRED_LEASES)
                    .param("limit", batchSize)
                    .query(Expired.class)
                    .list();
            for (Expired task : expired) {
                if (!proceed.getAsBoolean()) {
                    return new Reaped(retried, dead, skipped, failed);
                }
                Outcome outcome;
                try {
                    outcome = tx.execute(status -> {
                        jdbc.sql(ExecutionSql.SET_HISTORY_CAUSE).param("cause", "REAPER").query().listOfRows();
                        return failures.record(new FailedAttempt(task.runId(), task.id(), task.leaseToken()),
                                FailureKind.LEASE_EXPIRED,
                                "lease expired on worker " + task.workerId() + " during attempt " + task.attempt(),
                                true);
                    });
                } catch (RuntimeException e) {
                    // One bad row must not block the others: it is logged and tried again on the next pass.
                    failed++;
                    log.log(System.Logger.Level.WARNING, "Could not reap task " + task.id() + ": " + e.getMessage());
                    continue;
                }
                switch (outcome.result()) {
                    case RETRY_SCHEDULED -> retried++;
                    case DEAD -> dead++;
                    case LEASE_LOST -> skipped++;
                }
            }
            if (expired.size() < batchSize) {
                break;
            }
        }
        return new Reaped(retried, dead, skipped, failed);
    }
}
