package dev.flowyard.api.leader;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Leader election of the control plane ({@code flowyard.leader.*}, ADR 0007).
 *
 * @param enabled         {@code false} replaces the election by a constant term (one replica only: for deployments
 *                        that cannot hold a session, such as a transaction-mode connection pooler)
 * @param acquireInterval how often a standby tries to take the leader lock
 * @param probeInterval   how often the leader proves its session (and the lock) with a probe
 * @param demoteAfter     the leader stops acting this long after the send time of its last successful probe
 * @param sessionTimeout  {@code idle_session_timeout} of the election connection: the server ends a silent session,
 *                        which releases the lock
 */
@ConfigurationProperties(prefix = "flowyard.leader")
public record LeaderProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("1s") Duration acquireInterval,
        @DefaultValue("1s") Duration probeInterval,
        @DefaultValue("4s") Duration demoteAfter,
        @DefaultValue("6s") Duration sessionTimeout) {

    public LeaderProperties {
        if (probeInterval.compareTo(Duration.ofMillis(200)) < 0) {
            throw new IllegalArgumentException("flowyard.leader.probe-interval must be at least 200ms");
        }
        if (demoteAfter.compareTo(probeInterval.multipliedBy(2).plusSeconds(1)) < 0) {
            throw new IllegalArgumentException(
                    "flowyard.leader.demote-after must be at least 2 x probe-interval + 1s");
        }
        if (sessionTimeout.compareTo(demoteAfter.plusSeconds(1)) < 0) {
            // The leader must stand down before the server can release its lock to someone else.
            throw new IllegalArgumentException("flowyard.leader.session-timeout must be at least demote-after + 1s");
        }
        if (acquireInterval.isNegative() || acquireInterval.isZero() || acquireInterval.compareTo(sessionTimeout) >= 0) {
            // A standby's session must not go idle long enough for the server to end it.
            throw new IllegalArgumentException(
                    "flowyard.leader.acquire-interval must be positive and below session-timeout");
        }
    }

    /** Default timing (ADR 0007). */
    public static LeaderProperties defaults() {
        return new LeaderProperties(true, Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(4),
                Duration.ofSeconds(6));
    }

    /**
     * Socket timeout of the election connection, whole seconds: {@code floor(demote-after - probe-interval)}, at
     * least 1. A probe that hangs longer fails, so a leader cut off from the database notices before its deadline.
     */
    public int socketTimeoutSeconds() {
        return (int) Math.max(1, demoteAfter.minus(probeInterval).toSeconds());
    }
}
