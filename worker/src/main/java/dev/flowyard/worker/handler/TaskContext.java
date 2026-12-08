package dev.flowyard.worker.handler;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;

/**
 * Everything a handler may use for one attempt.
 *
 * @param taskId task instance id
 * @param runId run id
 * @param taskKey task key from the workflow definition
 * @param attempt 1 for the first execution, incremented on every claim
 * @param idempotencyKey stable across attempts of the same task; pass it on to side-effecting calls
 * @param input task input from the definition (a JSON null node when absent)
 * @param params run parameters (a JSON object, possibly empty)
 * @param log writes to {@code task_log}
 */
public record TaskContext(UUID taskId, UUID runId, String taskKey, int attempt, String idempotencyKey,
        JsonNode input, JsonNode params, TaskLogger log) {
}
