package dev.flowyard.worker.exec;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.flowyard.common.workflow.FanOutSpec;
import dev.flowyard.common.workflow.FanOutTemplate;
import dev.flowyard.common.workflow.FanOutTemplate.Index;
import dev.flowyard.common.workflow.FanOutTemplate.Item;
import dev.flowyard.common.workflow.FanOutTemplate.Part;
import dev.flowyard.common.workflow.FanOutTemplate.Text;
import dev.flowyard.common.workflow.IdempotencyKeys;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Plans the children of a fan-out source from its output, before any transaction (ADR 0006, materialisation step 0).
 * Pure: reads the array at the fan-out's {@code path}, renders each child's key, input and idempotency key. Any
 * violation (no array at the path, more than {@code maxItems} items, a rendered input over {@code maxInputBytes} or
 * with a NUL character, an item without a member a placeholder names, an object, array or null inside a longer
 * string) throws {@link FanOutException}, which the worker records as a failed attempt.
 *
 * <p>Substitution is a single pass over the template: values taken from an item are inserted as they are and never
 * scanned again.
 */
public final class FanOutPlanner {

    /** One child to insert. */
    public record Child(int index, String key, String idempotencyKey, JsonNode input) {
    }

    /** The children of one fan-out. */
    public record Plan(FanOutSpec spec, List<Child> children) {
    }

    /** A source output that does not yield a valid child list; the message names the fan-out. */
    public static final class FanOutException extends RuntimeException {
        public FanOutException(String message) {
            super(message);
        }
    }

    private final ObjectMapper mapper;
    private final ObjectReader specReader;

