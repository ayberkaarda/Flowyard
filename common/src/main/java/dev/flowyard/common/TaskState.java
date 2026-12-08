package dev.flowyard.common;

import java.util.EnumSet;
import java.util.Set;

/**
 * Lifecycle states of a task instance.
 *
 * <pre>
 * PENDING -> READY -> RUNNING -> SUCCEEDED
 *                             -> FAILED_RETRYABLE -> READY ...
 *                             -> DEAD
 * any non-terminal -> CANCELLED
 * downstream of DEAD -> UPSTREAM_FAILED
 * </pre>
 */
public enum TaskState {
    PENDING,
    READY,
    RUNNING,
    SUCCEEDED,
    FAILED_RETRYABLE,
    DEAD,
    CANCELLED,
    UPSTREAM_FAILED;

    private static final Set<TaskState> TERMINAL = EnumSet.of(SUCCEEDED, DEAD, CANCELLED, UPSTREAM_FAILED);

    public boolean isTerminal() {
        return TERMINAL.contains(this);
    }
}
