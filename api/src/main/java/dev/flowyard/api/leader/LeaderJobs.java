package dev.flowyard.api.leader;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the leader-only loops ({@link LeaderTask}) while this replica leads: each loop is scheduled with a fixed
 * delay when a term begins, first pass at once, and cancelled without interruption when it ends. Every pass checks
 * the term before it starts and the task checks it before every unit, so a replica whose term stopped being current
 * (by its clock, before the loss is even noticed) does no further work.
 */
public class LeaderJobs implements LeaderListener, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LeaderJobs.class);

    /** How long {@link #close} waits for the passes that are still running, all loops together. */
    static final Duration CLOSE_WAIT = Duration.ofSeconds(5);

    // Keep the same worker across terms so a new pass waits for the old one to finish.
    private final Map<LeaderTask, ScheduledThreadPoolExecutor> workers = new LinkedHashMap<>();
    private final LoopPasses passes;
    private final List<ScheduledFuture<?>> scheduled = new ArrayList<>();
    private volatile Term scheduledFor;
    private boolean closed;

    public LeaderJobs(List<LeaderTask> tasks, LoopPasses passes) {
        this.passes = passes;
        for (LeaderTask task : tasks) {
            var worker = new ScheduledThreadPoolExecutor(1,
                    Thread.ofPlatform().daemon().name("leader-" + task.loopName()).factory());
            worker.setRemoveOnCancelPolicy(true);
            // A thread that cannot be created stops the start of the API, not the elector in the middle of a term.
            worker.prestartCoreThread();
            workers.put(task, worker);
        }
    }

    public List<LeaderTask> tasks() {
        return List.copyOf(workers.keySet());
    }

    @Override
    public synchronized void onAcquired(Term term) {
        if (closed) {
            return;
        }
        endScheduledTerm();
        scheduledFor = term;
        BooleanSupplier current = () -> scheduledFor == term && term.isCurrent();
        workers.forEach((task, worker) -> {
            task.termStarted(term);
            scheduled.add(worker.scheduleWithFixedDelay(() -> runPass(task, current), 0,
                    task.interval().toNanos(), TimeUnit.NANOSECONDS));
        });
    }

    @Override
    public synchronized void onLost(Term term, LossReason reason) {
        if (scheduledFor == term) {
            endScheduledTerm();
        }
    }

    private void endScheduledTerm() {
        Term ended = scheduledFor;
        if (ended == null) {
            return;
        }
        scheduledFor = null;
        scheduled.forEach(future -> future.cancel(false));
        scheduled.clear();
        workers.forEach((task, worker) -> task.termEnded(ended, worker));
    }

    /**
     * Ends the term and waits a moment for the passes under way: the connection pool closes after this, and would abort
     * their transactions (harmless, as every unit can be repeated, but noisy).
     */
    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            try {
                endScheduledTerm();
            } finally {
                workers.values().forEach(ScheduledThreadPoolExecutor::shutdown);
            }
        }
        long deadline = System.nanoTime() + CLOSE_WAIT.toNanos();
        try {
            for (Map.Entry<LeaderTask, ScheduledThreadPoolExecutor> e : workers.entrySet()) {
                if (!e.getValue().awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                    log.warn("Leader loop {} is still in a pass; not waiting any longer", e.getKey().loopName());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void runPass(LeaderTask task, BooleanSupplier current) {
        if (!current.getAsBoolean()) {
            return;
        }
        try {
            task.pass(current);
            if (current.getAsBoolean()) {
                passes.passed(task.loopName());
            }
        } catch (RuntimeException e) {
            log.warn("Leader loop {} failed: {}", task.loopName(), e.getMessage());
        } catch (Throwable e) {
            // The executor would end the loop without a word.
            log.error("Leader loop {} failed", task.loopName(), e);
        }
    }
}
