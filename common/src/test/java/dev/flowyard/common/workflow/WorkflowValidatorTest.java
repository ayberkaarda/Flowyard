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
}
