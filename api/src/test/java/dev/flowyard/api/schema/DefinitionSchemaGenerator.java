package dev.flowyard.api.schema;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.flowyard.common.workflow.BuiltInHandlers;
import dev.flowyard.common.workflow.FanOut;
import dev.flowyard.common.workflow.IdempotencyKeys;
import dev.flowyard.common.workflow.Scheduling;
import dev.flowyard.common.workflow.TaskDefinition;
import dev.flowyard.common.workflow.WorkflowDefinition;
import dev.flowyard.common.workflow.WorkflowValidator;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Generates the JSON Schema of a workflow definition from the model in {@code common} (ADR 0011). Every record
 * component of the definition records needs a rule here; ranges and patterns come from the model's constants, so the
 * committed schema changes when they do ({@link DefinitionSchemaTest}).
 *
 * <p>Patterns are anchored with {@code ^} and {@code (?![\s\S])} instead of {@code $}: Java's {@code $} also matches
 * before a final line break, ECMAScript's does not, and editors run the patterns in ECMAScript.
 */
public final class DefinitionSchemaGenerator {

    public static final String ID = "urn:flowyard:schema:workflow-definition:1";

    /** The keywords the schema may use: those the editors' language servers implement. */
    public static final Set<String> KEYWORDS = Set.of("$schema", "$id", "$defs", "$ref", "title", "description",
            "default", "examples", "type", "properties", "required", "additionalProperties", "items", "minItems",
            "maxItems", "uniqueItems", "minLength", "pattern", "minimum", "maximum", "anyOf", "if", "then", "else");

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private DefinitionSchemaGenerator() {
    }

    // ---- Patterns, derived from the model ----

    /** Whole-string match of a Java pattern, portable to ECMAScript. */
    static String whole(String javaPattern) {
        return "^(?:" + javaPattern + ")(?![\\s\\S])";
    }

    /** A string with at least one character for which {@code Character.isWhitespace} is false ({@code isBlank}). */
    static String nonBlank() {
        StringBuilder cls = new StringBuilder("[^");
        int start = -1;
        for (int c = 0; c <= 0x10000; c++) {
            boolean ws = c < 0x10000 && Character.isWhitespace(c);
            if (ws && start < 0) {
                start = c;
            } else if (!ws && start >= 0) {
                cls.append(escape(start));
                if (c - 1 > start) {
                    cls.append(c - 1 == start + 1 ? "" : "-").append(escape(c - 1));
                }
                start = -1;
            }
        }
        return cls.append(']').toString();
    }

    private static String escape(int c) {
        return String.format("\\u%04X", c);
    }

    /** Every {@code {name}} group (no braces inside) names one of {@code supported}; other braces are text. */
    static String placeholders(Set<String> supported) {
        String names = String.join("|", supported.stream().sorted().toList());
        return "^(?:\\{(?:" + names + ")\\}|\\{(?![^{}]*\\})|[^{])*(?![\\s\\S])";
    }

    /** As {@link #placeholders}, also containing {@code {taskKey}} or {@code {index}} (a fan-out's key). */
    static String fanOutKey() {
        return "^(?=[\\s\\S]*\\{(?:taskKey|index)\\})" + placeholders(IdempotencyKeys.FAN_OUT_PLACEHOLDERS).substring(1);
    }

    /** The {@code FanOutTemplate} grammar: {@code $${}, {@code ${item...}}, {@code ${index}}, other text. */
    static String template() {
        return "^(?:\\$\\$\\{|\\$\\{(?:index|item(?:\\." + FanOut.MEMBER + "){0," + FanOut.MAX_PATH_MEMBERS
                + "})\\}|(?!\\$\\{)[\\s\\S])*(?![\\s\\S])";
    }

    // ---- Rules per record component ----

    private static ObjectNode type(String... types) {
        ObjectNode node = F.objectNode();
        if (types.length == 1) {
            node.put("type", types[0]);
        } else {
            ArrayNode array = node.putArray("type");
            Arrays.stream(types).forEach(array::add);
        }
        return node;
    }

    private static ObjectNode described(ObjectNode node, String description) {
        ObjectNode out = F.objectNode();
        out.put("description", description);
        out.setAll(node);
        return out;
    }

    private static ObjectNode range(String description, int min, int max, Integer dflt) {
        ObjectNode node = described(type("integer", "null"), description);
        node.put("minimum", min);
        node.put("maximum", max);
        if (dflt != null) {
            node.put("default", dflt);
        }
        return node;
    }

    private static ObjectNode name(String description, boolean nullable) {
        ObjectNode node = described(nullable ? type("string", "null") : type("string"), description);
        node.put("pattern", whole(WorkflowValidator.NAME_PATTERN.pattern()));
        return node;
    }

