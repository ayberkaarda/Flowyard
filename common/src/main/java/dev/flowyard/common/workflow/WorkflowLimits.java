package dev.flowyard.common.workflow;

/**
 * Size limits applied to workflow definitions, so that one request cannot make every run expand into an
 * unbounded number of rows.
 *
 * @param maxTasks     tasks per workflow
 * @param maxDependsOn entries in one task's {@code dependsOn}
 * @param maxEdges     dependencies summed over all tasks (= task_edge rows per run)
 */
public record WorkflowLimits(int maxTasks, int maxDependsOn, int maxEdges) {

    public static final WorkflowLimits DEFAULT = new WorkflowLimits(10_000, 100, 50_000);

    public WorkflowLimits {
        if (maxTasks < 1 || maxDependsOn < 1 || maxEdges < 1) {
            throw new IllegalArgumentException("workflow limits must be positive");
        }
    }
}
