package dev.flowyard.api.run;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.history.CreationHistory;
import dev.flowyard.api.observability.Tracing;
import dev.flowyard.api.run.RunRepository.EdgeRow;
import dev.flowyard.api.run.RunRepository.NewTask;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.HandlerUnavailableException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.web.NotFoundException;
import dev.flowyard.api.web.NulCharacters;
import dev.flowyard.api.workflow.HandlerProperties;
import dev.flowyard.api.workflow.LimitsProperties;
import dev.flowyard.api.workflow.WorkflowRepository;
import dev.flowyard.api.workflow.WorkflowRepository.StoredWorkflow;
import dev.flowyard.common.RunState;
import dev.flowyard.common.TaskState;
import dev.flowyard.common.workflow.FanInSpec;
import dev.flowyard.common.workflow.FanOut;
import dev.flowyard.common.workflow.FanOutSpec;
import dev.flowyard.common.workflow.IdempotencyKeys;
import dev.flowyard.common.workflow.Scheduling;
import dev.flowyard.common.workflow.TaskDefinition;
import dev.flowyard.common.workflow.WorkflowDefinition;
import dev.flowyard.common.workflow.WorkflowValidator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Creates a run: expands a workflow definition into task instances and edges. Deliberately not transactional and
 * free of proxied calls: it runs in the caller's transaction, which is {@link RunService#create}'s for the REST
 * route and a savepoint of the firing transaction for triggers (ADR 0008). A failure there must only roll back to
 * the savepoint, so no {@code @Transactional} boundary may be crossed in between (it would mark the outer
 * transaction rollback-only). The workflow is read through the repository directly.
 */
@Component
public class RunCreator {

    /**
     * Where a run came from, recorded in its {@code RUN_CREATED} history entry (ADR 0009): {@code API},
     * {@code TRIGGER} (with the trigger and the firing source) or {@code RERUN} (with the source run and task key).
     */
    public record Origin(String kind, UUID triggerId, String triggerSource, UUID sourceRunId, String fromTaskKey) {

        public static Origin api() {
            return new Origin("API", null, null, null, null);
        }

        public static Origin trigger(UUID triggerId, String source) {
            return new Origin("TRIGGER", triggerId, source, null, null);
        }

        public static Origin rerun(UUID sourceRunId, String fromTaskKey) {
            return new Origin("RERUN", null, null, sourceRunId, fromTaskKey);
        }

        /** The {@code origin} object of {@code RUN_CREATED}. */
        public Map<String, Object> toJson() {
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("kind", kind);
            switch (kind) {
                case "TRIGGER" -> {
                    out.put("triggerId", triggerId);
                    out.put("triggerSource", triggerSource);
                }
                case "RERUN" -> {
                    out.put("sourceRunId", sourceRunId);
                    out.put("fromTaskKey", fromTaskKey);
                }
                default -> {
                }
            }
            return out;
        }
    }

    /**
     * The rows a definition expands to for one run (no fan-out children): tasks in definition order with their
     * initial state, and edges.
     */
    public record Expansion(List<NewTask> tasks, List<EdgeRow> edges) {
    }

    private final WorkflowRepository workflows;
    private final RunRepository runs;
    private final JsonSupport json;
    private final LimitsProperties limits;
    private final CreationHistory history;
    /** The handlers a run may use: the effective set of {@code flowyard.handlers} (ADR 0012, N8). */
    private final Set<String> handlers;

    /** A creator that accepts the built-in handler set (tests and tools). */
    public RunCreator(WorkflowRepository workflows, RunRepository runs, JsonSupport json, LimitsProperties limits,
            CreationHistory history) {
        this(workflows, runs, json, limits, history, new HandlerProperties(null, null));
    }

    @Autowired
    public RunCreator(WorkflowRepository workflows, RunRepository runs, JsonSupport json, LimitsProperties limits,
            CreationHistory history, HandlerProperties handlers) {
        this.workflows = workflows;
        this.runs = runs;
        this.json = json;
        this.limits = limits;
        this.history = history;
        this.handlers = Set.copyOf(handlers.effective());
    }

    /** {@link #create(String, Integer, JsonNode, Origin)} for a run started through the API. */
    public UUID create(String workflowName, Integer version, JsonNode params) {
        return create(workflowName, version, params, Origin.api());
    }

