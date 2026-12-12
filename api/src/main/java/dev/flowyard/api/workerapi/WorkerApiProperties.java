package dev.flowyard.api.workerapi;

import dev.flowyard.worker.exec.ClaimLoop;
import dev.flowyard.worker.exec.ClaimPolicy;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The worker API for remote workers ({@code flowyard.worker-api.*}, ADR 0012).
 *
 * @param enabled                   serve the worker API on its own connector
 * @param port                      the worker API's port (0: a random free port, for tests)
 * @param address                   the address the worker connector binds to
 * @param dbPoolSize                connections of the worker API's own pool
 * @param connectionTimeout         how long a call waits for a pooled connection before {@code 503}
 * @param leaseDuration             the lease every claim and renewal writes
 * @param heartbeatInterval         how often workers renew; also the grace of a late {@code complete}
 * @param pollInterval              the workers' idle claim backoff start ({@code pollMillis})
 * @param maxPollInterval           the workers' idle claim backoff bound ({@code maxPollMillis})
 * @param maxClaimBatch             tasks one claim may return and a session's largest concurrency
 * @param maxOutputBytes            body limit of {@code complete} and {@code fail}
 * @param maxRequestBytes           body limit of every other call
 * @param maxLogLinesPerCall        task log lines in one call
 * @param maxLogMessageChars        characters of one task log line
 * @param maxLogLinesPerAttempt     task log lines of one attempt, counted per replica
 * @param maxLogLinesPerSecond      task log lines per credential and second, per replica, beyond the first 10 of
 *                                  each attempt
 * @param requestsPerSecond         calls per credential and second, per replica, on top of one per lease the
 *                                  credential may hold (burst 2x); calls that recorded an outcome, or claimed
 *                                  tasks without reconciling, do not count
 * @param maxAuthFailuresPerSecond  failed authentications per second and replica before they are delayed
 * @param maxAuthDelayed            failed authentications delayed at once before they are refused with 429
 * @param maxLargeBodies            requests with a body over 64 KiB read at once on this replica, and fan-in reads
 *                                  answered at once on it, each a separate budget (429 beyond); per replica, not per
 *                                  credential
 * @param maxConnections            connections the worker connector accepts
 * @param bootstrapToken            a full worker credential inserted at startup when its name is free (compose, CI)
 * @param claimPolicy               the claim policy; the Java workers' default
 * @param claimSlack                fair claim slack; the Java workers' default
 * @param claimMaxTenants           tenants one fair claim walks; the Java workers' default
 * @param claimRecheck              plain-mode recheck; the Java workers' default
 */
@ConfigurationProperties(prefix = "flowyard.worker-api")
public record WorkerApiProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("8082") int port,
        @DefaultValue("127.0.0.1") String address,
        @DefaultValue("8") int dbPoolSize,
        @DefaultValue("2s") Duration connectionTimeout,
        @DefaultValue("30s") Duration leaseDuration,
        @DefaultValue("10s") Duration heartbeatInterval,
        @DefaultValue("200ms") Duration pollInterval,
        @DefaultValue("2s") Duration maxPollInterval,
        @DefaultValue("32") int maxClaimBatch,
        @DefaultValue("4194304") int maxOutputBytes,
        @DefaultValue("1048576") int maxRequestBytes,
        @DefaultValue("100") int maxLogLinesPerCall,
        @DefaultValue("4000") int maxLogMessageChars,
        @DefaultValue("10000") int maxLogLinesPerAttempt,
        @DefaultValue("1000") int maxLogLinesPerSecond,
        @DefaultValue("200") int requestsPerSecond,
        @DefaultValue("200") int maxAuthFailuresPerSecond,
        @DefaultValue("100") int maxAuthDelayed,
        @DefaultValue("4") int maxLargeBodies,
        @DefaultValue("512") int maxConnections,
        String bootstrapToken,
        @DefaultValue("fair") ClaimPolicy claimPolicy,
        @DefaultValue("16") int claimSlack,
        @DefaultValue("32") int claimMaxTenants,
        @DefaultValue("100ms") Duration claimRecheck) {

    /** The public development value of {@code FLOWYARD_WORKER_API_BOOTSTRAP_TOKEN} in docker-compose.yml. */
    public static final String COMPOSE_DEFAULT_TOKEN = "fyw_compose_flowyard-local-dev-worker-token-change-me";

    public WorkerApiProperties {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("flowyard.worker-api.port must be between 0 and 65535");
        }
        if (dbPoolSize < 1) {
            throw new IllegalArgumentException("flowyard.worker-api.db-pool-size must be at least 1");
        }
        if (heartbeatInterval.isNegative() || heartbeatInterval.isZero()
                || heartbeatInterval.multipliedBy(2).compareTo(leaseDuration) >= 0) {
            throw new IllegalArgumentException("flowyard.worker-api.heartbeat-interval must be positive and shorter "
                    + "than half of lease-duration");
        }
        if (pollInterval.isNegative() || pollInterval.isZero() || maxPollInterval.compareTo(pollInterval) < 0) {
            throw new IllegalArgumentException("flowyard.worker-api poll intervals must be positive and max >= initial");
        }
        if (maxClaimBatch < 1 || maxClaimBatch > 1000) {
            throw new IllegalArgumentException("flowyard.worker-api.max-claim-batch must be between 1 and 1000");
        }
        if (maxLogLinesPerCall < 1 || maxLogMessageChars < 1 || maxLogLinesPerAttempt < 1 || maxLogLinesPerSecond < 1
                || requestsPerSecond < 1 || maxAuthFailuresPerSecond < 1 || maxAuthDelayed < 0) {
            throw new IllegalArgumentException("flowyard.worker-api limits must be positive");
        }
        if (maxLargeBodies < 1 || maxConnections < 1) {
            throw new IllegalArgumentException("flowyard.worker-api.max-large-bodies and max-connections must be "
                    + "positive");
        }
        if (claimSlack < 0 || claimMaxTenants < 1) {
            throw new IllegalArgumentException("flowyard.worker-api claim settings are out of range");
        }
    }

    /** Whether the bootstrap token is the public compose default. */
    public boolean usesDefaultBootstrapToken() {
        return COMPOSE_DEFAULT_TOKEN.equals(bootstrapToken);
    }

    /** Whether the claim settings differ from the Java workers' defaults (one fleet should have one fair order). */
    public boolean claimSettingsDiffer() {
        return claimPolicy != ClaimPolicy.FAIR || claimSlack != ClaimLoop.DEFAULT_CLAIM_SLACK
                || claimMaxTenants != ClaimLoop.DEFAULT_CLAIM_MAX_TENANTS
                || !ClaimLoop.DEFAULT_CLAIM_RECHECK.equals(claimRecheck);
    }

    /** How long a session lives without a heartbeat. */
    public Duration sessionExpiry() {
        return heartbeatInterval.multipliedBy(3);
    }
}
