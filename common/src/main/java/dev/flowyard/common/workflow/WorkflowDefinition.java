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
        return new WorkflowDefinition(name, tasks.stream().map(TaskDefinition::normalized).toList());
    }
}
