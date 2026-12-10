package dev.flowyard.worker.exec;

/**
 * How a worker picks the tasks it claims ({@code flowyard.worker.claim-policy}, ADR 0010). Workers with different
 * policies can share a database; each claim is correct on its own.
 */
public enum ClaimPolicy {
    /** Weighted fair share of slots between tenants, priority within a tenant (the default). */
    FAIR,
    /** The oldest available tasks first, today's statement byte for byte: the way back. */
    FIFO
}
