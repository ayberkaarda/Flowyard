package dev.flowyard.api.trigger;

import dev.flowyard.api.leader.LeaderProperties;
import dev.flowyard.api.workflow.LimitsProperties;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Cron and webhook triggers ({@code flowyard.triggers.*}, ADR 0008).
 *
 * @param enabled                 {@code false}: no loops, {@code /triggers*} and {@code /hooks/*} answer 404, rows are
 *                                kept
 * @param pollInterval            pause between two passes of the leader's schedule loop
 * @param misfireThreshold        a slot older than this when the leader looks at it is missed (handled by policy)
 * @param minCronInterval         smallest interval between two slots an expression may have
 * @param firingStatementTimeout  {@code statement_timeout} of a firing transaction
 * @param firingIdleTimeout       {@code idle_in_transaction_session_timeout} of a firing transaction
 * @param firingLockTimeout       {@code lock_timeout} of fire-now, webhooks and edits (503 when exceeded)
 * @param maxTriggers             triggers that may exist
 * @param historyRetention        firing rows older than this are pruned (outside the protected window)
 * @param historyMaxPerTrigger    firing rows kept per trigger (outside the protected window)
 * @param historyCleanupInterval  pause between two passes of the leader's history loop
 * @param secretKey               base64 of 32 random bytes wrapping the webhook secrets; unset disables webhooks
 * @param secretKeyPrevious       the key before a key rotation, still accepted for decryption
 * @param webhook                 webhook settings
 */
@ConfigurationProperties(prefix = "flowyard.triggers")
public record TriggerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("1s") Duration pollInterval,
        @DefaultValue("60s") Duration misfireThreshold,
        @DefaultValue("10s") Duration minCronInterval,
        @DefaultValue("10s") Duration firingStatementTimeout,
        @DefaultValue("5s") Duration firingIdleTimeout,
        @DefaultValue("2s") Duration firingLockTimeout,
        @DefaultValue("1000") int maxTriggers,
        @DefaultValue("30d") Duration historyRetention,
        @DefaultValue("1000") int historyMaxPerTrigger,
        @DefaultValue("10m") Duration historyCleanupInterval,
        String secretKey,
        String secretKeyPrevious,
        @DefaultValue Webhook webhook) {

    /**
     * @param maxBodyBytes              largest webhook body
     * @param timestampTolerance        accepted distance between the signed timestamp and the database clock
     * @param defaultRateLimitPerMinute {@code rateLimitPerMinute} of a webhook trigger created without one
     * @param preauthPerSecond          per-replica, per-trigger request rate before the body is read (burst 2x)
     * @param preauthGlobalPerSecond    per-replica request rate over all triggers before the body is read
     * @param secretRotationGrace       how long the previous secret stays valid after a rotation
     * @param secretCacheTtl            lifetime of a decrypted secret in the per-replica cache
     */
    public record Webhook(
            @DefaultValue("65536") int maxBodyBytes,
            @DefaultValue("5m") Duration timestampTolerance,
            @DefaultValue("60") int defaultRateLimitPerMinute,
            @DefaultValue("20") int preauthPerSecond,
            @DefaultValue("200") int preauthGlobalPerSecond,
            @DefaultValue("24h") Duration secretRotationGrace,
            @DefaultValue("5s") Duration secretCacheTtl) {

        public static Webhook defaults() {
            return new Webhook(65536, Duration.ofMinutes(5), 60, 20, 200, Duration.ofHours(24),
                    Duration.ofSeconds(5));
        }
    }

    /** Default settings without keys (webhooks unavailable). */
    public static TriggerProperties defaults() {
        return new TriggerProperties(true, Duration.ofSeconds(1), Duration.ofSeconds(60), Duration.ofSeconds(10),
                Duration.ofSeconds(10), Duration.ofSeconds(5), Duration.ofSeconds(2), 1000, Duration.ofDays(30), 1000,
                Duration.ofMinutes(10), null, null, Webhook.defaults());
    }

    public TriggerProperties withSecretKeys(String current, String previous) {
        return new TriggerProperties(enabled, pollInterval, misfireThreshold, minCronInterval, firingStatementTimeout,
                firingIdleTimeout, firingLockTimeout, maxTriggers, historyRetention, historyMaxPerTrigger,
                historyCleanupInterval, current, previous, webhook);
    }

    /**
     * Rows younger than this are never pruned: a signed request can still be presented within
     * {@code 2 x timestamp-tolerance} (with its dedupe receipt), and the rate limit counts the last minute.
     */
    public Duration protectedWindow() {
        return webhook.timestampTolerance().multipliedBy(2).plusMinutes(1);
    }

    /**
     * The bound of ADR 0008 "Timing guarantee": a slot processed within {@code misfire-threshold} after a failover is
     * never missed.
     */
    public Duration minimumMisfireThreshold(LeaderProperties leader) {
        return leader.sessionTimeout().plus(leader.acquireInterval()).plus(firingStatementTimeout)
                .plus(firingIdleTimeout).plus(pollInterval.multipliedBy(2)).plusSeconds(10);
    }

    /** Refuses a configuration that breaks a guarantee of ADR 0008; the message names the setting. */
    public void validate(LeaderProperties leader, LimitsProperties limits) {
        if (pollInterval.compareTo(Duration.ofMillis(200)) < 0) {
            throw new IllegalStateException("flowyard.triggers.poll-interval must be at least 200ms");
        }
        Duration bound = minimumMisfireThreshold(leader);
        if (misfireThreshold.compareTo(bound) < 0) {
            throw new IllegalStateException("flowyard.triggers.misfire-threshold must be at least session-timeout + "
                    + "acquire-interval + firing-statement-timeout + firing-idle-timeout + 2 x poll-interval + 10s ("
                    + bound.toMillis() + " ms with the current settings)");
        }
        if (minCronInterval.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalStateException("flowyard.triggers.min-cron-interval must be at least 1s");
        }
        if (firingIdleTimeout.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalStateException("flowyard.triggers.firing-idle-timeout must be at least 1s");
        }
        // The values PostgreSQL receives are whole milliseconds (SET LOCAL ... = <ms>), and 0 means "no timeout":
        // validate those, not the configured durations.
        long statementMillis = firingStatementTimeout.toMillis();
        long lockMillis = firingLockTimeout.toMillis();
        if (statementMillis < 1 || statementMillis > Integer.MAX_VALUE
                || firingIdleTimeout.toMillis() > Integer.MAX_VALUE) {
            throw new IllegalStateException("flowyard.triggers.firing-statement-timeout and firing-idle-timeout must "
                    + "be between 1ms and " + Integer.MAX_VALUE + "ms");
        }
        if (lockMillis < 1 || lockMillis >= statementMillis) {
            throw new IllegalStateException("flowyard.triggers.firing-lock-timeout must be at least 1ms and below "
                    + "firing-statement-timeout, in whole milliseconds");
        }
        if (maxTriggers < 1) {
            throw new IllegalStateException("flowyard.triggers.max-triggers must be at least 1");
        }
        if (historyRetention.compareTo(protectedWindow()) < 0) {
            throw new IllegalStateException("flowyard.triggers.history-retention must be at least 2 x "
                    + "webhook.timestamp-tolerance + 1 min (" + protectedWindow().toMinutes() + " min)");
        }
        if (historyMaxPerTrigger < 1) {
            throw new IllegalStateException("flowyard.triggers.history-max-per-trigger must be at least 1");
        }
        if (historyCleanupInterval.isNegative() || historyCleanupInterval.isZero()) {
            throw new IllegalStateException("flowyard.triggers.history-cleanup-interval must be positive");
        }
        if (webhook.maxBodyBytes() < 1 || webhook.maxBodyBytes() > limits.maxBodyBytes()) {
            throw new IllegalStateException("flowyard.triggers.webhook.max-body-bytes must be between 1 and "
                    + "flowyard.limits.max-body-bytes (" + limits.maxBodyBytes() + ")");
        }
        if (webhook.timestampTolerance().compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalStateException("flowyard.triggers.webhook.timestamp-tolerance must be at least 1s");
        }
        if (webhook.defaultRateLimitPerMinute() < 1 || webhook.defaultRateLimitPerMinute() > 600) {
            throw new IllegalStateException(
                    "flowyard.triggers.webhook.default-rate-limit-per-minute must be between 1 and 600");
        }
        if (webhook.preauthPerSecond() < 1 || webhook.preauthGlobalPerSecond() < 1) {
            throw new IllegalStateException("flowyard.triggers.webhook.preauth-per-second and "
                    + "preauth-global-per-second must be at least 1");
        }
        if (webhook.secretRotationGrace().isNegative()) {
            throw new IllegalStateException("flowyard.triggers.webhook.secret-rotation-grace must not be negative");
        }
        if (webhook.secretCacheTtl().isNegative()) {
            throw new IllegalStateException("flowyard.triggers.webhook.secret-cache-ttl must not be negative");
        }
        SecretBox.parseKey(secretKey, "FLOWYARD_TRIGGERS_SECRET_KEY");
        SecretBox.parseKey(secretKeyPrevious, "FLOWYARD_TRIGGERS_SECRET_KEY_PREVIOUS");
    }

    /** True when a (non-blank) secret key is configured. */
    public boolean hasSecretKey() {
        return secretKey != null && !secretKey.isBlank();
    }
}
