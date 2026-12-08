package dev.flowyard.api.run;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.run.RunRepository.EdgeRow;
import dev.flowyard.api.run.RunRepository.NewTask;
import dev.flowyard.api.run.RunRepository.RunRow;
import dev.flowyard.api.run.RunRepository.RunSummaryRow;
import dev.flowyard.api.observability.Tracing;
import dev.flowyard.api.run.RunRepository.TaskRow;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.ConflictException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.web.NotFoundException;
import dev.flowyard.api.web.NulCharacters;
import dev.flowyard.api.workflow.WorkflowRepository.StoredWorkflow;
import dev.flowyard.api.workflow.WorkflowService;
import dev.flowyard.common.RunState;
import dev.flowyard.common.TaskState;
import dev.flowyard.common.execution.RunCancellation;
import dev.flowyard.common.workflow.IdempotencyKeys;
import dev.flowyard.common.workflow.TaskDefinition;
import dev.flowyard.common.workflow.WorkflowDefinition;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Creates runs by expanding a workflow definition into task instances and edges, and reads them back. */
@Service
public class RunService {

    /** A run with its full task graph. */
    public record RunGraph(RunRow run, List<TaskRow> tasks, List<EdgeRow> edges) {
    }

    public record RunPage(List<RunSummaryRow> items, int page, int size, long total) {
    }

    private final WorkflowService workflows;
    private final RunRepository runs;
    private final JsonSupport json;
    private final RunCancellation cancellation;

    public RunService(WorkflowService workflows, RunRepository runs, JsonSupport json,
            RunCancellation cancellation) {
        this.workflows = workflows;
        this.runs = runs;
        this.json = json;
        this.cancellation = cancellation;
    }

    /**
     * Creates a RUNNING run of the given (or latest) version: tasks without dependencies start READY,
     * all others PENDING. Run, tasks and edges are written in one transaction, tasks before edges.
     */
    @Transactional
    public UUID create(String workflowName, Integer version, JsonNode params) {
        if (params != null && !params.isNull() && !params.isObject()) {
            throw new BadRequestException("params must be a JSON object");
        }
        List<String> nul = params == null ? List.of() : NulCharacters.find(params, "params");
        if (!nul.isEmpty()) {
            throw new BadRequestException(String.join(", ", nul)
                    + ": contains the character U+0000, which cannot be stored");
        }
        StoredWorkflow stored = workflows.get(workflowName, version);
        WorkflowDefinition definition = workflows.parse(stored).normalized();

        UUID runId = UUID.randomUUID();
        runs.insertRun(runId, stored.id(), RunState.RUNNING.name(),
                params == null || params.isNull() ? "{}" : json.write(params));

        List<NewTask> tasks = new ArrayList<>();
        List<EdgeRow> edges = new ArrayList<>();
        for (TaskDefinition task : definition.tasks()) {
            TaskState state = task.dependencies().isEmpty() ? TaskState.READY : TaskState.PENDING;
            String key = IdempotencyKeys.render(task.idempotencyKey(), runId.toString(), stored.name(), task.key());
            tasks.add(new NewTask(task.key(), task.handler(), state.name(), task.maxAttempts(), key,
                    json.write(task.input()), task.backoffMillis(), task.maxBackoffMillis(), task.timeoutMillis()));
            task.dependencies().forEach(parent -> edges.add(new EdgeRow(parent, task.key())));
        }
        // Workers continue the trace of this request: their task spans are children of the current span.
        runs.insertTasks(runId, tasks, Tracing.currentTraceParent());
        runs.insertEdges(runId, edges);
        return runId;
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

    /** The run with tasks and edges in definition order. */
    @Transactional(readOnly = true)
    public RunGraph get(UUID id) {
        RunRow run = runs.findRun(id).orElseThrow(() -> new NotFoundException("run " + id + " not found"));
        WorkflowDefinition definition = json.readStored(run.definition(), WorkflowDefinition.class);
        Map<String, Integer> order = new HashMap<>();
        for (int i = 0; i < definition.tasks().size(); i++) {
            order.put(definition.tasks().get(i).key(), i);
        }
        Comparator<String> byDefinition = Comparator.comparing(key -> order.getOrDefault(key, Integer.MAX_VALUE));
        List<TaskRow> tasks = new ArrayList<>(runs.findTasks(id));
        tasks.sort(Comparator.comparing(TaskRow::taskKey, byDefinition));
        List<EdgeRow> edges = new ArrayList<>(runs.findEdges(id));
        edges.sort(Comparator.comparing(EdgeRow::childKey, byDefinition)
                .thenComparing(EdgeRow::parentKey, byDefinition));
        return new RunGraph(run, tasks, edges);
    }

    @Transactional(readOnly = true)
    public RunPage list(String workflowName, int page, int size) {
        return new RunPage(runs.listRuns(workflowName, size, (long) page * size), page, size,
                runs.countRuns(workflowName));
    }
}