    /**
     * Creates a RUNNING run of the given (or latest) version: tasks without dependencies start READY,
     * all others PENDING. Run, tasks and edges are written in one transaction, tasks before edges.
     *
     * <p>A fan-out entry (ADR 0006) gets no row: its source row carries the fan-out ({@code fan_out}, with the limits
     * in force now stamped on it), every join gets the structural edge {@code from -> join} and {@code fan_in}. A
     * definition whose worst-case size no longer fits the current limits is refused.
     */
    public UUID create(String workflowName, Integer version, JsonNode params, Origin origin) {
        return create(workflowName, version, params, origin, null);
    }

    /**
     * As {@link #create(String, Integer, JsonNode, Origin)}, with the tenant and priority of {@code override} (the
     * start request or the trigger; either field null to fall back) over the definition's {@code scheduling} block,
     * then the workflow name and priority 5 (ADR 0010, decision 9). Run and task rows carry the resolved values.
     */
    public UUID create(String workflowName, Integer version, JsonNode params, Origin origin, Scheduling override) {
        if (params != null && !params.isNull() && !params.isObject()) {
            throw new BadRequestException("params must be a JSON object");
        }
        List<String> nul = params == null ? List.of() : NulCharacters.find(params, "params");
        if (!nul.isEmpty()) {
            throw new BadRequestException(String.join(", ", nul)
                    + ": contains the character U+0000, which cannot be stored");
        }
        StoredWorkflow stored = (version == null ? workflows.findLatest(workflowName)
                : workflows.find(workflowName, version)).orElseThrow(() -> new NotFoundException(version == null
                        ? "workflow '" + workflowName + "' not found"
                        : "workflow '" + workflowName + "' has no version " + version));
        WorkflowDefinition definition = clampFanOuts(json.readStored(stored.definition(), WorkflowDefinition.class)
                .normalized(limits.maxFanOutItems()));

        Scheduling scheduling = Scheduling.resolve(stored.name(), override, definition.scheduling());
        if (!Scheduling.validTenant(scheduling.tenant())) {
            throw new BadRequestException("tenant '" + scheduling.tenant() + "' must match "
                    + Scheduling.TENANT_PATTERN.pattern());
        }
        if (!Scheduling.validPriority(scheduling.priority())) {
            throw new BadRequestException("priority must be between " + Scheduling.MIN_PRIORITY + " and "
                    + Scheduling.MAX_PRIORITY);
        }

        UUID runId = UUID.randomUUID();
        history.begin();
        runs.insertRun(runId, stored.id(), RunState.RUNNING.name(),
                params == null || params.isNull() ? "{}" : json.write(params), scheduling.tenant(),
                scheduling.priority());
        Expansion expansion = expand(definition, runId, stored.name());
        // Workers continue the trace of this request: their task spans are children of the current span.
        runs.insertTasks(runId, expansion.tasks(), Tracing.currentTraceParent(), scheduling.tenant(),
                scheduling.priority());
        runs.insertEdges(runId, expansion.edges());
        history.record(runId, expansion.tasks().stream().map(NewTask::key).toList(), json.write(origin.toJson()));
        return runId;
    }

    /**
     * Expands a definition prepared by {@link #prepare} into the rows of run {@code runId}: tasks without
     * dependencies {@code READY}, all others {@code PENDING}; fan-out entries get no row (see {@link #create}).
     */
    public Expansion expand(WorkflowDefinition definition, UUID runId, String workflowName) {
        requireAvailableHandlers(definition);
        Map<String, TaskDefinition> fanOuts = RunService.fanOuts(definition);
        Map<String, List<String>> joins = RunService.joins(definition, fanOuts);
        Map<String, List<FanOutSpec>> specsBySource = new HashMap<>();
        for (TaskDefinition fanOut : fanOuts.values()) {
            FanOut block = fanOut.fanOut();
            specsBySource.computeIfAbsent(block.from(), k -> new ArrayList<>()).add(new FanOutSpec(
                    FanOutSpec.VERSION, fanOut.key(), FanOut.members(block.path()), block.maxItems(),
                    limits.maxInputBytes(), fanOut.handler(), fanOut.input(), fanOut.maxAttempts(),
                    fanOut.backoffMillis(), fanOut.maxBackoffMillis(), fanOut.timeoutMillis(),
                    IdempotencyKeys.renderFanOut(fanOut.idempotencyKey(), runId.toString(), workflowName),
                    joins.getOrDefault(fanOut.key(), List.of())));
        }

        List<NewTask> tasks = new ArrayList<>();
        List<EdgeRow> edges = new ArrayList<>();
        for (TaskDefinition task : definition.tasks()) {
            if (task.hasFanOut()) {
                continue;
            }
            TaskState state = task.dependencies().isEmpty() ? TaskState.READY : TaskState.PENDING;
            String key = IdempotencyKeys.render(task.idempotencyKey(), runId.toString(), workflowName, task.key());
            List<String> fanInKeys = new ArrayList<>();
            Set<String> parents = new LinkedHashSet<>();
            for (String dep : task.dependencies()) {
                TaskDefinition fanOut = fanOuts.get(dep);
                if (fanOut != null) {
                    fanInKeys.add(dep);
                    parents.add(fanOut.fanOut().from()); // the structural edge, deduplicated
                } else {
                    parents.add(dep);
                }
            }
            List<FanOutSpec> specs = specsBySource.get(task.key());
            tasks.add(new NewTask(task.key(), task.handler(), state.name(), task.maxAttempts(), key,
                    json.write(task.input()), task.backoffMillis(), task.maxBackoffMillis(), task.timeoutMillis(),
                    specs == null ? null : json.write(specs),
                    fanInKeys.isEmpty() ? null : json.write(new FanInSpec(fanInKeys, limits.maxFanInBytes()))));
            parents.forEach(parent -> edges.add(new EdgeRow(parent, task.key())));
        }
        return new Expansion(tasks, edges);
    }

