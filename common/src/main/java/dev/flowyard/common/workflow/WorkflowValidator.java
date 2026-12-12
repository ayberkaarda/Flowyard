package dev.flowyard.common.workflow;

import dev.flowyard.common.workflow.Violation.Code;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates workflow definitions. Collects every violation instead of stopping at the first one.
 *
 * <p>Cycles are detected with Kahn's algorithm; tasks left over after the topological sweep are then
 * searched for the actual cycles so they can be reported as paths such as {@code a -> b -> c -> a}.
 * Arrows follow execution order: {@code a -> b} means {@code b} depends on {@code a}.
 */
public final class WorkflowValidator {

    /** Names of workflows and task keys: URL-safe, starting with a letter or digit. */
    public static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");
    public static final int MAX_REPORTED_CYCLES = 10;

    private final Set<String> knownHandlers;
    private final WorkflowLimits limits;

    public WorkflowValidator(Set<String> knownHandlers, WorkflowLimits limits) {
        this.knownHandlers = Set.copyOf(knownHandlers);
        this.limits = limits;
    }

    public WorkflowValidator(Set<String> knownHandlers) {
        this(knownHandlers, WorkflowLimits.DEFAULT);
    }

    /** Validator that accepts only the built-in handlers, with default limits. */
    public static WorkflowValidator withBuiltInHandlers() {
        return new WorkflowValidator(BuiltInHandlers.NAMES);
    }

    /** Result of the cycle search: the cycles found, and how many tasks Kahn's algorithm could not order. */
    record CycleReport(List<List<String>> cycles, boolean truncated, int unorderedTasks) {
    }

    public Set<String> knownHandlers() {
        return knownHandlers;
    }

