package dev.flowyard.api.task;

import com.fasterxml.jackson.databind.JsonNode;
import dev.flowyard.api.task.TaskRepository.AttemptRow;
import dev.flowyard.api.task.TaskRepository.LogRow;
import dev.flowyard.api.task.TaskRepository.TaskDetailRow;
import dev.flowyard.api.web.BadRequestException;
import dev.flowyard.api.web.JsonSupport;
import dev.flowyard.api.web.NotFoundException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class TaskController {

    static final int DEFAULT_LOG_LIMIT = 200;
    static final int MAX_LOG_LIMIT = 1000;

    private static final Pattern FAILURE = Pattern.compile("^attempt \\d+ of \\d+ failed \\((\\w+)\\)");

    /**
     * One attempt summarised from its log lines. {@code outcome} is SUCCEEDED, FAILED (retried), DEAD (last
     * attempt), RUNNING (the current attempt of a running task) or null when unknown (for example a lease that was
     * released on shutdown); {@code reason} is the failure reason.
     */
    record AttemptSummary(int attempt, OffsetDateTime firstTs, OffsetDateTime lastTs, int logLines,
            String workerId, String outcome, String reason) {
    }

    /** A fan-out child's fan-out key and item position (ADR 0006). */
    record FanOutRef(String key, int index) {
    }

    /** {@code fanOut}: null for a task of the definition, {@code {key, index}} for a fan-out child. */
    record TaskDetail(UUID id, UUID runId, String key, String taskKey, String handler, String state, int attempt,
            int maxAttempts, OffsetDateTime availableAt, OffsetDateTime leaseUntil, String workerId,
            String idempotencyKey, JsonNode input, JsonNode output, String error, OffsetDateTime createdAt,
            OffsetDateTime updatedAt, OffsetDateTime startedAt, OffsetDateTime finishedAt,
            List<AttemptSummary> attempts, FanOutRef fanOut, CopiedFrom copiedFrom) {
    }

    /** The row a re-run copied (ADR 0009), with the run it belonged to. */
    record CopiedFrom(UUID runId, UUID taskId) {
    }

    record LogLine(long id, int attempt, OffsetDateTime ts, String level, String message) {
    }

    record LogPage(List<LogLine> items, Long nextAfterId) {
    }

    private final TaskRepository tasks;
    private final JsonSupport json;

    TaskController(TaskRepository tasks, JsonSupport json) {
        this.tasks = tasks;
        this.json = json;
    }

    @GetMapping("/tasks/{id}")
    TaskDetail get(@PathVariable UUID id) {
        TaskDetailRow t = tasks.find(id).orElseThrow(() -> new NotFoundException("task " + id + " not found"));
        List<AttemptSummary> attempts = tasks.attempts(id).stream().map(a -> summarise(t, a)).toList();
        return new TaskDetail(t.id(), t.runId(), t.taskKey(), t.taskKey(), t.handler(), t.state(), t.attempt(),
                t.maxAttempts(), t.availableAt(), t.leaseUntil(), t.workerId(), t.idempotencyKey(),
                json.tree(t.input()), json.tree(t.output()), t.error(), t.createdAt(), t.updatedAt(), t.startedAt(),
                t.finishedAt(), attempts, t.fanOutKey() == null ? null : new FanOutRef(t.fanOutKey(),
                        t.fanOutIndex()), t.copiedFromTaskId() == null ? null
                        : new CopiedFrom(t.copiedFromRunId(), t.copiedFromTaskId()));
    }

    /**
     * Log lines with {@code id > afterId}, oldest first. {@code nextAfterId} is the id to pass next time: the last
     * returned id, or {@code afterId} again when nothing new was found.
     */
    @GetMapping("/tasks/{id}/logs")
    LogPage logs(@PathVariable UUID id, @RequestParam(required = false) Long afterId,
            @RequestParam(defaultValue = "" + DEFAULT_LOG_LIMIT) int limit) {
        if (limit < 1 || limit > MAX_LOG_LIMIT || (afterId != null && afterId < 0)) {
            throw new BadRequestException("limit must be between 1 and " + MAX_LOG_LIMIT
                    + " and afterId must be >= 0");
        }
        if (!tasks.exists(id)) {
            throw new NotFoundException("task " + id + " not found");
        }
        List<LogLine> items = tasks.logs(id, afterId == null ? 0 : afterId, limit).stream()
                .map((LogRow l) -> new LogLine(l.id(), l.attempt(), l.ts(), l.level(), l.message()))
                .toList();
        Long next = items.isEmpty() ? afterId : Long.valueOf(items.get(items.size() - 1).id());
        return new LogPage(items, next);
    }

    private static AttemptSummary summarise(TaskDetailRow task, AttemptRow row) {
        String outcome = null;
        String reason = null;
        String line = row.outcomeLine();
        if (line != null && line.endsWith(" succeeded")) {
            outcome = "SUCCEEDED";
        } else if (line != null) {
            Matcher failure = FAILURE.matcher(line);
            if (failure.find()) {
                reason = failure.group(1);
            }
            outcome = line.contains("no attempts left") ? "DEAD" : "FAILED";
        } else if (row.attempt() == task.attempt() && "RUNNING".equals(task.state())) {
            outcome = "RUNNING";
        }
        return new AttemptSummary(row.attempt(), row.firstTs(), row.lastTs(), row.lines(), row.workerId(), outcome,
                reason);
    }
}
