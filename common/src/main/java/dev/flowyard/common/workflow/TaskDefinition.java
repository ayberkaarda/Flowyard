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
 * @param fanOut           makes this entry a fan-out template (ADR 0006): no task of its own, one child per item of
 *                         the source task's output; null for an ordinary task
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
        Integer timeoutMillis,
        FanOut fanOut) {

    public static final int DEFAULT_MAX_ATTEMPTS = 3;
    public static final int MAX_ATTEMPTS_LIMIT = 100;

    public static final int DEFAULT_BACKOFF_MILLIS = 1_000;
    public static final int DEFAULT_MAX_BACKOFF_MILLIS = 60_000;
    /** Upper limit of {@code backoffMillis} and {@code maxBackoffMillis}: one hour. */
    public static final int BACKOFF_LIMIT_MILLIS = 3_600_000;

    public static final int DEFAULT_TIMEOUT_MILLIS = 3_600_000;
    /** Upper limit of {@code timeoutMillis}: one day. */
    public static final int TIMEOUT_LIMIT_MILLIS = 86_400_000;

    /** Ordinary task (no fan-out). */
    public TaskDefinition(String key, String handler, List<String> dependsOn, Object input, Integer maxAttempts,
            String idempotencyKey, Integer backoffMillis, Integer maxBackoffMillis, Integer timeoutMillis) {
        this(key, handler, dependsOn, input, maxAttempts, idempotencyKey, backoffMillis, maxBackoffMillis,
                timeoutMillis, null);
    }

    /** Definition without retry settings (defaults apply). */
    public TaskDefinition(String key, String handler, List<String> dependsOn, Object input, Integer maxAttempts,
            String idempotencyKey) {
        this(key, handler, dependsOn, input, maxAttempts, idempotencyKey, null, null, null, null);
    }

    /** Dependencies, never null. */
    public List<String> dependencies() {
        return dependsOn == null ? List.of() : dependsOn;
    }

    /** Whether this entry is a fan-out template rather than an ordinary task (not a bean getter: never serialized). */
    public boolean hasFanOut() {
        return fanOut != null;
    }

    /** Copy with defaults applied, the fan-out's {@code maxItems} defaulting to {@link FanOut#DEFAULT_MAX_ITEMS}. */
    public TaskDefinition normalized() {
        return normalized(FanOut.DEFAULT_MAX_ITEMS);
    }

    /**
     * Copy with defaults applied: empty dependency list, default attempt count, backoff and timeout, and for a
     * fan-out its {@code path} and {@code maxItems} (default {@link FanOut#DEFAULT_MAX_ITEMS}, or
     * {@code maxFanOutItems} when lower).
     */
    public TaskDefinition normalized(int maxFanOutItems) {
        return new TaskDefinition(key, handler, List.copyOf(dependencies()), input,
                maxAttempts == null ? DEFAULT_MAX_ATTEMPTS : maxAttempts, idempotencyKey,
                backoffMillis == null ? DEFAULT_BACKOFF_MILLIS : backoffMillis,
                maxBackoffMillis == null ? DEFAULT_MAX_BACKOFF_MILLIS : maxBackoffMillis,
                timeoutMillis == null ? DEFAULT_TIMEOUT_MILLIS : timeoutMillis,
                fanOut == null ? null : fanOut.normalized(maxFanOutItems));
    }
}
