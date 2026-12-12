package dev.flowyard.api.schema;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import dev.flowyard.api.PostgresIT;
import dev.flowyard.api.web.InvalidWorkflowException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.web.MalformedBodyException;
import dev.flowyard.api.workflow.DefinitionReader;
import dev.flowyard.api.workflow.LimitsProperties;
import dev.flowyard.api.workflow.WorkflowService;
import dev.flowyard.common.workflow.Violation;
import dev.flowyard.common.workflow.WorkflowLimits;
import dev.flowyard.common.workflow.WorkflowValidator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The schema against the API's own reader and checks (ADR 0011, test 5): S1, every definition the API accepts passes
 * the schema; S2, every definition that passes the schema and that the API refuses is refused only for a server-only
 * rule. Checked in-process with every configuration-dependent rule made to pass, so the classification is exact,
 * then a few cases over HTTP against the dry run with the default configuration.
 */
class DefinitionSchemaConformanceIT extends PostgresIT {

    static final Path CORPUS = Path.of("..", "schema", "conformance", "definitions");

    /**
     * Codes that, under the permissive configuration (every handler known, the largest limits), only rules needing the
     * whole document produce (ADR 0011, S2): the in-process check is exact with these six.
     */
    static final Set<Violation.Code> WHOLE_DOCUMENT = Set.of(Violation.Code.DUPLICATE_KEY,
            Violation.Code.MISSING_DEPENDENCY, Violation.Code.SELF_DEPENDENCY, Violation.Code.NESTED_FAN_OUT,
            Violation.Code.CYCLE, Violation.Code.INVALID_CHARACTER);

    /** With the default configuration (the HTTP cases), the configuration-dependent codes are server-only too. */
    static final Set<Violation.Code> SERVER_ONLY = java.util.EnumSet.of(Violation.Code.DUPLICATE_KEY,
            Violation.Code.MISSING_DEPENDENCY, Violation.Code.SELF_DEPENDENCY, Violation.Code.NESTED_FAN_OUT,
            Violation.Code.CYCLE, Violation.Code.INVALID_CHARACTER, Violation.Code.UNKNOWN_HANDLER,
            Violation.Code.LIMIT_EXCEEDED);

    enum Verdict { ACCEPT, LOCAL, SERVER }

    record Case(String name, String expect, JsonNode definition) {
    }

    @Autowired
    private DefinitionReader reader;

    @Autowired
    private JsonSupport jsonSupport;

    @Autowired
    private PlatformTransactionManager transactions;

    private final ObjectMapper plain = new ObjectMapper();
    private JsonSchema schema;

    @BeforeEach
    void loadSchema() throws IOException {
        JsonNode node = plain.readTree(Files.readString(DefinitionSchemaTest.SCHEMA));
        schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(node);
    }

