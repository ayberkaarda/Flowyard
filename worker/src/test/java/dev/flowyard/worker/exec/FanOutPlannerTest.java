package dev.flowyard.worker.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.flowyard.common.workflow.FanOutSpec;
import dev.flowyard.worker.exec.FanOutPlanner.FanOutException;
import dev.flowyard.worker.exec.FanOutPlanner.Plan;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The pure planning step of ADR 0006: substitution, keys, idempotency keys, path lookup and every violation. */
class FanOutPlannerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final FanOutPlanner planner = new FanOutPlanner(mapper);

    private FanOutSpec spec(List<String> path, int maxItems, int maxInputBytes, String inputJson) throws Exception {
        Object input = inputJson == null ? null : mapper.readValue(inputJson, Object.class);
        return new FanOutSpec(1, "resize", path, maxItems, maxInputBytes, "sleep", input, 3, 1000, 60000, 3600000,
                "run-1:{taskKey}:{index}", List.of("collect"));
    }

    private Plan plan(FanOutSpec spec, String outputJson) throws Exception {
        return planner.plan(spec, mapper.readTree(outputJson));
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text);
    }

    @Test
    void exactPlaceholdersKeepTheirTypeAndEmbeddedOnesBecomeText() throws Exception {
        FanOutSpec spec = spec(List.of("items"), 10, 65536, """
                {"millis": "${item.millis}", "whole": "${item}", "position": "${index}",
                 "url": "https://example.org/img/${item.name}?n=${index}&big=${item.big}",
                 "nested": [{"name": "${item.name}"}, 7, null, true], "plain": "no placeholder"}""");
        Plan plan = plan(spec, """
                {"items": [{"name": "a.png", "millis": 300, "big": true},
                           {"name": "b.png", "millis": 120, "big": false}]}""");

        assertThat(plan.children()).hasSize(2);
        JsonNode first = plan.children().get(0).input();
        assertThat(first.get("millis")).isEqualTo(json("300"));
        assertThat(first.get("millis").isIntegralNumber()).isTrue();
        assertThat(first.get("whole")).isEqualTo(json("{\"name\": \"a.png\", \"millis\": 300, \"big\": true}"));
        assertThat(first.get("position")).isEqualTo(json("0"));
        assertThat(first.get("url").asText()).isEqualTo("https://example.org/img/a.png?n=0&big=true");
        assertThat(first.get("nested")).isEqualTo(json("[{\"name\": \"a.png\"}, 7, null, true]"));
        assertThat(first.get("plain").asText()).isEqualTo("no placeholder");
        assertThat(plan.children().get(1).input().get("url").asText())
                .isEqualTo("https://example.org/img/b.png?n=1&big=false");
    }

    @Test
    void keysAndIdempotencyKeysFollowTheIndex() throws Exception {
        Plan plan = plan(spec(List.of(), 10, 65536, null), "[\"x\", \"y\", \"z\"]");
        assertThat(plan.children()).extracting(FanOutPlanner.Child::key)
                .containsExactly("resize[0]", "resize[1]", "resize[2]");
        assertThat(plan.children()).extracting(FanOutPlanner.Child::index).containsExactly(0, 1, 2);
        assertThat(plan.children()).extracting(FanOutPlanner.Child::idempotencyKey)
                .containsExactly("run-1:resize[0]:0", "run-1:resize[1]:1", "run-1:resize[2]:2");
        assertThat(plan.children()).allSatisfy(c -> assertThat(c.input()).isNull());
        JsonNode rows = mapper.readTree(planner.childrenJson(plan));
        assertThat(rows.get(2)).isEqualTo(json(
                "{\"idx\": 2, \"task_key\": \"resize[2]\", \"idempotency_key\": \"run-1:resize[2]:2\", \"input\": null}"));
    }

    @Test
    void pathIsFollowedThroughNestedObjects() throws Exception {
        Plan plan = plan(spec(List.of("a", "b"), 10, 65536, "{\"v\": \"${item}\"}"),
                "{\"a\": {\"b\": [1, [2], {\"c\": 3}]}}");
        assertThat(plan.children()).extracting(c -> c.input().get("v"))
                .containsExactly(json("1"), json("[2]"), json("{\"c\": 3}"));
        assertThat(plan(spec(List.of("a"), 10, 65536, null), "{\"a\": []}").children()).isEmpty();
    }

    @Test
    void everyViolationFailsWithItsMessage() throws Exception {
        assertThatThrownBy(() -> plan(spec(List.of("items"), 10, 65536, null), "{\"other\": 1}"))
                .isInstanceOf(FanOutException.class)
                .hasMessage("fan-out 'resize': $.items holds nothing, not an array");
        assertThatThrownBy(() -> plan(spec(List.of("items"), 10, 65536, null), "{\"items\": {\"a\": 1}}"))
                .hasMessage("fan-out 'resize': $.items holds an object, not an array");
        assertThatThrownBy(() -> planner.plan(spec(List.of(), 10, 65536, null), mapper.nullNode()))
                .hasMessage("fan-out 'resize': $ holds null, not an array");
        assertThatThrownBy(() -> plan(spec(List.of("items"), 2, 65536, null), "{\"items\": [1, 2, 3]}"))
                .hasMessage("fan-out 'resize': $.items holds 3 items; the limit is 2");
        assertThatThrownBy(() -> plan(spec(List.of(), 10, 40, "{\"v\": \"${item}\"}"),
                "[\"short\", \"" + "x".repeat(50) + "\"]"))
                .hasMessage("fan-out 'resize': the input of resize[1] is 58 bytes; the limit is 40");
        assertThatThrownBy(() -> plan(spec(List.of(), 10, 65536, "{\"millis\": \"${item.millis}\"}"),
                "[{\"millis\": 1}, {\"ms\": 2}]"))
                .hasMessage("fan-out 'resize': item 1 has no member 'millis' (${item.millis})");
        assertThatThrownBy(() -> plan(spec(List.of(), 10, 65536, "{\"url\": \"/img/${item.meta}\"}"),
                "[{\"meta\": {\"a\": 1}}]"))
                .hasMessage("fan-out 'resize': ${item.meta} of item 0 is an object; only a string, number or "
                        + "boolean can be inserted into text");
        assertThatThrownBy(() -> plan(spec(List.of(), 10, 65536, "{\"url\": \"/img/${item}\"}"), "[null]"))
                .hasMessageContaining("${item} of item 0 is null");
    }

    @Test
    void substitutedTextIsNeverScannedAgain() throws Exception {
        Plan plan = plan(spec(List.of(), 10, 65536, """
                {"exact": "${item}", "embedded": "x-${item}-y", "literal": "$${item} and $${index}"}"""),
                "[\"${index}\"]");
        JsonNode input = plan.children().getFirst().input();
        assertThat(input.get("exact").asText()).isEqualTo("${index}");
        assertThat(input.get("embedded").asText()).isEqualTo("x-${index}-y");
        assertThat(input.get("literal").asText()).isEqualTo("${item} and ${index}");
        // Object keys are never templates.
        Plan keys = plan(spec(List.of(), 10, 65536, "{\"${item}\": 1}"), "[\"a\"]");
        assertThat(keys.children().getFirst().input().has("${item}")).isTrue();
    }

    @Test
    void aNulCharacterInARenderedInputFailsTheAttempt() throws Exception {
        assertThatThrownBy(() -> plan(spec(List.of(), 10, 65536, "{\"name\": \"f-${item}\"}"),
                "[\"ok\", \"bad\\u0000\"]"))
                .hasMessage("fan-out 'resize': the input of resize[1] contains a NUL character (U+0000), which "
                        + "cannot be stored");
    }

    @Test
    void storedSpecsAreReadIgnoringUnknownFields() throws Exception {
        String stored = """
                [{"v": 1, "key": "k", "path": ["items"], "maxItems": 5, "maxInputBytes": 100, "handler": "echo",
                  "maxAttempts": 2, "backoffMillis": 0, "maxBackoffMillis": 0, "timeoutMillis": 1000,
                  "idempotencyKey": "{taskKey}", "joins": [], "future": true}]""";
        List<FanOutSpec> specs = planner.specs(stored);
        assertThat(specs).hasSize(1);
        assertThat(specs.getFirst().path()).containsExactly("items");
        List<Plan> plans = planner.plan(stored, "{\"items\": [1]}");
        assertThat(plans.getFirst().children().getFirst().idempotencyKey()).isEqualTo("k[0]");
    }
}
