package dev.flowyard.api.scheduler;

import dev.flowyard.common.execution.ExecutionSql;
import dev.flowyard.common.execution.RunSweep;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Safety net for the worker's completion transaction: re-applies child promotion, upstream-failure propagation
 * and run completion ({@link RunSweep}). Every statement is idempotent and each run is swept under the run lock
 * and the locks of its open tasks, so the sweep and a completion are ordered by the task rows they share. It also
 * finishes a run whose worker died between committing the last success and its post-commit finish check.
 *
 * <p>Work per pass is bounded: one query finds only the runs that actually have something to repair (see
 * {@link ExecutionSql#SWEEP_CANDIDATE_RUNS}), at most {@code flowyard.scheduler.sweep-batch-size} of them, and only
 * those are visited, one short transaction each. Runs that are simply in progress cost nothing beyond that query.
 */
@Component
@ConditionalOnProperty(prefix = "flowyard.scheduler", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ExecutionSweeper {

    private static final Logger log = LoggerFactory.getLogger(ExecutionSweeper.class);

    /** Totals of one sweep. */
    public record SweepResult(int runs, int promoted, int upstreamFailed, int finished) {
    }

    private final TransactionTemplate tx;
    private final RunSweep runSweep;
    private final int batchSize;

    public ExecutionSweeper(JdbcClient jdbc, TransactionTemplate tx,
            @Value("${flowyard.scheduler.sweep-batch-size:200}") int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("flowyard.scheduler.sweep-batch-size must be positive");
        }
        this.tx = tx;
        this.runSweep = new RunSweep(jdbc);
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${flowyard.scheduler.sweep-interval:5s}",
            initialDelayString = "${flowyard.scheduler.sweep-interval:5s}")
    void scheduledSweep() {
        try {
            SweepResult result = sweep();
            if (result.promoted() + result.upstreamFailed() + result.finished() > 0) {
                log.info("Sweep repaired {} promotions, {} upstream failures, {} finished runs",
                        result.promoted(), result.upstreamFailed(), result.finished());
            }
        } catch (RuntimeException e) {
            log.warn("Sweep failed: {}", e.getMessage());
        }
    }

    /** Sweeps up to {@code batchSize} runs that need a repair. */
    public SweepResult sweep() {
        List<UUID> runs = runSweep.candidates(batchSize);
        int promoted = 0;
        int upstreamFailed = 0;
        int finished = 0;
        for (UUID runId : runs) {
            RunSweep.Repairs repairs = tx.execute(status -> runSweep.sweep(runId));
            promoted += repairs.promoted();
            upstreamFailed += repairs.upstreamFailed();
            finished += repairs.finished();
        }
        return new SweepResult(runs.size(), promoted, upstreamFailed, finished);
    }
}
