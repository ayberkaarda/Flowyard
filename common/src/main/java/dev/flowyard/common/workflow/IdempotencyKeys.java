package dev.flowyard.common.workflow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Idempotency key templates. A template is plain text with placeholders {@code {runId}}, {@code {workflow}}
 * and {@code {taskKey}}, rendered once when a run is created.
 */
public final class IdempotencyKeys {

    public static final String DEFAULT_TEMPLATE = "{runId}:{taskKey}";
    public static final Set<String> PLACEHOLDERS = Set.of("runId", "workflow", "taskKey");

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^{}]*)}");

    private IdempotencyKeys() {
    }

    /** Placeholder names used in the template that are not supported. */
    public static List<String> unknownPlaceholders(String template) {
        List<String> unknown = new ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(template);
        while (m.find()) {
            if (!PLACEHOLDERS.contains(m.group(1))) {
                unknown.add(m.group(1));
            }
        }
        return unknown;
    }

    /** Renders the template (or the default template when null). */
    public static String render(String template, String runId, String workflow, String taskKey) {
        Map<String, String> values = Map.of("runId", runId, "workflow", workflow, "taskKey", taskKey);
        Matcher m = PLACEHOLDER.matcher(template == null ? DEFAULT_TEMPLATE : template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value = values.getOrDefault(m.group(1), m.group());
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }
}