    public List<Violation> validate(WorkflowDefinition definition) {
        List<Violation> violations = new ArrayList<>();
        if (definition == null) {
            violations.add(new Violation(Code.INVALID_FIELD, "", "workflow definition is required"));
            return violations;
        }
        checkName(definition.name(), "name", "workflow name", violations);
        checkScheduling(definition.scheduling(), violations);

        List<TaskDefinition> tasks = definition.tasks();
        if (tasks == null || tasks.isEmpty()) {
            violations.add(new Violation(Code.EMPTY_WORKFLOW, "tasks", "workflow must contain at least one task"));
            return violations;
        }
        if (tasks.size() > limits.maxTasks()) {
            violations.add(new Violation(Code.LIMIT_EXCEEDED, "tasks",
                    "workflow has " + tasks.size() + " tasks; the limit is " + limits.maxTasks()));
            return violations;
        }
        long edgeCount = 0;
        boolean dependsOnTooLong = false;
        for (int i = 0; i < tasks.size(); i++) {
            TaskDefinition task = tasks.get(i);
            int deps = task == null ? 0 : task.dependencies().size();
            edgeCount += deps;
            if (deps > limits.maxDependsOn()) {
                dependsOnTooLong = true;
                violations.add(new Violation(Code.LIMIT_EXCEEDED, "tasks[" + i + "].dependsOn",
                        "task has " + deps + " dependencies; the limit is " + limits.maxDependsOn()));
            }
        }
        if (edgeCount > limits.maxEdges()) {
            violations.add(new Violation(Code.LIMIT_EXCEEDED, "tasks",
                    "workflow has " + edgeCount + " dependencies in total; the limit is " + limits.maxEdges()));
        }
        if (dependsOnTooLong || edgeCount > limits.maxEdges()) {
            // Graph analysis of an oversized definition is skipped on purpose.
            return violations;
        }

        // Keys in definition order; first occurrence wins for duplicates.
        Map<String, Integer> indexByKey = new LinkedHashMap<>();
        for (int i = 0; i < tasks.size(); i++) {
            TaskDefinition task = tasks.get(i);
            String path = "tasks[" + i + "]";
            if (task == null) {
                violations.add(new Violation(Code.INVALID_FIELD, path, "task must be an object"));
                continue;
            }
            if (checkName(task.key(), path + ".key", "task key", violations)) {
                Integer first = indexByKey.putIfAbsent(task.key(), i);
                if (first != null) {
                    violations.add(new Violation(Code.DUPLICATE_KEY, path + ".key",
                            "duplicate task key '" + task.key() + "' (first used at tasks[" + first + "])"));
                }
            }
            checkTaskFields(task, path, violations);
        }

        // Fan-out entries (ADR 0006) by key; a fan-out's only parent in the graph is its source.
        Map<String, TaskDefinition> fanOuts = new LinkedHashMap<>();
        for (int i = 0; i < tasks.size(); i++) {
            TaskDefinition task = tasks.get(i);
            if (task != null && task.hasFanOut() && task.key() != null
                    && Integer.valueOf(i).equals(indexByKey.get(task.key()))) {
                fanOuts.put(task.key(), task);
            }
        }

        // Edges parent -> child, restricted to well-formed references so the cycle check stays meaningful.
        Map<String, Set<String>> parents = new LinkedHashMap<>();
        indexByKey.keySet().forEach(key -> parents.put(key, new LinkedHashSet<>()));
        for (int i = 0; i < tasks.size(); i++) {
            TaskDefinition task = tasks.get(i);
            if (task == null) {
                continue;
            }
            boolean ownsKey = task.key() != null && Integer.valueOf(i).equals(indexByKey.get(task.key()));
            if (task.hasFanOut()) {
                checkFanOut(task, "tasks[" + i + "]", indexByKey, fanOuts, ownsKey ? parents : null, violations);
                continue;
            }
            if (task.dependsOn() == null) {
                continue;
            }
            Set<String> seen = new HashSet<>();
            for (int d = 0; d < task.dependsOn().size(); d++) {
                String dep = task.dependsOn().get(d);
                String path = "tasks[" + i + "].dependsOn[" + d + "]";
                if (dep == null || dep.isBlank()) {
                    violations.add(new Violation(Code.INVALID_FIELD, path, "dependency must be a non-blank task key"));
                } else if (!seen.add(dep)) {
                    violations.add(new Violation(Code.INVALID_FIELD, path,
                            "task '" + task.key() + "' lists dependency '" + dep + "' more than once"));
                } else if (dep.equals(task.key())) {
                    violations.add(new Violation(Code.SELF_DEPENDENCY, path,
                            "task '" + dep + "' depends on itself"));
                } else if (!indexByKey.containsKey(dep)) {
                    violations.add(new Violation(Code.MISSING_DEPENDENCY, path,
                            "task '" + task.key() + "' depends on unknown task '" + dep + "'"));
                } else if (ownsKey) {
                    parents.get(task.key()).add(dep);
                }
            }
        }

        CycleReport report = findCycles(parents);
        for (List<String> cycle : report.cycles()) {
            violations.add(new Violation(Code.CYCLE, "tasks", "dependency cycle: " + String.join(" -> ", cycle)));
        }
        if (report.truncated()) {
            violations.add(new Violation(Code.CYCLE, "tasks", "only the first " + MAX_REPORTED_CYCLES
                    + " cycles are listed; more exist among the " + report.unorderedTasks()
                    + " tasks that cannot be ordered"));
        }
        if (!fanOuts.isEmpty()) {
            checkRunBounds(tasks, fanOuts, limits, violations);
        }
        return violations;
    }

    /** The worst-case rows of one run of a definition with fan-outs (ADR 0006, static bounds). */
    public record RunBounds(long tasks, long edges) {
    }

    /**
     * Worst-case {@code task_instance} and {@code task_edge} rows of one run: ordinary tasks plus every fan-out's
     * {@code maxItems}; static edges, structural edges ({@code from -> join}) and {@code maxItems x (1 + joins)} per
     * fan-out. {@code maxItems} defaults as at registration, capped at {@code maxFanOutItems}. Only meaningful for a
     * definition whose fan-out fields are valid.
     */
    public static RunBounds runBounds(List<TaskDefinition> tasks, int maxFanOutItems) {
        Map<String, TaskDefinition> fanOuts = new LinkedHashMap<>();
        for (TaskDefinition task : tasks) {
            if (task != null && task.hasFanOut() && task.key() != null) {
                fanOuts.putIfAbsent(task.key(), task);
            }
        }
        long rows = 0;
        long edges = 0;
        Map<String, Integer> joins = new HashMap<>();
        for (TaskDefinition task : tasks) {
            if (task == null || task.hasFanOut()) {
                continue;
            }
            rows++;
            // An entry naming a fan-out becomes the structural edge from its source; others are static edges.
            edges += new LinkedHashSet<>(task.dependencies()).size();
            for (String dep : new LinkedHashSet<>(task.dependencies())) {
                if (fanOuts.containsKey(dep)) {
                    joins.merge(dep, 1, Integer::sum);
                }
            }
        }
        for (TaskDefinition fanOut : fanOuts.values()) {
            long items = fanOut.fanOut().effectiveMaxItems(maxFanOutItems);
            rows += items;
            edges += items * (1 + joins.getOrDefault(fanOut.key(), 0));
        }
        return new RunBounds(rows, edges);
    }

