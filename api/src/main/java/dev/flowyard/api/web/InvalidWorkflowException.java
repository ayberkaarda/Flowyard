package dev.flowyard.api.web;

import dev.flowyard.common.workflow.Violation;
import java.util.List;

/** A submitted workflow definition failed validation. */
public class InvalidWorkflowException extends RuntimeException {

    private final List<Violation> violations;

    public InvalidWorkflowException(List<Violation> violations) {
        super(violations.size() + " violation(s) in workflow definition");
        this.violations = List.copyOf(violations);
    }

    public List<Violation> violations() {
        return violations;
    }
}
