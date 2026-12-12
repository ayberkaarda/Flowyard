package dev.flowyard.api.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.workflow.WorkflowRepository.StoredWorkflow;
import dev.flowyard.api.workflow.WorkflowRepository.VersionInfo;
import dev.flowyard.api.workflow.WorkflowRepository.WorkflowSummary;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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

    /** Response of a dry run (ADR 0011). */
    record DryRunResponse(String name, String outcome, int version, JsonNode definition) {
    }

    private final WorkflowService service;
    private final JsonSupport json;
    private final DefinitionReader reader;

    WorkflowController(WorkflowService service, JsonSupport json, DefinitionReader reader) {
        this.service = service;
        this.json = json;
        this.reader = reader;
    }

    /**
     * 201 with the new version, or 200 with the latest version when the definition is unchanged. With
     * {@code dryRun=true}: 200 with what a registration would do, nothing written. The body is read by the strict
     * {@link DefinitionReader}; {@code application/json} and {@code application/*+json} only, other types are 415.
     */
    @PostMapping(consumes = {MediaType.APPLICATION_JSON_VALUE, "application/*+json"})
    ResponseEntity<?> register(@RequestParam(name = "dryRun", required = false) String dryRun,
            @RequestBody byte[] body) {
        if (dryRun(dryRun)) {
            WorkflowService.DryRun result = service.dryRun(reader.read(body));
            return ResponseEntity.ok(new DryRunResponse(result.name(), result.outcome().json(), result.version(),
                    json.tree(result.definition())));
        }
        WorkflowService.Registration registration = service.register(reader.read(body));
        StoredWorkflow stored = registration.workflow();
        URI location = UriComponentsBuilder.fromPath("/workflows/{name}/versions/{version}")
                .buildAndExpand(stored.name(), stored.version()).toUri();
        return ResponseEntity.status(registration.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .location(location)
                .body(toResponse(stored));
    }

    /**
     * {@code dryRun}: absent or exactly {@code false} registers, exactly {@code true} is a dry run, anything else
     * (empty, {@code 1}, {@code yes}, a repeated parameter, which arrives joined by a comma) is a 400, so a malformed
     * dry run never writes.
     */
    static boolean dryRun(String value) {
        if (value == null || value.equals("false")) {
            return false;
        }
        if (value.equals("true")) {
            return true;
        }
        throw new BadRequestException("dryRun must be true or false");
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
