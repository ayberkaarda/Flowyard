package dev.flowyard.worker.handler.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.TaskContext;
import dev.flowyard.worker.handler.TaskHandler;

/** {@code echo}: the output is the input, unchanged. */
@TaskHandler(BuiltInHandlers.ECHO)
public class EchoHandler implements Handler {

    @Override
    public JsonNode handle(TaskContext context) {
        context.log().info("echo");
        return context.input();
    }
}
