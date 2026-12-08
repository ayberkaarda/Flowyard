package dev.flowyard.common.workflow;

import java.util.List;

/**
 * A workflow definition: a named DAG of tasks.
 *
 * @param name  workflow name, also used in URLs
 * @param tasks the tasks; edges are expressed through {@link TaskDefinition#dependsOn()}
 */
public record WorkflowDefinition(String name, List<TaskDefinition> tasks) {

    /** Copy with defaults applied to every task. Only meaningful for a definition that passed validation. */
    public WorkflowDefinition normalized() {
        return normalized(FanOut.DEFAULT_MAX_ITEMS);
    }

    /** As {@link #normalized()}, with a fan-out's default {@code maxItems} capped at {@code maxFanOutItems}. */
    public WorkflowDefinition normalized(int maxFanOutItems) {
        return new WorkflowDefinition(name, tasks.stream().map(t -> t.normalized(maxFanOutItems)).toList());
    }
}
