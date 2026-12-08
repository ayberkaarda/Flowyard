package dev.flowyard.worker.handler.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.TaskContext;
import dev.flowyard.worker.handler.TaskHandler;

/** {@code sleep}: waits {@code input.millis} milliseconds (0 to 3,600,000); output {@code {"sleptMillis": n}}. */
@TaskHandler(BuiltInHandlers.SLEEP)
public class SleepHandler implements Handler {

    static final long MAX_MILLIS = 3_600_000;

    @Override
    public JsonNode handle(TaskContext context) throws InterruptedException {
        JsonNode millisNode = context.input() == null ? null : context.input().get("millis");
        if (millisNode == null || !millisNode.canConvertToLong() || !millisNode.isIntegralNumber()) {
            throw new IllegalArgumentException("sleep needs an integer input.millis");
        }
        long millis = millisNode.asLong();
        if (millis < 0 || millis > MAX_MILLIS) {
            throw new IllegalArgumentException("sleep input.millis must be between 0 and " + MAX_MILLIS);
        }
        context.log().info("sleeping " + millis + " ms");
        Thread.sleep(millis);
        return JsonNodeFactory.instance.objectNode().put("sleptMillis", millis);
    }
}
