package dev.flowyard.worker.exec;

import java.util.UUID;

/**
 * A task this worker holds a lease on. {@code leaseToken} fences every later write: a write whose token no longer
 * matches (the lease was lost and the task re-claimed) changes nothing. {@code timeoutMillis} bounds how long this
 * attempt may run. {@code releases} counts the times the task was handed back since its last counted attempt
 * because its outcome could not be recorded. {@code queueWaitMillis} is how long the task was claimable before it was
 * claimed; {@code traceParent} the W3C trace context of the request that created the run (null when not traced).
 * {@code fanOut} is the JSON array of the fan-outs this task is the source of, materialised when it succeeds, and
 * {@code fanIn} the fan-outs whose children's outputs a join receives (ADR 0006); both null for other tasks.
 * {@code tenant} and {@code priority} are the task's scheduling keys (ADR 0010), {@code fromTail} whether a fair
 * claim took it from its first-in, first-out tail, {@code walkEnd} the last tenant that claim's walk visited; the
 * plain claim does not return them (null, null, false, null).
 */
public record ClaimedTask(UUID id, UUID runId, String taskKey, String handler, int attempt, int maxAttempts,
        UUID leaseToken, String idempotencyKey, String input, String params, long timeoutMillis, int releases,
        long queueWaitMillis, String traceParent, String fanOut, String fanIn, String tenant, Integer priority,
        boolean fromTail, String walkEnd) {

    /** A task claimed by the plain claim, which does not return the scheduling keys. */
    public ClaimedTask(UUID id, UUID runId, String taskKey, String handler, int attempt, int maxAttempts,
            UUID leaseToken, String idempotencyKey, String input, String params, long timeoutMillis, int releases,
            long queueWaitMillis, String traceParent, String fanOut, String fanIn) {
        this(id, runId, taskKey, handler, attempt, maxAttempts, leaseToken, idempotencyKey, input, params,
                timeoutMillis, releases, queueWaitMillis, traceParent, fanOut, fanIn, null, null, false, null);
    }

    /** A task without fan-out or fan-in. */
    public ClaimedTask(UUID id, UUID runId, String taskKey, String handler, int attempt, int maxAttempts,
            UUID leaseToken, String idempotencyKey, String input, String params, long timeoutMillis, int releases,
            long queueWaitMillis, String traceParent) {
        this(id, runId, taskKey, handler, attempt, maxAttempts, leaseToken, idempotencyKey, input, params,
                timeoutMillis, releases, queueWaitMillis, traceParent, null, null);
    }
}
