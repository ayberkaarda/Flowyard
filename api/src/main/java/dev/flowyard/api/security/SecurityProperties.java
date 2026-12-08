package dev.flowyard.api.security;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Operator authentication ({@code flowyard.security.*}).
 *
 * @param apiToken       the operator token every application route requires as {@code Authorization: Bearer};
 *                       environment variable {@code FLOWYARD_API_TOKEN}, at least 24 characters
 * @param allowAnonymous run without a token, every route open; only honoured when no token is configured
 * @param ticketTtl      lifetime of a single-use event stream ticket
 */
@ConfigurationProperties(prefix = "flowyard.security")
public record SecurityProperties(String apiToken, @DefaultValue("false") boolean allowAnonymous,
        @DefaultValue("30s") Duration ticketTtl) {

    public static final int MIN_TOKEN_LENGTH = 24;

    /** Whether requests must carry the token (fail closed: true unless anonymous access is explicit). */
    public boolean enforced() {
        return hasToken() || !allowAnonymous;
    }

    boolean hasToken() {
        return apiToken != null && !apiToken.isBlank();
    }

    /** Refuses a configuration that would leave the API unprotected by accident. */
    void validate() {
        if (hasToken()) {
            if (apiToken.length() < MIN_TOKEN_LENGTH) {
                throw new IllegalStateException("The operator token (FLOWYARD_API_TOKEN, flowyard.security.api-token)"
                        + " must be at least " + MIN_TOKEN_LENGTH + " characters long");
            }
            if (!apiToken.equals(apiToken.strip()) || apiToken.chars().anyMatch(c -> c <= ' ' || c == 127)) {
                throw new IllegalStateException("The operator token (FLOWYARD_API_TOKEN, flowyard.security.api-token)"
                        + " must not contain whitespace or control characters");
            }
        } else if (!allowAnonymous) {
            throw new IllegalStateException("No operator token configured: set FLOWYARD_API_TOKEN (at least "
                    + MIN_TOKEN_LENGTH + " characters), or set flowyard.security.allow-anonymous=true to run "
                    + "without authentication");
        }
        if (ticketTtl.isNegative() || ticketTtl.isZero()) {
            throw new IllegalStateException("flowyard.security.ticket-ttl must be positive");
        }
    }
}
