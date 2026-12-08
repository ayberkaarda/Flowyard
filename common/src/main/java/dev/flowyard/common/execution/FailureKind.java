package dev.flowyard.common.execution;

/** Why an attempt failed. Stored as the reason of a dead letter. */
public enum FailureKind {
    /** The handler threw (including invalid input and a handler missing on the worker). */
    HANDLER_ERROR,
    /** The attempt ran longer than the task's {@code timeoutMillis} and was interrupted by its worker. */
    ATTEMPT_TIMEOUT,
    /** The worker stopped renewing its lease (crash, kill, network partition) and the reaper reclaimed it. */
    LEASE_EXPIRED
}
