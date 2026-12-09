package dev.flowyard.api.history;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/** The run history and re-run metrics of ADR 0009 ({@code flowyard_history_*}, {@code flowyard_reruns_total}). */
public class HistoryMetrics {

    /** Results of {@code flowyard_reruns_total}. */
    public enum RerunResult {
        CREATED, DUPLICATE, CONFLICT, NOT_AT_REST, INVALID, BUSY
    }

    private final MeterRegistry registry;
    private final Map<String, Counter> entries = new ConcurrentHashMap<>();
    private final Map<String, Counter> discarded = new ConcurrentHashMap<>();
    private final Map<RerunResult, Counter> reruns = new ConcurrentHashMap<>();
    private final DistributionSummary sequenceLag;
    private final Timer unit;
    private final Counter failures;
    private final Counter pruned;
    private final AtomicReference<Double> settleLag = new AtomicReference<>(0.0);
    private final AtomicReference<Double> inboxOldest = new AtomicReference<>(0.0);
    private final List<Meter> leaderMeters = new ArrayList<>();

    public HistoryMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.sequenceLag = DistributionSummary.builder("flowyard.history.sequence.lag")
                .description("sequenced_at - ts per history entry sequenced by this replica")
                .baseUnit("seconds")
                .serviceLevelObjectives(0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2, 5, 10, 30, 60)
                .register(registry);
        this.unit = Timer.builder("flowyard.history.sequencer.unit")
                .description("One sequencer unit (one run, one transaction)")
                .serviceLevelObjectives(Duration.ofMillis(5), Duration.ofMillis(10), Duration.ofMillis(25),
                        Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(250),
                        Duration.ofMillis(500), Duration.ofSeconds(1), Duration.ofSeconds(5))
                .register(registry);
        this.failures = Counter.builder("flowyard.history.sequencer.failures")
                .description("Sequencer units that failed or timed out").register(registry);
        this.pruned = Counter.builder("flowyard.history.pruned.entries")
                .description("History entries deleted by retention").register(registry);
        for (String kind : List.of("RUN_CREATED", "RUN_STATE", "TASK_STATE", "FAN_OUT_EXPANDED")) {
            entries.put(kind, Counter.builder("flowyard.history.entries").description("Entries sequenced by this replica")
                    .tag("kind", kind).register(registry));
        }
        for (String reason : List.of("truncated", "unrecorded")) {
            discarded.put(reason, Counter.builder("flowyard.history.discarded.entries")
                    .description("Inbox entries dropped: beyond the cap (truncated) or of a run without history")
                    .tag("reason", reason).register(registry));
        }
        for (RerunResult result : RerunResult.values()) {
            reruns.put(result, Counter.builder("flowyard.reruns").description("Re-run requests by result")
                    .tag("result", result.name().toLowerCase(Locale.ROOT)).register(registry));
        }
    }

    /** The leader-only gauges, registered while this replica leads. */
    public synchronized void registerLeaderGauges() {
        if (!leaderMeters.isEmpty()) {
            return;
        }
        leaderMeters.add(Gauge.builder("flowyard.history.settle.lag", settleLag, AtomicReference::get)
                .description("Age of the oldest sequencer mark that is not ripe (0 when none)").baseUnit("seconds")
                .register(registry));
        leaderMeters.add(Gauge.builder("flowyard.history.inbox.oldest", inboxOldest, AtomicReference::get)
                .description("Age of the oldest run history inbox row (0 when empty)").baseUnit("seconds")
                .register(registry));
    }

    public synchronized void removeLeaderGauges() {
        leaderMeters.forEach(registry::remove);
        leaderMeters.clear();
    }

    public void sequenced(String kind, long count) {
        Counter counter = entries.get(kind);
        if (counter != null && count > 0) {
            counter.increment(count);
        }
    }

    public void lag(double seconds) {
        sequenceLag.record(Math.max(0, seconds));
    }

    public void discarded(String reason, long count) {
        if (count > 0) {
            discarded.get(reason).increment(count);
        }
    }

    public void unit(long nanos) {
        unit.record(Duration.ofNanos(nanos));
    }

    public void failure() {
        failures.increment();
    }

    public void pruned(long count) {
        if (count > 0) {
            pruned.increment(count);
        }
    }

    public void settleLag(double seconds) {
        settleLag.set(seconds);
    }

    public void inboxOldest(double seconds) {
        inboxOldest.set(seconds);
    }

    public void rerun(RerunResult result) {
        reruns.get(result).increment();
    }

    public double discardedCount(String reason) {
        return discarded.get(reason).count();
    }

    public double failureCount() {
        return failures.count();
    }
}
