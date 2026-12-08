package dev.flowyard.api.workflow;

import dev.flowyard.common.workflow.WorkflowLimits;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Input size limits ({@code flowyard.limits.*}).
 *
 * @param maxBodyBytes   request body size for any endpoint
 * @param maxTasks       tasks per workflow
 * @param maxDependsOn   entries in one task's dependsOn
 * @param maxEdges       worst-case dependencies of one run, fan-out children included
 * @param maxInputBytes  serialized size of one task's input, also of each rendered fan-out child input
 * @param maxFanOutItems upper bound of {@code fanOut.maxItems}; 0 rejects every definition with a fan-out
 * @param maxRunTasks    worst-case tasks of one run: ordinary tasks plus every fan-out's {@code maxItems}
 * @param maxFanInBytes  sum of the serialized child outputs handed to a join
 */
@ConfigurationProperties(prefix = "flowyard.limits")
public record LimitsProperties(
        @DefaultValue("1048576") long maxBodyBytes,
        @DefaultValue("10000") int maxTasks,
        @DefaultValue("100") int maxDependsOn,
        @DefaultValue("50000") int maxEdges,
        @DefaultValue("65536") int maxInputBytes,
        @DefaultValue("1000") int maxFanOutItems,
        @DefaultValue("10000") int maxRunTasks,
        @DefaultValue("1048576") int maxFanInBytes) {

    public WorkflowLimits workflowLimits() {
        return new WorkflowLimits(maxTasks, maxDependsOn, maxEdges, maxFanOutItems, maxRunTasks);
    }
}
