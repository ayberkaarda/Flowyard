package dev.flowyard.common.workflow;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The {@code fanOut} block of a workflow task (ADR 0006): the entry becomes a template with one child task per item
 * of an array in the output of task {@code from}.
 *
 * @param from     key of the ordinary task whose output holds the items
 * @param path     where the array is in that output: {@code $} (the output itself) or {@code $.a.b}; null means
 *                 {@link #DEFAULT_PATH}
 * @param maxItems most items accepted; more fail the source attempt. Null means {@link #DEFAULT_MAX_ITEMS} (or the
 *                 configured limit, when lower)
 */
public record FanOut(String from, String path, Integer maxItems) {

    public static final String DEFAULT_PATH = "$";
    public static final int DEFAULT_MAX_ITEMS = 100;
    /** Most members of a {@code path} (and of an {@code ${item...}} placeholder). */
    public static final int MAX_PATH_MEMBERS = 8;
    /** One member of a path: {@code [A-Za-z0-9_-]{1,64}}. */
    public static final String MEMBER = "[A-Za-z0-9_-]{1,64}";
    /** {@code $} or {@code $.a.b} with at most {@value #MAX_PATH_MEMBERS} members. No wildcards, filters or indexes. */
    public static final Pattern PATH_PATTERN = Pattern.compile("\\$(\\." + MEMBER + "){0," + MAX_PATH_MEMBERS + "}");

    /** Copy with {@code path} and {@code maxItems} filled in; the default item limit never exceeds {@code limit}. */
    public FanOut normalized(int limit) {
        int defaultMax = limit > 0 ? Math.min(DEFAULT_MAX_ITEMS, limit) : DEFAULT_MAX_ITEMS;
        return new FanOut(from, path == null ? DEFAULT_PATH : path, maxItems == null ? defaultMax : maxItems);
    }

    /** {@code maxItems}, or its default under {@code limit} when not given. */
    public int effectiveMaxItems(int limit) {
        return normalized(limit).maxItems();
    }

    /** The members of a valid path: {@code []} for {@code $}, {@code [a, b]} for {@code $.a.b}. */
    public static List<String> members(String path) {
        String p = path == null ? DEFAULT_PATH : path;
        return p.length() <= 1 ? List.of() : Arrays.asList(p.substring(2).split("\\.", -1));
    }
}
