package dev.flowyard.api.run;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.history.HistoryService;
import dev.flowyard.api.observability.Tracing;
import dev.flowyard.api.rerun.RerunService;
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

    /**
     * Optional body of {@code POST /workflows/{name}/runs}. {@code tenant} and {@code priority} override the
     * definition's {@code scheduling} block for this run (ADR 0010).
     */
    record CreateRunRequest(JsonNode params, Integer version, String tenant,
            @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = dev.flowyard.api.web.StrictInteger.class)
            Integer priority) {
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
            OffsetDateTime updatedAt, OffsetDateTime startedAt, OffsetDateTime finishedAt, FanOutRef fanOut,
            CopiedFrom copiedFrom) {
    }

    /** The row a re-run copied (ADR 0009), with the run it belonged to. */
    record CopiedFrom(UUID runId, UUID taskId) {
    }

    /** The re-run origin of a run (ADR 0009). */
    record RerunResponse(UUID sourceRunId, String fromTaskKey, UUID fromTaskId, int copied, int rerun, int run,
            int dropped, OffsetDateTime createdAt) {
    }

    record RerunRefResponse(UUID runId, String fromTaskKey, String state, OffsetDateTime createdAt) {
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
            List<EdgeResponse> edges, List<FanOutResponse> fanOuts, TriggerRef trigger, RerunResponse rerun,
            List<RerunRefResponse> reruns, HistoryService.Summary history, String tenant, int priority) {
    }

    private static final java.time.format.DateTimeFormatter ISO = java.time.format.DateTimeFormatter
            .ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC);

    record RunSummary(UUID id, String workflowName, int workflowVersion, String state, OffsetDateTime createdAt,
            OffsetDateTime finishedAt, JsonNode taskCounts, String tenant, int priority) {
    }

    record RunListResponse(List<RunSummary> items, int page, int size, long total) {
    }

    private final RunService service;
    private final JsonSupport json;
    private final Tracing tracing;
    private final HistoryService history;
    private final RerunService reruns;

    RunController(RunService service, JsonSupport json, Tracing tracing, HistoryService history,
            RerunService reruns) {
        this.service = service;
        this.json = json;
        this.tracing = tracing;
        this.history = history;
        this.reruns = reruns;
    }

    @PostMapping("/workflows/{name}/runs")
    ResponseEntity<RunResponse> create(@PathVariable String name,
            @RequestBody(required = false) CreateRunRequest request) {
        CreateRunRequest body = request == null ? new CreateRunRequest(null, null, null, null) : request;
        dev.flowyard.common.workflow.Scheduling override = schedulingOverride(body.tenant(), body.priority());
        // The span covers the whole transaction, commit included; its context is stored with every task.
        UUID id = tracing.inSpan("run create", Map.of("flowyard.workflow.name", name),
                () -> service.create(name, body.version(), body.params(), override));
        URI location = UriComponentsBuilder.fromPath("/runs/{id}").buildAndExpand(id).toUri();
        return ResponseEntity.created(location).body(toResponse(service.get(id)));
    }

    /** A request's tenant and priority, checked (400 when out of range); null when neither is set. */
    static dev.flowyard.common.workflow.Scheduling schedulingOverride(String tenant, Integer priority) {
        if (tenant != null && !dev.flowyard.common.workflow.Scheduling.validTenant(tenant)) {
            throw new BadRequestException("tenant must match "
                    + dev.flowyard.common.workflow.Scheduling.TENANT_PATTERN.pattern());
        }
        if (priority != null && !dev.flowyard.common.workflow.Scheduling.validPriority(priority)) {
            throw new BadRequestException("priority must be between 0 and 9");
        }
        return tenant == null && priority == null ? null
                : new dev.flowyard.common.workflow.Scheduling(tenant, priority);
    }

    /** Cancels a run that has not finished: 200 with the cancelled run, 409 when it already finished. */
    @PostMapping("/runs/{id}/cancel")
    RunResponse cancel(@PathVariable UUID id) {
        return toResponse(service.cancel(id));
    }

    /** Response of {@code POST /runs/{id}/rerun} (ADR 0009). */
    record RerunCreatedResponse(RunResponse run, RerunResponse rerun, boolean duplicate) {
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper EXACT = new com.fasterxml.jackson.databind
            .ObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature())
            .setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory.withExactBigDecimals(true));

    @GetMapping("/runs/{id}/rerun-preview")
    RerunService.Preview rerunPreview(@PathVariable UUID id, @RequestParam(required = false) String fromTask) {
        return reruns.preview(id, fromTask);
    }

    /**
     * Re-run from a node (ADR 0009). The body is read with exact numbers (no binary floating point), so the stored
     * params and the idempotency hash are the values that were sent.
     */
    @PostMapping("/runs/{id}/rerun")
    ResponseEntity<RerunCreatedResponse> rerun(@PathVariable UUID id,
            @org.springframework.web.bind.annotation.RequestHeader(value = "Idempotency-Key", required = false)
            String key, @RequestBody(required = false) String body) {
        if (key != null && !key.matches("[\\x21-\\x7E]{1,200}")) {
            throw new BadRequestException("Idempotency-Key must be 1 to 200 visible ASCII characters");
        }
        JsonNode tree;
        try {
            tree = body == null || body.isBlank() ? EXACT.createObjectNode() : EXACT.readTree(body);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new BadRequestException("the request body is not valid JSON");
        }
        if (!tree.isObject()) {
            throw new BadRequestException("the request body must be a JSON object");
        }
        for (java.util.Iterator<String> names = tree.fieldNames(); names.hasNext(); ) {
            String name = names.next();
            if (!name.equals("fromTask") && !name.equals("params") && !name.equals("tenant")
                    && !name.equals("priority")) {
                throw new BadRequestException("unknown field '" + name + "'");
            }
        }
        JsonNode params = tree.get("params");
        String paramsJson = null;
        if (params != null && !params.isNull()) {
            if (!params.isObject()) {
                throw new BadRequestException("params must be a JSON object");
            }
            List<String> nul = dev.flowyard.api.web.NulCharacters.find(params, "params");
            if (!nul.isEmpty()) {
                throw new BadRequestException(String.join(", ", nul)
                        + ": contains the character U+0000, which cannot be stored");
            }
            if (!params.isEmpty()) {
                try {
                    paramsJson = EXACT.writeValueAsString(params);
                } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                    throw new BadRequestException("params cannot be written");
                }
            }
        }
        JsonNode from = tree.get("fromTask");
        if (from != null && !from.isNull() && !from.isTextual()) {
            throw new BadRequestException("fromTask must be a string");
        }
        String fromTask = from == null || from.isNull() ? "" : from.asText();
        JsonNode tenantNode = tree.get("tenant");
        if (tenantNode != null && !tenantNode.isNull() && !tenantNode.isTextual()) {
            throw new BadRequestException("tenant must be a string");
        }
        JsonNode priorityNode = tree.get("priority");
        if (priorityNode != null && !priorityNode.isNull() && !priorityNode.isIntegralNumber()) {
            throw new BadRequestException("priority must be an integer between 0 and 9");
        }
        String tenant = tenantNode == null || tenantNode.isNull() ? null : tenantNode.textValue();
        Integer priority = null;
        if (priorityNode != null && !priorityNode.isNull()) {
            java.math.BigDecimal value = priorityNode.decimalValue();
            if (value.signum() < 0 || value.compareTo(java.math.BigDecimal.valueOf(9)) > 0) {
                throw new BadRequestException("priority must be between 0 and 9");
            }
            priority = value.intValueExact();
        }
        schedulingOverride(tenant, priority);
        RerunService.Created created = reruns.create(id, fromTask, paramsJson, key, tenant, priority);
        RunService.RunGraph graph = service.get(created.runId());
        RunResponse run = toResponse(graph);
        URI location = UriComponentsBuilder.fromPath("/runs/{id}").buildAndExpand(created.runId()).toUri();
        RerunCreatedResponse response = new RerunCreatedResponse(run, run.rerun(), created.duplicate());
        return created.duplicate() ? ResponseEntity.ok().location(location).body(response)
                : ResponseEntity.created(location).body(response);
    }

    @GetMapping("/runs/{id}")
    RunResponse get(@PathVariable UUID id) {
        return toResponse(service.get(id));
    }

    @GetMapping("/runs")
    RunListResponse list(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String workflow, @RequestParam(required = false) UUID trigger,
            @RequestParam(required = false) UUID rerunOf, @RequestParam(required = false) String tenant) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new BadRequestException("page must be >= 0 and size between 1 and " + MAX_PAGE_SIZE);
        }
        if (tenant != null && !dev.flowyard.common.workflow.Scheduling.validTenant(tenant)) {
            throw new BadRequestException("tenant must match "
                    + dev.flowyard.common.workflow.Scheduling.TENANT_PATTERN.pattern());
        }
        RunService.RunPage result = service.list(workflow, trigger, rerunOf, tenant, page, size);
        return new RunListResponse(result.items().stream().map(this::toSummary).toList(),
                result.page(), result.size(), result.total());
    }

    private RunSummary toSummary(RunSummaryRow row) {
        JsonNode counts = row.taskCounts() == null ? json.tree("{}") : json.tree(row.taskCounts());
        return new RunSummary(row.id(), row.workflowName(), row.workflowVersion(), row.state(), row.createdAt(),
                row.finishedAt(), counts, row.tenant(), row.priority());
    }

    RunResponse toResponse(RunService.RunGraph graph) {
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
        RunRepository.RerunRow x = service.rerun(run.id());
        RerunResponse rerun = x == null ? null : new RerunResponse(x.sourceRunId(), x.fromTaskKey(), x.fromTaskId(),
                x.copied(), x.rerun(), x.run(), x.dropped(), x.createdAt());
        List<RerunRefResponse> reruns = service.reruns(run.id()).stream()
                .map(ref -> new RerunRefResponse(ref.runId(), ref.fromTaskKey(), ref.state(), ref.createdAt()))
                .toList();
        return new RunResponse(run.id(), new WorkflowRef(run.workflowDefId(), run.workflowName(),
                run.workflowVersion()), run.state(), json.tree(run.params()), run.createdAt(), run.finishedAt(),
                counts, tasks, edges, fanOuts, trigger, rerun, reruns, history.summary(run.id()), run.tenant(),
                run.priority());
    }

    private TaskResponse toTask(TaskRow t) {
        return new TaskResponse(t.id(), t.taskKey(), t.taskKey(), t.handler(), t.state(), t.attempt(),
                t.maxAttempts(), t.availableAt(), t.leaseUntil(), t.workerId(), t.idempotencyKey(),
                t.hasOutput(), t.error(), t.createdAt(), t.updatedAt(), t.startedAt(), t.finishedAt(),
                t.fanOutKey() == null ? null : new FanOutRef(t.fanOutKey(), t.fanOutIndex()),
                t.copiedFromTaskId() == null ? null : new CopiedFrom(t.copiedFromRunId(), t.copiedFromTaskId()));
    }
}
