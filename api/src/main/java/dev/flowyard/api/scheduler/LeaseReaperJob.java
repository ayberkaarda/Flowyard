package dev.flowyard.api.scheduler;

import dev.flowyard.api.leader.LeaderTask;
import dev.flowyard.common.execution.LeaseReaper;
import dev.flowyard.common.execution.LeaseReaper.Reaped;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Runs the {@link LeaseReaper} every {@code flowyard.scheduler.reaper-interval} (default 5 s) on the control-plane
 * leader only ({@link dev.flowyard.api.leader.LeaderJobs}, ADR 0007). A crashed worker's task is therefore back in the
 * queue at most one lease duration plus one reaper interval plus the leader handover time after the worker's last
 * heartbeat (plus its retry backoff). Two replicas reaping at once (an overlap of terms) stay correct: every reclaim
 * is fenced by the lease token and re-checked under the row lock.
 */
@Component
@ConditionalOnProperty(prefix = "flowyard.scheduler", name = "enabled", havingValue = "true", matchIfMissing = true)
public class LeaseReaperJob implements LeaderTask {

    public static final String LOOP = "reaper";

    private static final Logger log = LoggerFactory.getLogger(LeaseReaperJob.class);

    private final LeaseReaper reaper;
    private final Counter reclaimed;
    private final Duration interval;

    public LeaseReaperJob(LeaseReaper reaper, MeterRegistry registry,
            @Value("${flowyard.scheduler.reaper-interval:5s}") Duration interval) {
        this.reaper = reaper;
        this.interval = interval;
        this.reclaimed = Counter.builder("flowyard.reaper.reclaimed")
                .description("Expired leases reclaimed by the lease reaper (retried or dead-lettered)")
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
        Reaped reaped = reaper.reap(proceed);
        reclaimed.increment(reaped.total());
        if (reaped.total() > 0) {
            log.info("Reaper reclaimed {} expired leases: {} scheduled for retry, {} dead-lettered",
                    reaped.total(), reaped.retried(), reaped.dead());
        }
        if (reaped.failed() > 0) {
            log.warn("Reaper could not reclaim {} expired leases this pass; retrying next pass", reaped.failed());
        }
    }
}
