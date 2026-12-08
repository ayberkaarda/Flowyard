package dev.flowyard.worker.handler.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.TaskContext;
import dev.flowyard.worker.handler.TaskHandler;
import java.util.random.RandomGenerator;

/**
 * {@code fail.randomly}: fails with probability {@code input.p} (0.0 to 1.0, default 0.5); otherwise succeeds with
 * {@code {"failed": false}}. The random source is injected so tests and demos can make it deterministic.
 */
@TaskHandler(BuiltInHandlers.FAIL_RANDOMLY)
public class FailRandomlyHandler implements Handler {

    private final RandomGenerator random;

    public FailRandomlyHandler(RandomGenerator random) {
        this.random = random;
    }

    @Override
    public JsonNode handle(TaskContext context) {
        JsonNode pNode = context.input() == null ? null : context.input().get("p");
        double p = 0.5;
        if (pNode != null && !pNode.isNull()) {
            if (!pNode.isNumber()) {
                throw new IllegalArgumentException("fail.randomly input.p must be a number");
            }
            p = pNode.asDouble();
        }
        if (p < 0.0 || p > 1.0) {
            throw new IllegalArgumentException("fail.randomly input.p must be between 0 and 1");
        }
        double roll;
        synchronized (random) {
            roll = random.nextDouble();
        }
        if (roll < p) {
            throw new RandomFailureException("random failure (p=" + p + ", roll=" + String.format("%.4f", roll) + ")");
        }
        context.log().info("passed (p=" + p + ")");
        return JsonNodeFactory.instance.objectNode().put("failed", false);
    }

    /** The deliberate failure raised by {@code fail.randomly}. */
    public static class RandomFailureException extends RuntimeException {
        public RandomFailureException(String message) {
            super(message);
        }
    }
}
