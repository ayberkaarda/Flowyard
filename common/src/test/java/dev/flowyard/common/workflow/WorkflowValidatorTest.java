package dev.flowyard.common.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.flowyard.common.workflow.Violation.Code;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class WorkflowValidatorTest {

    private final WorkflowValidator validator = WorkflowValidator.withBuiltInHandlers();

    private static TaskDefinition task(String key, String... dependsOn) {
        return new TaskDefinition(key, "echo", List.of(dependsOn), Map.of("k", key), null, null);
    }

    private static WorkflowDefinition workflow(TaskDefinition... tasks) {
        return new WorkflowDefinition("wf", Arrays.asList(tasks));
    }

    private List<String> messages(List<Violation> violations, Code code) {
        return violations.stream().filter(v -> v.code() == code).map(Violation::message).toList();
    }

    @Test
    void diamondIsValid() {
        var violations = validator.validate(workflow(
                task("extract"), task("left", "extract"), task("right", "extract"), task("load", "left", "right")));
        assertEquals(List.of(), violations);
    }

    @Test
    void disconnectedComponentsAreValid() {
        var violations = validator.validate(workflow(task("a"), task("b", "a"), task("x"), task("y", "x"), task("z")));
        assertEquals(List.of(), violations);
    }

    @Test
    void cycleIsReportedAsPathInExecutionOrder() {
        // c -> a -> b -> c, plus an unrelated root and a task downstream of the cycle.
        var violations = validator.validate(workflow(
                task("root"), task("a", "c", "root"), task("b", "a"), task("c", "b"), task("after", "c")));
        assertEquals(List.of("dependency cycle: a -> b -> c -> a"), messages(violations, Code.CYCLE));
        assertEquals(1, violations.size());
        assertEquals("tasks", violations.get(0).path());
    }

    @Test
    void twoCyclesAreBothReported() {
        var violations = validator.validate(workflow(
                task("a", "b"), task("b", "a"), task("x", "z"), task("y", "x"), task("z", "y")));
        assertEquals(List.of("dependency cycle: a -> b -> a", "dependency cycle: x -> y -> z -> x"),
                messages(violations, Code.CYCLE));
    }

    @Test
    void cycleStartsAtTheTaskDefinedFirst() {
        var violations = validator.validate(workflow(task("m", "z"), task("z", "k"), task("k", "m")));
        assertEquals(List.of("dependency cycle: m -> k -> z -> m"), messages(violations, Code.CYCLE));
    }

    @Test
    void selfDependencyIsReportedWithoutACycle() {
        var violations = validator.validate(workflow(task("a"), task("b", "b")));
        assertEquals(1, violations.size());
        assertEquals(Code.SELF_DEPENDENCY, violations.get(0).code());
        assertEquals("tasks[1].dependsOn[0]", violations.get(0).path());
        assertEquals("task 'b' depends on itself", violations.get(0).message());
    }

    @Test
    void missingDependencyIsReported() {
        var violations = validator.validate(workflow(task("a"), task("b", "a", "ghost")));
        assertEquals(1, violations.size());
        assertEquals(Code.MISSING_DEPENDENCY, violations.get(0).code());
        assertEquals("tasks[1].dependsOn[1]", violations.get(0).path());
        assertEquals("task 'b' depends on unknown task 'ghost'", violations.get(0).message());
    }

    @Test
    void duplicateKeyIsReported() {
        var violations = validator.validate(workflow(task("a"), task("b"), task("a")));
        assertEquals(1, violations.size());
        assertEquals(Code.DUPLICATE_KEY, violations.get(0).code());
        assertEquals("tasks[2].key", violations.get(0).path());
        assertTrue(violations.get(0).message().contains("first used at tasks[0]"));
    }

    @Test
    void unknownHandlerIsReported() {
        var violations = validator.validate(workflow(
                new TaskDefinition("a", "rm.rf", null, null, null, null)));
        assertEquals(1, violations.size());
        assertEquals(Code.UNKNOWN_HANDLER, violations.get(0).code());
        assertEquals("tasks[0].handler", violations.get(0).path());
        assertTrue(violations.get(0).message().contains("'rm.rf'"));
    }

    @Test
    void configuredHandlersExtendTheKnownSet() {
        var custom = new WorkflowValidator(Set.of("echo", "custom.thing"));
        var definition = workflow(new TaskDefinition("a", "custom.thing", null, null, null, null));
        assertEquals(List.of(), custom.validate(definition));
        assertEquals(Code.UNKNOWN_HANDLER, validator.validate(definition).get(0).code());
    }

    @Test
    void emptyWorkflowIsRejected() {
        var violations = validator.validate(new WorkflowDefinition("wf", List.of()));
        assertEquals(Code.EMPTY_WORKFLOW, violations.get(0).code());
        assertEquals(Code.EMPTY_WORKFLOW, validator.validate(new WorkflowDefinition("wf", null)).get(0).code());
    }

    @Test
    void allViolationsAreCollected() {
        List<TaskDefinition> tasks = new ArrayList<>();
        tasks.add(new TaskDefinition("a", "nope", List.of("missing"), null, 0, "{runId}-{bogus}"));
        tasks.add(null);
        tasks.add(new TaskDefinition("bad key!", "echo", null, null, null, null));
        tasks.add(task("a", "a"));
        var violations = validator.validate(new WorkflowDefinition(" ", tasks));
        assertEquals(List.of(
                        "name", "tasks[0].handler", "tasks[0].maxAttempts", "tasks[0].idempotencyKey", "tasks[1]",
                        "tasks[2].key", "tasks[3].key", "tasks[0].dependsOn[0]", "tasks[3].dependsOn[0]"),
                violations.stream().map(Violation::path).toList());
    }

    @Test
    void largeChainHasNoStackProblems() {
        List<TaskDefinition> tasks = new ArrayList<>();
        tasks.add(task("t0", "t9999"));
        for (int i = 1; i < 10_000; i++) {
            tasks.add(task("t" + i, "t" + (i - 1)));
        }
        var violations = validator.validate(new WorkflowDefinition("long", tasks));
        assertEquals(1, violations.size());
        assertTrue(violations.get(0).message().startsWith("dependency cycle: t0 -> t1 -> t2"));
    }

    @Test
    void normalizedAppliesDefaults() {
        var normalized = workflow(new TaskDefinition("a", "echo", null, null, null, null)).normalized();
        assertEquals(List.of(), normalized.tasks().get(0).dependsOn());
        assertEquals(TaskDefinition.DEFAULT_MAX_ATTEMPTS, normalized.tasks().get(0).maxAttempts());
        assertEquals(TaskDefinition.DEFAULT_BACKOFF_MILLIS, normalized.tasks().get(0).backoffMillis());
        assertEquals(TaskDefinition.DEFAULT_MAX_BACKOFF_MILLIS, normalized.tasks().get(0).maxBackoffMillis());
        assertEquals(TaskDefinition.DEFAULT_TIMEOUT_MILLIS, normalized.tasks().get(0).timeoutMillis());
    }

    @Test
    void retrySettingsAreRangeChecked() {
        var ok = workflow(new TaskDefinition("a", "echo", null, null, 5, null, 0, 3_600_000, 1));
        assertEquals(List.of(), validator.validate(ok));

        var bad = workflow(new TaskDefinition("a", "echo", null, null, null, null, -1, 3_600_001, 0));
        assertEquals(List.of("tasks[0].backoffMillis", "tasks[0].maxBackoffMillis", "tasks[0].timeoutMillis"),
                validator.validate(bad).stream().map(Violation::path).toList());
        assertEquals("timeoutMillis must be between 1 and 86400000", validator.validate(bad).get(2).message());
    }

    @Test
    void idempotencyTemplateRendersPlaceholders() {
        assertEquals("r1:a", IdempotencyKeys.render(null, "r1", "wf", "a"));
        assertEquals("wf/a/r1/{x}", IdempotencyKeys.render("{workflow}/{taskKey}/{runId}/{x}", "r1", "wf", "a"));
        assertEquals(List.of("x"), IdempotencyKeys.unknownPlaceholders("{runId}{x}"));
    }

    @Test
    void cycleListIsCappedAndTheCapIsSignalled() {
        List<TaskDefinition> tasks = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            tasks.add(task("x" + i, "y" + i));
            tasks.add(task("y" + i, "x" + i));
        }
        var violations = validator.validate(new WorkflowDefinition("many", tasks));
        List<String> cycles = messages(violations, Code.CYCLE);
        assertEquals(WorkflowValidator.MAX_REPORTED_CYCLES + 1, cycles.size());
        assertEquals("dependency cycle: x0 -> y0 -> x0", cycles.get(0));
        assertEquals("only the first 10 cycles are listed; more exist among the 22 tasks that cannot be ordered",
                cycles.get(10));

        var exactlyTen = validator.validate(new WorkflowDefinition("ten", tasks.subList(0, 20)));
        assertEquals(10, messages(exactlyTen, Code.CYCLE).size());
        assertTrue(messages(exactlyTen, Code.CYCLE).stream().allMatch(m -> m.startsWith("dependency cycle:")));
    }

    @Test
    void limitsAreEnforced() {
        var strict = new WorkflowValidator(BuiltInHandlers.NAMES, new WorkflowLimits(3, 2, 2));

        var tooManyTasks = strict.validate(workflow(task("a"), task("b"), task("c"), task("d")));
        assertEquals(List.of("workflow has 4 tasks; the limit is 3"), messages(tooManyTasks, Code.LIMIT_EXCEEDED));

        var tooManyDeps = strict.validate(workflow(task("a"), task("b"), task("c", "a", "b", "missing")));
        assertEquals(List.of("task has 3 dependencies; the limit is 2",
                        "workflow has 3 dependencies in total; the limit is 2"),
                messages(tooManyDeps, Code.LIMIT_EXCEEDED));
        assertEquals("tasks[2].dependsOn", tooManyDeps.get(0).path());

        var tooManyEdges = strict.validate(workflow(task("a"), task("b", "a"), task("c", "a", "b")));
        assertEquals(List.of("workflow has 3 dependencies in total; the limit is 2"),
                messages(tooManyEdges, Code.LIMIT_EXCEEDED));

        assertEquals(List.of(), strict.validate(workflow(task("a"), task("b", "a"), task("c", "b"))));
    }

    // ---- Fan-out (ADR 0006). ----

    private static TaskDefinition fanOut(String key, FanOut block, Object input, String... dependsOn) {
        return new TaskDefinition(key, "sleep", List.of(dependsOn), input, null, null, null, null, null, block);
    }

    private static TaskDefinition fanOut(String key, String from) {
        return fanOut(key, new FanOut(from, "$.items", 10), Map.of("millis", "${item.millis}"));
    }

    private static List<String> paths(List<Violation> violations, Code code) {
        return violations.stream().filter(v -> v.code() == code).map(Violation::path).toList();
    }

    @Test
    void fanOutWithAJoinIsValid() {
        assertEquals(List.of(), validator.validate(workflow(task("list"), fanOut("resize", "list"),
                task("collect", "resize"), task("publish", "collect"))));
        // Several fan-outs, a join of two fan-outs and an ordinary task, a fan-out without any join.
        assertEquals(List.of(), validator.validate(workflow(task("list"), task("other"), fanOut("a", "list"),
                fanOut("b", "list"), fanOut("c", "other"), task("join", "a", "b", "other"))));
    }

    @Test
    void fanOutFieldsAreChecked() {
        var violations = validator.validate(workflow(task("list"),
                fanOut("a", new FanOut(null, null, null), null),
                fanOut("b", new FanOut(" ", null, null), null),
                fanOut("c", new FanOut("bad key!", null, null), null),
                fanOut("d", new FanOut("list", "items", null), null),
                fanOut("e", new FanOut("list", "$.items[0]", null), null),
                fanOut("f", new FanOut("list", "$.a..b", null), null),
                fanOut("g", new FanOut("list", "$.a.b.c.d.e.f.g.h.i", null), null),
                fanOut("h", new FanOut("list", "$.a.b.c.d.e.f.g.h", 0), null),
                fanOut("i", new FanOut("list", "$", 1001), null),
                fanOut("j", new FanOut("list", "$", 1000), null, "list")));
        assertEquals(List.of("tasks[1].fanOut.from", "tasks[2].fanOut.from", "tasks[3].fanOut.from",
                        "tasks[4].fanOut.path", "tasks[5].fanOut.path", "tasks[6].fanOut.path",
                        "tasks[7].fanOut.path", "tasks[8].fanOut.maxItems", "tasks[9].fanOut.maxItems",
                        "tasks[10].dependsOn"),
                paths(violations, Code.INVALID_FIELD));
        assertTrue(messages(violations, Code.INVALID_FIELD).contains(
                "maxItems must be between 1 and 1000 (max-fan-out-items)"));
        assertTrue(messages(violations, Code.INVALID_FIELD).contains(
                "a fan-out task must not have dependsOn; its only parent is fanOut.from"));
    }

    @Test
    void fanOutSourceMustBeAnOrdinaryTaskOfTheWorkflow() {
        var violations = validator.validate(workflow(task("list"), fanOut("a", "missing"), fanOut("b", "b"),
                fanOut("c", "list"), fanOut("d", "c")));
        assertEquals(List.of("tasks[1].fanOut.from"), paths(violations, Code.MISSING_DEPENDENCY));
        assertEquals(List.of("tasks[2].fanOut.from"), paths(violations, Code.SELF_DEPENDENCY));
        assertEquals(List.of("fan-out 'd' takes its items from fan-out 'c'; a fan-out source must be an ordinary task"),
                messages(violations, Code.NESTED_FAN_OUT));
        assertEquals(3, violations.size());
    }

    @Test
    void templatePlaceholdersAreChecked() {
        Map<String, Object> input = new java.util.LinkedHashMap<>();
        input.put("exact", "${item}");
        input.put("member", "${item.a.b_c-1}");
        input.put("index", "${index}");
        input.put("embedded", "https://example.org/${item.name}/${index}");
        input.put("literal", "$${item} costs $5");
        input.put("unknown", "${foo}");
        input.put("nested", Map.of("list", List.of("ok", "${item.}")));
        input.put("unclosed", "x ${item");
        input.put("keysAreNotTemplates", Map.of("${anything}", 1));
        var violations = validator.validate(workflow(task("list"),
                fanOut("resize", new FanOut("list", null, null), input)));
        assertEquals(List.of("tasks[1].input.unknown", "tasks[1].input.nested.list[1]", "tasks[1].input.unclosed"),
                paths(violations, Code.INVALID_FIELD));
        assertTrue(messages(violations, Code.INVALID_FIELD).getFirst().startsWith("unknown placeholder '${foo}'"));

        // ${...} in the input of an ordinary task is plain text.
        var ordinary = new TaskDefinition("a", "echo", null, Map.of("text", "${foo} ${item"), null, null);
        assertEquals(List.of(), validator.validate(workflow(ordinary)));
    }

    @Test
    void templateGrammarParsesExactEmbeddedAndLiteralForms() {
        assertTrue(FanOutTemplate.isExact(FanOutTemplate.parse("${item}")));
        assertTrue(FanOutTemplate.isExact(FanOutTemplate.parse("${index}")));
        assertEquals(List.of(new FanOutTemplate.Item(List.of("a", "b"))), FanOutTemplate.parse("${item.a.b}"));
        assertEquals(List.of(new FanOutTemplate.Text("${item}")), FanOutTemplate.parse("$${item}"));
        assertEquals(List.of(new FanOutTemplate.Text("/img/"), new FanOutTemplate.Item(List.of("name")),
                        new FanOutTemplate.Text("?i="), new FanOutTemplate.Index()),
                FanOutTemplate.parse("/img/${item.name}?i=${index}"));
        assertEquals(List.of(new FanOutTemplate.Text("")), FanOutTemplate.parse(""));
        assertEquals(List.of(new FanOutTemplate.Text("$5 and $ {x}")), FanOutTemplate.parse("$5 and $ {x}"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> FanOutTemplate.parse("${item.a.b.c.d.e.f.g.h.i}"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> FanOutTemplate.parse("${Item}"));
    }

    @Test
    void indexPlaceholderIsOnlyAllowedInAFanOutIdempotencyKey() {
        var ordinary = new TaskDefinition("a", "echo", null, null, null, "{runId}-{index}");
        var violations = validator.validate(workflow(ordinary));
        assertEquals(List.of("tasks[0].idempotencyKey"), paths(violations, Code.INVALID_FIELD));
        assertTrue(messages(violations, Code.INVALID_FIELD).getFirst().contains("{index} only in a fan-out task"));

        var child = new TaskDefinition("resize", "sleep", null, null, null, "{runId}/{taskKey}/{index}", null, null,
                null, new FanOut("a", null, null));
        assertEquals(List.of(), validator.validate(workflow(task("a"), child)));
    }

    @Test
    void fanOutIsRejectedWhenDisabled() {
        var disabled = new WorkflowValidator(BuiltInHandlers.NAMES, new WorkflowLimits(100, 10, 1000, 0, 1000));
        var violations = disabled.validate(workflow(task("list"), fanOut("resize", new FanOut("list", null, null),
                null)));
        assertEquals(List.of("fan-out is disabled on this server (max-fan-out-items is 0)"),
                messages(violations, Code.INVALID_FIELD));
        assertEquals(List.of(), disabled.validate(workflow(task("list"), task("b", "list"))));
    }

    @Test
    void aCycleThroughAFanOutIsReported() {
        var violations = validator.validate(workflow(task("list", "collect"), fanOut("resize", "list"),
                task("collect", "resize")));
        assertEquals(List.of("dependency cycle: list -> resize -> collect -> list"),
                messages(violations, Code.CYCLE));
    }

    @Test
    void staticRunBoundsAreEnforcedAtTheirEdge() {
        // 2 ordinary tasks + 10 children = 12 rows; edges: list -> collect (structural) + 10 x (1 + 1 join) = 21.
        var definition = workflow(task("list"), fanOut("resize", "list"), task("collect", "resize"));
        assertEquals(new WorkflowValidator.RunBounds(12, 21), WorkflowValidator.runBounds(definition.tasks(), 1000));
        assertEquals(List.of(), new WorkflowValidator(BuiltInHandlers.NAMES,
                new WorkflowLimits(100, 10, 21, 1000, 12)).validate(definition));

        var tasksOver = new WorkflowValidator(BuiltInHandlers.NAMES, new WorkflowLimits(100, 10, 21, 1000, 11))
                .validate(definition);
        assertEquals(List.of("a run of this workflow can have up to 12 tasks (ordinary tasks plus every fan-out's "
                + "maxItems); the limit (max-run-tasks) is 11"), messages(tasksOver, Code.LIMIT_EXCEEDED));
        var edgesOver = new WorkflowValidator(BuiltInHandlers.NAMES, new WorkflowLimits(100, 10, 20, 1000, 12))
                .validate(definition);
        assertEquals(List.of("a run of this workflow can have up to 21 dependencies (static, structural and "
                + "maxItems x (1 + joins) per fan-out); the limit (max-edges) is 20"),
                messages(edgesOver, Code.LIMIT_EXCEEDED));

        // Without maxItems the default (100, or the limit when lower) counts.
        var unbounded = workflow(task("list"), fanOut("resize", new FanOut("list", null, null), null));
        assertEquals(new WorkflowValidator.RunBounds(101, 100), WorkflowValidator.runBounds(unbounded.tasks(), 1000));
        assertEquals(new WorkflowValidator.RunBounds(6, 5), WorkflowValidator.runBounds(unbounded.tasks(), 5));
    }

    @Test
    void normalizationFillsTheFanOutDefaults() {
        var normalized = workflow(task("list"), fanOut("resize", new FanOut("list", null, null), null))
                .normalized(1000);
        assertEquals(new FanOut("list", "$", 100), normalized.tasks().get(1).fanOut());
        assertEquals(List.of(), normalized.tasks().get(1).dependsOn());
        assertEquals(new FanOut("list", "$", 20),
                workflow(fanOut("resize", new FanOut("list", null, null), null)).normalized(20).tasks().get(0).fanOut());
        assertEquals(null, normalized.tasks().get(0).fanOut());
        assertEquals(List.of("a", "b"), FanOut.members("$.a.b"));
        assertEquals(List.of(), FanOut.members("$"));
    }

    @Test
    void aFanOutIdempotencyKeyMustDifferPerChild() {
        java.util.function.Function<String, TaskDefinition> withKey = key -> new TaskDefinition("resize", "sleep",
                null, null, null, key, null, null, null, new FanOut("list", null, null));
        var shared = validator.validate(workflow(task("list"), withKey.apply("{runId}-{workflow}")));
        assertEquals(List.of("tasks[1].idempotencyKey"), paths(shared, Code.INVALID_FIELD));
        assertEquals(List.of("the idempotencyKey of a fan-out must contain {taskKey} or {index}; otherwise every "
                + "child gets the same key"), messages(shared, Code.INVALID_FIELD));
        assertEquals(List.of(), validator.validate(workflow(task("list"), withKey.apply("{runId}:{taskKey}"))));
        assertEquals(List.of(), validator.validate(workflow(task("list"), withKey.apply("{workflow}-{index}"))));
        assertEquals(List.of(), validator.validate(workflow(task("list"), withKey.apply(null))));
        // An ordinary task may use a fixed key.
        assertEquals(List.of(), validator.validate(workflow(new TaskDefinition("a", "echo", null, null, null,
                "{runId}"))));
    }
}
