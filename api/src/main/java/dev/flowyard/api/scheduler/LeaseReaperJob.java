package dev.flowyard.api.scheduler;

import dev.flowyard.common.execution.LeaseReaper;
import dev.flowyard.common.execution.LeaseReaper.Reaped;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the {@link LeaseReaper} every {@code flowyard.scheduler.reaper-interval} (default 5 s). A crashed worker's
 * task is therefore back in the queue at most one lease duration plus one reaper interval after the worker's last
 * heartbeat (plus its retry backoff). Single instance for now: two API instances would both reap, which is safe
 * (every reclaim is fenced and re-checked under lock) but redundant.
 */
@Component
@ConditionalOnProperty(prefix = "flowyard.scheduler", name = "enabled", havingValue = "true", matchIfMissing = true)
public class LeaseReaperJob {

    private static final Logger log = LoggerFactory.getLogger(LeaseReaperJob.class);

    private final LeaseReaper reaper;
    private final Counter reclaimed;

    public LeaseReaperJob(LeaseReaper reaper, MeterRegistry registry) {
        this.reaper = reaper;
        this.reclaimed = Counter.builder("flowyard.reaper.reclaimed")
                .description("Expired leases reclaimed by the lease reaper (retried or dead-lettered)")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${flowyard.scheduler.reaper-interval:5s}",
            initialDelayString = "${flowyard.scheduler.reaper-interval:5s}")
    void scheduledReap() {
        try {
            Reaped reaped = reaper.reap();
            reclaimed.increment(reaped.total());
            if (reaped.total() > 0) {
                log.info("Reaper reclaimed {} expired leases: {} scheduled for retry, {} dead-lettered",
                        reaped.total(), reaped.retried(), reaped.dead());
            }
            if (reaped.failed() > 0) {
                log.warn("Reaper could not reclaim {} expired leases this pass; retrying next pass", reaped.failed());
            }
        } catch (RuntimeException e) {
            log.warn("Reaper pass failed: {}", e.getMessage());
        }
    }
}
