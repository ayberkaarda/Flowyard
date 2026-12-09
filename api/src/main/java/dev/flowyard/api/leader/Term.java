package dev.flowyard.api.leader;

import java.time.Duration;
import java.time.Instant;
import java.util.function.LongSupplier;

/**
 * One leadership term of this replica. {@link #isCurrent()} is the gate every leader-only job checks before every
 * unit of work: true while the term has not ended and the last successful probe was sent less than
 * {@code demote-after} ago, on this process's monotonic clock. It needs no thread: a starved or frozen process stops
 * being leader by the clock alone, before the server can release the lock to another replica.
 */
public final class Term {

    private final long epoch;
    private final String instanceId;
    private final Instant acquiredAt;
    private final long demoteAfterNanos;
    private final LongSupplier clock;
    private final boolean constant;
    private volatile long lastProbeNanos;
    private volatile boolean ended;

    Term(long epoch, String instanceId, Instant acquiredAt, Duration demoteAfter, LongSupplier clock, long sentNanos) {
        this(epoch, instanceId, acquiredAt, demoteAfter.toNanos(), clock, sentNanos, false);
    }

    private Term(long epoch, String instanceId, Instant acquiredAt, long demoteAfterNanos, LongSupplier clock,
            long sentNanos, boolean constant) {
        this.epoch = epoch;
        this.instanceId = instanceId;
        this.acquiredAt = acquiredAt;
        this.demoteAfterNanos = demoteAfterNanos;
        this.clock = clock;
        this.lastProbeNanos = sentNanos;
        this.constant = constant;
    }

    /** The term of a replica without election ({@code flowyard.leader.enabled=false}): epoch 0, current until ended. */
    public static Term constant(String instanceId) {
        return new Term(0, instanceId, null, 0, System::nanoTime, 0, true);
    }

    public long epoch() {
        return epoch;
    }

    public String instanceId() {
        return instanceId;
    }

    /** Database time at which the term began ({@code null} for the constant term). */
    public Instant acquiredAt() {
        return acquiredAt;
    }

    public boolean isCurrent() {
        if (ended) {
            return false;
        }
        return constant || clock.getAsLong() - lastProbeNanos < demoteAfterNanos;
    }

    public boolean hasEnded() {
        return ended;
    }

    /** A probe sent at {@code sentNanos} succeeded with this term's epoch. */
    void probed(long sentNanos) {
        if (sentNanos - lastProbeNanos > 0) {
            lastProbeNanos = sentNanos;
        }
    }

    void end() {
        ended = true;
    }

    @Override
    public String toString() {
        return "Term[epoch=" + epoch + ", instanceId=" + instanceId + ", current=" + isCurrent() + "]";
    }
}
