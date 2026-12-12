package dev.flowyard.worker.exec;

import dev.flowyard.common.execution.LogText;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Claims READY tasks and runs each on its own virtual thread, at most {@code concurrency} at a time.
 *
 * <p>The loop claims as many tasks as there are free slots in one statement. An empty claim waits
 * {@code pollInterval}, doubling up to {@code maxPollInterval} while the queue stays empty; any claimed task resets
 * the wait. {@link #stop} stops claiming, waits up to {@code shutdownGrace} for in-flight tasks and then interrupts
 * the rest, releasing their leases so another worker can take them.
 *
 * <p>A claim call that fails may still have committed. Before claiming again the loop hands back every task leased
 * to this worker that it is not running ({@link TaskStore#releaseUnknownClaims}), without spending an attempt. A
 * claim that returns more rows than requested runs only as many as there are free slots and hands the rest back.
 *
 * <p>Under the fair policy (ADR 0010) the claim shares the slots between tenants ({@link TaskStore#claimFair}); one
 * that returns fewer tasks than asked for while rows may be left over is followed at once by a second fair claim for
 * the rest and, if that is short too, by a plain claim; the tasks any of them returns reset the idle wait.
 */
public class ClaimLoop {

    private static final Logger log = LoggerFactory.getLogger(ClaimLoop.class);

    /** Default fair candidates and tail rows beyond the limit ({@code flowyard.worker.claim-slack}). */
    public static final int DEFAULT_CLAIM_SLACK = 16;
    /** Default tenants one fair claim walks ({@code flowyard.worker.claim-max-tenants}). */
    public static final int DEFAULT_CLAIM_MAX_TENANTS = 32;
    /** Default time a worker claims with the plain statement after a fair claim saw one open lane. */
    public static final Duration DEFAULT_CLAIM_RECHECK = Duration.ofMillis(100);

    /**
     * Loop settings. {@code claimPolicy}, {@code claimSlack}, {@code claimMaxTenants} and {@code claimRecheck}
     * select and tune the claim (ADR 0010).
     */
    public record Settings(int concurrency, Duration pollInterval, Duration maxPollInterval, Duration leaseDuration,
            Duration shutdownGrace, ClaimPolicy claimPolicy, int claimSlack, int claimMaxTenants,
            Duration claimRecheck) {

        /** The fair policy with its default slack, walk and recheck. */
        public Settings(int concurrency, Duration pollInterval, Duration maxPollInterval, Duration leaseDuration,
                Duration shutdownGrace) {
            this(concurrency, pollInterval, maxPollInterval, leaseDuration, shutdownGrace, ClaimPolicy.FAIR,
                    DEFAULT_CLAIM_SLACK, DEFAULT_CLAIM_MAX_TENANTS, DEFAULT_CLAIM_RECHECK);
        }

        /** The same settings with another claim policy. */
        public Settings withPolicy(ClaimPolicy policy) {
            return new Settings(concurrency, pollInterval, maxPollInterval, leaseDuration, shutdownGrace, policy,
                    claimSlack, claimMaxTenants, claimRecheck);
        }
    }

    private final TaskStore store;
    private final TaskRunner runner;
    private final String workerId;
    private final Settings settings;
    private final Semaphore slots;
    private final CountDownLatch stopSignal = new CountDownLatch(1);
    private final ExecutorService executor;
    /** Tasks this worker is running; anything else leased to it is a claim whose reply was lost. */
    private final Set<UUID> held = ConcurrentHashMap.newKeySet();
    private volatile boolean abandoning;
    private boolean unknownClaimsPending;
    private volatile Thread loopThread;
    private final WorkerTelemetry telemetry;
    /** Where the next fair claim starts its walk over the tenants: the last one it served (ADR 0010). */
    private String startKey = "";
    /**
     * Until when ({@link System#nanoTime}) this worker claims with the plain statement: its last fair claim saw a
     * single open lane (one tenant, one priority) and a complete walk, where both statements take the same rows.
     */
    private long plainUntil;
    private boolean plainMode;
    /** The single open lane of plain mode. */
    private String laneTenant;
    private int lanePriority;

    public ClaimLoop(TaskStore store, TaskRunner runner, String workerId, Settings settings) {
        this.store = store;
        this.runner = runner;
        this.workerId = workerId;
        this.settings = settings;
        this.slots = new Semaphore(settings.concurrency());
        this.executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("task-" + workerId + "-", 0)
                .factory());
        this.telemetry = runner.telemetry();
        telemetry.bindBusySlots(held::size);
    }

    public synchronized void start() {
        if (loopThread != null) {
            throw new IllegalStateException("claim loop already started");
        }
        warnIfWorkerIdInUse();
        loopThread = Thread.ofVirtual().name("claim-loop-" + workerId).start(this::loop);
        log.info("Claim loop started for worker {} (concurrency {}, lease {})", workerId, settings.concurrency(),
                settings.leaseDuration());
    }

    /**
     * Worker ids must be unique: a worker hands back every task leased to its id that it is not running (after a
     * lost claim reply), so two processes sharing an id could hand back each other's live tasks. A live lease under
     * this id at startup means another process (or a previous one whose leases have not expired yet) uses it.
     */
    private void warnIfWorkerIdInUse() {
        try {
            long live = store.liveLeases(workerId);
            if (live > 0) {
                log.warn("worker id '{}' already holds {} live lease(s): another process may be using the same id. "
                        + "Worker ids must be unique (FLOWYARD_WORKER_ID); tasks of a previous process with this id "
                        + "are reclaimed once their leases expire", workerId, live);
            }
        } catch (RuntimeException e) {
            log.debug("Could not check whether worker id {} is in use: {}", workerId, LogText.clean(e.getMessage()));
        }
    }

    public boolean isRunning() {
        return loopThread != null && stopSignal.getCount() > 0;
    }

    private boolean stopping() {
        return stopSignal.getCount() == 0;
    }

    private void loop() {
        try {
            claimUntilStopped();
        } finally {
            if (unknownClaimsPending) {
                releaseUnknownClaims();
            }
        }
    }

    private void claimUntilStopped() {
        long idleMillis = settings.pollInterval().toMillis();
        while (!stopping()) {
            if (unknownClaimsPending && !releaseUnknownClaims()) {
                idleMillis = idle(idleMillis);
                continue;
            }
            int free;
            try {
                // Wait for a free slot without interrupts: interrupting JDBC I/O could lose a claimed batch.
                if (!slots.tryAcquire(settings.pollInterval().toMillis(), TimeUnit.MILLISECONDS)) {
                    continue;
                }
                free = 1 + slots.drainPermits();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (stopping()) {
                slots.release(free);
                return;
            }
            List<ClaimedTask> claimed;
            // The lease runs from the moment the claim is sent: the database may set lease_until any time after.
            long claimedAt = System.nanoTime();
            TaskStore.FairClaim fair = null;
            try {
                if (settings.claimPolicy() == ClaimPolicy.FAIR && !(plainMode && claimedAt - plainUntil < 0)) {
                    fair = store.claimFair(workerId, free, settings.leaseDuration(), settings.claimSlack(),
                            settings.claimMaxTenants(), startKey);
                    claimed = fair.tasks();
                } else if (settings.claimPolicy() == ClaimPolicy.FAIR) {
                    claimed = store.claimLane(workerId, free, settings.leaseDuration(), laneTenant, lanePriority);
                } else {
                    claimed = store.claim(workerId, free, settings.leaseDuration());
                }
            } catch (RuntimeException e) {
                slots.release(free);
                // The claim may have committed although its reply was lost: hand such tasks back before going on.
                unknownClaimsPending = true;
                log.warn("Claim failed for worker {}: {}", workerId, LogText.clean(e.getMessage()));
                idleMillis = idle(idleMillis);
                continue;
            }
            long claimNanos = System.nanoTime() - claimedAt;
            telemetry.claimed(claimNanos, claimed.size());
            if (fair != null) {
                telemetry.claimTailRows((int) claimed.stream().filter(ClaimedTask::fromTail).count());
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
                plainUntil = claimedAt + settings.claimRecheck().toNanos();
                // Rows were left over only when the tail was full: otherwise every available row was ranked, and
                // whatever was not claimed is held by concurrent claims, which a plain claim would skip as well.
                if (claimed.size() < free && fair.tailFull()) {
                    claimed = withFallback(claimed, free);
                }
            }
            List<ClaimedTask> toRun = claimed;
            if (claimed.size() > free) {
                // Never expected (the claim statement is limited), but running them would exceed the concurrency
                // and releasing a negative number of permits would kill this loop.
                log.error("Worker {} asked for {} tasks but the claim returned {}; handing the extra ones back",
                        workerId, free, claimed.size());
                toRun = claimed.subList(0, free);
                claimed.subList(free, claimed.size()).forEach(this::releaseExtra);
            }
            slots.release(free - toRun.size());
            for (ClaimedTask task : toRun) {
                held.add(task.id());
                executor.execute(() -> execute(task, claimedAt, claimNanos));
            }
            if (toRun.isEmpty()) {
                idleMillis = idle(idleMillis);
            } else {
                idleMillis = settings.pollInterval().toMillis();
            }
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
     * claimed task. A failure keeps the rows claimed so far and hands back, before the next claim, whatever the lost
     * reply may have claimed. Only a plain backstop that returned tasks is counted
     * ({@code flowyard_claim_fallbacks_total}): on an empty queue it is an idle poll.
     */
    private List<ClaimedTask> withFallback(List<ClaimedTask> fair, int free) {
        List<ClaimedTask> all = new java.util.ArrayList<>(fair);
        long started = System.nanoTime();
        TaskStore.FairClaim again;
        try {
            again = store.claimFair(workerId, free - all.size(), settings.leaseDuration(), settings.claimSlack(),
                    settings.claimMaxTenants(), startKey);
        } catch (RuntimeException e) {
            unknownClaimsPending = true;
            log.warn("Second fair claim failed for worker {}: {}", workerId, LogText.clean(e.getMessage()));
            return all;
        }
        telemetry.claimed(System.nanoTime() - started, again.tasks().size());
        telemetry.claimTailRows((int) again.tasks().stream().filter(ClaimedTask::fromTail).count());
        startKey = nextStartKey(startKey, again.tasks(), again.walkEnd());
        all.addAll(again.tasks());
        if (all.size() >= free || !again.tailFull()) {
            return all;
        }
        started = System.nanoTime();
        List<ClaimedTask> plain;
        try {
            plain = store.claim(workerId, free - all.size(), settings.leaseDuration());
        } catch (RuntimeException e) {
            unknownClaimsPending = true;
            log.warn("Fallback claim failed for worker {}: {}", workerId, LogText.clean(e.getMessage()));
            return all;
        }
        telemetry.claimed(System.nanoTime() - started, plain.size());
        if (plain.isEmpty()) {
            return all;
        }
        telemetry.claimFallback();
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

    private void releaseExtra(ClaimedTask task) {
        try {
            if (!store.release(task)) {
                log.warn("Extra task {} ({}) was no longer leased to worker {}", task.id(), task.taskKey(), workerId);
            }
        } catch (RuntimeException e) {
            log.error("Could not hand back extra task {} ({}); it stays RUNNING until its lease expires", task.id(),
                    task.taskKey(), e);
        }
    }

    /** Hands back claims whose reply was lost; {@code false} when that failed and must be tried again. */
    private boolean releaseUnknownClaims() {
        try {
            int released = store.releaseUnknownClaims(workerId, Set.copyOf(held));
            if (released > 0) {
                log.warn("Worker {} handed back {} task(s) claimed by a call whose reply was lost", workerId,
                        released);
            }
            unknownClaimsPending = false;
            return true;
        } catch (RuntimeException e) {
            log.warn("Worker {} could not check for lost claims yet: {}", workerId, LogText.clean(e.getMessage()));
            return false;
        }
    }

    private void execute(ClaimedTask task, long claimedAt, long claimNanos) {
        try {
            runner.run(task, claimedAt, claimNanos, () -> abandoning);
        } catch (RuntimeException e) {
            log.error("Unexpected error while running task {} ({})", task.id(), task.taskKey(), e);
        } finally {
            held.remove(task.id());
            slots.release();
        }
    }

    /** Waits {@code millis} unless stopped; returns the next idle wait. */
    private long idle(long millis) {
        try {
            stopSignal.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return Math.min(millis * 2, settings.maxPollInterval().toMillis());
    }

    /**
     * Stops claiming, lets in-flight tasks finish within the grace period, then interrupts the remaining ones and
     * releases their leases. Blocks until done.
     */
    public void stop() {
        stopSignal.countDown();
        Thread loop = loopThread;
        try {
            if (loop != null) {
                loop.join();
            }
            executor.shutdown();
            if (!executor.awaitTermination(settings.shutdownGrace().toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("Worker {}: tasks still running after {}; interrupting and releasing them", workerId,
                        settings.shutdownGrace());
                abandoning = true;
                executor.shutdownNow();
                executor.awaitTermination(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.info("Claim loop stopped for worker {}", workerId);
    }
}
