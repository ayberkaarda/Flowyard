package dev.flowyard.worker.exec;

import java.time.Duration;
import java.util.List;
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
 */
public class ClaimLoop {

    private static final Logger log = LoggerFactory.getLogger(ClaimLoop.class);

    /** Loop settings. */
    public record Settings(int concurrency, Duration pollInterval, Duration maxPollInterval, Duration leaseDuration,
            Duration shutdownGrace) {
    }

    private final TaskStore store;
    private final TaskRunner runner;
    private final String workerId;
    private final Settings settings;
    private final Semaphore slots;
    private final CountDownLatch stopSignal = new CountDownLatch(1);
    private final ExecutorService executor;
    private volatile boolean abandoning;
    private volatile Thread loopThread;

    public ClaimLoop(TaskStore store, TaskRunner runner, String workerId, Settings settings) {
        this.store = store;
        this.runner = runner;
        this.workerId = workerId;
        this.settings = settings;
        this.slots = new Semaphore(settings.concurrency());
        this.executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("task-" + workerId + "-", 0)
                .factory());
    }

    public synchronized void start() {
        if (loopThread != null) {
            throw new IllegalStateException("claim loop already started");
        }
        loopThread = Thread.ofVirtual().name("claim-loop-" + workerId).start(this::loop);
        log.info("Claim loop started for worker {} (concurrency {}, lease {})", workerId, settings.concurrency(),
                settings.leaseDuration());
    }

    public boolean isRunning() {
        return loopThread != null && stopSignal.getCount() > 0;
    }

    private boolean stopping() {
        return stopSignal.getCount() == 0;
    }

    private void loop() {
        long idleMillis = settings.pollInterval().toMillis();
        while (!stopping()) {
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
            try {
                claimed = store.claim(workerId, free, settings.leaseDuration());
            } catch (RuntimeException e) {
                slots.release(free);
                log.warn("Claim failed for worker {}: {}", workerId, e.getMessage());
                idleMillis = idle(idleMillis);
                continue;
            }
            slots.release(free - claimed.size());
            for (ClaimedTask task : claimed) {
                executor.execute(() -> execute(task));
            }
            if (claimed.isEmpty()) {
                idleMillis = idle(idleMillis);
            } else {
                idleMillis = settings.pollInterval().toMillis();
            }
        }
    }

    private void execute(ClaimedTask task) {
        try {
            runner.run(task, () -> abandoning);
        } catch (RuntimeException e) {
            log.error("Unexpected error while running task {} ({})", task.id(), task.taskKey(), e);
        } finally {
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
