package dev.flowyard.worker.handler.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.TaskContext;
import dev.flowyard.worker.handler.TaskHandler;
import java.util.Iterator;
import java.util.Map;

/**
 * {@code collect}: the outputs of the fan-out children a join waited for, in index order:
 * {@code {"<fanOutKey>": {"count": n, "outputs": [...]}}} (ADR 0006). Fails the attempt when the outputs were too
 * large to be handed over ({@code truncated}).
 */
@TaskHandler(BuiltInHandlers.COLLECT)
public class CollectHandler implements Handler {

    @Override
    public JsonNode handle(TaskContext context) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        JsonNode fanIn = context.fanIn() == null ? JsonNodeFactory.instance.objectNode() : context.fanIn();
        Iterator<Map.Entry<String, JsonNode>> fanOuts = fanIn.fields();
        int total = 0;
        while (fanOuts.hasNext()) {
            Map.Entry<String, JsonNode> fanOut = fanOuts.next();
            if (fanOut.getValue().path("truncated").asBoolean()) {
                throw new IllegalStateException("collect: the outputs of fan-out '" + fanOut.getKey()
                        + "' exceed the fan-in limit (max-fan-in-bytes) and were not handed over");
            }
            ArrayNode outputs = JsonNodeFactory.instance.arrayNode();
            for (JsonNode item : fanOut.getValue().path("items")) {
                outputs.add(item.has("output") ? item.get("output") : JsonNodeFactory.instance.nullNode());
            }
            ObjectNode entry = result.putObject(fanOut.getKey());
            entry.put("count", fanOut.getValue().path("count").asInt(outputs.size()));
            entry.set("outputs", outputs);
            total += outputs.size();
        }
        context.log().info("collected " + total + " outputs of " + result.size() + " fan-out(s)");
        return result;
    }
}