    private static void checkRunBounds(List<TaskDefinition> tasks, Map<String, TaskDefinition> fanOuts,
            WorkflowLimits limits, List<Violation> violations) {
        for (TaskDefinition fanOut : fanOuts.values()) {
            Integer max = fanOut.fanOut().maxItems();
            if (max != null && (max < 1 || max > limits.maxFanOutItems())) {
                return; // reported already; the bound would be meaningless
            }
        }
        RunBounds bounds = runBounds(tasks, limits.maxFanOutItems());
        if (bounds.tasks() > limits.maxRunTasks()) {
            violations.add(new Violation(Code.LIMIT_EXCEEDED, "tasks", "a run of this workflow can have up to "
                    + bounds.tasks() + " tasks (ordinary tasks plus every fan-out's maxItems); the limit "
                    + "(max-run-tasks) is " + limits.maxRunTasks()));
        }
        if (bounds.edges() > limits.maxEdges()) {
            violations.add(new Violation(Code.LIMIT_EXCEEDED, "tasks", "a run of this workflow can have up to "
                    + bounds.edges() + " dependencies (static, structural and maxItems x (1 + joins) per fan-out); "
                    + "the limit (max-edges) is " + limits.maxEdges()));
        }
    }

    /**
     * Rules of a fan-out entry (ADR 0006). Adds the edge {@code from -> task} to {@code parents} (when given) once
     * {@code from} is a valid reference, so the cycle check covers fan-outs.
     */
    private void checkFanOut(TaskDefinition task, String path, Map<String, Integer> indexByKey,
            Map<String, TaskDefinition> fanOuts, Map<String, Set<String>> parents, List<Violation> violations) {
        FanOut fanOut = task.fanOut();
        String at = path + ".fanOut";
        if (limits.maxFanOutItems() == 0) {
            violations.add(new Violation(Code.INVALID_FIELD, at,
                    "fan-out is disabled on this server (max-fan-out-items is 0)"));
        }
        if (!task.dependencies().isEmpty()) {
            violations.add(new Violation(Code.INVALID_FIELD, path + ".dependsOn",
                    "a fan-out task must not have dependsOn; its only parent is fanOut.from"));
        }
        String fanOutPath = fanOut.path();
        if (fanOutPath != null && !FanOut.PATH_PATTERN.matcher(fanOutPath).matches()) {
            violations.add(new Violation(Code.INVALID_FIELD, at + ".path", "path '" + fanOutPath
                    + "' must be $ or $.member.member (members [A-Za-z0-9_-]{1,64}, at most "
                    + FanOut.MAX_PATH_MEMBERS + "; no wildcards, filters or indexes)"));
        }
        Integer max = fanOut.maxItems();
        if (max != null && (max < 1 || max > Math.max(1, limits.maxFanOutItems()))) {
            violations.add(new Violation(Code.INVALID_FIELD, at + ".maxItems",
                    "maxItems must be between 1 and " + limits.maxFanOutItems() + " (max-fan-out-items)"));
        }
        if (task.input() != null) {
            for (String problem : FanOutTemplate.problems(task.input())) {
                int colon = problem.indexOf(": ");
                violations.add(new Violation(Code.INVALID_FIELD, path + ".input" + problem.substring(0, colon),
                        problem.substring(colon + 2)));
            }
        }
        String from = fanOut.from();
        if (from == null || from.isBlank()) {
            violations.add(new Violation(Code.INVALID_FIELD, at + ".from", "fanOut.from is required"));
        } else if (!NAME_PATTERN.matcher(from).matches()) {
            violations.add(new Violation(Code.INVALID_FIELD, at + ".from", "fanOut.from '" + from
                    + "' must match " + NAME_PATTERN.pattern()));
        } else if (from.equals(task.key())) {
            violations.add(new Violation(Code.SELF_DEPENDENCY, at + ".from",
                    "fan-out '" + from + "' takes its items from itself"));
        } else if (!indexByKey.containsKey(from)) {
            violations.add(new Violation(Code.MISSING_DEPENDENCY, at + ".from",
                    "fan-out '" + task.key() + "' takes its items from unknown task '" + from + "'"));
        } else if (fanOuts.containsKey(from)) {
            violations.add(new Violation(Code.NESTED_FAN_OUT, at + ".from", "fan-out '" + task.key()
                    + "' takes its items from fan-out '" + from + "'; a fan-out source must be an ordinary task"));
        } else if (parents != null) {
            parents.get(task.key()).add(from);
        }
    }

