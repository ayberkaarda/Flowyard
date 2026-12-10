package dev.flowyard.common.workflow;

import java.util.regex.Pattern;

/**
 * The {@code scheduling} block of a workflow definition (ADR 0010): the default tenant and priority of its runs. Both
 * optional; a run without either takes the workflow name and {@value #DEFAULT_PRIORITY}. A start request, a re-run
 * request and a trigger override them.
 *
 * <p>Priority orders a tenant's own work only (higher first); since the default tenant is the workflow name, it does
 * not order the runs of different workflows unless they share a tenant.
 *
 * @param tenant   scheduling label, the workflow name pattern; null for the workflow name
 * @param priority 0 to 9, higher first; null for {@value #DEFAULT_PRIORITY}
 */
public record Scheduling(String tenant, Integer priority) {

    /** Tenant keys: the workflow name pattern, so the default always fits. */
    public static final Pattern TENANT_PATTERN = WorkflowValidator.NAME_PATTERN;
    public static final int MIN_PRIORITY = 0;
    public static final int MAX_PRIORITY = 9;
    public static final int DEFAULT_PRIORITY = 5;

    /** Whether {@code tenant} is a valid tenant key. */
    public static boolean validTenant(String tenant) {
        return tenant != null && TENANT_PATTERN.matcher(tenant).matches();
    }

    /** Whether {@code priority} is in range. */
    public static boolean validPriority(int priority) {
        return priority >= MIN_PRIORITY && priority <= MAX_PRIORITY;
    }

    /**
     * Resolves tenant and priority in the order of ADR 0010, decision 9: the first non-null of each level, then the
     * workflow name and {@value #DEFAULT_PRIORITY}.
     */
    public static Scheduling resolve(String workflowName, Scheduling... levels) {
        String tenant = null;
        Integer priority = null;
        for (Scheduling level : levels) {
            if (level == null) {
                continue;
            }
            if (tenant == null) {
                tenant = level.tenant();
            }
            if (priority == null) {
                priority = level.priority();
            }
        }
        return new Scheduling(tenant == null ? workflowName : tenant, priority == null ? DEFAULT_PRIORITY : priority);
    }
}
