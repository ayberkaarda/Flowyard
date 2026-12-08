package dev.flowyard.common.workflow;

/**
 * One problem found while validating a workflow definition.
 *
 * @param code    machine-readable category
 * @param path    location in the submitted document, e.g. {@code tasks[2].dependsOn[0]}
 * @param message human-readable explanation
 */
public record Violation(Code code, String path, String message) {

    public enum Code {
        INVALID_FIELD,
        /** A string or field name contains a character that cannot be stored (U+0000). */
        INVALID_CHARACTER,
        EMPTY_WORKFLOW,
        LIMIT_EXCEEDED,
        DUPLICATE_KEY,
        UNKNOWN_HANDLER,
        MISSING_DEPENDENCY,
        SELF_DEPENDENCY,
        CYCLE,
        /** A fan-out takes its items from another fan-out (ADR 0006). */
        NESTED_FAN_OUT
    }
}