    public FanOutPlanner(ObjectMapper mapper) {
        this.mapper = mapper;
        this.specReader = mapper.readerFor(FanOutSpec[].class)
                .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    /** Reads the {@code fan_out} column of a source row. */
    public List<FanOutSpec> specs(String fanOutJson) {
        try {
            return List.of((FanOutSpec[]) specReader.readValue(fanOutJson));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored fan-out is unreadable", e);
        }
    }

    /** Plans every fan-out of a source whose output is {@code outputJson} (JSON text or null). */
    public List<Plan> plan(String fanOutJson, String outputJson) {
        JsonNode output;
        try {
            output = outputJson == null ? JsonNodeFactory.instance.nullNode() : mapper.readTree(outputJson);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("output is not JSON", e);
        }
        List<Plan> plans = new ArrayList<>();
        for (FanOutSpec spec : specs(fanOutJson)) {
            plans.add(plan(spec, output));
        }
        return plans;
    }

    /** Plans one fan-out. */
    public Plan plan(FanOutSpec spec, JsonNode output) {
        String where = pathText(spec.path());
        JsonNode node = output;
        for (String member : spec.path()) {
            node = node != null && node.isObject() ? node.get(member) : null;
        }
        if (node == null || !node.isArray()) {
            throw violation(spec, where + " holds " + describe(node) + ", not an array");
        }
        if (node.size() > spec.maxItems()) {
            throw violation(spec, where + " holds " + node.size() + " items; the limit is " + spec.maxItems());
        }
        JsonNode template = spec.input() == null ? null : mapper.valueToTree(spec.input());
        List<Child> children = new ArrayList<>(node.size());
        for (int i = 0; i < node.size(); i++) {
            String key = spec.key() + "[" + i + "]";
            JsonNode input = template == null ? null : render(spec, template, node.get(i), i);
            if (input != null) {
                if (OutcomeRecorder.containsNul(input)) {
                    throw violation(spec, "the input of " + key + " contains a NUL character (U+0000), which "
                            + "cannot be stored");
                }
                int size;
                try {
                    size = mapper.writeValueAsBytes(input).length;
                } catch (JsonProcessingException e) {
                    throw violation(spec, "the input of " + key + " cannot be serialized");
                }
                if (size > spec.maxInputBytes()) {
                    throw violation(spec, "the input of " + key + " is " + size + " bytes; the limit is "
                            + spec.maxInputBytes());
                }
            }
            String keyTemplate = spec.idempotencyKey() == null ? IdempotencyKeys.DEFAULT_TEMPLATE : spec.idempotencyKey();
            children.add(new Child(i, key, IdempotencyKeys.renderChild(keyTemplate, key, i), input));
        }
        return new Plan(spec, List.copyOf(children));
    }

    /** The children as the JSON array {@code INSERT_FAN_OUT_TASKS} reads. */
    public String childrenJson(Plan plan) {
        ArrayNode array = mapper.createArrayNode();
        for (Child child : plan.children()) {
            ObjectNode row = array.addObject();
            row.put("idx", child.index());
            row.put("task_key", child.key());
            row.put("idempotency_key", child.idempotencyKey());
            row.set("input", child.input() == null ? JsonNodeFactory.instance.nullNode() : child.input());
        }
        try {
            return mapper.writeValueAsString(array);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode render(FanOutSpec spec, JsonNode template, JsonNode item, int index) {
        if (template.isTextual()) {
            List<Part> parts;
            try {
                parts = FanOutTemplate.parse(template.textValue());
            } catch (IllegalArgumentException e) {
                throw violation(spec, e.getMessage());
            }
            if (FanOutTemplate.isExact(parts)) {
                JsonNode value = resolve(spec, parts.getFirst(), item, index);
                return value.deepCopy();
            }
            StringBuilder text = new StringBuilder();
            for (Part part : parts) {
                if (part instanceof Text t) {
                    text.append(t.text());
                } else {
                    JsonNode value = resolve(spec, part, item, index);
                    if (!value.isValueNode() || value.isNull()) {
                        throw violation(spec, placeholder(part) + " of item " + index + " is "
                                + describe(value) + "; only a string, number or boolean can be inserted into text");
                    }
                    text.append(value.isTextual() ? value.textValue() : value.asText());
                }
            }
            return JsonNodeFactory.instance.textNode(text.toString());
        }
        if (template.isObject()) {
            ObjectNode copy = JsonNodeFactory.instance.objectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = template.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                copy.set(field.getKey(), render(spec, field.getValue(), item, index));
            }
            return copy;
        }
        if (template.isArray()) {
            ArrayNode copy = JsonNodeFactory.instance.arrayNode();
            for (JsonNode element : template) {
                copy.add(render(spec, element, item, index));
            }
            return copy;
        }
        return template.deepCopy();
    }

    private static JsonNode resolve(FanOutSpec spec, Part part, JsonNode item, int index) {
        if (part instanceof Index) {
            return JsonNodeFactory.instance.numberNode(index);
        }
        JsonNode node = item;
        for (String member : ((Item) part).path()) {
            JsonNode next = node != null && node.isObject() ? node.get(member) : null;
            if (next == null) {
                throw violation(spec, "item " + index + " has no member '" + member + "' (" + placeholder(part)
                        + ")");
            }
            node = next;
        }
        return node;
    }

    private static String placeholder(Part part) {
        if (part instanceof Index) {
            return "${index}";
        }
        List<String> path = ((Item) part).path();
        return "${item" + (path.isEmpty() ? "" : "." + String.join(".", path)) + "}";
    }

    private static String pathText(List<String> path) {
        return path.isEmpty() ? "$" : "$." + String.join(".", path);
    }

    private static String describe(JsonNode node) {
        if (node == null || node.isMissingNode()) {
            return "nothing";
        }
        if (node.isNull()) {
            return "null";
        }
        if (node.isObject()) {
            return "an object";
        }
        if (node.isArray()) {
            return "an array";
        }
        if (node.isTextual()) {
            return "a string";
        }
        if (node.isNumber()) {
            return "a number";
        }
        return "a " + node.getNodeType().name().toLowerCase(java.util.Locale.ROOT);
    }

    private static FanOutException violation(FanOutSpec spec, String message) {
        return new FanOutException("fan-out '" + spec.key() + "': " + message);
    }
}
