package dev.flowyard.api.dlq;

import dev.flowyard.api.dlq.DlqRepository.DeadLetterRow;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.common.execution.DeadLetters.Requeue;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class DlqController {

    static final int MAX_PAGE_SIZE = 100;

    record TaskRef(UUID id, String key, String handler) {
    }

    record RunRef(UUID id, String state) {
    }

    record WorkflowRef(String name, int version) {
    }

    record DeadLetter(TaskRef task, RunRef run, WorkflowRef workflow, String reason, String lastError,
            int attempts, int maxAttempts, OffsetDateTime movedAt) {
    }

    record DlqResponse(List<DeadLetter> items, int page, int size, long total) {
    }

    record RequeueResponse(UUID taskId, String state, int attempt, UUID runId, String runState) {
    }

    private final DlqService service;

    DlqController(DlqService service) {
        this.service = service;
    }

    @GetMapping("/dlq")
    DlqResponse list(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new BadRequestException("page must be >= 0 and size between 1 and " + MAX_PAGE_SIZE);
        }
        DlqService.DlqPage result = service.list(page, size);
        return new DlqResponse(result.items().stream().map(DlqController::toResponse).toList(), result.page(),
                result.size(), result.total());
    }

    @PostMapping("/dlq/{taskId}/requeue")
    RequeueResponse requeue(@PathVariable UUID taskId) {
        Requeue result = service.requeue(taskId);
        return new RequeueResponse(taskId, result.taskState(), result.attempt(), result.runId(), result.runState());
    }

    private static DeadLetter toResponse(DeadLetterRow row) {
        return new DeadLetter(new TaskRef(row.taskId(), row.taskKey(), row.handler()),
                new RunRef(row.runId(), row.runState()), new WorkflowRef(row.workflowName(), row.workflowVersion()),
                row.reason(), row.lastError(), row.attempts(), row.maxAttempts(), row.movedAt());
    }
}
