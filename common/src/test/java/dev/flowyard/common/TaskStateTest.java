package dev.flowyard.common;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TaskStateTest {

    @Test
    void terminalStates() {
        assertTrue(TaskState.SUCCEEDED.isTerminal());
        assertTrue(TaskState.DEAD.isTerminal());
        assertTrue(TaskState.CANCELLED.isTerminal());
        assertTrue(TaskState.UPSTREAM_FAILED.isTerminal());
    }

    @Test
    void nonTerminalStates() {
        assertFalse(TaskState.PENDING.isTerminal());
        assertFalse(TaskState.READY.isTerminal());
        assertFalse(TaskState.RUNNING.isTerminal());
        assertFalse(TaskState.FAILED_RETRYABLE.isTerminal());
    }
}
