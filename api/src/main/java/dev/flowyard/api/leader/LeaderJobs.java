package dev.flowyard.api.leader;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.TaskScheduler;

/**
 * Runs the leader-only loops ({@link LeaderTask}) while this replica leads: each loop is scheduled with a fixed
 * delay when a term begins, first pass at once, and cancelled without interruption when it ends. Every pass checks
 * the term before it starts and the task checks it before every unit, so a replica whose term stopped being current
 * (by its clock, before the loss is even noticed) does no further work.
 */
public class LeaderJobs implements LeaderListener {

    private static final Logger log = LoggerFactory.getLogger(LeaderJobs.class);

    private final TaskScheduler scheduler;
    private final List<LeaderTask> tasks;
    private final LoopPasses passes;
    private final List<ScheduledFuture<?>> scheduled = new ArrayList<>();
    private Term scheduledFor;

    public LeaderJobs(TaskScheduler scheduler, List<LeaderTask> tasks, LoopPasses passes) {
        this.scheduler = scheduler;
        this.tasks = List.copyOf(tasks);
        this.passes = passes;
    }

    public List<LeaderTask> tasks() {
        return tasks;
    }

    @Override
    public synchronized void onAcquired(Term term) {
        cancel();
        scheduledFor = term;
        for (LeaderTask task : tasks) {
            task.termStarted(term);
            scheduled.add(scheduler.scheduleWithFixedDelay(() -> runPass(task, term), Instant.now(),
                    task.interval()));
        }
    }

    @Override
    public synchronized void onLost(Term term, LossReason reason) {
        if (scheduledFor != term) {
            return;
        }
        cancel();
        for (LeaderTask task : tasks) {
            task.termEnded(term);
        }
        scheduledFor = null;
    }

    private void cancel() {
        scheduled.forEach(future -> future.cancel(false));
        scheduled.clear();
    }

    void runPass(LeaderTask task, Term term) {
        if (!term.isCurrent()) {
            return;
        }
        try {
            task.pass(term::isCurrent);
            if (term.isCurrent()) {
                passes.passed(task.loopName());
            }
        } catch (RuntimeException e) {
            log.warn("Leader loop {} failed: {}", task.loopName(), e.getMessage());
        }
    }
}
