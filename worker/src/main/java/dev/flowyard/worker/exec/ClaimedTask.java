package dev.flowyard.worker.exec;

import java.util.UUID;

/**
 * A task this worker holds a lease on. {@code leaseToken} fences every later write: a write whose token no longer
 * matches (the lease was lost and the task re-claimed) changes nothing. {@code timeoutMillis} bounds how long this
 * attempt may run. {@code releases} counts the times the task was handed back since its last counted attempt
 * because its outcome could not be recorded. {@code queueWaitMillis} is how long the task was claimable before it was
 * claimed; {@code traceParent} the W3C trace context of the request that created the run (null when not traced).
 */
public record ClaimedTask(UUID id, UUID runId, String taskKey, String handler, int attempt, int maxAttempts,
        UUID leaseToken, String idempotencyKey, String input, String params, long timeoutMillis, int releases,
        long queueWaitMillis, String traceParent) {
}
