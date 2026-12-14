package dev.flowyard.api.leader;

import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * A job that only the leader runs ({@link LeaderJobs}): reaper, sweep, database gauges. A pass asks
 * {@code proceed} before every unit of work (one transaction, one refresh) and stops once it answers false, so a
 * term that ends in the middle of a pass costs at most the unit in flight.
 */
public interface LeaderTask {

    /** The loop's name, the {@code loop} label of {@code flowyard_leader_loop_last_pass_timestamp_seconds}. */
    String loopName();

    /** Delay between the end of one pass and the start of the next. */
    Duration interval();

    void pass(BooleanSupplier proceed);

    /** A term began on this replica; runs on the elector thread, must not block. */
    default void termStarted(Term term) {
    }

    /** Runs on the elector thread. Queue slow cleanup on the loop's worker before the next term's first pass. */
    default void termEnded(Term term, Executor worker) {
    }
}
