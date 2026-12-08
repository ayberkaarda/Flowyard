package dev.flowyard.worker.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.UUID;

/**
 * Everything a handler may use for one attempt.
 *
 * @param taskId task instance id
 * @param runId run id
 * @param taskKey task key from the workflow definition ({@code key[i]} for a fan-out child)
 * @param attempt 1 for the first execution, incremented on every claim
 * @param idempotencyKey stable across attempts of the same task; pass it on to side-effecting calls
 * @param input task input from the definition (a JSON null node when absent)
 * @param params run parameters (a JSON object, possibly empty)
 * @param fanIn for a join, the outputs of the fan-out children it waited for, by fan-out key:
 *              {@code {"resize": {"count": 2, "truncated": false, "items": [{"index": 0, "taskId": "...",
 *              "output": {...}}, ...]}}} in index order (ADR 0006); an empty object for every other task
 * @param log writes to {@code task_log}
 */
public record TaskContext(UUID taskId, UUID runId, String taskKey, int attempt, String idempotencyKey,
        JsonNode input, JsonNode params, JsonNode fanIn, TaskLogger log) {

    /** Context of a task that is not a join (empty {@code fanIn}). */
    public TaskContext(UUID taskId, UUID runId, String taskKey, int attempt, String idempotencyKey, JsonNode input,
            JsonNode params, TaskLogger log) {
        this(taskId, runId, taskKey, attempt, idempotencyKey, input, params, JsonNodeFactory.instance.objectNode(),
                log);
    }
}
