package dev.flowyard.api.history;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The folding rule of ADR 0009 ("history/snapshot"), applied one whole transaction at a time by the caller: start
 * from {@code RUN_CREATED.tasks} (state, {@code attempt} 0, other fields null), add children at
 * {@code FAN_OUT_EXPANDED} ({@code READY}, {@code attempt} 0), copy {@code state}, {@code attempt}, {@code workerId}
 * and {@code error} of each {@code TASK_STATE} onto its task (creating it if unknown), set the run state from
 * {@code RUN_CREATED} and {@code RUN_STATE}. The web dashboard folds with the same rule.
 */
public final class HistoryFold {

    /** One task as of the folded position; {@code fanOutKey}/{@code fanOutIndex} for fan-out children. */
    public static final class Task {

        public final UUID id;
        public final String key;
        public String state;
        public int attempt;
        public String workerId;
        public String error;
        public String fanOutKey;
        public Integer fanOutIndex;
        public UUID copiedFromTaskId;
        public final long createdTx;
        public long lastChangeTx;

        Task(UUID id, String key, long tx) {
            this.id = id;
            this.key = key;
            this.createdTx = tx;
            this.lastChangeTx = tx;
        }
    }

    private final Map<UUID, Task> tasks = new LinkedHashMap<>();
    private String runState;
    private JsonNode workflow;

    public void apply(long tx, String kind, UUID taskId, String taskKey, JsonNode data) {
        switch (kind) {
            case "RUN_CREATED" -> {
                runState = text(data, "state");
                workflow = data.get("workflow");
                for (JsonNode t : data.path("tasks")) {
                    Task task = new Task(UUID.fromString(t.get("taskId").asText()), t.get("key").asText(), tx);
                    task.state = text(t, "state");
                    JsonNode fanOut = t.get("fanOut");
                    if (fanOut != null && !fanOut.isNull()) {
                        task.fanOutKey = fanOut.get("key").asText();
                        task.fanOutIndex = fanOut.get("index").asInt();
                    }
                    String copied = text(t, "copiedFromTaskId");
                    task.copiedFromTaskId = copied == null ? null : UUID.fromString(copied);
                    tasks.put(task.id, task);
                }
            }
            case "RUN_STATE" -> runState = text(data, "state");
            case "FAN_OUT_EXPANDED" -> {
                String fanOut = text(data, "fanOut");
                for (JsonNode t : data.path("tasks")) {
                    UUID id = UUID.fromString(t.get("taskId").asText());
                    Task task = tasks.computeIfAbsent(id, k -> new Task(id, t.get("key").asText(), tx));
                    task.state = "READY";
                    task.attempt = 0;
                    task.fanOutKey = fanOut;
                    task.fanOutIndex = t.get("index").asInt();
                    task.lastChangeTx = tx;
                }
            }
            case "TASK_STATE" -> {
                Task task = tasks.computeIfAbsent(taskId, k -> new Task(taskId, taskKey, tx));
                task.state = text(data, "state");
                task.attempt = data.path("attempt").asInt();
                task.workerId = text(data, "workerId");
                task.error = text(data, "error");
                task.lastChangeTx = tx;
            }
            default -> {
            }
        }
    }

    public Map<UUID, Task> tasks() {
        return tasks;
    }

    public String runState() {
        return runState;
    }

    public JsonNode workflow() {
        return workflow;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }
}
