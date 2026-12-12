package dev.flowyard.worker.handler.builtin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.flowyard.worker.handler.Handler;
import dev.flowyard.worker.handler.TaskContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * The shared handler vectors under {@code conformance/handlers} (ADR 0012 test 20): the Java handlers must give the
 * outputs and messages the Go worker's handlers give. Outputs are compared with numbers as doubles; errors by the
 * exception's message (the worker stores it after the exception type, which the Go worker does not have).
 */
class SharedHandlerVectorsTest {

    private static final Path VECTORS = Path.of("..", "conformance", "handlers");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TestFactory
    Stream<DynamicTest> everyVectorPasses() throws IOException {
        Map<String, Handler> handlers = Map.of("echo", new EchoHandler(), "sleep", new SleepHandler(),
                "fail.randomly", new FailRandomlyHandler(new Random(7)), "collect", new CollectHandler());
        List<DynamicTest> tests = new ArrayList<>();
        try (Stream<Path> files = Files.list(VECTORS)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".json")).sorted().toList()) {
                JsonNode vectors = MAPPER.readTree(file.toFile());
                Handler handler = handlers.get(vectors.path("handler").asText());
                assertThat(handler).as(file.toString()).isNotNull();
                for (JsonNode c : vectors.path("cases")) {
                    tests.add(DynamicTest.dynamicTest(vectors.path("handler").asText() + "/" + c.path("name").asText(),
                            () -> check(handler, c)));
                }
            }
        }
        assertThat(tests).isNotEmpty();
        return tests.stream();
    }

    private static void check(Handler handler, JsonNode c) throws Exception {
        List<String> logs = new ArrayList<>();
        JsonNode fanIn = c.has("fanIn") ? c.get("fanIn") : JsonNodeFactory.instance.objectNode();
        TaskContext context = new TaskContext(UUID.randomUUID(), UUID.randomUUID(), "k", 1, "key",
                c.path("input"), JsonNodeFactory.instance.objectNode(), fanIn, (level, message) -> logs.add(message));
        JsonNode expect = c.path("expect");
        if (expect.path("any").asBoolean()) {
            try {
                handler.handle(context);
            } catch (Exception ignored) {
                // Either is fine.
            }
            return;
        }
        JsonNode output;
        try {
            output = handler.handle(context);
        } catch (Exception e) {
            if (expect.has("error")) {
                assertThat(e.getMessage()).isEqualTo(expect.get("error").asText());
                return;
            }
            if (expect.has("errorPrefix")) {
                assertThat(e.getMessage()).startsWith(expect.get("errorPrefix").asText());
                return;
            }
            throw e;
        }
        if (expect.has("error") || expect.has("errorPrefix")) {
            fail("expected an error, got " + output);
        }
        assertThat(asDoubles(output)).isEqualTo(asDoubles(expect.get("output")));
        for (JsonNode line : expect.path("logs")) {
            assertThat(logs).contains(line.asText());
        }
        if (expect.has("orderedKeys")) {
            List<String> keys = new ArrayList<>();
            output.fieldNames().forEachRemaining(keys::add);
            List<String> expected = new ArrayList<>();
            expect.get("orderedKeys").forEach(k -> expected.add(k.asText()));
            assertThat(keys).isEqualTo(expected);
        }
    }

    /** The value with every number as a double, and null for an absent output. */
    private static Object asDoubles(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isNumber()) {
            return node.doubleValue();
        }
        if (node.isArray()) {
            List<Object> out = new ArrayList<>();
            node.forEach(e -> out.add(asDoubles(e)));
            return out;
        }
        if (node.isObject()) {
            Map<String, Object> out = new java.util.TreeMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> f = fields.next();
                out.put(f.getKey(), asDoubles(f.getValue()));
            }
            return out;
        }
        return node.isTextual() ? node.textValue() : node.toString();
    }
}