    /** The optional {@code scheduling} block (ADR 0010): a tenant key and a priority of 0 to 9. */
    private static void checkScheduling(Scheduling scheduling, List<Violation> violations) {
        if (scheduling == null) {
            return;
        }
        if (scheduling.tenant() != null && !Scheduling.validTenant(scheduling.tenant())) {
            violations.add(new Violation(Code.INVALID_FIELD, "scheduling.tenant", "tenant '"
                    + (scheduling.tenant().length() > 100 ? scheduling.tenant().substring(0, 100) + "..."
                            : scheduling.tenant())
                    + "' must match " + NAME_PATTERN.pattern()));
        }
        if (scheduling.priority() != null && !Scheduling.validPriority(scheduling.priority())) {
            violations.add(new Violation(Code.INVALID_FIELD, "scheduling.priority",
                    "priority must be between " + Scheduling.MIN_PRIORITY + " and " + Scheduling.MAX_PRIORITY));
        }
    }

    private boolean checkName(String value, String path, String what, List<Violation> violations) {
        if (value == null || value.isBlank()) {
            violations.add(new Violation(Code.INVALID_FIELD, path, what + " is required"));
            return false;
        }
        if (!NAME_PATTERN.matcher(value).matches()) {
            violations.add(new Violation(Code.INVALID_FIELD, path, what + " '" + value
                    + "' must match " + NAME_PATTERN.pattern()));
            return false;
        }
        return true;
    }

    private void checkTaskFields(TaskDefinition task, String path, List<Violation> violations) {
        if (task.handler() == null || task.handler().isBlank()) {
            violations.add(new Violation(Code.INVALID_FIELD, path + ".handler", "handler is required"));
        } else if (!knownHandlers.contains(task.handler())) {
            violations.add(new Violation(Code.UNKNOWN_HANDLER, path + ".handler",
                    "unknown handler '" + task.handler() + "'; known handlers: " + sorted(knownHandlers)));
        }
        Integer max = task.maxAttempts();
        if (max != null && (max < 1 || max > TaskDefinition.MAX_ATTEMPTS_LIMIT)) {
            violations.add(new Violation(Code.INVALID_FIELD, path + ".maxAttempts",
                    "maxAttempts must be between 1 and " + TaskDefinition.MAX_ATTEMPTS_LIMIT));
        }
        checkRange(task.backoffMillis(), 0, TaskDefinition.BACKOFF_LIMIT_MILLIS, path + ".backoffMillis",
                "backoffMillis", violations);
        checkRange(task.maxBackoffMillis(), 0, TaskDefinition.BACKOFF_LIMIT_MILLIS, path + ".maxBackoffMillis",
                "maxBackoffMillis", violations);
        checkRange(task.timeoutMillis(), 1, TaskDefinition.TIMEOUT_LIMIT_MILLIS, path + ".timeoutMillis",
                "timeoutMillis", violations);
        String template = task.idempotencyKey();
        if (template != null) {
            if (template.isBlank()) {
                violations.add(new Violation(Code.INVALID_FIELD, path + ".idempotencyKey",
                        "idempotencyKey must not be blank"));
            }
            Set<String> supported = task.hasFanOut() ? IdempotencyKeys.FAN_OUT_PLACEHOLDERS
                    : IdempotencyKeys.PLACEHOLDERS;
            List<String> unknown = IdempotencyKeys.unknownPlaceholders(template, supported);
            if (!unknown.isEmpty()) {
                violations.add(new Violation(Code.INVALID_FIELD, path + ".idempotencyKey",
                        "unknown placeholder(s) " + unknown + "; supported: " + sorted(supported)
                                + (unknown.contains("index") ? " ({index} only in a fan-out task)" : "")));
            } else if (task.hasFanOut() && !template.contains("{taskKey}") && !template.contains("{index}")) {
                violations.add(new Violation(Code.INVALID_FIELD, path + ".idempotencyKey",
                        "the idempotencyKey of a fan-out must contain {taskKey} or {index}; otherwise every child "
                                + "gets the same key"));
            }
        }
    }

