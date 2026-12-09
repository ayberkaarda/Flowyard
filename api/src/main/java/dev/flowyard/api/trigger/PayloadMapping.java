package dev.flowyard.api.trigger;

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Iterator;
import java.util.Map;

/**
 * Run params of a webhook firing (ADR 0008, "Payload mapping"): the trigger's static params, then the whole body under
 * {@code bodyParam} (unless null), then each mapping's JSON Pointer value (null when it does not resolve); later
 * steps overwrite top-level keys of earlier ones.
 */
public final class PayloadMapping {

    private PayloadMapping() {
    }

    public static ObjectNode apply(ObjectNode params, JsonNode body, String bodyParam, JsonNode mappings) {
        JsonNode document = body == null ? NullNode.getInstance() : body;
        if (bodyParam != null) {
            params.set(bodyParam, document.deepCopy());
        }
        if (mappings != null && mappings.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> it = mappings.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> mapping = it.next();
                JsonNode value = document.at(JsonPointer.compile(mapping.getValue().asText()));
                params.set(mapping.getKey(), value == null || value.isMissingNode() ? NullNode.getInstance()
                        : value.deepCopy());
            }
        }
        return params;
    }
}
