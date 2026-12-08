package dev.flowyard.common.workflow;

import java.util.List;

/**
 * One fan-out as stored on its source row ({@code task_instance.fan_out}, an array of these): written by the API at
 * run creation with the limits in force then, read by the worker that completes the source (ADR 0006). Internal to
 * the backend.
 *
 * @param v                format version, {@link #VERSION}
 * @param key              key of the fan-out entry; children are {@code key[0] .. key[n-1]}
 * @param path             members leading to the item array in the source output ({@code []} for the output itself)
 * @param maxItems         most items accepted
 * @param maxInputBytes    largest serialized input of one child
 * @param handler          handler of every child
 * @param input            input template ({@code ${item}}, {@code ${item.a}}, {@code ${index}} substituted per child)
 * @param maxAttempts      retry settings of every child
 * @param backoffMillis    retry settings of every child
 * @param maxBackoffMillis retry settings of every child
 * @param timeoutMillis    retry settings of every child
 * @param idempotencyKey   template with {@code {runId}} and {@code {workflow}} already rendered; the worker fills
 *                         {@code {taskKey}} (the child key) and {@code {index}}
 * @param joins            keys of the tasks that depend on the fan-out, in definition order
 */
public record FanOutSpec(int v, String key, List<String> path, int maxItems, int maxInputBytes, String handler,
        Object input, int maxAttempts, int backoffMillis, int maxBackoffMillis, int timeoutMillis,
        String idempotencyKey, List<String> joins) {

    public static final int VERSION = 1;
}
