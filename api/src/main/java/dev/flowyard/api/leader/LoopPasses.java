package dev.flowyard.api.leader;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@code flowyard_leader_loop_last_pass_timestamp_seconds{loop}}: Unix time of the last finished pass of each
 * leader-only loop on this replica. A loop's series appears with its first pass. During a failover the peak of
 * {@code time() - max by (loop) (...)} is the time nobody did the work.
 */
public class LoopPasses {

    private final MeterRegistry registry;
    private final Map<String, AtomicLong> lastPassMillis = new ConcurrentHashMap<>();

    public LoopPasses(MeterRegistry registry) {
        this.registry = registry;
    }

    public void passed(String loop) {
        lastPassMillis.computeIfAbsent(loop, name -> {
            AtomicLong value = new AtomicLong();
            Gauge.builder("flowyard.leader.loop.last.pass.timestamp", value, v -> v.get() / 1000.0)
                    .description("Unix time of the last finished pass of a leader-only loop on this replica")
                    .baseUnit("seconds")
                    .tag("loop", name)
                    .register(registry);
            return value;
        }).set(System.currentTimeMillis());
    }

    /** Unix time in milliseconds of the loop's last pass, 0 if none. */
    public long lastPassMillis(String loop) {
        AtomicLong value = lastPassMillis.get(loop);
        return value == null ? 0 : value.get();
    }
}