    private static void checkRange(Integer value, int min, int max, String path, String field,
            List<Violation> violations) {
        if (value != null && (value < min || value > max)) {
            violations.add(new Violation(Code.INVALID_FIELD, path,
                    field + " must be between " + min + " and " + max));
        }
    }

    /**
     * Kahn's algorithm over the dependency graph; returns the cycles among the tasks it could not order.
     * Each cycle starts and ends with the same key, beginning at the task that appears first in the definition.
     *
     * <p>Every strongly connected component that contains a cycle yields at least one correct cycle path.
     * When several loops overlap inside one component, not all of them are necessarily listed.
     */
    static CycleReport findCycles(Map<String, Set<String>> parents) {
        Map<String, List<String>> children = new HashMap<>();
        Map<String, Integer> inDegree = new HashMap<>();
        for (var entry : parents.entrySet()) {
            inDegree.put(entry.getKey(), entry.getValue().size());
            for (String parent : entry.getValue()) {
                children.computeIfAbsent(parent, k -> new ArrayList<>()).add(entry.getKey());
            }
        }
        Deque<String> ready = new ArrayDeque<>();
        inDegree.forEach((key, degree) -> {
            if (degree == 0) {
                ready.add(key);
            }
        });
        while (!ready.isEmpty()) {
            String key = ready.poll();
            inDegree.remove(key);
            for (String child : children.getOrDefault(key, List.of())) {
                if (inDegree.merge(child, -1, Integer::sum) == 0) {
                    ready.add(child);
                }
            }
        }
        if (inDegree.isEmpty()) {
            return new CycleReport(List.of(), false, 0);
        }

        // Every remaining task has at least one remaining parent, so walking parent links must close a loop.
        List<String> order = new ArrayList<>(parents.keySet());
        Set<String> remaining = inDegree.keySet();
        Map<String, Integer> position = new HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            position.put(order.get(i), i);
        }
        Set<List<String>> cycles = new LinkedHashSet<>();
        Set<String> done = new HashSet<>();
        for (String start : order) {
            if (!remaining.contains(start) || done.contains(start)) {
                continue;
            }
            if (cycles.size() > MAX_REPORTED_CYCLES) {
                break;
            }
            // Iterative DFS along parent links; a link to a task on the current path is a cycle.
            List<String> path = new ArrayList<>();
            Map<String, Integer> onPath = new HashMap<>();
            Deque<java.util.Iterator<String>> iterators = new ArrayDeque<>();
            path.add(start);
            onPath.put(start, 0);
            iterators.push(parents.get(start).iterator());
            while (!iterators.isEmpty()) {
                if (cycles.size() > MAX_REPORTED_CYCLES) {
                    break;
                }
                var it = iterators.peek();
                if (!it.hasNext()) {
                    iterators.pop();
                    String finished = path.remove(path.size() - 1);
                    onPath.remove(finished);
                    done.add(finished);
                    continue;
                }
                String parent = it.next();
                if (!remaining.contains(parent) || done.contains(parent)) {
                    continue;
                }
                Integer at = onPath.get(parent);
                if (at != null) {
                    cycles.add(toFlowOrder(path.subList(at, path.size()), position));
                } else {
                    onPath.put(parent, path.size());
                    path.add(parent);
                    iterators.push(parents.get(parent).iterator());
                }
            }
        }
        // One cycle beyond the limit is searched for, so truncation is reported only when more really exist.
        List<List<String>> found = new ArrayList<>(cycles);
        boolean truncated = found.size() > MAX_REPORTED_CYCLES;
        return new CycleReport(truncated ? found.subList(0, MAX_REPORTED_CYCLES) : found, truncated,
                remaining.size());
    }

    /** Turns a parent-direction path into an execution-order cycle starting at the earliest-defined task. */
    private static List<String> toFlowOrder(List<String> parentPath, Map<String, Integer> position) {
        List<String> flow = new ArrayList<>(parentPath);
        Collections.reverse(flow);
        int first = 0;
        for (int i = 1; i < flow.size(); i++) {
            if (position.get(flow.get(i)) < position.get(flow.get(first))) {
                first = i;
            }
        }
        Collections.rotate(flow, -first);
        flow.add(flow.get(0));
        return List.copyOf(flow);
    }

    private static List<String> sorted(Set<String> values) {
        return values.stream().sorted().toList();
    }
}
