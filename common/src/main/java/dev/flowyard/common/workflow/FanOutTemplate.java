package dev.flowyard.common.workflow;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The substitution grammar of a fan-out's {@code input} template (ADR 0006). Only string values are templates,
 * never object keys:
 *
 * <ul>
 *   <li>{@code ${item}}, {@code ${item.a.b}} (members {@code [A-Za-z0-9_-]{1,64}}, at most
 *       {@value FanOut#MAX_PATH_MEMBERS}) and {@code ${index}} are placeholders;</li>
 *   <li><code>$${</code> is a literal <code>${</code>;</li>
 *   <li>any other <code>${...}</code>, or a <code>${</code> without its closing brace, is an error.</li>
 * </ul>
 *
 * A string that is exactly one placeholder is replaced by the value with its JSON type; inside a longer string the
 * value is inserted as text. Substitution is a single pass: the inserted text is never scanned again.
 */
public final class FanOutTemplate {

    /** One piece of a parsed template string. */
    public sealed interface Part permits Text, Item, Index {
    }

    /** Literal text (with <code>$${</code> already turned into <code>${</code>). */
    public record Text(String text) implements Part {
    }

    /** {@code ${item}} ({@code path} empty) or {@code ${item.a.b}}. */
    public record Item(List<String> path) implements Part {
    }

    /** {@code ${index}}: the zero-based position of the item. */
    public record Index() implements Part {
    }

    private static final Pattern ITEM = Pattern.compile("item(\\." + FanOut.MEMBER + "){0,"
            + FanOut.MAX_PATH_MEMBERS + "}");

    private FanOutTemplate() {
    }

    /**
     * Parses one string value. Throws {@link IllegalArgumentException} with a readable message for an unknown or
     * unclosed placeholder.
     */
    public static List<Part> parse(String value) {
        List<Part> parts = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        int i = 0;
        while (i < value.length()) {
            if (value.startsWith("$${", i)) {
                text.append("${");
                i += 3;
            } else if (value.startsWith("${", i)) {
                int close = value.indexOf('}', i + 2);
                if (close < 0) {
                    throw new IllegalArgumentException("placeholder at position " + i + " has no closing '}' "
                            + "(write $${ for a literal ${)");
                }
                String name = value.substring(i + 2, close);
                Part placeholder;
                if (name.equals("index")) {
                    placeholder = new Index();
                } else if (ITEM.matcher(name).matches()) {
                    placeholder = new Item(name.length() == 4 ? List.of()
                            : Arrays.asList(name.substring(5).split("\\.", -1)));
                } else {
                    throw new IllegalArgumentException("unknown placeholder '${" + name + "}'; use ${item}, "
                            + "${item.<member>...} or ${index} (write $${ for a literal ${)");
                }
                if (!text.isEmpty()) {
                    parts.add(new Text(text.toString()));
                    text.setLength(0);
                }
                parts.add(placeholder);
                i = close + 1;
            } else {
                text.append(value.charAt(i));
                i++;
            }
        }
        if (!text.isEmpty() || parts.isEmpty()) {
            parts.add(new Text(text.toString()));
        }
        return parts;
    }

    /** Whether the parsed string is exactly one placeholder (substituted with its JSON type). */
    public static boolean isExact(List<Part> parts) {
        return parts.size() == 1 && !(parts.getFirst() instanceof Text);
    }

    /**
     * Every problem of a template value as {@code location: message}, where location is relative to the input
     * ({@code ""} for the input itself, {@code .a[2]} below it). The value is a parsed JSON tree of maps, lists and
     * scalars, as Jackson binds {@code Object}.
     */
    public static List<String> problems(Object input) {
        List<String> problems = new ArrayList<>();
        collect(input, "", problems);
        return problems;
    }

    private static void collect(Object value, String location, List<String> problems) {
        if (value instanceof String s) {
            try {
                parse(s);
            } catch (IllegalArgumentException e) {
                problems.add(location + ": " + e.getMessage());
            }
        } else if (value instanceof Map<?, ?> map) {
            map.forEach((k, v) -> collect(v, location + "." + k, problems));
        } else if (value instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                collect(list.get(i), location + "[" + i + "]", problems);
            }
        }
    }
}
