package dev.flowyard.api.run;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.run.RunRepository.EdgeRow;
import dev.flowyard.api.run.RunRepository.FanOutRow;
import dev.flowyard.api.run.RunRepository.RunRow;
import dev.flowyard.api.run.RunRepository.RunSummaryRow;
import dev.flowyard.api.run.RunRepository.TaskRow;
import dev.flowyard.api.web.ConflictException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.web.NotFoundException;
import dev.flowyard.common.execution.RunCancellation;
import dev.flowyard.common.workflow.FanOut;
import dev.flowyard.common.workflow.FanOutSpec;
import dev.flowyard.common.workflow.TaskDefinition;
import dev.flowyard.common.workflow.WorkflowDefinition;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Creates runs by expanding a workflow definition into task instances and edges, and reads them back. */
@Service
public class RunService {

    /** A run with its full task graph. */
    public record RunGraph(RunRow run, List<TaskRow> tasks, List<Edge> edges, List<FanOutView> fanOuts) {
    }

    /** An edge; {@code fanOut} is the fan-out key on a structural edge ({@code from -> join}), else null. */
    public record Edge(String parentKey, String childKey, String fanOut) {
    }

    /**
     * One fan-out of the run's definition (ADR 0006). {@code expanded} once its source has succeeded, then
     * {@code count} is the number of children (0 for an empty list); null before.
     */
    public record FanOutView(String key, String from, String path, String handler, int maxAttempts, int maxItems,
            List<String> joins, boolean expanded, Integer count) {
    }

    public record RunPage(List<RunSummaryRow> items, int page, int size, long total) {
    }

    private final RunCreator creator;
    private final RunRepository runs;
    private final JsonSupport json;
    private final RunCancellation cancellation;

    public RunService(RunCreator creator, RunRepository runs, JsonSupport json, RunCancellation cancellation) {
        this.creator = creator;
        this.runs = runs;
        this.json = json;
        this.cancellation = cancellation;
    }

    /** Creates a RUNNING run of the given (or latest) version in one transaction (see {@link RunCreator}). */
    @Transactional
    public UUID create(String workflowName, Integer version, JsonNode params) {
        return creator.create(workflowName, version, params);
    }

    /** As above, with the request's tenant and priority (either null to fall back, ADR 0010). */
    @Transactional
    public UUID create(String workflowName, Integer version, JsonNode params,
            dev.flowyard.common.workflow.Scheduling override) {
        return creator.create(workflowName, version, params, RunCreator.Origin.api(), override);
    }

    /** Fan-out entries by key, in definition order. */
    public static Map<String, TaskDefinition> fanOuts(WorkflowDefinition definition) {
        Map<String, TaskDefinition> fanOuts = new LinkedHashMap<>();
        definition.tasks().stream().filter(TaskDefinition::hasFanOut).forEach(t -> fanOuts.put(t.key(), t));
        return fanOuts;
    }

    /** Per fan-out key, the keys of the tasks that depend on it, in definition order. */
    public static Map<String, List<String>> joins(WorkflowDefinition definition,
            Map<String, TaskDefinition> fanOuts) {
        Map<String, List<String>> joins = new HashMap<>();
        for (TaskDefinition task : definition.tasks()) {
            if (task.hasFanOut()) {
                continue;
            }
            for (String dep : new LinkedHashSet<>(task.dependencies())) {
                if (fanOuts.containsKey(dep)) {
                    joins.computeIfAbsent(dep, k -> new ArrayList<>()).add(task.key());
                }
            }
        }
        return joins;
    }

    /**
     * Cancels an unfinished run and its unfinished tasks in one transaction under the run lock (see
     * {@link RunCancellation}) and returns the run as stored afterwards.
     */
    @Transactional
    public RunGraph cancel(UUID id) {
        RunCancellation.Result result = cancellation.cancel(id);
        return switch (result.status()) {
            case CANCELLED -> get(id);
            case NOT_FOUND -> throw new NotFoundException("run " + id + " not found");
            case ALREADY_FINISHED -> throw new ConflictException(
                    "run " + id + " already finished (" + result.runState() + ") and cannot be cancelled");
        };
    }

    /**
     * The run with tasks and edges in definition order; the children of a fan-out stand at the position of its
     * definition entry, in ascending index, and edges follow the same positions (child first, then parent).
     */
    @Transactional(readOnly = true)
    public RunGraph get(UUID id) {
        RunRow run = runs.findRun(id).orElseThrow(() -> new NotFoundException("run " + id + " not found"));
        WorkflowDefinition definition = json.readStored(run.definition(), WorkflowDefinition.class);
        Map<String, Integer> order = new HashMap<>();
        for (int i = 0; i < definition.tasks().size(); i++) {
            order.put(definition.tasks().get(i).key(), i);
        }
        Comparator<TaskRow> byPosition = Comparator
                .comparing((TaskRow t) -> order.getOrDefault(t.fanOutKey() != null ? t.fanOutKey() : t.taskKey(),
                        Integer.MAX_VALUE))
                .thenComparing(t -> t.fanOutIndex() == null ? -1 : t.fanOutIndex())
                .thenComparing(TaskRow::taskKey);
        List<TaskRow> tasks = new ArrayList<>(runs.findTasks(id));
        tasks.sort(byPosition);
        Map<String, Integer> position = new HashMap<>();
        for (int i = 0; i < tasks.size(); i++) {
            position.put(tasks.get(i).taskKey(), i);
        }
        Comparator<String> byTask = Comparator.comparing(key -> position.getOrDefault(key, Integer.MAX_VALUE));

        Map<String, TaskDefinition> fanOuts = fanOuts(definition);
        Map<String, TaskDefinition> byKey = new HashMap<>();
        definition.tasks().forEach(t -> byKey.put(t.key(), t));
        List<Edge> edges = new ArrayList<>();
        for (EdgeRow e : runs.findEdges(id)) {
            edges.add(new Edge(e.parentKey(), e.childKey(), structuralFanOut(e, byKey.get(e.childKey()), fanOuts)));
        }
        edges.sort(Comparator.comparing(Edge::childKey, byTask).thenComparing(Edge::parentKey, byTask));
        return new RunGraph(run, tasks, edges, fanOutViews(id, definition, fanOuts, tasks));
    }

