package dev.flowyard.common.workflow;

import java.util.List;

/**
 * One task of a workflow definition.
 *
 * @param key              unique key of the task within the workflow
 * @param handler          name of the handler that executes the task
 * @param dependsOn        keys of the tasks that must succeed before this one becomes ready; may be null
 * @param input            arbitrary JSON value handed to the handler; may be null
 * @param maxAttempts      attempts before the task is dead-lettered; null means {@link #DEFAULT_MAX_ATTEMPTS}
 * @param idempotencyKey   key template, see {@link IdempotencyKeys}; null means
 *                         {@link IdempotencyKeys#DEFAULT_TEMPLATE}
 * @param backoffMillis    base of the retry backoff; null means {@link #DEFAULT_BACKOFF_MILLIS}
 * @param maxBackoffMillis cap of the retry backoff; null means {@link #DEFAULT_MAX_BACKOFF_MILLIS}
 * @param timeoutMillis    how long one attempt may run before it fails; null means {@link #DEFAULT_TIMEOUT_MILLIS}
 */
public record TaskDefinition(
        String key,
        String handler,
        List<String> dependsOn,
        Object input,
        Integer maxAttempts,
        String idempotencyKey,
        Integer backoffMillis,
        Integer maxBackoffMillis,
        Integer timeoutMillis) {

    public static final int DEFAULT_MAX_ATTEMPTS = 3;
    public static final int MAX_ATTEMPTS_LIMIT = 100;

    public static final int DEFAULT_BACKOFF_MILLIS = 1_000;
    public static final int DEFAULT_MAX_BACKOFF_MILLIS = 60_000;
    /** Upper limit of {@code backoffMillis} and {@code maxBackoffMillis}: one hour. */
    public static final int BACKOFF_LIMIT_MILLIS = 3_600_000;

    public static final int DEFAULT_TIMEOUT_MILLIS = 3_600_000;
    /** Upper limit of {@code timeoutMillis}: one day. */
    public static final int TIMEOUT_LIMIT_MILLIS = 86_400_000;

    /** Definition without retry settings (defaults apply). */
    public TaskDefinition(String key, String handler, List<String> dependsOn, Object input, Integer maxAttempts,
            String idempotencyKey) {
        this(key, handler, dependsOn, input, maxAttempts, idempotencyKey, null, null, null);
    }

    /** Dependencies, never null. */
    public List<String> dependencies() {
        return dependsOn == null ? List.of() : dependsOn;
    }

    /** Copy with defaults applied: empty dependency list, default attempt count, backoff and timeout. */
    public TaskDefinition normalized() {
        return new TaskDefinition(key, handler, List.copyOf(dependencies()), input,
                maxAttempts == null ? DEFAULT_MAX_ATTEMPTS : maxAttempts, idempotencyKey,
                backoffMillis == null ? DEFAULT_BACKOFF_MILLIS : backoffMillis,
                maxBackoffMillis == null ? DEFAULT_MAX_BACKOFF_MILLIS : maxBackoffMillis,
                timeoutMillis == null ? DEFAULT_TIMEOUT_MILLIS : timeoutMillis);
    }
}
