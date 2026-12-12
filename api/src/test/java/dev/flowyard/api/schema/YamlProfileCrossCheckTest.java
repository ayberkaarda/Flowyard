package dev.flowyard.api.schema;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;

/**
 * The YAML profile against a YAML 1.1 implementation (ADR 0011, test 6): every document the profile accepts (the
 * corpus, the emitted sample and the example twins) means the same to SnakeYAML, and the YAML 1.1 reading recorded for
 * each refused scalar is what SnakeYAML actually reads.
 */
class YamlProfileCrossCheckTest {

    private static final Path YAML = Path.of("..", "schema", "conformance", "yaml");
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);

    /**
     * Loads with the root locale: SnakeYAML lowercases float scalars with the default locale, so under a Turkish locale
     * {@code -.Inf} becomes {@code -.ınf} and fails to load. The readings must not depend on the machine.
     */
    private static Object load(Path file) throws IOException {
        Locale previous = Locale.getDefault();
        Locale.setDefault(Locale.ROOT);
        try (InputStream in = Files.newInputStream(file)) {
            LoaderOptions options = new LoaderOptions();
            options.setNestingDepthLimit(100);
            options.setCodePointLimit(4 * 1024 * 1024);
            return new Yaml(options).load(in);
        } finally {
            Locale.setDefault(previous);
        }
    }

    /** Whether a SnakeYAML value equals a JSON value: numbers by value (as doubles when SnakeYAML read a double). */
    static boolean same(Object yaml, JsonNode json) {
        if (yaml == null) {
            return json.isNull();
        }
        if (yaml instanceof Boolean b) {
            return json.isBoolean() && json.booleanValue() == b;
        }
        if (yaml instanceof String s) {
            return json.isTextual() && json.textValue().equals(s);
        }
        if (yaml instanceof Double d) {
            return json.isNumber() && json.decimalValue().doubleValue() == d;
        }
        if (yaml instanceof Integer || yaml instanceof Long || yaml instanceof BigInteger) {
            return json.isNumber() && json.decimalValue().compareTo(new BigDecimal(yaml.toString())) == 0;
        }
        if (yaml instanceof List<?> list) {
            if (!json.isArray() || json.size() != list.size()) {
                return false;
            }
            for (int i = 0; i < list.size(); i++) {
                if (!same(list.get(i), json.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (yaml instanceof Map<?, ?> map) {
            if (!json.isObject() || json.size() != map.size()) {
                return false;
            }
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!(e.getKey() instanceof String key) || !json.has(key) || !same(e.getValue(), json.get(key))) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /** SnakeYAML's reading of a scalar as recorded in the corpus: {@code Boolean:true}, {@code null}, {@code Date}. */
    static String reading(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Date) {
            return "Date";
        }
        return value.getClass().getSimpleName() + ":" + value;
    }

    private static List<Path> files(Path dir, String suffix) throws IOException {
        try (Stream<Path> list = Files.list(dir)) {
            return list.filter(p -> p.getFileName().toString().endsWith(suffix)).sorted().toList();
        }
    }

    @Test
    void acceptedDocumentsMeanTheSameToAYaml11Reader() throws IOException {
        List<String> failures = new ArrayList<>();
        int count = 0;
        for (Path expected : files(YAML.resolve("cases"), ".expected.json")) {
            Path source = Path.of(expected.toString().replace(".expected.json", ".yaml"));
            count++;
            if (!same(load(source), JSON.readTree(expected.toFile()))) {
                failures.add(source.getFileName() + " reads as " + load(source));
            }
        }
        for (Path source : files(YAML.resolve("emitted"), ".yaml")) {
            Path json = Path.of(source.toString().replace(".yaml", ".json"));
            count++;
            if (!same(load(source), JSON.readTree(json.toFile()))) {
                failures.add("emitted/" + source.getFileName() + " reads as " + load(source));
            }
        }
        for (Path source : files(Path.of("..", "examples", "yaml"), ".yaml")) {
            String name = source.getFileName().toString().replace(".flowyard.yaml", ".json");
            JsonNode json = JSON.readTree(Path.of("..", "examples", name).toFile());
            ((com.fasterxml.jackson.databind.node.ObjectNode) json).remove("$schema");
            count++;
            if (!same(load(source), json)) {
                failures.add("examples/yaml/" + source.getFileName());
            }
        }
        assertThat(count).isGreaterThan(140);
        assertThat(failures).isEmpty();
    }

    @Test
    void theRecordedYaml11ReadingsOfRefusedScalarsAreSnakeYamls() throws IOException {
        List<String> failures = new ArrayList<>();
        int count = 0;
        for (Path error : files(YAML.resolve("cases"), ".error.json")) {
            JsonNode expected = JSON.readTree(error.toFile());
            if (!expected.has("yaml11")) {
                continue;
            }
            count++;
            Path source = Path.of(error.toString().replace(".error.json", ".yaml"));
            String actual;
            try {
                actual = reading(((Map<?, ?>) load(source)).get("v"));
            } catch (RuntimeException e) {
                actual = "error";
            }
            if (!actual.equals(expected.path("yaml11").asText())) {
                failures.add(source.getFileName() + ": recorded " + expected.path("yaml11").asText() + ", SnakeYAML "
                        + actual);
            }
        }
        assertThat(count).isGreaterThan(30);
        assertThat(failures).isEmpty();
    }

    /** The two escapes the profile refuses: recorded as SnakeYAML reads them, so the refusal's reason is measured. */
    @Test
    void theRefusedEscapesAreRecordedAsSnakeYamlReadsThem() throws IOException {
        for (String name : List.of("escape-slash", "escape-tab")) {
            JsonNode expected = JSON.readTree(YAML.resolve("cases").resolve(name + ".error.json").toFile());
            String actual;
            try {
                actual = reading(((Map<?, ?>) load(YAML.resolve("cases").resolve(name + ".yaml"))).get("v"));
            } catch (RuntimeException e) {
                actual = "error";
            }
            assertThat(actual).as(name).isEqualTo(expected.path("yaml11").asText());
        }
    }

}
