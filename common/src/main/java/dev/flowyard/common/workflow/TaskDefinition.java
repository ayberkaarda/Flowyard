package dev.flowyard.common.workflow;

import java.util.List;

/**
 * One task of a workflow definition.
 *
 * @param key            unique key of the task within the workflow
 * @param handler        name of the handler that executes the task
 * @param dependsOn      keys of the tasks that must succeed before this one becomes ready; may be null
 * @param input          arbitrary JSON value handed to the handler; may be null
 * @param maxAttempts    attempts before the task is dead-lettered; null means {@link #DEFAULT_MAX_ATTEMPTS}
 * @param idempotencyKey key template, see {@link IdempotencyKeys}; null means {@link IdempotencyKeys#DEFAULT_TEMPLATE}
 */
public record TaskDefinition(
        String key,
        String handler,
        List<String> dependsOn,
        Object input,
        Integer maxAttempts,
        String idempotencyKey) {

    public static final int DEFAULT_MAX_ATTEMPTS = 3;
    public static final int MAX_ATTEMPTS_LIMIT = 100;

    /** Dependencies, never null. */
    public List<String> dependencies() {
        return dependsOn == null ? List.of() : dependsOn;
    }

    /** Copy with defaults applied: empty dependency list and the default attempt count. */
    public TaskDefinition normalized() {
        return new TaskDefinition(key, handler, List.copyOf(dependencies()), input,
                maxAttempts == null ? DEFAULT_MAX_ATTEMPTS : maxAttempts, idempotencyKey);
    }
}
