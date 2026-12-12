package dev.flowyard.worker.exec;

import dev.flowyard.common.execution.LogText;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The claim sequence of one claimer (a worker id) and its state (ADR 0010): which statement to run, the fair walk's
 * rotating start, plain mode on a single open lane, and the backstop after a short fair claim.
 *
 * <p>Under the fair policy a claim runs the fair statement ({@link TaskStore#claimFair}); one that returns fewer tasks
 * than asked for while rows may be left over is followed at once by a second fair claim for the rest and, if that is
 * short too, by a plain claim. A fair claim that saw a single open lane and a complete walk switches to the cheaper
 * one-lane claim ({@link TaskStore#claimLane}) until {@code claimRecheck} has passed. The fifo policy runs the plain
 * claim only.
 *
 * <p>Extracted from {@link ClaimLoop} so that every claimer runs the same sequence (ADR 0012); the loop keeps the
 * slots, the threads, the idle backoff and the recovery of lost claim replies. Calls on one instance are serialised
 * by a {@link ReentrantLock} (statements run while it is held, and a monitor would pin a virtual thread).
 */
public final class ClaimStrategy {

    // ClaimLoop's logger on purpose: the claim messages keep the logger name they had before the extraction.
    private static final Logger log = LoggerFactory.getLogger(ClaimLoop.class);

    /** Receives one sample per claim statement, in the order they ran. */
    public interface Listener {

        /** One claim statement that took {@code nanos} and returned {@code count} tasks. */
        void claimed(long nanos, int count);

        /** A fair claim took {@code count} rows from its first-in, first-out tail. */
        void claimTailRows(int count);

        /** A short fair claim was followed by a plain claim that returned tasks. */
        void claimFallback();
    }

    /**
     * What one claim returned. {@code claimNanos} is the duration of its first statement; {@code unknownClaims} is
     * true when a follow-up statement failed, so it may have claimed tasks whose reply was lost.
     */
    public record Claim(List<ClaimedTask> tasks, long claimNanos, boolean unknownClaims) {
    }

    private final TaskStore store;
    private final String workerId;
    private final Duration leaseDuration;
    private final ClaimPolicy policy;
    private final int claimSlack;
    private final int claimMaxTenants;
    private final Duration claimRecheck;
    private final Listener listener;
    private final ReentrantLock lock = new ReentrantLock();

    /** Where the next fair claim starts its walk over the tenants: the last one it served (ADR 0010). */
    private String startKey = "";
    /**
     * Until when ({@link System#nanoTime}) this claimer claims with the plain statement: its last fair claim saw a
     * single open lane (one tenant, one priority) and a complete walk, where both statements take the same rows.
     */
    private long plainUntil;
    private boolean plainMode;
    /** The single open lane of plain mode. */
    private String laneTenant;
    private int lanePriority;
    /** Set when a follow-up statement of the claim in progress failed. */
    private boolean followUpFailed;

    public ClaimStrategy(TaskStore store, String workerId, Duration leaseDuration, ClaimPolicy policy, int claimSlack,
            int claimMaxTenants, Duration claimRecheck, Listener listener) {
        this.store = store;
        this.workerId = workerId;
        this.leaseDuration = leaseDuration;
        this.policy = policy;
        this.claimSlack = claimSlack;
        this.claimMaxTenants = claimMaxTenants;
        this.claimRecheck = claimRecheck;
        this.listener = listener;
    }

    /**
     * Claims up to {@code free} tasks. {@code claimedAt} is the {@link System#nanoTime()} taken just before the claim
     * was sent. A failure of the first statement is thrown (it may have committed: the caller hands back unknown
     * claims before claiming again); a failure of a follow-up keeps the rows claimed so far and is reported in
     * {@link Claim#unknownClaims()}.
     */
    public Claim claim(int free, long claimedAt) {
        lock.lock();
        try {
            followUpFailed = false;
            List<ClaimedTask> claimed;
            TaskStore.FairClaim fair = null;
            if (policy == ClaimPolicy.FAIR && !(plainMode && claimedAt - plainUntil < 0)) {
                fair = store.claimFair(workerId, free, leaseDuration, claimSlack, claimMaxTenants, startKey);
                claimed = fair.tasks();
            } else if (policy == ClaimPolicy.FAIR) {
                claimed = store.claimLane(workerId, free, leaseDuration, laneTenant, lanePriority);
            } else {
                claimed = store.claim(workerId, free, leaseDuration);
            }
            long claimNanos = System.nanoTime() - claimedAt;
            listener.claimed(claimNanos, claimed.size());
            if (fair != null) {
                listener.claimTailRows((int) claimed.stream().filter(ClaimedTask::fromTail).count());
                startKey = nextStartKey(startKey, claimed, fair.walkEnd());
                // One open lane and nothing beyond the walk: the fair order is that lane's order, so the cheaper
                // one-lane claim takes the same rows until the next fair claim looks again (a new tenant waits at
                // most claim-recheck longer for its first slot).
                ClaimedTask any = claimed.stream().filter(t -> !t.fromTail()).findFirst().orElse(null);
                plainMode = fair.openLanes() == 1 && !fair.walkCapped() && any != null;
                if (plainMode) {
                    laneTenant = any.tenant();
                    lanePriority = any.priority();
                }
                plainUntil = claimedAt + claimRecheck.toNanos();
                // Rows were left over only when the tail was full: otherwise every available row was ranked, and
                // whatever was not claimed is held by concurrent claims, which a plain claim would skip as well.
                if (claimed.size() < free && fair.tailFull()) {
                    claimed = withFallback(claimed, free);
                }
            }
            return new Claim(claimed, claimNanos, followUpFailed);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Backstop of the fair claim (ADR 0010, "Empty claims"): its ranked list is bounded, so concurrent claims can hold
     * all of it while other rows are available. A short fair claim is first followed by one more fair claim for the
     * remaining slots: concurrent workers rank the same oldest rows of each tenant, so when many slots free at once
     * (a burst after a stall) most of them come back short, and by the time they return the claims that held their
     * rows have committed, so a second fair claim ranks the next rows in fair order. Only if that one is short too
     * (and rows may still be left over) does a plain claim follow, whose first-in, first-out order would otherwise hand
     * every short claim's slots to the tenant with the oldest rows. What either returns counts as a hit like any
     * claimed task. A failure keeps the rows claimed so far and marks the claim as possibly having lost a reply. Only
     * a plain backstop that returned tasks is counted ({@code flowyard_claim_fallbacks_total}): on an empty queue it
     * is an idle poll.
     */
    private List<ClaimedTask> withFallback(List<ClaimedTask> fair, int free) {
        List<ClaimedTask> all = new ArrayList<>(fair);
        long started = System.nanoTime();
        TaskStore.FairClaim again;
        try {
            again = store.claimFair(workerId, free - all.size(), leaseDuration, claimSlack, claimMaxTenants,
                    startKey);
        } catch (RuntimeException e) {
            followUpFailed = true;
            log.warn("Second fair claim failed for worker {}: {}", workerId, LogText.clean(e.getMessage()));
            return all;
        }
        listener.claimed(System.nanoTime() - started, again.tasks().size());
        listener.claimTailRows((int) again.tasks().stream().filter(ClaimedTask::fromTail).count());
        startKey = nextStartKey(startKey, again.tasks(), again.walkEnd());
        all.addAll(again.tasks());
        if (all.size() >= free || !again.tailFull()) {
            return all;
        }
        started = System.nanoTime();
        List<ClaimedTask> plain;
        try {
            plain = store.claim(workerId, free - all.size(), leaseDuration);
        } catch (RuntimeException e) {
            followUpFailed = true;
            log.warn("Fallback claim failed for worker {}: {}", workerId, LogText.clean(e.getMessage()));
            return all;
        }
        listener.claimed(System.nanoTime() - started, plain.size());
        if (plain.isEmpty()) {
            return all;
        }
        listener.claimFallback();
        all.addAll(plain);
        return all;
    }

    /**
     * The tenant the next fair claim starts at: of the tenants this claim served by fair share, the last one in the
     * order of the walk that started at {@code startKey} (keys at or after it, then the wrapped ones before it), so
     * successive claims rotate over any number of tenants. When no row was served by fair share (every walked tenant
     * was held or in retry backoff, so the rows came from the tail), the walk continues right after the last tenant
     * it visited ({@code walkEnd}), so it does not keep walking the same tenants. Unchanged when nothing is READY
     * ({@code walkEnd} null and no row).
     */
    static String nextStartKey(String startKey, List<ClaimedTask> claimed, String walkEnd) {
        String lastBefore = null;
        String lastAfter = null;
        for (ClaimedTask task : claimed) {
            String tenant = task.tenant();
            if (tenant == null || task.fromTail()) {
                continue;
            }
            // Tenant keys are ASCII, so String order is the byte order of the "C" collation the walk uses.
            if (tenant.compareTo(startKey) >= 0) {
                if (lastBefore == null || tenant.compareTo(lastBefore) > 0) {
                    lastBefore = tenant;
                }
            } else if (lastAfter == null || tenant.compareTo(lastAfter) > 0) {
                lastAfter = tenant;
            }
        }
        if (lastAfter != null) {
            return lastAfter;
        }
        if (lastBefore != null) {
            return lastBefore;
        }
        // The smallest key after walkEnd: tenant keys use [A-Za-z0-9._-], and '-' is the smallest of those, so every
        // key that sorts after walkEnd sorts at or after walkEnd + "-".
        return walkEnd != null ? walkEnd + "-" : startKey;
    }
}
