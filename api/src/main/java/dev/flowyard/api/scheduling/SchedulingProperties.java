package dev.flowyard.api.scheduling;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of the scheduling sampler and overview (ADR 0010).
 *
 * @param sampleInterval    interval of the leader-only sampler
 * @param sampleRetention   samples older than this are deleted
 * @param readyCountCap     cap of the available and delayed counts per tenant (and per lane) in a sample
 * @param metricsMaxTenants tenants exported with their own gauge series; the rest are summed as {@code _other}
 */
@ConfigurationProperties(prefix = "flowyard.scheduling")
public record SchedulingProperties(
        @DefaultValue("5s") Duration sampleInterval,
        @DefaultValue("1h") Duration sampleRetention,
        @DefaultValue("10000") int readyCountCap,
        @DefaultValue("20") int metricsMaxTenants) {

    public SchedulingProperties {
        if (sampleInterval.isNegative() || sampleInterval.isZero()) {
            throw new IllegalArgumentException("flowyard.scheduling.sample-interval must be positive");
        }
        if (sampleRetention.compareTo(sampleInterval) < 0) {
            throw new IllegalArgumentException("flowyard.scheduling.sample-retention must be at least the interval");
        }
        if (readyCountCap < 1) {
            throw new IllegalArgumentException("flowyard.scheduling.ready-count-cap must be at least 1");
        }
        if (metricsMaxTenants < 0) {
            throw new IllegalArgumentException("flowyard.scheduling.metrics-max-tenants must not be negative");
        }
    }

    /** Defaults; convenient for tests. */
    public static SchedulingProperties defaults() {
        return new SchedulingProperties(Duration.ofSeconds(5), Duration.ofHours(1), 10_000, 20);
    }
}