    private static Map<String, Supplier<ObjectNode>> definitionRules() {
        Map<String, Supplier<ObjectNode>> rules = new LinkedHashMap<>();
        rules.put("name", () -> name("Workflow name, used in URLs.", false));
        rules.put("tasks", () -> {
            ObjectNode node = described(type("array"), "The tasks, at least one (at most max-tasks on the server).");
            node.put("minItems", 1);
            node.putObject("items").put("$ref", "#/$defs/task");
            return node;
        });
        rules.put("scheduling", () -> F.objectNode().put("$ref", "#/$defs/scheduling"));
        return rules;
    }

    private static Map<String, Supplier<ObjectNode>> taskRules() {
        Map<String, Supplier<ObjectNode>> rules = new LinkedHashMap<>();
        rules.put("key", () -> name("Unique within the workflow; same pattern as the workflow name.", false));
        rules.put("handler", () -> {
            ObjectNode node = described(type("string"), "Handler that executes the task. The server's known handler "
                    + "set decides (built-ins plus flowyard.handlers.additional).");
            node.put("pattern", nonBlank());
            ArrayNode examples = node.putArray("examples");
            BuiltInHandlers.NAMES.stream().sorted().forEach(examples::add);
            return node;
        });
        rules.put("dependsOn", () -> {
            ObjectNode node = described(type("array", "null"), "Keys of tasks that must succeed first (at most "
                    + "max-depends-on). Omitted or empty means a root task.");
            node.put("uniqueItems", true);
            node.putObject("items").put("type", "string").put("pattern", nonBlank());
            return node;
        });
        rules.put("input", () -> described(F.objectNode(), "Any JSON value, passed to the handler unchanged (at most "
                + "max-input-bytes when serialized). In a fan-out, strings are templates: ${item}, ${item.a.b}, "
                + "${index}; $${ for a literal ${."));
        rules.put("maxAttempts", () -> range("Executions before the task is dead-lettered.", 1,
                TaskDefinition.MAX_ATTEMPTS_LIMIT, TaskDefinition.DEFAULT_MAX_ATTEMPTS));
        rules.put("idempotencyKey", () -> {
            ObjectNode node = described(type("string", "null"), "Template rendered once per run. Placeholders: "
                    + "{runId}, {workflow}, {taskKey}; a fan-out also {index} and must use {taskKey} or {index}. "
                    + "Default {runId}:{taskKey}.");
            node.put("pattern", nonBlank());
            return node;
        });
        rules.put("backoffMillis", () -> range("Base of the retry backoff.", 0, TaskDefinition.BACKOFF_LIMIT_MILLIS,
                TaskDefinition.DEFAULT_BACKOFF_MILLIS));
        rules.put("maxBackoffMillis", () -> range("Cap of the retry backoff.", 0, TaskDefinition.BACKOFF_LIMIT_MILLIS,
                TaskDefinition.DEFAULT_MAX_BACKOFF_MILLIS));
        rules.put("timeoutMillis", () -> range("An attempt running longer fails.", 1,
                TaskDefinition.TIMEOUT_LIMIT_MILLIS, TaskDefinition.DEFAULT_TIMEOUT_MILLIS));
        rules.put("fanOut", () -> F.objectNode().put("$ref", "#/$defs/fanOut"));
        return rules;
    }

    private static Map<String, Supplier<ObjectNode>> fanOutRules() {
        Map<String, Supplier<ObjectNode>> rules = new LinkedHashMap<>();
        rules.put("from", () -> name("Key of the ordinary task whose output holds the items.", false));
        rules.put("path", () -> {
            ObjectNode node = described(type("string", "null"), "Where the array is in that output: $ or $.a.b "
                    + "(at most " + FanOut.MAX_PATH_MEMBERS + " members; no wildcards, filters or indexes).");
            node.put("pattern", whole(FanOut.PATH_PATTERN.pattern()));
            node.put("default", FanOut.DEFAULT_PATH);
            return node;
        });
        rules.put("maxItems", () -> {
            ObjectNode node = described(type("integer", "null"), "Most items accepted (at most max-fan-out-items on "
                    + "the server); more fail the source attempt.");
            node.put("minimum", 1);
            node.put("default", FanOut.DEFAULT_MAX_ITEMS);
            return node;
        });
        return rules;
    }

    private static Map<String, Supplier<ObjectNode>> schedulingRules() {
        Map<String, Supplier<ObjectNode>> rules = new LinkedHashMap<>();
        rules.put("tenant", () -> {
            ObjectNode node = described(type("string", "null"), "Default tenant of the runs; the workflow name when "
                    + "absent.");
            node.put("pattern", whole(Scheduling.TENANT_PATTERN.pattern()));
            return node;
        });
        rules.put("priority", () -> range("Default priority within the tenant, higher first.",
                Scheduling.MIN_PRIORITY, Scheduling.MAX_PRIORITY, Scheduling.DEFAULT_PRIORITY));
        return rules;
    }

