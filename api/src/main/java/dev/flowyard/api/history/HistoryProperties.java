package dev.flowyard.api.history;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Run history ({@code flowyard.history.*}, ADR 0009). There is no switch to stop recording: the triggers always write
 * and the sequencer always runs on the leader.
 *
 * @param sequencerInterval  pause between two passes of the leader's sequencer (50 ms to 5 s)
 * @param sequencerBatchRuns runs looked at per pass
 * @param sequencerBatchRows {@code K}: entries staged or moved by one unit (500 to 50,000)
 * @param sequencerMaxUnits  units per run and pass
 * @param maxEntriesPerRun   the cap, copied into a run when it is created (at least 1,000)
 * @param retention          history of a run at rest is deleted this long after its last entry; {@code 0} keeps it
 *                           (else at least 1 h)
 * @param pruneInterval      pause between two passes of the leader's pruner
 * @param pruneBatch         entries deleted per pruning transaction
 * @param pageMax            largest {@code limit} of {@code GET /runs/{id}/history} (at most 10,000)
 */
@ConfigurationProperties(prefix = "flowyard.history")
public record HistoryProperties(
        @DefaultValue("250ms") Duration sequencerInterval,
        @DefaultValue("100") int sequencerBatchRuns,
        @DefaultValue("5000") int sequencerBatchRows,
        @DefaultValue("20") int sequencerMaxUnits,
        @DefaultValue("200000") long maxEntriesPerRun,
        @DefaultValue("30d") Duration retention,
        @DefaultValue("10m") Duration pruneInterval,
        @DefaultValue("5000") int pruneBatch,
        @DefaultValue("2000") int pageMax) {

    /** Defaults, for components built outside Spring (tests). */
    public static HistoryProperties defaults() {
        return new HistoryProperties(Duration.ofMillis(250), 100, 5000, 20, 200_000, Duration.ofDays(30),
                Duration.ofMinutes(10), 5000, 2000);
    }

    /** Startup refuses values outside the documented ranges. */
    public void validate() {
        require(sequencerInterval.compareTo(Duration.ofMillis(50)) >= 0
                && sequencerInterval.compareTo(Duration.ofSeconds(5)) <= 0,
                "flowyard.history.sequencer-interval must be between 50ms and 5s");
        require(sequencerBatchRuns >= 1, "flowyard.history.sequencer-batch-runs must be at least 1");
        require(sequencerBatchRows >= 500 && sequencerBatchRows <= 50_000,
                "flowyard.history.sequencer-batch-rows must be between 500 and 50000");
        require(sequencerMaxUnits >= 1, "flowyard.history.sequencer-max-units must be at least 1");
        require(maxEntriesPerRun >= 1000, "flowyard.history.max-entries-per-run must be at least 1000");
        require(retention.isZero() || retention.compareTo(Duration.ofHours(1)) >= 0,
                "flowyard.history.retention must be 0 (keep forever) or at least 1h");
        require(pruneInterval.isPositive(), "flowyard.history.prune-interval must be positive");
        require(pruneBatch >= 1, "flowyard.history.prune-batch must be at least 1");
        require(pageMax >= 1 && pageMax <= 10_000, "flowyard.history.page-max must be between 1 and 10000");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
