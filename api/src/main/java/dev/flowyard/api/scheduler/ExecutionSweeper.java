package dev.flowyard.api.scheduler;

import dev.flowyard.api.leader.LeaderTask;
import dev.flowyard.common.execution.ExecutionSql;
import dev.flowyard.common.execution.RunSweep;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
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
 *
 * <p>Runs on the control-plane leader only ({@link dev.flowyard.api.leader.LeaderJobs}, ADR 0007); two sweeps of one
 * run (an overlap of terms) serialize on the run row and the second changes nothing.
 */
@Component
@ConditionalOnProperty(prefix = "flowyard.scheduler", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ExecutionSweeper implements LeaderTask {

    public static final String LOOP = "sweep";

    private static final Logger log = LoggerFactory.getLogger(ExecutionSweeper.class);

    /** Totals of one sweep. */
    public record SweepResult(int runs, int promoted, int upstreamFailed, int finished) {
    }

    private final TransactionTemplate tx;
    private final RunSweep runSweep;
    private final int batchSize;
    private final Duration interval;
    private final Counter repairs;

    /** A sweeper with its own meter registry (tests and tools). */
    public ExecutionSweeper(JdbcClient jdbc, TransactionTemplate tx, int batchSize, Duration interval) {
        this(jdbc, tx, batchSize, interval, new SimpleMeterRegistry());
    }

    @Autowired
    public ExecutionSweeper(JdbcClient jdbc, TransactionTemplate tx,
            @Value("${flowyard.scheduler.sweep-batch-size:200}") int batchSize,
            @Value("${flowyard.scheduler.sweep-interval:5s}") Duration interval, MeterRegistry registry) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("flowyard.scheduler.sweep-batch-size must be positive");
        }
        this.tx = tx;
        this.runSweep = new RunSweep(jdbc);
        this.batchSize = batchSize;
        this.interval = interval;
        this.repairs = Counter.builder("flowyard.sweep.repairs")
                .description("Repairs made by this replica's safety sweep (promotions, upstream failures, finished runs)")
                .register(registry);
    }

    @Override
    public String loopName() {
        return LOOP;
    }

    @Override
    public Duration interval() {
        return interval;
    }

    @Override
    public void pass(BooleanSupplier proceed) {
        SweepResult result = sweep(proceed);
        if (result.promoted() + result.upstreamFailed() + result.finished() > 0) {
            log.info("Sweep repaired {} promotions, {} upstream failures, {} finished runs",
                    result.promoted(), result.upstreamFailed(), result.finished());
        }
    }

    /** Sweeps up to {@code batchSize} runs that need a repair. */
    public SweepResult sweep() {
        return sweep(() -> true);
    }

    /** Like {@link #sweep()}, asking {@code proceed} before every run; the pass ends once it answers false. */
    public SweepResult sweep(BooleanSupplier proceed) {
        int promoted = 0;
        int upstreamFailed = 0;
        int finished = 0;
        int swept = 0;
        if (!proceed.getAsBoolean()) {
            return new SweepResult(0, 0, 0, 0);
        }
        List<UUID> runs = runSweep.candidates(batchSize);
        for (UUID runId : runs) {
            if (!proceed.getAsBoolean()) {
                break;
            }
            swept++;
            RunSweep.Repairs repairs = tx.execute(status -> runSweep.sweep(runId));
            promoted += repairs.promoted();
            upstreamFailed += repairs.upstreamFailed();
            finished += repairs.finished();
            this.repairs.increment(repairs.promoted() + repairs.upstreamFailed() + repairs.finished());
        }
        return new SweepResult(swept, promoted, upstreamFailed, finished);
    }
}
