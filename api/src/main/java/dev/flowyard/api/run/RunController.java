package dev.flowyard.api.run;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.observability.Tracing;
import dev.flowyard.api.run.RunRepository.RunRow;
import dev.flowyard.api.run.RunRepository.RunSummaryRow;
import dev.flowyard.api.run.RunRepository.TaskRow;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.JsonSupport;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

@RestController
class RunController {

    static final int MAX_PAGE_SIZE = 100;

    /** Optional body of {@code POST /workflows/{name}/runs}. */
    record CreateRunRequest(JsonNode params, Integer version) {
    }

    record WorkflowRef(UUID id, String name, int version) {
    }

    /** A fan-out child's fan-out key and item position (ADR 0006). */
    record FanOutRef(String key, int index) {
    }

    /**
     * {@code key} and {@code taskKey} carry the same value ({@code taskKey} matches the event payloads). Input and
     * output are not part of the run payload (they can be large); {@code GET /tasks/{id}} serves them.
     * {@code fanOut} is null for a task of the definition and {@code {key, index}} for a fan-out child.
     */
    record TaskResponse(UUID id, String key, String taskKey, String handler, String state, int attempt,
            int maxAttempts, OffsetDateTime availableAt, OffsetDateTime leaseUntil, String workerId,
            String idempotencyKey, boolean hasOutput, String error, OffsetDateTime createdAt,
            OffsetDateTime updatedAt, OffsetDateTime startedAt, OffsetDateTime finishedAt, FanOutRef fanOut) {
    }

    /** {@code fanOut}: the fan-out key on a structural edge ({@code from -> join}), otherwise null. */
    record EdgeResponse(String parent, String child, String fanOut) {
    }

    /** One fan-out of the definition; {@code count} is null until {@code expanded}. */
    record FanOutResponse(String key, String from, String path, String handler, int maxAttempts, int maxItems,
            List<String> joins, boolean expanded, Integer count) {
    }

    /** The trigger that started the run (ADR 0008); {@code scheduledFor} only for cron slots. */
    record TriggerRef(UUID id, String name, String kind, long firingId, String source, String scheduledFor) {
    }

    record RunResponse(UUID id, WorkflowRef workflow, String state, JsonNode params, OffsetDateTime createdAt,
            OffsetDateTime finishedAt, Map<String, Integer> taskCounts, List<TaskResponse> tasks,
            List<EdgeResponse> edges, List<FanOutResponse> fanOuts, TriggerRef trigger) {
    }

    private static final java.time.format.DateTimeFormatter ISO = java.time.format.DateTimeFormatter
            .ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC);

    record RunSummary(UUID id, String workflowName, int workflowVersion, String state, OffsetDateTime createdAt,
            OffsetDateTime finishedAt, JsonNode taskCounts) {
    }

    record RunListResponse(List<RunSummary> items, int page, int size, long total) {
    }

    private final RunService service;
    private final JsonSupport json;
    private final Tracing tracing;

    RunController(RunService service, JsonSupport json, Tracing tracing) {
        this.service = service;
        this.json = json;
        this.tracing = tracing;
    }

    @PostMapping("/workflows/{name}/runs")
    ResponseEntity<RunResponse> create(@PathVariable String name,
            @RequestBody(required = false) CreateRunRequest request) {
        CreateRunRequest body = request == null ? new CreateRunRequest(null, null) : request;
        // The span covers the whole transaction, commit included; its context is stored with every task.
        UUID id = tracing.inSpan("run create", Map.of("flowyard.workflow.name", name),
                () -> service.create(name, body.version(), body.params()));
        URI location = UriComponentsBuilder.fromPath("/runs/{id}").buildAndExpand(id).toUri();
        return ResponseEntity.created(location).body(toResponse(service.get(id)));
    }

    /** Cancels a run that has not finished: 200 with the cancelled run, 409 when it already finished. */
    @PostMapping("/runs/{id}/cancel")
    RunResponse cancel(@PathVariable UUID id) {
        return toResponse(service.cancel(id));
    }

    @GetMapping("/runs/{id}")
    RunResponse get(@PathVariable UUID id) {
        return toResponse(service.get(id));
    }

    @GetMapping("/runs")
    RunListResponse list(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String workflow, @RequestParam(required = false) UUID trigger) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new BadRequestException("page must be >= 0 and size between 1 and " + MAX_PAGE_SIZE);
        }
        RunService.RunPage result = service.list(workflow, trigger, page, size);
        return new RunListResponse(result.items().stream().map(this::toSummary).toList(),
                result.page(), result.size(), result.total());
    }

    private RunSummary toSummary(RunSummaryRow row) {
        JsonNode counts = row.taskCounts() == null ? json.tree("{}") : json.tree(row.taskCounts());
        return new RunSummary(row.id(), row.workflowName(), row.workflowVersion(), row.state(), row.createdAt(),
                row.finishedAt(), counts);
    }

    private RunResponse toResponse(RunService.RunGraph graph) {
        RunRow run = graph.run();
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<TaskResponse> tasks = graph.tasks().stream().map(this::toTask).toList();
        tasks.forEach(t -> counts.merge(t.state(), 1, Integer::sum));
        List<EdgeResponse> edges = graph.edges().stream()
                .map(e -> new EdgeResponse(e.parentKey(), e.childKey(), e.fanOut()))
                .toList();
        List<FanOutResponse> fanOuts = graph.fanOuts().stream()
                .map(f -> new FanOutResponse(f.key(), f.from(), f.path(), f.handler(), f.maxAttempts(),
                        f.maxItems(), f.joins(), f.expanded(), f.count()))
                .toList();
        RunRepository.RunTriggerRow t = service.trigger(run.id());
        TriggerRef trigger = t == null ? null : new TriggerRef(t.id(), t.name(), t.kind(), t.firingId(), t.source(),
                t.scheduledFor() == null ? null : ISO.format(t.scheduledFor().toInstant()));
        return new RunResponse(run.id(), new WorkflowRef(run.workflowDefId(), run.workflowName(),
                run.workflowVersion()), run.state(), json.tree(run.params()), run.createdAt(), run.finishedAt(),
                counts, tasks, edges, fanOuts, trigger);
    }

    private TaskResponse toTask(TaskRow t) {
        return new TaskResponse(t.id(), t.taskKey(), t.taskKey(), t.handler(), t.state(), t.attempt(),
                t.maxAttempts(), t.availableAt(), t.leaseUntil(), t.workerId(), t.idempotencyKey(),
                t.hasOutput(), t.error(), t.createdAt(), t.updatedAt(), t.startedAt(), t.finishedAt(),
                t.fanOutKey() == null ? null : new FanOutRef(t.fanOutKey(), t.fanOutIndex()));
    }
}
