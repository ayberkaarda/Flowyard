package dev.flowyard.common.workflow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Idempotency key templates. A template is plain text with placeholders {@code {runId}}, {@code {workflow}}
 * and {@code {taskKey}}, rendered once when a run is created. The template of a fan-out also accepts
 * {@code {index}}: {@code {runId}} and {@code {workflow}} are rendered at run creation, {@code {taskKey}} (the child
 * key) and {@code {index}} by the worker that creates the children (ADR 0006).
 */
public final class IdempotencyKeys {

    public static final String DEFAULT_TEMPLATE = "{runId}:{taskKey}";
    public static final Set<String> PLACEHOLDERS = Set.of("runId", "workflow", "taskKey");
    /** Placeholders of a fan-out task's template. */
    public static final Set<String> FAN_OUT_PLACEHOLDERS = Set.of("runId", "workflow", "taskKey", "index");

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]*)}");

    private IdempotencyKeys() {
    }

    /** Placeholder names used in the template that are not supported. */
    public static List<String> unknownPlaceholders(String template) {
        return unknownPlaceholders(template, PLACEHOLDERS);
    }

    /** Placeholder names used in the template that are not in {@code supported}. */
    public static List<String> unknownPlaceholders(String template, Set<String> supported) {
        List<String> unknown = new ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(template);
        while (m.find()) {
            if (!supported.contains(m.group(1))) {
                unknown.add(m.group(1));
            }
        }
        return unknown;
    }

    /** Renders the template (or the default template when null). */
    public static String render(String template, String runId, String workflow, String taskKey) {
        return replace(template == null ? DEFAULT_TEMPLATE : template,
                Map.of("runId", runId, "workflow", workflow, "taskKey", taskKey));
    }

    /**
     * Renders {@code {runId}} and {@code {workflow}} of a fan-out's template (or the default template when null) and
     * leaves {@code {taskKey}} and {@code {index}} for {@link #renderChild}.
     */
    public static String renderFanOut(String template, String runId, String workflow) {
        return replace(template == null ? DEFAULT_TEMPLATE : template, Map.of("runId", runId, "workflow", workflow));
    }

    /** Renders {@code {taskKey}} and {@code {index}} of a template prepared by {@link #renderFanOut}. */
    public static String renderChild(String prepared, String childKey, int index) {
        return replace(prepared, Map.of("taskKey", childKey, "index", Integer.toString(index)));
    }

    /** One pass: every placeholder with a value is replaced, others stay as they are. */
    private static String replace(String template, Map<String, String> values) {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value = values.getOrDefault(m.group(1), m.group());
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }
}