    private static List<Case> corpus() throws IOException {
        List<Case> cases = new ArrayList<>();
        ObjectMapper mapper = new ObjectMapper();
        try (Stream<Path> files = Files.list(CORPUS)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".json")).sorted().toList()) {
                for (JsonNode c : mapper.readTree(Files.readString(file))) {
                    cases.add(new Case(file.getFileName() + ": " + c.path("name").asText(), c.path("expect").asText(),
                            c.path("definition")));
                }
            }
        }
        return cases;
    }

    /** A check step whose handler set holds every name used and whose limits are the largest. */
    private WorkflowService permissive(Set<String> handlers) {
        int max = Integer.MAX_VALUE;
        WorkflowValidator validator = new WorkflowValidator(handlers, new WorkflowLimits(max, max, max, max, max));
        LimitsProperties limits = new LimitsProperties(Long.MAX_VALUE, max, max, max, max, max, max, max);
        return new WorkflowService(validator, null, jsonSupport, limits, transactions);
    }

    private static void handlers(JsonNode node, Set<String> into) {
        if (node.isObject()) {
            JsonNode handler = node.get("handler");
            if (handler != null && handler.isTextual()) {
                into.add(handler.asText());
            }
            node.forEach(child -> handlers(child, into));
        } else if (node.isArray()) {
            node.forEach(child -> handlers(child, into));
        }
    }

    private Verdict api(WorkflowService service, JsonNode definition) {
        try {
            service.check(reader.read(definition.toString().getBytes(StandardCharsets.UTF_8)));
            return Verdict.ACCEPT;
        } catch (MalformedBodyException e) {
            return Verdict.LOCAL;
        } catch (InvalidWorkflowException e) {
            return e.violations().stream().allMatch(v -> WHOLE_DOCUMENT.contains(v.code())) ? Verdict.SERVER
                    : Verdict.LOCAL;
        }
    }

    private Set<ValidationMessage> validate(JsonNode definition) {
        return schema.validate(definition);
    }

    /** S1 and S2 for one definition; returns a failure description or null. */
    private String check(WorkflowService service, String name, JsonNode definition, boolean integerLiteral) {
        Verdict verdict = api(service, definition);
        Set<ValidationMessage> errors = validate(definition);
        boolean valid = errors.isEmpty();
        if (verdict != Verdict.LOCAL && !valid) {
            return "S1 " + name + " (" + verdict + "): schema refuses " + errors + " in " + definition;
        }
        if (verdict == Verdict.LOCAL && valid && !integerLiteral) {
            return "S2 " + name + ": schema accepts a locally invalid definition " + definition;
        }
        return null;
    }

    @Test
    void theCorpusAndItsMutationsHoldS1AndS2() throws IOException {
        List<Case> cases = corpus();
        List<JsonNode> bases = new ArrayList<>();
        for (Case c : cases) {
            if (c.expect().equals("accept")) {
                bases.add(c.definition());
            }
        }
        for (Path example : examples()) {
            ObjectNode node = (ObjectNode) plain.readTree(Files.readString(example));
            bases.add(node);
        }
        List<Mutations.Mutation> mutations = Mutations.of(bases);
        Set<String> handlerNames = new HashSet<>();
        cases.forEach(c -> handlers(c.definition(), handlerNames));
        mutations.forEach(m -> handlers(m.definition(), handlerNames));
        handlerNames.removeIf(String::isBlank);
        WorkflowService service = permissive(handlerNames);

        List<String> failures = new ArrayList<>();
        for (Case c : cases) {
            Verdict verdict = api(service, c.definition());
            Verdict expected = switch (c.expect()) {
                case "accept" -> Verdict.ACCEPT;
                case "reject-server" -> verdict == Verdict.ACCEPT ? Verdict.ACCEPT : Verdict.SERVER;
                default -> Verdict.LOCAL;
            };
            if (verdict != expected) {
                failures.add("expectation " + c.name() + ": " + verdict + ", expected " + c.expect());
            }
            String failure = check(service, c.name(), c.definition(), c.expect().equals("reject-integer-literal"));
            if (failure != null) {
                failures.add(failure);
            }
            if (c.expect().equals("reject-integer-literal") && !validate(c.definition()).isEmpty()) {
                failures.add("the integer-literal case is expected to pass a standard validator: " + c.name());
            }
        }
        for (Mutations.Mutation m : mutations) {
            String failure = check(service, m.name(), m.definition(), m.integerLiteral());
            if (failure != null) {
                failures.add(failure);
            }
        }
        assertThat(mutations.size()).as("mutations").isBetween(200, 5_000);
        assertThat(failures).as(cases.size() + " corpus cases, " + mutations.size() + " mutations").isEmpty();
    }

    static List<Path> examples() throws IOException {
        try (Stream<Path> files = Files.list(Path.of("..", "examples"))) {
            return files.filter(f -> f.toString().endsWith(".json") && !f.getFileName().toString().equals("package.json"))
                    .sorted().toList();
        }
    }

    @Test
    void theDryRunAgreesWithTheDefaultConfiguration() throws IOException {
        for (Case c : corpus()) {
            ResponseEntity<String> response = postJson("/workflows?dryRun=true", c.definition().toString());
            int status = response.getStatusCode().value();
            switch (c.expect()) {
                case "accept" -> assertThat(status).as(c.name() + ": " + response.getBody()).isEqualTo(200);
                case "reject-server" -> {
                    assertThat(status).as(c.name()).isEqualTo(400);
                    for (JsonNode v : json(response).path("violations")) {
                        assertThat(SERVER_ONLY).as(c.name() + ": " + v)
                                .contains(Violation.Code.valueOf(v.path("code").asText()));
                    }
                }
                default -> assertThat(status).as(c.name()).isEqualTo(400);
            }
        }
    }

    /** Every committed example is accepted by the dry run and passes the schema. */
    @Test
    void theExamplesPassTheSchemaAndTheDryRun() throws IOException {
        for (Path example : examples()) {
            String text = Files.readString(example);
            assertThat(validate(plain.readTree(text))).as(example.toString()).isEmpty();
            assertThat(postJson("/workflows?dryRun=true", text).getStatusCode().value()).as(example.toString())
                    .isEqualTo(200);
        }
    }

    /** Targeted mutations: for each rule at least one value that breaks it and its boundaries. */
    static final class Mutations {

        record Mutation(String name, JsonNode definition, boolean integerLiteral) {
        }

        private static final JsonNodeFactory F = JsonNodeFactory.instance;

        private static final List<JsonNode> WRONG_TYPES = List.of(F.textNode("3"), F.numberNode(2.5),
                F.booleanNode(true), F.arrayNode(), F.objectNode(), F.numberNode(7));

        static List<Mutation> of(List<JsonNode> bases) {
            List<Mutation> out = new ArrayList<>();
            int b = 0;
            for (JsonNode base : bases) {
                String at = "base " + (b++) + " ";
                root(at, (ObjectNode) base, out);
                ArrayNode tasks = (ArrayNode) base.path("tasks");
                int ordinary = -1;
                int fanOut = -1;
                for (int i = 0; i < tasks.size(); i++) {
                    boolean isFanOut = tasks.get(i).path("fanOut").isObject();
                    if (isFanOut && fanOut < 0) {
                        fanOut = i;
                    } else if (!isFanOut && ordinary < 0) {
                        ordinary = i;
                    }
                }
                if (ordinary >= 0) {
                    task(at, (ObjectNode) base, ordinary, false, out);
                }
                if (fanOut >= 0) {
                    task(at, (ObjectNode) base, fanOut, true, out);
                }
            }
            return out;
        }

        private static ObjectNode copy(ObjectNode base) {
            return base.deepCopy();
        }

        private static void root(String at, ObjectNode base, List<Mutation> out) {
            for (JsonNode value : names()) {
                ObjectNode d = copy(base);
                d.set("name", value);
                out.add(new Mutation(at + "name=" + value, d, false));
            }
            ObjectNode unknown = copy(base);
            unknown.put("extra", 1);
            out.add(new Mutation(at + "root extra", unknown, false));
            for (String required : List.of("name", "tasks")) {
                ObjectNode d = copy(base);
                d.remove(required);
                out.add(new Mutation(at + "without " + required, d, false));
            }
            List<JsonNode> scheduling = new ArrayList<>(List.of(F.nullNode(), F.objectNode(), F.textNode("x"),
                    F.arrayNode()));
            for (int p : new int[] {-1, 0, 9, 10}) {
                scheduling.add(F.objectNode().put("priority", p));
            }
            scheduling.add(F.objectNode().put("priority", "5"));
            scheduling.add(F.objectNode().put("priority", 5.5));
            scheduling.add(F.objectNode().put("tenent", "x"));
            for (JsonNode tenant : names()) {
                scheduling.add(F.objectNode().set("tenant", tenant));
            }
            for (JsonNode value : scheduling) {
                ObjectNode d = copy(base);
                d.set("scheduling", value);
                out.add(new Mutation(at + "scheduling=" + value, d, false));
            }
            ObjectNode fractional = copy(base);
            fractional.set("scheduling", F.objectNode().put("priority", 5.0));
            out.add(new Mutation(at + "priority 5.0", fractional, true));
        }

        private static List<JsonNode> names() {
            return List.of(F.textNode(""), F.textNode("a"), F.textNode("a\n"), F.textNode("-a"), F.textNode("a b"),
                    F.textNode("a".repeat(100)), F.textNode("a".repeat(101)), F.textNode("a.b_c-d"), F.numberNode(5),
                    F.nullNode(), F.textNode("\u00e9"));
        }

        private static void task(String at, ObjectNode base, int index, boolean fanOut, List<Mutation> out) {
            String t = at + "tasks[" + index + "].";
            for (String field : List.of("key", "handler", "dependsOn", "input", "maxAttempts", "idempotencyKey",
                    "backoffMillis", "maxBackoffMillis", "timeoutMillis", "fanOut", "extra")) {
                for (Map.Entry<JsonNode, Boolean> value : values(field, fanOut)) {
                    ObjectNode d = copy(base);
                    ObjectNode task = (ObjectNode) d.path("tasks").get(index);
                    if (value.getKey() == null) {
                        task.remove(field);
                    } else {
                        task.set(field, value.getKey());
                    }
                    out.add(new Mutation(t + field + "=" + value.getKey(), d, value.getValue()));
                }
            }
            if (fanOut) {
                for (String field : List.of("from", "path", "maxItems", "extra")) {
                    for (JsonNode value : fanOutValues(field)) {
                        ObjectNode d = copy(base);
                        ObjectNode spec = (ObjectNode) d.path("tasks").get(index).path("fanOut");
                        if (value == null) {
                            spec.remove(field);
                        } else {
                            spec.set(field, value);
                        }
                        out.add(new Mutation(t + "fanOut." + field + "=" + value, d, false));
                    }
                }
            }
        }

        private static List<Map.Entry<JsonNode, Boolean>> values(String field, boolean fanOut) {
            List<Map.Entry<JsonNode, Boolean>> values = new ArrayList<>();
            java.util.function.Consumer<JsonNode> add = v -> values.add(new java.util.AbstractMap.SimpleEntry<>(v,
                    false));
            switch (field) {
                case "key" -> {
                    names().forEach(add);
                    add.accept(null);
                }
                case "handler" -> {
                    List.of("", " ", "\u00a0x", "\u2003", "echo").forEach(s -> add.accept(F.textNode(s)));
                    add.accept(F.numberNode(1));
                    add.accept(F.nullNode());
                    add.accept(null);
                }
                case "dependsOn" -> {
                    add.accept(F.arrayNode());
                    add.accept(F.nullNode());
                    add.accept(F.arrayNode().add("x").add("x"));
                    add.accept(F.arrayNode().add(""));
                    add.accept(F.arrayNode().add(1));
                    add.accept(F.arrayNode().addNull());
                    add.accept(F.textNode("x"));
                }
                case "input" -> {
                    add.accept(F.nullNode());
                    for (String s : List.of("${item}", "${index}", "${item.a.b}", "${x}", "$${x}", "${item.", "$",
                            "a$b", "$$", "${item.a..b}", "${item." + "a".repeat(65) + "}", "x${index}y${item}",
                            "${item.a.b.c.d.e.f.g.h}", "${item.a.b.c.d.e.f.g.h.i}", "\n${index}")) {
                        add.accept(F.textNode(s));
                        add.accept(F.objectNode().set("deep", F.arrayNode().add(F.textNode(s))));
                    }
                    add.accept(F.numberNode(1));
                    add.accept(F.objectNode().put("${x}", 1));
                }
                case "maxAttempts" -> integers(add, values, 1, 100);
                case "backoffMillis", "maxBackoffMillis" -> integers(add, values, 0, 3_600_000);
                case "timeoutMillis" -> integers(add, values, 1, 86_400_000);
                case "idempotencyKey" -> {
                    for (String s : List.of("", "\u2003", "\u00a0", "{runId}", "{index}", "{taskKey}", "{bad}", "{",
                            "}", "{{runId}", "{runId}}", "{runId}:{index}", "{workflow}-{taskKey}", "{run\nId}",
                            "{}", "x\n")) {
                        add.accept(F.textNode(s));
                    }
                    add.accept(F.nullNode());
                    add.accept(F.numberNode(1));
                }
                case "fanOut" -> {
                    if (!fanOut) {
                        add.accept(F.nullNode());
                        add.accept(F.textNode("x"));
                    }
                }
                case "extra" -> add.accept(F.numberNode(1));
                default -> throw new IllegalArgumentException(field);
            }
            return values;
        }

        private static void integers(java.util.function.Consumer<JsonNode> add,
                List<Map.Entry<JsonNode, Boolean>> values, int min, int max) {
            for (long v : new long[] {(long) min - 1, min, max, (long) max + 1, 3_000_000_000L}) {
                add.accept(F.numberNode(v));
            }
            WRONG_TYPES.forEach(add);
            add.accept(F.nullNode());
            values.add(new java.util.AbstractMap.SimpleEntry<>(F.numberNode(Math.max(min, 1) + 0.0), true));
        }

        private static List<JsonNode> fanOutValues(String field) {
            List<JsonNode> values = new ArrayList<>();
            switch (field) {
                case "from" -> {
                    values.addAll(names());
                    values.add(null);
                }
                case "path" -> {
                    for (String s : List.of("$", "$.a", "$.a.b.c.d.e.f.g.h", "$.a.b.c.d.e.f.g.h.i", "$.", "$..a",
                            "$[0]", "$.*", "a", "$.a\n", "$.a b", "$." + "a".repeat(64), "$." + "a".repeat(65))) {
                        values.add(F.textNode(s));
                    }
                    values.add(F.nullNode());
                    values.add(F.numberNode(1));
                }
                case "maxItems" -> {
                    for (int v : new int[] {0, 1, 100}) {
                        values.add(F.numberNode(v));
                    }
                    values.add(F.textNode("5"));
                    values.add(F.nullNode());
                }
                case "extra" -> values.add(F.numberNode(1));
                default -> throw new IllegalArgumentException(field);
            }
            return values;
        }
    }
}
