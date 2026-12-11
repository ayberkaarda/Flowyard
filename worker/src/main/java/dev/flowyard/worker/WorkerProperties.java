package dev.flowyard.worker;

import dev.flowyard.worker.exec.ClaimLoop;
import dev.flowyard.worker.exec.ClaimPolicy;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Worker settings.
 *
 * @param id explicit worker id; when blank, one is derived from the host name and process id
 * @param enabled whether the claim loop starts with the application
 * @param concurrency maximum tasks executed at once (each on its own virtual thread)
 * @param pollInterval wait before polling again after an empty claim; doubles while idle
 * @param maxPollInterval upper bound for the idle backoff
 * @param leaseDuration how long a claim or a heartbeat keeps the lease ({@code lease_until = now() + leaseDuration})
 * @param heartbeatInterval how often a running task renews its lease; must be shorter than half of {@code leaseDuration}
 * @param shutdownGrace how long in-flight tasks may run after shutdown starts before their leases are released
 * @param randomSeed optional seed for the random source of {@code fail.randomly} (reproducible failures)
 * @param claimPolicy {@code fair} (weighted fair share between tenants, ADR 0010) or {@code fifo} (oldest first)
 * @param claimSlack rows a fair claim reads per chosen lane beyond its quota
 * @param claimMaxTenants tenants whose lanes one fair claim walks, from a rotating start
 * @param claimRecheck how long a worker claims with the plain statement after a fair claim saw a single open lane
 */
@ConfigurationProperties(prefix = "flowyard.worker")
public record WorkerProperties(
        String id,
        @DefaultValue("true") boolean enabled,
        @DefaultValue("8") int concurrency,
        @DefaultValue("200ms") Duration pollInterval,
        @DefaultValue("2s") Duration maxPollInterval,
        @DefaultValue("30s") Duration leaseDuration,
        @DefaultValue("10s") Duration heartbeatInterval,
        @DefaultValue("20s") Duration shutdownGrace,
        Long randomSeed,
        @DefaultValue("fair") ClaimPolicy claimPolicy,
        @DefaultValue("16") int claimSlack,
        @DefaultValue("32") int claimMaxTenants,
        @DefaultValue("100ms") Duration claimRecheck) {

    public WorkerProperties {
        if (claimPolicy == null) {
            claimPolicy = ClaimPolicy.FAIR;
        }
        if (claimRecheck == null) {
            claimRecheck = ClaimLoop.DEFAULT_CLAIM_RECHECK;
        }
        if (claimRecheck.isNegative()) {
            throw new IllegalArgumentException("flowyard.worker.claim-recheck must not be negative");
        }
        if (claimSlack < 0 || claimSlack > 1000) {
            throw new IllegalArgumentException("flowyard.worker.claim-slack must be between 0 and 1000");
        }
        if (claimMaxTenants < 1 || claimMaxTenants > 10_000) {
            throw new IllegalArgumentException("flowyard.worker.claim-max-tenants must be between 1 and 10000");
        }
        if (concurrency < 1) {
            throw new IllegalArgumentException("flowyard.worker.concurrency must be at least 1");
        }
        if (pollInterval.isNegative() || pollInterval.isZero() || maxPollInterval.compareTo(pollInterval) < 0) {
            throw new IllegalArgumentException("flowyard.worker poll intervals must be positive and max >= initial");
        }
        if (heartbeatInterval.isNegative() || heartbeatInterval.isZero()
                || heartbeatInterval.multipliedBy(2).compareTo(leaseDuration) >= 0) {
            throw new IllegalArgumentException("flowyard.worker.heartbeat-interval (" + heartbeatInterval
                    + ") must be positive and shorter than half of lease-duration (" + leaseDuration + ")");
        }
    }

    /** Database connections the worker needs at most: a heartbeat and a handler log write per slot, plus the claim. */
    public int requiredPoolSize() {
        return 2 * concurrency + 1;
    }

    /** Defaults with the given id; convenient for tests. */
    public static WorkerProperties withId(String id) {
        return new WorkerProperties(id, true, 8, Duration.ofMillis(200), Duration.ofSeconds(2),
                Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(20), null, ClaimPolicy.FAIR,
                ClaimLoop.DEFAULT_CLAIM_SLACK, ClaimLoop.DEFAULT_CLAIM_MAX_TENANTS, ClaimLoop.DEFAULT_CLAIM_RECHECK);
    }
}
