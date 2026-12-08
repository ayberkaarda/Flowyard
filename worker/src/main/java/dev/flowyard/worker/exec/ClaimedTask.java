package dev.flowyard.worker.exec;

import java.util.UUID;

/**
 * A task this worker holds a lease on. {@code leaseToken} fences every later write: a write whose token no longer
 * matches (the lease was lost and the task re-claimed) changes nothing. {@code timeoutMillis} bounds how long this
 * attempt may run.
 */
public record ClaimedTask(UUID id, UUID runId, String taskKey, String handler, int attempt, int maxAttempts,
        UUID leaseToken, String idempotencyKey, String input, String params, long timeoutMillis) {
}