    /**
     * Refuses a definition with a task, fan-out templates included, whose handler is not in the effective set. Handler
     * names are validated when a workflow is registered; this catches definitions stored before the set was narrowed
     * (ADR 0012, N8), on every path that creates task rows: runs, trigger firings and re-runs all expand here.
     */
    private void requireAvailableHandlers(WorkflowDefinition definition) {
        List<String> missing = definition.tasks().stream()
                .filter(t -> !handlers.contains(t.handler()))
                .map(t -> "task '" + t.key() + "' uses '" + t.handler() + "'")
                .toList();
        if (!missing.isEmpty()) {
            throw new HandlerUnavailableException("workflow '" + definition.name() + "' uses handlers this server "
                    + "does not run (flowyard.handlers): " + String.join(", ", missing));
        }
    }

    /**
     * The stored definition with the limits in force now applied to its fan-outs ({@code maxItems} clamped to
     * {@code max-fan-out-items}), without the worst-case size check of a new run (a re-run counts its own size).
     */
    public WorkflowDefinition prepare(String storedDefinition) {
        WorkflowDefinition definition = json.readStored(storedDefinition, WorkflowDefinition.class)
                .normalized(limits.maxFanOutItems());
        if (definition.tasks().stream().noneMatch(TaskDefinition::hasFanOut)) {
            return definition;
        }
        return new WorkflowDefinition(definition.name(), clamp(definition.tasks()), definition.scheduling());
    }

    private List<TaskDefinition> clamp(List<TaskDefinition> tasks) {
        return tasks.stream().map(t -> !t.hasFanOut() ? t
                : new TaskDefinition(t.key(), t.handler(), t.dependsOn(), t.input(), t.maxAttempts(),
                        t.idempotencyKey(), t.backoffMillis(), t.maxBackoffMillis(), t.timeoutMillis(),
                        new FanOut(t.fanOut().from(), t.fanOut().path(),
                                Math.min(t.fanOut().maxItems(), limits.maxFanOutItems())))).toList();
    }

    /**
     * Applies the limits in force now: {@code maxItems} is clamped to {@code max-fan-out-items}, and a definition
     * whose worst-case rows no longer fit {@code max-run-tasks} or {@code max-edges} is refused.
     */
    private WorkflowDefinition clampFanOuts(WorkflowDefinition definition) {
        if (definition.tasks().stream().noneMatch(TaskDefinition::hasFanOut)) {
            return definition;
        }
        if (limits.maxFanOutItems() == 0) {
            throw new BadRequestException("workflow '" + definition.name() + "' has a fan-out, but fan-out is disabled "
                    + "on this server (max-fan-out-items is 0)");
        }
        List<TaskDefinition> clamped = clamp(definition.tasks());
        WorkflowValidator.RunBounds bounds = WorkflowValidator.runBounds(clamped, limits.maxFanOutItems());
        if (bounds.tasks() > limits.maxRunTasks()) {
            throw new BadRequestException("a run of workflow '" + definition.name() + "' can have up to "
                    + bounds.tasks() + " tasks; the limit (max-run-tasks) is " + limits.maxRunTasks());
        }
        if (bounds.edges() > limits.maxEdges()) {
            throw new BadRequestException("a run of workflow '" + definition.name() + "' can have up to "
                    + bounds.edges() + " dependencies; the limit (max-edges) is " + limits.maxEdges());
        }
        return new WorkflowDefinition(definition.name(), clamped, definition.scheduling());
    }

}
