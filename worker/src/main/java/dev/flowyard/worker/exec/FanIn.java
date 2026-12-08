package dev.flowyard.worker.exec;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.flowyard.common.workflow.FanInSpec;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Builds {@code TaskContext.fanIn} of a join from the outputs of its fan-outs' children (ADR 0006): per fan-out
 * {@code {"count", "truncated", "items": [{"index", "taskId", "output"}]}} in index order. When the serialized outputs
 * of all listed fan-outs exceed {@code maxBytes} (summed in the database before any output is loaded), every
 * {@code output} is left out and {@code truncated} is true; the references remain.
 */
final class FanIn {

    /** One child row as loaded by {@code LOAD_FAN_IN}. */
    record ChildOutput(String fanOutKey, int fanOutIndex, UUID id, String output) {
    }

    private FanIn() {
    }

    /** {@code truncated}: the outputs exceed the limit and {@code rows} carry none. */
    static ObjectNode build(FanInSpec spec, List<ChildOutput> rows, boolean truncated, ObjectMapper mapper) {
        Map<String, ArrayNode> items = new LinkedHashMap<>();
        ObjectNode result = mapper.createObjectNode();
        for (String key : spec.keys()) {
            ObjectNode entry = result.putObject(key);
            entry.put("count", 0);
            entry.put("truncated", truncated);
            items.put(key, entry.putArray("items"));
        }
        for (ChildOutput row : rows) {
            ArrayNode list = items.get(row.fanOutKey());
            if (list == null) {
                continue;
            }
            ObjectNode item = list.addObject();
            item.put("index", row.fanOutIndex());
            item.put("taskId", row.id().toString());
            if (!truncated) {
                item.set("output", parse(row.output(), mapper));
            }
        }
        items.forEach((key, list) -> ((ObjectNode) result.get(key)).put("count", list.size()));
        return result;
    }

    private static JsonNode parse(String json, ObjectMapper mapper) {
        if (json == null) {
            return mapper.nullNode();
        }
        try {
            return mapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored output is unreadable", e);
        }
    }
}