    /** The properties of {@code record}, one rule per component; a component without a rule is an error. */
    static ObjectNode properties(Class<? extends Record> record, Map<String, Supplier<ObjectNode>> rules) {
        ObjectNode properties = F.objectNode();
        List<String> components = Arrays.stream(record.getRecordComponents()).map(RecordComponent::getName).toList();
        for (String component : components) {
            Supplier<ObjectNode> rule = rules.get(component);
            if (rule == null) {
                throw new IllegalStateException("no schema rule for " + record.getSimpleName() + "." + component);
            }
            properties.set(component, rule.get());
        }
        for (String ruled : rules.keySet()) {
            if (!components.contains(ruled)) {
                throw new IllegalStateException("schema rule for " + record.getSimpleName() + "." + ruled
                        + ", which is not a component");
            }
        }
        return properties;
    }

    private static ObjectNode object(String description, Class<? extends Record> record,
            Map<String, Supplier<ObjectNode>> rules, boolean nullable, String... required) {
        ObjectNode node = described(nullable ? type("object", "null") : type("object"), description);
        if (required.length > 0) {
            ArrayNode list = node.putArray("required");
            Arrays.stream(required).forEach(list::add);
        }
        node.put("additionalProperties", false);
        node.set("properties", properties(record, rules));
        return node;
    }

    /** The schema as a tree. */
    public static ObjectNode schema() {
        return schema(WorkflowDefinition.class, TaskDefinition.class, FanOut.class, Scheduling.class);
    }

    static ObjectNode schema(Class<? extends Record> definition, Class<? extends Record> task,
            Class<? extends Record> fanOut, Class<? extends Record> scheduling) {
        ObjectNode root = F.objectNode();
        root.put("$schema", "https://json-schema.org/draft/2020-12/schema");
        root.put("$id", ID);
        root.put("title", "Flowyard workflow definition");
        root.put("description", "A workflow definition as POST /workflows takes it. Generated from the model; do "
                + "not edit by hand (docs/adr/0011-workflow-as-code.md). Rules that need the whole document or the "
                + "server's configuration (known handlers, limits, missing dependencies, cycles) are checked by the "
                + "API, for example with POST /workflows?dryRun=true.");
        root.put("type", "object");
        root.putArray("required").add("name").add("tasks");
        root.put("additionalProperties", false);
        ObjectNode properties = root.putObject("properties");
        properties.set("$schema", described(type("string"), "Lets editors find this schema. Accepted at the root "
                + "only, ignored and never stored."));
        properties.setAll(properties(definition, definitionRules()));

        ObjectNode defs = root.putObject("$defs");
        ObjectNode taskNode = object("One task, or a fan-out template when fanOut is set.", task, taskRules(), false,
                "key", "handler");
        ObjectNode condition = taskNode.putObject("if");
        condition.putArray("required").add("fanOut");
        condition.putObject("properties").putObject("fanOut").put("type", "object");
        ObjectNode then = taskNode.putObject("then").putObject("properties");
        then.putObject("dependsOn").put("maxItems", 0);
        then.putObject("idempotencyKey").put("pattern", fanOutKey());
        then.putObject("input").put("$ref", "#/$defs/template");
        taskNode.putObject("else").putObject("properties").putObject("idempotencyKey")
                .put("pattern", placeholders(IdempotencyKeys.PLACEHOLDERS));
        defs.set("task", taskNode);
        defs.set("fanOut", object("Makes the entry a fan-out template: one child per item of an array in the "
                + "output of task from.", fanOut, fanOutRules(), true, "from"));
        defs.set("scheduling", object("Default tenant and priority of the runs.", scheduling, schedulingRules(),
                true));
        ObjectNode templateNode = defs.putObject("template");
        templateNode.put("description", "A fan-out input value: strings must follow the template grammar.");
        ArrayNode anyOf = templateNode.putArray("anyOf");
        anyOf.addObject().put("type", "string").put("pattern", template());
        anyOf.add(type("number", "boolean", "null"));
        anyOf.addObject().put("type", "array").putObject("items").put("$ref", "#/$defs/template");
        anyOf.addObject().put("type", "object").putObject("additionalProperties").put("$ref", "#/$defs/template");
        return root;
    }

    /** The schema as committed: two-space indent, one member or element per line, LF, final line break. */
    public static String text() {
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter(Separators.createDefaultInstance()
                .withObjectFieldValueSpacing(Separators.Spacing.AFTER))
                .withObjectIndenter(indenter).withArrayIndenter(indenter);
        try {
            return new ObjectMapper().writer(printer).writeValueAsString(schema()) + "\n";
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