    /**
     * The fan-out key of a structural edge: the child is a definition task that lists a fan-out whose source is the
     * edge's parent, and does not also list the parent itself.
     */
    private static String structuralFanOut(EdgeRow edge, TaskDefinition child, Map<String, TaskDefinition> fanOuts) {
        if (child == null || fanOuts.isEmpty() || child.dependencies().contains(edge.parentKey())) {
            return null;
        }
        for (String dep : child.dependencies()) {
            TaskDefinition fanOut = fanOuts.get(dep);
            if (fanOut != null && edge.parentKey().equals(fanOut.fanOut().from())) {
                return dep;
            }
        }
        return null;
    }

    private List<FanOutView> fanOutViews(UUID runId, WorkflowDefinition definition,
            Map<String, TaskDefinition> fanOuts, List<TaskRow> tasks) {
        if (fanOuts.isEmpty()) {
            return List.of();
        }
        Map<String, Integer> stampedMaxItems = new HashMap<>();
        for (FanOutRow row : runs.findFanOuts(runId)) {
            for (FanOutSpec spec : json.readStored(row.fanOut(), FanOutSpec[].class)) {
                stampedMaxItems.put(spec.key(), spec.maxItems());
            }
        }
        Map<String, TaskRow> rowsByKey = new HashMap<>();
        Map<String, Integer> children = new HashMap<>();
        for (TaskRow task : tasks) {
            rowsByKey.put(task.taskKey(), task);
            if (task.fanOutKey() != null) {
                children.merge(task.fanOutKey(), 1, Integer::sum);
            }
        }
        Map<String, List<String>> joins = joins(definition, fanOuts);
        List<FanOutView> views = new ArrayList<>();
        for (TaskDefinition fanOut : fanOuts.values()) {
            FanOut block = fanOut.fanOut();
            TaskRow source = rowsByKey.get(block.from());
            boolean expanded = source != null && source.fanOutExpanded();
            int maxItems = stampedMaxItems.getOrDefault(fanOut.key(),
                    block.maxItems() == null ? FanOut.DEFAULT_MAX_ITEMS : block.maxItems());
            views.add(new FanOutView(fanOut.key(), block.from(), block.path() == null ? FanOut.DEFAULT_PATH
                    : block.path(), fanOut.handler(), fanOut.maxAttempts() == null
                            ? TaskDefinition.DEFAULT_MAX_ATTEMPTS : fanOut.maxAttempts(), maxItems,
                    joins.getOrDefault(fanOut.key(), List.of()), expanded,
                    expanded ? children.getOrDefault(fanOut.key(), 0) : null));
        }
        return views;
    }

    @Transactional(readOnly = true)
    public RunPage list(String workflowName, int page, int size) {
        return list(workflowName, null, page, size);
    }

    @Transactional(readOnly = true)
    public RunPage list(String workflowName, UUID triggerId, int page, int size) {
        return list(workflowName, triggerId, null, page, size);
    }

    @Transactional(readOnly = true)
    public RunPage list(String workflowName, UUID triggerId, UUID rerunOf, int page, int size) {
        return list(workflowName, triggerId, rerunOf, null, page, size);
    }

    /** As above, optionally for one tenant (ADR 0010). */
    @Transactional(readOnly = true)
    public RunPage list(String workflowName, UUID triggerId, UUID rerunOf, String tenant, int page, int size) {
        return new RunPage(runs.listRuns(workflowName, triggerId, rerunOf, tenant, size, (long) page * size), page,
                size, runs.countRuns(workflowName, triggerId, rerunOf, tenant));
    }

    /** The re-run origin of the run (ADR 0009), or null. */
    @Transactional(readOnly = true)
    public RunRepository.RerunRow rerun(UUID runId) {
        return runs.findRerun(runId).orElse(null);
    }

    /** The newest 20 re-runs of the run. */
    @Transactional(readOnly = true)
    public List<RunRepository.RerunRef> reruns(UUID runId) {
        return runs.findReruns(runId, 20);
    }

    /** The trigger that started the run, if any (null once its firing row is pruned). */
    @Transactional(readOnly = true)
    public RunRepository.RunTriggerRow trigger(UUID runId) {
        return runs.findTrigger(runId).orElse(null);
    }
}
