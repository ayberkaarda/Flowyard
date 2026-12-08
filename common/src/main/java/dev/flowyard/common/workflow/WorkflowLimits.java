package dev.flowyard.common.workflow;

/**
 * Size limits applied to workflow definitions, so that one request cannot make every run expand into an
 * unbounded number of rows.
 *
 * @param maxTasks       tasks per workflow (entries of the definition)
 * @param maxDependsOn   entries in one task's {@code dependsOn}
 * @param maxEdges       worst-case task_edge rows per run, fan-out children included (ADR 0006)
 * @param maxFanOutItems upper bound of {@code fanOut.maxItems}; 0 rejects every definition with a fan-out
 * @param maxRunTasks    worst-case task_instance rows per run: ordinary tasks plus every fan-out's {@code maxItems}
 */
public record WorkflowLimits(int maxTasks, int maxDependsOn, int maxEdges, int maxFanOutItems, int maxRunTasks) {

    public static final int DEFAULT_MAX_FAN_OUT_ITEMS = 1_000;
    public static final int DEFAULT_MAX_RUN_TASKS = 10_000;

    public static final WorkflowLimits DEFAULT = new WorkflowLimits(10_000, 100, 50_000);

    public WorkflowLimits {
        if (maxTasks < 1 || maxDependsOn < 1 || maxEdges < 1 || maxRunTasks < 1) {
            throw new IllegalArgumentException("workflow limits must be positive");
        }
        if (maxFanOutItems < 0) {
            throw new IllegalArgumentException("max-fan-out-items must not be negative");
        }
    }

    /** Limits with the default fan-out bounds. */
    public WorkflowLimits(int maxTasks, int maxDependsOn, int maxEdges) {
        this(maxTasks, maxDependsOn, maxEdges, DEFAULT_MAX_FAN_OUT_ITEMS, DEFAULT_MAX_RUN_TASKS);
    }
}
