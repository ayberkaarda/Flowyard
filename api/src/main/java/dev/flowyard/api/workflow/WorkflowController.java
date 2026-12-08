package dev.flowyard.api.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.workflow.WorkflowRepository.StoredWorkflow;
import dev.flowyard.api.workflow.WorkflowRepository.VersionInfo;
import dev.flowyard.api.workflow.WorkflowRepository.WorkflowSummary;
import dev.flowyard.common.workflow.WorkflowDefinition;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

@RestController
@RequestMapping("/workflows")
class WorkflowController {

    record WorkflowVersionResponse(UUID id, String name, int version, OffsetDateTime createdAt, JsonNode definition) {
    }

    record WorkflowResponse(String name, WorkflowVersionResponse latest, List<VersionInfo> versions) {
    }

    record WorkflowList(List<WorkflowSummary> items) {
    }

    private final WorkflowService service;
    private final JsonSupport json;

    WorkflowController(WorkflowService service, JsonSupport json) {
        this.service = service;
        this.json = json;
    }

    /** 201 with the new version, or 200 with the latest version when the definition is unchanged. */
    @PostMapping
    ResponseEntity<WorkflowVersionResponse> register(@RequestBody WorkflowDefinition definition) {
        WorkflowService.Registration registration = service.register(definition);
        StoredWorkflow stored = registration.workflow();
        URI location = UriComponentsBuilder.fromPath("/workflows/{name}/versions/{version}")
                .buildAndExpand(stored.name(), stored.version()).toUri();
        return ResponseEntity.status(registration.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .location(location)
                .body(toResponse(stored));
    }

    @GetMapping
    WorkflowList list() {
        return new WorkflowList(service.list());
    }

    @GetMapping("/{name}")
    WorkflowResponse get(@PathVariable String name) {
        StoredWorkflow latest = service.get(name, null);
        return new WorkflowResponse(name, toResponse(latest), service.versions(name));
    }

    @GetMapping("/{name}/versions/{version}")
    WorkflowVersionResponse version(@PathVariable String name, @PathVariable int version) {
        return toResponse(service.get(name, version));
    }

    private WorkflowVersionResponse toResponse(StoredWorkflow stored) {
        return new WorkflowVersionResponse(stored.id(), stored.name(), stored.version(), stored.createdAt(),
                json.tree(stored.definition()));
    }
}
