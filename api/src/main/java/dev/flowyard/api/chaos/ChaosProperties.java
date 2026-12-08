package dev.flowyard.api.chaos;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Chaos actions ({@code flowyard.chaos.*}, docs/chaos.md). Off by default.
 *
 * @param enabled        whether the chaos actions exist at all ({@code FLOWYARD_CHAOS_ENABLED}); when off, every
 *                       action is {@code 404} and {@code GET /chaos} reports {@code enabled: false}
 * @param minInterval    at least this long between two accepted actions (per API instance)
 * @param commandTtl     how long a kill command waits for its worker before it expires unused
 * @param workerLiveness a worker whose chaos poller reported within this window is live (and may be killed)
 */
@ConfigurationProperties(prefix = "flowyard.chaos")
public record ChaosProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("2s") Duration minInterval,
        @DefaultValue("30s") Duration commandTtl,
        @DefaultValue("15s") Duration workerLiveness) {

    /** Upper bound of a database stall; workers' leases (30 s) and socket timeouts (10 s) outlast it. */
    public static final int MAX_STALL_SECONDS = 15;

    public ChaosProperties {
        if (minInterval.isNegative()) {
            throw new IllegalArgumentException("flowyard.chaos.min-interval must not be negative");
        }
        if (commandTtl.isNegative() || commandTtl.isZero() || commandTtl.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("flowyard.chaos.command-ttl must be between 1 ms and 5 minutes");
        }
        if (workerLiveness.compareTo(Duration.ofSeconds(6)) < 0) {
            throw new IllegalArgumentException("flowyard.chaos.worker-liveness must be at least 6s (workers report "
                    + "every 5s)");
        }
    }
}
