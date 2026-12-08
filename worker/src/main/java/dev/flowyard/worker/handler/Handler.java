package dev.flowyard.worker.handler;

import com.fasterxml.jackson.databind.JsonNode;

/** Executes one task attempt. Implementations are annotated with {@link TaskHandler}. */
@FunctionalInterface
public interface Handler {

    /**
     * Runs the task. A returned value becomes the task output ({@code null} stores no output); any exception
     * fails the attempt with the exception message as error.
     */
    JsonNode handle(TaskContext context) throws Exception;
}
