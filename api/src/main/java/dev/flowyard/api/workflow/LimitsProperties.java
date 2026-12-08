package dev.flowyard.api.workflow;

import dev.flowyard.common.workflow.WorkflowLimits;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Input size limits ({@code flowyard.limits.*}).
 *
 * @param maxBodyBytes  request body size for any endpoint
 * @param maxTasks      tasks per workflow
 * @param maxDependsOn  entries in one task's dependsOn
 * @param maxEdges      dependencies summed over all tasks
 * @param maxInputBytes serialized size of one task's input
 */
@ConfigurationProperties(prefix = "flowyard.limits")
public record LimitsProperties(
        @DefaultValue("1048576") long maxBodyBytes,
        @DefaultValue("10000") int maxTasks,
        @DefaultValue("100") int maxDependsOn,
        @DefaultValue("50000") int maxEdges,
        @DefaultValue("65536") int maxInputBytes) {

    public WorkflowLimits workflowLimits() {
        return new WorkflowLimits(maxTasks, maxDependsOn, maxEdges);
    }
}
