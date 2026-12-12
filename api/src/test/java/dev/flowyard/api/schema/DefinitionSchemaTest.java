package dev.flowyard.api.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The committed schema is what the generator derives from the model (ADR 0011, test 4). Rewrite it with
 * {@code ./gradlew :api:updateDefinitionSchema}.
 */
class DefinitionSchemaTest {

    static final Path SCHEMA = Path.of("..", "schema", "workflow-definition.schema.json");

    @Test
    void theCommittedSchemaIsTheGeneratedOne() throws IOException {
        String generated = DefinitionSchemaGenerator.text();
        if (Boolean.getBoolean("flowyard.updateSchema")) {
            Files.createDirectories(SCHEMA.getParent());
            Files.writeString(SCHEMA, generated, StandardCharsets.UTF_8);
        }
        String committed = Files.exists(SCHEMA) ? Files.readString(SCHEMA).replace("\r\n", "\n") : "";
        assertThat(committed)
                .as("schema/workflow-definition.schema.json is out of date; run ./gradlew :api:updateDefinitionSchema")
                .isEqualTo(generated);
    }

    @Test
    void theSchemaUsesOnlyTheListedKeywords() {
        List<String> unknown = new ArrayList<>();
        keywords(DefinitionSchemaGenerator.schema(), unknown);
        assertThat(unknown).isEmpty();
    }

    /** Walks schema positions (not property names or values) and collects keywords outside the list. */
    private static void keywords(JsonNode schema, List<String> unknown) {
        if (!schema.isObject()) {
            return;
        }
        for (Map.Entry<String, JsonNode> member : schema.properties()) {
            String keyword = member.getKey();
            JsonNode value = member.getValue();
            if (!DefinitionSchemaGenerator.KEYWORDS.contains(keyword)) {
                unknown.add(keyword);
            }
            switch (keyword) {
                case "properties", "$defs" -> value.properties().forEach(p -> keywords(p.getValue(), unknown));
                case "items", "additionalProperties", "if", "then", "else" -> keywords(value, unknown);
                case "anyOf" -> value.forEach(v -> keywords(v, unknown));
                default -> {
                }
            }
        }
    }

    record Extra(String name, java.util.List<String> tasks, String scheduling, String more) {
    }

    @Test
    void aRecordComponentWithoutARuleFailsTheGenerator() {
        assertThatThrownBy(() -> DefinitionSchemaGenerator.schema(Extra.class,
                dev.flowyard.common.workflow.TaskDefinition.class, dev.flowyard.common.workflow.FanOut.class,
                dev.flowyard.common.workflow.Scheduling.class))
                .hasMessage("no schema rule for Extra.more");
    }
}
