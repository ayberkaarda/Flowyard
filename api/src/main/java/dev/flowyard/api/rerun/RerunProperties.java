package dev.flowyard.api.rerun;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Re-run from a node ({@code flowyard.rerun.*}, ADR 0009).
 *
 * @param enabled          {@code false}: both re-run routes answer 404
 * @param statementTimeout {@code statement_timeout} of the re-run transaction
 * @param lockTimeout      {@code lock_timeout} of the re-run transaction (503 when exceeded)
 */
@ConfigurationProperties(prefix = "flowyard.rerun")
public record RerunProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10s") Duration statementTimeout,
        @DefaultValue("2s") Duration lockTimeout) {

    public void validate() {
        if (!statementTimeout.isPositive() || !lockTimeout.isPositive()) {
            throw new IllegalStateException("flowyard.rerun.statement-timeout and lock-timeout must be positive");
        }
    }
}
